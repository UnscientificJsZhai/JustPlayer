package com.unscientificjszhai.justplayer.ui.playlist

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.data.local.db.PlaylistRepositoryImpl
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.milliseconds

/** 在 Compose 中验证独立播放列表管理界面的起播、重命名、重排、移除条目与删表确认。 */
@RunWith(AndroidJUnit4::class)
class PlaylistsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    /** 切换至仍在查询的列表时，来自上一个列表的删除操作应立即失效。 */
    @Test
    fun slowListSwitchDropsPreviousItemsAndTheirActions() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val db = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
            try {
                val library = PlaylistRepositoryImpl(db)
                val video = MediaSource.LanVideo("server", "film", "电影", ContentSignature(10, 10))
                val first = library.createAndAdd("甲", video)
                val releaseQuery = CompletableDeferred<Unit>()
                val slow =
                    object : PlaylistRepository by library {
                        override fun items(playlistId: Long) =
                            library.items(playlistId).onStart {
                                if (playlistId !=
                                    first
                                ) {
                                    releaseQuery.await()
                                }
                            }
                    }
                val model = withContext(Dispatchers.Main) { PlaylistsViewModel(slow) }
                try {
                    withTimeout(5000.milliseconds) {
                        val oldItem =
                            model.uiState
                                .first { it.items.isNotEmpty() }
                                .items
                                .single()
                        val second = library.createAndAdd("乙", video)
                        model.uiState.first { it.playlists.size == 2 }
                        withContext(Dispatchers.Main) {
                            model.dispatch(PlaylistsIntent.Select(second))
                            assertEquals(second, model.uiState.value.selectedId)
                            assertEquals(emptyList<PlaylistItem>(), model.uiState.value.items)
                            model.dispatch(PlaylistsIntent.RemoveItem(oldItem.itemId))
                        }
                        releaseQuery.complete(Unit)
                        model.uiState.first { it.items.singleOrNull()?.playlistId == second }
                        assertEquals(listOf(oldItem), library.items(first).first())
                    }
                } finally {
                    model.viewModelScope.cancel()
                }
            } finally {
                db.close()
            }
        }

    /** 渲染两个播放列表及选中列表的两项视频，依次触发选表、起播、重命名、上移下移、移除与删除列表并核对意图。 */
    @Test
    fun playlistActions_dispatchSelectPlayRenameReorderRemoveAndDelete() {
        val listOne = PlaylistSummary(1L, "收藏清单", 100L)
        val listTwo = PlaylistSummary(2L, "旅行备用", 200L)
        val itemOne =
            PlaylistItem(
                itemId = 11L,
                playlistId = 1L,
                sortOrder = 0,
                source =
                    MediaSource.LocalVideo(
                        "local://primary/a.mp4",
                        "第一集.mp4",
                        ContentSignature(10, 10),
                        "content://media/1",
                        null,
                        null,
                        10,
                    ),
            )
        val itemTwo =
            PlaylistItem(
                itemId = 12L,
                playlistId = 1L,
                sortOrder = 1,
                source =
                    MediaSource.LocalVideo(
                        "local://primary/b.mp4",
                        "第二集.mp4",
                        ContentSignature(20, 20),
                        "content://media/2",
                        null,
                        null,
                        20,
                    ),
            )
        val intents = mutableListOf<PlaylistsIntent>()
        compose.setContent {
            PlaylistsScreen(
                state = PlaylistsState(listOf(listOne, listTwo), selectedId = 1L, items = listOf(itemOne, itemTwo)),
                onIntent = intents::add,
                onBack = {},
            )
        }

        compose.onNodeWithText("旅行备用", useUnmergedTree = true).performClick()
        compose.onNodeWithText("第二集.mp4", useUnmergedTree = true).performClick()
        compose.onAllNodesWithContentDescription("下移")[0].performClick()
        compose.onAllNodesWithContentDescription("上移")[1].performClick()
        compose.onAllNodesWithContentDescription("移除")[0].performClick()

        compose.onAllNodesWithText("重命名")[0].performClick()
        compose.onNodeWithText("列表名称").performTextReplacement("周末片单")
        compose.onNodeWithText("保存").performClick()

        compose.onAllNodesWithText("删除列表")[0].performClick()
        compose.onNodeWithText("确定删除播放列表「收藏清单」及其所有条目？").assertIsDisplayed()
        compose.onAllNodesWithText("删除列表").fetchSemanticsNodes().let { nodes ->
            compose.onAllNodesWithText("删除列表")[nodes.lastIndex].performClick()
        }

        compose.runOnIdle {
            assertEquals(
                listOf(
                    PlaylistsIntent.Select(2L),
                    PlaylistsIntent.PlayItem(itemTwo),
                    PlaylistsIntent.MoveItem(1L, 11L, 1),
                    PlaylistsIntent.MoveItem(1L, 12L, 0),
                    PlaylistsIntent.RemoveItem(11L),
                    PlaylistsIntent.Rename(1L, "周末片单"),
                    PlaylistsIntent.Delete(1L),
                ),
                intents,
            )
        }
    }
}
