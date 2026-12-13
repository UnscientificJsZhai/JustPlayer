package com.unscientificjszhai.justplayer.ui.playlist

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在 Compose 中验证播放列表管理界面的首尾移动边界、空白重命名禁用及删除二次确认防护。 */
@RunWith(AndroidJUnit4::class)
class PlaylistsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    /** 验证首尾条目禁用越界移动按钮，重命名弹窗拦截空白输入，删除弹窗取消不发出意图且确认后提交请求。 */
    @Test
    fun playlistDialogsAndItemBounds_guardInvalidInputsAndConfirmDeletion() {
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

        val list = compose.onNode(hasScrollToNodeAction())
        list.performScrollToNode(hasText("第一集.mp4"))
        compose.onAllNodesWithContentDescription("上移")[0].assertIsNotEnabled()
        compose.onAllNodesWithContentDescription("下移")[0].assertIsEnabled().performClick()

        list.performScrollToNode(hasText("第二集.mp4"))
        val downButtons = compose.onAllNodesWithContentDescription("下移")
        downButtons[downButtons.fetchSemanticsNodes().lastIndex].assertIsNotEnabled()

        list.performScrollToIndex(0)
        compose.onAllNodesWithText("重命名")[0].performClick()
        compose.onNodeWithText("列表名称").performTextReplacement("   ")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithText("列表名称").performTextReplacement("周末片单")
        compose.onNodeWithText("保存").assertIsEnabled().performClick()

        list.performScrollToIndex(0)
        compose.onAllNodesWithText("删除列表")[0].performClick()
        compose.onNodeWithText("确定删除播放列表「收藏清单」及其所有条目？").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertTrue(intents.none { it is PlaylistsIntent.Delete }) }

        compose.onAllNodesWithText("删除列表")[0].performClick()
        val deleteButtons = compose.onAllNodesWithText("删除列表")
        deleteButtons[deleteButtons.fetchSemanticsNodes().lastIndex].performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(
                    PlaylistsIntent.MoveItem(1L, 11L, 1),
                    PlaylistsIntent.Rename(1L, "周末片单"),
                    PlaylistsIntent.Delete(1L),
                ),
                intents,
            )
        }
    }
}
