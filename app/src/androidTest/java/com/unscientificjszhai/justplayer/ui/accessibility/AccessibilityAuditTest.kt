package com.unscientificjszhai.justplayer.ui.accessibility

import android.content.Context
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.core.app.ApplicationProvider
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.AuthStatus
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.player.engine.EngineTrack
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.browser.BrowserEntry
import com.unscientificjszhai.justplayer.ui.browser.FolderScreen
import com.unscientificjszhai.justplayer.ui.browser.FolderState
import com.unscientificjszhai.justplayer.ui.home.HomeIntent
import com.unscientificjszhai.justplayer.ui.home.HomeScreen
import com.unscientificjszhai.justplayer.ui.home.HomeState
import com.unscientificjszhai.justplayer.ui.lan.LanDirectoryState
import com.unscientificjszhai.justplayer.ui.lan.LanFolderGrid
import com.unscientificjszhai.justplayer.ui.lan.LanServersManageScreen
import com.unscientificjszhai.justplayer.ui.lan.ServerEditor
import com.unscientificjszhai.justplayer.ui.lan.ServersState
import com.unscientificjszhai.justplayer.ui.lan.lanServerItems
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import com.unscientificjszhai.justplayer.ui.player.PlayerScreen
import com.unscientificjszhai.justplayer.ui.player.PlayerUiState
import com.unscientificjszhai.justplayer.ui.player.controls.ControlState
import com.unscientificjszhai.justplayer.ui.playlist.PlaylistsScreen
import com.unscientificjszhai.justplayer.ui.playlist.PlaylistsState
import com.unscientificjszhai.justplayer.ui.settings.DirectoryState
import com.unscientificjszhai.justplayer.ui.settings.LocalDirectoriesManageScreen
import com.unscientificjszhai.justplayer.ui.settings.OpenSourceLicensesScreen
import com.unscientificjszhai.justplayer.ui.settings.SettingsCategory
import com.unscientificjszhai.justplayer.ui.settings.SettingsScreen
import com.unscientificjszhai.justplayer.ui.settings.SettingsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** 检查 Compose 合并语义树中操作控件的读屏名称、状态说明及播放器面板布局。 */
class AccessibilityAuditTest {
    @get:Rule val compose = createComposeRule()

