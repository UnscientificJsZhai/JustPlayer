package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.DeblockingMode
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
import kotlin.math.roundToInt

/**
 * 表示视频画面的旋转与镜像方向，用于将编码尺寸换算为展示宽高。
 *
 * @property swapsAxes 该方向是否将原始宽高互换（即 90° 或 270° 旋转）。
 */
enum class VideoOrientation(
    val swapsAxes: Boolean,
) {
    /** 0° 无旋转，原点位于左上。 */
    TOP_LEFT(false),

    /** 水平镜像。 */
    TOP_RIGHT(false),

    /** 180° 旋转。 */
    BOTTOM_RIGHT(false),

    /** 垂直镜像。 */
    BOTTOM_LEFT(false),

    /** 顺时针 90° 并镜像。 */
    LEFT_TOP(true),

    /** 顺时针 90° 旋转。 */
    RIGHT_TOP(true),

    /** 逆时针 90° 并镜像。 */
    RIGHT_BOTTOM(true),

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
 * 汇总创建 ExoPlayer 与 FFmpeg 软解会话时需要的全部结构化参数。
 *
 * @property hardwareAcceleration 解析后的硬件加速策略；精确模式下强制为 [HardwareAccelerationMode.DISABLED]。
 * @property hardwareEnabled 是否允许使用硬件 MediaCodec 解码器。
 * @property forceHardware 是否优先强制使用硬件解码器（对应 FULL / DECODING_ONLY）。
 * @property useOpenGlRenderer 是否使用 OpenGL ES 2 渲染管线；为假时直出 Android Surface。
 * @property deblockingMode FFmpeg 软解去块滤波级别。
 * @property frameSkipEnabled 是否允许软解跳帧以缓解高负载掉帧。
 * @property timeStretchingAudio 倍速播放时是否保持原始音调。
 * @property cachingMs 本次会话使用的缓冲目标时长，单位为毫秒。
 * @property isLanCaching 当前缓冲参数是否来自局域网配置。
 * @property subtitleSettings 归一化后的字幕样式与编码配置。
 * @property fastSeek 时间定位时是否启用基于关键帧的快速搜索。
 * @property toneMapHdrToSdr 是否需要将 HDR 内容色调映射为 SDR 输出。
 */
data class ExoFfmpegOptions(
    val hardwareAcceleration: HardwareAccelerationMode,
    val hardwareEnabled: Boolean,
    val forceHardware: Boolean,
    val useOpenGlRenderer: Boolean,
    val deblockingMode: DeblockingMode,
    val frameSkipEnabled: Boolean,
    val timeStretchingAudio: Boolean,
    val cachingMs: Int,
    val isLanCaching: Boolean,
    val subtitleSettings: SubtitleSettings,
    val fastSeek: Boolean,
    val toneMapHdrToSdr: Boolean,
)

/** 将用户播放偏好、媒体类型与显示能力映射为 ExoPlayer + FFmpeg 播放选项。 */
object ExoFfmpegOptionsMapper {
    /**
     * 本地媒体文件及回环流的预读缓冲时长，单位为毫秒。
     * 缩短本地解复用预读窗口可显著减少音轨切换时的重新缓冲等待，同时保留 B 帧重排余量。
     */
    internal const val LOCAL_FILE_CACHING_MS = 120

    /**
     * 按本次播放条件选择解码、渲染、缓冲与字幕参数。
     *
     * @param settings 持久化的播放、字幕及高级设置。
     * @param isLan 媒体是否来自局域网共享。
     * @param hdrDisplay 当前显示设备是否支持 HDR10 输出。
     * @param precise 是否要求精确解码与定位。
     * @param hdrContent 是否识别为 HDR 视频。
     * @param automaticHardwareAvailable 自动模式下设备是否有合适的硬件解码器。
     * @return 本次会话应使用的结构化解码与渲染选项。
     */
    fun map(
        settings: AppSettings,
        isLan: Boolean,
        hdrDisplay: Boolean,
        precise: Boolean,
        hdrContent: Boolean = false,
        automaticHardwareAvailable: Boolean = true,
    ): ExoFfmpegOptions {
        val normalized = SettingsValues.normalize(settings)
        val advanced = normalized.advanced
        val hw = if (precise) HardwareAccelerationMode.DISABLED else normalized.playback.hardwareAcceleration
        val hardwareEnabled =
            hw != HardwareAccelerationMode.DISABLED &&
                (hw != HardwareAccelerationMode.AUTOMATIC || automaticHardwareAvailable)
        val forceHardware = hw == HardwareAccelerationMode.DECODING_ONLY || hw == HardwareAccelerationMode.FULL
        val useOpenGlRenderer =
            when (advanced.videoRenderer) {
                VideoRendererOption.AUTO -> !(hdrContent && hdrDisplay)
                VideoRendererOption.OPENGL_ES2 -> true
                VideoRendererOption.ANDROID_SURFACE -> false
            }
        val cachingMs =
            if (isLan) {
                advanced.networkCachingMs.coerceIn(SettingsValues.networkCachingMs)
            } else {
                LOCAL_FILE_CACHING_MS
            }
        return ExoFfmpegOptions(
            hardwareAcceleration = hw,
            hardwareEnabled = hardwareEnabled,
            forceHardware = forceHardware,
            useOpenGlRenderer = useOpenGlRenderer,
            deblockingMode = advanced.deblockingMode,
            frameSkipEnabled = advanced.frameSkipEnabled && !precise,
            timeStretchingAudio = advanced.timeStretchingAudio,
            cachingMs = cachingMs,
            isLanCaching = isLan,
            subtitleSettings = normalized.subtitle,
            fastSeek = normalized.playback.fastSeekEnabled && !precise,
            toneMapHdrToSdr = hdrContent && !hdrDisplay,
        )
    }
}
