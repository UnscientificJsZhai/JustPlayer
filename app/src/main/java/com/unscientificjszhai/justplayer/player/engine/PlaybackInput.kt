package com.unscientificjszhai.justplayer.player.engine

import android.app.ActivityManager
import android.content.Context
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.system.Os
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.data.lan.bridge.LoopbackRangeMediaServer
import com.unscientificjszhai.justplayer.data.lan.bridge.SegmentedRemoteStreamCache
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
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
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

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
    var containerMime: String? = null
        private set
    var colorDescription: String? = null
        private set
    var videoBufferWidth = 0
        private set
    var videoBufferHeight = 0
        private set
    var videoDisplayWidth = 0
        private set
    var videoDisplayHeight = 0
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
     * @param networkCachingMs 用户配置的局域网缓冲毫秒数，用于协同计算超前预读窗口。
     * @param onFailure 回环服务读取远端数据失败时的回调。
     */
    suspend fun prepare(
        context: Context,
        source: MediaSource,
        browser: LanFileBrowserRepository,
        resume: Boolean,
        networkCachingMs: Int = DEFAULT_NETWORK_CACHING_MS,
        onFailure: (Exception) -> Unit,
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
                    val playbackStream =
                        if (remote.totalLengthBytes > 0L) {
                            val diskBudget = computeDiskCacheBudgetBytes(context.cacheDir, remote.totalLengthBytes)
                            SegmentedRemoteStreamCache(
                                upstream = remote,
                                cacheDirectory = context.cacheDir,
                                maxMemoryBytes = resolveMemoryCacheBudgetBytes(context),
                                maxDiskBytes = diskBudget,
                                prefetchAheadBytes = resolvePrefetchBytes(networkCachingMs),
                                deferInitialZeroPrefetch = resume,
                            )
                        } else {
                            remote
                        }
                    stream = playbackStream
                    bind(playbackStream, onFailure)
                } else {
                    val (header, size) = inspectSequential(context, remote, resume, currentCoroutineContext())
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

    private var captionIndex: IndexedMatroskaCaptions? = null
    private var activeCaptionReader: ((Long, Int) -> ByteArray)? = null

    /**
     * 为原生帧提取器绑定与当前播放输入独立的数据源，支持本地 URI、回环流和已缓存顺序文件描述符。
     *
     * @param context 用于打开本地内容 URI 的应用上下文。
     * @param source 当前正在播放的本地或局域网媒体来源。
     * @param extractor 待配置数据源的媒体提取器。
     */
    fun configureExtractor(
        context: Context,
        source: MediaSource,
        extractor: MediaExtractor,
    ) {
        val url = location
        if (url != null) {
            extractor.setDataSource(url.toString())
            return
        }
        if (source is MediaSource.LocalVideo) {
            context.contentResolver.openFileDescriptor(source.playbackUri.toUri(), "r")?.use {
                extractor.setDataSource(it.fileDescriptor)
            } ?: throw IOException("无法打开本地媒体")
            return
        }
        val descriptor = fd ?: throw IOException("媒体提取数据源不可用")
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
    }

    /** 将 VLC 选中的视频轨映射到 Android 提取器，无法确认对应关系时不解码其他轨。 */
    fun videoTrackIndex(
        extractor: MediaExtractor,
        videoId: String?,
        vlcVideoCount: Int,
    ): Int? {
        val formats = (0 until extractor.trackCount).associateWith(extractor::getTrackFormat)
        val videos = formats.filterValues { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
        if (videos.size <= 1 && vlcVideoCount <= 1) return videos.keys.singleOrNull()
        val number = videoId?.substringAfter("video/", "")?.toIntOrNull() ?: return null
        if (containerMime in setOf("video/x-matroska", "video/webm")) {
            val numbers = synchronized(this) { withMatroskaIndex(IndexedMatroskaCaptions::videoTrackNumbers) } ?: return null
            if (numbers.size != videos.size) return null
            return videos.keys.elementAtOrNull(numbers.indexOf(number))
        }
        return videos.entries.singleOrNull { it.value.getInteger(MediaFormat.KEY_TRACK_ID, -1) == number }?.key
    }

    /**
     * 从独立读取位置核对 Matroska 文本字幕索引；不改变原生主播放的文件偏移。
     *
     * @param trackId VLC 当前选择的内置字幕轨。
     * @param timeUs 已扣除字幕延迟的媒体时间，单位微秒。
     * @return 可交给 VLC 绘制的原始字幕文本，不能可靠地据索引取字时为空。
     */
    @Synchronized
    fun indexedCaption(
        trackId: String,
        timeUs: Long,
    ): IndexedMatroskaCaptions.Sidecar? = withMatroskaIndex { it.at(trackId, timeUs) }

    private fun <T> withMatroskaIndex(read: (IndexedMatroskaCaptions) -> T?): T? {
        val descriptor = fd
        val remote = stream
        if (descriptor == null && (!exact || remote?.isExactSeekSupported != true)) return null
        val size = descriptor?.statSize ?: remote?.totalLengthBytes ?: return null
        if (size <= 0) return null
        val index =
            captionIndex ?: IndexedMatroskaCaptions(size) { offset, count ->
                if (descriptor != null) {
                    val data = ByteArray(count)
                    var copied = 0
                    while (copied < count) {
                        val n = Os.pread(descriptor.fileDescriptor, data, copied, count - copied, offset + copied)
                        if (n <= 0) throw IOException("Matroska 索引提前结束")
                        copied += n
                    }
                    data
                } else {
                    checkNotNull(activeCaptionReader)(offset, count)
                }
            }.also { captionIndex = it }
        if (descriptor != null) return read(index)
        return try {
            checkNotNull(remote).withRangeReader { reader ->
                activeCaptionReader = reader
                try {
                    read(index)
                } finally {
                    activeCaptionReader = null
                }
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun inspectSequential(
        context: Context,
        remote: RandomAccessRemoteStream,
        resume: Boolean,
        opening: CoroutineContext,
    ): Pair<ByteArray, Long> {
        val header = ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        val size = remote.totalLengthBytes
        remote.openAt(0).use { input ->
            while (header.size() < 1024 * 1024) {
                opening.ensureActive()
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
            var cache =
                if (trailingIndex && size <= availableCacheBytes(context.cacheDir)) openUnlinkedCache(context) else null
            var length = prefix.size.toLong()
            try {
                cache = writeCache(cache, prefix, prefix.size)
                while (true) {
                    opening.ensureActive()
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

    // 播放缓存只使用当前可用空间，写入空间不足时由 writeCache 回退到顺读。
    private fun availableCacheBytes(directory: File): Long =
        try {
            StatFs(directory.path).availableBytes
        } catch (_: IllegalArgumentException) {
            0L
        }

    private fun resolveMemoryCacheBudgetBytes(context: Context): Long {
        val memoryClassMb = context.getSystemService(ActivityManager::class.java)?.memoryClass ?: 256
        return (memoryClassMb.toLong() * 1024L * 1024L / 8L).coerceIn(MIN_MEMORY_CACHE_BYTES, MAX_MEMORY_CACHE_BYTES)
    }

    private fun computeDiskCacheBudgetBytes(
        directory: File,
        fileSizeBytes: Long,
    ): Long {
        val available = availableCacheBytes(directory)
        val usable = (available - MIN_FREE_DISK_RESERVE_BYTES).coerceAtLeast(0L) / 2L
        return minOf(SegmentedRemoteStreamCache.DEFAULT_DISK_CACHE_BYTES, usable, fileSizeBytes)
    }

    private fun resolvePrefetchBytes(networkCachingMs: Int): Long =
        maxOf(
            SegmentedRemoteStreamCache.DEFAULT_PREFETCH_AHEAD_BYTES,
            networkCachingMs.coerceAtLeast(0).toLong() * 4L * 1024L,
        )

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
            containerMime = extractor.metrics.getString(MediaExtractor.MetricsConstants.MIME_TYPE)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    val rawW = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
                    val rawH = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
                    if (rawW > 0 && rawH > 0) {
                        val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
                        val rotated = rotation == 90 || rotation == 270
                        videoBufferWidth = if (rotated) rawH else rawW
                        videoBufferHeight = if (rotated) rawW else rawH
                        val sarW = if (format.containsKey("sar-width")) format.getInteger("sar-width") else 0
                        val sarH = if (format.containsKey("sar-height")) format.getInteger("sar-height") else 0
                        val scaledW =
                            if (sarW > 0 && sarH > 0) {
                                (rawW.toDouble() * sarW / sarH).roundToInt().coerceAtLeast(1)
                            } else {
                                rawW
                            }
                        videoDisplayWidth = if (rotated) rawH else scaledW
                        videoDisplayHeight = if (rotated) scaledW else rawH
                    }
                    colorDescription = describeColor(format, extractor, index)
                    return format
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            extractor.release()
        }
    }

    private fun describeColor(
        format: MediaFormat,
        extractor: MediaExtractor,
        trackIndex: Int,
    ): String? {
        val colorStandard = format.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0)
        val transferFunction = format.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0)
        val standard =
            when (colorStandard) {
                MediaFormat.COLOR_STANDARD_BT2020 -> "BT.2020"
                MediaFormat.COLOR_STANDARD_BT709 -> "BT.709"
                MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> "BT.601"
                else -> null
            }
        val transfer =
            when (transferFunction) {
                MediaFormat.COLOR_TRANSFER_ST2084 -> "PQ / ST 2084"
                MediaFormat.COLOR_TRANSFER_HLG -> "HLG"
                MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> "SDR"
                MediaFormat.COLOR_TRANSFER_LINEAR -> "线性"
                else -> null
            }
        val range =
            when (format.getInteger(MediaFormat.KEY_COLOR_RANGE, 0)) {
                MediaFormat.COLOR_RANGE_FULL -> "全范围"
                MediaFormat.COLOR_RANGE_LIMITED -> "有限范围"
                else -> null
            }
        val info = HdrStaticMetadata()
        info.readAndroid(format.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO))
        val pq2020 = colorStandard == MediaFormat.COLOR_STANDARD_BT2020 && transferFunction == MediaFormat.COLOR_TRANSFER_ST2084
        if (pq2020 && !info.complete && format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            // 部分 MP4 解复用器只给出 BT.2020/PQ，静态亮度随码流的首个视频同步样本传输。
            try {
                format.getByteBuffer("csd-0")?.takeIf { it.remaining() <= MAX_HDR_SAMPLE_BYTES }?.let(info::readHevc)
                if (!info.complete) {
                    extractor.selectTrack(trackIndex)
                    val size = extractor.sampleSize
                    if (size in 1L..MAX_HDR_SAMPLE_BYTES.toLong() && extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                        val sample = ByteBuffer.allocate(size.toInt())
                        if (extractor.readSampleData(sample, 0) > 0) info.readHevc(sample)
                    }
                }
            } catch (_: Exception) {
                // 短前缀或不支持读取样本的来源仍保留解复用器返回的色域与传递函数。
            }
        }
        val fields = mutableListOf<String>()
        if (pq2020 && info.known) fields.add("HDR10")
        fields.addAll(listOfNotNull(standard, transfer, range))
        fields.addAll(info.descriptions())
        return fields.joinToString(" · ").ifEmpty { null }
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
        onFailure: (Exception) -> Unit,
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

    /** 停止为当前输入提供 HTTP Range 请求的回环服务，并中止挂起中的远端缓存拉取。 */
    fun stopBridge() {
        (stream as? SegmentedRemoteStreamCache)?.cancelActiveReads()
        bridge?.close()
    }

    /** 停止回环服务，并关闭本次播放持有的远程流和本地文件描述符。 */
    override fun close() {
        stopBridge()
        stream?.close()
        fd?.close()
    }

    /** 限制单个 HEVC 同步样本读取上限及局域网双层缓存的内存、磁盘安全预算。 */
    private companion object {
        const val MAX_HDR_SAMPLE_BYTES = 4 * 1024 * 1024
        const val DEFAULT_NETWORK_CACHING_MS = 400
        const val MIN_MEMORY_CACHE_BYTES = 16L * 1024 * 1024
        const val MAX_MEMORY_CACHE_BYTES = 48L * 1024 * 1024
        const val MIN_FREE_DISK_RESERVE_BYTES = 256L * 1024 * 1024
    }
}
