package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.DeblockingMode
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
import com.unscientificjszhai.justplayer.domain.model.SubtitleBackgroundStyle
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption

/**
 * 汇总创建 VLC 实例和打开一项媒体时需要的参数。
 *
 * @property instanceOptions 创建 LibVLC 实例时传入的选项。
 * @property mediaOptions 仅应用于当前媒体的选项。
 * @property hardwareEnabled 是否为当前媒体启用硬件解码。
 * @property forceHardware 是否强制使用硬件解码器。
 * @property fastSeek 时间定位时是否启用快速搜索。
 */
data class VlcEngineOptions(
    val instanceOptions: List<String>,
    val mediaOptions: List<String>,
    val hardwareEnabled: Boolean,
    val forceHardware: Boolean,
    val fastSeek: Boolean,
)

/** 将播放偏好、媒体类型与显示能力映射为 VLC 实例及媒体选项。 */
object VlcEngineOptionsMapper {
    /**
     * 本地媒体文件及回环流的预读缓冲时长，单位为毫秒。
     * 缩短本地解复用预读窗口可显著减少音轨切换时因未选轨数据包已被丢弃而产生的静音等待，
     * 同时保留 B 帧重排与软件解码抖动的缓冲余量。
     */
    internal const val LOCAL_FILE_CACHING_MS = 120

    /**
     * 按本次播放条件选择解码、渲染、缓存和字幕参数。
     *
     * @param settings 持久化的播放、字幕及高级设置。
     * @param isLan 媒体是否来自局域网共享。
     * @param hdrDisplay 当前显示设备是否支持 HDR 输出。
     * @param precise 是否要求精确解码与定位。
     * @param hdrContent 是否识别为 HDR 视频。
     * @param automaticHardwareAvailable 自动模式下是否有合适的硬件解码器。
     * @return 本次会话应使用的实例参数、媒体参数与解码开关。
     */
    fun map(
        settings: AppSettings,
        isLan: Boolean,
        hdrDisplay: Boolean,
        precise: Boolean,
        hdrContent: Boolean = false,
        automaticHardwareAvailable: Boolean = true,
    ): VlcEngineOptions {
        val advanced = settings.advanced
        val subtitle = settings.subtitle
        val skip = if (advanced.frameSkipEnabled && !precise) 2 else 0
        val deblocking =
            when (advanced.deblockingMode) {
                DeblockingMode.AUTO -> -1
                DeblockingMode.DISABLED -> 0
                DeblockingMode.LOW -> 1
                DeblockingMode.MEDIUM -> 2
                DeblockingMode.FULL -> 4
            }
        val gles =
            when (advanced.videoRenderer) {
                VideoRendererOption.AUTO -> !(hdrContent && hdrDisplay)
                VideoRendererOption.OPENGL_ES2 -> true
                VideoRendererOption.ANDROID_SURFACE -> false
            }
        val background =
            when (subtitle.backgroundStyle) {
                SubtitleBackgroundStyle.NONE -> 0
                SubtitleBackgroundStyle.SEMI_TRANSPARENT_BOX -> 128
                SubtitleBackgroundStyle.OPAQUE_BOX -> 255
            }
        val hw = if (precise) HardwareAccelerationMode.DISABLED else settings.playback.hardwareAcceleration
        val instance =
            buildList {
                add("--no-video-title-show")
                add("--avcodec-threads=1")
                add("--avcodec-skiploopfilter=$deblocking")
                add("--avcodec-skip-frame=$skip")
                add("--avcodec-skip-idct=$skip")
                add(if (advanced.timeStretchingAudio) "--audio-time-stretch" else "--no-audio-time-stretch")
                add(if (gles) "--vout=gles2,android_display" else "--vout=android_display,gles2")
                // VLC 4 使用 sub-text-scale 百分比。默认字号 20 对应原始字幕尺寸。
                add("--sub-text-scale=${subtitle.fontSizeSp.coerceIn(SettingsValues.subtitleSizeSp) * 5}")
                add("--freetype-color=${subtitle.textColorArgb and 0xffffff}")
                add("--freetype-opacity=${(subtitle.textColorArgb ushr 24) and 0xff}")
                add("--freetype-background-opacity=$background")
                add(if (subtitle.boldText) "--freetype-bold" else "--no-freetype-bold")
                add("--subsdec-autodetect-utf8")
                add("--subsdec-encoding=${subtitle.defaultTextEncoding}")
                when (hw) {
                    HardwareAccelerationMode.DECODING_ONLY -> add("--no-mediacodec-dr")
                    HardwareAccelerationMode.FULL -> add("--mediacodec-dr")
                    else -> Unit
                }
            }
        val media =
            buildList {
                add(":no-sub-autodetect-file")
                if (isLan) {
                    add(":network-caching=${advanced.networkCachingMs.coerceIn(SettingsValues.networkCachingMs)}")
                } else {
                    add(":file-caching=$LOCAL_FILE_CACHING_MS")
                }
                when {
                    precise -> add(":codec=avcodec,dav1d,all")
                    hw == HardwareAccelerationMode.FULL || hw == HardwareAccelerationMode.DECODING_ONLY -> add(":codec=mediacodec_ndk,all")
                }
            }
        return VlcEngineOptions(
            instance,
            media,
            hardwareEnabled =
                hw != HardwareAccelerationMode.DISABLED && (hw != HardwareAccelerationMode.AUTOMATIC || automaticHardwareAvailable),
            forceHardware = hw == HardwareAccelerationMode.DECODING_ONLY || hw == HardwareAccelerationMode.FULL,
            fastSeek = settings.playback.fastSeekEnabled && !precise,
        )
    }
}
