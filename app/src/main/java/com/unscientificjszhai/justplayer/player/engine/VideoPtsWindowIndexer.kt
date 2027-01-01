package com.unscientificjszhai.justplayer.player.engine

import android.content.Context
import android.media.MediaExtractor
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegLibrary

/**
 * 标识一次精确视频样本时间戳（PTS）窗口探测所命中的索引来源。
 */
internal enum class PtsIndexSource {
    /** 由 Android 系统原生 `MediaExtractor` 直接索引。 */
    MEDIA_EXTRACTOR,

    /** `MediaExtractor` 无法识别容器或目标轨时，回退至宿主内置 FFmpeg 零载荷拷贝轻量 PTS 窗口扫描。 */
    FFMPEG_LIGHTWEIGHT,

    /** 两类原生索引源均无法提供该视频轨的精确 PTS（禁用受影响方向，严禁按平均帧率猜测）。 */
    UNAVAILABLE,
}

/**
 * 封装一次视频样本时间戳窗口扫描的结果与实际生效索引来源。
 *
 * @property timestampsUs 区间 `[startUs, endUs)` 内升序排列的视频样本呈现时间戳（微秒，保留重复 PTS 相邻帧）。
 * @property source 本次扫描实际采用的索引来源。
 */
internal data class VideoPtsWindowResult(
    val timestampsUs: List<Long>,
    val source: PtsIndexSource,
)

/**
 * 双源轻量视频样本时间戳（PTS）窗口探测器（阶段 5.1）。
 *
 * 严格遵循“先系统 `MediaExtractor`，不可识别时自动回退至宿主 `FfmpegLibrary` 零载荷拷贝原生窗口扫描”策略；
 * 当两者均无法提取精确 PTS 时明确返回 [PtsIndexSource.UNAVAILABLE] 与空列表，绝不按平均帧率估算帧位置。
 *
 * @param mediaExtractorScanner 优先执行的系统 `MediaExtractor` 窗口扫描函数，失败或无法识别时返回空。
 * @param ffmpegLightweightScanner 回退执行的 FFmpeg 零载荷拷贝轻量扫描函数，失败或不可用时返回空。
 */
