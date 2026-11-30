package com.unscientificjszhai.justplayer.player.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.data.lan.bridge.LoopbackRangeMediaServer
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/** 持有当前媒体输入的文件描述符或回环地址，并管理关联的远程流。 */
internal class PlaybackInput : Closeable {
    var fd: ParcelFileDescriptor? = null
        private set
    var location: Uri? = null
        private set
    var exact = true
        private set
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
     * @param onFailure 回环服务读取远端数据失败时的回调。
     */
    suspend fun prepare(
        context: Context,
        source: MediaSource,
        browser: LanFileBrowserRepository,
        onFailure: () -> Unit,
    ) {
        val local = (source as? MediaSource.LocalVideo)?.playbackUri?.toUri()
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
                exact = remote.isExactSeekSupported
                bind(remote, onFailure)
            }
        }
        if (!exact) return
        val format = videoFormat(context, local) ?: return
        videoMime = format.getString(MediaFormat.KEY_MIME)
        hdrSource = format.containsKey(MediaFormat.KEY_COLOR_TRANSFER) &&
            format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) == MediaFormat.COLOR_TRANSFER_ST2084
        if (!hdrSource || !format.containsKey(MediaFormat.KEY_COLOR_STANDARD) ||
            format.getInteger(MediaFormat.KEY_COLOR_STANDARD) != MediaFormat.COLOR_STANDARD_BT2020
        ) {
            return
        }
        val data = stream ?: localFile(context, checkNotNull(local), fd?.statSize ?: source.signature.sizeBytes)
        headerPatch = data.openAt(0).use(::readHeaderPatch) ?: return
        if (local != null) {
            bind(data, onFailure)
            fd?.close()
            fd = null
        }
    }

    private fun videoFormat(
        context: Context,
        local: Uri?,
    ): MediaFormat? {
        val extractor = MediaExtractor()
        return try {
            if (local != null) {
                context.contentResolver.openFileDescriptor(local, "r")?.use { extractor.setDataSource(it.fileDescriptor) } ?: return null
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
