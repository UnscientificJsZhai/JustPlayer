package com.unscientificjszhai.justplayer.domain.model

import kotlinx.serialization.Serializable

private const val RECENT_BRIGHTNESS_VALIDITY_MS = 30 * 60_000L
private const val MINIMUM_PLAYBACK_BRIGHTNESS = .01f

/** 应用主题使用系统明暗设置或固定浅色、深色的策略。 */
enum class ThemeMode { FOLLOW_SYSTEM, LIGHT, DARK }

/**
 * 视频与混合管线的主解码策略。
 */
enum class VideoDecodeMode {
    /**
     * 硬件优先（默认）：
     * 优先选用 SoC 真实硬件解码器；无对应硬件解码器（如 Hi10P、VC-1、无硬解芯片上的 AV1）
     * 或硬件解码运行异常时，在模式内部静默退避至 FFmpeg（含 libdav1d）软件解码。
     */
    HARDWARE_PREFER,

    /**
     * 软件解码：
     * 全程禁用硬件视频解码器，音视频统一优先由 FFmpeg（含 libdav1d）软件解码并通过 OpenGL ES 2 渲染，
     * 专用于规避非标片源硬解驱动花屏/绿边问题，并完整启用去块滤波与跳帧控制。
     */
    SOFTWARE_ONLY,
}

/** 播放器打开视频时采用的屏幕方向策略。 */
enum class DefaultScreenOrientation { SENSOR_AUTO, LANDSCAPE, PORTRAIT, MATCH_VIDEO }

/** 播放器离开前台时采用的暂停、画中画或后台音频策略。 */
enum class BackgroundPlayAction { PAUSE_AND_SAVE, AUTO_PIP, BACKGROUND_AUDIO }

/** 重新打开有观看进度的视频时如何开始播放。 */
enum class ResumePolicy { DIRECT_RESUME, ASK_ON_OPEN, START_FROM_BEGINNING }

/** 字幕文字背景框的透明程度。 */
enum class SubtitleBackgroundStyle { NONE, SEMI_TRANSPARENT_BOX, OPAQUE_BOX }

/** 连续播放时选用的视频输出后端。 */
enum class VideoRendererOption { AUTO, OPENGL_ES2, ANDROID_SURFACE }

/** 软件解码器处理去块滤波的级别。 */
enum class DeblockingMode { AUTO, DISABLED, LOW, MEDIUM, FULL }

/**
 * 第三方解码器插件的全局选路策略（存入可备份 [AppSettings]，独立于本机不可备份信任记录）。
 */
enum class DecoderPluginPolicy {
    /** 全局禁用所有第三方插件，覆盖所有优先级与格式首选。 */
    DISABLED,

    /** 自动补充（默认）：系统与内置解码器优先，插件自动补充缺失或高阶格式。 */
    AUTO_SUPPLEMENT,

    /** 插件软解优先：在软件解码层中优先选用已授权插件，再回退内置 FFmpeg。 */
    PREFER_PLUGIN_SOFTWARE,

    /** 指定格式优先：仅对用户显式指定插件首选的格式启用插件。 */
    FORMAT_PREFERRED,
}

/**
 * 存入可备份 [AppSettings] 的第三方解码器插件全局偏好（不含本机信任与健康状态）。
 *
 * 换机备份恢复后，若音视频排序或格式首选中引用了本机未授权的插件组件，
 * 选路器不会隐式启用该插件，界面会明确提示需在本机重新确认授权并允许清除。
 *
 * @property policy 全局插件选路策略，默认 [DecoderPluginPolicy.AUTO_SUPPLEMENT]。
 * @property audioPluginOrder 音频软件解码中用户自定义的插件排序（`packageName/className` 列表，靠前优先）。
 * @property audioFormatPreferred 按音频规范小写 MIME 指定的首选后端编码键（`system`、`ffmpeg` 或 `plugin:<pkg>/<cls>`）。
 * @property videoPluginOrder 8 位视频软件解码中用户自定义的插件排序（`packageName/className` 列表，靠前优先）。
 * @property videoFormatPreferred 按视频规范小写 MIME 指定的首选后端编码键（`hardware`、`ffmpeg`、`fallback_system` 或 `plugin:<pkg>/<cls>`）。
 */
