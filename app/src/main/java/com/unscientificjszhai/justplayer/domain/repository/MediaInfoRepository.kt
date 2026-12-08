package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.MediaDetailsInfo
import com.unscientificjszhai.justplayer.domain.model.MediaSource

/** 在不启动完整播放会话的前提下探测本地与局域网视频的容器及轨道媒体信息。 */
interface MediaInfoRepository {
    /**
     * 读取指定媒体的基础文件属性，并探测容器格式、时长与音视频/字幕轨详情。
     *
     * @param source 待检查的本地或局域网视频来源。
     * @param locationHint 可选的展示路径或共享位置说明，未提供时由仓库按来源推导。
     * @return 包含文件属性和已解析轨道信息的媒体详情。
     */
    suspend fun inspect(
        source: MediaSource,
        locationHint: String? = null,
    ): MediaDetailsInfo
}
