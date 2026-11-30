package com.unscientificjszhai.justplayer.domain.model

/**
 * 标识一个可按键重新打开的外挂字幕文件。
 *
 * @property key 本地字幕 URI 或编码后的局域网文件键。
 * @property displayName 包含扩展名的字幕文件名。
 * @property languageTag 从文件名识别的语言标签，未识别时为 null。
 */
data class ExternalSubtitle(
    val key: String,
    val displayName: String,
    val languageTag: String? = null,
)

/**
 * 汇总视频同目录字幕的枚举和匹配结果。
 *
 * @property matches 与视频同名或具有已知语言后缀的字幕，按选择优先级排序。
 * @property all 当前目录内所有受支持的外挂字幕。
 * @property needsDirectoryPermission 是否需要用户授予目录读取权限以完成扫描。
 */
data class SubtitleScan(
    val matches: List<ExternalSubtitle> = emptyList(),
    val all: List<ExternalSubtitle> = emptyList(),
    val needsDirectoryPermission: Boolean = false,
)
