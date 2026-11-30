package com.unscientificjszhai.justplayer.data.local.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import kotlinx.coroutines.flow.Flow

/**
 * 保存用户创建的播放列表及其创建时间。
 *
 * @property playlistId 播放列表自增主键。
 * @property name 用户填写的列表名称。
 * @property createdAtEpochMs 创建列表的 Unix 毫秒时间戳。
 */
@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey(autoGenerate = true) val playlistId: Long = 0,
    val name: String,
    val createdAtEpochMs: Long,
)

/**
 * 将可恢复的媒体来源与它在某个播放列表中的顺序一起保存。
 *
 * @property itemId 区分每次添加的列表条目的自增主键。
 * @property playlistId 所属播放列表的外键。
 * @property sortOrder 条目在该列表内的排序值。
 * @property mediaKey 媒体来源的稳定键。
 * @property title 添加条目时保存的媒体显示名称。
 * @property serializedSourceJson 重建媒体来源所需的 JSON 快照。
 */
@Entity(
    tableName = "playlist_items",
    foreignKeys = [
        ForeignKey(
            entity = PlaylistEntity::class,
            parentColumns = ["playlistId"],
            childColumns = ["playlistId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["playlistId", "sortOrder"], unique = true)],
)
data class PlaylistItemEntity(
    @PrimaryKey(autoGenerate = true) val itemId: Long = 0,
    val playlistId: Long,
    val sortOrder: Int,
    val mediaKey: String,
    val title: String,
    val serializedSourceJson: String,
)

/** 读写播放列表和列表条目，并维护同一列表中的唯一排序值。 */
@Dao
interface PlaylistDao {
    /**
     * 按创建时间和主键观察播放列表摘要。
     *
     * @return 数据库变化时重新发出的有序列表摘要。
     */
    @Query("SELECT playlistId, name, createdAtEpochMs FROM playlists ORDER BY createdAtEpochMs, playlistId")
    fun observe(): Flow<List<PlaylistSummary>>

    /**
     * 按排序值观察指定列表的所有媒体条目。
     *
     * @param id 要读取的播放列表主键。
     * @return 条目按播放顺序排列的更新流。
     */
    @Query("SELECT * FROM playlist_items WHERE playlistId = :id ORDER BY sortOrder")
    fun items(id: Long): Flow<List<PlaylistItemEntity>>

    /**
     * 插入一个播放列表并分配主键。
     *
     * @param playlist 包含名称和创建时间的列表记录。
     * @return 新列表的主键。
     */
    @Insert
    suspend fun insert(playlist: PlaylistEntity): Long

    /**
     * 将媒体条目插入其所属播放列表。
     *
     * @param item 包含媒体来源和排序值的条目记录。
     * @return 新条目的主键。
     */
    @Insert
    suspend fun insertItem(item: PlaylistItemEntity): Long

    /**
     * 查询用于追加条目的下一个排序值。
     *
     * @param id 要追加条目的播放列表主键。
     * @return 已有最大排序值加一，空列表返回零。
     */
    @Query("SELECT COALESCE(MAX(sortOrder) + 1, 0) FROM playlist_items WHERE playlistId = :id")
    suspend fun nextOrder(id: Long): Int

    /**
     * 更新指定播放列表的名称。
     *
     * @param id 待重命名的列表主键。
     * @param name 要保存的新名称。
     */
    @Query("UPDATE playlists SET name = :name WHERE playlistId = :id")
    suspend fun rename(
        id: Long,
        name: String,
    )

    /**
     * 删除播放列表并通过外键级联删除其条目。
     *
     * @param id 待删除的列表主键。
     */
    @Query("DELETE FROM playlists WHERE playlistId = :id")
    suspend fun delete(id: Long)

    /**
     * 从播放列表中删除一个条目。
     *
     * @param itemId 待删除条目的主键。
     */
    @Query("DELETE FROM playlist_items WHERE itemId = :itemId")
    suspend fun removeItem(itemId: Long)

    /**
     * 按当前播放顺序查询指定列表的条目主键。
     *
     * @param id 目标播放列表的主键。
     * @return 按当前排序值排列的条目主键。
     */
    @Query("SELECT itemId FROM playlist_items WHERE playlistId = :id ORDER BY sortOrder")
    suspend fun itemIds(id: Long): List<Long>

    /**
     * 重排前将列表现有排序值移至负数区间，腾出非负位置以避免唯一索引冲突。
     *
     * @param id 正在重排的播放列表主键。
     */
    @Query("UPDATE playlist_items SET sortOrder = -sortOrder - 1 WHERE playlistId = :id")
    suspend fun reserveOrder(id: Long)

    /**
     * 更新单个条目的排序值。
     *
     * @param itemId 要重新定位的条目主键。
     * @param position 该条目在列表中的新排序值。
     */
    @Query("UPDATE playlist_items SET sortOrder = :position WHERE itemId = :itemId")
    suspend fun setOrder(
        itemId: Long,
        position: Int,
    )
}
