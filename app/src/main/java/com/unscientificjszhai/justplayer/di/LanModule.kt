package com.unscientificjszhai.justplayer.di

import com.unscientificjszhai.justplayer.core.permissions.LanAccessChecker
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.security.CredentialStore
import com.unscientificjszhai.justplayer.core.security.CredentialVault
import com.unscientificjszhai.justplayer.data.lan.RemoteFiles
import com.unscientificjszhai.justplayer.data.lan.SavedLanServers
import com.unscientificjszhai.justplayer.data.lan.ServerStatusMonitor
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.data.local.db.LanServerDao
import com.unscientificjszhai.justplayer.data.thumbnail.LanVideoThumbnailLoader
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LanServerMonitor
import com.unscientificjszhai.justplayer.domain.repository.LanServerRepository
import com.unscientificjszhai.justplayer.domain.repository.LanThumbnailRepository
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

    /**
     * 绑定保存共享服务器密码的凭据库。
     *
     * @param impl 使用 Android Keystore 加密落盘的实现。
     * @return 凭据库接口。
     */
    @Binds
    abstract fun credentialVault(impl: CredentialStore): CredentialVault

    /**
     * 绑定连接前的局域网访问权限检查。
     *
     * @param impl 结合系统版本与授权状态判断权限的实现。
     * @return 局域网访问检查接口。
     */
    @Binds
    abstract fun lanAccessChecker(impl: LanPermissionManager): LanAccessChecker

    /**
     * 绑定局域网服务器在线状态监控接口。
     *
     * @param impl 监听网络并探测服务器状态的实现。
     * @return 服务器状态监控接口。
     */
    @Binds
    abstract fun monitor(impl: ServerStatusMonitor): LanServerMonitor

    /**
     * 绑定远程视频缩略图仓库接口。
     *
     * @param impl 使用优先队列与分段流提取远程缩略图的实现。
     * @return 远程缩略图加载接口。
     */
    @Binds
    abstract fun lanThumbnails(impl: LanVideoThumbnailLoader): LanThumbnailRepository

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
