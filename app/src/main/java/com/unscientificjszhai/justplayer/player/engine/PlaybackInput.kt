package com.unscientificjszhai.justplayer.player.engine

import android.content.Context
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.data.lan.bridge.LoopbackRangeMediaServer
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** 持有当前媒体输入的文件描述符或回环地址，并管理关联的远程流。 */
internal class PlaybackInput : Closeable {
    var fd: ParcelFileDescriptor? = null
        private set
    var location: Uri? = null
        private set
    var exact = true
        private set
    val canResume: Boolean get() = fd != null || stream?.isExactSeekSupported == true
    var hdrSource = false
        private set
    var videoMime: String? = null
        private set
    private var bridge: LoopbackRangeMediaServer? = null
    private var stream: RandomAccessRemoteStream? = null

    @Volatile private var headerPatch: MatroskaHeaderPatch? = null

    /**
     * 打开本地或共享媒体，为引擎准备可读取的输入并检查视频轨的 HDR 元数据。
     *
     * @param context 用于访问本地内容 URI 的上下文。
     * @param source 当前要打开的本地视频或共享文件。
     * @param browser 打开已保存服务器上媒体的共享浏览仓库。
     * @param resume 是否需要恢复到已保存的位置。
     * @param onFailure 回环服务读取远端数据失败时的回调。
     */
    suspend fun prepare(
        context: Context,
        source: MediaSource,
        browser: LanFileBrowserRepository,
        resume: Boolean,
        onFailure: () -> Unit,
    ) {
        val local = (source as? MediaSource.LocalVideo)?.playbackUri?.toUri()
        var prefix: ByteArray? = null
        when (source) {
            is MediaSource.LocalVideo -> {
                fd = context.contentResolver.openFileDescriptor(checkNotNull(local), "r") ?: throw IOException()
            }

            is MediaSource.LanVideo -> {
                val file =
                    LanRemoteNode(
                        source.relativePath,
                        source.displayName,
                        false,
                        source.signature.sizeBytes,
                        source.signature.lastModifiedEpochMs,
                    )
                val remote = browser.open(source.serverId, file)
                stream = remote
                exact = remote.isExactSeekSupported
                if (exact) {
                    bind(remote, onFailure)
                } else {
                    val (header, size) = inspectSequential(context, remote, resume)
                    prefix = header
                    if (fd == null) {
                        val playback =
                            if (size >= 0) SequentialPlaybackStream(remote, size, header.takeIf { it.size.toLong() == size }) else remote
                        bind(playback, onFailure)
                        if (size > header.size && hasTrailingMovieIndex(header)) prefix = null
                    }
                }
            }
        }
        val format = videoFormat(context, local, prefix) ?: return
        videoMime = format.getString(MediaFormat.KEY_MIME)
        hdrSource = format.containsKey(MediaFormat.KEY_COLOR_TRANSFER) &&
            format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) == MediaFormat.COLOR_TRANSFER_ST2084
        if (!hdrSource || !format.containsKey(MediaFormat.KEY_COLOR_STANDARD) ||
            format.getInteger(MediaFormat.KEY_COLOR_STANDARD) != MediaFormat.COLOR_STANDARD_BT2020
        ) {
            return
        }
        if (local == null && fd != null) return
        val data = stream ?: localFile(context, checkNotNull(local), fd?.statSize ?: source.signature.sizeBytes)
        headerPatch = data.openAt(0).use(::readHeaderPatch) ?: return
        if (local != null) {
            bind(data, onFailure)
            fd?.close()
            fd = null
        }
    }

    private suspend fun inspectSequential(
        context: Context,
        remote: RandomAccessRemoteStream,
        resume: Boolean,
    ): Pair<ByteArray, Long> {
        val header = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        val size = remote.totalLengthBytes
        remote.openAt(0).use { input ->
            while (header.size() < 1024 * 1024) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) {
                    if (size > header.size()) throw IOException("共享文件读取提前结束")
                    return header.toByteArray() to header.size().toLong()
                }
                header.write(buffer, 0, count)
                if (size >= 0 && header.size() >= size) return header.toByteArray() to header.size().toLong()
            }
            val prefix = header.toByteArray()
            val trailingIndex = hasTrailingMovieIndex(prefix)
            if (!trailingIndex && !(size < 0 && resume)) return prefix to size

            // 后置 moov 须先读到文件尾，再返回 mdat 播放。仅这类 MP4 临时保留顺读内容。
            var cache = if (trailingIndex && size <= context.cacheDir.usableSpace) openUnlinkedCache(context) else null
            var length = prefix.size.toLong()
            try {
                cache = writeCache(cache, prefix, prefix.size)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    length += count
                    cache = writeCache(cache, buffer, count)
                }
                if (size > length) throw IOException("共享文件读取提前结束")
                cache?.let {
                    it.seek(0)
                    fd = ParcelFileDescriptor.dup(it.fd)
                }
            } finally {
                cache?.close()
            }
            return prefix to length
        }
    }

    private fun hasTrailingMovieIndex(header: ByteArray): Boolean {
        val boxes = ByteBuffer.wrap(header)
        if (boxes.remaining() < 8 || boxes.getInt(4) != 0x66747970) return false // ftyp
        while (boxes.remaining() >= 8) {
            val start = boxes.position()
            val size32 = boxes.int.toLong() and 0xffffffffL
            val type = boxes.int
            val size =
                if (size32 == 1L) {
                    if (boxes.remaining() < 8) return false
                    boxes.long
                } else {
                    size32
                }
            if (type == 0x6d6f6f76) return false // moov
            if (type == 0x6d646174) return true // mdat
            if (size < boxes.position() - start || size > header.size - start) return false
            boxes.position(start + size.toInt())
        }
        return false
    }

    private fun openUnlinkedCache(context: Context): RandomAccessFile? =
        try {
            val file = File.createTempFile("sequential-mp4-", ".tmp", context.cacheDir)
            try {
                RandomAccessFile(file, "rw")
            } finally {
                file.delete()
            }
        } catch (_: IOException) {
            null
        }

    private fun writeCache(
        cache: RandomAccessFile?,
        bytes: ByteArray,
        count: Int,
    ): RandomAccessFile? =
        try {
            cache?.write(bytes, 0, count)
            cache
        } catch (_: IOException) {
            // 缓存空间不足时仍测出总长，解复用器可以重新打开顺序源读取所需区间。
            cache?.close()
            null
        }

    private fun videoFormat(
        context: Context,
        local: Uri?,
        prefix: ByteArray?,
    ): MediaFormat? {
        val extractor = MediaExtractor()
        return try {
            val descriptor = fd
            if (local != null) {
                context.contentResolver.openFileDescriptor(local, "r")?.use { extractor.setDataSource(it.fileDescriptor) } ?: return null
            } else if (descriptor != null) {
                // dup 共享文件偏移。元数据探测只用 pread，让 VLC 从 0 读取刚缓存的媒体。
                extractor.setDataSource(
                    object : MediaDataSource() {
                        override fun getSize(): Long = descriptor.statSize

                        override fun readAt(
                            position: Long,
                            buffer: ByteArray,
                            offset: Int,
                            size: Int,
                        ): Int {
                            if (size == 0) return 0
                            return Os.pread(descriptor.fileDescriptor, buffer, offset, size, position).takeIf { it > 0 } ?: -1
                        }

                        override fun close() = Unit
                    },
                )
            } else if (prefix != null) {
                extractor.setDataSource(
                    object : MediaDataSource() {
                        override fun getSize(): Long = prefix.size.toLong()

                        override fun readAt(
                            position: Long,
                            buffer: ByteArray,
                            offset: Int,
                            size: Int,
                        ): Int {
                            if (size == 0) return 0
                            if (position !in 0L until prefix.size.toLong()) return -1
                            val count = minOf(size, prefix.size - position.toInt())
                            prefix.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
                            return count
                        }

                        override fun close() = Unit
                    },
                )
            } else {
                extractor.setDataSource(checkNotNull(location).toString())
            }
            (0 until extractor.trackCount).map(extractor::getTrackFormat).firstOrNull {
                it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        } catch (_: Exception) {
            null
        } finally {
            extractor.release()
        }
    }

    private fun readHeaderPatch(input: InputStream): MatroskaHeaderPatch? {
        val header = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (header.size() < MatroskaHdrMetadata.MAX_HEADER_BYTES) {
            val count = input.read(chunk)
            if (count <= 0) break
            header.write(chunk, 0, count)
            val size = header.size()
            if (size == count && (count < 4 || chunk[0] != 0x1a.toByte() || chunk[1] != 0x45.toByte())) return null
            if (size >= 8192 && size.countOneBits() == 1) {
                MatroskaHdrMetadata.patch(header.toByteArray(), 0, 9, 16)?.let { return it }
            }
        }
        return MatroskaHdrMetadata.patch(header.toByteArray(), 0, 9, 16)
    }

    private fun localFile(
        context: Context,
        uri: Uri,
        size: Long,
    ) = object : RandomAccessRemoteStream {
        override val totalLengthBytes = size
        override val isExactSeekSupported = true

        override fun openAt(byteOffset: Long): InputStream {
            val handle = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException()
            val source = ParcelFileDescriptor.AutoCloseInputStream(handle)
            try {
                source.channel.position(byteOffset)
                return source
            } catch (failure: Exception) {
                source.close()
                throw failure
            }
        }
    }

    private fun bind(
        data: RandomAccessRemoteStream,
        onFailure: () -> Unit,
    ) {
        stream = data
        val served =
            object : RandomAccessRemoteStream by data {
                override fun close() = Unit

                override fun openAt(byteOffset: Long): InputStream {
                    val upstream = data.openAt(byteOffset)
                    val patch = headerPatch ?: return upstream
                    return object : FilterInputStream(upstream) {
                        var cursor = byteOffset

                        override fun read(
                            buffer: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int {
                            val count = super.read(buffer, offset, length)
                            if (count > 0) {
                                patch.apply(cursor, buffer, offset, count)
                                cursor += count
                            }
                            return count
                        }

                        override fun read(): Int {
                            val one = ByteArray(1)
                            return if (read(one, 0, 1) == 1) one[0].toInt() and 255 else -1
                        }

                        override fun skip(n: Long): Long = super.skip(n).also { cursor += it }
                    }
                }
            }
        val server = LoopbackRangeMediaServer(onFailure)
        bridge = server
        location = server.registerSession { served }.loopbackUrl.toUri()
    }

    /** 停止为当前输入提供 HTTP Range 请求的回环服务。 */
    fun stopBridge() {
        bridge?.close()
    }

    /** 停止回环服务，并关闭本次播放持有的远程流和本地文件描述符。 */
    override fun close() {
        stopBridge()
        stream?.close()
        fd?.close()
    }
}