@Serializable
data class DecoderPluginPreferences(
    val policy: DecoderPluginPolicy = DecoderPluginPolicy.AUTO_SUPPLEMENT,
    val audioPluginOrder: List<String> = emptyList(),
    val audioFormatPreferred: Map<String, String> = emptyMap(),
    val videoPluginOrder: List<String> = emptyList(),
    val videoFormatPreferred: Map<String, String> = emptyMap(),
)

/**
 * 应用主题、系统动态配色与目录展示偏好。
 *
 * @property themeMode 应用界面的明暗模式。
 * @property useDynamicColor 设备支持时是否使用系统动态配色。
 * @property showAllFolders 是否显示不含视频及包含 .nomedia 的本地目录。
 * @property fileSort 首页与文件夹浏览页共享的文件列表排序偏好。
 */
@Serializable
data class AppearanceSettings(
    val themeMode: ThemeMode = ThemeMode.FOLLOW_SYSTEM,
    val useDynamicColor: Boolean = true,
    val showAllFolders: Boolean = false,
    val fileSort: FileSortOption = FileSortOption(),
)

/**
 * 打开视频、切换项目以及离开播放器时使用的全局播放偏好。
 *
 * @property decodeMode 视频与混合管线的默认解码模式。
 * @property defaultOrientation 打开视频时的屏幕方向。
 * @property backgroundAction 离开前台时的播放行为。
 * @property resumePolicy 存在历史进度时的起播策略。
 * @property fastSeekEnabled 是否优先按关键帧快速定位。
 * @property rememberAudioDelayPerMedia 是否为单个视频记住音轨延迟。
 * @property rememberPlaybackSpeedPerMedia 是否为单个视频记住播放速度。
 * @property recentBrightness 最近使用的应用内播放亮度。
 */
@Serializable
data class PlaybackSettings(
    val decodeMode: VideoDecodeMode = VideoDecodeMode.HARDWARE_PREFER,
    val defaultOrientation: DefaultScreenOrientation = DefaultScreenOrientation.MATCH_VIDEO,
    val backgroundAction: BackgroundPlayAction = BackgroundPlayAction.PAUSE_AND_SAVE,
    val resumePolicy: ResumePolicy = ResumePolicy.DIRECT_RESUME,
    val fastSeekEnabled: Boolean = false,
    val rememberAudioDelayPerMedia: Boolean = false,
    val rememberPlaybackSpeedPerMedia: Boolean = false,
    val recentBrightness: RecentPlaybackBrightness? = null,
)

/**
 * 保存近 30 分钟内可恢复的应用内播放亮度。
 *
 * @property level 播放窗口的亮度覆盖值，范围为 0.01 至 1。
 * @property usedAtMs 上次使用该亮度时的 Unix 时间戳，单位为毫秒。
 */
@Serializable
data class RecentPlaybackBrightness(
    val level: Float,
    val usedAtMs: Long,
) {
    /**
     * 返回仍在有效期内的亮度。
     * @param nowMs 当前 Unix 时间戳，单位为毫秒。
     * @return 可恢复的亮度，过期或数据无效时为空。
     */
    fun valueAt(nowMs: Long): Float? =
        level.takeIf { it in MINIMUM_PLAYBACK_BRIGHTNESS..1f && usedAtMs in 1..nowMs && nowMs - usedAtMs < RECENT_BRIGHTNESS_VALIDITY_MS }
}

