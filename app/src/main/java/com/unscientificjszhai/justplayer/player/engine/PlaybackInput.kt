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
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegAvioCallback
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegLibrary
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
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

private const val BYTES_PER_MIB = 1024L * 1024L
private const val SEQUENTIAL_PROBE_CHUNK_BYTES = 32 * 1024
private const val SEQUENTIAL_PROBE_BYTES = 1024 * 1024
private const val DEFAULT_MEMORY_CLASS_MIB = 256
private const val CACHE_MEMORY_SHARE = 8L
private const val PREFETCH_BYTES_PER_MS = 4L * 1024L
private const val MP4_BOX_HEADER_BYTES = 2 * Int.SIZE_BYTES
private const val MP4_FILE_TYPE = 0x66747970
private const val MP4_MOVIE_INDEX = 0x6d6f6f76
private const val MP4_MEDIA_DATA = 0x6d646174
private const val ROTATION_RIGHT = 90
private const val ROTATION_LEFT = 270
private const val MATROSKA_PROBE_CHUNK_BYTES = 8192
private const val CICP_BT2020 = 9
private const val CICP_PQ = 16
private const val FFMPEG_DEMUXER_INFO_SIZE = 2
private const val FFMPEG_IDX_STREAM_COUNT = 1
private const val FFMPEG_TRACK_INT_SIZE = 18
private const val FFMPEG_TRACK_FLOAT_SIZE = 1
private const val FFMPEG_TRACK_TYPE_VIDEO = 1
private const val FFMPEG_IDX_TRACK_TYPE = 0
private const val FFMPEG_IDX_WIDTH = 1
private const val FFMPEG_IDX_HEIGHT = 2
private const val FFMPEG_IDX_ROTATION = 3
private const val FFMPEG_IDX_SAR_NUM = 7
private const val FFMPEG_IDX_SAR_DEN = 8
private const val FFMPEG_IDX_COLOR_TRANSFER = 17
private const val FFMPEG_COLOR_TRANSFER_ST2084 = 2
private const val FFMPEG_COLOR_TRANSFER_HLG = 3
private const val FFMPEG_WHENCE_SET = 0
private const val FFMPEG_WHENCE_CUR = 1
private const val FFMPEG_WHENCE_END = 2
private const val FFMPEG_WHENCE_SIZE = 3
private const val FFMPEG_REMOTE_PROBE_BUDGET_BYTES = 2 * 1024 * 1024

/** 持有当前媒体输入的文件描述符或回环地址，并管理关联的远程流。 */
internal class PlaybackInput : Closeable {
    var fd: ParcelFileDescriptor? = null
        private set
    var location: Uri? = null
        private set
    var exact = true
        private set
    val canResume: Boolean get() = fd != null || stream?.isExactSeekSupported == true

    /** 当前局域网随机访问流关联的分块缓存实例；本地播放或顺序流为空。 */
    val remoteCache: SegmentedRemoteStreamCache?
        get() = stream as? SegmentedRemoteStreamCache

