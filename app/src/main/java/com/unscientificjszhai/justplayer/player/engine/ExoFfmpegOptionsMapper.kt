package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.DeblockingMode
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
import kotlin.math.roundToInt

/**
 * 表示视频画面的旋转方向，用于将编码尺寸换算为展示宽高。
 *
 * @property swapsAxes 该方向是否将原始宽高互换（即 90° 或 270° 旋转）。
 */
enum class VideoOrientation(
    val swapsAxes: Boolean,
) {
    /** 0° 无旋转，原点位于左上。 */
    TOP_LEFT(false),

    /** 180° 旋转。 */
    BOTTOM_RIGHT(false),

    /** 顺时针 90° 旋转。 */
    RIGHT_TOP(true),

    /** 逆时针 90°（270°）旋转。 */
    LEFT_BOTTOM(true),
    ;

    /** 根据容器提供的顺时针旋转角度映射对应的显示方向。 */
    companion object {
        private const val RIGHT_ANGLE = 90
        private const val STRAIGHT_ANGLE = 180
        private const val THREE_QUARTER_ANGLE = 270
        private const val FULL_TURN = 360

        /**
         * 将容器旋转角度（0、90、180、270）转换为 [VideoOrientation]。
         *
         * @param rotationDegrees 顺时针旋转角度，单位为度。
         * @return 对应的方向枚举。
         */
        fun fromRotationDegrees(rotationDegrees: Int): VideoOrientation {
            val normalized = ((rotationDegrees % FULL_TURN) + FULL_TURN) % FULL_TURN
            return when (normalized) {
                RIGHT_ANGLE -> RIGHT_TOP
                STRAIGHT_ANGLE -> BOTTOM_RIGHT
                THREE_QUARTER_ANGLE -> LEFT_BOTTOM
                else -> TOP_LEFT
            }
        }
    }
}

/**
 * 将编码尺寸转换为竖横方向、画中画与暂停帧共用的显示尺寸。
 *
 * @param width 视频轨编码宽度。
 * @param height 视频轨编码高度。
 * @param sarNum 像素宽高比分子。
 * @param sarDen 像素宽高比分母。
 * @param orientation 视频画面的旋转与镜像方向。
 * @return 计入非方形像素与旋转后的显示宽高，尺寸不可用时为空。
 */
internal fun displaySize(
    width: Int,
    height: Int,
    sarNum: Int,
    sarDen: Int,
    orientation: VideoOrientation,
): Pair<Int, Int>? {
    if (width <= 0 || height <= 0) return null
    val displayWidth =
        if (sarNum > 0 && sarDen > 0) {
            (width.toDouble() * sarNum / sarDen).roundToInt().coerceAtLeast(1)
        } else {
            width
        }
    return if (orientation.swapsAxes) {
        height to displayWidth
    } else {
        displayWidth to height
    }
}

/**
 * 汇总创建 ExoPlayer 与 FFmpeg 混合解码会话时需要的全部结构化参数。
 *
 * @property decodeMode 本次会话实际生效的主解码模式。
 * @property hardwareEnabled 是否允许使用真实硬件 MediaCodec 视频解码器。
 * @property useOpenGlRenderer 是否使用 OpenGL ES 2 渲染管线；为假时直出 Android Surface。
 * @property stereoDownmixEnabled 是否启用多声道音频 ITU-R BS.775 立体声下混。
 * @property preferFfmpegAudio 是否优先使用 FFmpeg 软解全部音轨。
 * @property deblockingMode FFmpeg 软解去块滤波级别。
 * @property frameSkipEnabled 是否允许软解跳帧以缓解高负载掉帧。
 * @property cachingMs 本次会话使用的缓冲目标时长，单位为毫秒。
 * @property fastSeek 时间定位时是否启用基于关键帧的快速搜索。
 * @property toneMapHdrToSdr 是否需要将 HDR 内容色调映射为 SDR 输出。
 */
