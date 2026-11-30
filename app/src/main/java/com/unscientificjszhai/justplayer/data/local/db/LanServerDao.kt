package com.unscientificjszhai.justplayer.data.local.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** 管理共享服务器的非敏感连接配置。 */
@Dao
interface LanServerDao {
    /**
     * 观察已添加服务器的配置记录与增删改变化。
     *
     * @return 数据库中的服务器配置列表流。
     */
    @Query("SELECT * FROM lan_servers ORDER BY createdAtEpochMs, serverId")
    fun observeAllServers(): Flow<List<LanServerEntity>>

    /**
     * 读取指定服务器的已保存配置。
     *
     * @param id 服务器的稳定标识。
     * @return 对应的服务器记录，已移除时为空。
     */
    @Query("SELECT * FROM lan_servers WHERE serverId = :id")
    suspend fun get(id: String): LanServerEntity?

    /**
     * 新增或更新一条服务器配置。
     *
     * @param entity 待保存的配置记录。
     */
    @Upsert
    suspend fun upsert(entity: LanServerEntity)

    /**
     * 按标识删除已保存的服务器。
     *
     * @param id 需移除的服务器标识。
     */
    @Query("DELETE FROM lan_servers WHERE serverId = :id")
    suspend fun delete(id: String)

    /**
     * 在同一事务内切换媒体源，避免旧链接在中断后指向新的共享。
     *
     * @param oldId 原端点的配置标识。
     * @param replacement 使用独立媒体源标识的新端点配置。
     */
    @Transaction
    suspend fun replace(
        oldId: String,
        replacement: LanServerEntity,
    ) {
        upsert(replacement)
        delete(oldId)
    }
}