    /** 供 ExoPlayer 主播放器直连读取的远端媒体流（已透明叠加 HDR 头补丁），绕过本机回环 HTTP 短连接开销。 */
    var directStream: RandomAccessRemoteStream? = null
        private set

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
        val prefix =
            when (source) {
                is MediaSource.LocalVideo -> {
                    fd = context.contentResolver.openFileDescriptor(checkNotNull(local), "r") ?: throw IOException()
                    null
                }
                is MediaSource.LanVideo -> prepareLan(context, source, browser, resume, networkCachingMs, onFailure)
            }
        val format = videoFormat(context, local, prefix, source.displayName) ?: return
        videoMime = format.getString(MediaFormat.KEY_MIME)
        val transfer =
            if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            } else {
                0
            }
        hdrSource =
            transfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
                transfer == MediaFormat.COLOR_TRANSFER_HLG
        if (transfer != MediaFormat.COLOR_TRANSFER_ST2084 || !format.containsKey(MediaFormat.KEY_COLOR_STANDARD) ||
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

    private suspend fun prepareLan(
        context: Context,
        source: MediaSource.LanVideo,
        browser: LanFileBrowserRepository,
        resume: Boolean,
        networkCachingMs: Int,
        onFailure: (Exception) -> Unit,
    ): ByteArray? {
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
                    SegmentedRemoteStreamCache(
                        upstream = remote,
                        cacheDirectory = context.cacheDir,
                        maxMemoryBytes = resolveMemoryCacheBudgetBytes(context),
                        maxDiskBytes = computeDiskCacheBudgetBytes(context.cacheDir, remote.totalLengthBytes),
                        prefetchAheadBytes = resolvePrefetchBytes(networkCachingMs),
                        deferInitialZeroPrefetch = resume,
                    )
                } else {
                    remote
                }
            stream = playbackStream
            bind(playbackStream, onFailure)
            return null
        }
        val (header, size) = inspectSequential(context, remote, resume, currentCoroutineContext())
        if (fd != null) return header
        val playback =
            if (size >= 0) SequentialPlaybackStream(remote, size, header.takeIf { it.size.toLong() == size }) else remote
        bind(playback, onFailure)
        return header.takeUnless { size > it.size && hasTrailingMovieIndex(it) }
    }

    private var captionIndex: IndexedMatroskaCaptions? = null
    private var activeCaptionReader: ((Long, Int) -> ByteArray)? = null

    /**
     * 为轻量 PTS 扫描与暂停解码后端构造独立的可随机定位 FFmpeg AVIO 回调句柄（不干扰主播放读取偏移）。
     *
     * 支持本地文件描述符（POSIX `pread`）、已缓存顺序 FD 与所有支持精确定位的 SMB/FTP/WebDAV 局域网随机访问流。
     *
     * @param context 用于打开本地内容 URI 的应用上下文。
     * @param source 当前正在播放的媒体来源。
     * @return 可关闭的 [SeekableFfmpegAvioHandle]；流不支持精确定位或数据源不可用时返回空。
     */
    fun createSeekableFfmpegAvioHandle(
        context: Context,
        source: MediaSource,
    ): SeekableFfmpegAvioHandle? {
        val cachedFd = fd
        val remote = directStream ?: stream
        return when {
            cachedFd != null && cachedFd.statSize > 0L ->
                SeekableFfmpegAvioHandle(
                    callback = PreadProbeAvioCallback(cachedFd, cachedFd.statSize),
                    fileNameHint = source.displayName,
                )

            remote != null && remote.isExactSeekSupported -> {
                val callback = SeekableRemoteAvioCallback(remote)
                SeekableFfmpegAvioHandle(
                    callback = callback,
                    fileNameHint = source.displayName,
                    resource = callback,
                )
            }

            source is MediaSource.LocalVideo -> openLocalSeekableAvioHandle(context, source)
            else -> null
        }
    }

    private fun openLocalSeekableAvioHandle(
        context: Context,
        source: MediaSource.LocalVideo,
    ): SeekableFfmpegAvioHandle? {
        val openedFd =
            runCatching {
                context.contentResolver.openFileDescriptor(source.playbackUri.toUri(), "r")
            }.getOrNull() ?: return null
        val size = openedFd.statSize
        if (size <= 0L) {
            runCatching { openedFd.close() }
            return null
        }
        return SeekableFfmpegAvioHandle(
            callback = PreadProbeAvioCallback(openedFd, size),
            fileNameHint = source.displayName,
            resource = openedFd,
        )
    }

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
        extractor.setDataSource(descriptorDataSource(descriptor))
    }

    // dup 共享文件偏移。pread 探测不改变主播放引擎读取时使用的位置。
    private fun descriptorDataSource(descriptor: ParcelFileDescriptor): MediaDataSource =
        object : MediaDataSource() {
            override fun getSize(): Long = descriptor.statSize

            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (size == 0) return 0
                return Os.pread(descriptor.fileDescriptor, buffer, offset, size, position).takeIf { it > 0 } ?: -1
            }

            override fun close() = Unit
        }

    /** 将播放引擎选中的视频轨映射到 Android 提取器，无法确认对应关系时不解码其他轨。 */
    fun videoTrackIndex(
        extractor: MediaExtractor,
        videoId: String?,
        engineVideoCount: Int,
    ): Int? {
        val formats = (0 until extractor.trackCount).associateWith(extractor::getTrackFormat)
        val videos = formats.filterValues { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
        if (videos.size <= 1 && engineVideoCount <= 1) return videos.keys.singleOrNull()
        val number = videoId?.substringAfter("video/", "")?.toIntOrNull() ?: return null
        return if (containerMime in setOf("video/x-matroska", "video/webm")) {
            val numbers = synchronized(this) { withMatroskaIndex(IndexedMatroskaCaptions::videoTrackNumbers) }
            numbers?.takeIf { it.size == videos.size }?.let { videos.keys.elementAtOrNull(it.indexOf(number)) }
        } else {
            videos.entries.singleOrNull { it.value.getInteger(MediaFormat.KEY_TRACK_ID, -1) == number }?.key
        }
    }

    /**
     * 从独立读取位置核对 Matroska 文本字幕索引；不改变原生主播放的文件偏移。
     *
     * @param trackId 播放引擎当前选择的内置字幕轨。
     * @param timeUs 已扣除字幕延迟的媒体时间，单位微秒。
     * @return 可交给字幕渲染器绘制的原始字幕文本，不能可靠地据索引取字时为空。
     */
    @Synchronized
    fun indexedCaption(
        trackId: String,
        timeUs: Long,
    ): IndexedMatroskaCaptions.Sidecar? = withMatroskaIndex { it.at(trackId, timeUs) }

    /**
     * 提取 Matroska 容器内封的字体附件；非 Matroska 或无字体附件时返回空列表。
     *
     * @return 提取到的内封字体附件列表。
     */
    @Synchronized
    fun fontAttachments(): List<EmbeddedFontAttachment> = withMatroskaIndex(IndexedMatroskaCaptions::fontAttachments).orEmpty()

    private fun <T> withMatroskaIndex(read: (IndexedMatroskaCaptions) -> T?): T? {
        val descriptor = fd
        val remote = stream
        if (descriptor == null && (!exact || remote?.isExactSeekSupported != true)) return null
        val size = descriptor?.statSize ?: remote?.totalLengthBytes ?: 0L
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
        val buffer = ByteArray(SEQUENTIAL_PROBE_CHUNK_BYTES)
        val size = remote.totalLengthBytes
        remote.openAt(0).use { input ->
            while (header.size() < SEQUENTIAL_PROBE_BYTES) {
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
            val openedCache =
                if (trailingIndex && size <= availableCacheBytes(context.cacheDir)) openUnlinkedCache(context) else null
            var length = prefix.size.toLong()
            openedCache.use { initialCache ->
                var cache = initialCache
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
        val memoryClassMb = context.getSystemService(ActivityManager::class.java)?.memoryClass ?: DEFAULT_MEMORY_CLASS_MIB
        return (memoryClassMb.toLong() * BYTES_PER_MIB / CACHE_MEMORY_SHARE).coerceIn(MIN_MEMORY_CACHE_BYTES, MAX_MEMORY_CACHE_BYTES)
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
            networkCachingMs.coerceAtLeast(0).toLong() * PREFETCH_BYTES_PER_MS,
        )

    private fun hasTrailingMovieIndex(header: ByteArray): Boolean {
        val boxes = ByteBuffer.wrap(header)
        if (boxes.remaining() < MP4_BOX_HEADER_BYTES || boxes.getInt(Int.SIZE_BYTES) != MP4_FILE_TYPE) return false
        while (boxes.remaining() >= MP4_BOX_HEADER_BYTES) {
            val start = boxes.position()
            val size32 = boxes.int.toUInt().toLong()
            val type = boxes.int
            val size =
                if (size32 == 1L) {
                    if (boxes.remaining() < Long.SIZE_BYTES) return false
                    boxes.long
                } else {
                    size32
                }
            if (type == MP4_MOVIE_INDEX || type == MP4_MEDIA_DATA) return type == MP4_MEDIA_DATA
            if (size < boxes.position() - start || size > header.size - start) break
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
        fileNameHint: String? = null,
    ): MediaFormat? {
        val extractor = MediaExtractor()
        val format =
            try {
                if (!setMetadataSource(context, extractor, local, prefix)) {
                    null
                } else {
                    containerMime = extractor.metrics.getString(MediaExtractor.MetricsConstants.MIME_TYPE)
                    extractFirstVideoFormat(extractor)
                }
            } catch (_: Exception) {
                null
            } finally {
                extractor.release()
            }
        if (format == null) {
            probeVideoWithFfmpeg(prefix, fileNameHint)
        }
        return format
    }

    private fun extractFirstVideoFormat(extractor: MediaExtractor): MediaFormat? {
        for (index in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(index)
            if (format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") != true) continue
            updateVideoDimensions(format)
            colorDescription = describeColor(format, extractor, index)
            return format
        }
        return null
    }

    private fun probeVideoWithFfmpeg(
        prefix: ByteArray?,
        fileNameHint: String?,
    ) {
        if (!FfmpegLibrary.isAvailable()) return
        val probe = createFfmpegProbeCallback(prefix) ?: return
        probe.use { (callback, seekable) ->
            val handle = FfmpegLibrary.createDemuxer(callback, seekable, fileNameHint)
            if (handle == 0L) return
            try {
                val info = LongArray(FFMPEG_DEMUXER_INFO_SIZE)
                val formatName = FfmpegLibrary.getDemuxerInfo(handle, info)
                if (containerMime.isNullOrBlank()) {
                    containerMime = mapFfmpegFormatNameToContainerMime(formatName)
                }
                val streamCount = info[FFMPEG_IDX_STREAM_COUNT].toInt().coerceAtLeast(0)
                val intInfo = IntArray(FFMPEG_TRACK_INT_SIZE)
                val frameRate = FloatArray(FFMPEG_TRACK_FLOAT_SIZE)
                for (index in 0 until streamCount) {
                    val sampleMime = FfmpegLibrary.getDemuxerTrackMeta(handle, index, intInfo, frameRate) ?: continue
                    if (intInfo[FFMPEG_IDX_TRACK_TYPE] != FFMPEG_TRACK_TYPE_VIDEO) continue
                    videoMime = sampleMime
                    val trc = intInfo[FFMPEG_IDX_COLOR_TRANSFER]
                    if (trc == FFMPEG_COLOR_TRANSFER_ST2084 || trc == FFMPEG_COLOR_TRANSFER_HLG) {
                        hdrSource = true
                    }
                    updateVideoDimensions(
                        rawW = intInfo[FFMPEG_IDX_WIDTH],
                        rawH = intInfo[FFMPEG_IDX_HEIGHT],
                        rotation = intInfo[FFMPEG_IDX_ROTATION],
                        sarW = intInfo[FFMPEG_IDX_SAR_NUM],
                        sarH = intInfo[FFMPEG_IDX_SAR_DEN],
                    )
                    return
                }
            } finally {
                FfmpegLibrary.releaseDemuxer(handle)
            }
        }
    }

    private fun createFfmpegProbeCallback(prefix: ByteArray?): ProbeAvioHandle? {
        val descriptor = fd
        val remote = stream
        return when {
            descriptor != null ->
                descriptor.statSize.takeIf { it > 0L }?.let { size ->
                    ProbeAvioHandle(PreadProbeAvioCallback(descriptor, size), seekable = true)
                }

            prefix != null && prefix.isNotEmpty() ->
                ProbeAvioHandle(ByteArrayProbeAvioCallback(prefix), seekable = true)

            remote != null -> {
                val callback = RemoteProbeAvioCallback(remote)
                ProbeAvioHandle(callback, seekable = remote.isExactSeekSupported, resource = callback)
            }

            else -> null
        }
    }

    private fun setMetadataSource(context: Context, extractor: MediaExtractor, local: Uri?, prefix: ByteArray?): Boolean {
        val descriptor = fd
        when {
            local != null -> {
                context.contentResolver.openFileDescriptor(local, "r")?.use { extractor.setDataSource(it.fileDescriptor) } ?: return false
            }
            descriptor != null -> extractor.setDataSource(descriptorDataSource(descriptor))
            prefix != null -> extractor.setDataSource(prefixDataSource(prefix))
            else -> extractor.setDataSource(checkNotNull(location).toString())
        }
        return true
    }

    private fun prefixDataSource(prefix: ByteArray): MediaDataSource =
        object : MediaDataSource() {
            override fun getSize(): Long = prefix.size.toLong()

            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (size == 0) return 0
                if (position !in 0L until prefix.size.toLong()) return -1
                val count = minOf(size, prefix.size - position.toInt())
                prefix.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
                return count
            }

            override fun close() = Unit
        }

    private fun updateVideoDimensions(format: MediaFormat) {
        updateVideoDimensions(
            rawW = format.getInteger(MediaFormat.KEY_WIDTH, 0),
            rawH = format.getInteger(MediaFormat.KEY_HEIGHT, 0),
            rotation = format.getInteger(MediaFormat.KEY_ROTATION, 0),
            sarW = format.getInteger("sar-width", 0),
            sarH = format.getInteger("sar-height", 0),
        )
    }

    /**
     * 按视频编码尺寸、容器旋转角度及像素宽高比更新缓冲区宽高与显示宽高。
     *
     * @param rawW 视频原始编码宽度。
     * @param rawH 视频原始编码高度。
     * @param rotation 容器声明的顺时针旋转角度（0/90/180/270）。
     * @param sarW 像素宽高比分子，未声明或非法时传 0。
     * @param sarH 像素宽高比分母，未声明或非法时传 0。
     */
    internal fun updateVideoDimensions(
        rawW: Int,
        rawH: Int,
        rotation: Int,
        sarW: Int = 0,
        sarH: Int = 0,
    ) {
        if (rawW <= 0 || rawH <= 0) return
        val rotated = rotation == ROTATION_RIGHT || rotation == ROTATION_LEFT
        videoBufferWidth = if (rotated) rawH else rawW
        videoBufferHeight = if (rotated) rawW else rawH
        val scaledW =
            if (sarW > 0 && sarH > 0) {
                (rawW.toDouble() * sarW / sarH).roundToInt().coerceAtLeast(1)
            } else {
                rawW
            }
        videoDisplayWidth = if (rotated) rawH else scaledW
        videoDisplayHeight = if (rotated) scaledW else rawH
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
            readHevcHdr(info, format, extractor, trackIndex)
        }
        val fields = mutableListOf<String>()
        if (pq2020 && info.known) fields.add("HDR10")
        fields.addAll(listOfNotNull(standard, transfer, range))
        fields.addAll(info.descriptions())
        return fields.joinToString(" · ").ifEmpty { null }
    }

    private fun readHevcHdr(info: HdrStaticMetadata, format: MediaFormat, extractor: MediaExtractor, trackIndex: Int) {
        // 部分 MP4 解复用器只给出 BT.2020/PQ，静态亮度随码流的首个视频同步样本传输。
        try {
            format.getByteBuffer("csd-0")?.takeIf { it.remaining() <= MAX_HDR_SAMPLE_BYTES }?.let(info::readHevc)
            if (info.complete) return
            extractor.selectTrack(trackIndex)
            val size = extractor.sampleSize
            if (size in 1L..MAX_HDR_SAMPLE_BYTES.toLong() && extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                val sample = ByteBuffer.allocate(size.toInt())
                if (extractor.readSampleData(sample, 0) > 0) info.readHevc(sample)
            }
        } catch (_: Exception) {
            // 短前缀或不支持读取样本的来源仍保留解复用器返回的色域与传递函数。
        }
    }

    private fun readHeaderPatch(input: InputStream): MatroskaHeaderPatch? {
        val header = ByteArrayOutputStream()
        val chunk = ByteArray(MATROSKA_PROBE_CHUNK_BYTES)
        while (header.size() < MatroskaHdrMetadata.MAX_HEADER_BYTES) {
            val count = input.read(chunk)
            if (count <= 0) break
            header.write(chunk, 0, count)
            val size = header.size()
            if (size == count && !startsWithEbml(chunk, count)) return null
            if (size >= MATROSKA_PROBE_CHUNK_BYTES && size.countOneBits() == 1) {
                MatroskaHdrMetadata.patch(header.toByteArray(), 0, CICP_BT2020, CICP_PQ)?.let { return it }
            }
        }
        return MatroskaHdrMetadata.patch(header.toByteArray(), 0, CICP_BT2020, CICP_PQ)
    }

    private fun startsWithEbml(chunk: ByteArray, length: Int): Boolean =
        length >= MatroskaFormat.MAX_ID_WIDTH && ByteBuffer.wrap(chunk).getInt(0) == MatroskaFormat.EBML

    private fun localFile(
        context: Context,
        uri: Uri,
        size: Long,
    ) = object : RandomAccessRemoteStream {
        override val totalLengthBytes = size
        override val isExactSeekSupported = true

        override fun openAt(byteOffset: Long): InputStream {
            val handle = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("无法打开本地视频")
            val source = ParcelFileDescriptor.AutoCloseInputStream(handle)
            var ready = false
            try {
                source.channel.position(byteOffset)
                ready = true
                return source
            } finally {
                if (!ready) source.close()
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
                            return if (read(one, 0, 1) == 1) one[0].toUByte().toInt() else -1
                        }

                        override fun skip(n: Long): Long = super.skip(n).also { cursor += it }
                    }
                }
            }
        val server = LoopbackRangeMediaServer(onFailure)
        directStream = served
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

    /**
     * 封装轻量 FFmpeg 容器探针回调及其关联资源生命周期。
     *
     * @property callback 供原生解复用器读写的 AVIO 回调实现。
     * @property seekable 底层探针数据源是否支持随机定位。
     * @property resource 探测结束后需关闭的可选流资源。
     */
    private class ProbeAvioHandle(
        val callback: FfmpegAvioCallback,
        val seekable: Boolean,
        private val resource: Closeable? = null,
    ) : Closeable {
        operator fun component1(): FfmpegAvioCallback = callback

        operator fun component2(): Boolean = seekable

        override fun close() {
            resource?.close()
        }
    }

    /**
     * 通过 POSIX `pread` 为本地或已缓存文件描述符提供只读随机定位探针回调。
     *
     * @param descriptor 可随机读取的只读文件描述符。
     * @param sizeBytes 文件总长度，单位字节。
     */
    private class PreadProbeAvioCallback(
        private val descriptor: ParcelFileDescriptor,
        private val sizeBytes: Long,
    ) : FfmpegAvioCallback {
        private var position = 0L

        override fun read(
            buffer: ByteArray,
            length: Int,
        ): Int {
            if (length <= 0 || position >= sizeBytes) return 0
            val count =
                try {
                    Os.pread(descriptor.fileDescriptor, buffer, 0, length, position)
                } catch (_: Exception) {
                    return -1
                }
            if (count > 0) position += count
            return count
        }

        override fun seek(
            offset: Long,
            whence: Int,
        ): Long {
            if (whence == FFMPEG_WHENCE_SIZE) return sizeBytes
            val next =
                when (whence) {
                    FFMPEG_WHENCE_SET -> offset
                    FFMPEG_WHENCE_CUR -> position + offset
                    FFMPEG_WHENCE_END -> sizeBytes + offset
                    else -> return -1L
                }
            if (next !in 0L..sizeBytes) return -1L
            position = next
            return position
        }
    }

    /**
     * 从内存前缀字节数组读取容器头的轻量探针回调。
     *
     * @param bytes 已预读到内存的媒体头部字节。
     */
    private class ByteArrayProbeAvioCallback(
        private val bytes: ByteArray,
    ) : FfmpegAvioCallback {
        private var position = 0

        override fun read(
            buffer: ByteArray,
            length: Int,
        ): Int {
            if (length <= 0 || position >= bytes.size) return 0
            val count = minOf(length, bytes.size - position)
            bytes.copyInto(buffer, 0, position, position + count)
            position += count
            return count
        }

        override fun seek(
            offset: Long,
            whence: Int,
        ): Long {
            val total = bytes.size.toLong()
            if (whence == FFMPEG_WHENCE_SIZE) return total
            val next =
                when (whence) {
                    FFMPEG_WHENCE_SET -> offset
                    FFMPEG_WHENCE_CUR -> position.toLong() + offset
                    FFMPEG_WHENCE_END -> total + offset
                    else -> return -1L
                }
            if (next !in 0L..total) return -1L
            position = next.toInt()
            return next
        }
    }

    /**
     * 以有界读取预算适配远端随机访问流的容器头探针回调，探测完成后立即释放底层流句柄。
     *
     * @param remote 已打开的远程或分块缓存媒体流。
     */
    private class RemoteProbeAvioCallback(
        private val remote: RandomAccessRemoteStream,
    ) : FfmpegAvioCallback,
        Closeable {
        private var input: InputStream? = null
        private var streamOffset = -1L
        private var position = 0L
        private var remainingBudget = FFMPEG_REMOTE_PROBE_BUDGET_BYTES

        override fun read(
            buffer: ByteArray,
            length: Int,
        ): Int {
            if (length <= 0 || remainingBudget <= 0) return 0
            val total = remote.totalLengthBytes
            if (total in 0..position) return 0
            return try {
                if (input == null || streamOffset != position) {
                    if (position != 0L && !remote.isExactSeekSupported) return 0
                    val previous = input
                    input = null
                    streamOffset = -1L
                    runCatching { previous?.close() }
                    input = remote.openAt(position)
                    streamOffset = position
                }
                val wanted = minOf(length, remainingBudget)
                val read = checkNotNull(input).read(buffer, 0, wanted)
                if (read <= 0) return 0
                position += read
                streamOffset += read
                remainingBudget -= read
                read
            } catch (_: Exception) {
                -1
            }
        }

        override fun seek(
            offset: Long,
            whence: Int,
        ): Long {
            val total = remote.totalLengthBytes
            if (whence == FFMPEG_WHENCE_SIZE) return total
            if (!remote.isExactSeekSupported) return -1L
            val next =
                when (whence) {
                    FFMPEG_WHENCE_SET -> offset
                    FFMPEG_WHENCE_CUR -> position + offset
                    FFMPEG_WHENCE_END -> if (total >= 0L) total + offset else -1L
                    else -> -1L
                }
            val maxPosition = if (total >= 0L) total else Long.MAX_VALUE
            return if (next in 0L..maxPosition) {
                position = next
                position
            } else {
                -1L
            }
        }

        override fun close() {
            val opened = input ?: return
            input = null
            runCatching { opened.close() }
        }
    }

    /**
     * 无上限读取预算的可随机定位远端流 AVIO 回调，供轻量 PTS 扫描与暂停后端按需定位读取局域网流。
     *
     * @param remote 支持精确定位的远端或分块缓存媒体流。
     */
    private class SeekableRemoteAvioCallback(
        private val remote: RandomAccessRemoteStream,
    ) : FfmpegAvioCallback,
        Closeable {
        private var input: InputStream? = null
        private var streamOffset = -1L
        private var position = 0L

        override fun read(
            buffer: ByteArray,
            length: Int,
        ): Int {
            if (length <= 0) return 0
            val total = remote.totalLengthBytes
            if (total in 0..position) return 0
            return try {
                if (input == null || streamOffset != position) {
                    val previous = input
                    input = null
                    streamOffset = -1L
                    runCatching { previous?.close() }
                    input = remote.openAt(position)
                    streamOffset = position
                }
                val read = checkNotNull(input).read(buffer, 0, length)
                if (read <= 0) return 0
                position += read
                streamOffset += read
                read
            } catch (_: Exception) {
                -1
            }
        }

        override fun seek(
            offset: Long,
            whence: Int,
        ): Long {
            val total = remote.totalLengthBytes
            if (whence == FFMPEG_WHENCE_SIZE) return total
            if (!remote.isExactSeekSupported) return -1L
            val next =
                when (whence) {
                    FFMPEG_WHENCE_SET -> offset
                    FFMPEG_WHENCE_CUR -> position + offset
                    FFMPEG_WHENCE_END -> if (total >= 0L) total + offset else -1L
                    else -> return -1L
                }
            val maxPosition = if (total >= 0L) total else Long.MAX_VALUE
            return if (next in 0L..maxPosition) {
                position = next
                position
            } else {
                -1L
            }
        }

        override fun close() {
            val opened = input ?: return
            input = null
            runCatching { opened.close() }
        }
    }

    /**
     * 供轻量 PTS 窗口扫描与暂停解码后端复用的可随机定位 FFmpeg AVIO 回调句柄。
     *
     * @property callback 供原生解复用器读写的 AVIO 回调实现。
     * @property fileNameHint 文件名提示（辅助容器格式探测）。
     * @param resource 使用完毕后需释放的底层文件描述符或流资源。
     */
    internal class SeekableFfmpegAvioHandle(
        val callback: FfmpegAvioCallback,
        val fileNameHint: String?,
        private val resource: Closeable? = null,
    ) : Closeable {
        override fun close() {
            runCatching { resource?.close() }
        }
    }

    /** 限制单个 HEVC 同步样本读取上限、局域网缓存预算并提供 FFmpeg 容器名到标准 MIME 映射。 */
    internal companion object {
        const val MAX_HDR_SAMPLE_BYTES = 4 * 1024 * 1024
        const val DEFAULT_NETWORK_CACHING_MS = 400
        const val MIN_MEMORY_CACHE_BYTES = 16L * 1024 * 1024
        const val MAX_MEMORY_CACHE_BYTES = 48L * 1024 * 1024
        const val MIN_FREE_DISK_RESERVE_BYTES = 1024L * 1024 * 1024

        private val FFMPEG_FORMAT_TO_MIME =
            listOf(
                "mxf" to "application/mxf",
                "asf" to "video/x-ms-asf",
                "avi" to "video/x-msvideo",
                "flv" to "video/x-flv",
                "matroska" to "video/x-matroska",
                "webm" to "video/webm",
                "mpegts" to "video/mp2t",
                "mpeg" to "video/mp2p",
                "ogg" to "application/ogg",
                "mov" to "video/mp4",
                "mp4" to "video/mp4",
            )

        /**
         * 将 FFmpeg `AVInputFormat.name` 映射为播放器统一使用的标准容器 MIME 类型。
         *
         * @param formatName FFmpeg 解复用器返回的格式名（如 `asf`、`mxf`、`matroska,webm`）。
         * @return 对应的标准容器 MIME 类型；无法识别或为空时返回空。
         */
        internal fun mapFfmpegFormatNameToContainerMime(formatName: String?): String? {
            val lower = formatName?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (lower.isEmpty()) return null
            return FFMPEG_FORMAT_TO_MIME.firstOrNull { (token, _) -> lower.contains(token) }?.second
        }
    }
}
