package com.unscientificjszhai.justplayer.data.local.db

import androidx.room.withTransaction
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import javax.inject.Inject

/**
 * 使用 Room 保存播放列表，并通过事务追加媒体和重排条目。
 *
 * @param db 保存播放列表及媒体来源快照的数据库。
 */
class PlaylistRepositoryImpl
    @Inject
    constructor(
        private val db: JustPlayerDatabase,
    ) : PlaylistRepository {
        private val dao = db.playlists()
        private val json = Json { ignoreUnknownKeys = true }

        override val playlists: Flow<List<PlaylistSummary>> = dao.observe()

        /**
         * 按播放顺序读取列表并从每条 JSON 快照还原媒体来源。
         *
         * @param playlistId 要观察的播放列表主键。
         * @return 按播放顺序排列的领域条目更新流。
         */
        override fun items(playlistId: Long): Flow<List<PlaylistItem>> =
            dao.items(playlistId).map { rows ->
                rows.mapNotNull { row ->
                    runCatching {
                        PlaylistItem(
                            row.itemId,
                            row.playlistId,
                            row.sortOrder,
                            json.decodeFromString<MediaSource>(row.serializedSourceJson),
                        )
                    }.getOrElse { error ->
                        RedactingLogger.w("PlaylistRepository", "跳过无法反序列化的播放列表条目 id=${row.itemId}", error)
                        null
                    }
                }
            }

        /**
         * 校验名称，在同一事务中创建播放列表并加入首个媒体。
         *
         * @param name 去除首尾空白后必须非空的列表名称。
         * @param source 要作为首个条目保存的媒体来源。
         * @return 新播放列表的主键。
         */
        override suspend fun createAndAdd(
            name: String,
            source: MediaSource,
        ): Long =
            db.withTransaction {
                val id = dao.insert(PlaylistEntity(name = validName(name), createdAtEpochMs = System.currentTimeMillis()))
                insert(id, source)
                id
            }

        /**
         * 在事务中计算下一个排序值并将媒体快照追加到列表末尾。
         *
         * @param playlistId 目标播放列表的主键。
         * @param source 待追加的媒体来源。
         * @return 新条目的主键。
         */
        override suspend fun add(
            playlistId: Long,
            source: MediaSource,
        ): Long = db.withTransaction { insert(playlistId, source) }

        /**
         * 去除名称首尾空白，校验非空后更新列表名称。
         *
         * @param playlistId 待重命名的列表主键。
         * @param name 用户输入的新名称。
         */
        override suspend fun rename(
            playlistId: Long,
            name: String,
        ) = dao.rename(playlistId, validName(name))

        /**
         * 删除指定播放列表及其条目。
         *
         * @param playlistId 待删除的播放列表主键。
         */
        override suspend fun remove(playlistId: Long) = dao.delete(playlistId)

        /**
         * 按条目主键移除一次媒体添加记录。
         *
         * @param itemId 待移除条目的主键。
         */
        override suspend fun removeItem(itemId: Long) = dao.removeItem(itemId)

        /**
         * 在事务中校验目标位置并按新的播放顺序重写所有排序值。
         *
         * @param playlistId 正在重排的播放列表主键。
         * @param itemId 要移动的条目主键。
         * @param newIndex 移动后该条目在列表中的零起始位置。
         */
        override suspend fun moveItem(
            playlistId: Long,
            itemId: Long,
            newIndex: Int,
        ) {
            db.withTransaction {
                val order = dao.itemIds(playlistId).toMutableList()
                require(newIndex in order.indices && itemId in order) { "无效的播放列表位置" }
                order.remove(itemId)
                order.add(newIndex, itemId)
                dao.reserveOrder(playlistId)
                order.forEachIndexed { index, id -> dao.setOrder(id, index) }
            }
        }

        private suspend fun insert(
            id: Long,
            source: MediaSource,
        ): Long =
            dao.insertItem(
                PlaylistItemEntity(
                    playlistId = id,
                    sortOrder = dao.nextOrder(id),
                    mediaKey = source.mediaKey,
                    title = source.displayName,
                    serializedSourceJson = json.encodeToString<MediaSource>(source),
                ),
            )

        private fun validName(name: String) = name.trim().also { require(it.isNotEmpty()) { "请输入播放列表名称" } }
    }
