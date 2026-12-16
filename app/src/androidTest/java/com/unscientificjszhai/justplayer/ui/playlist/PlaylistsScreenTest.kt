package com.unscientificjszhai.justplayer.ui.playlist

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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

/** 在无状态 [PlaylistsScreen] 上验证首尾移动按钮边界、重命名非空校验与删除二次确认行为。 */
@RunWith(AndroidJUnit4::class)
class PlaylistsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val favorites = PlaylistSummary(1L, "收藏清单", 100L)
    private val backup = PlaylistSummary(2L, "旅行备用", 200L)
    private val firstItem =
        PlaylistItem(
            itemId = 11L,
            playlistId = 1L,
            sortOrder = 0,
            source =
                MediaSource.LocalVideo(
                    "local://primary/a.mp4",
                    "第一集.mp4",
                    ContentSignature(10L, 10L),
                    "content://media/1",
                    null,
                    null,
                    10L,
                ),
        )
    private val secondItem =
        PlaylistItem(
            itemId = 12L,
            playlistId = 1L,
            sortOrder = 1,
            source =
                MediaSource.LocalVideo(
                    "local://primary/b.mp4",
                    "第二集.mp4",
                    ContentSignature(20L, 20L),
                    "content://media/2",
                    null,
                    null,
                    20L,
                ),
        )

    /** 双条目播放列表中，首项禁用上移按钮、末项禁用下移按钮。 */
    @Test
    fun playlistsScreen_twoItemList_disablesUpOnFirstAndDownOnLast() {
        compose.setContent { PlaylistsScreen(sampleState(), onIntent = {}, onBack = {}) }

        val list = compose.onNode(hasScrollToNodeAction())
        list.performScrollToNode(hasText("第一集.mp4"))
        compose.onNode(hasContentDescription("上移") and hasAnyAncestor(hasText("第一集.mp4"))).assertIsDisplayed().assertIsNotEnabled()
        list.performScrollToNode(hasText("第二集.mp4"))
        compose.onNode(hasContentDescription("下移") and hasAnyAncestor(hasText("第二集.mp4"))).assertIsDisplayed().assertIsNotEnabled()
    }

    /** 点击首项的下移按钮时，分发将条目 11 移动至索引 1 的 `MoveItem` 意图。 */
    @Test
    fun playlistsScreen_clickMoveDownOnFirstItem_dispatchesMoveItemToIndexOne() {
        val intents = mutableListOf<PlaylistsIntent>()
        compose.setContent { PlaylistsScreen(sampleState(), onIntent = intents::add, onBack = {}) }

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("第一集.mp4"))
        compose.onNode(hasContentDescription("下移") and hasAnyAncestor(hasText("第一集.mp4"))).assertIsEnabled().performClick()

        compose.runOnIdle { assertEquals(listOf(PlaylistsIntent.MoveItem(1L, 11L, 1)), intents) }
    }

    /** 在重命名弹窗中输入纯空白字符串时，保存按钮应被禁用。 */
    @Test
    fun playlistsScreen_renameWithBlankText_disablesSaveButton() {
        compose.setContent { PlaylistsScreen(sampleState(), onIntent = {}, onBack = {}) }

        compose.onNode(hasText("重命名") and hasAnyAncestor(hasText("收藏清单"))).performClick()
        compose.onNodeWithText("列表名称").performTextReplacement("   ")

        compose.onNodeWithText("保存").assertIsNotEnabled()
    }

    /** 在重命名弹窗中输入有效名称并点击保存时，分发携带新名称的 `Rename` 意图。 */
    @Test
    fun playlistsScreen_renameWithValidText_dispatchesRenameIntent() {
        val intents = mutableListOf<PlaylistsIntent>()
        compose.setContent { PlaylistsScreen(sampleState(), onIntent = intents::add, onBack = {}) }

        compose.onNode(hasText("重命名") and hasAnyAncestor(hasText("收藏清单"))).performClick()
        compose.onNodeWithText("列表名称").performTextReplacement("周末片单")
        compose.onNodeWithText("保存").assertIsEnabled().performClick()

        compose.runOnIdle { assertEquals(listOf(PlaylistsIntent.Rename(1L, "周末片单")), intents) }
    }

    /** 打开删除确认弹窗后点击取消，确认不分发 `Delete` 意图。 */
    @Test
    fun playlistsScreen_cancelDeleteDialog_doesNotDispatchDeleteIntent() {
        val intents = mutableListOf<PlaylistsIntent>()
        compose.setContent { PlaylistsScreen(sampleState(), onIntent = intents::add, onBack = {}) }

        compose.onNode(hasText("删除列表") and hasAnyAncestor(hasText("收藏清单"))).performClick()
        compose.onNodeWithText("确定删除播放列表「收藏清单」及其所有条目？").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()

        compose.runOnIdle { assertTrue(intents.isEmpty()) }
    }

    /** 打开删除确认弹窗并点击确认删除时，分发对应播放列表主键的 `Delete` 意图。 */
    @Test
    fun playlistsScreen_confirmDeleteDialog_dispatchesDeleteIntent() {
        val intents = mutableListOf<PlaylistsIntent>()
        compose.setContent { PlaylistsScreen(sampleState(), onIntent = intents::add, onBack = {}) }

        compose.onNode(hasText("删除列表") and hasAnyAncestor(hasText("收藏清单"))).performClick()
        compose.onNode(hasText("删除列表") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()

        compose.runOnIdle { assertEquals(listOf(PlaylistsIntent.Delete(1L)), intents) }
    }

    private fun sampleState(): PlaylistsState =
        PlaylistsState(listOf(favorites, backup), selectedId = 1L, items = listOf(firstItem, secondItem))
}
