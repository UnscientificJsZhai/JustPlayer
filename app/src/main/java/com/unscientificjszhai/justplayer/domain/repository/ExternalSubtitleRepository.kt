package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.SubtitleScan
import java.io.File

/** 扫描视频同目录的外挂字幕，并将选定字幕转码缓存为播放器可用文件。 */
interface ExternalSubtitleRepository {
    /**
     * 枚举当前视频所在目录的字幕并按文件名和首选语言匹配。
     *
     * @param source 用于确定目录和文件名的本地或局域网视频。
     * @param preferredLanguageTag 优先匹配的字幕语言标签。
     * @return 含排序后的候选、目录中的全部字幕及授权需求的扫描结果。
     */
    suspend fun scan(
        source: MediaSource,
        preferredLanguageTag: String,
    ): SubtitleScan

    /**
     * 读取并转换指定的本地或局域网外挂字幕，生成 UTF-8 缓存文件。
     *
     * @param key 本地字幕 URI 或编码后的局域网文件键。
     * @param displayName 可选的字幕文件名，用于识别格式。
     * @param encoding 无字节序标记时的后备字符集名称。
     * @return 已写入应用私有缓存目录的可播放字幕文件。
     */
    suspend fun load(
        key: String,
        displayName: String?,
        encoding: String,
    ): File
}
