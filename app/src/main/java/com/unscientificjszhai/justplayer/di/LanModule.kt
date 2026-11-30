package com.unscientificjszhai.justplayer.di

import com.unscientificjszhai.justplayer.data.lan.RemoteFiles
import com.unscientificjszhai.justplayer.data.lan.SavedLanServers
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.data.local.db.LanServerDao
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LanServerRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 绑定局域网服务器仓库、浏览仓库并提供相关 DAO。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class LanModule {
    /**
     * 绑定验证、保存及移除共享服务器的仓库。
     *
     * @param impl 管理已保存服务器的实现。
     * @return 局域网服务器仓库接口。
     */
    @Binds
    abstract fun servers(impl: SavedLanServers): LanServerRepository

    /**
     * 绑定用于浏览和读取共享文件的仓库。
     *
     * @param impl 通过协议客户端访问文件的仓库实现。
     * @return 局域网文件浏览接口。
     */
    @Binds
    abstract fun files(impl: RemoteFiles): LanFileBrowserRepository

    /** 提供共享服务器持久化所需的数据库访问接口。 */
    companion object {
        /**
         * 取得共享服务器配置的 DAO。
         *
         * @param db 应用数据库。
         * @return 读写服务器配置的数据库访问接口。
         */
        @Provides
        fun lanDao(db: JustPlayerDatabase): LanServerDao = db.lanServers()
    }
}
