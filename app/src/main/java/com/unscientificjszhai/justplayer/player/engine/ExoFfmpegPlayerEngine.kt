package com.unscientificjszhai.justplayer.player.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.MediaExtractor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Display
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.SeekMap
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.core.withOperationFailure
import com.unscientificjszhai.justplayer.data.lan.bridge.SegmentedRemoteStreamCache
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.LanAccessIssue
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResolveResumeActionUseCase
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegContainerExtractor
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegLibrary
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge
import com.unscientificjszhai.justplayer.player.ffmpeg.SoftwareFrameRenderResult
import com.unscientificjszhai.justplayer.player.plugin.AudioRoutingPolicy
import com.unscientificjszhai.justplayer.player.plugin.DecoderBackendId
import com.unscientificjszhai.justplayer.player.plugin.DecoderRouter
import com.unscientificjszhai.justplayer.player.plugin.PluginAudioActiveState
import com.unscientificjszhai.justplayer.player.plugin.PluginAudioRenderer
import com.unscientificjszhai.justplayer.player.plugin.PluginAudioSessionOpener
import com.unscientificjszhai.justplayer.player.plugin.PluginComponentId
import com.unscientificjszhai.justplayer.player.plugin.PluginInvalidationListener
import com.unscientificjszhai.justplayer.player.plugin.PluginLabelSanitizer
import com.unscientificjszhai.justplayer.player.plugin.PluginMemoryBudgetGuard
import com.unscientificjszhai.justplayer.player.plugin.PluginPreferenceCodec
import com.unscientificjszhai.justplayer.player.plugin.PluginRegistryManager
import com.unscientificjszhai.justplayer.player.plugin.PluginRuntimeCoordinator
import com.unscientificjszhai.justplayer.player.plugin.PluginSharedBufferPool
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoActiveState
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoRenderer
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoSessionMetrics
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoSessionOpener
import com.unscientificjszhai.justplayer.player.plugin.SoftwareVideoFrameSink
import com.unscientificjszhai.justplayer.player.plugin.ValidatedPluginVideoFrame
import com.unscientificjszhai.justplayer.player.plugin.VideoRoutingPolicy
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.charset.Charset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.cancel as cancelScope

private const val MICROS_PER_MILLISECOND = 1_000L
private const val PAUSED_FRAME_TOLERANCE_US = 1_500L
private const val FORWARD_SAMPLE_WINDOW_US = 1_000_000L
private const val SAMPLE_PROBE_RADIUS_US = 500_000L
private const val MIN_PLAYBACK_SPEED = 0.25f
private const val MAX_PLAYBACK_SPEED = 4f
private const val NATIVE_POSITION_TOLERANCE_MS = 250L
private const val MIN_BUFFER_FLOOR_MS = 1_500
private const val MAX_BUFFER_FLOOR_MS = 30_000
private const val MIN_PLAYBACK_BUFFER_MS = 50
private const val MIN_REBUFFER_MS = 100
private const val BUFFER_MAX_PLAYBACK_MS = 15_000
private const val BUFFER_MAX_REBUFFER_MS = 20_000
private const val PROGRESS_POLL_INTERVAL_MS = 50L
private const val BUFFERING_FULL_PERCENT = 100f
private const val SAR_SCALE_DENOMINATOR = 1_000
private const val MIN_VIDEO_ZOOM = 0.25f
private const val MAX_VIDEO_ZOOM = 4.0f
private const val SCRUB_SEEK_THROTTLE_MS = 50L
private const val EXTERNAL_AUDIO_WAIT_MS = 4_000L
private const val CACHE_ANCHOR_UPDATE_INTERVAL_MS = 250L
private const val BUFFERED_RANGES_REFRESH_MS = 500L
private const val BUFFERED_RANGES_POSITION_TOLERANCE_MS = 1_000L

/**
 * 记录最近一次进度条已缓存区间的计算结果，供 50 ms 进度轮询节流复用。
 *
 * @property cache 计算时使用的分块缓存实例，顺序流或无缓存时为空。
 * @property positionMs 计算时的播放位置，单位毫秒。
 * @property durationMs 计算时的媒体总时长，单位毫秒。
 * @property computedAtMs 计算时刻，取自 `SystemClock.elapsedRealtime()`。
 * @property ranges 计算得到的已缓存时间区间。
 */
private data class BufferedRangesSnapshot(
    val cache: SegmentedRemoteStreamCache?,
    val positionMs: Long,
    val durationMs: Long,
    val computedAtMs: Long,
    val ranges: List<LongRange>,
)

/** 软件音量基准百分比，100 表示不额外放大也不衰减。 */
internal const val UNITY_VOLUME_PERCENT = 100

/**
 * 封装混合编解码路由中的解码器分类、静默热回退条件、音频下混检测及管线信息格式化逻辑。
 */
internal object HybridDecodePolicy {
    /** OpenGL ES 2.0 渲染路径展示文本。 */
    internal const val RENDER_PATH_OPENGL = "OpenGL ES 2.0"

    /** Android SurfaceControl 硬件直出路径展示文本。 */
    internal const val RENDER_PATH_DIRECT_SURFACE = "Android Surface 直出"

    private const val STEREO_CHANNEL_COUNT = 2
    private val SOFTWARE_DECODER_TOKENS =
        listOf("FFmpeg", "JustPlayerFfmpeg", "c2.android.", "OMX.google.", "goldfish", "ranchu")

    /** 触发硬件优先模式下静默会话热回退的视频解码错误码集合。 */
    internal val SILENT_FALLBACK_ERROR_CODES =
        setOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        )

    /**
     * 判断解码器名称是否属于本应用的 FFmpeg 软解器。
     *
     * @param decoderName `AnalyticsListener` 上报的解码器名称。
     * @return 为 FFmpeg 软解器时返回真。
     */
    internal fun isFfmpegDecoderName(decoderName: String?): Boolean {
        val name = decoderName?.trim().orEmpty()
        return name.startsWith("FFmpeg", ignoreCase = true) ||
            name.startsWith("JustPlayerFfmpeg", ignoreCase = true)
    }

    /**
     * 判断解码器名称是否属于第三方隔离解码器插件。
     *
     * @param decoderName `AnalyticsListener` 或插件渲染器上报的解码器名称。
     * @return 为插件解码器时返回真。
     */
    internal fun isPluginDecoderName(decoderName: String?): Boolean =
        decoderName?.trim().orEmpty().startsWith("Plugin (", ignoreCase = true)

    /**
     * 判断视频解码器名称是否属于真实芯片硬件解码器。
     *
     * @param decoderName `AnalyticsListener` 上报的视频解码器名称。
     * @return 名称非空且不含 FFmpeg、系统软解及模拟器前缀时返回真。
     */
    internal fun isHardwareVideoDecoderName(decoderName: String?): Boolean {
        val name = decoderName?.trim().orEmpty()
        return name.isNotEmpty() && SOFTWARE_DECODER_TOKENS.none { token -> name.contains(token, ignoreCase = true) }
    }

    /**
     * 判断当前播放异常是否应触发「硬件优先」模式下的当前会话静默软解热回退。
     *
     * @param effectiveMode 当前会话生效的主解码模式。
     * @param alreadyFallbackActive 当前会话是否已经触发过软解回退。
     * @param isRendererError 异常是否属于 `ExoPlaybackException.TYPE_RENDERER`。
     * @param isVideoRenderer 异常来源是否为视频渲染器。
     * @param isFfmpegRenderer 异常来源是否已为 FFmpeg 渲染器。
     * @param errorCode Media3 [PlaybackException.errorCode]。
     * @return 应原位重建软解管线且不改用户档位、不弹窗提示时返回真。
     */
    internal fun shouldTriggerSilentVideoFallback(
        effectiveMode: VideoDecodeMode,
        alreadyFallbackActive: Boolean,
        isRendererError: Boolean,
        isVideoRenderer: Boolean,
        isFfmpegRenderer: Boolean,
        errorCode: Int,
    ): Boolean {
        if (effectiveMode != VideoDecodeMode.HARDWARE_PREFER || alreadyFallbackActive) return false
        if (!isRendererError || !isVideoRenderer || isFfmpegRenderer) return false
        return errorCode in SILENT_FALLBACK_ERROR_CODES
    }

    /**
     * 解析当前视频渲染路径的可读名称。
     *
     * @param hasActiveVideoDecoder 是否已初始化活跃视频解码器。
     * @param audioOnly 当前是否处于仅音频播放状态。
     * @param useOpenGl 当前视频表面是否运行于 OpenGL ES 2 管线。
     * @return 对应的渲染路径文案；无活跃视频输出时返回空。
     */
    internal fun resolveVideoRenderPath(
        hasActiveVideoDecoder: Boolean,
        audioOnly: Boolean,
        useOpenGl: Boolean,
    ): String? =
        if (!hasActiveVideoDecoder || audioOnly) {
            null
        } else if (useOpenGl) {
            RENDER_PATH_OPENGL
        } else {
            RENDER_PATH_DIRECT_SURFACE
        }

    /**
     * 判定当前音频输出是否由多声道经 ITU-R BS.775 下混为立体声（涵盖内置 FFmpeg 原生下混与宿主统一下混处理器）。
     *
     * @param audioIsFfmpeg 当前音频解码器是否为 FFmpeg 软解。
     * @param sourceChannels 源音频轨声道数。
     * @param outputChannels 实际输出到 AudioTrack 的声道数。
     * @param hostDownmixActive 宿主 [HostStereoDownmixAudioProcessor] 是否正在对当前流执行统一下混。
     * @return 多声道音轨被下混输出为 2 声道时返回真。
     */
    internal fun resolveAudioStereoDownmixed(
        audioIsFfmpeg: Boolean,
        sourceChannels: Int,
        outputChannels: Int,
        hostDownmixActive: Boolean = false,
    ): Boolean =
        hostDownmixActive ||
            (audioIsFfmpeg && sourceChannels > STEREO_CHANNEL_COUNT && outputChannels == STEREO_CHANNEL_COUNT)

    /**
     * 解析单会话重建播放器（如切换解码模式或刷新管线设置）时应保留的起始位置，单位毫秒。
     *
     * 当独立的逐帧预览画面可见时，优先采用 [visibleFrameUs]（已呈现帧时间戳），避免回退到
     * 进入逐帧模式前 ExoPlayer 的旧时钟位置。
     *
     * @param visibleFrameUs 逐帧预览或单帧暂停画面可见时的当前帧时间戳（微秒），不可见时传空。
     * @param pausedSeekMs 暂停态尚未落盘的手动定位目标位置，单位毫秒。
     * @param exoPositionMs 底层 ExoPlayer 当前回报的播放位置，单位毫秒。
     * @param confirmedPositionMs 状态流中已确认的输出位置，单位毫秒。
     * @param statePositionMs 状态流中当前展示的界面位置，单位毫秒。
     * @return 用于重建播放器的目标位置（非负毫秒）。
     */
    internal fun resolveSessionRebuildPositionMs(
        visibleFrameUs: Long?,
        pausedSeekMs: Long?,
        exoPositionMs: Long?,
        confirmedPositionMs: Long?,
        statePositionMs: Long,
    ): Long {
        if (visibleFrameUs != null) {
            return (visibleFrameUs / MICROS_PER_MILLISECOND).coerceAtLeast(0L)
        }
        if (pausedSeekMs != null) {
            return pausedSeekMs.coerceAtLeast(0L)
        }
        return exoPositionMs?.takeIf { it > 0L }
            ?: confirmedPositionMs
            ?: statePositionMs.coerceAtLeast(0L)
    }

    /**
     * 判断当前媒体输入在指定播放位置是否支持无损重建播放器会话。
     *
     * 对于仅支持顺序读取且无完整本地缓存的远端流（[canResume] 为假），一旦播放位置大于零，
     * 重建会话无法恢复至原位置，必须禁止静默重建以免触发播放失败。
     *
     * @param canResume 媒体输入是否支持按非零偏移恢复读取。
     * @param positionMs 目标重建位置，单位毫秒。
     * @return 可安全重建会话且不中断播放时返回真。
     */
    internal fun canRebuildSessionAtPosition(
        canResume: Boolean,
        positionMs: Long,
    ): Boolean = canResume || positionMs <= 0L

    /**
     * 解析当前视频色彩输出路径规范文案（区分系统硬解 HDR 直出、软件 OpenGL 渲染与插件 10-bit 色调映射）。
     *
     * @param hasActiveVideoDecoder 是否已激活视频解码器。
     * @param audioOnly 是否为仅音频播放模式。
     * @param videoIsHardware 当前是否使用硬件加速视频解码器。
     * @param videoIsPlugin 当前是否使用第三方视频解码插件。
     * @param hdrContent 源视频是否携带 PQ / HLG 高动态范围传递特性（不含 10-bit SDR）。
     * @param useOpenGl 当前视频是否走 OpenGL ES 2.0 渲染。
     * @return 规范色彩输出路径文案；无视频输出时返回空。
     */
    internal fun resolveVideoColorOutputPath(
        hasActiveVideoDecoder: Boolean,
        audioOnly: Boolean,
        videoIsHardware: Boolean,
        videoIsPlugin: Boolean,
        hdrContent: Boolean,
        useOpenGl: Boolean,
    ): String? {
        if (!hasActiveVideoDecoder || audioOnly) return null
        return when {
            videoIsPlugin && hdrContent -> "插件 10-bit 解码 · 宿主 SDR 色调映射"
            videoIsPlugin -> "插件解码 · OpenGL ES 2.0 SDR"
            videoIsHardware && hdrContent && !useOpenGl -> "系统硬解 HDR 直出"
            hdrContent && useOpenGl -> "宿主 OpenGL ES 2.0 · SDR 色调映射"
            useOpenGl -> "OpenGL ES 2.0 · SDR 输出"
            else -> "Android Surface 直出"
        }
    }

    /**
     * 将 [ActiveDecoderInfo] 格式化为「媒体信息」面板展示的当前解码管线明细行。
     *
     * 分开展示源编码、实际解码器、插件版本、PCM 格式、宿主立体声下混状态、色彩输出路径与脱敏回退原因；
     * 等待首块有效输出时明确标示“准备中”。
     *
     * @param info 当前会话实时追踪的解码器与渲染后端信息。
     * @return 带标题的明细文本行列表；音视频解码器均未初始化时返回空列表。
     */
    internal fun formatDecoderPipelineLines(info: ActiveDecoderInfo): List<String> {
        val lines = mutableListOf<String>()
        info.videoSourceCodec?.takeIf(String::isNotBlank)?.let { codec ->
            lines += "视频源编码：$codec"
        }
        if (info.videoPreparing && !info.videoDecoderName.isNullOrBlank()) {
            lines += "视频解码：${info.videoDecoderName}（准备中…）"
        } else {
            info.videoDecoderName?.takeIf(String::isNotBlank)?.let { decoderName ->
                if (info.videoIsPlugin || isPluginDecoderName(decoderName)) {
                    val versionSuffix = info.videoPluginVersion?.takeIf(String::isNotBlank)?.let { " · 插件版本 $it" }.orEmpty()
                    val pixSuffix = info.videoPixelFormatLabel?.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
                    val colorSuffix = info.videoColorInfoLabel?.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
                    val renderSuffix = info.videoRenderPath?.let { " · 渲染：$it" }.orEmpty()
                    lines += "视频解码：$decoderName$versionSuffix$pixSuffix$colorSuffix$renderSuffix"
                } else {
                    val typeLabel =
                        when {
                            info.videoIsHardware -> "硬件加速"
                            isFfmpegDecoderName(decoderName) -> "FFmpeg 软件解码"
                            else -> "软件解码"
                        }
                    val fallbackSuffix = if (info.autoFallbackTriggered) "（已自动退避）" else ""
                    val renderSuffix = info.videoRenderPath?.let { " · 渲染：$it" }.orEmpty()
                    lines += "视频解码：$decoderName · $typeLabel$fallbackSuffix$renderSuffix"
                }
            }
        }
        info.videoColorOutputPath?.takeIf(String::isNotBlank)?.let { colorPath ->
            lines += "色彩输出路径：$colorPath"
        }
        info.videoFallbackReason?.takeIf(String::isNotBlank)?.let { reason ->
            lines += "视频回退原因：$reason"
        }
        info.audioSourceCodec?.takeIf(String::isNotBlank)?.let { codec ->
            lines += "音频源编码：$codec"
        }
        if (info.audioPreparing && !info.audioDecoderName.isNullOrBlank()) {
            lines += "音频解码：${info.audioDecoderName}（准备中…）"
        } else {
            info.audioDecoderName?.takeIf(String::isNotBlank)?.let { decoderName ->
                val pcmLabel = if (info.audioOutputFloat) "32-bit Float PCM" else "16-bit PCM"
                val downmixLabel =
                    when {
                        info.audioStereoDownmixed && info.audioIsPlugin -> "宿主 ITU 立体声下混"
                        info.audioStereoDownmixed -> "ITU 立体声下混"
                        else -> "原生声道输出"
                    }
                val versionSuffix = info.audioPluginVersion?.takeIf(String::isNotBlank)?.let { " · 插件版本 $it" }.orEmpty()
                lines += "音频解码：$decoderName$versionSuffix · $pcmLabel · $downmixLabel"
            }
        }
        info.audioFallbackReason?.takeIf(String::isNotBlank)?.let { reason ->
            lines += "音频回退原因：$reason"
        }
        if (lines.isEmpty()) return emptyList()
        return listOf("当前解码管线：") + lines
    }
}

private val EXTENSION_TO_CONTAINER_MIME =
    mapOf(
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "m4a" to "audio/mp4",
        "mkv" to "video/x-matroska",
        "webm" to "video/webm",
        "ts" to "video/mp2t",
        "m2ts" to "video/mp2t",
        "mts" to "video/mp2t",
        "mpg" to "video/mp2p",
        "mpeg" to "video/mp2p",
        "avi" to "video/x-msvideo",
        "flv" to "video/x-flv",
        "mxf" to "application/mxf",
        "asf" to "video/x-ms-asf",
        "wmv" to "video/x-ms-asf",
        "ogg" to "application/ogg",
        "ogv" to "application/ogg",
        "mov" to "video/quicktime",
        "3gp" to "video/3gpp",
    )

private val CONTAINER_MIME_LABELS =
    mapOf(
        "video/mp4" to "MP4",
        "audio/mp4" to "MP4",
        "application/mp4" to "MP4",
        "video/x-matroska" to "Matroska",
        "audio/x-matroska" to "Matroska",
        "video/webm" to "WebM",
        "audio/webm" to "WebM",
        "video/mp2t" to "MPEG-TS",
        "video/mp2p" to "MPEG-PS",
        "video/mpeg" to "MPEG-PS",
        "video/avi" to "AVI",
        "video/x-msvideo" to "AVI",
        "video/x-flv" to "FLV",
        "application/mxf" to "MXF",
        "video/mxf" to "MXF",
        "video/x-ms-asf" to "ASF/WMV",
        "video/x-ms-wmv" to "ASF/WMV",
        "application/ogg" to "Ogg",
        "video/ogg" to "Ogg",
        "audio/ogg" to "Ogg",
        "video/quicktime" to "QuickTime",
        "video/3gpp" to "3GP",
    )

/**
 * 在重建 ExoPlayer 会话前暂存待保留的音视频与字幕轨道覆盖项。
 *
 * @property video 已选视频轨覆盖，为空时不强制覆盖。
 * @property audio 已选音轨覆盖，为空时不强制覆盖。
 * @property subtitle 已选内嵌字幕轨覆盖，为空时不强制覆盖。
 */
@OptIn(UnstableApi::class)
private data class PreservedTrackOverrides(
    val video: TrackSelectionOverride? = null,
    val audio: TrackSelectionOverride? = null,
    val subtitle: TrackSelectionOverride? = null,
)

/**
 * 索引 Media3 单条轨道在 [Tracks.Group] 中的位置与媒体格式。
 *
 * @property id 暴露给界面层的稳定轨道标识。
 * @property group Media3 所属轨道组。
 * @property trackIndex 组内轨道索引。
 * @property format 原始轨道媒体格式。
 * @property externalSourceId 若为外挂音轨则记录其来源标识，内嵌轨道为空。
 * @property externalDisplayName 若为外挂音轨则记录其文件名，内嵌轨道为空。
 */
@OptIn(UnstableApi::class)
private data class Media3TrackRef(
    val id: String,
    val group: Tracks.Group,
    val trackIndex: Int,
    val format: Format,
    val externalSourceId: String? = null,
    val externalDisplayName: String? = null,
)

/**
 * 基于 Media3 ExoPlayer 与纯 LGPL-2.1 FFmpeg 软解库实现的统一视频播放引擎。
 *
 * 复用本地文件描述 `Os.pread`、局域网双层缓存回环流、双轨/多字幕映射、十段均衡器、
 * OpenGL ES 2 / Android Surface 渲染、自定义 ASS/SSA 矢量字幕以及双向逐帧架构。
 *
 * @param context 应用上下文，用于创建 ExoPlayer、读取显示能力及访问内容 URI。
 * @param io 用于准备媒体输入、解析字幕与采样时间戳的调度器。
 * @param browser 提供局域网共享媒体流的仓库。
 * @param pluginCoordinator 应用级解码器插件运行时协调器。
 */
