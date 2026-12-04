package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.MediaSource

/**
 * 封装解析得到的目标媒体及其同目录有序媒体列表。
 *
 * @property source 当前待打开的媒体来源。
 * @property siblings 与当前媒体位于同一目录的有序视频列表，未知或仅单文件时为空。
 */
data class ResolvedMedia(
    val source: MediaSource,
    val siblings: List<MediaSource> = emptyList(),
)

/** 根据稳定媒体键还原当前可打开的本地或局域网媒体来源。 */
interface MediaSourceResolver {
    /**
     * 按稳定媒体键查找可打开的文件，文件已移除时抛出异常。
     *
     * @param mediaKey 本地媒体键或编码后的共享文件键。
     * @return 含当前文件签名的本地或局域网媒体来源。
     */
    suspend fun resolve(mediaKey: String): MediaSource

    /**
     * 按稳定媒体键查找可打开的文件及其同目录有序视频列表。
     *
     * @param mediaKey 本地媒体键或编码后的共享文件键。
     * @return 解析得到的目标媒体及其同目录视频列表。
     */
    suspend fun resolveWithSiblings(mediaKey: String): ResolvedMedia = ResolvedMedia(resolve(mediaKey))
}
