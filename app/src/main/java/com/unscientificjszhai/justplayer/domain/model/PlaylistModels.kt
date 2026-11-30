package com.unscientificjszhai.justplayer.domain.model

/**
 * 提供列表选择和展示所需的播放列表信息。
 *
 * @property playlistId 播放列表的持久化主键。
 * @property name 用户为列表指定的名称。
 * @property createdAtEpochMs 创建列表的 Unix 毫秒时间戳。
 */
data class PlaylistSummary(
    val playlistId: Long,
    val name: String,
    val createdAtEpochMs: Long,
)

/**
 * 描述一次添加到播放列表的媒体及其顺序。
 *
 * @property itemId 这次添加产生的条目标识。
 * @property playlistId 所属播放列表的标识。
 * @property sortOrder 该条目的播放顺序值。
 * @property source 可用于重新打开媒体的来源快照。
 */
data class PlaylistItem(
    val itemId: Long,
    val playlistId: Long,
    val sortOrder: Int,
    val source: MediaSource,
)