@OptIn(UnstableApi::class)
@Suppress("LargeClass", "TooManyFunctions") // 单一播放会话状态机与音视频/字幕/逐帧协作者统一维护释放顺序。
class ExoFfmpegPlayerEngine
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        @param:IoDispatcher private val io: CoroutineDispatcher,
        private val browser: LanFileBrowserRepository,
        private val pluginCoordinator: PluginRuntimeCoordinator,
    ) : PlayerEngine,
        FrameStepBackend {
        private val current = MutableStateFlow(PlaybackSessionState())
        override val state = current.asStateFlow()

        private val mainHandler = Handler(Looper.getMainLooper())
        private val previewScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private val audioEffectsProcessor = AudioEffectsProcessor()
        private val hostStereoDownmixProcessor = HostStereoDownmixAudioProcessor()
        private val floatToPcm16BridgeProcessor = FloatToPcm16BridgeAudioProcessor()
        private val subtitleOverlayRenderer = SubtitleOverlayRenderer(context)
        private val externalSubtitles = ExternalSubtitleStore()
        private val externalAudios = ExternalAudioStore()
        private val activeSeekGuard = ActiveSeekGuard()
        private val faultIsolator = TrackFaultIsolator()
        private val frames = FrameStepController(this)

        private val pluginMemoryBudgetGuard: PluginMemoryBudgetGuard
            get() = pluginCoordinator.budgetGuard
        private var pluginRegistryManager: PluginRegistryManager? = null
        private var pluginAudioSessionOpener: PluginAudioSessionOpener? = null
        private var pluginVideoSessionOpener: PluginVideoSessionOpener? = null
        private var currentDecoderRouter: DecoderRouter? = null
        private var currentRenderersFactory: HybridRenderersFactory? = null
        private var audioRoutingPolicyOverride: AudioRoutingPolicy? = null
        private var videoRoutingPolicyOverride: VideoRoutingPolicy? = null
        private var sessionAudioBackendOverrideKey: String? = null
        private var sessionVideoBackendOverrideKey: String? = null
        private var lastFailedPluginBackend: Pair<PluginComponentId, Long>? = null
        private var lastFailedVideoPluginBackend: Pair<PluginComponentId, Long>? = null
        private var activeAudioPluginComponent: PluginComponentId? = null
        private var activeAudioPluginVersion: String? = null
        private var activeAudioPreparing: Boolean = false
        private var activeAudioFallbackReason: String? = null
        private var activeVideoPluginComponent: PluginComponentId? = null
        private var activeVideoPluginVersion: String? = null
        private var activeVideoPixelFormatLabel: String? = null
        private var activeVideoColorInfoLabel: String? = null
        private var activeVideoPreparing: Boolean = false
        private var activeVideoFallbackReason: String? = null

        @Volatile
        private var lastVideoPluginMetrics: PluginVideoSessionMetrics = PluginVideoSessionMetrics()

        private val pluginInvalidationListener =
            PluginInvalidationListener { component, reason ->
                mainHandler.post { handlePluginInvalidatedOnMain(component, reason) }
            }

        init {
            pluginCoordinator.registryManager.addInvalidationListener(pluginInvalidationListener)
        }

        @Volatile
        private var exoPlayer: ExoPlayer? = null
        private var trackSelector: DefaultTrackSelector? = null
        private var subtitleRenderer: JustPlayerSubtitleRenderer? = null

        @Volatile
        private var surfaceManager: GlVideoSurfaceManager? = null
        private var currentOptions: ExoFfmpegOptions? = null
        private var input: PlaybackInput? = null
        private var videoView: SurfaceView? = null
        private var subtitleView: SurfaceView? = null
        private var settings = AppSettings()

        @Volatile
        private var generation = 0
        private var openedSource: MediaSource? = null

        private var videoTracksById: Map<String, Media3TrackRef> = emptyMap()
        private var audioTracksById: Map<String, Media3TrackRef> = emptyMap()
        private var embeddedSubtitlesById: Map<String, Media3TrackRef> = emptyMap()

        private var videoDecoderCounters: DecoderCounters? = null
        private var videoDecoderIsHardware = false
        private var sessionDecodeModeOverride: VideoDecodeMode? = null
        private var sessionVideoFallbackActive = false

        @Volatile
        private var softwareVideoRequiresOpenGl = false
        private var activeVideoDecoderName: String? = null
        private var activeAudioDecoderName: String? = null
        private var activeAudioIsFfmpeg = false
        private var activeAudioOutputFloat = false
        private var activeAudioStereoDownmixed = false
        private var activeAudioSourceChannels = Format.NO_VALUE
        private var lastDisplayedPictures = 0L
        private var lastPlayedAudioBuffers = 0L
        private var firstFrameRendered = false

        private var pendingStartMs = 0L
        private var awaitingStartOutputMs: Long? = null
        private var playRequested = false
        private var pausedSeekMs: Long? = null
        private var initialPausedPositionMs: Long? = null
        private var pausedVideoSwitchTimeUs: Long? = null

        @Volatile
        private var audioOnly = false
        private var videoDisabledForBackground = false
        private var restorePausedFrameOnSurface = false

        @Volatile
        private var videoOutputSuspended = false
        private var suspendedPositionMs: Long? = null
        private var suspendedFrameUs: Long? = null

        private var progressPollJob: Job? = null
        private var resumeRevealJob: Job? = null
        private var exitFrameStepJob: Job? = null
        private var frameRequest: Job? = null
        private var pauseCaptionRequest: Job? = null
        private var captionCapture: Job? = null
        private var containerFontsJob: Job? = null
        private val subtitleWindowLoader =
            AsyncSubtitleWindowLoader(
                scope = previewScope,
                ioDispatcher = io,
                prewarmExecutor = ::prewarmIndexedSubtitleDocument,
                targetCoveragePlanner = ::planIndexedSubtitleCoverage,
                needsPrewarmChecker = ::needsIndexedSubtitlePrewarm,
                onWindowCommittedOnMain = ::onExternalSubtitleWindowCommitted,
                onWindowLoadFailedOnMain = ::onExternalSubtitleWindowLoadFailed,
            )
        private var pendingScrubJob: Job? = null

        private var scrubbingActive = false
        private var lastScrubDispatchMs = 0L
        private var pendingExternalAudioSourceId: String? = null
        private var pendingExternalAudioSavedPosMs = 0L
        private var pendingExternalAudioPlayWhenReady = false
        private var pendingExternalAudioDeferred: CompletableDeferred<String?>? = null

        private var frameStepModeActive = false
        private var steppedFromPauseAnchor = false
        private var initialFrameAnchorUs: Long? = null
        private var entryPausedPositionMs: Long? = null
        private var pausedRenderer: PausedFrameRenderer? = null
        private var suspendedPluginVideoForFrameStep = false
        private var pausedLayer: PausedVideoLayer? = null
        private var pausedTargetUs: Long? = null
        private var showingSingleFrame = false
        private var sampleWindow: LongRange = LongRange.EMPTY
        private var windowPts: List<Long> = emptyList()

        private var speed = 1f
        private var timeStretchOverride: Boolean? = null
        private var audioDelay = 0L
        private var subtitleDelay = 0L
        private var videoScale = VideoScaleMode.BEST_FIT
        private var videoZoom = 1f
        private var equalizer: EqualizerCurve? = null
        private var selectedAudioId: String? = null
        private var selectedVideoId: String? = null
        private var activeVideoId: String? = null
        private var selectedSubtitleId: String? = null
        private var explicitSubtitle = false

        private var lastEmbeddedDoc: SubtitleDocument? = null
        private var lastEmbeddedCues: List<SubtitleCueEvent> = emptyList()
        private var lastBitmapCues: List<Cue> = emptyList()
        private var lastExternalRenderKey: String? = null

        private val onLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> onVideoViewLayoutChanged() }

        @SuppressLint("SyntheticAccessor")
        private val onSubtitleSurface =
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    onSurfacesReady()
                }

                override fun surfaceChanged(
                    holder: SurfaceHolder,
                    format: Int,
                    width: Int,
                    height: Int,
                ) {
                    refreshActiveSubtitleSurface()
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    onPausedSurfaceDestroyed()
                }
            }

        @SuppressLint("SyntheticAccessor")
        private val onVideoSurface =
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    val view = videoView ?: return
                    val frame = holder.surfaceFrame
                    val w = frame.width().takeIf { it > 0 } ?: view.width.coerceAtLeast(1)
                    val h = frame.height().takeIf { it > 0 } ?: view.height.coerceAtLeast(1)
                    surfaceManager?.onTargetSurfaceReady(view, w, h)
                    val decoderSurface = surfaceManager?.decoderSurface
                    if (decoderSurface != null && decoderSurface.isValid) {
                        exoPlayer?.setVideoSurface(decoderSurface)
                    }
                    onSurfacesReady()
                }

                override fun surfaceChanged(
                    holder: SurfaceHolder,
                    format: Int,
                    width: Int,
                    height: Int,
                ) {
                    val view = videoView ?: return
                    surfaceManager?.onTargetSurfaceReady(view, width, height)
                    refreshActiveSubtitleSurface()
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    surfaceManager?.onTargetSurfaceDestroyed()
                    exoPlayer?.clearVideoSurface()
                    onPausedSurfaceDestroyed()
                }
            }

        @SuppressLint("SyntheticAccessor")
        private val ffmpegVideoFrameSink =
            object : SoftwareVideoFrameSink {
                override fun renderSoftwareFrame(nativeDecoderHandle: Long): SoftwareFrameRenderResult {
                    val manager = surfaceManager
                    if (manager == null || !manager.isOpenGlEnabled) {
                        val postedGen = generation
                        val postedSession = exoPlayer
                        if (!softwareVideoRequiresOpenGl && !audioOnly && !videoOutputSuspended && postedSession != null) {
                            mainHandler.post { ensureOpenGlSurfaceManagerForSoftwareVideo(postedGen, postedSession) }
                        }
                        return SoftwareFrameRenderResult.NOT_READY
                    }
                    return when (
                        manager.renderYuvFrameWithUploadState { texY, texU, texV, outParams, uploadState ->
                            FfmpegLibrary.uploadVideoFrameToGlTextures(
                                nativeDecoderHandle,
                                texY,
                                texU,
                                texV,
                                outParams,
                                uploadState,
                            )
                        }
                    ) {
                        YuvFrameRenderResult.RENDERED -> SoftwareFrameRenderResult.RENDERED
                        YuvFrameRenderResult.NOT_READY -> SoftwareFrameRenderResult.NOT_READY
                        YuvFrameRenderResult.FAILED -> SoftwareFrameRenderResult.FAILED
                    }
                }

                override fun renderPluginVideoFrame(frame: ValidatedPluginVideoFrame): SoftwareFrameRenderResult {
                    val manager = surfaceManager
                    if (manager == null || !manager.isOpenGlEnabled) {
                        val postedGen = generation
                        val postedSession = exoPlayer
                        if (!softwareVideoRequiresOpenGl && !audioOnly && !videoOutputSuspended && postedSession != null) {
                            mainHandler.post { ensureOpenGlSurfaceManagerForSoftwareVideo(postedGen, postedSession) }
                        }
                        return SoftwareFrameRenderResult.NOT_READY
                    }
                    return when (manager.renderPluginYuvFrame(frame)) {
                        YuvFrameRenderResult.RENDERED -> SoftwareFrameRenderResult.RENDERED
                        YuvFrameRenderResult.NOT_READY -> SoftwareFrameRenderResult.NOT_READY
                        YuvFrameRenderResult.FAILED -> SoftwareFrameRenderResult.FAILED
                    }
                }
            }

        @SuppressLint("SyntheticAccessor")
        private val playerListener =
            object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    val session = exoPlayer ?: return
                    onExoPlaybackStateChanged(session, playbackState)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    val session = exoPlayer ?: return
                    onExoIsPlayingChanged(session, isPlaying)
                }

                override fun onTracksChanged(tracks: Tracks) {
                    val session = exoPlayer ?: return
                    onExoTracksChanged(session, tracks)
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    onExoVideoSizeChanged(videoSize)
                }

                override fun onRenderedFirstFrame() {
                    if (effectiveUseOpenGlRenderer() && !audioOnly && surfaceManager != null) {
                        return
                    }
                    firstFrameRendered = true
                    onVideoFrameOutputObserved()
                }

                override fun onCues(cueGroup: CueGroup) {
                    lastBitmapCues = cueGroup.cues.filter { it.bitmap != null }
                    if (activeExternalSubtitle() == null && !showingSingleFrame) {
                        refreshActiveSubtitleSurface()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (recoverFromExternalAudioFailure()) return
                    if (recoverFromSubtitleRendererError(error)) return
                    if (recoverFromAudioRendererError(error)) return
                    if (recoverFromVideoRendererError(error)) return
                    if (recoverFromContainerParseError(error)) return
                    activeSeekGuard.clear()
                    failed(error)
                }
            }

        @SuppressLint("SyntheticAccessor")
        private val analyticsListener =
            object : AnalyticsListener {
                override fun onVideoEnabled(
                    eventTime: AnalyticsListener.EventTime,
                    decoderCounters: DecoderCounters,
                ) {
                    videoDecoderCounters = decoderCounters
                }

                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    activeVideoDecoderName = decoderName
                    videoDecoderIsHardware = HybridDecodePolicy.isHardwareVideoDecoderName(decoderName)
                    val isPlugin = HybridDecodePolicy.isPluginDecoderName(decoderName)
                    if (!isPlugin) {
                        clearActiveVideoPluginTracking()
                    }
                    if (HybridDecodePolicy.isFfmpegDecoderName(decoderName) || isPlugin) {
                        ensureOpenGlSurfaceManagerForSoftwareVideo()
                    } else {
                        softwareVideoRequiresOpenGl = false
                        val canUseDirectSurface = !audioOnly && !videoOutputSuspended && videoView != null
                        if (canUseDirectSurface &&
                            currentOptions?.useOpenGlRenderer == false &&
                            surfaceManager?.isOpenGlEnabled == true
                        ) {
                            setupSurfaceManager(useOpenGl = false)
                        }
                        publishDecoderInfo()
                    }
                    updateShaderToneMapping()
                }

                override fun onVideoDisabled(
                    eventTime: AnalyticsListener.EventTime,
                    decoderCounters: DecoderCounters,
                ) {
                    videoDecoderCounters = null
                    activeVideoDecoderName = null
                    videoDecoderIsHardware = false
                    softwareVideoRequiresOpenGl = false
                    clearActiveVideoPluginTracking()
                    publishDecoderInfo()
                }

                override fun onAudioDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    activeAudioDecoderName = decoderName
                    activeAudioIsFfmpeg = HybridDecodePolicy.isFfmpegDecoderName(decoderName)
                    if (!HybridDecodePolicy.isPluginDecoderName(decoderName)) {
                        clearActiveAudioPluginTracking()
                    }
                    publishDecoderInfo()
                }

                override fun onAudioInputFormatChanged(
                    eventTime: AnalyticsListener.EventTime,
                    format: Format,
                    decoderReuseEvaluation: DecoderReuseEvaluation?,
                ) {
                    if (format.channelCount != Format.NO_VALUE && format.channelCount > 0) {
                        activeAudioSourceChannels = format.channelCount
                    }
                }

                override fun onAudioTrackInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    audioTrackConfig: AudioSink.AudioTrackConfig,
                ) {
                    activeAudioOutputFloat =
                        audioTrackConfig.encoding == C.ENCODING_PCM_FLOAT ||
                            floatToPcm16BridgeProcessor.lastConfiguredInputWasFloat
                    val outputChannels = Integer.bitCount(audioTrackConfig.channelConfig)
                    val sourceChannels =
                        activeAudioSourceChannels.takeIf { it > 0 }
                            ?: resolveSelectedAudioSourceChannels()
                    activeAudioStereoDownmixed =
                        HybridDecodePolicy.resolveAudioStereoDownmixed(
                            audioIsFfmpeg = activeAudioIsFfmpeg,
                            sourceChannels = sourceChannels,
                            outputChannels = outputChannels,
                            hostDownmixActive = hostStereoDownmixProcessor.isDownmixingActive,
                        )
                    publishDecoderInfo()
                }

                override fun onAudioSinkError(
                    eventTime: AnalyticsListener.EventTime,
                    audioSinkError: Exception,
                ) {
                    RedactingLogger.w("HybridDecode", "音频输出槽异常：${audioSinkError.javaClass.simpleName}")
                }

                override fun onAudioDisabled(
                    eventTime: AnalyticsListener.EventTime,
                    decoderCounters: DecoderCounters,
                ) {
                    clearActiveAudioPluginTracking()
                    activeAudioDecoderName = null
                    activeAudioIsFfmpeg = false
                    activeAudioOutputFloat = false
                    activeAudioStereoDownmixed = false
                    activeAudioSourceChannels = Format.NO_VALUE
                    publishDecoderInfo()
                }
            }

        private var lastCacheAnchorUpdateMs: Long = 0L
        private var bufferedRangesSnapshot: BufferedRangesSnapshot? = null

        override suspend fun open(
            source: MediaSource,
            settings: AppSettings,
            positionMs: Long,
            startPaused: Boolean,
        ) {
            cancelPreviewTransitions()
            activeSeekGuard.clear()
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            resetFrameTrack()
            val opening = ++generation
            releaseSession()
            pausedSeekMs = null
            videoDisabledForBackground = false
            restorePausedFrameOnSurface = false
            playRequested = !startPaused
            this.settings = settings
            showingSingleFrame = false
            val previous = openedSource
            if (previous == null || previous.mediaKey != source.mediaKey ||
                ResolveResumeActionUseCase.replaced(previous.signature, source.signature)
            ) {
                resetSessionPreferences()
            } else if (current.value.status == PlaybackStatus.ERROR) {
                faultIsolator.reset()
            }
            openedSource = source
            current.value =
                PlaybackSessionState(
                    status = PlaybackStatus.OPENING,
                    positionMs = positionMs,
                    ioBuffering = true,
                    decoderInfo =
                        ActiveDecoderInfo(
                            effectiveMode = resolveEffectiveDecodeMode(),
                            isSessionOverridden = sessionDecodeModeOverride != null,
                            autoFallbackTriggered = sessionVideoFallbackActive,
                        ),
                )
            val prepared = PlaybackInput()
            try {
                withOperationFailure(
                    recover = { failure ->
                        if (generation == opening) failed(failure)
                    },
                ) {
                    withContext(io) {
                        prepared.prepare(
                            context = context,
                            source = source,
                            browser = browser,
                            resume = positionMs > 0,
                            networkCachingMs = settings.advanced.networkCachingMs,
                        ) { failure ->
                            mainHandler.post {
                                if (generation == opening && input === prepared) {
                                    pause()
                                    failed(failure)
                                }
                            }
                        }
                    }
                    if (opening != generation) return
                    input = prepared
                    launchContainerFontExtraction(opening, prepared)
                    val initialVideoW =
                        if (prepared.videoDisplayWidth > 0 && current.value.videoWidth == 0) {
                            prepared.videoDisplayWidth
                        } else {
                            current.value.videoWidth
                        }
                    val initialVideoH =
                        if (prepared.videoDisplayHeight > 0 && current.value.videoHeight == 0) {
                            prepared.videoDisplayHeight
                        } else {
                            current.value.videoHeight
                        }
                    current.value =
                        current.value.copy(
                            canResume = prepared.canResume,
                            videoWidth = initialVideoW,
                            videoHeight = initialVideoH,
                        )
                    startPlayer(positionMs, paused = !playRequested)
                }
            } finally {
                if (input !== prepared) prepared.close()
            }
        }

        private fun launchContainerFontExtraction(
            openingGeneration: Int,
            prepared: PlaybackInput,
        ) {
            containerFontsJob?.cancel()
            val job =
                previewScope.launch {
                    val fonts = withContext(io) { prepared.fontAttachments() }
                    if (generation != openingGeneration || input !== prepared) return@launch
                    subtitleOverlayRenderer.setContainerFonts(fonts)
                    if (fonts.isNotEmpty()) {
                        activeExternalSubtitle()?.let { external ->
                            requestExternalSubtitlePrewarm(
                                entry = external,
                                mediaTimeUs = resolveSubtitleTargetPositionMs() * MICROS_PER_MILLISECOND,
                                isSeek = true,
                            )
                        }
                        if (showingSingleFrame || pausedLayer != null) {
                            refreshPausedSubtitles()
                        } else {
                            refreshActiveSubtitleSurface(overridePositionMs = resolveSubtitleTargetPositionMs())
                        }
                    }
                }
            containerFontsJob = job
            job.invokeOnCompletion { if (containerFontsJob === job) containerFontsJob = null }
        }

        private fun resetSessionPreferences() {
            externalSubtitles.clear()
            externalAudios.clear()
            clearPendingExternalAudio()
            selectedAudioId = null
            selectedVideoId = null
            selectedSubtitleId = null
            explicitSubtitle = false
            sessionDecodeModeOverride = null
            sessionAudioBackendOverrideKey = null
            sessionVideoBackendOverrideKey = null
            sessionVideoFallbackActive = false
            activeAudioFallbackReason = null
            activeVideoFallbackReason = null
            lastFailedPluginBackend = null
            lastFailedVideoPluginBackend = null
            lastVideoPluginMetrics = PluginVideoSessionMetrics()
            faultIsolator.reset()
            speed = 1f
            timeStretchOverride = null
            audioDelay = 0L
            subtitleDelay = 0L
            videoScale = VideoScaleMode.BEST_FIT
            videoZoom = 1f
            equalizer = null
        }

        private fun startPlayer(
            positionMs: Long,
            paused: Boolean,
            preserveTrackOverrides: Boolean = true,
            exactInitialSeek: Boolean = false,
            displayPositionMs: Long? = null,
        ) {
            val sourceInput = checkNotNull(input)
            if (videoOutputSuspended) {
                suspendedPositionMs = positionMs
                return
            }
            val preserved = capturePreservedTrackOverrides(preserveTrackOverrides)
            resetForPlayerStart(positionMs, paused)
            if (positionMs > 0 && !sourceInput.canResume) {
                resumeUnavailable()
                return
            }
            val desiredStretch = timeStretchOverride ?: settings.advanced.timeStretchingAudio
            val options =
                ExoFfmpegOptionsMapper.map(
                    settings = settings.copy(advanced = settings.advanced.copy(timeStretchingAudio = desiredStretch)),
                    isLan = openedSource is MediaSource.LanVideo,
                    hdrDisplay = hdrDisplay(),
                    hdrContent = sourceInput.hdrSource || (!sourceInput.exact && sourceInput.videoMime == null),
                    sessionDecodeModeOverride = sessionDecodeModeOverride,
                    sessionVideoFallbackActive = sessionVideoFallbackActive,
                    sessionAudioFallbackToFfmpeg = faultIsolator.audioFallbackToFfmpeg,
                )
            currentOptions = options
            publishDecoderInfo()
            releaseExoPlayer()
            audioEffectsProcessor.resetPlayedBufferCount()
            audioEffectsProcessor.setEqualizer(equalizer)
            audioEffectsProcessor.setSoftwareVolumePercent(UNITY_VOLUME_PERCENT)

            val selector = DefaultTrackSelector(context)
            trackSelector = selector
            val loadControl = buildLoadControl(options.cachingMs)
            val renderersFactory = buildHybridRenderersFactory(options)
            val session =
                ExoPlayer
                    .Builder(context, renderersFactory)
                    .setTrackSelector(selector)
                    .setLoadControl(loadControl)
                    .build()
            exoPlayer = session
            session.addListener(playerListener)
            session.addAnalyticsListener(analyticsListener)
            session.setSeekParameters(if (exactInitialSeek || !options.fastSeek) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC)
            session.playbackParameters = PlaybackParameters(speed, if (desiredStretch) 1f else speed)
            applyInitialTrackSelectorParameters(selector, preserved)

            val mediaSource = buildMediaSource(sourceInput)
            if (positionMs > 0L) {
                session.setMediaSource(mediaSource, positionMs)
                awaitingStartOutputMs = positionMs
                pendingStartMs = 0L
            } else {
                session.setMediaSource(mediaSource)
            }
            if (paused && displayPositionMs != null) {
                pausedSeekMs = displayPositionMs
                initialPausedPositionMs = displayPositionMs
                current.value =
                    current.value.copy(
                        status = PlaybackStatus.PAUSED,
                        positionMs = displayPositionMs,
                        confirmedPositionMs = displayPositionMs,
                    )
            }
            setupSurfaceManager(options.useOpenGlRenderer)
            session.playWhenReady = !paused && (videoView != null || audioOnly)
            session.prepare()
            startProgressPolling(session)
        }

        private fun capturePreservedTrackOverrides(preserveTrackOverrides: Boolean): PreservedTrackOverrides {
            if (!preserveTrackOverrides) return PreservedTrackOverrides()
            val video =
                selectedVideoId?.let { videoTracksById[it] }?.let {
                    TrackSelectionOverride(it.group.mediaTrackGroup, it.trackIndex)
                }
            val audio =
                selectedAudioId
                    ?.takeIf { it != "-1" }
                    ?.let { audioTracksById[it] }
                    ?.let { TrackSelectionOverride(it.group.mediaTrackGroup, it.trackIndex) }
            val subtitle =
                if (explicitSubtitle && activeExternalSubtitle() == null) {
                    selectedSubtitleId
                        ?.let { embeddedSubtitlesById[it] }
                        ?.let { TrackSelectionOverride(it.group.mediaTrackGroup, it.trackIndex) }
                } else {
                    null
                }
            return PreservedTrackOverrides(video = video, audio = audio, subtitle = subtitle)
        }

        private fun buildLoadControl(cachingMs: Int): DefaultLoadControl {
            val playbackMs = cachingMs.coerceIn(MIN_PLAYBACK_BUFFER_MS, BUFFER_MAX_PLAYBACK_MS)
            val rebufferMs = (playbackMs * 2).coerceIn(MIN_REBUFFER_MS, BUFFER_MAX_REBUFFER_MS)
            val minBufferMs = maxOf(rebufferMs, MIN_BUFFER_FLOOR_MS)
            val maxBufferMs = maxOf(minBufferMs * 2, MAX_BUFFER_FLOOR_MS)
            return DefaultLoadControl
                .Builder()
                .setBufferDurationsMs(minBufferMs, maxBufferMs, playbackMs, rebufferMs)
                .build()
        }

        private fun buildMediaSource(sourceInput: PlaybackInput): androidx.media3.exoplayer.source.MediaSource {
            val primarySource =
                buildProgressiveSource(
                    fd = sourceInput.fd,
                    location = sourceInput.location,
                    directStream = sourceInput.directStream,
                    exactSeekable = sourceInput.exact,
                    fileNameHint = openedSource?.displayName,
                    remoteCache = sourceInput.remoteCache,
                )
            val extEntries = externalAudios.all()
            if (extEntries.isEmpty()) return primarySource
            val extSources =
                extEntries.map { entry ->
                    buildProgressiveSource(
                        fd = entry.fd,
                        location = entry.loopbackUri,
                        directStream = null,
                        exactSeekable = entry.exactSeekable,
                        fileNameHint = entry.displayName,
                        remoteCache = null,
                    )
                }
            val allSources =
                buildList {
                    add(primarySource)
                    addAll(extSources)
                }.toTypedArray()
            @Suppress("SpreadOperator") // Media3 MergingMediaSource 仅提供变参构造器。
            return MergingMediaSource(true, false, *allSources)
        }

        /**
         * 构建单个渐进式媒体源。
         *
         * [remoteCache] 非空时表示这是局域网视频的主媒体源：数据源上报读取位置，提取器上报容器定位索引。
         */
        private fun buildProgressiveSource(
            fd: ParcelFileDescriptor?,
            location: Uri?,
            directStream: RandomAccessRemoteStream?,
            exactSeekable: Boolean,
            fileNameHint: String?,
            remoteCache: SegmentedRemoteStreamCache?,
        ): androidx.media3.exoplayer.source.MediaSource {
            val onSeekMap: ((SeekMap) -> Unit)? =
                remoteCache?.let { cache -> { seekMap -> cache.updateSeekIndex(Media3SeekMapAdapter(seekMap)) } }
            val onReadPosition: ((Long, Boolean) -> Unit)? = remoteCache?.let { cache -> cache::reportPrimaryRead }
            val defaultFactory = createPlaybackExtractorsFactory()
            val (uri, dataSourceFactory, seekable) =
                when {
                    fd != null ->
                        Triple(
                            "justplayer://fd/${fd.fd}".toUri(),
                            PreadFileDescriptorDataSource.Factory(fd),
                            true,
                        )
                    directStream != null ->
                        Triple(
                            location ?: "justplayer://remote/stream".toUri(),
                            RemoteStreamDataSource.Factory(directStream, onReadPosition),
                            exactSeekable,
                        )
                    else -> {
                        val url = checkNotNull(location)
                        val httpFactory =
                            DefaultHttpDataSource
                                .Factory()
                                .setAllowCrossProtocolRedirects(true)
                        Triple(url, httpFactory, exactSeekable)
                    }
                }
            val preferFfmpegExtractor = faultIsolator.preferFfmpegExtractor
            val extractors =
                ExtractorsFactory {
                    val base =
                        orderContainerExtractors(
                            defaultExtractors = defaultFactory.createExtractors(),
                            ffmpegExtractor =
                                FfmpegContainerExtractor(
                                    dataSourceFactory = dataSourceFactory,
                                    streamUri = uri,
                                    exactSeekable = seekable,
                                    fileNameHint = fileNameHint,
                                ),
                            preferFfmpegExtractor = preferFfmpegExtractor,
                        )
                    if (onSeekMap != null) {
                        Array(base.size) { idx -> SeekMapCapturingExtractor(base[idx], onSeekMap) }
                    } else {
                        base
                    }
                }
            return ProgressiveMediaSource
                .Factory(dataSourceFactory, extractors)
                .createMediaSource(MediaItem.fromUri(uri))
        }

        private fun setupSurfaceManager(useOpenGl: Boolean) {
            surfaceManager?.close()
            surfaceManager = null
            if (audioOnly || videoOutputSuspended || videoView == null) return
            lateinit var manager: GlVideoSurfaceManager
            manager =
                GlVideoSurfaceManager(
                    useOpenGl = useOpenGl,
                    onFirstFrameRendered = {
                        runOnMainThread {
                            if (surfaceManager !== manager) return@runOnMainThread
                            firstFrameRendered = true
                            onVideoFrameOutputObserved()
                        }
                    },
                ) { decoderSurface ->
                    runOnMainThread {
                        if (decoderSurface != null && surfaceManager !== manager) return@runOnMainThread
                        if (decoderSurface == null && surfaceManager != null && surfaceManager !== manager) {
                            return@runOnMainThread
                        }
                        val session = exoPlayer ?: return@runOnMainThread
                        if (decoderSurface != null && decoderSurface.isValid) {
                            session.setVideoSurface(decoderSurface)
                        } else {
                            session.clearVideoSurface()
                        }
                    }
                }
            manager.updateScaleMode(videoScale)
            manager.updateZoom(videoZoom)
            val initW = current.value.videoWidth
            val initH = current.value.videoHeight
            val bufW = input?.videoBufferWidth?.takeIf { it > 0 } ?: initW
            val bufH = input?.videoBufferHeight?.takeIf { it > 0 } ?: initH
            if (initW > 0 && initH > 0) {
                manager.updateVideoSize(initW, initH, bufW, bufH)
            }
            surfaceManager = manager
            updateShaderToneMapping()
            videoView?.let(manager::attach)
        }

        private fun runOnMainThread(block: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                block()
            } else {
                mainHandler.post(block)
            }
        }

        private fun resolveEffectiveDecodeMode(): VideoDecodeMode =
            sessionDecodeModeOverride ?: settings.playback.decodeMode

        private fun effectiveUseOpenGlRenderer(): Boolean =
            softwareVideoRequiresOpenGl || (currentOptions?.useOpenGlRenderer == true)

        private fun ensureOpenGlSurfaceManagerForSoftwareVideo(
            expectedGeneration: Int? = null,
            expectedSession: ExoPlayer? = null,
        ) {
            val activeSession = exoPlayer ?: return
            if (expectedGeneration != null && generation != expectedGeneration) return
            if (expectedSession != null && activeSession !== expectedSession) return
            softwareVideoRequiresOpenGl = true
            if (!audioOnly && !videoOutputSuspended && videoView != null && surfaceManager?.isOpenGlEnabled != true) {
                setupSurfaceManager(useOpenGl = true)
            }
            publishDecoderInfo()
        }

        private fun resetActiveDecoderTracking() {
            videoDecoderCounters = null
            videoDecoderIsHardware = false
            softwareVideoRequiresOpenGl = false
            activeVideoDecoderName = null
            clearActiveVideoPluginTracking()
            clearActiveAudioPluginTracking()
            activeAudioDecoderName = null
            activeAudioIsFfmpeg = false
            activeAudioOutputFloat = false
            activeAudioStereoDownmixed = false
            activeAudioSourceChannels = Format.NO_VALUE
        }

        private fun clearActiveAudioPluginTracking() {
            val prev = activeAudioPluginComponent.also { activeAudioPluginComponent = null }
            activeAudioPluginVersion = null
            activeAudioPreparing = false
            if (prev != null && activeVideoPluginComponent != prev) {
                pluginCoordinator.setPluginActiveInPlayback(prev, false)
            }
        }

        private fun clearActiveVideoPluginTracking() {
            val prev = activeVideoPluginComponent.also { activeVideoPluginComponent = null }
            activeVideoPluginVersion = null
            activeVideoPixelFormatLabel = null
            activeVideoColorInfoLabel = null
            activeVideoPreparing = false
            if (prev != null && activeAudioPluginComponent != prev) {
                pluginCoordinator.setPluginActiveInPlayback(prev, false)
            }
        }

        private fun resolveSelectedAudioSourceChannels(): Int {
            val selectedRef =
                selectedAudioId?.let { audioTracksById[it] }
                    ?: audioTracksById.values.firstOrNull { it.group.isTrackSelected(it.trackIndex) }
            return selectedRef?.format?.channelCount?.takeIf { it > 0 } ?: Format.NO_VALUE
        }

        private fun publishDecoderInfo() {
            val useOpenGl = effectiveUseOpenGlRenderer()
            val selectedVideoFormat =
                selectedVideoId?.let { videoTracksById[it]?.format }
                    ?: videoTracksById.values.firstOrNull { it.group.isTrackSelected(it.trackIndex) }?.format
            val selectedAudioFormat =
                selectedAudioId?.takeIf { it != "-1" }?.let { audioTracksById[it]?.format }
                    ?: audioTracksById.values.firstOrNull { it.group.isTrackSelected(it.trackIndex) }?.format
            val renderPath =
                HybridDecodePolicy.resolveVideoRenderPath(
                    hasActiveVideoDecoder = activeVideoDecoderName != null,
                    audioOnly = audioOnly,
                    useOpenGl = useOpenGl,
                )
            val colorOutputPath =
                HybridDecodePolicy.resolveVideoColorOutputPath(
                    hasActiveVideoDecoder = activeVideoDecoderName != null,
                    audioOnly = audioOnly,
                    videoIsHardware = videoDecoderIsHardware,
                    videoIsPlugin = activeVideoDecoderName?.let(HybridDecodePolicy::isPluginDecoderName) == true,
                    hdrContent =
                        input?.hdrSource == true ||
                            (selectedVideoFormat != null && DecoderRouter.isHdrVideoFormat(selectedVideoFormat)) ||
                            activeVideoColorInfoLabel?.contains("PQ", ignoreCase = true) == true ||
                            activeVideoColorInfoLabel?.contains("HLG", ignoreCase = true) == true,
                    useOpenGl = useOpenGl,
                )
            val nextInfo =
                ActiveDecoderInfo(
                    effectiveMode = resolveEffectiveDecodeMode(),
                    isSessionOverridden = sessionDecodeModeOverride != null,
                    autoFallbackTriggered = sessionVideoFallbackActive,
                    videoDecoderName = activeVideoDecoderName,
                    videoIsHardware = videoDecoderIsHardware,
                    videoIsPlugin = activeVideoPluginComponent != null,
                    videoPluginVersion = activeVideoPluginVersion,
                    videoPixelFormatLabel = activeVideoPixelFormatLabel,
                    videoColorInfoLabel = activeVideoColorInfoLabel,
                    videoPreparing = activeVideoPreparing,
                    videoFallbackReason = activeVideoFallbackReason,
                    videoSourceCodec = selectedVideoFormat?.let(::formatSourceCodecLabel),
                    videoColorOutputPath = colorOutputPath,
                    audioDecoderName = activeAudioDecoderName,
                    audioIsFfmpeg = activeAudioIsFfmpeg,
                    audioIsPlugin = activeAudioPluginComponent != null,
                    audioPluginVersion = activeAudioPluginVersion,
                    audioSourceCodec = selectedAudioFormat?.let(::formatSourceCodecLabel),
                    audioOutputFloat = activeAudioOutputFloat,
                    audioStereoDownmixed = activeAudioStereoDownmixed,
                    audioPreparing = activeAudioPreparing,
                    audioFallbackReason = activeAudioFallbackReason,
                    videoRenderPath = renderPath,
                    sessionAudioBackendOverrideKey = sessionAudioBackendOverrideKey,
                    availableSessionAudioBackends = buildSessionAudioDecoderOptions(selectedAudioFormat),
                    sessionVideoBackendOverrideKey = sessionVideoBackendOverrideKey,
                    availableSessionVideoBackends = buildSessionVideoDecoderOptions(selectedVideoFormat),
                )
            if (current.value.decoderInfo != nextInfo) {
                current.value = current.value.copy(decoderInfo = nextInfo)
            }
        }

        private fun formatSourceCodecLabel(format: Format): String {
            val codec = format.codecs?.takeIf(String::isNotBlank)
            val mime = format.sampleMimeType?.takeIf(String::isNotBlank)
            return when {
                codec != null && mime != null -> "$mime ($codec)"
                mime != null -> mime
                codec != null -> codec
                else -> "未知"
            }
        }

        private fun buildSessionAudioDecoderOptions(format: Format?): List<SessionAudioDecoderOption> {
            if (format == null) return emptyList()
            val options = mutableListOf(SessionAudioDecoderOption(backendKey = null, label = "跟随全局设置"))
            val systemCapable =
                currentRenderersFactory?.supportsSystemAudioFormat(format) == true ||
                    (!activeAudioDecoderName.isNullOrBlank() && !activeAudioIsFfmpeg && activeAudioPluginComponent == null)
            if (systemCapable) {
                options += SessionAudioDecoderOption(backendKey = PluginPreferenceCodec.BACKEND_KEY_SYSTEM, label = "系统解码器")
            }
            if (FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsAudioMime(format.sampleMimeType)) {
                options += SessionAudioDecoderOption(backendKey = PluginPreferenceCodec.BACKEND_KEY_FFMPEG, label = "内置 FFmpeg")
            }
            if (settings.advanced.pluginPreferences.policy != com.unscientificjszhai.justplayer.domain.model.DecoderPluginPolicy.DISABLED) {
                val router = currentDecoderRouter
                val discoveredByComp =
                    ensurePluginRegistryInitialized().getDiscoveredPlugins().associateBy { it.component }
                router?.resolveAvailableAudioPluginsForSession(format)?.forEach { candidate ->
                    val comp = candidate.record.trustKey.component
                    val rawName = discoveredByComp[comp]?.displayName ?: candidate.codec.codecDisplayName
                    val safeName = PluginLabelSanitizer.sanitizeDisplayName(rawName, comp.packageName)
                    options +=
                        SessionAudioDecoderOption(
                            backendKey = PluginPreferenceCodec.encodePluginBackendKey(comp),
                            label = "插件：$safeName",
                            isPlugin = true,
                        )
                }
            }
            return options.distinctBy { it.backendKey }
        }

        private fun buildSessionVideoDecoderOptions(format: Format?): List<SessionVideoDecoderOption> {
            if (format == null || audioOnly) return emptyList()
            val options = mutableListOf(SessionVideoDecoderOption(backendKey = null, label = "跟随全局设置"))
            val hwCapable =
                (currentOptions?.hardwareEnabled == true && currentRenderersFactory?.supportsHardwareVideoFormat(format) == true) ||
                    videoDecoderIsHardware
            if (hwCapable) {
                options +=
                    SessionVideoDecoderOption(
                        backendKey = PluginPreferenceCodec.BACKEND_KEY_HARDWARE_VIDEO,
                        label = "芯片硬件解码",
                    )
            }
            if (FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsVideoMime(format.sampleMimeType)) {
                options +=
                    SessionVideoDecoderOption(
                        backendKey = PluginPreferenceCodec.BACKEND_KEY_FFMPEG,
                        label = "内置 FFmpeg",
                    )
            }
            if (settings.advanced.pluginPreferences.policy != com.unscientificjszhai.justplayer.domain.model.DecoderPluginPolicy.DISABLED) {
                val router = currentDecoderRouter
                val discoveredByComp =
                    ensurePluginRegistryInitialized().getDiscoveredPlugins().associateBy { it.component }
                router?.resolveAvailableVideoPluginsForSession(format)?.forEach { candidate ->
                    val comp = candidate.record.trustKey.component
                    val rawName = discoveredByComp[comp]?.displayName ?: candidate.codec.codecDisplayName
                    val safeName = PluginLabelSanitizer.sanitizeDisplayName(rawName, comp.packageName)
                    options +=
                        SessionVideoDecoderOption(
                            backendKey = PluginPreferenceCodec.encodePluginBackendKey(comp),
                            label = "插件：$safeName",
                            isPlugin = true,
                        )
                }
            }
            if (currentRenderersFactory?.supportsFallbackSystemVideoFormat(format) == true) {
                options +=
                    SessionVideoDecoderOption(
                        backendKey = PluginPreferenceCodec.BACKEND_KEY_FALLBACK_SYSTEM_VIDEO,
                        label = "系统软件兜底",
                    )
            }
            return options.distinctBy { it.backendKey }
        }

        private fun applyInitialTrackSelectorParameters(
            selector: DefaultTrackSelector,
            preserved: PreservedTrackOverrides,
        ) {
            val builder = selector.buildUponParameters()
            var modified = false
            if (audioOnly) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                modified = true
            } else if (preserved.video != null) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                builder.setOverrideForType(preserved.video)
                modified = true
            }
            if (faultIsolator.audioDisabledByFault || selectedAudioId == "-1") {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                modified = true
            } else if (preserved.audio != null) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                builder.setOverrideForType(preserved.audio)
                modified = true
            }
            if (faultIsolator.subtitlesDisabledByFault ||
                (explicitSubtitle && (selectedSubtitleId == null || activeExternalSubtitle() != null))
            ) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                modified = true
            } else if (preserved.subtitle != null) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                builder.setOverrideForType(preserved.subtitle)
                modified = true
            }
            if (modified) {
                selector.parameters = builder.build()
            }
        }

        private fun resolveRecoveryPositionMs(session: ExoPlayer): Long =
            session.currentPosition.takeIf { it > 0L }
                ?: current.value.confirmedPositionMs
                ?: current.value.positionMs.coerceAtLeast(0L)

        private fun resolveErrorTrackType(
            session: ExoPlayer,
            exoError: ExoPlaybackException,
        ): Int {
            val rendererIndex = exoError.rendererIndex
            if (rendererIndex in 0 until session.rendererCount) {
                val type = session.getRendererType(rendererIndex)
                if (type != C.TRACK_TYPE_NONE && type != C.TRACK_TYPE_UNKNOWN) return type
            }
            val mime = exoError.rendererFormat?.sampleMimeType
            val typeByMime =
                when {
                    MimeTypes.isVideo(mime) -> C.TRACK_TYPE_VIDEO
                    MimeTypes.isAudio(mime) -> C.TRACK_TYPE_AUDIO
                    MimeTypes.isText(mime) -> C.TRACK_TYPE_TEXT
                    else -> C.TRACK_TYPE_UNKNOWN
                }
            if (typeByMime != C.TRACK_TYPE_UNKNOWN) return typeByMime
            val name = exoError.rendererName.orEmpty()
            return when {
                name.contains("Subtitle", ignoreCase = true) || name.contains("Text", ignoreCase = true) -> C.TRACK_TYPE_TEXT
                name.contains("Audio", ignoreCase = true) -> C.TRACK_TYPE_AUDIO
                name.contains("Video", ignoreCase = true) -> C.TRACK_TYPE_VIDEO
                else -> C.TRACK_TYPE_UNKNOWN
            }
        }

        private fun recoverFromSubtitleRendererError(error: PlaybackException): Boolean {
            val exoError = error as? ExoPlaybackException ?: return false
            val session = exoPlayer ?: return false
            if (input == null || exoError.type != ExoPlaybackException.TYPE_RENDERER) return false
            if (resolveErrorTrackType(session, exoError) != C.TRACK_TYPE_TEXT) return false
            val currentSubId =
                selectedSubtitleId?.takeIf { it in embeddedSubtitlesById }
                    ?: embeddedSubtitlesById.values.firstOrNull { it.group.isTrackSelected(it.trackIndex) }?.id
            faultIsolator.onSubtitleRendererError(currentSubId) ?: return false
            RedactingLogger.w(
                "FaultIsolation",
                "字幕轨道解码异常（track=${currentSubId ?: "unknown"}，code=${error.errorCode}），已静默隔离字幕保障音视频播放",
            )
            explicitSubtitle = true
            selectedSubtitleId = null
            lastEmbeddedDoc = null
            lastEmbeddedCues = emptyList()
            lastBitmapCues = emptyList()
            subtitleOverlayRenderer.clearSurface(subtitleView)
            activeSeekGuard.clear()
            startPlayer(resolveRecoveryPositionMs(session), paused = !playRequested)
            return true
        }

        private fun recoverFromAudioRendererError(error: PlaybackException): Boolean {
            val exoError = error as? ExoPlaybackException ?: return false
            val session = exoPlayer ?: return false
            val activeInput = input ?: return false
            if (exoError.type != ExoPlaybackException.TYPE_RENDERER) return false
            if (resolveErrorTrackType(session, exoError) != C.TRACK_TYPE_AUDIO) return false
            val recoveryPosMs = resolveRecoveryPositionMs(session)
            if (!HybridDecodePolicy.canRebuildSessionAtPosition(activeInput.canResume, recoveryPosMs)) {
                RedactingLogger.w("FaultIsolation", "顺序不可定位流已推进至 ${recoveryPosMs}ms，无法安全重建音频会话，停止重试")
                return false
            }
            val isPluginRenderer = exoError.rendererName == PluginAudioRenderer.RENDERER_NAME
            val isFfmpegRenderer = exoError.rendererName?.contains("Ffmpeg", ignoreCase = true) == true
            val currentAudioId = resolveActiveAudioTrackIdForRecovery()
            val currentFormat = currentAudioId?.let { audioTracksById[it]?.format }
            val canonicalAudioKey = currentFormat?.let { DecoderRouter.canonicalTrackId(it) } ?: currentAudioId
            val (failedBackend, failedPluginVersion) = resolveFailedAudioBackend(isPluginRenderer, isFfmpegRenderer)
            if (failedBackend != null) {
                faultIsolator.recordFailedAudioBackend(canonicalAudioKey, failedBackend, failedPluginVersion)
            }
            val systemSupported =
                currentFormat != null && currentRenderersFactory?.supportsSystemAudioFormat(currentFormat) == true
            val hasRemainingBackend =
                currentFormat != null &&
                    currentDecoderRouter?.resolveAudioRoute(
                        format = currentFormat,
                        systemSupported = systemSupported,
                        ffmpegSupported = FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsAudioMime(currentFormat.sampleMimeType),
                        trackId = canonicalAudioKey.orEmpty(),
                    )?.orderedBackends?.isNotEmpty() == true
            val recovery =
                faultIsolator.onAudioRendererError(
                    errorCode = error.errorCode,
                    isFfmpegRenderer = isFfmpegRenderer,
                    alreadyPreferFfmpegAudio = currentOptions?.preferFfmpegAudio == true,
                    ffmpegAvailable = FfmpegLibrary.isAvailable(),
                    currentTrackId = currentAudioId,
                    candidateTrackIds = audioTracksById.keys.toList(),
                    canMuteAudio = !audioOnly,
                    failedBackend = failedBackend,
                    pluginVersionCode = failedPluginVersion,
                    hasRemainingBackendForCurrentTrack = hasRemainingBackend,
                ) ?: return false
            applyAudioFaultRecoveryAction(recovery, currentAudioId, error.errorCode)
            activeSeekGuard.clear()
            startPlayer(recoveryPosMs, paused = !playRequested)
            return true
        }

        private fun resolveActiveAudioTrackIdForRecovery(): String? =
            selectedAudioId?.takeIf { it != "-1" && it in audioTracksById }
                ?: audioTracksById.values.firstOrNull { it.group.isTrackSelected(it.trackIndex) }?.id
                ?: audioTracksById.keys.firstOrNull { it !in faultIsolator.failedAudioTrackIds }

        private fun resolveFailedAudioBackend(
            isPluginRenderer: Boolean,
            isFfmpegRenderer: Boolean,
        ): Pair<DecoderBackendId?, Long> =
            when {
                isPluginRenderer -> {
                    val lastPlugin = lastFailedPluginBackend
                    if (lastPlugin != null) DecoderBackendId.Plugin(lastPlugin.first) to lastPlugin.second else null to 0L
                }

                isFfmpegRenderer -> DecoderBackendId.BuiltinFfmpeg to 0L
                else -> DecoderBackendId.System to 0L
            }

        private fun applyAudioFaultRecoveryAction(
            recovery: TrackFaultRecovery,
            currentAudioId: String?,
            errorCode: Int,
        ) {
            when (recovery) {
                is TrackFaultRecovery.RetryAudioWithNextBackend -> {
                    activeAudioFallbackReason =
                        if (recovery.failedBackend is DecoderBackendId.Plugin) {
                            "插件音频解码异常，已自动切换至下一可用解码器"
                        } else {
                            "音频解码异常，已自动切换至备用解码器"
                        }
                    RedactingLogger.w(
                        "FaultIsolation",
                        "音轨后端解码异常（backend=${recovery.failedBackend}，code=$errorCode），同轨切换至下一健康后端",
                    )
                }

                TrackFaultRecovery.FallbackAudioToFfmpeg -> {
                    activeAudioFallbackReason = "系统音频解码异常，已自动切换至内置 FFmpeg 软解"
                    RedactingLogger.w("FaultIsolation", "系统音频解码异常（code=$errorCode），当前会话静默退避至 FFmpeg 音频软解")
                }

                is TrackFaultRecovery.SwitchAudioTrack -> {
                    activeAudioFallbackReason = "原音轨解码失败，已自动切换至其他可用音轨"
                    RedactingLogger.w(
                        "FaultIsolation",
                        "音频轨道解码异常（track=${currentAudioId ?: "unknown"}），自动切换至健康音轨 ${recovery.nextTrackId}",
                    )
                    selectedAudioId = recovery.nextTrackId
                }

                TrackFaultRecovery.DisableAudioTrack -> {
                    activeAudioFallbackReason = "全部音轨解码失败，已静默关闭音频以保持画面播放"
                    RedactingLogger.w("FaultIsolation", "全部音频轨道均解码失败（code=$errorCode），已静音隔离音频以保持视频正常播放")
                    selectedAudioId = "-1"
                }

                else -> Unit
            }
        }

        @Suppress("ReturnCount") // 按硬件退避、同轨视频下一后端重试与跨视频轨切换分步决策。
        private fun recoverFromVideoRendererError(error: PlaybackException): Boolean {
            if (recoverFromHardwareVideoDecoderError(error)) return true
            val exoError = error as? ExoPlaybackException ?: return false
            val session = exoPlayer ?: return false
            val activeInput = input ?: return false
            if (exoError.type != ExoPlaybackException.TYPE_RENDERER) return false
            if (resolveErrorTrackType(session, exoError) != C.TRACK_TYPE_VIDEO) return false
            val recoveryPosMs = resolveRecoveryPositionMs(session)
            if (!HybridDecodePolicy.canRebuildSessionAtPosition(activeInput.canResume, recoveryPosMs)) {
                RedactingLogger.w("FaultIsolation", "顺序不可定位流已推进至 ${recoveryPosMs}ms，无法安全重建视频会话，停止重试")
                return false
            }
            val currentVideoId =
                selectedVideoId?.takeIf { it in videoTracksById }
                    ?: activeVideoId?.takeIf { it in videoTracksById }
                    ?: videoTracksById.values.firstOrNull { it.group.isTrackSelected(it.trackIndex) }?.id
                    ?: videoTracksById.keys.firstOrNull { it !in faultIsolator.failedVideoTrackIds }
            val currentFormat = currentVideoId?.let { videoTracksById[it]?.format }
            val canonicalVideoKey = currentFormat?.let { DecoderRouter.canonicalTrackId(it) } ?: currentVideoId
            val (failedBackend, failedPluginVersion) = resolveFailedVideoBackend(exoError.rendererName)
            if (failedBackend != null) {
                faultIsolator.recordFailedVideoBackend(canonicalVideoKey, failedBackend, failedPluginVersion)
            }
            val hasRemainingBackend =
                currentFormat != null &&
                    currentDecoderRouter?.resolveVideoRoute(
                        format = currentFormat,
                        hardwareSupported = currentRenderersFactory?.supportsHardwareVideoFormat(currentFormat) == true,
                        ffmpegSupported = FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsVideoMime(currentFormat.sampleMimeType),
                        fallbackSystemSupported = currentRenderersFactory?.supportsFallbackSystemVideoFormat(currentFormat) == true,
                        trackId = canonicalVideoKey.orEmpty(),
                    )?.orderedBackends?.isNotEmpty() == true
            val recovery =
                faultIsolator.onVideoRendererError(
                    currentTrackId = currentVideoId,
                    candidateTrackIds = videoTracksById.keys.toList(),
                    effectiveMode = resolveEffectiveDecodeMode(),
                    failedBackend = failedBackend,
                    pluginVersionCode = failedPluginVersion,
                    hasRemainingBackendForCurrentTrack = hasRemainingBackend,
                ) ?: return false
            applyVideoFaultRecoveryAction(recovery, currentVideoId, error.errorCode)
            activeSeekGuard.clear()
            startPlayer(recoveryPosMs, paused = !playRequested)
            return true
        }

        private fun resolveFailedVideoBackend(rendererName: String?): Pair<DecoderBackendId?, Long> =
            when {
                rendererName == PluginVideoRenderer.RENDERER_NAME -> {
                    val lastPlugin = lastFailedVideoPluginBackend
                    if (lastPlugin != null) DecoderBackendId.Plugin(lastPlugin.first) to lastPlugin.second else null to 0L
                }

                rendererName?.contains("Ffmpeg", ignoreCase = true) == true -> DecoderBackendId.BuiltinFfmpeg to 0L
                rendererName == FALLBACK_SYSTEM_VIDEO_RENDERER_NAME -> DecoderBackendId.FallbackSystemVideo to 0L
                else -> DecoderBackendId.HardwareVideo to 0L
            }

        private fun applyVideoFaultRecoveryAction(
            recovery: TrackFaultRecovery,
            currentVideoId: String?,
            errorCode: Int,
        ) {
            when (recovery) {
                is TrackFaultRecovery.RetryVideoWithNextBackend -> {
                    activeVideoFallbackReason =
                        if (recovery.failedBackend is DecoderBackendId.Plugin) {
                            "视频插件解码异常，已自动切换至下一可用解码器"
                        } else {
                            "视频解码异常，已自动切换至备用解码器"
                        }
                    RedactingLogger.w(
                        "FaultIsolation",
                        "视频轨后端解码异常（backend=${recovery.failedBackend}，code=$errorCode），同轨切换至下一健康后端",
                    )
                }

                is TrackFaultRecovery.SwitchVideoTrack -> {
                    activeVideoFallbackReason = "原视频轨解码失败，已自动切换至备用视频轨"
                    RedactingLogger.w(
                        "FaultIsolation",
                        "视频轨道解码失败（track=${currentVideoId ?: "unknown"}，code=$errorCode），切换至备用视频轨 ${recovery.nextTrackId}",
                    )
                    selectedVideoId = recovery.nextTrackId
                    if (recovery.resetVideoFallback) {
                        sessionVideoFallbackActive = false
                    }
                }

                else -> Unit
            }
        }

        private fun recoverFromContainerParseError(error: PlaybackException): Boolean {
            val session = exoPlayer ?: return false
            if (input == null) return false
            faultIsolator.onContainerParseError(error.errorCode, FfmpegLibrary.isAvailable()) ?: return false
            RedactingLogger.w(
                "FaultIsolation",
                "默认容器提取器解析失败（code=${error.errorCode}），当前会话优先使用 FFmpeg 容器解复用重试",
            )
            activeSeekGuard.clear()
            startPlayer(resolveRecoveryPositionMs(session), paused = !playRequested, preserveTrackOverrides = false)
            return true
        }

        private fun recoverFromHardwareVideoDecoderError(error: PlaybackException): Boolean {
            val exoError = error as? ExoPlaybackException ?: return false
            val session = exoPlayer ?: return false
            if (input == null) return false
            val isVideoRenderer = resolveErrorTrackType(session, exoError) == C.TRACK_TYPE_VIDEO
            val isNonHardwareRenderer =
                exoError.rendererName?.contains("Ffmpeg", ignoreCase = true) == true ||
                    exoError.rendererName == FALLBACK_SYSTEM_VIDEO_RENDERER_NAME ||
                    exoError.rendererName == PluginVideoRenderer.RENDERER_NAME
            val shouldFallback =
                HybridDecodePolicy.shouldTriggerSilentVideoFallback(
                    effectiveMode = resolveEffectiveDecodeMode(),
                    alreadyFallbackActive = sessionVideoFallbackActive,
                    isRendererError = exoError.type == ExoPlaybackException.TYPE_RENDERER,
                    isVideoRenderer = isVideoRenderer,
                    isFfmpegRenderer = isNonHardwareRenderer,
                    errorCode = error.errorCode,
                )
            if (!shouldFallback) return false
            val resumePosMs = resolveRecoveryPositionMs(session)
            val resumePaused = !playRequested
            RedactingLogger.w(
                "HybridDecode",
                "硬件视频解码异常（code=${error.errorCode}），当前会话静默退避至软件/插件解码",
            )
            val currentVideoId = selectedVideoId ?: activeVideoId
            val currentVideoFormat = currentVideoId?.let { videoTracksById[it]?.format }
            val canonicalVideoKey = currentVideoFormat?.let { DecoderRouter.canonicalTrackId(it) } ?: currentVideoId
            faultIsolator.recordFailedVideoBackend(canonicalVideoKey, DecoderBackendId.HardwareVideo)
            sessionVideoFallbackActive = true
            activeVideoFallbackReason = "芯片硬件解码异常，已自动退避至软件解码"
            activeSeekGuard.clear()
            startPlayer(resumePosMs, paused = resumePaused)
            return true
        }

        private fun updateShaderToneMapping() {
            val options = currentOptions ?: return
            surfaceManager?.setShaderToneMappingEnabled(options.toneMapHdrToSdr && videoDecoderIsHardware)
        }

        private fun resetForPlayerStart(
            positionMs: Long,
            paused: Boolean,
        ) {
            suspendedPositionMs = null
            cancelPreviewTransitions()
            activeSeekGuard.clear()
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            videoDisabledForBackground = false
            restorePausedFrameOnSurface = false
            if (current.value.preparingPausedFrame) current.value = current.value.copy(preparingPausedFrame = false)
            releasePreview()
            showingSingleFrame = false
            activeVideoId = null
            videoTracksById = emptyMap()
            audioTracksById = emptyMap()
            embeddedSubtitlesById = emptyMap()
            resetActiveDecoderTracking()
            firstFrameRendered = false
            lastEmbeddedDoc = null
            lastEmbeddedCues = emptyList()
            lastBitmapCues = emptyList()
            lastExternalRenderKey = null
            resetFrameTrack()
            playRequested = !paused
            lastDisplayedPictures = 0L
            lastPlayedAudioBuffers = 0L
            pendingStartMs = positionMs
            initialPausedPositionMs = positionMs.takeIf { paused }
            pausedVideoSwitchTimeUs = null
            awaitingStartOutputMs = null
        }

        private fun hdrDisplay(): Boolean {
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return false
            if (!display.isHdr) return false
            @Suppress("DEPRECATION")
            val types =
                if (Build.VERSION.SDK_INT >= 34) {
                    display.mode.supportedHdrTypes
                } else {
                    display.hdrCapabilities?.supportedHdrTypes ?: intArrayOf()
                }
            return Display.HdrCapabilities.HDR_TYPE_HDR10 in types
        }

        override fun attach(
            video: SurfaceView,
            subtitles: SurfaceView,
        ) {
            if (videoView === video && subtitleView === subtitles) {
                rebindSameSurfaces(video, subtitles)
                return
            }
            detach()
            videoView = video
            subtitleView = subtitles
            subtitles.setZOrderMediaOverlay(true)
            subtitles.holder.setFormat(PixelFormat.TRANSLUCENT)
            video.addOnLayoutChangeListener(onLayout)
            video.holder.addCallback(onVideoSurface)
            subtitles.holder.addCallback(onSubtitleSurface)
            if (showingSingleFrame) {
                reopenFromSingleFrameAttach()
                return
            }
            bindVideoSurfaceManager(video)
            if (video.holder.surface.isValid && subtitles.holder.surface.isValid) onSurfacesReady()
            if (current.value.status == PlaybackStatus.OPENING && playRequested && !audioOnly) {
                exoPlayer?.playWhenReady = true
            }
        }

        private fun rebindSameSurfaces(
            video: SurfaceView,
            subtitles: SurfaceView,
        ) {
            if (!audioOnly && !videoOutputSuspended && surfaceManager == null && currentOptions != null) {
                setupSurfaceManager(effectiveUseOpenGlRenderer())
            }
            if (video.holder.surface.isValid && subtitles.holder.surface.isValid) onSurfacesReady()
        }

        private fun reopenFromSingleFrameAttach() {
            val position =
                (pausedVideoSwitchTimeUs ?: frames.presented)?.let {
                    (it + MICROS_PER_MILLISECOND - 1) / MICROS_PER_MILLISECOND
                } ?: current.value.positionMs
            frames.reset()
            releasePreview()
            showingSingleFrame = false
            startPlayer(position, paused = !playRequested)
        }

        private fun bindVideoSurfaceManager(video: SurfaceView) {
            if (audioOnly || videoOutputSuspended) return
            if (surfaceManager == null && currentOptions != null) {
                setupSurfaceManager(effectiveUseOpenGlRenderer())
            } else {
                surfaceManager?.attach(video)
            }
        }

        private fun onSurfacesReady() {
            if (audioOnly || showingSingleFrame || videoOutputSuspended) return
            val session = exoPlayer ?: return
            val video = videoView ?: return
            val subtitles = subtitleView ?: return
            if (!video.holder.surface.isValid || !subtitles.holder.surface.isValid) return
            surfaceManager?.requestRelayout()
            if (!playRequested && current.value.status == PlaybackStatus.PAUSED && canStep) {
                restorePausedOutput()
                return
            }
            if (videoDisabledForBackground) {
                restoreVideoTrack()
            }
            if (current.value.status == PlaybackStatus.OPENING && playRequested) {
                session.playWhenReady = true
            }
            refreshActiveSubtitleSurface()
        }

        private fun restorePausedOutput() {
            if (videoDisabledForBackground) restoreVideoTrack()
            val restoringVideoOutput = suspendedFrameUs != null
            val pendingTimeUs = pausedVideoSwitchTimeUs ?: suspendedFrameUs ?: initialPausedPositionMs?.times(MICROS_PER_MILLISECOND)
            val shouldRestore = (frameStepModeActive || restoringVideoOutput) && restorePausedFrameOnSurface
            val noFrame = frames.presented == null && frameRequest?.isActive != true
            if (shouldRestore && noFrame && pendingTimeUs != null) {
                showPausedFrame(pendingTimeUs, restoringVideoOutput)
            }
        }

        private fun restoreVideoTrack() {
            val selector = trackSelector ?: return
            val builder = selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
            selectedVideoId?.let { id ->
                videoTracksById[id]?.let { ref ->
                    builder.setOverrideForType(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
                }
            }
            selector.parameters = builder.build()
            videoDisabledForBackground = false
        }

        private fun onVideoViewLayoutChanged() {
            surfaceManager?.requestRelayout()
            if (pausedTargetUs != null) {
                pausedLayer?.layout(current.value.videoWidth, current.value.videoHeight, videoScale, zoom = videoZoom)
            }
            refreshActiveSubtitleSurface()
        }

        private fun onPausedSurfaceDestroyed() {
            cancelPreviewTransitions()
            if (!frameStepModeActive && frameRequest == null && !showingSingleFrame && pausedLayer == null) return
            frameRequest?.cancel()
            if (frameStepModeActive &&
                !playRequested &&
                current.value.status !in
                setOf(
                    PlaybackStatus.IDLE,
                    PlaybackStatus.OPENING,
                    PlaybackStatus.COMPLETED,
                    PlaybackStatus.ERROR,
                )
            ) {
                initialPausedPositionMs =
                    frames.presented?.let { (it + MICROS_PER_MILLISECOND - 1) / MICROS_PER_MILLISECOND }
                        ?: pausedSeekMs
                        ?: initialPausedPositionMs
                        ?: current.value.positionMs
                restorePausedFrameOnSurface = true
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
            } else if (current.value.preparingPausedFrame) {
                current.value = current.value.copy(preparingPausedFrame = false)
            }
            frames.reset()
            showingSingleFrame = false
            releasePreview()
        }

        override fun setAudioOnly(enabled: Boolean) {
            if (audioOnly == enabled) return
            audioOnly = enabled
            if (enabled) {
                selectedVideoId = selectedVideoId ?: activeVideoId
                videoDisabledForBackground = true
                trackSelector?.let { selector ->
                    selector.parameters = selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
                }
                detach()
                if (current.value.status == PlaybackStatus.OPENING && playRequested) {
                    exoPlayer?.playWhenReady = true
                }
            } else {
                restoreVideoTrack()
                if (!videoOutputSuspended && currentOptions != null) {
                    setupSurfaceManager(effectiveUseOpenGlRenderer())
                }
                onSurfacesReady()
            }
            publishDecoderInfo()
        }

        override fun setVideoOutputSuspended(suspended: Boolean) {
            if (videoOutputSuspended == suspended) return
            videoOutputSuspended = suspended
            if (suspended) suspendVideoOutput() else resumeVideoOutput()
        }

        private fun suspendVideoOutput() {
            val session = exoPlayer ?: return
            val previous = current.value
            if (previous.status == PlaybackStatus.ERROR || previous.status == PlaybackStatus.COMPLETED) return
            val unconfirmedSeek = if (activeSeekGuard.isActive) activeSeekGuard.targetMs else null
            val exactFrame =
                (pausedVideoSwitchTimeUs ?: frames.presented ?: suspendedFrameUs)
                    .takeIf { frameStepModeActive && pausedSeekMs == null }
            val position = suspendedPosition(previous, unconfirmedSeek)
            playRequested = false
            frameRequest?.cancel()
            activeSeekGuard.clear()
            releasePreview()
            showingSingleFrame = false
            session.playWhenReady = false
            selectedVideoId = selectedVideoId ?: activeVideoId
            videoDisabledForBackground = true
            trackSelector?.let { selector ->
                selector.parameters = selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
            }
            surfaceManager?.close()
            surfaceManager = null
            session.clearVideoSurface()
            suspendedPositionMs = position
            suspendedFrameUs = exactFrame
            current.value =
                previous.copy(
                    status = PlaybackStatus.PAUSED,
                    positionMs = position,
                    confirmedPositionMs =
                        resolvePausedConfirmedPositionMs(
                            previousConfirmedMs = previous.confirmedPositionMs,
                            pausePositionMs = position,
                            hasActiveUnconfirmedSeek = unconfirmedSeek != null || pendingStartMs > 0L || awaitingStartOutputMs != null,
                        ),
                    preparingPausedFrame = false,
                )
        }

        private fun resumeVideoOutput() {
            val position = suspendedPositionMs
            suspendedPositionMs = null
            val exactFrame = suspendedFrameUs
            suspendedFrameUs = null
            if (position == null || input == null) {
                if (currentOptions != null && !audioOnly) setupSurfaceManager(effectiveUseOpenGlRenderer())
                onSurfacesReady()
                return
            }
            if (exoPlayer == null) {
                startPlayer(position, paused = true)
            } else {
                restoreVideoTrack()
                if (currentOptions != null && !audioOnly) setupSurfaceManager(effectiveUseOpenGlRenderer())
                exoPlayer?.seekTo(position)
            }
            if (exoPlayer != null && canStep) {
                frameStepModeActive = exactFrame != null
                suspendedFrameUs = exactFrame ?: (position * MICROS_PER_MILLISECOND)
                restorePausedFrameOnSurface = true
                onSurfacesReady()
            }
        }

        private fun suspendedPosition(
            previous: PlaybackSessionState,
            unconfirmedSeek: Long?,
        ): Long =
            unconfirmedSeek ?: pendingStartMs.takeIf { it > 0L } ?: awaitingStartOutputMs ?: pausedSeekMs
                ?: (pausedVideoSwitchTimeUs ?: frames.presented)?.let { (it + MICROS_PER_MILLISECOND - 1) / MICROS_PER_MILLISECOND }
                ?: previous.confirmedPositionMs?.takeIf { playRequested } ?: previous.positionMs

        override fun detach() {
            cancelPreviewTransitions()
            frameRequest?.cancel()
            if (current.value.preparingPausedFrame) {
                initialPausedPositionMs = pausedSeekMs ?: current.value.positionMs
                restorePausedFrameOnSurface = frameStepModeActive
                current.value = current.value.copy(preparingPausedFrame = false)
            }
            releasePreview()
            surfaceManager?.close()
            surfaceManager = null
            exoPlayer?.clearVideoSurface()
            videoView?.holder?.removeCallback(onVideoSurface)
            subtitleView?.holder?.removeCallback(onSubtitleSurface)
            videoView?.removeOnLayoutChangeListener(onLayout)
            videoView = null
            subtitleView = null
        }

        private fun onExoPlaybackStateChanged(
            session: ExoPlayer,
            playbackState: Int,
        ) {
            val previous = current.value
            if (previous.status == PlaybackStatus.ERROR) return
            val durationMs = session.duration.takeIf { it != C.TIME_UNSET && it >= 0L } ?: previous.durationMs
            if (durationMs > 0L) {
                input?.remoteCache?.updateDurationMs(durationMs)
            }
            val seekable = session.isCurrentMediaItemSeekable && input?.exact == true
            val nextStatus =
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        when (previous.status) {
                            PlaybackStatus.OPENING -> PlaybackStatus.OPENING
                            PlaybackStatus.PAUSED -> if (!playRequested) PlaybackStatus.PAUSED else PlaybackStatus.BUFFERING
                            else -> PlaybackStatus.BUFFERING
                        }
                    }

                    Player.STATE_READY -> {
                        if (activeSeekGuard.isActive) activeSeekGuard.onBuffering(BUFFERING_FULL_PERCENT)
                        when {
                            !playRequested -> PlaybackStatus.PAUSED
                            videoView != null || audioOnly -> PlaybackStatus.PLAYING
                            else -> PlaybackStatus.OPENING
                        }
                    }

                    Player.STATE_ENDED -> {
                        activeSeekGuard.clear()
                        PlaybackStatus.COMPLETED
                    }

                    else -> previous.status
                }
            val buffering =
                when (playbackState) {
                    Player.STATE_READY, Player.STATE_ENDED -> BUFFERING_FULL_PERCENT
                    else -> session.bufferedPercentage.toFloat().coerceIn(0f, BUFFERING_FULL_PERCENT)
                }
            val guardedPosition =
                when {
                    activeSeekGuard.isActive -> activeSeekGuard.targetMs
                    pausedSeekMs != null && !playRequested -> pausedSeekMs!!
                    else -> previous.positionMs
                }
            val ioBuffering = playbackState == Player.STATE_BUFFERING || nextStatus == PlaybackStatus.OPENING
            val bufferedRanges = resolveBufferedRangesMs(session, guardedPosition, durationMs)
            current.value =
                previous.copy(
                    status = nextStatus,
                    positionMs = guardedPosition,
                    durationMs = durationMs,
                    seekable = seekable,
                    buffering = buffering,
                    ioBuffering = ioBuffering,
                    bufferedRangesMs = bufferedRanges,
                )
            if (playbackState == Player.STATE_READY) {
                onExoReadyConfirmOutput(session)
            }
        }

        private fun onExoIsPlayingChanged(
            session: ExoPlayer,
            isPlaying: Boolean,
        ) {
            val previous = current.value
            if (previous.status == PlaybackStatus.ERROR || showingSingleFrame || frameStepModeActive) return
            if (isPlaying && !playRequested) {
                session.playWhenReady = false
                return
            }
            if (isPlaying && (videoView != null || audioOnly)) {
                current.value = previous.copy(status = PlaybackStatus.PLAYING, buffering = BUFFERING_FULL_PERCENT)
            }
        }

        private fun onExoReadyConfirmOutput(session: ExoPlayer) {
            if (showingSingleFrame || frameStepModeActive) return
            val pos = session.currentPosition.coerceAtLeast(0L)
            val preview = pausedSeekMs
            if (preview != null && !playRequested) {
                if (firstFrameRendered || recordOutput()) {
                    val landed = pos.takeIf { abs(it - preview) <= NATIVE_POSITION_TOLERANCE_MS } ?: preview
                    pausedSeekMs = null
                    current.value =
                        current.value.copy(
                            status = PlaybackStatus.PAUSED,
                            positionMs = landed,
                            confirmedPositionMs = landed,
                        )
                    refreshActiveSubtitleSurface()
                }
                return
            }
            if (!playRequested && firstFrameRendered) {
                val target = awaitingStartOutputMs
                if (target == null || pos + NATIVE_POSITION_TOLERANCE_MS >= target) {
                    awaitingStartOutputMs = null
                    val confirmed = target?.let { pos } ?: current.value.positionMs
                    current.value =
                        current.value.copy(
                            status = PlaybackStatus.PAUSED,
                            positionMs = confirmed,
                            confirmedPositionMs = confirmed,
                        )
                    refreshActiveSubtitleSurface()
                }
            }
        }

        private fun onVideoFrameOutputObserved() {
            val session = exoPlayer ?: return
            if (!playRequested) {
                onExoReadyConfirmOutput(session)
            }
        }

        private fun onExoVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width <= 0 || videoSize.height <= 0) return
            val scaledWidth = (videoSize.width * videoSize.pixelWidthHeightRatio).roundToInt().coerceAtLeast(1)
            val scaledHeight = videoSize.height
            surfaceManager?.updateVideoSize(scaledWidth, scaledHeight, videoSize.width, videoSize.height)
            val previous = current.value
            if (scaledWidth != previous.videoWidth || scaledHeight != previous.videoHeight) {
                current.value = previous.copy(videoWidth = scaledWidth, videoHeight = scaledHeight)
                if (pausedTargetUs != null) pausedLayer?.layout(scaledWidth, scaledHeight, videoScale, zoom = videoZoom)
                refreshActiveSubtitleSurface()
            }
        }

        private fun onExoTracksChanged(
            session: ExoPlayer,
            tracks: Tracks,
        ) {
            val isScrubbing = scrubbingActive || session.isScrubbingModeEnabled
            val (videoMap, audioMap, subMap) = collectTracksByType(tracks)
            videoTracksById = videoMap
            audioTracksById = audioMap
            embeddedSubtitlesById = subMap
            applySavedTrackOverridesIfNeeded(videoMap, audioMap, subMap, skipAudioOverride = isScrubbing)

            val pendingExtId = pendingExternalAudioSourceId
            if (pendingExtId != null) {
                val newlyLoaded = audioMap.values.firstOrNull { it.externalSourceId == pendingExtId }
                if (newlyLoaded != null) {
                    pendingExternalAudioSourceId = null
                    selectAudio(newlyLoaded.id)
                    pendingExternalAudioDeferred?.complete(newlyLoaded.id)
                    pendingExternalAudioDeferred = null
                }
            }

            val selectedVideoRef =
                selectedVideoId?.let { videoMap[it] }
                    ?: videoMap.values.firstOrNull { it.group.isTrackSelected(it.trackIndex) }
            val size = selectedVideoRef?.format?.let(::computeFormatDisplaySize)
            val previous = current.value
            val (changed, redraw, timeUs) = handleExoVideoTrackChange(selectedVideoRef, videoMap.size, previous)
            val nextWidth = size?.first ?: previous.videoWidth
            val nextHeight = size?.second ?: previous.videoHeight
            val audioList = if (isScrubbing) previous.audioTracks else buildAudioTrackList(audioMap)
            current.value =
                previous.copy(
                    audioTracks = audioList,
                    subtitleTracks = buildSubtitleTrackList(subMap),
                    videoTracks = videoMap.values.map { ref -> toEngineTrack(ref, selected = ref.id == selectedVideoRef?.id) },
                    videoWidth = nextWidth,
                    videoHeight = nextHeight,
                    durationMs = session.duration.takeIf { it != C.TIME_UNSET && it >= 0L } ?: previous.durationMs,
                    seekable = session.isCurrentMediaItemSeekable && input?.exact == true,
                    preparingPausedFrame = if (changed) redraw else previous.preparingPausedFrame,
                )
            if (nextWidth > 0 && nextHeight > 0) {
                val (bufW, bufH) = resolveTrackBufferSize(selectedVideoRef?.format, nextWidth, nextHeight)
                surfaceManager?.updateVideoSize(nextWidth, nextHeight, bufW, bufH)
            }
            if (redraw && !playRequested) showPausedFrame(timeUs)
        }

        private fun resolveTrackBufferSize(
            fmt: Format?,
            fallbackWidth: Int,
            fallbackHeight: Int,
        ): Pair<Int, Int> {
            val rawW = fmt?.width?.takeIf { it > 0 }
            val rawH = fmt?.height?.takeIf { it > 0 }
            if (rawW != null && rawH != null) {
                val orientation = VideoOrientation.fromRotationDegrees(fmt.rotationDegrees)
                return if (orientation.swapsAxes) rawH to rawW else rawW to rawH
            }
            val inputW = input?.videoBufferWidth?.takeIf { it > 0 } ?: fallbackWidth
            val inputH = input?.videoBufferHeight?.takeIf { it > 0 } ?: fallbackHeight
            return inputW to inputH
        }

        private fun handleExoVideoTrackChange(
            selectedVideoRef: Media3TrackRef?,
            videoCount: Int,
            previous: PlaybackSessionState,
        ): Triple<Boolean, Boolean, Long> {
            val changed =
                selectedVideoRef != null && selectedVideoRef.id != activeVideoId &&
                    (activeVideoId != null || videoCount > 1)
            val paused = changed && !playRequested && previous.status == PlaybackStatus.PAUSED && !audioOnly
            val timeUs = trackSwitchTimeUs(previous.positionMs)
            if (selectedVideoRef != null) activeVideoId = selectedVideoRef.id
            if (changed) {
                resetFrameTrack()
                releasePreview()
                showingSingleFrame = false
            }
            val restorePausedFrame = paused && canStep
            val redraw = restorePausedFrame && hasValidVideoSurfaces()
            if (restorePausedFrame) {
                pausedVideoSwitchTimeUs = timeUs
                initialPausedPositionMs = (timeUs + MICROS_PER_MILLISECOND - 1) / MICROS_PER_MILLISECOND
                restorePausedFrameOnSurface = true
            }
            return Triple(changed, redraw, timeUs)
        }

        private fun collectTracksByType(
            tracks: Tracks,
        ): Triple<Map<String, Media3TrackRef>, Map<String, Media3TrackRef>, Map<String, Media3TrackRef>> {
            val videoMap = linkedMapOf<String, Media3TrackRef>()
            val audioMap = linkedMapOf<String, Media3TrackRef>()
            val subMap = linkedMapOf<String, Media3TrackRef>()
            val extAudios = externalAudios.all()
            val counters = IntArray(3)
            for (group in tracks.groups) {
                val childIndex =
                    if (extAudios.isNotEmpty()) {
                        group.mediaTrackGroup.id.substringBefore(':').toIntOrNull() ?: 0
                    } else {
                        0
                    }
                if (childIndex >= 1) {
                    collectExternalAudioGroup(group, extAudios.getOrNull(childIndex - 1), audioMap)
                } else {
                    collectPrimaryTrackGroup(group, videoMap, audioMap, subMap, counters)
                }
            }
            return Triple(videoMap, audioMap, subMap)
        }

        private fun collectExternalAudioGroup(
            group: Tracks.Group,
            entry: ExternalAudioEntry?,
            audioMap: MutableMap<String, Media3TrackRef>,
        ) {
            if (group.type != C.TRACK_TYPE_AUDIO || entry == null) return
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val id = uniqueTrackId(audioMap, entry.sourceId, (i + 1).toString(), i + 1)
                audioMap[id] =
                    Media3TrackRef(
                        id = id,
                        group = group,
                        trackIndex = i,
                        format = fmt,
                        externalSourceId = entry.sourceId,
                        externalDisplayName = entry.displayName,
                    )
            }
        }

        private fun collectPrimaryTrackGroup(
            group: Tracks.Group,
            videoMap: MutableMap<String, Media3TrackRef>,
            audioMap: MutableMap<String, Media3TrackRef>,
            subMap: MutableMap<String, Media3TrackRef>,
            counters: IntArray,
        ) {
            val (target, prefix, counterIndex) =
                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> Triple(videoMap, "video", 0)
                    C.TRACK_TYPE_AUDIO -> Triple(audioMap, "audio", 1)
                    C.TRACK_TYPE_TEXT -> Triple(subMap, "spu", 2)
                    else -> return
                }
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val seq = ++counters[counterIndex]
                val id = uniqueTrackId(target, prefix, fmt.id, seq)
                target[id] = Media3TrackRef(id, group, i, fmt)
            }
        }

        private fun computeFormatDisplaySize(fmt: Format): Pair<Int, Int>? {
            val orientation = VideoOrientation.fromRotationDegrees(fmt.rotationDegrees)
            val sarNum =
                if (fmt.pixelWidthHeightRatio > 0f) {
                    (fmt.pixelWidthHeightRatio * SAR_SCALE_DENOMINATOR).roundToInt()
                } else {
                    SAR_SCALE_DENOMINATOR
                }
            return displaySize(fmt.width, fmt.height, sarNum, SAR_SCALE_DENOMINATOR, orientation)
        }

        private fun buildAudioTrackList(audioMap: Map<String, Media3TrackRef>): List<EngineTrack> =
            audioMap.values.map { ref ->
                val selected =
                    if (selectedAudioId != null) {
                        selectedAudioId == ref.id
                    } else {
                        ref.group.isTrackSelected(ref.trackIndex)
                    }
                toEngineTrack(ref, selected = selected)
            }

        private fun applySavedTrackOverridesIfNeeded(
            videoMap: Map<String, Media3TrackRef>,
            audioMap: Map<String, Media3TrackRef>,
            subMap: Map<String, Media3TrackRef>,
            skipAudioOverride: Boolean = false,
        ) {
            val selector = trackSelector ?: return
            val builder = selector.buildUponParameters()
            var modified = false
            selectedVideoId?.let { id ->
                val ref = videoMap[id]
                if (!audioOnly && ref != null && !ref.group.isTrackSelected(ref.trackIndex)) {
                    builder.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                    builder.setOverrideForType(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
                    modified = true
                }
            }
            if (!skipAudioOverride) {
                selectedAudioId?.let { id ->
                    if (id == "-1") {
                        if (!selector.parameters.disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO)) {
                            builder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                            modified = true
                        }
                    } else {
                        val ref = audioMap[id]
                        if (ref != null && !ref.group.isTrackSelected(ref.trackIndex)) {
                            builder.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                            builder.setOverrideForType(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
                            modified = true
                        }
                    }
                }
            }
            if (explicitSubtitle) {
                val targetId = selectedSubtitleId
                if (targetId == null || externalSubtitles.findById(targetId) != null) {
                    if (!selector.parameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) {
                        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        modified = true
                    }
                } else {
                    val ref = subMap[targetId]
                    if (ref != null && !ref.group.isTrackSelected(ref.trackIndex)) {
                        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        builder.setOverrideForType(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
                        modified = true
                    }
                }
            }
            if (modified) selector.parameters = builder.build()
        }

        private fun buildSubtitleTrackList(subMap: Map<String, Media3TrackRef>): List<EngineTrack> {
            val activeExt = activeExternalSubtitle()
            val embedded =
                subMap.values.map { ref ->
                    val selected =
                        when {
                            activeExt != null -> false
                            explicitSubtitle -> selectedSubtitleId == ref.id
                            else -> ref.group.isTrackSelected(ref.trackIndex)
                        }
                    toEngineTrack(ref, selected = selected)
                }
            val external =
                externalSubtitles.all().map { entry ->
                    EngineTrack(
                        id = entry.id,
                        label = entry.label,
                        selected = activeExt?.id == entry.id,
                        language = null,
                        external = true,
                        supportingText = TrackMetadataFormatter.formatExternalSubtitleMetadata(null, entry.formatLabel),
                        externalSourceId = entry.id,
                    )
                }
            return embedded + external
        }

        private fun uniqueTrackId(
            existing: Map<String, Media3TrackRef>,
            prefix: String,
            formatId: String?,
            fallbackIndex: Int,
        ): String {
            val base = "$prefix/${formatId?.takeIf { it.isNotBlank() } ?: fallbackIndex}"
            if (base !in existing) return base
            var suffix = 2
            while ("$base#$suffix" in existing) suffix++
            return "$base#$suffix"
        }

        private fun toEngineTrack(
            ref: Media3TrackRef,
            selected: Boolean,
        ): EngineTrack {
            val lang = ref.format.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED }
            val displayLang = TrackMetadataFormatter.formatLanguage(lang)
            val isExternalAudio = ref.externalSourceId != null
            val label =
                if (isExternalAudio) {
                    val fileName = ref.externalDisplayName?.takeIf(String::isNotBlank) ?: ref.id
                    val subLabel = ref.format.label?.takeIf(String::isNotBlank)
                    if (subLabel != null && subLabel != fileName) "$fileName · $subLabel" else fileName
                } else {
                    listOf(ref.format.label, displayLang, lang, ref.id)
                        .first { !it.isNullOrBlank() }
                        .orEmpty()
                }
            val supportingText =
                when (ref.group.type) {
                    C.TRACK_TYPE_AUDIO -> TrackMetadataFormatter.formatAudioMetadata(ref.format, external = isExternalAudio)
                    C.TRACK_TYPE_TEXT -> TrackMetadataFormatter.formatEmbeddedSubtitleMetadata(ref.format)
                    C.TRACK_TYPE_VIDEO -> TrackMetadataFormatter.formatVideoMetadata(ref.format)
                    else -> null
                }
            return EngineTrack(
                id = ref.id,
                label = label,
                selected = selected,
                language = lang,
                external = isExternalAudio,
                supportingText = supportingText,
                externalSourceId = ref.externalSourceId,
            )
        }

        private fun trackSwitchTimeUs(previousPositionMs: Long): Long =
            pausedSeekMs?.times(MICROS_PER_MILLISECOND) ?: pausedVideoSwitchTimeUs
                ?: frames.presented
                ?: (previousPositionMs * MICROS_PER_MILLISECOND)

        private fun hasValidVideoSurfaces(): Boolean =
            videoView?.holder?.surface?.isValid == true && subtitleView?.holder?.surface?.isValid == true

        private fun resetFrameTrack() {
            frameRequest?.cancel()
            frames.reset()
            sampleWindow = LongRange.EMPTY
            windowPts = emptyList()
        }

        private fun videoDisplayedPictures(): Long {
            val glCount = surfaceManager?.renderedFrameCount ?: 0L
            if (effectiveUseOpenGlRenderer()) return glCount
            val codecCount = videoDecoderCounters?.renderedOutputBufferCount?.toLong() ?: 0L
            return max(glCount, codecCount)
        }

        private fun refreshOutputBaseline() {
            lastDisplayedPictures = videoDisplayedPictures()
            lastPlayedAudioBuffers = audioEffectsProcessor.playedAudioBuffers
        }

        private fun recordOutput(): Boolean {
            if (showingSingleFrame) return false
            val currentPictures = videoDisplayedPictures()
            val currentAudio = audioEffectsProcessor.playedAudioBuffers
            val advanced =
                if (audioOnly) {
                    currentAudio > lastPlayedAudioBuffers
                } else {
                    currentPictures > lastDisplayedPictures || (firstFrameRendered && currentAudio > lastPlayedAudioBuffers)
                }
            lastDisplayedPictures = currentPictures
            lastPlayedAudioBuffers = currentAudio
            return advanced
        }

        private fun startProgressPolling(session: ExoPlayer) {
            progressPollJob?.cancel()
            val job =
                previewScope.launch {
                    while (exoPlayer === session) {
                        delay(PROGRESS_POLL_INTERVAL_MS.milliseconds)
                        if (exoPlayer !== session) break
                        pollProgress(session)
                    }
                }
            progressPollJob = job
            job.invokeOnCompletion { if (progressPollJob === job) progressPollJob = null }
        }

        private fun pollProgress(session: ExoPlayer) {
            val previous = current.value
            if (previous.status in setOf(PlaybackStatus.IDLE, PlaybackStatus.ERROR, PlaybackStatus.COMPLETED)) return
            val posMs = session.currentPosition.coerceAtLeast(0L)
            if (!showingSingleFrame && activeExternalSubtitle() != null) {
                renderExternalSubtitleIfChanged(posMs * MICROS_PER_MILLISECOND)
            }
            if (showingSingleFrame || frameStepModeActive) return
            val durationMs = session.duration.takeIf { it != C.TIME_UNSET && it >= 0L } ?: previous.durationMs
            if (durationMs > 0L) {
                input?.remoteCache?.updateDurationMs(durationMs)
            }
            if (!scrubbingActive) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastCacheAnchorUpdateMs >= CACHE_ANCHOR_UPDATE_INTERVAL_MS) {
                    lastCacheAnchorUpdateMs = now
                    input?.remoteCache?.updatePlaybackPosition(posMs)
                }
            }
            val seekable = session.isCurrentMediaItemSeekable && input?.exact == true
            val preview = pausedSeekMs
            when {
                preview != null && !playRequested -> pollPausedSeekProgress(session, previous, posMs, durationMs, seekable, preview)
                playRequested && (audioOnly || videoView != null) -> pollPlayingProgress(session, previous, posMs, durationMs, seekable)
                !playRequested && openedSource is MediaSource.LanVideo -> {
                    val ranges = resolveBufferedRangesMs(session, previous.positionMs, durationMs)
                    if (ranges != previous.bufferedRangesMs) {
                        current.value = previous.copy(bufferedRangesMs = ranges)
                    }
                }
            }
        }

        private fun resolveBufferedRangesMs(
            session: ExoPlayer,
            positionMs: Long,
            durationMs: Long,
        ): List<LongRange> {
            if (openedSource !is MediaSource.LanVideo || durationMs <= 0L) return emptyList()
            val clampedPos = positionMs.coerceIn(0L, durationMs)
            if (clampedPos >= durationMs) return emptyList()
            val exoBuffered = session.bufferedPosition.takeIf { it != C.TIME_UNSET }?.coerceIn(0L, durationMs) ?: 0L
            val cache = input?.remoteCache
            val now = SystemClock.elapsedRealtime()
            bufferedRangesSnapshot?.let { snapshot ->
                val reusable =
                    snapshot.cache === cache &&
                        snapshot.durationMs == durationMs &&
                        now - snapshot.computedAtMs in 0L until BUFFERED_RANGES_REFRESH_MS &&
                        abs(clampedPos - snapshot.positionMs) < BUFFERED_RANGES_POSITION_TOLERANCE_MS
                // 界面会把区间裁剪到当前进度之后，短时间内复用上次结果即可。
                if (reusable) return snapshot.ranges
            }
            val ranges =
                cache?.cachedTimeRangesAfter(clampedPos, durationMs, exoBuffered)
                    ?: if (exoBuffered > clampedPos) listOf(clampedPos..exoBuffered) else emptyList()
            bufferedRangesSnapshot = BufferedRangesSnapshot(cache, clampedPos, durationMs, now, ranges)
            return ranges
        }

        private fun pollPausedSeekProgress(
            session: ExoPlayer,
            previous: PlaybackSessionState,
            posMs: Long,
            durationMs: Long,
            seekable: Boolean,
            preview: Long,
        ) {
            if (session.playbackState != Player.STATE_READY || !recordOutput()) return
            val landed = posMs.takeIf { abs(it - preview) <= NATIVE_POSITION_TOLERANCE_MS } ?: preview
            pausedSeekMs = null
            current.value =
                previous.copy(
                    status = PlaybackStatus.PAUSED,
                    positionMs = landed,
                    durationMs = durationMs,
                    seekable = seekable,
                    confirmedPositionMs = landed,
                    bufferedRangesMs = resolveBufferedRangesMs(session, landed, durationMs),
                )
            refreshActiveSubtitleSurface()
        }

        private fun pollPlayingProgress(
            session: ExoPlayer,
            previous: PlaybackSessionState,
            posMs: Long,
            durationMs: Long,
            seekable: Boolean,
        ) {
            val now = SystemClock.elapsedRealtime()
            if (activeSeekGuard.isActive) {
                val hasOutput =
                    activeSeekGuard.isReadyForOutputConfirmation(now) &&
                        session.playbackState == Player.STATE_READY &&
                        recordOutput()
                val resolved = activeSeekGuard.resolveTimeChanged(posMs, hasOutput, now)
                val status = if (session.playbackState == Player.STATE_READY) PlaybackStatus.PLAYING else previous.status
                val ranges = resolveBufferedRangesMs(session, resolved, durationMs)
                val next =
                    previous.copy(
                        status = status,
                        durationMs = durationMs,
                        seekable = seekable,
                        positionMs = resolved,
                        bufferedRangesMs = ranges,
                    )
                current.value = if (activeSeekGuard.isActive) next else next.copy(confirmedPositionMs = resolved)
            } else if (session.playbackState == Player.STATE_READY && recordOutput()) {
                val target = awaitingStartOutputMs
                if (target == null || posMs + NATIVE_POSITION_TOLERANCE_MS >= target) {
                    awaitingStartOutputMs = null
                    current.value =
                        previous.copy(
                            status = PlaybackStatus.PLAYING,
                            durationMs = durationMs,
                            seekable = seekable,
                            positionMs = posMs,
                            confirmedPositionMs = posMs,
                            buffering = BUFFERING_FULL_PERCENT,
                            bufferedRangesMs = resolveBufferedRangesMs(session, posMs, durationMs),
                        )
                }
            }
        }

        private fun onEmbeddedSubtitleUpdate(
            document: SubtitleDocument?,
            activeCues: List<SubtitleCueEvent>,
            sampleTimeUs: Long,
        ) {
            lastEmbeddedDoc = document
            lastEmbeddedCues = activeCues
            if (showingSingleFrame || activeExternalSubtitle() != null) return
            if (explicitSubtitle && selectedSubtitleId == null) {
                subtitleOverlayRenderer.clearSurface(subtitleView)
                return
            }
            subtitleOverlayRenderer.renderToSurface(
                surfaceView = subtitleView,
                document = document,
                activeCues = activeCues,
                bitmapCues = lastBitmapCues,
                sampleTimeUs = sampleTimeUs,
                videoWidth = current.value.videoWidth,
                videoHeight = current.value.videoHeight,
                scaleMode = videoScale,
                settings = settings.subtitle,
                zoom = videoZoom,
            )
        }

        private fun renderExternalSubtitleIfChanged(
            mediaTimeUs: Long,
            forceRedraw: Boolean = false,
        ) {
            val entry = activeExternalSubtitle() ?: return
            val sampleTimeUs = mediaTimeUs - subtitleDelay
            if (entry.document.format == SubtitleFormatKind.ASS_SSA && LibassBridge.isAvailable()) {
                requestExternalSubtitlePrewarm(entry, mediaTimeUs, isSeek = false)
                subtitleOverlayRenderer.renderToSurface(
                    surfaceView = subtitleView,
                    document = entry.document,
                    activeCues = emptyList(),
                    bitmapCues = emptyList(),
                    sampleTimeUs = sampleTimeUs,
                    videoWidth = current.value.videoWidth,
                    videoHeight = current.value.videoHeight,
                    scaleMode = videoScale,
                    settings = settings.subtitle,
                    zoom = videoZoom,
                    forceRedraw = forceRedraw,
                )
                return
            }
            val active = resolveExternalTextCuesForSurface(entry, mediaTimeUs, sampleTimeUs)
            val hasAnim = active.any { it.moveToX != null && it.moveToY != null }
            val key =
                if (hasAnim) {
                    "${entry.id}:anim:$sampleTimeUs:$videoZoom"
                } else {
                    "${entry.id}:${videoScale.name}:$videoZoom:${current.value.videoWidth}x${current.value.videoHeight}:" +
                        active.joinToString("|") { "${it.startUs}:${it.endUs}:${it.readOrder}" }
                }
            if (!forceRedraw && key == lastExternalRenderKey) return
            lastExternalRenderKey = key
            subtitleOverlayRenderer.renderToSurface(
                surfaceView = subtitleView,
                document = entry.document,
                activeCues = active,
                bitmapCues = emptyList(),
                sampleTimeUs = sampleTimeUs,
                videoWidth = current.value.videoWidth,
                videoHeight = current.value.videoHeight,
                scaleMode = videoScale,
                settings = settings.subtitle,
                zoom = videoZoom,
                forceRedraw = forceRedraw,
            )
        }

        private fun resolveExternalTextCuesForSurface(
            entry: ExternalSubtitleEntry,
            mediaTimeUs: Long,
            sampleTimeUs: Long,
        ): List<SubtitleCueEvent> {
            if (sampleTimeUs < 0L) return emptyList()
            val textTrack = entry.document.indexedTextTrack ?: return entry.document.activeCues(sampleTimeUs)
            val lookup = entry.document.activeCuesForRealtimeSurface(sampleTimeUs)
            val sampleTimeMs = sampleTimeUs / MICROS_PER_MILLISECOND
            if (lookup.cacheMiss || textTrack.needsPrewarm(sampleTimeMs)) {
                requestExternalSubtitlePrewarm(entry, mediaTimeUs, isSeek = false)
            }
            return lookup.cues
        }

        private fun requestExternalSubtitlePrewarm(
            entry: ExternalSubtitleEntry,
            mediaTimeUs: Long,
            isSeek: Boolean = false,
        ) {
            val doc = entry.document
            if (doc.indexedAssTrack == null && doc.indexedTextTrack == null) return
            val sampleTimeMs = ((mediaTimeUs - subtitleDelay) / MICROS_PER_MILLISECOND).coerceAtLeast(0L)
            subtitleWindowLoader.request(
                trackId = entry.id,
                document = doc,
                sampleTimeMs = sampleTimeMs,
                sessionGeneration = generation,
                isSeek = isSeek,
                fontsGeneration = subtitleOverlayRenderer.currentFontsVersion(),
            )
        }

        private fun prewarmIndexedSubtitleDocument(
            document: SubtitleDocument,
            sampleTimeMs: Long,
            isCancelled: () -> Boolean,
        ): Boolean {
            if (document.indexedAssTrack != null && subtitleOverlayRenderer.canUseLibass(document)) {
                return subtitleOverlayRenderer.prewarmAssWindow(document, sampleTimeMs, isCancelled)
            }
            return document.indexedTextTrack?.prewarmWindow(sampleTimeMs, isCancelled) == true
        }

        private fun planIndexedSubtitleCoverage(
            document: SubtitleDocument,
            sampleTimeMs: Long,
        ): IndexedWindowBounds? {
            if (document.indexedAssTrack != null && subtitleOverlayRenderer.canUseLibass(document)) {
                return subtitleOverlayRenderer.planAssWindowCoverageBounds(document, sampleTimeMs)
            }
            return document.indexedTextTrack?.planPrewarmBounds(sampleTimeMs)
        }

        private fun needsIndexedSubtitlePrewarm(
            document: SubtitleDocument,
            sampleTimeMs: Long,
        ): Boolean {
            if (document.indexedAssTrack != null && subtitleOverlayRenderer.canUseLibass(document)) {
                return subtitleOverlayRenderer.needsAssWindowPrewarm(document, sampleTimeMs)
            }
            return document.indexedTextTrack?.needsPrewarm(sampleTimeMs) == true
        }

        private fun resolveSubtitleTargetPositionMs(): Long =
            pausedSeekMs
                ?: (if (activeSeekGuard.isActive) activeSeekGuard.targetMs else null)
                ?: (exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: current.value.positionMs)

        private fun onExternalSubtitleWindowCommitted(
            trackId: String,
            sessionGeneration: Int,
        ) {
            if (generation != sessionGeneration || showingSingleFrame) return
            if (activeExternalSubtitle()?.id != trackId) return
            lastExternalRenderKey = null
            refreshActiveSubtitleSurface(overridePositionMs = resolveSubtitleTargetPositionMs())
        }

        private fun onExternalSubtitleWindowLoadFailed(
            trackId: String,
            sessionGeneration: Int,
        ) {
            if (generation != sessionGeneration || showingSingleFrame) return
            if (activeExternalSubtitle()?.id != trackId) return
            lastExternalRenderKey = null
            subtitleOverlayRenderer.clearSurface(subtitleView)
        }

        @Suppress("TooGenericExceptionCaught") // 捕获首次预热期间的磁盘与解码异常并移除失效外挂字幕轨。
        private fun prewarmLoadedExternalSubtitle(
            loaded: ExternalSubtitleEntry,
            sampleMs: Long,
        ): Boolean =
            try {
                if (loaded.document.indexedAssTrack != null) {
                    subtitleOverlayRenderer.prewarmAssWindow(loaded.document, sampleMs)
                } else {
                    loaded.document.indexedTextTrack?.prewarmWindow(sampleMs)
                }
                true
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                RedactingLogger.w(
                    "ExoFfmpegPlayerEngine",
                    "外挂字幕首次预热失败（error=${e.javaClass.simpleName}），已移除该字幕轨",
                )
                externalSubtitles.removeById(loaded.id)
                false
            }

        private fun refreshActiveSubtitleSurface(overridePositionMs: Long? = null) {
            if (showingSingleFrame) return
            val view = subtitleView ?: return
            if (!view.holder.surface.isValid) return
            val external = activeExternalSubtitle()
            val posMs = overridePositionMs ?: (exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: current.value.positionMs)
            val posUs = posMs * MICROS_PER_MILLISECOND
            if (external != null) {
                lastExternalRenderKey = null
                renderExternalSubtitleIfChanged(posUs, forceRedraw = true)
                return
            }
            if (explicitSubtitle && selectedSubtitleId == null) {
                subtitleOverlayRenderer.clearSurface(view)
                return
            }
            val sampleTimeUs = posUs - subtitleDelay
            val renderer = subtitleRenderer
            if (renderer != null) {
                val (doc, active) = renderer.snapshotAt(sampleTimeUs)
                subtitleOverlayRenderer.renderToSurface(
                    surfaceView = view,
                    document = doc ?: lastEmbeddedDoc,
                    activeCues = active,
                    bitmapCues = lastBitmapCues,
                    sampleTimeUs = sampleTimeUs,
                    videoWidth = current.value.videoWidth,
                    videoHeight = current.value.videoHeight,
                    scaleMode = videoScale,
                    settings = settings.subtitle,
                    zoom = videoZoom,
                    forceRedraw = true,
                )
            } else {
                subtitleOverlayRenderer.clearSurface(view)
            }
        }

        private fun activeExternalSubtitle(): ExternalSubtitleEntry? {
            if (!explicitSubtitle) return null
            val id = selectedSubtitleId ?: return null
            return externalSubtitles.findById(id)
        }

        private fun resolveDefaultSubtitleCharset(): Charset =
            try {
                Charset.forName(settings.subtitle.defaultTextEncoding)
            } catch (_: Exception) {
                Charsets.UTF_8
            }

        private fun resumeUnavailable() {
            playRequested = false
            frameRequest?.cancel()
            exoPlayer?.playWhenReady = false
            current.value =
                current.value.copy(
                    status = PlaybackStatus.ERROR,
                    preparingPausedFrame = false,
                    message = "此文件无法恢复到已保存的位置，可选择从头播放。",
                )
        }

        private fun failed(failure: Exception? = null) {
            suspendedPositionMs = null
            suspendedFrameUs = null
            frameRequest?.cancel()
            activeSeekGuard.clear()
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            showingSingleFrame = false
            releasePreview()
            val remote = openedSource as? MediaSource.LanVideo
            val issue =
                current.value.lanAccessIssue ?: remote?.let {
                    LanAccessIssue.from(failure, LanLoginTarget(it.relativePath, isFile = true))
                }
            val message =
                when {
                    issue != null -> null
                    remote != null -> "共享连接中断，请检查网络后重试"
                    else -> "无法读取视频，请检查文件及访问权限"
                }
            current.value =
                current.value.copy(
                    status = PlaybackStatus.ERROR,
                    message = message,
                    lanAccessIssue = issue,
                    preparingPausedFrame = false,
                    ioBuffering = false,
                )
        }

        override fun play() {
            endScrub()
            if (resumeSuspendedVideoForPlay()) return
            initialPausedPositionMs = null
            restorePausedFrameOnSurface = false
            val switchTimeUs = pausedVideoSwitchTimeUs ?: suspendedFrameUs
            pausedVideoSwitchTimeUs = null
            suspendedFrameUs = null
            if (current.value.preparingPausedFrame) current.value = current.value.copy(preparingPausedFrame = false)
            frameRequest?.cancel()
            cancelPreviewTransitions()
            val wasSingleFrame = showingSingleFrame
            val wasRevealed = pausedLayer?.isRevealed == true
            val moved = steppedFromPauseAnchor
            val wasPluginVideoSuspended = suspendedPluginVideoForFrameStep
            val displayed = frames.presented
            val fallbackAnchorUs = resolveFrameStepRestoreAnchorUs(displayed, initialFrameAnchorUs, entryPausedPositionMs)
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            pausedSeekMs = null
            if (wasSingleFrame && !wasPluginVideoSuspended && displayed == null && switchTimeUs == null) {
                showingSingleFrame = false
                releasePreview()
            }
            val keepNativePause = wasSingleFrame && !wasPluginVideoSuspended && (!moved || !wasRevealed) && switchTimeUs == null
            when {
                keepNativePause -> resumeNativePause()
                wasSingleFrame || wasPluginVideoSuspended || switchTimeUs != null ->
                    resumeFromPreview(switchTimeUs ?: fallbackAnchorUs)
                else -> {
                    releasePreview()
                    playRequested = true
                    if (videoView != null || audioOnly) {
                        exoPlayer?.playWhenReady = true
                        if (exoPlayer?.playbackState == Player.STATE_READY) {
                            current.value = current.value.copy(status = PlaybackStatus.PLAYING)
                        }
                    }
                }
            }
        }

        private fun resumeSuspendedVideoForPlay(): Boolean {
            if (!videoOutputSuspended) return false
            val resumePosition = suspendedPositionMs ?: current.value.positionMs
            videoOutputSuspended = false
            suspendedPositionMs = null
            suspendedFrameUs = null
            if (exoPlayer == null && input != null) {
                startPlayer(resumePosition, paused = false)
                return true
            }
            if (!audioOnly) {
                restoreVideoTrack()
                if (surfaceManager == null && currentOptions != null) {
                    setupSurfaceManager(effectiveUseOpenGlRenderer())
                }
            }
            return false
        }

        private fun resumeNativePause() {
            frames.reset()
            showingSingleFrame = false
            releasePreview()
            playRequested = true
            val session = exoPlayer
            if (session != null && (videoView != null || audioOnly)) {
                session.playWhenReady = true
                current.value = current.value.copy(status = PlaybackStatus.PLAYING)
            }
            refreshActiveSubtitleSurface()
        }

        private fun resumeFromPreview(targetUs: Long?) {
            frames.reset()
            val targetMs =
                targetUs?.let { (it + MICROS_PER_MILLISECOND - 1) / MICROS_PER_MILLISECOND }
                    ?: current.value.positionMs
            val nextPts = targetUs?.let { pts -> windowPts.firstOrNull { it > pts } }
            val seekMs = targetUs?.let { calibratedFrameSeekMs(it, nextPts) } ?: targetMs
            val session = exoPlayer
            if (session != null) {
                releaseRendererOnly()
                showingSingleFrame = false
                playRequested = true
                val origin = session.currentPosition.coerceAtLeast(0L)
                refreshOutputBaseline()
                session.setSeekParameters(SeekParameters.EXACT)
                val stretch = timeStretchOverride ?: settings.advanced.timeStretchingAudio
                session.playbackParameters = PlaybackParameters(speed, if (stretch) 1f else speed)
                session.seekTo(seekMs)
                activeSeekGuard.start(
                    targetMs = targetMs,
                    originMs = origin,
                    precise = true,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    monotonicFromTarget = true,
                )
                if (videoView != null || audioOnly) session.playWhenReady = true
                current.value = current.value.copy(positionMs = targetMs, status = PlaybackStatus.PLAYING)
                scheduleResumeReveal(session)
                return
            }
            showingSingleFrame = false
            releasePreview()
            current.value = current.value.copy(status = PlaybackStatus.OPENING)
            startPlayer(targetMs, paused = false)
        }

        private fun scheduleResumeReveal(session: ExoPlayer) {
            if (pausedLayer == null) return
            resumeRevealJob?.cancel()
            val baseline = videoDisplayedPictures()
            val job =
                previewScope.launch {
                    val deadline = SystemClock.elapsedRealtime() + RESUME_REVEAL_TIMEOUT_MS
                    while (exoPlayer === session && playRequested && SystemClock.elapsedRealtime() < deadline) {
                        if (session.playbackState == Player.STATE_READY && videoDisplayedPictures() > baseline) break
                        delay(16.milliseconds)
                    }
                    if (exoPlayer === session && !frameStepModeActive) {
                        val restoreFastSeek = currentOptions?.fastSeek == true
                        session.setSeekParameters(if (restoreFastSeek) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
                    }
                    if (!showingSingleFrame && pausedRenderer == null) {
                        releasePreviewLayerOnly()
                        refreshActiveSubtitleSurface()
                    }
                }
            resumeRevealJob = job
            job.invokeOnCompletion { if (resumeRevealJob === job) resumeRevealJob = null }
        }

        override fun restart(): Boolean {
            if (openedSource == null || input?.canResume != true) return false
            frameRequest?.cancel()
            cancelPreviewTransitions()
            activeSeekGuard.clear()
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            frames.reset()
            pausedSeekMs = null
            pausedVideoSwitchTimeUs = null
            initialPausedPositionMs = null
            restorePausedFrameOnSurface = false
            val session = exoPlayer
            if (session != null && current.value.seekable && current.value.status != PlaybackStatus.ERROR) {
                showingSingleFrame = false
                releasePreview()
                playRequested = true
                refreshOutputBaseline()
                session.setSeekParameters(SeekParameters.EXACT)
                session.seekTo(0L)
                if (videoView != null || audioOnly) session.playWhenReady = true
                current.value = current.value.copy(positionMs = 0L, status = PlaybackStatus.PLAYING)
                return true
            }
            current.value = current.value.copy(status = PlaybackStatus.OPENING, positionMs = 0L, preparingPausedFrame = false)
            startPlayer(0L, paused = false)
            return current.value.status != PlaybackStatus.ERROR
        }

        override fun pause() {
            endScrub()
            if (!playRequested) return
            playRequested = false
            cancelPreviewTransitions()
            if (!showingSingleFrame && pausedLayer != null) releasePreviewLayerOnly()
            val activeSeekTarget = if (activeSeekGuard.isActive) activeSeekGuard.targetMs else null
            activeSeekGuard.clear()
            val pendingTarget = pendingStartMs.takeIf { it > 0L } ?: awaitingStartOutputMs
            val session = exoPlayer
            if (pendingTarget != null) {
                initialPausedPositionMs = pendingTarget
                session?.playWhenReady = false
                return
            }
            session ?: return
            session.playWhenReady = false
            if (!audioOnly && videoView?.holder?.surface?.isValid == true) {
                // 等待 ExoPlayer 播放线程停止并排空 GL 队列中的在途视频帧，确保暂停瞬间屏幕上可见画面已稳定。
                val settleDeadline = SystemClock.elapsedRealtime() + PAUSE_DRAIN_WAIT_MS
                val baseline = videoDisplayedPictures()
                while (SystemClock.elapsedRealtime() < settleDeadline) {
                    if (videoDisplayedPictures() > baseline) break
                    Thread.sleep(PAUSE_POLL_INTERVAL_MS)
                }
                surfaceManager?.drainPendingDraws()
                Thread.sleep(PAUSE_VSYNC_SETTLE_MS)
            }
            val pausePos = activeSeekTarget ?: session.currentPosition.coerceAtLeast(0L)
            initialPausedPositionMs = pausePos
            if (activeSeekTarget != null) pausedSeekMs = activeSeekTarget
            restorePausedFrameOnSurface = false
            val confirmed =
                resolvePausedConfirmedPositionMs(
                    previousConfirmedMs = current.value.confirmedPositionMs,
                    pausePositionMs = pausePos,
                    hasActiveUnconfirmedSeek = activeSeekTarget != null,
                )
            current.value =
                current.value.copy(
                    status = PlaybackStatus.PAUSED,
                    positionMs = pausePos,
                    confirmedPositionMs = confirmed,
                    preparingPausedFrame = false,
                )
            refreshActiveSubtitleSurface()
        }

        override fun seek(
            positionMs: Long,
            precise: Boolean,
        ) {
            endScrub()
            cancelPreviewTransitions()
            if (!showingSingleFrame && pausedLayer != null) releasePreviewLayerOnly()
            frameRequest?.cancel()
            frames.reset()
            if (!current.value.seekable) return
            pendingStartMs = 0L
            awaitingStartOutputMs = null
            val time = positionMs.coerceIn(0L, current.value.durationMs.coerceAtLeast(0L))
            val origin = if (activeSeekGuard.isActive) activeSeekGuard.currentOriginMs else current.value.positionMs
            val session = exoPlayer
            if (playRequested) {
                activeSeekGuard.start(time, origin, precise || !settings.playback.fastSeekEnabled, SystemClock.elapsedRealtime())
                current.value = current.value.copy(positionMs = time)
            } else {
                activeSeekGuard.clear()
                initialPausedPositionMs = null
                initialFrameAnchorUs = null
                entryPausedPositionMs = time
                restorePausedFrameOnSurface = false
                pausedVideoSwitchTimeUs = null
                pausedSeekMs = time
                current.value = current.value.copy(positionMs = time)
            }
            if (session != null) {
                refreshOutputBaseline()
                input?.remoteCache?.updatePlaybackPosition(time, isSeekTarget = true)
                val seekParam =
                    if (playRequested && !precise && settings.playback.fastSeekEnabled) {
                        SeekParameters.CLOSEST_SYNC
                    } else {
                        SeekParameters.EXACT
                    }
                session.setSeekParameters(seekParam)
                session.seekTo(time)
                activeExternalSubtitle()?.let { external ->
                    requestExternalSubtitlePrewarm(external, time * MICROS_PER_MILLISECOND, isSeek = true)
                }
                if (!playRequested) refreshActiveSubtitleSurface(overridePositionMs = time)
            }
            if (playRequested) return
            val hasFramePreview = frameStepModeActive || pausedLayer?.isRevealed == true
            if (!hasFramePreview || videoView == null || audioOnly || !canStep) return
            steppedFromPauseAnchor = true
            showPausedFrame(time * MICROS_PER_MILLISECOND + PAUSED_FRAME_TOLERANCE_US)
        }

        override fun previewScrub(positionMs: Long) {
            if (!current.value.seekable) return
            val session = exoPlayer ?: return
            if (showingSingleFrame || frameStepModeActive || pausedLayer != null) {
                frameStepModeActive = false
                steppedFromPauseAnchor = false
                frameRequest?.cancel()
                frames.reset()
                showingSingleFrame = false
                releasePreview()
            }
            val clamped = positionMs.coerceIn(0L, current.value.durationMs.coerceAtLeast(0L))
            if (!scrubbingActive) {
                scrubbingActive = true
                session.isScrubbingModeEnabled = true
            }
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - lastScrubDispatchMs
            if (elapsed >= SCRUB_SEEK_THROTTLE_MS) {
                pendingScrubJob?.cancel()
                pendingScrubJob = null
                dispatchScrubSeek(session, clamped)
            } else {
                pendingScrubJob?.cancel()
                val waitMs = SCRUB_SEEK_THROTTLE_MS - elapsed
                pendingScrubJob =
                    previewScope.launch {
                        delay(waitMs.milliseconds)
                        if (scrubbingActive && exoPlayer === session) {
                            dispatchScrubSeek(session, clamped)
                        }
                    }
            }
        }

        private fun dispatchScrubSeek(
            session: ExoPlayer,
            positionMs: Long,
        ) {
            lastScrubDispatchMs = SystemClock.elapsedRealtime()
            input?.remoteCache?.updatePlaybackPosition(positionMs, isScrubbing = true)
            session.seekTo(positionMs)
            activeExternalSubtitle()?.let { external ->
                requestExternalSubtitlePrewarm(external, positionMs * MICROS_PER_MILLISECOND, isSeek = true)
            }
            refreshActiveSubtitleSurface(overridePositionMs = positionMs)
        }

        override fun endScrub() {
            pendingScrubJob?.cancel()
            pendingScrubJob = null
            if (!scrubbingActive) return
            scrubbingActive = false
            exoPlayer?.isScrubbingModeEnabled = false
        }

        private fun showPausedFrame(
            timeUs: Long,
            restoringVideoOutput: Boolean = false,
        ) {
            if (playRequested) return
            restorePausedFrameOnSurface = false
            frameRequest?.cancel()
            current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = true)
            val job =
                previewScope.launch {
                    val rendered =
                        withOperationFailure(recover = { _ -> false }) {
                            frames.showAt(timeUs)
                        }
                    if (rendered) {
                        pausedSeekMs = null
                        if (restoringVideoOutput) {
                            steppedFromPauseAnchor = true
                            suspendedFrameUs = null
                        }
                    } else if (showingSingleFrame) {
                        startPlayer(timeUs / MICROS_PER_MILLISECOND, paused = true)
                    } else if (!playRequested) {
                        current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                    }
                }
            frameRequest = job
            job.invokeOnCompletion { if (frameRequest === job) frameRequest = null }
        }

        override fun selectAudio(id: String) {
            selectedAudioId = id
            faultIsolator.onUserSelectedAudio(id)
            val selector = trackSelector ?: return
            if (id == "-1") {
                selector.parameters = selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
            } else {
                val ref = audioTracksById[id] ?: return
                selector.parameters =
                    selector
                        .buildUponParameters()
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                        .setOverrideForType(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
                        .build()
            }
            current.value =
                current.value.copy(
                    audioTracks = current.value.audioTracks.map { it.copy(selected = it.id == id) },
                )
        }

        override fun selectSubtitle(id: String?) {
            subtitleWindowLoader.cancelAll()
            explicitSubtitle = true
            selectedSubtitleId = id
            faultIsolator.onUserSelectedSubtitle(id)
            val selector = trackSelector
            val external = id?.let(externalSubtitles::findById)
            if (selector != null) {
                when {
                    id == null || external != null -> {
                        selector.parameters = selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                    }

                    else -> {
                        val ref = embeddedSubtitlesById[id]
                        if (ref != null) {
                            selector.parameters =
                                selector
                                    .buildUponParameters()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                                    .setOverrideForType(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
                                    .build()
                        }
                    }
                }
            }
            current.value =
                current.value.copy(
                    subtitleTracks = current.value.subtitleTracks.map { it.copy(selected = id != null && it.id == id) },
                )
            val targetPosMs = resolveSubtitleTargetPositionMs()
            if (external != null && (external.document.indexedAssTrack != null || external.document.indexedTextTrack != null)) {
                requestExternalSubtitlePrewarm(external, targetPosMs * MICROS_PER_MILLISECOND, isSeek = true)
            }
            if (showingSingleFrame || pausedLayer != null) {
                refreshPausedSubtitles()
            } else {
                refreshActiveSubtitleSurface(overridePositionMs = targetPosMs)
            }
        }

        override fun selectVideo(id: String) {
            val selector = trackSelector ?: return
            val ref = videoTracksById[id] ?: return
            if (audioOnly || id == "-1") return
            selectedVideoId = id
            val previous = current.value
            val changed = id != activeVideoId
            val pausedSwitch = changed && !playRequested && previous.status == PlaybackStatus.PAUSED && canStep
            val timeUs = trackSwitchTimeUs(previous.positionMs)
            selector.parameters =
                selector
                    .buildUponParameters()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                    .setOverrideForType(TrackSelectionOverride(ref.group.mediaTrackGroup, ref.trackIndex))
                    .build()
            if (pausedSwitch) {
                activeVideoId = id
                resetFrameTrack()
                releasePreview()
                showingSingleFrame = false
                pausedVideoSwitchTimeUs = timeUs
                initialPausedPositionMs = (timeUs + MICROS_PER_MILLISECOND - 1) / MICROS_PER_MILLISECOND
                restorePausedFrameOnSurface = true
                val redraw = hasValidVideoSurfaces()
                current.value =
                    previous.copy(
                        videoTracks = previous.videoTracks.map { it.copy(selected = it.id == id) },
                        preparingPausedFrame = redraw,
                    )
                if (redraw && !playRequested) showPausedFrame(timeUs)
            } else {
                current.value =
                    previous.copy(
                        videoTracks = previous.videoTracks.map { it.copy(selected = it.id == id) },
                    )
            }
        }

        override suspend fun addSubtitle(
            uri: Uri,
            displayName: String?,
        ): String? {
            if (exoPlayer == null) return null
            val charset = resolveDefaultSubtitleCharset()
            val posMs = resolveSubtitleTargetPositionMs()
            val delayUs = subtitleDelay
            val entry =
                withContext(io) {
                    val loaded = externalSubtitles.addOrGet(context, uri, charset, displayName) ?: return@withContext null
                    val sampleMs = ((posMs * MICROS_PER_MILLISECOND - delayUs) / MICROS_PER_MILLISECOND).coerceAtLeast(0L)
                    if (!prewarmLoadedExternalSubtitle(loaded, sampleMs)) return@withContext null
                    loaded
                } ?: return null
            subtitleWindowLoader.cancelAll()
            explicitSubtitle = true
            selectedSubtitleId = entry.id
            trackSelector?.let { selector ->
                selector.parameters = selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            }
            current.value =
                current.value.copy(
                    subtitleTracks = buildSubtitleTrackList(embeddedSubtitlesById),
                )
            if (showingSingleFrame || pausedLayer != null) {
                refreshPausedSubtitles()
            } else {
                refreshActiveSubtitleSurface(overridePositionMs = resolveSubtitleTargetPositionMs())
            }
            return entry.id
        }

        override fun removeExternalSubtitle(id: String) {
            if (!externalSubtitles.removeById(id)) return
            if (selectedSubtitleId == id) {
                subtitleWindowLoader.cancelAll()
                explicitSubtitle = true
                selectedSubtitleId = null
                trackSelector?.let { selector ->
                    selector.parameters = selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
                }
                if (showingSingleFrame || pausedLayer != null) {
                    refreshPausedSubtitles()
                } else {
                    subtitleOverlayRenderer.clearSurface(subtitleView)
                }
            }
            current.value =
                current.value.copy(
                    subtitleTracks = buildSubtitleTrackList(embeddedSubtitlesById),
                )
        }

        override suspend fun addExternalAudio(
            key: String,
            displayName: String?,
        ): String? {
            val session = exoPlayer ?: return null
            val sourceInput = input ?: return null
            val entry =
                withOperationFailure(recover = { null }) {
                    withContext(io) { externalAudios.addOrGet(context, browser, key, displayName) }
                } ?: return null
            val existing = audioTracksById.values.firstOrNull { it.externalSourceId == entry.sourceId }
            if (existing != null) {
                selectAudio(existing.id)
                return existing.id
            }
            val savedPos = session.currentPosition.coerceAtLeast(0L)
            val savedPlay = playRequested
            clearPendingExternalAudio()
            val deferred = CompletableDeferred<String?>()
            pendingExternalAudioSourceId = entry.sourceId
            pendingExternalAudioSavedPosMs = savedPos
            pendingExternalAudioPlayWhenReady = savedPlay
            pendingExternalAudioDeferred = deferred
            reloadMediaSourcePreservingPosition(session, sourceInput, savedPos, savedPlay)
            val loadedId = withTimeoutOrNull(EXTERNAL_AUDIO_WAIT_MS.milliseconds) { deferred.await() }
            if (loadedId == null && pendingExternalAudioSourceId == entry.sourceId) {
                pendingExternalAudioSourceId = null
                pendingExternalAudioDeferred = null
                externalAudios.removeBySourceId(entry.sourceId)
                exoPlayer?.let { active ->
                    reloadMediaSourcePreservingPosition(active, sourceInput, savedPos, savedPlay)
                }
            }
            return loadedId
        }

        override fun removeExternalAudio(sourceId: String) {
            if (!externalAudios.removeBySourceId(sourceId)) return
            val session = exoPlayer ?: return
            val sourceInput = input ?: return
            if (selectedAudioId?.startsWith("$sourceId/") == true) {
                selectedAudioId = null
                trackSelector?.let { selector ->
                    selector.parameters =
                        selector
                            .buildUponParameters()
                            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                            .build()
                }
            }
            val savedPos = session.currentPosition.coerceAtLeast(0L)
            reloadMediaSourcePreservingPosition(session, sourceInput, savedPos, playRequested)
        }

        private fun reloadMediaSourcePreservingPosition(
            session: ExoPlayer,
            sourceInput: PlaybackInput,
            positionMs: Long,
            resumePlayback: Boolean,
        ) {
            endScrub()
            val mediaSource = buildMediaSource(sourceInput)
            if (positionMs > 0L) {
                session.setMediaSource(mediaSource, positionMs)
            } else {
                session.setMediaSource(mediaSource)
            }
            session.playWhenReady = resumePlayback && (videoView != null || audioOnly)
            session.prepare()
        }

        private fun recoverFromExternalAudioFailure(): Boolean {
            val badSourceId = pendingExternalAudioSourceId ?: return false
            val deferred = pendingExternalAudioDeferred
            val savedPos = pendingExternalAudioSavedPosMs
            val savedPlay = pendingExternalAudioPlayWhenReady
            pendingExternalAudioSourceId = null
            pendingExternalAudioDeferred = null
            externalAudios.removeBySourceId(badSourceId)
            val session = exoPlayer
            val sourceInput = input
            if (session != null && sourceInput != null) {
                reloadMediaSourcePreservingPosition(session, sourceInput, savedPos, savedPlay)
            }
            deferred?.complete(null)
            return true
        }

        private fun clearPendingExternalAudio() {
            pendingExternalAudioSourceId = null
            pendingExternalAudioDeferred?.complete(null)
            pendingExternalAudioDeferred = null
        }

        override val canStep: Boolean
            get() = current.value.seekable && input?.videoMime != null && (input?.exact == true || input?.fd != null)
        override val durationUs: Long get() = current.value.durationMs * MICROS_PER_MILLISECOND

        override suspend fun samples(
            start: Long,
            end: Long,
        ): List<Long> {
            val source = openedSource ?: return emptyList()
            val sourceInput = input ?: return emptyList()
            if (start in sampleWindow && end - 1 in sampleWindow) return windowPts.filter { it in start until end }
            val lower = (start - SAMPLE_PREFETCH_MARGIN_US).coerceAtLeast(0L)
            val upper = (end + SAMPLE_PREFETCH_MARGIN_US).coerceAtMost(durationUs + 1L)
            val opening = generation
            val videoId = activeVideoId
            val videoTrackCount = current.value.videoTracks.size
            val times =
                withContext(io) {
                    val indexer =
                        VideoPtsWindowIndexer.forPlaybackInput(
                            context = context,
                            source = source,
                            sourceInput = sourceInput,
                            videoId = videoId,
                            videoTrackCount = videoTrackCount,
                        )
                    indexer.scanWindow(lower, upper).timestampsUs
                }
            if (generation != opening || activeVideoId != videoId) return emptyList()
            sampleWindow = lower until upper
            windowPts = times
            pausedTargetUs?.let { anchor -> pausedRenderer?.updatePreloadWindow(anchor, times) }
            return times.filter { it in start until end }
        }

        private fun ensurePausedRenderer(): PausedFrameRenderer? = pausedRenderer ?: createPausedRenderer()

        @Suppress("LongMethod") // 按当前解码路径与能力独立协商结果装配三类可插拔暂停解码后端（插件/MediaCodec/FFmpeg）。
        private fun createPausedRenderer(): PausedFrameRenderer? {
            val source = openedSource ?: return null
            val sourceInput = input ?: return null
            val view = videoView?.takeIf { it.holder.surface.isValid } ?: return null
            val rawW = sourceInput.videoBufferWidth.takeIf { it > 0 } ?: current.value.videoWidth
            val rawH = sourceInput.videoBufferHeight.takeIf { it > 0 } ?: current.value.videoHeight
            val targetMaxEdge = max(view.width, view.height).takeIf { it > 0 }?.coerceIn(640, 1600) ?: 1280
            val layerSize =
                if (rawW > 0 && rawH > 0) {
                    val maxDim = max(rawW, rawH)
                    val scale = if (maxDim > targetMaxEdge) targetMaxEdge.toDouble() / maxDim else 1.0
                    val w = ((rawW * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
                    val h = ((rawH * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
                    w to h
                } else {
                    640 to 360
                }
            val videoId = activeVideoId
            val videoTrackCount = current.value.videoTracks.size
            val configureMediaExtractor: (MediaExtractor) -> Int? = { extractor ->
                sourceInput.configureExtractor(context, source, extractor)
                sourceInput.videoTrackIndex(extractor, videoId, videoTrackCount)
            }
            val avioFactory: () -> PlaybackInput.SeekableFfmpegAvioHandle? = {
                sourceInput.createSeekableFfmpegAvioHandle(context, source)
            }

            val selectedVideoFormat =
                selectedVideoId?.let { videoTracksById[it]?.format }
                    ?: videoTracksById.values.firstOrNull { it.group.isTrackSelected(it.trackIndex) }?.format
            val pluginBackendFactory =
                buildPluginPausedBackendFactory(
                    selectedVideoFormat = selectedVideoFormat,
                    targetMaxEdge = targetMaxEdge,
                    configureMediaExtractor = configureMediaExtractor,
                    videoId = videoId,
                    videoTrackCount = videoTrackCount,
                    avioFactory = avioFactory,
                )
            val mediaCodecFactory: () -> PausedFrameDecoderBackend? = {
                MediaCodecPausedFrameBackend(targetMaxEdge, configureMediaExtractor)
            }
            val ffmpegFactory: () -> PausedFrameDecoderBackend? = {
                if (FfmpegLibrary.isAvailable()) {
                    FfmpegPausedFrameBackend(targetMaxEdge, videoId, videoTrackCount, avioFactory)
                } else {
                    null
                }
            }

            val builtInFactories =
                if (preferFfmpegForPausedFrame(selectedVideoFormat, Build.HARDWARE)) {
                    listOf(ffmpegFactory, mediaCodecFactory)
                } else {
                    listOf(mediaCodecFactory, ffmpegFactory)
                }
            val orderedFactories =
                when {
                    pluginBackendFactory == null -> builtInFactories
                    activeVideoPluginComponent != null -> listOf(pluginBackendFactory) + builtInFactories
                    else -> builtInFactories + pluginBackendFactory
                }

            val layer = PausedVideoLayer(subtitleView ?: view, layerSize.first, layerSize.second)
            pausedLayer = layer
            showingSingleFrame = true
            return PausedFrameRenderer(layer, orderedFactories).also { pausedRenderer = it }
        }

        @Suppress("LongParameterList") // 聚合暂停插件后端独立协商与单实例串行交接所需依赖。
        private fun buildPluginPausedBackendFactory(
            selectedVideoFormat: Format?,
            targetMaxEdge: Int,
            configureMediaExtractor: (MediaExtractor) -> Int?,
            videoId: String?,
            videoTrackCount: Int,
            avioFactory: () -> PlaybackInput.SeekableFfmpegAvioHandle?,
        ): (() -> PausedFrameDecoderBackend?)? {
            val format = selectedVideoFormat ?: return null
            val options = currentOptions ?: return null
            val router = buildAudioDecoderRouter(options)
            val stepCandidates = router.resolveFrameStepPluginCandidates(format, format.id.orEmpty())
            if (stepCandidates.isEmpty()) return null
            val activeComp = activeVideoPluginComponent
            val chosen =
                stepCandidates.firstOrNull { it.record.trustKey.component == activeComp }
                    ?: stepCandidates.first()

            // 单实例上限插件或高分辨率 10 位预算不足以同时容纳双会话时，先保存连续状态释放活动会话再串行交接
            val neededPauseBytes =
                PluginSharedBufferPool.computeDefaultVideoOutputSlotBytes(
                    width = chosen.targetWidth,
                    height = chosen.targetHeight,
                    bitDepth = chosen.bitDepth,
                )?.let { slotBytes ->
                    slotBytes.toLong() * 2L + DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES.toLong() * 2L
                } ?: Long.MAX_VALUE
            val singleInstanceLimit = chosen.snapshot.effectiveMaxConcurrentSessions <= 1
            val budgetNeedsSerialHandoff = !pluginMemoryBudgetGuard.canReserve(neededPauseBytes)
            if (activeComp != null && (singleInstanceLimit || budgetNeedsSerialHandoff)) {
                suspendActivePluginVideoForFrameStep()
            }

            return {
                PluginPausedFrameBackend(
                    candidate = chosen,
                    mediaFormat = format,
                    targetMaxEdgePx = targetMaxEdge,
                    connectionManager = pluginCoordinator.connectionManager,
                    budgetGuard = pluginMemoryBudgetGuard,
                    configureMediaExtractor = configureMediaExtractor,
                    videoId = videoId,
                    engineVideoCount = videoTrackCount,
                    avioFactory = avioFactory,
                    onProcessDied = { reason ->
                        RedactingLogger.w("FrameStep", "暂停插件进程中断（$reason），自动尝试恢复或回退")
                    },
                )
            }
        }

        private fun suspendActivePluginVideoForFrameStep() {
            val session = exoPlayer ?: return
            val pluginRenderer = currentRenderersFactory?.pluginVideoRenderer ?: return
            if (suspendedPluginVideoForFrameStep) return
            val latch = CountDownLatch(1)
            runCatching {
                session
                    .createMessage(pluginRenderer)
                    .setType(PluginVideoRenderer.MSG_SUSPEND_FOR_FRAME_STEP)
                    .setPayload(latch)
                    .send()
                latch.await(FRAME_STEP_HANDOFF_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                suspendedPluginVideoForFrameStep = true
            }
        }

        private fun resumeActivePluginVideoAfterFrameStep() {
            if (!suspendedPluginVideoForFrameStep) return
            suspendedPluginVideoForFrameStep = false
            val session = exoPlayer ?: return
            val pluginRenderer = currentRenderersFactory?.pluginVideoRenderer ?: return
            val latch = CountDownLatch(1)
            runCatching {
                session
                    .createMessage(pluginRenderer)
                    .setType(PluginVideoRenderer.MSG_RESUME_FROM_FRAME_STEP)
                    .setPayload(latch)
                    .send()
                latch.await(FRAME_STEP_HANDOFF_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
        }

        override suspend fun render(
            target: Long,
            next: Long?,
            fast: Boolean,
        ): Boolean = renderPausedFrame(FrameTimestampKey(target, 0))

        override suspend fun renderFrame(
            target: FrameTimestampKey,
            next: FrameTimestampKey?,
            fast: Boolean,
        ): Boolean = renderPausedFrame(target)

        private suspend fun renderPausedFrame(
            target: Long,
            preparedCaption: Bitmap? = null,
        ): Boolean = renderPausedFrame(FrameTimestampKey(target, 0), preparedCaption)

        private suspend fun renderPausedFrame(
            target: FrameTimestampKey,
            preparedCaption: Bitmap? = null,
        ): Boolean {
            if (videoView?.holder?.surface?.isValid != true) return false
            val renderer = ensurePausedRenderer() ?: return false
            val dimensions =
                if (preparePausedFrame(renderer, target)) revealPausedFrame(renderer, preparedCaption) else null
            if (dimensions == null) return false
            pausedTargetUs = target.ptsUs
            if (preparedCaption == null) refreshPausedSubtitles()
            val sameRenderer = renderer === pausedRenderer
            if (sameRenderer) updatePresentedFrame(target.ptsUs, dimensions)
            return sameRenderer
        }

        private suspend fun preparePausedFrame(
            renderer: PausedFrameRenderer,
            target: FrameTimestampKey,
        ): Boolean {
            val targetUs = target.ptsUs
            if (targetUs !in sampleWindow || (targetUs + FORWARD_SAMPLE_WINDOW_US).coerceAtMost(durationUs) !in sampleWindow) {
                samples(
                    (targetUs - SAMPLE_PROBE_RADIUS_US).coerceAtLeast(0L),
                    (targetUs + SAMPLE_PROBE_RADIUS_US).coerceAtMost(durationUs + 1L),
                )
            }
            val success = renderer.show(target, windowPts)
            if (renderer !== pausedRenderer) return false
            if (!success) {
                if (frames.presented == null) {
                    releasePreview()
                    showingSingleFrame = false
                }
                return false
            }
            return true
        }

        private suspend fun revealPausedFrame(
            renderer: PausedFrameRenderer,
            caption: Bitmap?,
        ): PixelDimensions? {
            val layer = pausedLayer ?: return null
            val stateWidth = current.value.videoWidth
            val stateHeight = current.value.videoHeight
            val (revealWidth, revealHeight) =
                if (stateWidth > 0 && stateHeight > 0) stateWidth to stateHeight else renderer.decodedVideoSize ?: (0 to 0)
            if (!layer.isRevealed && !layer.reveal(revealWidth, revealHeight, videoScale, caption, zoom = videoZoom)) {
                releasePreview()
                showingSingleFrame = false
                return null
            }
            return PixelDimensions(revealWidth, revealHeight)
        }

        private fun updatePresentedFrame(
            target: Long,
            dimensions: PixelDimensions,
        ) {
            current.value =
                current.value.copy(
                    positionMs = target / MICROS_PER_MILLISECOND,
                    confirmedPositionMs = target / MICROS_PER_MILLISECOND,
                    status = PlaybackStatus.PAUSED,
                    preparingPausedFrame = false,
                    videoWidth = if (current.value.videoWidth > 0) current.value.videoWidth else dimensions.width,
                    videoHeight = if (current.value.videoHeight > 0) current.value.videoHeight else dimensions.height,
                )
        }

        override suspend fun enterFrameStepMode(): FrameStepResult =
            coroutineScope {
                cancelPreviewTransitions()
                if (!showingSingleFrame && pausedLayer != null) releasePreviewLayerOnly()
                if (playRequested || exoPlayer?.isPlaying == true) pause()
                if (!canStep) {
                    return@coroutineScope FrameStepResult.Unavailable(
                        FrameStepDirection.FORWARD,
                        FrameStepUnavailableReason.STREAM_NOT_SEEKABLE,
                    )
                }
                if (durationUs <= 0L || audioOnly || videoView?.holder?.surface?.isValid != true) {
                    return@coroutineScope FrameStepResult.Unavailable(
                        FrameStepDirection.FORWARD,
                        FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED,
                    )
                }
                val existingPresented = frames.presented?.takeIf { pausedLayer?.isRevealed == true }
                if (frameStepModeActive && existingPresented != null) {
                    return@coroutineScope frames.bindInitialAnchor(existingPresented)
                }
                val optionalCaption = pauseCaptionRequest
                optionalCaption?.cancel()
                val pendingFrame = frameRequest?.takeUnless { it === optionalCaption }
                val request = coroutineContext.job
                frameRequest = request
                frameStepModeActive = true
                steppedFromPauseAnchor = false
                val entryMs = pausedSeekMs ?: initialPausedPositionMs ?: current.value.positionMs
                entryPausedPositionMs = entryMs
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, positionMs = entryMs, preparingPausedFrame = true)
                resolveFrameStepRequest(request, pendingFrame, entryMs)
            }

        private suspend fun resolveFrameStepRequest(
            request: Job,
            pendingFrame: Job?,
            entryMs: Long,
        ): FrameStepResult {
            var screenThumb: Bitmap? = null
            return try {
                pendingFrame?.join()
                val awaitingInitialStart = pendingStartMs > 0L || awaitingStartOutputMs != null
                val presented = frames.presented?.takeIf { pausedLayer?.isRevealed == true }
                // 精确跳转会清空原暂停位置。即使 ExoPlayer 已确认跳转并清除 pausedSeekMs，
                // 也要沿用跳转目标，避免用 Surface 上的旧画面改写锚点。
                val seekTargetMs = pausedSeekMs ?: entryMs.takeIf { initialPausedPositionMs == null }
                if (presented == null && !awaitingInitialStart && seekTargetMs == null) {
                    screenThumb = captureVisibleVideoThumbnail()
                }
                val exactSwitchUs = pausedVideoSwitchTimeUs ?: presented
                val baseMs =
                    exactSwitchUs?.div(MICROS_PER_MILLISECOND)
                        ?: seekTargetMs
                        ?: initialPausedPositionMs.takeIf { awaitingInitialStart }
                        ?: exoPlayer?.currentPosition?.takeIf { it >= 0L }
                        ?: initialPausedPositionMs
                        ?: entryMs
                val anchorUs = resolveInitialFrameAnchor(baseMs, exactSwitchUs, screenThumb)
                if (anchorUs == null) {
                    frameStepModeActive = false
                    current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                    return FrameStepResult.Unavailable(
                        FrameStepDirection.FORWARD,
                        FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED,
                    )
                }
                preloadFrameStepAnchor(anchorUs, entryMs)
            } catch (cancelled: CancellationException) {
                if (frameRequest === request) {
                    frameStepModeActive = false
                    if (!playRequested) current.value = current.value.copy(preparingPausedFrame = false)
                }
                throw cancelled
            } catch (_: Exception) {
                frameStepModeActive = false
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
            } finally {
                screenThumb?.recycle()
                pendingFrame?.cancel()
                if (frameRequest === request) frameRequest = null
            }
        }

        private suspend fun preloadFrameStepAnchor(
            anchorUs: Long,
            entryMs: Long,
        ): FrameStepResult {
            val renderer = ensurePausedRenderer()
            if (renderer == null || !renderer.prepareInitialPreload(anchorUs, windowPts)) {
                frameStepModeActive = false
                releasePreview()
                showingSingleFrame = false
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                return FrameStepResult.Unavailable(
                    FrameStepDirection.FORWARD,
                    FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED,
                )
            }
            initialFrameAnchorUs = anchorUs
            return frames.bindInitialAnchor(anchorUs).also { result ->
                if (result is FrameStepResult.Success) {
                    pausedSeekMs = null
                    current.value =
                        current.value.copy(status = PlaybackStatus.PAUSED, positionMs = entryMs, preparingPausedFrame = false)
                } else {
                    frameStepModeActive = false
                    releasePreview()
                    showingSingleFrame = false
                    current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                }
            }
        }

        private fun resolveFrameStepRestoreAnchorUs(
            displayedUs: Long?,
            initialAnchorUs: Long?,
            entryMs: Long?,
        ): Long =
            displayedUs
                ?: initialAnchorUs
                ?: entryMs?.times(MICROS_PER_MILLISECOND)
                ?: (current.value.positionMs * MICROS_PER_MILLISECOND)

        override fun exitFrameStepMode() {
            frameStepModeActive = false
            frameRequest?.cancel()
            cancelPreviewTransitions()
            val displayed = frames.presented
            val moved = steppedFromPauseAnchor
            val wasRevealed = pausedLayer?.isRevealed == true
            val wasPluginVideoSuspended = suspendedPluginVideoForFrameStep
            val entryMs = entryPausedPositionMs
            val restoreAnchorUs = resolveFrameStepRestoreAnchorUs(displayed, initialFrameAnchorUs, entryMs)
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            frames.reset()
            if (current.value.preparingPausedFrame) {
                current.value = current.value.copy(preparingPausedFrame = false)
            }
            val session = exoPlayer
            if (!showingSingleFrame && !wasPluginVideoSuspended) {
                releasePreview()
                return
            }
            val needsSeekReset = (moved && wasRevealed && displayed != null) || wasPluginVideoSuspended
            if (!needsSeekReset || session == null) {
                showingSingleFrame = false
                releasePreview()
                val stableMs = entryMs ?: current.value.positionMs
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, positionMs = stableMs)
                refreshActiveSubtitleSurface()
                return
            }
            val nextPts = windowPts.firstOrNull { it > restoreAnchorUs }
            val seekMs = calibratedFrameSeekMs(restoreAnchorUs, nextPts)
            val targetMs = restoreAnchorUs / MICROS_PER_MILLISECOND
            releaseRendererOnly()
            pausedSeekMs = targetMs
            initialPausedPositionMs = targetMs
            val baseline = videoDisplayedPictures()
            session.setSeekParameters(SeekParameters.EXACT)
            session.seekTo(seekMs)
            current.value = current.value.copy(status = PlaybackStatus.PAUSED, positionMs = targetMs, confirmedPositionMs = targetMs)
            val job =
                previewScope.launch {
                    delay(EXIT_FRAME_SETTLE_DELAY_MS.milliseconds)
                    val deadline = SystemClock.elapsedRealtime() + EXIT_FRAME_SYNC_TIMEOUT_MS
                    while (exoPlayer === session && !playRequested && !frameStepModeActive && SystemClock.elapsedRealtime() < deadline) {
                        if (videoDisplayedPictures() > baseline) break
                        delay(16.milliseconds)
                    }
                    if (!frameStepModeActive && !playRequested) {
                        val restoreFastSeek = currentOptions?.fastSeek == true
                        session.setSeekParameters(if (restoreFastSeek) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
                        refreshOutputBaseline()
                        pausedSeekMs = null
                        showingSingleFrame = false
                        releasePreviewLayerOnly()
                        current.value =
                            current.value.copy(
                                status = PlaybackStatus.PAUSED,
                                positionMs = targetMs,
                                confirmedPositionMs = targetMs,
                            )
                        refreshActiveSubtitleSurface()
                    }
                }
            exitFrameStepJob = job
            job.invokeOnCompletion { if (exitFrameStepJob === job) exitFrameStepJob = null }
        }

        private suspend fun resolveInitialFrameAnchor(
            baseMs: Long,
            exactTimeUs: Long?,
            screenThumb: Bitmap?,
        ): Long? {
            val duration = durationUs
            if (duration <= 0L) return null
            val pivotUs = (exactTimeUs ?: (baseMs.coerceAtLeast(0L) * MICROS_PER_MILLISECOND)).coerceIn(0L, duration)
            val localSamples = findSamplesNear(pivotUs, duration)
            val defaultAnchor =
                if (exactTimeUs != null) {
                    localSamples.lastOrNull { it <= exactTimeUs } ?: localSamples.firstOrNull()
                } else {
                    resolvePauseAnchorPtsUs(localSamples, baseMs, duration)
                } ?: return null
            return if (screenThumb == null || exactTimeUs != null) {
                defaultAnchor
            } else {
                refineAnchorWithThumbnail(defaultAnchor, windowPts.ifEmpty { localSamples }, screenThumb)
            }
        }

        private suspend fun findSamplesNear(
            pivotUs: Long,
            duration: Long,
        ): List<Long> {
            var searchWindow = SAMPLE_PROBE_RADIUS_US
            var localSamples = emptyList<Long>()
            while (localSamples.isEmpty()) {
                val start = (pivotUs - searchWindow).coerceAtLeast(0L)
                val end = (pivotUs + searchWindow).coerceAtMost(duration + 1L)
                localSamples = samples(start, end).distinct().sorted()
                if (localSamples.isNotEmpty() || (start == 0L && end > duration)) break
                searchWindow = (searchWindow * 2L).coerceAtMost(duration + 1L)
            }
            return localSamples
        }

        private suspend fun refineAnchorWithThumbnail(
            defaultAnchor: Long,
            fullList: List<Long>,
            screenThumb: Bitmap,
        ): Long {
            val candidates = frameAnchorCandidates(defaultAnchor, fullList)
            if (candidates.size <= 1) return defaultAnchor
            val renderer = ensurePausedRenderer() ?: return defaultAnchor
            return renderer.resolveInitialAnchor(candidates, defaultAnchor, fullList, screenThumb)
        }

        private fun frameAnchorCandidates(
            defaultAnchor: Long,
            fullList: List<Long>,
        ): List<Long> {
            val idx = fullList.indexOf(defaultAnchor)
            if (idx < 0) return emptyList()
            val lookbackIdx = fullList.indexOfFirst { it >= defaultAnchor - CALIBRATION_LOOKBACK_US }
            val minFromIdx = (idx - CALIBRATION_MAX_BACKWARD_FRAMES).coerceAtLeast(0)
            val fromIdx =
                minOf(
                    if (lookbackIdx >= 0) lookbackIdx else idx,
                    idx - CALIBRATION_MIN_BACKWARD_FRAMES,
                ).coerceIn(minFromIdx, idx)
            val lookaheadIdx = fullList.indexOfLast { it <= defaultAnchor + CALIBRATION_LOOKAHEAD_US }
            val maxToIdx = (idx + CALIBRATION_MAX_FORWARD_FRAMES).coerceAtMost(fullList.lastIndex)
            val toIdx =
                maxOf(
                    if (lookaheadIdx >= 0) lookaheadIdx else idx,
                    idx + CALIBRATION_MIN_FORWARD_FRAMES,
                ).coerceIn(idx, maxToIdx)
            return fullList.subList(fromIdx, toIdx + 1)
        }

        private suspend fun captureVisibleVideoThumbnail(): Bitmap? {
            val view = videoView ?: return null
            if (!view.isAttachedToWindow || !view.holder.surface.isValid || view.width <= 0 || view.height <= 0) return null
            val surfaceFrame = view.holder.surfaceFrame
            val videoWidth = current.value.videoWidth.takeIf { it > 0 } ?: input?.videoDisplayWidth ?: 0
            val videoHeight = current.value.videoHeight.takeIf { it > 0 } ?: input?.videoDisplayHeight ?: 0
            val cropBounds =
                FrameAnchorCalibrator.computeVideoCaptureBounds(
                    view = PixelDimensions(view.width, view.height),
                    surface = PixelDimensions(surfaceFrame.width(), surfaceFrame.height()),
                    video = PixelDimensions(videoWidth, videoHeight),
                    mode = videoScale,
                    zoom = videoZoom,
                )
            val srcRect = cropBounds?.let { Rect(it.left, it.top, it.right, it.bottom) }
            val surfaceCopy =
                requestPixelCopyBitmap { dest, listener, handler ->
                    if (srcRect != null) {
                        PixelCopy.request(view, srcRect, dest, listener, handler)
                    } else {
                        PixelCopy.request(view, dest, listener, handler)
                    }
                }
            if (surfaceCopy != null) {
                if (!isUniformThumbnail(surfaceCopy)) return surfaceCopy
                surfaceCopy.recycle()
            }
            return null
        }

        private suspend fun requestPixelCopyBitmap(
            requestBlock: (Bitmap, PixelCopy.OnPixelCopyFinishedListener, Handler) -> Unit,
        ): Bitmap? {
            val dest = createBitmap(FrameAnchorCalibrator.THUMB_WIDTH, FrameAnchorCalibrator.THUMB_HEIGHT, Bitmap.Config.ARGB_8888)
            val result = CompletableDeferred<Int>()
            val timedOut = AtomicBoolean(false)
            val listener =
                PixelCopy.OnPixelCopyFinishedListener { code ->
                    if (timedOut.get()) dest.recycle() else result.complete(code)
                }
            try {
                requestBlock(dest, listener, mainHandler)
            } catch (_: Exception) {
                dest.recycle()
                return null
            }
            val code = withTimeoutOrNull(PIXEL_COPY_TIMEOUT_MS.milliseconds) { result.await() }
            if (code == null) {
                if (!result.isCompleted) {
                    timedOut.set(true)
                    if (result.isCompleted) dest.recycle()
                } else {
                    dest.recycle()
                }
                return null
            }
            if (code == PixelCopy.SUCCESS) return dest
            dest.recycle()
            return null
        }

        private fun isUniformThumbnail(bitmap: Bitmap): Boolean {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return FrameAnchorCalibrator.isUniformPixels(pixels, bitmap.width, bitmap.height)
        }

        override suspend fun step(direction: FrameStepDirection): FrameStepResult =
            coroutineScope {
                if (playRequested || exoPlayer?.isPlaying == true) pause()
                if (!frameStepModeActive || frames.presented == null) {
                    val entered = enterFrameStepMode()
                    if (entered is FrameStepResult.Unavailable) {
                        return@coroutineScope FrameStepResult.Unavailable(direction, entered.reason)
                    }
                }
                val pendingFrame = frameRequest
                val request = coroutineContext.job
                frameRequest = request
                try {
                    withOperationFailure(
                        recover = { _ ->
                            FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
                        },
                    ) {
                        pendingFrame?.join()
                        frames.step(direction).also {
                            if (it is FrameStepResult.Success) {
                                steppedFromPauseAnchor = it.presentedPtsUs != initialFrameAnchorUs
                                pausedVideoSwitchTimeUs = null
                            }
                        }
                    }
                } finally {
                    pendingFrame?.cancel()
                    if (frameRequest === request) frameRequest = null
                }
            }

        override suspend fun setSpeed(speed: Float): Boolean {
            if (speed !in MIN_PLAYBACK_SPEED..MAX_PLAYBACK_SPEED) return false
            val session = exoPlayer ?: return false
            val ready =
                withTimeoutOrNull(5.seconds) {
                    state.first { it.status !in setOf(PlaybackStatus.OPENING, PlaybackStatus.BUFFERING) }
                }
            // 已播放结束的会话仍可重新开始，先恢复临时变速前的倍率。
            if (session !== exoPlayer || ready?.status !in setOf(PlaybackStatus.PLAYING, PlaybackStatus.PAUSED, PlaybackStatus.COMPLETED)) {
                return false
            }
            this.speed = speed
            val stretch = timeStretchOverride ?: settings.advanced.timeStretchingAudio
            session.playbackParameters = PlaybackParameters(speed, if (stretch) 1f else speed)
            return true
        }

        override fun setTimeStretching(enabled: Boolean): Boolean {
            val session = exoPlayer ?: return false
            if (current.value.status !in setOf(PlaybackStatus.PLAYING, PlaybackStatus.PAUSED)) return false
            timeStretchOverride = enabled
            session.playbackParameters = PlaybackParameters(speed, if (enabled) 1f else speed)
            return true
        }

        override fun setAudioDelay(delayUs: Long) {
            audioDelay = delayUs
        }

        override fun setSubtitleDelay(delayUs: Long) {
            subtitleDelay = delayUs
            if (showingSingleFrame || pausedLayer != null) {
                refreshPausedSubtitles()
            } else {
                val posUs = (exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: current.value.positionMs) * MICROS_PER_MILLISECOND
                subtitleRenderer?.refreshAt(posUs)
                refreshActiveSubtitleSurface()
            }
        }

        private fun currentPausedSubtitle(): String? =
            if (explicitSubtitle) {
                selectedSubtitleId
            } else {
                current.value.subtitleTracks.firstOrNull { it.selected }?.id
            }

        private fun refreshPausedSubtitles() {
            captionCapture?.cancel()
            captionCapture = null
            val target = pausedTargetUs ?: return
            val layer = pausedLayer ?: return
            layer.showCaptions(null)
            val trackId = currentPausedSubtitle() ?: return
            val job =
                previewScope.launch {
                    val bitmap = renderPausedCaptionBitmap(trackId, target)
                    try {
                        if (pausedLayer === layer) layer.showCaptions(bitmap)
                    } finally {
                        bitmap?.recycle()
                    }
                }
            captionCapture = job
            job.invokeOnCompletion { if (captionCapture === job) captionCapture = null }
        }

        private suspend fun renderPausedCaptionBitmap(
            trackId: String,
            targetUs: Long,
        ): Bitmap? {
            val view = videoView ?: return null
            val sessionState = current.value
            val videoW = sessionState.videoWidth
            val videoH = sessionState.videoHeight
            if (videoW <= 0 || videoH <= 0) return null
            val sampleTimeUs = targetUs - subtitleDelay
            val external = externalSubtitles.findById(trackId)
            val outOfBounds =
                sampleTimeUs < 0L ||
                    (external == null && sessionState.durationMs > 0L && sampleTimeUs >= sessionState.durationMs * MICROS_PER_MILLISECOND)
            if (outOfBounds) return null
            val factor =
                minOf(
                    1.0,
                    view.width.toDouble() / videoW,
                    view.height.toDouble() / videoH,
                    1920.0 / maxOf(videoW, videoH),
                )
            val outW = (videoW * factor).roundToInt().coerceAtLeast(1)
            val outH = (videoH * factor).roundToInt().coerceAtLeast(1)
            return withOperationFailure(
                recover = { failure ->
                    RedactingLogger.w("FrameStep", "无法绘制暂停字幕：${failure.javaClass.simpleName}")
                    null
                },
            ) {
                if (external != null) {
                    val useLibass = subtitleOverlayRenderer.canUseLibass(external.document)
                    return@withOperationFailure withContext(io) {
                        val active = if (useLibass) emptyList() else external.document.activeCues(sampleTimeUs)
                        subtitleOverlayRenderer.renderToBitmap(
                            width = outW,
                            height = outH,
                            payload =
                                SubtitleRenderPayload(
                                    document = external.document,
                                    activeCues = active,
                                    bitmapCues = emptyList(),
                                    sampleTimeUs = sampleTimeUs,
                                    settings = settings.subtitle,
                                    storageWidth = videoW,
                                    storageHeight = videoH,
                                ),
                        )
                    }
                }
                val indexed = withContext(io) { input?.indexedCaption(trackId, sampleTimeUs) }
                if (indexed != null) {
                    if (indexed.text.isEmpty()) return@withOperationFailure null
                    return@withOperationFailure withContext(io) {
                        val doc = SubtitleParser.parse(indexed.text, indexed.extension)
                        val active =
                            if (subtitleOverlayRenderer.canUseLibass(doc)) {
                                emptyList()
                            } else {
                                doc.activeCues(indexed.renderTimeUs)
                            }
                        subtitleOverlayRenderer.renderToBitmap(
                            width = outW,
                            height = outH,
                            payload =
                                SubtitleRenderPayload(
                                    document = doc,
                                    activeCues = active,
                                    bitmapCues = emptyList(),
                                    sampleTimeUs = indexed.renderTimeUs,
                                    settings = settings.subtitle,
                                    storageWidth = videoW,
                                    storageHeight = videoH,
                                ),
                        )
                    }
                }
                val (doc, active) = subtitleRenderer?.snapshotAt(sampleTimeUs) ?: (null to emptyList())
                val bitmapCuesSnapshot = lastBitmapCues
                withContext(io) {
                    subtitleOverlayRenderer.renderToBitmap(
                        width = outW,
                        height = outH,
                        payload =
                            SubtitleRenderPayload(
                                document = doc,
                                activeCues = active,
                                bitmapCues = bitmapCuesSnapshot,
                                sampleTimeUs = sampleTimeUs,
                                settings = settings.subtitle,
                                storageWidth = videoW,
                                storageHeight = videoH,
                            ),
                    )
                }
            }
        }

        override fun setEqualizer(curve: EqualizerCurve?) {
            equalizer = curve
            audioEffectsProcessor.setEqualizer(curve)
        }

        override fun setScale(mode: VideoScaleMode) {
            videoScale = mode
            surfaceManager?.updateScaleMode(mode)
            if (pausedTargetUs != null) {
                pausedLayer?.layout(current.value.videoWidth, current.value.videoHeight, mode, zoom = videoZoom)
            }
            refreshActiveSubtitleSurface()
        }

        override fun setZoom(zoom: Float) {
            val clamped = zoom.coerceIn(MIN_VIDEO_ZOOM, MAX_VIDEO_ZOOM)
            if (videoZoom == clamped) return
            videoZoom = clamped
            surfaceManager?.updateZoom(clamped)
            if (pausedTargetUs != null) {
                pausedLayer?.layout(current.value.videoWidth, current.value.videoHeight, videoScale, zoom = clamped)
            }
            refreshActiveSubtitleSurface()
        }

        override fun setSessionDecodeMode(mode: VideoDecodeMode?) {
            if (sessionDecodeModeOverride == mode && !sessionVideoFallbackActive) return
            val session = exoPlayer
            val sourceInput = input
            if (session != null && sourceInput != null) {
                rebuildSessionAtCurrentPosition(
                    session = session,
                    sourceInput = sourceInput,
                    beforeRestart = {
                        sessionDecodeModeOverride = mode
                        sessionVideoFallbackActive = false
                    },
                )
            } else {
                sessionDecodeModeOverride = mode
                sessionVideoFallbackActive = false
                publishDecoderInfo()
            }
        }

        override fun setSessionAudioBackend(backendKey: String?): Boolean {
            if (sessionAudioBackendOverrideKey == backendKey) return true
            val session = exoPlayer
            val sourceInput = input
            if (session != null && sourceInput != null) {
                return rebuildSessionAtCurrentPosition(
                    session = session,
                    sourceInput = sourceInput,
                    beforeRestart = {
                        sessionAudioBackendOverrideKey = backendKey
                        activeAudioFallbackReason = null
                    },
                )
            }
            sessionAudioBackendOverrideKey = backendKey
            activeAudioFallbackReason = null
            publishDecoderInfo()
            return true
        }

        override fun setSessionVideoBackend(backendKey: String?): Boolean {
            if (sessionVideoBackendOverrideKey == backendKey) return true
            val session = exoPlayer
            val sourceInput = input
            if (session != null && sourceInput != null) {
                return rebuildSessionAtCurrentPosition(
                    session = session,
                    sourceInput = sourceInput,
                    beforeRestart = {
                        sessionVideoBackendOverrideKey = backendKey
                        activeVideoFallbackReason = null
                    },
                )
            }
            sessionVideoBackendOverrideKey = backendKey
            activeVideoFallbackReason = null
            publishDecoderInfo()
            return true
        }

        private fun handlePluginInvalidatedOnMain(
            component: PluginComponentId,
            reason: String,
        ) {
            val isActiveAudio = activeAudioPluginComponent == component
            val isActiveVideo = activeVideoPluginComponent == component
            val encodedKey = PluginPreferenceCodec.encodePluginBackendKey(component)
            if (sessionAudioBackendOverrideKey == encodedKey) {
                sessionAudioBackendOverrideKey = null
            }
            if (sessionVideoBackendOverrideKey == encodedKey) {
                sessionVideoBackendOverrideKey = null
            }
            if (!isActiveAudio && !isActiveVideo) {
                publishDecoderInfo()
                return
            }
            pluginCoordinator.setPluginActiveInPlayback(component, false)
            val causeLabel = formatPluginInvalidationLabel(reason)
            if (isActiveAudio) {
                activeAudioPluginComponent = null
                activeAudioPluginVersion = null
                activeAudioPreparing = false
                activeAudioFallbackReason = "当前音频插件$causeLabel，已自动切换至备用解码器"
            }
            if (isActiveVideo) {
                activeVideoPluginComponent = null
                activeVideoPluginVersion = null
                activeVideoPixelFormatLabel = null
                activeVideoColorInfoLabel = null
                activeVideoPreparing = false
                activeVideoFallbackReason = "当前视频插件$causeLabel，已自动切换至备用解码器"
            }
            val session = exoPlayer ?: return
            val sourceInput = input ?: return
            val rebuilt = rebuildSessionAtCurrentPosition(session, sourceInput)
            if (!rebuilt) {
                if (isActiveAudio) {
                    activeAudioFallbackReason = "当前音频插件已失效，顺序流暂不支持原位切换，已停止插件输出，请重新打开"
                }
                if (isActiveVideo) {
                    activeVideoFallbackReason = "当前视频插件已失效，顺序流暂不支持原位切换，已停止插件输出，请重新打开"
                }
                publishDecoderInfo()
            }
        }

        private fun formatPluginInvalidationLabel(reason: String): String =
            when (reason) {
                "user_disabled" -> "已被禁用"
                "user_revoked" -> "信任已撤销"
                "package_uninstalled", "package_or_service_removed" -> "已卸载"
                "signature_changed" -> "签名已变更"
                else -> "已更新或失效"
            }

        private fun rebuildSessionAtCurrentPosition(
            session: ExoPlayer,
            sourceInput: PlaybackInput,
            beforeRestart: () -> Unit = {},
        ): Boolean {
            val frameStepVisible = frameStepModeActive || showingSingleFrame || pausedLayer?.isRevealed == true
            val presentedUs = frames.presented
            val visibleFrameUs = if (frameStepVisible) (presentedUs ?: pausedVideoSwitchTimeUs) else null
            val targetMs =
                HybridDecodePolicy.resolveSessionRebuildPositionMs(
                    visibleFrameUs = visibleFrameUs,
                    pausedSeekMs = pausedSeekMs,
                    exoPositionMs = session.currentPosition,
                    confirmedPositionMs = current.value.confirmedPositionMs,
                    statePositionMs = current.value.positionMs,
                )
            if (!HybridDecodePolicy.canRebuildSessionAtPosition(sourceInput.canResume, targetMs)) {
                return false
            }
            val nextPts = presentedUs?.let { pts -> windowPts.firstOrNull { it > pts } }
            val seekPosMs =
                if (frameStepVisible && presentedUs != null) {
                    calibratedFrameSeekMs(presentedUs, nextPts)
                } else {
                    targetMs
                }
            val paused = !playRequested
            beforeRestart()
            startPlayer(
                positionMs = seekPosMs,
                paused = paused,
                exactInitialSeek = frameStepVisible || paused,
                displayPositionMs = targetMs.takeIf { paused },
            )
            return true
        }

        override fun updateSettings(settings: AppSettings) {
            val previous = this.settings
            this.settings = settings
            if (previous.playback.decodeMode != settings.playback.decodeMode) {
                sessionVideoFallbackActive = false
            }
            val session = exoPlayer ?: return
            val sourceInput = input ?: return
            val oldOptions = currentOptions
            val desiredStretch =
                if (previous.advanced.timeStretchingAudio != settings.advanced.timeStretchingAudio) {
                    timeStretchOverride = null
                    settings.advanced.timeStretchingAudio
                } else {
                    timeStretchOverride ?: settings.advanced.timeStretchingAudio
                }
            val newOptions =
                ExoFfmpegOptionsMapper.map(
                    settings = settings.copy(advanced = settings.advanced.copy(timeStretchingAudio = desiredStretch)),
                    isLan = openedSource is MediaSource.LanVideo,
                    hdrDisplay = hdrDisplay(),
                    hdrContent = sourceInput.hdrSource || (!sourceInput.exact && sourceInput.videoMime == null),
                    sessionDecodeModeOverride = sessionDecodeModeOverride,
                    sessionVideoFallbackActive = sessionVideoFallbackActive,
                    sessionAudioFallbackToFfmpeg = faultIsolator.audioFallbackToFfmpeg,
                )
            val pluginPrefsChanged = previous.advanced.pluginPreferences != settings.advanced.pluginPreferences
            val pipelineChanged = hasPipelineOptionsChanged(oldOptions, newOptions) || pluginPrefsChanged
            if (pipelineChanged && rebuildSessionAtCurrentPosition(session, sourceInput)) {
                return
            }
            currentOptions =
                if (pipelineChanged && oldOptions != null) {
                    oldOptions.copy(fastSeek = newOptions.fastSeek)
                } else {
                    newOptions
                }
            publishDecoderInfo()
            session.setSeekParameters(if (newOptions.fastSeek) SeekParameters.CLOSEST_SYNC else SeekParameters.EXACT)
            session.playbackParameters = PlaybackParameters(speed, if (desiredStretch) 1f else speed)
            lastExternalRenderKey = null
            if (showingSingleFrame || pausedLayer != null) {
                refreshPausedSubtitles()
            } else {
                refreshActiveSubtitleSurface()
            }
        }

        private fun hasPipelineOptionsChanged(
            old: ExoFfmpegOptions?,
            next: ExoFfmpegOptions,
        ): Boolean = old != null && old.copy(fastSeek = next.fastSeek) != next

        override fun mediaInfo(): String {
            if (exoPlayer == null) return ""
            val rawContainer =
                input?.containerMime?.takeIf(String::isNotBlank)
                    ?: videoTracksById.values.firstOrNull()?.format?.containerMimeType?.takeIf(String::isNotBlank)
                    ?: audioTracksById.values.firstOrNull()?.format?.containerMimeType?.takeIf(String::isNotBlank)
                    ?: EXTENSION_TO_CONTAINER_MIME[openedSource?.displayName?.substringAfterLast('.', "")?.lowercase()]
            val container = formatContainerDisplayName(rawContainer)
            val header = listOfNotNull("容器：$container", input?.colorDescription)
            val pipelineLines = HybridDecodePolicy.formatDecoderPipelineLines(current.value.decoderInfo)
            val videos =
                videoTracksById.values.map { ref ->
                    val fmt = ref.format
                    val codec = fmt.codecs?.takeIf(String::isNotBlank) ?: fmt.sampleMimeType.orEmpty()
                    val fps = if (fmt.frameRate > 0f) " · ${fmt.frameRate} fps" else ""
                    "视频 $codec · ${fmt.width} × ${fmt.height}$fps"
                }
            val audios =
                audioTracksById.values.map { ref ->
                    val fmt = ref.format
                    val codec = fmt.codecs?.takeIf(String::isNotBlank) ?: fmt.sampleMimeType.orEmpty()
                    "音频 $codec · ${fmt.sampleRate} Hz · ${fmt.channelCount} 声道"
                }
            val subs =
                embeddedSubtitlesById.values.map { ref ->
                    val fmt = ref.format
                    val codec = fmt.codecs?.takeIf(String::isNotBlank) ?: fmt.sampleMimeType.orEmpty()
                    "字幕 $codec · ${fmt.language.orEmpty()}"
                }
            return buildList {
                addAll(header)
                addAll(pipelineLines)
                addAll(videos)
                addAll(audios)
                addAll(subs)
            }.joinToString("\n")
        }

        private fun formatContainerDisplayName(rawMime: String?): String {
            val mime = rawMime?.trim()?.takeIf(String::isNotEmpty) ?: return "未知"
            val label = CONTAINER_MIME_LABELS[mime.lowercase()]
            return if (label != null) "$label ($mime)" else mime
        }

        private fun releaseExoPlayer() {
            pendingScrubJob?.cancel()
            pendingScrubJob = null
            scrubbingActive = false
            progressPollJob?.cancel()
            progressPollJob = null
            currentRenderersFactory = null
            clearActiveAudioPluginTracking()
            clearActiveVideoPluginTracking()
            val session = exoPlayer.also { exoPlayer = null }
            trackSelector = null
            subtitleRenderer = null
            videoDecoderCounters = null
            session?.removeListener(playerListener)
            session?.removeAnalyticsListener(analyticsListener)
            session?.release()
            surfaceManager?.close()
            surfaceManager = null
        }

        private fun cancelPreviewTransitions() {
            resumeRevealJob?.cancel()
            resumeRevealJob = null
            exitFrameStepJob?.cancel()
            exitFrameStepJob = null
        }

        private fun releaseRendererOnly() {
            pausedTargetUs = null
            captionCapture?.cancel()
            captionCapture = null
            pausedRenderer?.cancelPendingPrefetch()
            pausedRenderer?.close()
            pausedRenderer = null
            resumeActivePluginVideoAfterFrameStep()
        }

        private fun releasePreviewLayerOnly() {
            pausedLayer?.close()
            pausedLayer = null
        }

        private fun releasePreview() {
            cancelPreviewTransitions()
            releaseRendererOnly()
            releasePreviewLayerOnly()
        }

        private fun releaseSession() {
            containerFontsJob?.cancel()
            containerFontsJob = null
            subtitleWindowLoader.cancelAll()
            subtitleWindowLoader.clearFailedDocuments()
            subtitleOverlayRenderer.resetSession()
            pausedVideoSwitchTimeUs = null
            suspendedPositionMs = null
            suspendedFrameUs = null
            releasePreview()
            input?.stopBridge()
            releaseExoPlayer()
            input?.close()
            input = null
            playRequested = false
        }

        override fun stop() {
            generation++
            openedSource = null
            cancelPreviewTransitions()
            activeSeekGuard.clear()
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            videoDisabledForBackground = false
            restorePausedFrameOnSurface = false
            selectedVideoId = null
            sessionDecodeModeOverride = null
            sessionAudioBackendOverrideKey = null
            sessionVideoBackendOverrideKey = null
            sessionVideoFallbackActive = false
            activeAudioFallbackReason = null
            activeVideoFallbackReason = null
            clearActiveAudioPluginTracking()
            clearActiveVideoPluginTracking()
            lastFailedPluginBackend = null
            lastFailedVideoPluginBackend = null
            lastVideoPluginMetrics = PluginVideoSessionMetrics()
            faultIsolator.reset()
            resetActiveDecoderTracking()
            frameRequest?.cancel()
            frames.reset()
            showingSingleFrame = false
            videoZoom = 1f
            externalSubtitles.clear()
            externalAudios.clear()
            clearPendingExternalAudio()
            releaseSession()
            subtitleOverlayRenderer.clearSurface(subtitleView)
            current.value = PlaybackSessionState()
        }

        /**
         * 配置当前引擎实例使用的插件注册表、会话打开器与音频选路偏好（供阶段 3 设置页及集成测试注入）。
         *
         * @param registryManager 已初始化的插件注册表管理器。
         * @param sessionOpener 可选自定义音频插件会话打开器，为空时自动基于 [PluginConnectionManager] 构造默认实现。
         * @param routingPolicy 可选音频选路偏好覆盖，为空时按全局播放选项动态推导。
         */
        internal fun configurePluginAudioRuntime(
            registryManager: PluginRegistryManager,
            sessionOpener: PluginAudioSessionOpener? = null,
            routingPolicy: AudioRoutingPolicy? = null,
        ) {
            pluginRegistryManager = registryManager
            pluginAudioSessionOpener = sessionOpener
            audioRoutingPolicyOverride = routingPolicy
        }

        /**
         * 更新当前引擎的音频选路偏好覆盖（如按格式首选、当前媒体临时覆盖或插件排序）。
         *
         * @param policy 新的音频选路偏好；为空时恢复默认自动补充/软件音频优先策略。
         */
        internal fun setAudioRoutingPolicy(policy: AudioRoutingPolicy?) {
            audioRoutingPolicyOverride = policy
        }

        private fun buildHybridRenderersFactory(options: ExoFfmpegOptions): HybridRenderersFactory {
            val router = buildAudioDecoderRouter(options)
            currentDecoderRouter = router
            val audioOpener = resolvePluginAudioSessionOpener()
            val videoOpener = resolvePluginVideoSessionOpener()
            lateinit var factory: HybridRenderersFactory
            factory =
                HybridRenderersFactory(
                    context = context,
                    options = options,
                    videoFrameSink = ffmpegVideoFrameSink,
                    audioEffectsProcessor = audioEffectsProcessor,
                    audioDelayUsProvider = { audioDelay },
                    subtitleDelayUsProvider = { subtitleDelay },
                    defaultCharsetProvider = ::resolveDefaultSubtitleCharset,
                    onSubtitleRendererCreated = { renderer -> subtitleRenderer = renderer },
                    onSubtitleUpdate = ::onEmbeddedSubtitleUpdate,
                    hostStereoDownmixProcessor = hostStereoDownmixProcessor,
                    floatToPcm16BridgeProcessor = floatToPcm16BridgeProcessor,
                    decoderRouter = router,
                    pluginAudioSessionOpener = audioOpener,
                    onPluginAudioBackendFailed = { trackId, component, versionCode, sessionId, category, reason ->
                        lastFailedPluginBackend = component to versionCode
                        faultIsolator.recordFailedAudioBackend(trackId, DecoderBackendId.Plugin(component), versionCode)
                        ensurePluginRegistryInitialized().recordSessionFailure(
                            component = component,
                            pluginVersionCode = versionCode,
                            sessionId = sessionId,
                            category = category,
                            reason = reason,
                        )
                    },
                    onPluginAudioDecoderActive = { decoderName, outputFloat, sourceChannels ->
                        mainHandler.post {
                            if (currentRenderersFactory !== factory || decoderName == null) return@post
                            activeAudioDecoderName = decoderName
                            activeAudioIsFfmpeg = false
                            activeAudioOutputFloat = outputFloat
                            if (sourceChannels > 0) activeAudioSourceChannels = sourceChannels
                            activeAudioStereoDownmixed =
                                HybridDecodePolicy.resolveAudioStereoDownmixed(
                                    audioIsFfmpeg = false,
                                    sourceChannels = sourceChannels,
                                    outputChannels = if (hostStereoDownmixProcessor.isDownmixingActive) 2 else sourceChannels,
                                    hostDownmixActive = hostStereoDownmixProcessor.isDownmixingActive,
                                )
                            publishDecoderInfo()
                        }
                    },
                    onPluginAudioActiveStateChanged = { state ->
                        mainHandler.post { handlePluginAudioActiveStateOnMain(factory, state) }
                    },
                    pluginVideoFrameSink = ffmpegVideoFrameSink,
                    pluginVideoSessionOpener = videoOpener,
                    onPluginVideoBackendFailed = { trackId, component, versionCode, sessionId, category, reason ->
                        lastFailedVideoPluginBackend = component to versionCode
                        faultIsolator.recordFailedVideoBackend(trackId, DecoderBackendId.Plugin(component), versionCode)
                        ensurePluginRegistryInitialized().recordSessionFailure(
                            component = component,
                            pluginVersionCode = versionCode,
                            sessionId = sessionId,
                            category = category,
                            reason = reason,
                        )
                    },
                    onPluginVideoActiveStateChanged = { state ->
                        mainHandler.post { handlePluginVideoActiveStateOnMain(factory, state) }
                    },
                    onPluginVideoMetricsUpdated = { updated -> lastVideoPluginMetrics = updated },
                )
            currentRenderersFactory = factory
            return factory
        }

        private fun handlePluginAudioActiveStateOnMain(
            factory: HybridRenderersFactory,
            state: PluginAudioActiveState,
        ) {
            if (currentRenderersFactory !== factory) return
            val prevComp = activeAudioPluginComponent
            val targetComp = state.component
            if (prevComp != null && prevComp != targetComp && activeVideoPluginComponent != prevComp) {
                pluginCoordinator.setPluginActiveInPlayback(prevComp, false)
            }
            if (targetComp == null) {
                clearActiveAudioPluginTracking()
                publishDecoderInfo()
                return
            }
            val registry = ensurePluginRegistryInitialized()
            val stillEligible = registry.getEligiblePlugins().any { it.trustKey.component == targetComp }
            if (!stillEligible) {
                // 播放线程回调晚于主线程失效事件到达：绝不回标“使用中”，立即触发安全回退
                clearActiveAudioPluginTracking()
                if (activeVideoPluginComponent != targetComp) {
                    pluginCoordinator.setPluginActiveInPlayback(targetComp, false)
                }
                activeAudioFallbackReason = "当前音频插件已失效，已自动切换至备用解码器"
                val session = exoPlayer
                val sourceInput = input
                if (session == null || sourceInput == null || !rebuildSessionAtCurrentPosition(session, sourceInput)) {
                    publishDecoderInfo()
                }
                return
            }
            activeAudioPluginComponent = targetComp
            pluginCoordinator.setPluginActiveInPlayback(targetComp, true)
            val discoveredName =
                registry
                    .getDiscoveredPlugins()
                    .firstOrNull { it.component == targetComp }
                    ?.versionName
                    ?.takeIf(String::isNotBlank)
            activeAudioPluginVersion = discoveredName ?: state.pluginVersion
            activeAudioPreparing = !state.outputReady
            if (state.decoderName != null) {
                activeAudioDecoderName = state.decoderName
                activeAudioIsFfmpeg = false
            }
            activeAudioOutputFloat = state.outputFloat
            if (state.sourceChannels > 0) activeAudioSourceChannels = state.sourceChannels
            activeAudioStereoDownmixed =
                HybridDecodePolicy.resolveAudioStereoDownmixed(
                    audioIsFfmpeg = false,
                    sourceChannels = state.sourceChannels,
                    outputChannels = if (hostStereoDownmixProcessor.isDownmixingActive) 2 else state.sourceChannels,
                    hostDownmixActive = hostStereoDownmixProcessor.isDownmixingActive,
                )
            publishDecoderInfo()
        }

        private fun handlePluginVideoActiveStateOnMain(
            factory: HybridRenderersFactory,
            state: PluginVideoActiveState,
        ) {
            if (currentRenderersFactory !== factory) return
            val prevComp = activeVideoPluginComponent
            val targetComp = state.component
            if (prevComp != null && prevComp != targetComp && activeAudioPluginComponent != prevComp) {
                pluginCoordinator.setPluginActiveInPlayback(prevComp, false)
            }
            if (targetComp == null) {
                clearActiveVideoPluginTracking()
                publishDecoderInfo()
                return
            }
            val registry = ensurePluginRegistryInitialized()
            val stillEligible = registry.getEligiblePlugins().any { it.trustKey.component == targetComp }
            if (!stillEligible) {
                clearActiveVideoPluginTracking()
                if (activeAudioPluginComponent != targetComp) {
                    pluginCoordinator.setPluginActiveInPlayback(targetComp, false)
                }
                activeVideoFallbackReason = "当前视频插件已失效，已自动切换至备用解码器"
                val session = exoPlayer
                val sourceInput = input
                if (session == null || sourceInput == null || !rebuildSessionAtCurrentPosition(session, sourceInput)) {
                    publishDecoderInfo()
                }
                return
            }
            activeVideoPluginComponent = targetComp
            pluginCoordinator.setPluginActiveInPlayback(targetComp, true)
            val discoveredName =
                registry
                    .getDiscoveredPlugins()
                    .firstOrNull { it.component == targetComp }
                    ?.versionName
                    ?.takeIf(String::isNotBlank)
            activeVideoPluginVersion = discoveredName ?: state.pluginVersion
            activeVideoPixelFormatLabel = state.pixelFormatLabel
            activeVideoColorInfoLabel = state.colorInfoLabel
            activeVideoPreparing = !state.outputReady
            if (state.decoderName != null) {
                activeVideoDecoderName = state.decoderName
                videoDecoderIsHardware = false
            }
            ensureOpenGlSurfaceManagerForSoftwareVideo()
        }

        private fun buildAudioDecoderRouter(options: ExoFfmpegOptions): DecoderRouter {
            val registry = ensurePluginRegistryInitialized()
            return DecoderRouter(
                eligiblePluginsProvider = { registry.getEligiblePlugins() },
                policyProvider = {
                    val override = audioRoutingPolicyOverride
                    if (override != null) {
                        override.copy(
                            preferSoftwareAudio = override.preferSoftwareAudio || options.preferFfmpegAudio,
                            stereoDownmixEnabled = override.stereoDownmixEnabled || options.stereoDownmixEnabled,
                        )
                    } else {
                        PluginPreferenceCodec.toAudioRoutingPolicy(
                            preferences = settings.advanced.pluginPreferences,
                            preferSoftwareAudio = options.preferFfmpegAudio,
                            stereoDownmixEnabled = options.stereoDownmixEnabled,
                            authorizedComponents = registry.getAllTrustedRecords().keys,
                            sessionOverrideKey = sessionAudioBackendOverrideKey,
                        )
                    }
                },
                failedBackendsProvider = { faultIsolator.failedAudioBackendKeys },
                hasPluginCapacity = {
                    val minAudioBytes =
                        DecoderPluginContract.DEFAULT_AUDIO_INPUT_SLOT_COUNT.toLong() *
                            DecoderPluginContract.DEFAULT_AUDIO_INPUT_SLOT_BYTES.toLong() +
                            DecoderPluginContract.DEFAULT_AUDIO_OUTPUT_SLOT_COUNT.toLong() *
                            DecoderPluginContract.DEFAULT_AUDIO_OUTPUT_SLOT_BYTES.toLong()
                    pluginMemoryBudgetGuard.canReserve(minAudioBytes)
                },
                videoPolicyProvider = {
                    val override = videoRoutingPolicyOverride
                    if (override != null) {
                        override.copy(
                            hardwareEnabled = override.hardwareEnabled && options.hardwareEnabled,
                            hdrDisplayAvailable = override.hdrDisplayAvailable || hdrDisplay(),
                        )
                    } else {
                        PluginPreferenceCodec.toVideoRoutingPolicy(
                            preferences = settings.advanced.pluginPreferences,
                            hardwareEnabled = options.hardwareEnabled,
                            authorizedComponents = registry.getAllTrustedRecords().keys,
                            sessionOverrideKey = sessionVideoBackendOverrideKey,
                            hdrDisplayAvailable = hdrDisplay(),
                        )
                    }
                },
                failedVideoBackendsProvider = { faultIsolator.failedVideoBackendKeys },
                hasVideoPluginCapacity = { width, height, bitDepth ->
                    val neededBytes = PluginSharedBufferPool.computeDefaultVideoPoolBytes(width, height, bitDepth)
                    neededBytes != null && pluginMemoryBudgetGuard.canReserve(neededBytes)
                },
            )
        }

        private fun ensurePluginRegistryInitialized(): PluginRegistryManager =
            pluginRegistryManager ?: pluginCoordinator.registryManager

        private fun resolvePluginAudioSessionOpener(): PluginAudioSessionOpener =
            pluginAudioSessionOpener ?: pluginCoordinator.createAudioSessionOpener()

        private fun resolvePluginVideoSessionOpener(): PluginVideoSessionOpener =
            pluginVideoSessionOpener ?: pluginCoordinator.createVideoSessionOpener()

        override fun close() {
            stop()
            pluginCoordinator.registryManager.removeInvalidationListener(pluginInvalidationListener)
            pluginCoordinator.clearActivePlaybackPlugins()
            subtitleOverlayRenderer.close()
            previewScope.cancelScope()
            detach()
        }

        /** 逐帧样本预读边距、像素校准窗口与过渡同步等待上限常量。 */
        private companion object {
            const val SAMPLE_PREFETCH_MARGIN_US = 2_500_000L
            const val CALIBRATION_LOOKBACK_US = 220_000L
            const val CALIBRATION_LOOKAHEAD_US = 80_000L
            const val CALIBRATION_MIN_BACKWARD_FRAMES = 6
            const val CALIBRATION_MAX_BACKWARD_FRAMES = 14
            const val CALIBRATION_MIN_FORWARD_FRAMES = 3
            const val CALIBRATION_MAX_FORWARD_FRAMES = 6
            const val PIXEL_COPY_TIMEOUT_MS = 200L
            const val RESUME_REVEAL_TIMEOUT_MS = 800L
            const val EXIT_FRAME_SETTLE_DELAY_MS = 50L
            const val EXIT_FRAME_SYNC_TIMEOUT_MS = 750L
            const val PAUSE_DRAIN_WAIT_MS = 60L
            const val PAUSE_POLL_INTERVAL_MS = 4L
            const val PAUSE_VSYNC_SETTLE_MS = 24L
            const val FRAME_STEP_HANDOFF_TIMEOUT_MS = 1_500L
        }
    }
