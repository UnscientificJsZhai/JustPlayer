package com.unscientificjszhai.justplayer.ui.browser

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态 [FolderScreen] 上验证自动加载延迟指示器、手动下拉刷新与空目录提示。 */
@RunWith(AndroidJUnit4::class)
class LocalFolderPermissionRefreshTest {
    @get:Rule
    val compose = createComposeRule()

    private val sampleEntry = BrowserEntry("key", "video.mp4", PlayerRoute("key"))

    /** 自动加载在半秒以内时应继续展示现有条目而不显示刷新指示器。 */
    @Test
    fun folderScreen_autoLoadingUnderHalfSecond_hidesRefreshIndicator() {
        val state = FolderState(title = "影片", entries = listOf(sampleEntry), loading = true)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { FolderScreen(state = state, onIntent = {}) }
            compose.mainClock.advanceTimeBy(448L)

            compose.onNodeWithText("video.mp4").assertIsDisplayed()
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 自动加载超过半秒后应展示不定进度刷新指示器。 */
    @Test
    fun folderScreen_autoLoadingOverHalfSecond_showsRefreshIndicator() {
        val state = FolderState(title = "影片", entries = listOf(sampleEntry), loading = true)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { FolderScreen(state = state, onIntent = {}) }
            compose.mainClock.advanceTimeBy(576L)

            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 手动下拉目录列表时应立即展示刷新指示器并分发 `FolderIntent.Refresh`。 */
    @Test
    fun folderScreen_pullToRefresh_showsIndicatorImmediatelyAndDispatchesRefresh() {
        val intents = mutableListOf<FolderIntent>()
        val state = FolderState(title = "影片", entries = listOf(sampleEntry), loading = false)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { FolderScreen(state = state, onIntent = intents::add) }
            compose.mainClock.advanceTimeByFrame()

            compose.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 96L) }
            compose.mainClock.advanceTimeBy(96L)

            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
            compose.runOnIdle { assertEquals(listOf(FolderIntent.Refresh), intents) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 已完成加载且条目为空时，页面应展示空目录占位提示。 */
    @Test
    fun folderScreen_emptyEntriesWhenNotLoading_showsEmptyDirectoryText() {
        val state = FolderState(title = "影片", entries = emptyList(), loading = false)
        compose.setContent { FolderScreen(state = state, onIntent = {}) }

        compose.onNodeWithText("目录为空").assertIsDisplayed()
    }
}