internal class VideoPtsWindowIndexer(
    private val mediaExtractorScanner: (startUs: Long, endUs: Long) -> List<Long>?,
    private val ffmpegLightweightScanner: (startUs: Long, endUs: Long) -> List<Long>?,
) {
    /**
     * 探测 `[startUs, endUs)` 窗口内目标视频轨的全部呈现时间戳。
     *
     * @param startUs 窗口起始时间（微秒，包含）。
     * @param endUs 窗口结束时间（微秒，排他）。
     * @return 升序去重的 [VideoPtsWindowResult]；两者均失败时返回空列表与 [PtsIndexSource.UNAVAILABLE]。
     */
    fun scanWindow(
        startUs: Long,
        endUs: Long,
    ): VideoPtsWindowResult {
        if (endUs <= startUs) {
            return VideoPtsWindowResult(emptyList(), PtsIndexSource.UNAVAILABLE)
        }
        val safeStart = startUs.coerceAtLeast(0L)
        val mediaExtractorResult = runCatching { mediaExtractorScanner(safeStart, endUs) }.getOrNull()
        if (!mediaExtractorResult.isNullOrEmpty()) {
            return VideoPtsWindowResult(
                timestampsUs = mediaExtractorResult.sorted(),
                source = PtsIndexSource.MEDIA_EXTRACTOR,
            )
        }
        val ffmpegResult = runCatching { ffmpegLightweightScanner(safeStart, endUs) }.getOrNull()
        if (!ffmpegResult.isNullOrEmpty()) {
            return VideoPtsWindowResult(
                timestampsUs = ffmpegResult.sorted(),
                source = PtsIndexSource.FFMPEG_LIGHTWEIGHT,
            )
        }
        return VideoPtsWindowResult(emptyList(), PtsIndexSource.UNAVAILABLE)
    }

    /** 提供基于生产环境 [PlaybackInput] 构造默认双源 PTS 探测器的工厂方法。 */
    internal companion object {
        private const val MEDIA_EXTRACTOR_TRAILING_MARGIN = 20
        private const val FFMPEG_REORDER_MARGIN_PACKETS = 24
        private const val FFMPEG_MAX_WINDOW_SAMPLES = 4_096
        private const val FFMPEG_DEMUXER_INFO_SIZE = 2
        private const val FFMPEG_TRACK_INT_SIZE = 18
        private const val FFMPEG_TRACK_FLOAT_SIZE = 1
        private const val FFMPEG_TRACK_TYPE_VIDEO = 1

        /**
         * 为指定 [PlaybackInput] 构造双源精确 PTS 窗口探测器，支持本地与全部可精确定位局域网流。
         *
         * @param context 应用上下文。
         * @param source 当前播放媒体源。
         * @param sourceInput 当前已准备好的 [PlaybackInput]。
         * @param videoId 当前选中的视频轨标识。
         * @param videoTrackCount 当前媒体视频轨总数。
         * @return 生产环境 [VideoPtsWindowIndexer] 实例。
         */
        fun forPlaybackInput(
            context: Context,
            source: MediaSource,
            sourceInput: PlaybackInput,
            videoId: String?,
            videoTrackCount: Int,
        ): VideoPtsWindowIndexer =
            VideoPtsWindowIndexer(
                mediaExtractorScanner = { lower, upper ->
                    scanWithMediaExtractor(context, source, sourceInput, videoId, videoTrackCount, lower, upper)
                },
                ffmpegLightweightScanner = { lower, upper ->
                    scanWithFfmpegLightweight(context, source, sourceInput, videoId, videoTrackCount, lower, upper)
                },
            )

        @Suppress("LongParameterList") // 直接封装 MediaExtractor 窗口扫描所需的媒体源与轨道参数。
        private fun scanWithMediaExtractor(
            context: Context,
            source: MediaSource,
            sourceInput: PlaybackInput,
            videoId: String?,
            videoTrackCount: Int,
            lower: Long,
            upper: Long,
        ): List<Long>? {
            val extractor = MediaExtractor()
            return try {
                sourceInput.configureExtractor(context, source, extractor)
                val track = sourceInput.videoTrackIndex(extractor, videoId, videoTrackCount) ?: return null
                extractor.selectTrack(track)
                extractor.seekTo(lower, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val pts = mutableListOf<Long>()
                var trailing = 0
                while (extractor.sampleTime >= 0L) {
                    val time = extractor.sampleTime
                    if (time in lower until upper) {
                        pts.add(time)
                        trailing = 0
                    } else if (time >= upper && ++trailing > MEDIA_EXTRACTOR_TRAILING_MARGIN) {
                        break
                    }
                    if (!extractor.advance()) break
                }
                pts
            } catch (_: Exception) {
                null
            } finally {
                runCatching { extractor.release() }
            }
        }

        @Suppress("LongParameterList") // 直接封装 FFmpeg 零拷贝窗口扫描所需的媒体源与轨道参数。
        private fun scanWithFfmpegLightweight(
            context: Context,
            source: MediaSource,
            sourceInput: PlaybackInput,
            videoId: String?,
            videoTrackCount: Int,
            lower: Long,
            upper: Long,
        ): List<Long>? {
            if (!FfmpegLibrary.isAvailable()) return null
            val handleHolder = sourceInput.createSeekableFfmpegAvioHandle(context, source) ?: return null
            return handleHolder.use { avio ->
                val demuxer = FfmpegLibrary.createDemuxer(avio.callback, seekable = true, fileNameHint = avio.fileNameHint)
                if (demuxer == 0L) return@use null
                try {
                    val streamIdx = resolveFfmpegVideoStreamIndex(demuxer, videoId, videoTrackCount)
                    val scanned =
                        FfmpegLibrary.scanDemuxerVideoPtsWindow(
                            handle = demuxer,
                            videoStreamIndex = streamIdx,
                            startUs = lower,
                            endUs = upper,
                            reorderMarginPackets = FFMPEG_REORDER_MARGIN_PACKETS,
                            maxSamples = FFMPEG_MAX_WINDOW_SAMPLES,
                        )
                    scanned?.toList()
                } finally {
                    FfmpegLibrary.releaseDemuxer(demuxer)
                }
            }
        }

        /**
         * 将宿主选中的视频轨 ID 映射到 FFmpeg 解复用器流索引，未精确匹配时仅在单视频轨下返回 `-1`（自动选最佳视频流）。
         *
         * @param demuxerHandle FFmpeg 解复用器句柄。
         * @param videoId 宿主选中的视频轨标识（如 `video/1`）。
         * @param engineVideoCount 宿主当前媒体视频轨总数。
         * @return 对应的 FFmpeg 流索引或 `-1`。
         */
        internal fun resolveFfmpegVideoStreamIndex(
            demuxerHandle: Long,
            videoId: String?,
            engineVideoCount: Int,
        ): Int {
            val info = LongArray(FFMPEG_DEMUXER_INFO_SIZE)
            FfmpegLibrary.getDemuxerInfo(demuxerHandle, info)
            val streamCount = info[1].toInt().coerceAtLeast(0)
            val videoStreams = mutableListOf<Int>()
            val intInfo = IntArray(FFMPEG_TRACK_INT_SIZE)
            val frameRate = FloatArray(FFMPEG_TRACK_FLOAT_SIZE)
            for (idx in 0 until streamCount) {
                FfmpegLibrary.getDemuxerTrackMeta(demuxerHandle, idx, intInfo, frameRate) ?: continue
                if (intInfo[0] == FFMPEG_TRACK_TYPE_VIDEO) {
                    videoStreams += idx
                }
            }
            if (videoStreams.size <= 1 && engineVideoCount <= 1) {
                return videoStreams.singleOrNull() ?: -1
            }
            val parsedId = videoId?.substringAfter("video/", "")?.toIntOrNull()
            if (parsedId != null) {
                if (parsedId in videoStreams) return parsedId
                val oneBased = parsedId - 1
                if (oneBased in videoStreams.indices) return videoStreams[oneBased]
            }
            return videoStreams.firstOrNull() ?: -1
        }
    }
}
