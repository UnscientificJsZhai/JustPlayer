package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream

/** 为共享文件浏览和播放提供目录枚举与文件读取入口。 */
interface LanFileBrowserRepository {
    /**
     * 读取已保存服务器上指定目录的子项。
     *
     * @param serverId 服务器的稳定标识。
     * @param relativePath 相对配置根目录的路径。
     * @return 远端目录项列表。
     */
    suspend fun list(
        serverId: String,
        relativePath: String,
    ): List<LanRemoteNode>

    /**
     * 打开指定共享文件供播放器或缩略图读取。
     *
     * @param serverId 服务器的稳定标识。
     * @param file 目标远程文件节点。
     * @return 包含定位能力的远程流。
     */
    suspend fun open(
        serverId: String,
        file: LanRemoteNode,
    ): RandomAccessRemoteStream
}
