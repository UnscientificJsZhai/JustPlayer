package com.unscientificjszhai.justplayer.ui.playlist

import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** 验证独立播放列表管理视图模型在切换列表与并发查询时的状态清理和动作防护逻辑。 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistsViewModelTest {
    private val mainDispatcher = UnconfinedTestDispatcher()

    /** 将主协程调度器替换为即时测试调度器以便同步观察状态变化。 */
    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    /** 测试结束后恢复默认主协程调度器。 */
    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** 切换至仍在挂起查询的列表后，旧列表条目应立即清空，期间针对旧条目的移除意图被丢弃且原列表保持完整。 */
    @Test
    fun slowListSwitchDropsPreviousItemsAndTheirActions() =
        runTest(mainDispatcher) {
            val video = MediaSource.LanVideo("server", "film", "电影", ContentSignature(10, 10))
            val releaseQuery = CompletableDeferred<Unit>()
            var firstId = 0L
            val repository =
                FakePlaylistRepository(
                    beforeEmitItems = { playlistId ->
                        if (playlistId != firstId) {
                            releaseQuery.await()
                        }
                    },
                )
            firstId = repository.createAndAdd("甲", video)
            val model = PlaylistsViewModel(repository)
            try {
                val oldItem = model.uiState.value.items.single()
                val secondId = repository.createAndAdd("乙", video)
                assertEquals(2, model.uiState.value.playlists.size)

                model.dispatch(PlaylistsIntent.Select(secondId))
                assertEquals(secondId, model.uiState.value.selectedId)
                assertEquals(emptyList<PlaylistItem>(), model.uiState.value.items)

                model.dispatch(PlaylistsIntent.RemoveItem(oldItem.itemId))

                releaseQuery.complete(Unit)
                assertEquals(secondId, model.uiState.value.items.single().playlistId)
                assertEquals(listOf(oldItem), repository.items(firstId).first())
            } finally {
                model.viewModelScope.cancel()
            }
        }

    /** 在内存中模拟播放列表仓库并允许按列表拦截条目流发射的测试替身。 */
    private class FakePlaylistRepository(
        private val beforeEmitItems: suspend (Long) -> Unit = {},
    ) : PlaylistRepository {
        private var nextPlaylistId = 1L
        private var nextItemId = 1L
        private val playlistsState = MutableStateFlow<List<PlaylistSummary>>(emptyList())
        private val itemsByPlaylist = MutableStateFlow<Map<Long, List<PlaylistItem>>>(emptyMap())

        override val playlists: Flow<List<PlaylistSummary>> = playlistsState

        override fun items(playlistId: Long): Flow<List<PlaylistItem>> =
            itemsByPlaylist
                .map { it[playlistId].orEmpty() }
                .onStart { beforeEmitItems(playlistId) }

        override suspend fun createAndAdd(
            name: String,
            source: MediaSource,
        ): Long {
            val playlistId = nextPlaylistId++
            val summary = PlaylistSummary(playlistId = playlistId, name = name, createdAtEpochMs = playlistId)
            val item = PlaylistItem(itemId = nextItemId++, playlistId = playlistId, sortOrder = 0, source = source)
            itemsByPlaylist.update { it + (playlistId to listOf(item)) }
            playlistsState.update { it + summary }
            return playlistId
        }

        override suspend fun add(
            playlistId: Long,
            source: MediaSource,
        ): Long {
            val itemId = nextItemId++
            itemsByPlaylist.update { current ->
                val existing = current[playlistId].orEmpty()
                val item =
                    PlaylistItem(
                        itemId = itemId,
                        playlistId = playlistId,
                        sortOrder = existing.size,
                        source = source,
                    )
                current + (playlistId to (existing + item))
            }
            return itemId
        }

        override suspend fun rename(
            playlistId: Long,
            name: String,
        ) {
            playlistsState.update { list ->
                list.map { if (it.playlistId == playlistId) it.copy(name = name) else it }
            }
        }

        override suspend fun remove(playlistId: Long) {
            playlistsState.update { list -> list.filterNot { it.playlistId == playlistId } }
            itemsByPlaylist.update { it - playlistId }
        }

        override suspend fun removeItem(itemId: Long) {
            itemsByPlaylist.update { current ->
                current.mapValues { (_, items) ->
                    items
                        .filterNot { it.itemId == itemId }
                        .mapIndexed { index, item -> item.copy(sortOrder = index) }
                }
            }
        }

        override suspend fun moveItem(
            playlistId: Long,
            itemId: Long,
            newIndex: Int,
        ) {
            itemsByPlaylist.update { current ->
                val list = current[playlistId]?.toMutableList() ?: return@update current
                val oldIndex = list.indexOfFirst { it.itemId == itemId }
                if (oldIndex < 0) return@update current
                val moved = list.removeAt(oldIndex)
                list.add(newIndex.coerceIn(0, list.size), moved)
                current + (playlistId to list.mapIndexed { index, item -> item.copy(sortOrder = index) })
            }
        }
    }
}
