package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import kotlinx.coroutines.flow.Flow

/** 提供播放列表及条目的观察、持久化和排序操作。 */
interface PlaylistRepository {
    val playlists: Flow<List<PlaylistSummary>>

    /**
     * 观察指定列表的条目及其播放顺序。
     *
     * @param playlistId 要观察的播放列表标识。
     * @return 按播放顺序排列的条目更新流。
     */
    fun items(playlistId: Long): Flow<List<PlaylistItem>>

    /**
     * 新建播放列表并将指定媒体作为首个条目。
     *
     * @param name 新列表的名称。
     * @param source 要保存为首个条目的媒体。
     * @return 新播放列表的标识。
     */
    suspend fun createAndAdd(
        name: String,
        source: MediaSource,
    ): Long

    /**
     * 将一项媒体追加到现有列表末尾。
     *
     * @param playlistId 目标播放列表标识。
     * @param source 要添加的媒体来源。
     * @return 新条目的标识。
     */
    suspend fun add(
        playlistId: Long,
        source: MediaSource,
    ): Long

    /**
     * 更新现有播放列表的名称。
     *
     * @param playlistId 待重命名的列表标识。
     * @param name 新列表名称。
     */
    suspend fun rename(
        playlistId: Long,
        name: String,
    )

    /**
     * 删除播放列表及其包含的条目。
     *
     * @param playlistId 待删除的列表标识。
     */
    suspend fun remove(playlistId: Long)

    /**
     * 从所属播放列表移除指定条目。
     *
     * @param itemId 待移除的条目标识。
     */
    suspend fun removeItem(itemId: Long)

    /**
     * 将指定条目移动到列表中的新位置。
     *
     * @param playlistId 正在重排的列表标识。
     * @param itemId 要移动的条目标识。
     * @param newIndex 条目移动后的零起始位置。
     */
    suspend fun moveItem(
        playlistId: Long,
        itemId: Long,
        newIndex: Int,
    )
}