data class ExoFfmpegOptions(
    val decodeMode: VideoDecodeMode = VideoDecodeMode.HARDWARE_PREFER,
    val hardwareEnabled: Boolean,
    val useOpenGlRenderer: Boolean,
    val stereoDownmixEnabled: Boolean = false,
    val preferFfmpegAudio: Boolean = false,
    val deblockingMode: DeblockingMode,
    val frameSkipEnabled: Boolean,
    val cachingMs: Int,
    val fastSeek: Boolean,
    val toneMapHdrToSdr: Boolean,
)

/** 将用户播放偏好、媒体类型、会话覆盖与显示能力映射为 ExoPlayer + FFmpeg 混合解码选项。 */
object ExoFfmpegOptionsMapper {
    /**
     * 本地媒体文件及回环流的预读缓冲时长，单位为毫秒。
     * 缩短本地解复用预读窗口可显著减少音轨切换时的重新缓冲等待，同时保留 B 帧重排余量。
     */
    internal const val LOCAL_FILE_CACHING_MS = 120

    /**
     * 按本次播放条件选择解码、渲染与缓冲参数。
     *
     * 当生效模式为 [VideoDecodeMode.SOFTWARE_ONLY] 或当前会话已触发静默软解退避
     * （[sessionVideoFallbackActive] 为真）时，强制关闭硬件视频解码并启用 OpenGL ES 2 渲染管线，
     * 确保 GLES2 YUV 着色器就绪承载软解帧。
     *
     * @param settings 持久化的播放、字幕及高级设置。
     * @param isLan 媒体是否来自局域网共享。
     * @param hdrDisplay 当前显示设备是否支持 HDR10 输出。
     * @param hdrContent 是否识别为 HDR 视频。
     * @param sessionDecodeModeOverride 当前媒体会话临时覆盖的解码模式，空值表示沿用全局设置。
     * @param sessionVideoFallbackActive 当前媒体会话是否已触发硬件视频解码静默热回退。
     * @param sessionAudioFallbackToFfmpeg 当前媒体会话是否已触发系统音频向 FFmpeg 音频软解的一级静默回退。
     * @return 本次会话应使用的结构化解码与渲染选项。
     */
    fun map(
        settings: AppSettings,
        isLan: Boolean,
        hdrDisplay: Boolean,
        hdrContent: Boolean = false,
        sessionDecodeModeOverride: VideoDecodeMode? = null,
        sessionVideoFallbackActive: Boolean = false,
        sessionAudioFallbackToFfmpeg: Boolean = false,
    ): ExoFfmpegOptions {
        val normalized = SettingsValues.normalize(settings)
        val advanced = normalized.advanced
        val decodeMode = sessionDecodeModeOverride ?: normalized.playback.decodeMode
        val hardwareEnabled = decodeMode == VideoDecodeMode.HARDWARE_PREFER && !sessionVideoFallbackActive
        val useOpenGlRenderer =
            if (!hardwareEnabled) {
                true
            } else {
                when (advanced.videoRenderer) {
                    VideoRendererOption.AUTO -> !(hdrContent && hdrDisplay)
                    VideoRendererOption.OPENGL_ES2 -> true
                    VideoRendererOption.ANDROID_SURFACE -> false
                }
            }
        val cachingMs =
            if (isLan) {
                advanced.networkCachingMs.coerceIn(SettingsValues.networkCachingMs)
            } else {
                LOCAL_FILE_CACHING_MS
            }
        return ExoFfmpegOptions(
            decodeMode = decodeMode,
            hardwareEnabled = hardwareEnabled,
            useOpenGlRenderer = useOpenGlRenderer,
            stereoDownmixEnabled = advanced.stereoDownmixEnabled,
            preferFfmpegAudio = advanced.preferFfmpegAudio || sessionAudioFallbackToFfmpeg,
            deblockingMode = advanced.deblockingMode,
            frameSkipEnabled = advanced.frameSkipEnabled,
            cachingMs = cachingMs,
            fastSeek = normalized.playback.fastSeekEnabled,
            toneMapHdrToSdr = hdrContent && !hdrDisplay,
        )
    }
}
