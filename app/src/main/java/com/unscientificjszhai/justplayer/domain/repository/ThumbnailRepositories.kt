package com.unscientificjszhai.justplayer.domain.repository

import android.graphics.Bitmap
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode

/** 读取并缓存本地视频缩略图的仓库接口。 */
interface LocalThumbnailRepository {
    /**
     * 读取并缓存指定视频的缩略图。
     *
     * @param mediaKey 视频的稳定标识。
     * @param playbackUri 可读取视频的 URI。
     * @param lastModified 文件最后修改时间，参与缓存失效。
     * @param sizeBytes 文件大小，参与缓存失效。
     * @return 可显示的缩略图，无法获取时为空。
     */
    suspend fun load(
        mediaKey: String,
        playbackUri: String,
        lastModified: Long,
        sizeBytes: Long,
    ): Bitmap?
}

/** 通过共享文件流按可见性优先级加载远程视频缩略图的仓库接口。 */
interface LanThumbnailRepository {
    /**
     * 为共享视频加载缩略图，按可见性排队并复用缓存。
     *
     * @param serverId 视频所在的服务器标识。
     * @param file 含路径与文件签名的远程视频节点。
     * @param visible 该项是否位于当前可见区域。
     * @return 解码或缓存的缩略图，无法生成时为空。
     */
    suspend fun load(
        serverId: String,
        file: LanRemoteNode,
        visible: Boolean = true,
    ): Bitmap?
}
