package com.unscientificjszhai.justplayer.ui.accessibility

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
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

    private fun state(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)

    /** 依次模拟全部、部分、可弹窗未授权及不可弹窗未授权的媒体/存储状态与不同局域网权限，检查首页底部提醒与顶部服务器权限提示。 */
    @Test fun homePermissionsAndOfflineFoldExposeAllStates() {
        val offline =
            MonitoredServer(
                LanServerConfig(displayName = "共享", protocol = LanProtocol.SMB, host = "fixture.invalid", shareOrBasePath = "media"),
                ProbeResult.Offline("无法连接"),
            )
        var request: HomeIntent? = null
        var media by mutableStateOf(MediaPermissionState.FULL)
        var legacyStorage by mutableStateOf(false)
        var canRequestDialog by mutableStateOf(true)
        var hasRequested by mutableStateOf(false)
        var lan by mutableStateOf(LanPermissionState.GRANTED)
        compose.setContent {
            HomeScreen(
                state =
                    HomeState(
                        permission = media,
                        usesLegacyStoragePermission = legacyStorage,
                        canRequestDialog = canRequestDialog,
                        hasRequestedPermission = hasRequested,
                        loading = false,
                    ),
                onIntent = { request = it },
                refreshing = false,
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
            media = MediaPermissionState.PARTIAL
        }
        compose.onNode(state("仅显示已授权的部分视频")).assertExists()
        compose.onNodeWithText("调整授权范围").performClick()
        compose.runOnIdle { assertEquals(HomeIntent.RequestPermission, request) }
        compose.onNodeWithText("打开系统应用设置").performClick()
        compose.runOnIdle { assertEquals(HomeIntent.OpenSystemSettings, request) }
        compose.runOnIdle { lan = LanPermissionState.DENIED_OR_REVOKED }
        compose.onNode(state("局域网访问权限已拒绝或撤销")).assertExists()
        audit("部分授权")
        compose.runOnIdle {
            media = MediaPermissionState.DENIED
            legacyStorage = false
            canRequestDialog = true
            hasRequested = false
            lan = LanPermissionState.NOT_REQUESTED
        }
        compose.onNode(state("尚未获得系统视频库访问权限。仍可浏览手动授权的目录。")).assertExists()
        compose.onNodeWithText("授权读取视频").performClick()
        compose.runOnIdle { assertEquals(HomeIntent.RequestPermission, request) }
        compose.onNode(state("尚未申请局域网访问权限")).assertExists()
        audit("高版本未授权")
        compose.runOnIdle {
            legacyStorage = true
            canRequestDialog = false
            hasRequested = true
        }
        compose.onNode(state("尚未获得存储空间访问权限。仍可浏览手动授权的目录。")).assertExists()
        compose.onNodeWithText("授权访问存储空间").assertDoesNotExist()
        compose.onNodeWithText("打开系统应用设置").performClick()
        compose.runOnIdle { assertEquals(HomeIntent.OpenSystemSettings, request) }
        audit("低版本不可弹窗未授权")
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
                        permission = MediaPermissionState.PARTIAL,
                        loading = false,
                    ),
                onIntent = {},
                refreshing = false,
                onRefresh = {},
            )
        }
        val rootBounds = compose.onRoot().getUnclippedBoundsInRoot()
        val barBounds = compose.onNode(state("仅显示已授权的部分视频")).assertIsDisplayed().getUnclippedBoundsInRoot()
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
                    "local", "lan" -> {
                        FolderScreen(FolderState(screen, listOf(BrowserEntry("movie", "影片", PlayerRoute("fixture"))))) {}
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
                        LanServersManageScreen(ServersState(LanPermissionState.GRANTED), {}, {})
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
                compose.waitUntil(5_000) { compose.onAllNodes(hasText("LibVLC for Android")).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("LibVLC for Android").performClick()
            }
            audit(page)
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
        compose.onNode(state("控制层已锁定") and hasContentDescription("解锁控制层")).assertExists()
        audit("播放器已锁定", iconButtonsOnly = true)
    }

    /** 逐一打开六个播放器面板，检查操作与开关的读屏语义、居中且不超过 640 dp 的面板宽度，以及亮度、速度和音轨延迟的记忆范围提示。 */
    @Test fun everyPlayerPanelHasReadableControlsAndSwitchState() {
        val playback =
            PlaybackSessionState(
                status = PlaybackStatus.PLAYING,
                audioTracks = listOf(EngineTrack("audio", "中文", true)),
                seekable = true,
                durationMs = 12_000,
            )
        var active by mutableStateOf(0)
        var settings by mutableStateOf(PlaybackSettings())
        compose.setContent {
            key(active) {
                PlayerScreen(
                    PlayerUiState(
                        playback = playback,
                        settings = AppSettings(playback = settings),
                    ),
                    ControlState(equalizer = EqualizerCurve()),
                    true,
                    {
                    },
                    {},
                ) {}
            }
        }
        val panels = listOf("音轨与字幕", "画面、亮度与音量", "速度、定位与延迟", "均衡器", "播放列表", "媒体信息")
        panels.forEachIndexed { index, panel ->
            compose.runOnIdle { active = index }
            compose.onNodeWithContentDescription("更多操作").performClick()
            compose.onNode(state("已关闭") and hasText("单片循环")).assertExists()
            audit("更多操作", iconButtonsOnly = true)
            val inSheet = hasScrollAction() and hasAnyDescendant(hasText("单片循环"))
            val panelButton = hasAnyAncestor(inSheet) and hasClickAction() and hasContentDescription(panel)
            compose.onNode(panelButton).performScrollTo().performClick()
            val sheet =
                compose
                    .onNode(
                        hasScrollAction() and
                            hasAnyDescendant(
                                hasText(
                                    if (panel ==
                                        "音轨与字幕"
                                    ) {
                                        "音轨"
                                    } else {
                                        panel
                                    },
                                ),
                            ),
                        useUnmergedTree = false,
                    ).fetchSemanticsNode()
                    .boundsInWindow
            val viewport =
                compose
                    .onAllNodes(isRoot())
                    .fetchSemanticsNodes()
                    .maxBy { it.boundsInWindow.width }
                    .boundsInWindow
            val width = minOf(viewport.width, with(compose.density) { 640.dp.toPx() })
            assertEquals("$panel 面板宽度", width, sheet.width, 1f)
            assertEquals("$panel 面板水平居中", viewport.center.x, sheet.center.x, 1f)
            if (panel == "均衡器") compose.onNode(state("已开启") and hasText(panel)).assertExists()
            audit(panel, iconButtonsOnly = true)
            val scope =
                when (panel) {
                    "画面、亮度与音量" -> "音量调节使用设备媒体音量。软件增益、画面比例和方向锁仅用于当前视频。"
                    "均衡器" -> "曲线应用于当前视频。保存的自定义预设可供其他视频使用。"
                    "播放列表" -> "列表和条目会保存，退出播放后仍可使用。"
                    "音轨与字幕" -> "音轨选择用于本次播放。手动选择或关闭的字幕会为此视频保存。"
                    else -> null
                }
            if (scope != null) compose.onNodeWithText(scope).assertExists()
            if (panel == "画面、亮度与音量") {
                compose.runOnIdle { settings = settings.copy(rememberBrightness = true) }
                compose.onNodeWithText("亮度会保存为下次播放的默认值").assertExists()
            }
            if (panel == "速度、定位与延迟") {
                compose.runOnIdle { settings = settings.copy(rememberPlaybackSpeedPerMedia = true) }
                compose.onNodeWithText("已为当前视频记忆播放速度").assertExists()
                compose.runOnIdle { settings = settings.copy(rememberAudioDelayPerMedia = true) }
                compose.onNodeWithText("已为当前视频记忆播放速度和音轨延迟").assertExists()
                compose.runOnIdle { settings = settings.copy(rememberPlaybackSpeedPerMedia = false) }
                compose.onNodeWithText("已为当前视频记忆音轨延迟").assertExists()
            }
        }
    }
}
