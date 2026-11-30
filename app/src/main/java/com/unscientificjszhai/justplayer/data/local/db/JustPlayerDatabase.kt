package com.unscientificjszhai.justplayer.data.local.db

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase

/** 应用的 Room 数据库入口，提供持久化数据对应的 DAO。 */
@Database(
    entities = [AuthorizedDirectoryEntity::class, LanServerEntity::class],
    version = 2,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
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
}