    /**
     * 遍历当前页面的可点击节点和可调进度节点，检查页面确有可操作控件，且每个控件都具有可朗读的文字或内容描述。
     *
     * @param screen 断言失败时用于定位问题的页面或状态名称。
     * @param iconButtonsOnly 同时要求操作按钮只有图标，点击时仍有可朗读的名称。
     */
    private fun audit(
        screen: String,
        iconButtonsOnly: Boolean = false,
    ) {
        val action = hasClickAction() or SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)
        val nodes = compose.onAllNodes(action).fetchSemanticsNodes()
        assertTrue("$screen 缺少可操作节点", nodes.isNotEmpty())
        for (node in nodes) {
            val values = node.config
            val text = values.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.isNotBlank() }
            val description = values.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.isNotBlank() }
            assertTrue("$screen 存在未命名的可操作节点，id=${node.id} $values", text || description)
            if (iconButtonsOnly && values.getOrNull(SemanticsProperties.Role) == Role.Button) {
                assertTrue("$screen 图标按钮包含文字或缺少描述，id=${node.id} $values", !text && description)
            }
        }
    }

    // LazyColumn 只组合当前视口附近的行。按视口高度分段向前滚动并保留重叠区，避免矮窗口或高尾项触发下标越界。
    private fun auditListActions(page: String) {
        val scrollFraction = 0.75f
        val lists = compose.onAllNodes(hasScrollToNodeAction())
        for (index in lists.fetchSemanticsNodes().indices) {
            val list = lists[index]
            var steps = 0
            while (true) {
                val node = list.fetchSemanticsNode()
                val range = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) ?: break
                val before = compose.runOnIdle { range.value() }
                if (compose.runOnIdle { before >= range.maxValue() }) break
                val step = (node.size.height * scrollFraction).coerceAtLeast(1f)
                val delta = if (range.reverseScrolling) -step else step
                list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, delta) }
                steps++
                audit("$page 第 ${steps + 1} 屏")
                assertTrue("$page 排查第 ${steps + 1} 屏时未滚动", compose.runOnIdle { range.value() > before })
            }
            if (steps > 0) list.performScrollToIndex(0)
        }
    }

    private fun state(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)

    /** 自动扫描与服务器探测在半秒内完成时不闪现指示器，较慢的自动重扫超过半秒才显示，手动下拉则立即显示直到扫描结束。 */
    @Test fun homeLoading_fastInitialScanAndProbeDoNotFlashProgress() {
        var home by mutableStateOf(HomeState(permission = MediaPermissionState.ALL_FILES, refreshing = true))
        var checkingServers by mutableStateOf(false)
        val indicator = compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { HomeScreen(home, onIntent = {}, onRefresh = {}, refreshingServers = checkingServers) }
            compose.mainClock.advanceTimeBy(96)
            compose.onNodeWithText("正在读取本地视频…").assertIsDisplayed()
            indicator.assertDoesNotExist()

            val movies = LocalFolderSummary(LocalFolderId("primary", "Movies"), "影片", "")
            compose.runOnIdle { home = home.copy(loading = false, refreshing = false, folders = listOf(movies)) }
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithText("影片").assertIsDisplayed()
            compose.runOnIdle { checkingServers = true }
            compose.mainClock.advanceTimeBy(200)
            indicator.assertDoesNotExist()
            compose.runOnIdle { checkingServers = false }
            compose.mainClock.advanceTimeBy(400)
            indicator.assertDoesNotExist()

            compose.runOnIdle { home = home.copy(refreshing = true) }
            compose.mainClock.advanceTimeBy(448)
            compose.onNodeWithText("影片").assertIsDisplayed()
            indicator.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(128)
            indicator.assertIsDisplayed()
            compose.runOnIdle { home = home.copy(refreshing = false) }
            // 等待指示器收起动画结束。
            compose.mainClock.advanceTimeBy(1_000)
            indicator.assertDoesNotExist()

            compose.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 96) }
            compose.mainClock.advanceTimeBy(96)
            indicator.assertIsDisplayed()
            compose.runOnIdle { home = home.copy(refreshing = true) }
            compose.mainClock.advanceTimeBy(64)
            indicator.assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle { home = home.copy(refreshing = false) }
        indicator.assertDoesNotExist()
    }

    /** 依次模拟所有文件、所有媒体、部分媒体、高/低版本未授权及首次引导弹窗状态与局域网权限，检查首页底部常驻提醒与交互语义。 */
    @Test fun homePermissionsAndOfflineFoldExposeAllStates() {
        val offline =
            MonitoredServer(
                LanServerConfig(displayName = "共享", protocol = LanProtocol.SMB, host = "fixture.invalid", shareOrBasePath = "media"),
                ProbeResult.Offline("无法连接"),
            )
        val requests = mutableListOf<HomeIntent>()

        fun assertRequest(expected: HomeIntent) {
            compose.runOnIdle {
                assertEquals(listOf(expected), requests)
                requests.clear()
            }
        }

        var media by mutableStateOf(MediaPermissionState.ALL_FILES)
        var supportsSpecialAllFiles by mutableStateOf(true)
        var canRequestDialog by mutableStateOf(true)
        var hasRequested by mutableStateOf(false)
        var showRationale by mutableStateOf(false)
        var lan by mutableStateOf(LanPermissionState.GRANTED)
        compose.setContent {
            HomeScreen(
                state =
                    HomeState(
                        permission = media,
                        supportsSpecialAllFilesAccess = supportsSpecialAllFiles,
                        canRequestDialog = canRequestDialog,
                        hasRequestedPermission = hasRequested,
                        showAllFilesRationaleDialog = showRationale,
                        loading = false,
                    ),
                onIntent = { requests.add(it) },
                onRefresh = {},
                hasServers = true,
                serverItems = { expanded, toggle ->
                    lanServerItems(ServersState(lan, listOf(offline)), expanded, toggle) {}
                },
            )
        }
        compose.onNode(state("已折叠，包含 1 台离线服务器")).performClick()
        compose.onNode(state("已展开，包含 1 台离线服务器")).assertExists()
        audit("首页服务器")
        compose.runOnIdle {
            media = MediaPermissionState.ALL_MEDIA
        }
        compose.onNode(state("当前仅具有媒体库访问权限，开启所有文件访问权限可自动读取同目录字幕。")).assertExists()
        compose.onNodeWithText("授予所有文件访问权限").performClick()
        assertRequest(HomeIntent.RequestAllFilesAccess(fallbackToMediaOnReturn = false))
        audit("仅所有媒体授权")
        compose.runOnIdle {
            media = MediaPermissionState.PARTIAL_MEDIA
        }
        compose.onNode(state("仅显示已授权的部分视频，且无法自动读取同目录字幕。")).assertExists()
        compose.onNodeWithText("授予所有文件访问权限").performClick()
        assertRequest(HomeIntent.RequestAllFilesAccess(fallbackToMediaOnReturn = false))
        compose.onNodeWithText("调整授权范围").performClick()
        assertRequest(HomeIntent.RequestMediaPermission)
        compose.onNodeWithText("打开系统应用设置").performClick()
        assertRequest(HomeIntent.OpenSystemSettings)
        compose.runOnIdle { lan = LanPermissionState.DENIED_OR_REVOKED }
        compose.onNode(state("局域网访问权限已拒绝或撤销")).assertExists()
        audit("部分授权")
        compose.runOnIdle {
            media = MediaPermissionState.DENIED
            supportsSpecialAllFiles = true
            canRequestDialog = true
            hasRequested = false
            lan = LanPermissionState.NOT_REQUESTED
        }
        compose.onNode(state("尚未获得文件或视频访问权限。仍可浏览手动授权的目录。")).assertExists()
        compose.onNodeWithText("授予所有文件访问权限").performClick()
        assertRequest(HomeIntent.RequestAllFilesAccess(fallbackToMediaOnReturn = true))
        compose.onNodeWithText("仅授权读取视频").performClick()
        assertRequest(HomeIntent.RequestMediaPermission)
        compose.onNode(state("尚未申请局域网访问权限")).assertExists()
        audit("高版本未授权")
        compose.runOnIdle {
            showRationale = true
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val inDialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText(context.getString(R.string.all_files_prompt_message)) and inDialog).assertIsDisplayed()
        audit("所有文件权限首次引导弹窗")
        compose.onNode(hasText(context.getString(R.string.grant_all_files_access)) and inDialog and hasClickAction()).performClick()
        assertRequest(HomeIntent.ConfirmAllFilesAccess)
        compose.runOnIdle {
            showRationale = false
            canRequestDialog = false
            hasRequested = true
        }
        compose.onNodeWithText("仅授权读取视频").assertDoesNotExist()
        compose.onNodeWithText("打开系统应用设置").performClick()
        assertRequest(HomeIntent.OpenSystemSettings)
        audit("高版本不可弹窗未授权")
        compose.runOnIdle {
            supportsSpecialAllFiles = false
            canRequestDialog = true
            hasRequested = false
        }
        compose.onNode(state("尚未获得所有文件访问权限。仍可浏览手动授权的目录。")).assertExists()
        compose.onNodeWithText("授权访问所有文件").performClick()
        assertRequest(HomeIntent.RequestMediaPermission)
        audit("Android10可弹窗未授权")
        compose.runOnIdle {
            canRequestDialog = false
            hasRequested = true
        }
        compose.onNodeWithText("授权访问所有文件").assertDoesNotExist()
        compose.onNodeWithText("打开系统应用设置").performClick()
        assertRequest(HomeIntent.OpenSystemSettings)
        audit("Android10不可弹窗未授权")
    }

    /** 在短列表与长列表场景下验证权限栏固定贴靠页面底边，且长列表滚动到底部时末项与悬浮按钮均避让该权限栏高度。 */
    @Test fun homePermissionBar_staysPinnedAtBottomAndListClearsItsHeightWhenScrolledToEnd() {
        val thirtyFolders =
            (1..30).map { index ->
                LocalFolderSummary(LocalFolderId("primary", "Folder$index"), "目录 $index", "$index 个视频")
            }
        var folders by mutableStateOf(thirtyFolders.take(1))
        compose.setContent {
            HomeScreen(
                state =
                    HomeState(
                        folders = folders,
                        permission = MediaPermissionState.PARTIAL_MEDIA,
                        loading = false,
                    ),
                onIntent = {},
                onRefresh = {},
            )
        }
        val rootBounds = compose.onRoot().getUnclippedBoundsInRoot()
        val barBounds = compose.onNode(state("仅显示已授权的部分视频，且无法自动读取同目录字幕。")).assertIsDisplayed().getUnclippedBoundsInRoot()
        val firstBounds = compose.onNodeWithText("目录 1").assertIsDisplayed().getUnclippedBoundsInRoot()
        val fabBounds = compose.onNodeWithContentDescription("添加服务器").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals("权限栏应固定贴齐底部边缘", rootBounds.bottom.value, barBounds.bottom.value, 1f)
        assertTrue("短列表中权限栏应位于底部而非紧接首行下方", barBounds.top > firstBounds.bottom)
        assertTrue("悬浮添加按钮应避让到底部权限栏上方", fabBounds.bottom <= barBounds.top)

        compose.runOnIdle { folders = thirtyFolders }
        compose.onNode(hasScrollAction()).performScrollToIndex(29)
        val lastBounds = compose.onNodeWithText("目录 30").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("滚动到底部后末项应完整位于底部权限栏上方", lastBounds.bottom <= barBounds.top)
    }

    /** 依次显示本地和远程目录、目录授权、服务器管理与编辑、各设置页和展开的许可证，检查所有可操作节点都有可读名称。 */
    @Test fun foldersManagementSettingsAndLicensesHaveReadableActions() {
        var screen by mutableStateOf("local")
        compose.setContent {
            key(screen) {
                when (screen) {
                    "local" -> {
                        FolderScreen(FolderState(screen, listOf(BrowserEntry("movie", "影片", PlayerRoute("fixture"))))) {}
                    }

                    "lan" -> {
                        val remoteNode =
                            LanRemoteNode("movie.mkv", "影片.mkv", directory = false, sizeBytes = 1_024L, lastModifiedEpochMs = 0L)
                        LanFolderGrid(
                            state =
                                LanDirectoryState(
                                    folder = FolderState("共享目录", listOf(BrowserEntry("movie", "影片.mkv", PlayerRoute("fixture")))),
                                    files = mapOf("movie" to remoteNode),
                                ),
                            listState = rememberLazyListState(),
                            thumbnail = { _, _ -> null },
                            onIntent = {},
                        )
                    }

                    "directories" -> {
                        LocalDirectoriesManageScreen(DirectoryState(listOf(AuthorizedDirectory("tree", "电影", "Movies", 0)))) {}
                    }

                    "edit" -> {
                        ServerEditor(
                            LanServerConfig(
                                displayName = "共享",
                                protocol = LanProtocol.SMB,
                                host = "fixture.invalid",
                                shareOrBasePath = "media",
                            ),
                            login = false,
                            existing = false,
                            busy = false,
                            error = null,
                        ) {
                        }
                    }

                    "servers" -> {
                        val monitoredServer =
                            MonitoredServer(
                                LanServerConfig(
                                    displayName = "共享",
                                    protocol = LanProtocol.SMB,
                                    host = "fixture.invalid",
                                    shareOrBasePath = "media",
                                ),
                                ProbeResult.Online(AuthStatus.AUTHENTICATED),
                            )
                        LanServersManageScreen(ServersState(LanPermissionState.GRANTED, listOf(monitoredServer)), {}, {})
                    }

                    "playlists" -> {
                        PlaylistsScreen(
                            PlaylistsState(
                                playlists = listOf(PlaylistSummary(1L, "示例列表", 0L)),
                                selectedId = 1L,
                                items =
                                    listOf(
                                        PlaylistItem(1L, 1L, 0, MediaSource.LanVideo("srv", "a.mkv", "a.mkv", ContentSignature(0, 0))),
                                    ),
                            ),
                            {},
                            {},
                        )
                    }

                    "licenses" -> {
                        OpenSourceLicensesScreen {}
                    }

                    "settings" -> {
                        SettingsScreen(SettingsState(settings = AppSettings()), null, {}, {}, {}, {})
                    }

                    else -> {
                        SettingsScreen(SettingsState(settings = AppSettings()), screen, {}, {}, {}, {})
                    }
                }
            }
        }
        for (page in listOf("local", "lan", "directories", "servers", "edit", "playlists", "settings") +
            SettingsCategory.entries.map { it.name } + "licenses") {
            compose.runOnIdle { screen = page }
            if (page == "licenses") {
                compose.waitUntil(5_000) { compose.onAllNodes(hasText("FFmpeg")).fetchSemanticsNodes().isNotEmpty() }
            }
            audit(page)
            auditListActions(page)
            if (page == "licenses") {
                val ffmpeg = hasText("FFmpeg")
                compose.onNode(hasScrollToNodeAction()).performScrollToNode(ffmpeg)
                compose.onNode(ffmpeg).performClick()
                audit("展开的许可")
            }
            if (page == "local") {
                compose.onNodeWithContentDescription("排序方式").performClick()
                audit("排序菜单")
                compose.onNodeWithText("名称").performClick()
            }
        }
    }

    /** 模拟播放暂停于首尾帧及锁定控制层，确认默认暂停不展开逐帧栏、启用逐帧后越界按钮不可用并说明原因，解锁入口能报告锁定状态。 */
    @Test fun playerControlsLockedStateAndBothFrameBoundariesAreAnnounced() {
        var control by mutableStateOf(ControlState())
        val playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, durationMs = 9_000, seekable = true)
        compose.setContent { PlayerScreen(PlayerUiState(playback = playback), control, true, {}, {}) {} }
        compose.onNode(state("已关闭") and hasContentDescription("逐帧查看")).assertExists()
        compose.onNodeWithContentDescription("上一帧").assertDoesNotExist()
        audit("播放器默认暂停", iconButtonsOnly = true)
        compose.runOnIdle { control = control.copy(frameStepEnabled = true) }
        compose.onNode(state("已开启") and hasContentDescription("逐帧查看")).assertExists()
        compose.onNode(state("已到达首帧") and hasContentDescription("上一帧")).assertIsNotEnabled()
        audit("播放器与首帧", iconButtonsOnly = true)
        compose.runOnIdle {
            control =
                control.copy(
                    frameStepEnabled = true,
                    frame =
                        FrameStepResult.Success(
                            9_000_000,
                            atFirstFrame = false,
                            atLastFrame = true,
                        ),
                )
        }
        compose.onNode(state("已到达尾帧") and hasContentDescription("下一帧")).assertIsNotEnabled()
        compose.runOnIdle { control = control.copy(locked = true) }
        assertEquals(
            2,
            compose
                .onAllNodes(state("控制层已锁定") and hasContentDescription("解锁控制层"))
                .fetchSemanticsNodes()
                .size,
        )
        audit("播放器已锁定", iconButtonsOnly = true)
    }

    /** 从顶栏及更多操作打开六个面板，检查读屏语义与开关状态。 */
    @Test fun everyPlayerPanelHasReadableControlsAndSwitchState() {
        val playback =
            PlaybackSessionState(
                status = PlaybackStatus.PLAYING,
                audioTracks = listOf(EngineTrack("audio", "中文", true)),
                seekable = true,
                durationMs = 12_000,
            )
        var active by mutableStateOf(0)
        compose.setContent {
            key(active) {
                PlayerScreen(
                    PlayerUiState(playback = playback),
                    ControlState(equalizer = EqualizerCurve()),
                    true,
                    {},
                    {},
                ) {}
            }
        }
        val panels = listOf("音轨与字幕", "画面、亮度与音量", "定位与同步", "均衡器", "播放列表", "媒体信息")
        var auditedMorePanel = false
        panels.forEachIndexed { index, panel ->
            compose.runOnIdle { active = index }
            if (panel == "音轨与字幕") {
                compose.onNodeWithContentDescription(panel).performClick()
            } else {
                compose.onNodeWithContentDescription("更多操作").performClick()
                if (!auditedMorePanel) {
                    compose.onNode(state("已关闭") and hasText("单片循环")).assertExists()
                    audit("更多操作", iconButtonsOnly = true)
                    auditedMorePanel = true
                }
                compose.onNode(hasClickAction() and hasText(panel)).performScrollTo().performClick()
            }
            val sheetMatcher = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, panel)
            compose.onNode(sheetMatcher).assertExists()
            if (panel == "均衡器") compose.onNode(state("已开启") and hasText(panel)).assertExists()
            audit(panel, iconButtonsOnly = true)
        }
    }
}
