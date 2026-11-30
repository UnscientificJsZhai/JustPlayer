package com.unscientificjszhai.justplayer.data.local.db

import androidx.room.Database
import androidx.room.RoomDatabase

/** 应用的 Room 数据库入口，提供持久化数据对应的 DAO。 */
@Database(entities = [AuthorizedDirectoryEntity::class], version = 1, exportSchema = true)
abstract class JustPlayerDatabase : RoomDatabase() {
    /**
     * 获取管理 SAF 目录授权记录的 DAO。
     *
     * @return 授权目录的数据库访问接口。
     */
    abstract fun authorizedDirectories(): AuthorizedDirectoryDao
}
