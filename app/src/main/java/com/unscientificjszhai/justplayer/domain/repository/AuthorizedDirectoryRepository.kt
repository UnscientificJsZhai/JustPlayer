package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import kotlinx.coroutines.flow.Flow

/** 观察并管理用于扫描本地媒体的文档树授权。 */
interface AuthorizedDirectoryRepository {
    val directories: Flow<List<AuthorizedDirectory>>

    /**
     * 保存一个文档树作为媒体扫描来源。
     *
     * @param treeUri 用户选择的文档树 URI。
     */
    suspend fun add(treeUri: String)

    /**
     * 移除对应的扫描来源并释放授权。
     *
     * @param treeUri 待移除目录的树 URI。
     */
    suspend fun remove(treeUri: String)
}
