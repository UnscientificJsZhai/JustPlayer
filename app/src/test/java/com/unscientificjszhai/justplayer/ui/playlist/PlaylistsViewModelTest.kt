package com.unscientificjszhai.justplayer.ui.playlist

import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import com.unscientificjszhai.justplayer.ui.ViewModelTestRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

/** 验证独立播放列表管理视图模型在切换列表与并发查询时的状态清理和动作防护逻辑。 */
class PlaylistsViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @get:Rule
    val models = ViewModelTestRule(dispatcher)

    /** 切换至仍在挂起查询的列表后，旧条目应立即清空，期间针对旧条目的移除意图不会发给仓库。 */
    @Test
    fun slowListSwitchDropsPreviousItemsAndTheirActions() =
        runTest(dispatcher) {
            val repository = FakePlaylistRepository()
            val model = PlaylistsViewModel(repository).also(models::track)
            testScheduler.runCurrent()
            assertEquals(listOf(repository.firstItem), model.uiState.value.items)

            val secondId = repository.secondItem.playlistId
            model.dispatch(PlaylistsIntent.Select(secondId))
            withTimeout(5_000L.milliseconds) { repository.queryStarted.await() }
            assertEquals(secondId, model.uiState.value.selectedId)
            assertTrue(model.uiState.value.items.isEmpty())

            model.dispatch(PlaylistsIntent.RemoveItem(repository.firstItem.itemId))
            testScheduler.runCurrent()
            repository.releaseQuery.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf(repository.secondItem), model.uiState.value.items)
            assertTrue(repository.removedItems.isEmpty())
        }

    /** 两个列表各提供一个条目，第二次查询等待放行，记录视图模型发来的删除请求。 */
    private class FakePlaylistRepository : PlaylistRepository {
        private val video = MediaSource.LanVideo("server", "film", "电影", ContentSignature(10, 10))
        val firstItem = PlaylistItem(11L, 1L, 0, video)
        val secondItem = PlaylistItem(22L, 2L, 0, video)
        val queryStarted = CompletableDeferred<Unit>()
        val releaseQuery = CompletableDeferred<Unit>()
        val removedItems = mutableListOf<Long>()
        override val playlists = flowOf(listOf(PlaylistSummary(1L, "甲", 1L), PlaylistSummary(2L, "乙", 2L)))

        override fun items(playlistId: Long): Flow<List<PlaylistItem>> =
            flow {
                if (playlistId == firstItem.playlistId) {
                    emit(listOf(firstItem))
                } else {
                    assertEquals(secondItem.playlistId, playlistId)
                    queryStarted.complete(Unit)
                    releaseQuery.await()
                    emit(listOf(secondItem))
                }
            }

        override suspend fun removeItem(itemId: Long) {
            removedItems += itemId
        }

        override suspend fun createAndAdd(
            name: String,
            source: MediaSource,
        ): Long = throw AssertionError("不应新建列表")

        override suspend fun add(
            playlistId: Long,
            source: MediaSource,
        ): Long = throw AssertionError("不应添加条目")

        override suspend fun rename(
            playlistId: Long,
            name: String,
        ): Unit = throw AssertionError("不应重命名列表")

        override suspend fun remove(playlistId: Long): Unit = throw AssertionError("不应删除列表")

        override suspend fun moveItem(
            playlistId: Long,
            itemId: Long,
            newIndex: Int,
        ): Unit = throw AssertionError("不应移动条目")
    }
}