/**
 * 播放器手势及定位按钮的全局开关。
 *
 * @property doubleTapGestureEnabled 是否启用左右两侧的双击快进和快退。
 * @property holdForDoubleSpeed 是否在长按画面期间使用两倍速。
 * @property tapPlaybackEnabled 是否单击暂停或继续、双击显示控制面板。
 * @property showSeekStepButtons 是否显示定长快进和快退按钮。
 * @property pinchToZoomEnabled 是否允许在播放时双指缩放视频画面。
 */
@Serializable
data class ControlSettings(
    val doubleTapGestureEnabled: Boolean = true,
    val holdForDoubleSpeed: Boolean = false,
    val tapPlaybackEnabled: Boolean = false,
    val showSeekStepButtons: Boolean = true,
    val pinchToZoomEnabled: Boolean = false,
)

/**
 * 外挂字幕识别、文本解码与显示样式的默认设置。
 *
 * @property autoLoadExternalSubtitles 是否自动加载同目录匹配字幕。
 * @property preferredLanguageTag 自动选轨时优先的语言标签。
 * @property fontSizeSp 字幕文字大小，单位为 sp。
 * @property textColorArgb 字幕文字的 ARGB 颜色值。
 * @property backgroundStyle 字幕背景框样式。
 * @property boldText 是否加粗字幕文字。
 * @property defaultTextEncoding 字幕未标明编码时使用的文本编码。
 */
@Serializable
data class SubtitleSettings(
    val autoLoadExternalSubtitles: Boolean = true,
    val preferredLanguageTag: String = "zh-Hans",
    val fontSizeSp: Int = 20,
    val textColorArgb: Long = 0xFFFFFFFF,
    val backgroundStyle: SubtitleBackgroundStyle = SubtitleBackgroundStyle.NONE,
    val boldText: Boolean = false,
    val defaultTextEncoding: String = "UTF-8",
)

/**
 * 配置局域网流缓存、音频变速及视频渲染和解码选项。
 *
 * @property networkCachingMs 局域网媒体流的缓冲时长，单位为毫秒。
 * @property timeStretchingAudio 改变播放速度时是否保持原有音高。
 * @property videoRenderer 视频输出后端的选择。
 * @property deblockingMode 解码器的去块滤波策略。
 * @property frameSkipEnabled 连续播放时是否允许解码器跳帧。
 * @property stereoDownmixEnabled 是否启用多声道音频的 ITU-R BS.775 立体声下混。
 * @property preferFfmpegAudio 是否优先使用软件解码音频（无可用插件时默认优先内置 FFmpeg）。
 * @property pluginPreferences 可备份的第三方解码器插件策略、音频软解排序与格式首选偏好。
 */
@Serializable
data class AdvancedPlaybackSettings(
    val networkCachingMs: Int = 400,
    val timeStretchingAudio: Boolean = true,
    val videoRenderer: VideoRendererOption = VideoRendererOption.AUTO,
    val deblockingMode: DeblockingMode = DeblockingMode.AUTO,
    val frameSkipEnabled: Boolean = false,
    val stereoDownmixEnabled: Boolean = false,
    val preferFfmpegAudio: Boolean = false,
    val pluginPreferences: DecoderPluginPreferences = DecoderPluginPreferences(),
)

/**
 * 全局偏好的可序列化快照，作为设置仓库的读写单位。
 *
 * @property appearance 主题与配色设置。
 * @property playback 播放生命周期及续播偏好。
 * @property control 手势和控制按钮设置。
 * @property subtitle 字幕识别与显示设置。
 * @property advanced 播放器缓存、音频及解码选项。
 */
@Serializable
data class AppSettings(
    val appearance: AppearanceSettings = AppearanceSettings(),
    val playback: PlaybackSettings = PlaybackSettings(),
    val control: ControlSettings = ControlSettings(),
    val subtitle: SubtitleSettings = SubtitleSettings(),
    val advanced: AdvancedPlaybackSettings = AdvancedPlaybackSettings(),
)
