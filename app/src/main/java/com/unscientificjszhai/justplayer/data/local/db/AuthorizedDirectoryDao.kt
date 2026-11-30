package com.unscientificjszhai.justplayer.data.local.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** 管理本地数据库中的 SAF 目录授权记录。 */
@Dao
interface AuthorizedDirectoryDao {
    /**
     * 观察用户保存的目录及其后续变更。
     *
     * @return 按查询排序的授权目录记录流。
     */
    @Query("SELECT * FROM authorized_directories ORDER BY addedAtEpochMs, treeUri")
    fun observe(): Flow<List<AuthorizedDirectoryEntity>>

    /**
     * 保存用户授权的文档树记录。
     *
     * @param directory 包含树 URI 和显示信息的授权记录。
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(directory: AuthorizedDirectoryEntity)

    /**
     * 按树 URI 删除授权目录记录。
     *
     * @param treeUri 待删除目录的 SAF 树 URI。
     */
    @Query("DELETE FROM authorized_directories WHERE treeUri = :treeUri")
    suspend fun delete(treeUri: String)
}
