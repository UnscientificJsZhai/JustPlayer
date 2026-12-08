package com.unscientificjszhai.justplayer.domain.model

/**
 * 保存用户对单个媒体做出的音频、速度和字幕选择。
 *
 * @property audioDelayUs 该媒体保存的音频延迟，单位为微秒，未设置时为 null。
 * @property playbackSpeed 该媒体保存的播放倍率，未设置时为 null。
 * @property explicitSubtitleChoice 明确选择的字幕标识，未选择时为 null。
 */
data class PerMediaMemory(
    val audioDelayUs: Long? = null,
    val playbackSpeed: Float? = null,
    val explicitSubtitleChoice: String? = null,
)

/**
 * 保存判断下次是否续播所需的历史位置与文件状态。
 *
 * @property positionMs 已记录的播放位置，单位为毫秒。
 * @property signature 记录进度时的文件大小和修改时间。
 * @property completed 该媒体是否已完整播放至结尾。
 */
data class SavedPosition(
    val positionMs: Long,
    val signature: ContentSignature,
    val completed: Boolean,
)

/**
 * 保存用于核对文件签名并计算列表展示进度的位置、总时长与完成标记。
 *
 * @property positionMs 已保存的播放位置，单位为毫秒。
 * @property durationMs 最近一次已知的有效媒体总时长，单位为毫秒，未知时为非正数。
 * @property signature 保存进度时的文件大小和最后修改时间。
 * @property completed 该媒体是否已完整播放至结尾。
 */
data class StoredWatchProgress(
    val positionMs: Long,
    val durationMs: Long,
    val signature: ContentSignature,
    val completed: Boolean = false,
)
