package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.MediaSource

/** 根据稳定媒体键还原当前可打开的本地或局域网媒体来源。 */
interface MediaSourceResolver {
    /**
     * 按稳定媒体键查找可打开的文件，文件已移除时抛出异常。
     *
     * @param mediaKey 本地媒体键或编码后的共享文件键。
     * @return 含当前文件签名的本地或局域网媒体来源。
     */
    suspend fun resolve(mediaKey: String): MediaSource
}
