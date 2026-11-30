package com.unscientificjszhai.justplayer.di

import com.unscientificjszhai.justplayer.data.local.db.PlaylistRepositoryImpl
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 向 Hilt 注册 Room 播放列表仓库。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class PlaylistModule {
    /**
     * 将数据库实现绑定到播放列表仓库接口。
     *
     * @param repository 负责持久化列表和条目的仓库实现。
     * @return 供播放列表调用方注入的仓库接口。
     */
    @Binds
    abstract fun playlists(repository: PlaylistRepositoryImpl): PlaylistRepository
}
