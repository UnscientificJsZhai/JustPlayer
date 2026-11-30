package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import kotlinx.coroutines.flow.Flow

/** 提供可观察的本地媒体索引以及主动刷新入口。 */
interface LocalMediaRepository {
    val library: Flow<LocalLibrary>

    /** 请求根据当前存储与授权状态重新扫描媒体库。 */
    fun refresh()
}
