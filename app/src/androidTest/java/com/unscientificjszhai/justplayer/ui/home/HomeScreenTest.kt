package com.unscientificjszhai.justplayer.ui.home

import android.content.Context
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.ui.lan.ServersState
import com.unscientificjszhai.justplayer.ui.lan.lanServerItems
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 对无状态 [HomeScreen] 验证加载指示器延迟、离线服务器折叠、权限引导意图与底部权限栏布局。 */
@RunWith(AndroidJUnit4::class)
class HomeScreenTest {
    @get:Rule
    val compose = createComposeRule()

    /** 自动刷新在半秒阈值内时应保留内容并不闪现下拉刷新指示器。 */
    @Test
    fun homeScreen_autoRefreshWithinHalfSecond_hidesIndeterminateIndicator() {
        val folder = LocalFolderSummary(LocalFolderId("primary", "Movies"), "影片", "")
        val state = HomeState(folders = listOf(folder), permission = MediaPermissionState.ALL_FILES, loading = false, refreshing = true)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { HomeScreen(state = state, onIntent = {}, onRefresh = {}) }
            compose.mainClock.advanceTimeBy(448L)

            compose.onNodeWithText("影片").assertIsDisplayed()
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 自动刷新超过半秒后应展示不定进度刷新指示器。 */
    @Test
    fun homeScreen_autoRefreshBeyondHalfSecond_showsIndeterminateIndicator() {
        val folder = LocalFolderSummary(LocalFolderId("primary", "Movies"), "影片", "")
        val state = HomeState(folders = listOf(folder), permission = MediaPermissionState.ALL_FILES, loading = false, refreshing = true)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { HomeScreen(state = state, onIntent = {}, onRefresh = {}) }
            compose.mainClock.advanceTimeBy(576L)

            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 手动下拉刷新时应立即展示刷新指示器并触发刷新回调。 */
    @Test
    fun homeScreen_pullToRefresh_showsIndicatorImmediatelyAndInvokesRefresh() {
        val folder = LocalFolderSummary(LocalFolderId("primary", "Movies"), "影片", "")
        val state = HomeState(folders = listOf(folder), permission = MediaPermissionState.ALL_FILES, loading = false, refreshing = false)
        var refreshCalls = 0
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { HomeScreen(state = state, onIntent = {}, onRefresh = { refreshCalls++ }) }
            compose.mainClock.advanceTimeByFrame()

            compose.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 96L) }
            compose.mainClock.advanceTimeBy(96L)

            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, refreshCalls) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 点击首页已折叠的离线服务器分组，确认状态切换为展开并更新无障碍状态描述。 */
    @Test
    fun homeScreen_collapsedOfflineServers_clickExpandsOfflineGroup() {
        val offline =
            MonitoredServer(
                LanServerConfig(displayName = "共享", protocol = LanProtocol.SMB, host = "fixture.invalid", shareOrBasePath = "media"),
                ProbeResult.Offline("无法连接"),
            )
        compose.setContent {
            HomeScreen(
                state = HomeState(permission = MediaPermissionState.ALL_FILES, loading = false),
                onIntent = {},
                onRefresh = {},
                hasServers = true,
                serverItems = { expanded, toggle ->
                    lanServerItems(ServersState(LanPermissionState.GRANTED, listOf(offline)), expanded, toggle) {}
                },
            )
        }

        compose.onNode(stateDescription("已折叠，包含 1 台离线服务器")).performClick()

        compose.onNode(stateDescription("已展开，包含 1 台离线服务器")).assertExists()
    }

    /** 仅具有所有媒体权限时点击授予所有文件访问权限，确认分发无需回退的授权意图。 */
    @Test
    fun homeScreen_allMediaPermission_clickGrantAllFilesDispatchesNonFallbackRequest() {
        val intents = mutableListOf<HomeIntent>()
        compose.setContent {
            HomeScreen(
                state = HomeState(permission = MediaPermissionState.ALL_MEDIA, loading = false),
                onIntent = intents::add,
                onRefresh = {},
            )
        }

        compose.onNodeWithText("授予所有文件访问权限").performClick()

        compose.runOnIdle { assertEquals(listOf(HomeIntent.RequestAllFilesAccess(fallbackToMediaOnReturn = false)), intents) }
    }

