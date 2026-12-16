package com.unscientificjszhai.justplayer.ui.browser

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.FileSortDirection
import com.unscientificjszhai.justplayer.domain.model.FileSortField
import com.unscientificjszhai.justplayer.domain.model.FileSortOption
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态 [FolderScreen] 上验证顶栏排序菜单的选中态、排序意图分发与切换排序后的列表归顶行为。 */
@RunWith(AndroidJUnit4::class)
class FileSortMenuTest {
    @get:Rule
    val compose = createComposeRule()

    /** 默认按名称正序展开排序菜单，确认按钮状态描述及菜单各排序项的选中状态准确。 */
    @Test
    fun folderScreen_openSortMenu_showsCurrentSortStateAndSelectedItems() {
        val state = FolderState(title = "影片", sortOption = FileSortOption(FileSortField.NAME, FileSortDirection.ASCENDING))
        compose.setContent { FolderScreen(state = state, onIntent = {}) }

        compose
            .onNode(hasContentDescription("排序方式") and stateDescription("名称，正序"))
            .assertIsDisplayed()
            .performClick()

        compose.onNode(hasText("名称")).assertIsDisplayed().assertIsSelected()
        compose.onNode(hasText("大小")).assertIsDisplayed().assertIsNotSelected()
        compose.onNode(hasText("创建时间")).assertIsDisplayed().assertIsNotSelected()
        compose.onNode(hasText("正序")).assertIsDisplayed().assertIsSelected()
        compose.onNode(hasText("倒序")).assertIsDisplayed().assertIsNotSelected()
    }

    /** 在排序菜单中选择“大小”字段，确认分发携带大小字段并保留原方向的 `ChangeSort` 意图。 */
    @Test
    fun folderScreen_selectSizeSort_dispatchesChangeSortWithSizeField() {
        val intents = mutableListOf<FolderIntent>()
        val state = FolderState(title = "影片", sortOption = FileSortOption(FileSortField.NAME, FileSortDirection.ASCENDING))
        compose.setContent { FolderScreen(state = state, onIntent = intents::add) }

        compose.onNodeWithContentDescription("排序方式").performClick()
        compose.onNodeWithText("大小").performClick()

        compose.runOnIdle {
            assertEquals(listOf(FolderIntent.ChangeSort(FileSortOption(FileSortField.SIZE, FileSortDirection.ASCENDING))), intents)
        }
    }

    /** 在排序菜单中选择“倒序”，确认分发保留原排序字段并切换为倒序的 `ChangeSort` 意图。 */
    @Test
    fun folderScreen_selectDescendingSort_dispatchesChangeSortWithDescendingDirection() {
        val intents = mutableListOf<FolderIntent>()
        val state = FolderState(title = "影片", sortOption = FileSortOption(FileSortField.SIZE, FileSortDirection.ASCENDING))
        compose.setContent { FolderScreen(state = state, onIntent = intents::add) }

        compose.onNodeWithContentDescription("排序方式").performClick()
        compose.onNodeWithText("倒序").performClick()

        compose.runOnIdle {
            assertEquals(listOf(FolderIntent.ChangeSort(FileSortOption(FileSortField.SIZE, FileSortDirection.DESCENDING))), intents)
        }
    }

    /** 在长目录中滚动到中段后切换为倒序，确认列表自动滚回顶部并展示倒序后的首个条目。 */
    @Test
    fun folderScreen_sortDirectionChangedAfterScroll_scrollsBackToFirstEntry() {
        val ascendingEntries =
            (1..40).map { index ->
                BrowserEntry("video-$index", "视频 ${index.toString().padStart(2, '0')}", PlayerRoute("local://primary/$index"))
            }
        var sortOption by mutableStateOf(FileSortOption(FileSortField.NAME, FileSortDirection.ASCENDING))
        compose.setContent {
            val entries = if (sortOption.direction == FileSortDirection.ASCENDING) ascendingEntries else ascendingEntries.reversed()
            FolderScreen(
                state = FolderState(title = "影片", entries = entries, sortOption = sortOption),
                onIntent = { intent -> if (intent is FolderIntent.ChangeSort) sortOption = intent.sort },
            )
        }

        compose.onNode(hasScrollAction()).performScrollToIndex(20)
        compose.onNodeWithContentDescription("排序方式").performClick()
        compose.onNodeWithText("倒序").performClick()

        compose.onNodeWithText("视频 40").assertIsDisplayed()
    }

    private fun stateDescription(text: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)
}
