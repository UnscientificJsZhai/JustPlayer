package com.unscientificjszhai.justplayer.domain.model

/** 视频画面适应窗口、裁剪、居中或采用指定宽高比的方式。 */
enum class VideoScaleMode { BEST_FIT, FIT_SCREEN, FILL_CROP, ORIGINAL_CENTER, RATIO_16_9, RATIO_4_3 }

/**
 * 单个媒体会话使用的播放参数，独立于全局默认值。
 *
 * @property mediaKey 当前媒体的稳定标识。
 * @property playbackSpeed 相对于正常速度的播放倍率。
 * @property audioDelayUs 音轨相对视频的延迟，单位为微秒。
 * @property subtitleDelayUs 字幕相对视频的延迟，单位为微秒。
 * @property brightness 播放器窗口亮度比例，未覆盖时为空。
 * @property videoScaleMode 当前会话的视频缩放模式。
 * @property orientationLock 当前会话指定的方向，未锁定时为空。
 * @property loopStartMs A–B 循环起点的媒体时间，单位为毫秒。
 * @property loopEndMs A–B 循环终点的媒体时间，单位为毫秒。
 */
data class MediaPlaybackSessionOverrides(
    val mediaKey: String,
    val playbackSpeed: Float = 1f,
    val audioDelayUs: Long = 0,
    val subtitleDelayUs: Long = 0,
    val brightness: Float? = null,
    val videoScaleMode: VideoScaleMode = VideoScaleMode.BEST_FIT,
    val orientationLock: DefaultScreenOrientation? = null,
    val loopStartMs: Long? = null,
    val loopEndMs: Long? = null,
)
