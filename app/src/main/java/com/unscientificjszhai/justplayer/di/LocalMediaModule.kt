package com.unscientificjszhai.justplayer.di

import com.unscientificjszhai.justplayer.data.local.mediastore.AndroidLocalMediaRepository
import com.unscientificjszhai.justplayer.data.local.mediastore.PersistedDirectoryRepository
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 绑定本地媒体索引和文档树授权的仓库实现。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class LocalMediaModule {
    /**
     * 绑定组合系统媒体库和 SAF 扫描的仓库。
     *
     * @param repository Android 平台的本地媒体仓库实现。
     * @return 用于浏览本地媒体的仓库。
     */
    @Binds
    abstract fun localMedia(repository: AndroidLocalMediaRepository): LocalMediaRepository

    /**
     * 绑定管理持久 SAF 授权的仓库。
     *
     * @param repository 协调系统授权与数据库的目录仓库实现。
     * @return 授权目录仓库接口。
     */
    @Binds
    abstract fun directories(repository: PersistedDirectoryRepository): AuthorizedDirectoryRepository
}
