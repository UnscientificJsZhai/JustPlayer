package com.unscientificjszhai.justplayer.data.playback

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaDetailsInfo
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.MediaInfoRepository
import com.unscientificjszhai.justplayer.player.engine.TrackMetadataFormatter
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegAvioCallback
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegLibrary
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

private const val DEMUXER_INFO_SIZE = 2
private const val IDX_INFO_DURATION_US = 0
private const val IDX_INFO_STREAM_COUNT = 1
private const val TRACK_INT_INFO_SIZE = 10
private const val TRACK_FLOAT_INFO_SIZE = 1
private const val TRACK_TYPE_VIDEO = 1
private const val TRACK_TYPE_AUDIO = 2
private const val TRACK_TYPE_TEXT = 3
private const val IDX_TRACK_TYPE = 0
private const val IDX_WIDTH = 1
private const val IDX_HEIGHT = 2
private const val IDX_SAMPLE_RATE = 4
private const val IDX_CHANNELS = 5
private const val IDX_BIT_RATE = 9
private const val IDX_FPS = 0
private const val WHENCE_SET = 0
private const val WHENCE_CUR = 1
private const val WHENCE_END = 2
private const val WHENCE_SIZE = 3
private const val MICROS_PER_MILLI = 1_000L
private const val REMOTE_BLOCK_BYTES = 128 * 1024
private const val REMOTE_PROBE_BUDGET_BYTES = 8 * 1024 * 1024

/**
 * 复用原生 FFmpeg 解复用器与系统 `MediaMetadataRetriever` 探测本地及局域网视频的容器和轨道详情。
 *
 * @param context 访问本地视频 URI 与元数据读取器的上下文。
 * @param lanBrowser 用于打开局域网远程随机访问流的仓库。
 * @param io 执行文件读取与元数据解析的调度器。
 */