    /** Android 11+ 未授权且可弹窗时点击授予所有文件访问权限，确认分发带媒体回退标记的授权意图。 */
    @Test
    fun homeScreen_deniedModernPermission_clickGrantAllFilesDispatchesFallbackRequest() {
        val intents = mutableListOf<HomeIntent>()
        compose.setContent {
            HomeScreen(
                state =
                    HomeState(
                        permission = MediaPermissionState.DENIED,
                        supportsSpecialAllFilesAccess = true,
                        canRequestDialog = true,
                        hasRequestedPermission = false,
                        loading = false,
                    ),
                onIntent = intents::add,
                onRefresh = {},
            )
        }

        compose.onNodeWithText("授予所有文件访问权限").performClick()

        compose.runOnIdle { assertEquals(listOf(HomeIntent.RequestAllFilesAccess(fallbackToMediaOnReturn = true)), intents) }
    }

    /** 显示所有文件访问首次引导弹窗并点击确认按钮，确认分发 `ConfirmAllFilesAccess` 意图。 */
    @Test
    fun homeScreen_allFilesRationaleDialog_confirmDispatchesConfirmAllFilesAccess() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intents = mutableListOf<HomeIntent>()
        compose.setContent {
            HomeScreen(
                state =
                    HomeState(
                        permission = MediaPermissionState.DENIED,
                        showAllFilesRationaleDialog = true,
                        loading = false,
                    ),
                onIntent = intents::add,
                onRefresh = {},
            )
        }

        val inDialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText(context.getString(R.string.all_files_prompt_message)) and inDialog).assertIsDisplayed()
        compose.onNode(hasText(context.getString(R.string.grant_all_files_access)) and inDialog and hasClickAction()).performClick()

        compose.runOnIdle { assertEquals(listOf(HomeIntent.ConfirmAllFilesAccess), intents) }
    }

    /** 长列表搭配常驻底部权限栏时，权限栏贴齐底边、悬浮按钮避让其上方且滚动到底部后末项不被遮挡。 */
    @Test
    fun homeScreen_scrolledToLastFolder_clearsPinnedPermissionBarHeight() {
        val thirtyFolders =
            (1..30).map { index ->
                LocalFolderSummary(LocalFolderId("primary", "Folder$index"), "目录 $index", "$index 个视频")
            }
        compose.setContent {
            HomeScreen(
                state =
                    HomeState(
                        folders = thirtyFolders,
                        permission = MediaPermissionState.PARTIAL_MEDIA,
                        loading = false,
                    ),
                onIntent = {},
                onRefresh = {},
            )
        }

        val rootBounds = compose.onRoot().getUnclippedBoundsInRoot()
        val barBounds =
            compose.onNode(stateDescription("仅显示已授权的部分视频，且无法自动读取同目录字幕。")).assertIsDisplayed().getUnclippedBoundsInRoot()
        val fabBounds = compose.onNodeWithContentDescription("添加服务器").assertIsDisplayed().getUnclippedBoundsInRoot()
        compose.onNode(hasScrollAction()).performScrollToIndex(29)
        val lastBounds = compose.onNodeWithText("目录 30").assertIsDisplayed().getUnclippedBoundsInRoot()

        assertEquals("权限栏应固定贴齐底部边缘", rootBounds.bottom.value, barBounds.bottom.value, 1f)
        assertTrue("悬浮添加按钮应避让到底部权限栏上方", fabBounds.bottom <= barBounds.top)
        assertTrue("滚动到底部后末项应完整位于底部权限栏上方", lastBounds.bottom <= barBounds.top)
    }

    private fun stateDescription(text: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)
}
