package com.unscientificjszhai.justplayer.domain.model

import java.io.FileNotFoundException
import java.io.IOException

/** 单个外挂字幕文件允许流式读取与转码的最大字节数（512 MiB）。 */
const val MAX_EXTERNAL_SUBTITLE_BYTES: Long = 512L * 1024L * 1024L

/** 提供方已返回目录或文档查询结果，确认其中没有所选字幕。 */
class MissingExternalSubtitle : FileNotFoundException("所选字幕已移除")

/** 字幕语法或文件扩展名无效。 */
class InvalidSubtitleFormat : IOException("字幕内容损坏或格式无效")

/** 字幕内容超过读取上限，拒绝继续分配内存。 */
class SubtitleTooLarge : IOException("字幕文件过大")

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