@Singleton
@OptIn(UnstableApi::class)
class FfmpegMediaInfoRepository
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val lanBrowser: LanFileBrowserRepository,
        @param:IoDispatcher private val io: CoroutineDispatcher,
    ) : MediaInfoRepository {
        override suspend fun inspect(
            source: MediaSource,
            locationHint: String?,
        ): MediaDetailsInfo =
            withContext(io) {
                val base =
                    MediaDetailsInfo(
                        displayName = source.displayName,
                        location = locationHint ?: defaultLocation(source),
                        sizeBytes = source.signature.sizeBytes,
                        lastModifiedEpochMs = source.signature.lastModifiedEpochMs,
                        durationMs = (source as? MediaSource.LocalVideo)?.durationMs?.takeIf { it > 0L },
                    )
                val probed =
                    if (FfmpegLibrary.isAvailable()) {
                        try {
                            probeWithFfmpeg(source, base)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            null
                        }
                    } else {
                        null
                    }
                val merged = probed ?: base
                val needsFallback = merged.durationMs == null || (merged.videoTracks.isEmpty() && merged.audioTracks.isEmpty())
                if (needsFallback && source is MediaSource.LocalVideo) {
                    runCatching { enrichWithRetriever(source.playbackUri.toUri(), merged) }.getOrDefault(merged)
                } else {
                    merged
                }
            }

        private suspend fun probeWithFfmpeg(
            source: MediaSource,
            base: MediaDetailsInfo,
        ): MediaDetailsInfo? =
            when (source) {
                is MediaSource.LocalVideo -> probeLocalWithFfmpeg(source, base)
                is MediaSource.LanVideo -> probeLanWithFfmpeg(source, base)
            }

        private fun probeLocalWithFfmpeg(
            video: MediaSource.LocalVideo,
            base: MediaDetailsInfo,
        ): MediaDetailsInfo? {
            val uri = video.playbackUri.toUri()
            val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            if (pfd != null) {
                pfd.use { descriptor ->
                    val stat = runCatching { Os.fstat(descriptor.fileDescriptor) }.getOrNull()
                    if (stat != null && OsConstants.S_ISREG(stat.st_mode)) {
                        val callback = LocalPreadAvioCallback(descriptor, stat.st_size)
                        return readDemuxerDetails(callback, seekable = true, fileNameHint = video.displayName, base = base)
                    }
                }
            }
            val input = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull() ?: return null
            return input.use { stream ->
                val callback = SequentialStreamAvioCallback(stream)
                readDemuxerDetails(callback, seekable = false, fileNameHint = video.displayName, base = base)
            }
        }

        private suspend fun probeLanWithFfmpeg(
            video: MediaSource.LanVideo,
            base: MediaDetailsInfo,
        ): MediaDetailsInfo? {
            val node =
                LanRemoteNode(
                    relativePath = video.relativePath,
                    name = video.displayName,
                    directory = false,
                    sizeBytes = video.signature.sizeBytes,
                    lastModifiedEpochMs = video.signature.lastModifiedEpochMs,
                    createdAtEpochMs = video.createdAtEpochMs,
                )
            val coroutineContext = currentCoroutineContext()
            return lanBrowser.open(video.serverId, node).use { remote ->
                RemoteStreamAvioCallback(remote, io) { coroutineContext.ensureActive() }.use { callback ->
                    val details =
                        readDemuxerDetails(
                            callback = callback,
                            seekable = remote.isExactSeekSupported,
                            fileNameHint = video.displayName,
                            base = base,
                        )
                    coroutineContext.ensureActive()
                    details
                }
            }
        }

        private fun readDemuxerDetails(
            callback: FfmpegAvioCallback,
            seekable: Boolean,
            fileNameHint: String,
            base: MediaDetailsInfo,
        ): MediaDetailsInfo? {
            val handle = FfmpegLibrary.createDemuxer(callback, seekable, fileNameHint)
            if (handle == 0L) return null
            try {
                val info = LongArray(DEMUXER_INFO_SIZE)
                val formatName = FfmpegLibrary.getDemuxerInfo(handle, info)
                val durationMs = info[IDX_INFO_DURATION_US].takeIf { it > 0L }?.div(MICROS_PER_MILLI) ?: base.durationMs
                val streamCount = info[IDX_INFO_STREAM_COUNT].toInt().coerceAtLeast(0)
                val buckets = TrackBuckets()
                val intInfo = IntArray(TRACK_INT_INFO_SIZE)
                val frameRate = FloatArray(TRACK_FLOAT_INFO_SIZE)
                for (index in 0 until streamCount) {
                    val mime = FfmpegLibrary.getDemuxerTrackMeta(handle, index, intInfo, frameRate) ?: continue
                    val language = FfmpegLibrary.getDemuxerTrackLanguage(handle, index)
                    collectTrackSummary(mime, language, intInfo, frameRate[IDX_FPS], buckets)
                }
                return base.copy(
                    durationMs = durationMs,
                    containerFormat = formatContainerName(formatName, fileNameHint),
                    videoTracks = buckets.videos,
                    audioTracks = buckets.audios,
                    subtitleTracks = buckets.subtitles,
                )
            } finally {
                FfmpegLibrary.releaseDemuxer(handle)
            }
        }

        private fun collectTrackSummary(
            mime: String,
            language: String?,
            intInfo: IntArray,
            fps: Float,
            buckets: TrackBuckets,
        ) {
            val builder = Format.Builder().setSampleMimeType(mime)
            if (!language.isNullOrBlank()) builder.setLanguage(language)
            if (intInfo[IDX_BIT_RATE] > 0) builder.setAverageBitrate(intInfo[IDX_BIT_RATE])
            when (intInfo[IDX_TRACK_TYPE]) {
                TRACK_TYPE_VIDEO -> {
                    if (intInfo[IDX_WIDTH] > 0) builder.setWidth(intInfo[IDX_WIDTH])
                    if (intInfo[IDX_HEIGHT] > 0) builder.setHeight(intInfo[IDX_HEIGHT])
                    if (fps > 0f) builder.setFrameRate(fps)
                    TrackMetadataFormatter.formatVideoMetadata(builder.build())?.let(buckets.videos::add)
                }

                TRACK_TYPE_AUDIO -> {
                    if (intInfo[IDX_SAMPLE_RATE] > 0) builder.setSampleRate(intInfo[IDX_SAMPLE_RATE])
                    if (intInfo[IDX_CHANNELS] > 0) builder.setChannelCount(intInfo[IDX_CHANNELS])
                    TrackMetadataFormatter.formatAudioMetadata(builder.build())?.let(buckets.audios::add)
                }

                TRACK_TYPE_TEXT -> {
                    TrackMetadataFormatter.formatEmbeddedSubtitleMetadata(builder.build())?.let(buckets.subtitles::add)
                }
            }
        }

        /**
         * 收集单次解复用探测得到的视频、音频和内置字幕轨道摘要列表。
         *
         * @property videos 视频轨摘要集合。
         * @property audios 音频轨摘要集合。
         * @property subtitles 内置字幕轨摘要集合。
         */
        private class TrackBuckets(
            val videos: MutableList<String> = mutableListOf(),
            val audios: MutableList<String> = mutableListOf(),
            val subtitles: MutableList<String> = mutableListOf(),
        )

        private fun enrichWithRetriever(
            uri: Uri,
            current: MediaDetailsInfo,
        ): MediaDetailsInfo =
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(context, uri)
                val duration =
                    current.durationMs
                        ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0L }
                val mime = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val fps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull() ?: 0f
                val fallbackVideos =
                    if (current.videoTracks.isEmpty() && width > 0 && height > 0) {
                        val format =
                            Format
                                .Builder()
                                .setWidth(width)
                                .setHeight(height)
                                .apply { if (fps > 0f) setFrameRate(fps) }
                                .build()
                        listOfNotNull(TrackMetadataFormatter.formatVideoMetadata(format))
                    } else {
                        current.videoTracks
                    }
                current.copy(
                    durationMs = duration,
                    containerFormat = current.containerFormat ?: mime?.takeIf(String::isNotBlank),
                    videoTracks = fallbackVideos,
                )
            }

        private fun defaultLocation(source: MediaSource): String =
            when (source) {
                is MediaSource.LocalVideo -> {
                    val id = source.canonicalIdentity
                    if (id != null) {
                        val volume = if (id.normalizedVolumeId == "primary") "内置存储" else id.normalizedVolumeId.uppercase(Locale.ROOT)
                        listOf(volume, id.normalizedRelativeDir, id.fileName).filter(String::isNotEmpty).joinToString("/")
                    } else {
                        source.playbackUri
                    }
                }

                is MediaSource.LanVideo -> {
                    source.relativePath
                }
            }

        private fun formatContainerName(
            rawFormatName: String?,
            fileNameHint: String,
        ): String? {
            val normalized = rawFormatName?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val matched =
                when {
                    "matroska" in normalized || "webm" in normalized -> "Matroska / WebM"
                    "mp4" in normalized || "mov" in normalized || "m4a" in normalized -> "MP4 / QuickTime"
                    "mpegts" in normalized -> "MPEG-TS"
                    "avi" in normalized -> "AVI"
                    "flv" in normalized -> "FLV"
                    "asf" in normalized -> "ASF / WMV"
                    "mxf" in normalized -> "MXF"
                    "ogg" in normalized -> "Ogg"
                    normalized.isNotEmpty() -> normalized.uppercase(Locale.ROOT)
                    else -> fileNameHint.substringAfterLast('.', "").uppercase(Locale.ROOT).ifEmpty { null }
                }
            return matched
        }

        /**
         * 通过 POSIX `pread` 为本地普通文件描述符提供随机定位字节流回调。
         *
         * @param descriptor 已打开的只读文件描述符。
         * @param sizeBytes 文件总长度，单位为字节。
         */
        private class LocalPreadAvioCallback(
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
                if (whence == WHENCE_SIZE) return sizeBytes
                val next =
                    when (whence) {
                        WHENCE_SET -> offset
                        WHENCE_CUR -> position + offset
                        WHENCE_END -> sizeBytes + offset
                        else -> return -1L
                    }
                if (next < 0L || next > sizeBytes) return -1L
                position = next
                return position
            }
        }

        /**
         * 仅支持顺序读取的本地输入流回调，用于无法获取普通文件描述符的内容源。
         *
         * @param stream 待顺序读取的输入流。
         */
        private class SequentialStreamAvioCallback(
            private val stream: InputStream,
        ) : FfmpegAvioCallback {
            override fun read(
                buffer: ByteArray,
                length: Int,
            ): Int =
                try {
                    stream.read(buffer, 0, length).coerceAtLeast(0)
                } catch (_: IOException) {
                    -1
                }

            override fun seek(
                offset: Long,
                whence: Int,
            ): Long = -1L
        }

        /**
         * 以分块内存缓存适配局域网远程随机访问流供 FFmpeg 解复用器解析头部与轨道元数据。
         *
         * @param remote 已打开的远程文件流。
         * @param io 执行网络读取的调度器。
         * @param checkActive 检查外层协程是否仍然活跃的回调。
         */
        private class RemoteStreamAvioCallback(
            private val remote: RandomAccessRemoteStream,
            private val io: CoroutineDispatcher,
            private val checkActive: () -> Unit,
        ) : FfmpegAvioCallback,
            Closeable {
            private val blocks = mutableMapOf<Long, ByteArray>()
            private var input: InputStream? = null
            private var nextOffset = -1L
            private var position = 0L
            private var remainingBudget = REMOTE_PROBE_BUDGET_BYTES

            override fun read(
                buffer: ByteArray,
                length: Int,
            ): Int {
                if (length <= 0) return 0
                val total = remote.totalLengthBytes
                if (total in 0..position) return 0
                return try {
                    runBlocking(io) {
                        var copied = 0
                        while (copied < length) {
                            checkActive()
                            val current = position + copied
                            if (total in 0..current) break
                            val start = current / REMOTE_BLOCK_BYTES * REMOTE_BLOCK_BYTES
                            val block = blocks[start] ?: fetchBlock(start).also { blocks[start] = it }
                            val offsetInBlock = (current - start).toInt()
                            if (offsetInBlock >= block.size) break
                            val count = minOf(length - copied, block.size - offsetInBlock)
                            block.copyInto(buffer, copied, offsetInBlock, offsetInBlock + count)
                            copied += count
                        }
                        position += copied
                        copied
                    }
                } catch (_: Exception) {
                    -1
                }
            }

            override fun seek(
                offset: Long,
                whence: Int,
            ): Long {
                val total = remote.totalLengthBytes
                if (whence == WHENCE_SIZE) return total
                if (!remote.isExactSeekSupported) return -1L
                val next =
                    when (whence) {
                        WHENCE_SET -> offset
                        WHENCE_CUR -> position + offset
                        WHENCE_END -> if (total >= 0L) total + offset else -1L
                        else -> -1L
                    }
                val valid = next >= 0L && (total < 0L || next <= total)
                return if (valid) {
                    position = next
                    position
                } else {
                    -1L
                }
            }

            private fun fetchBlock(start: Long): ByteArray {
                if (remainingBudget <= 0) throw IOException("已达到远程媒体信息探测读取上限")
                if (nextOffset != start || input == null) {
                    if (start != 0L && !remote.isExactSeekSupported) throw IOException("远程流不支持随机定位")
                    input?.close()
                    input = remote.openAt(start)
                    nextOffset = start
                }
                val total = remote.totalLengthBytes
                val wanted = if (total >= 0L) minOf(REMOTE_BLOCK_BYTES.toLong(), total - start).toInt() else REMOTE_BLOCK_BYTES
                val block = ByteArray(minOf(remainingBudget, wanted))
                var used = 0
                while (used < block.size) {
                    checkActive()
                    val n = checkNotNull(input).read(block, used, block.size - used)
                    if (n <= 0) break
                    used += n
                    nextOffset += n
                    remainingBudget -= n
                }
                return if (used == block.size) block else block.copyOf(used)
            }

            override fun close() {
                val opened = input ?: return
                input = null
                runCatching { runBlocking(io) { opened.close() } }
            }
        }
    }
