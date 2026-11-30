package com.unscientificjszhai.justplayer.data.local.db

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase

/** 应用的 Room 数据库入口，提供持久化数据对应的 DAO。 */
@Database(
    entities = [
        AuthorizedDirectoryEntity::class,
        LanServerEntity::class,
        WatchProgressEntity::class,
        PerMediaMemoryEntity::class,
        PlaylistEntity::class,
        PlaylistItemEntity::class,
    ],
    version = 4,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4)],
)
abstract class JustPlayerDatabase : RoomDatabase() {
    /**
     * 获取管理 SAF 目录授权记录的 DAO。
     *
     * @return 授权目录的数据库访问接口。
     */
    abstract fun authorizedDirectories(): AuthorizedDirectoryDao

    /**
     * 获取已保存共享服务器的数据库访问接口。
     *
     * @return 管理服务器配置记录的 DAO。
     */
    abstract fun lanServers(): LanServerDao

    /**
     * 取得观看进度和逐媒体设置的数据库访问接口。
     *
     * @return 当前数据库的观看历史 DAO。
     */
    abstract fun watchHistory(): WatchHistoryDao

    /**
     * 取得维护播放列表和列表内媒体顺序的 DAO。
     *
     * @return 当前数据库的播放列表访问接口。
     */
    abstract fun playlists(): PlaylistDao
}
