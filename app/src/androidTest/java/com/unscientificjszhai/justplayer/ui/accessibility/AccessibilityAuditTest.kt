package com.unscientificjszhai.justplayer.ui.accessibility

import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.AuthStatus
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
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
import com.unscientificjszhai.justplayer.ui.lan.LanDirectoryState
import com.unscientificjszhai.justplayer.ui.lan.LanFolderGrid
import com.unscientificjszhai.justplayer.ui.lan.LanServersManageScreen
import com.unscientificjszhai.justplayer.ui.lan.ServerEditor
import com.unscientificjszhai.justplayer.ui.lan.ServersState
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import com.unscientificjszhai.justplayer.ui.player.PlayerScreen
import com.unscientificjszhai.justplayer.ui.player.PlayerUiState
import com.unscientificjszhai.justplayer.ui.player.SubtitleSelectionSheet
import com.unscientificjszhai.justplayer.ui.player.controls.ControlState
import com.unscientificjszhai.justplayer.ui.player.controls.PlayerOptionsSheet
import com.unscientificjszhai.justplayer.ui.playlist.PlaylistsScreen
import com.unscientificjszhai.justplayer.ui.playlist.PlaylistsState
import com.unscientificjszhai.justplayer.ui.settings.DirectoryState
import com.unscientificjszhai.justplayer.ui.settings.LocalDirectoriesManageScreen
import com.unscientificjszhai.justplayer.ui.settings.SettingsScreen
import com.unscientificjszhai.justplayer.ui.settings.SettingsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 逐一挂载各无状态页面，检查可操作控件的无障碍名称、图标按钮语义及播放器边界状态播报。 */
@Suppress("TooManyFunctions")
@RunWith(AndroidJUnit4::class)
class AccessibilityAuditTest {
    @get:Rule
    val compose = createComposeRule()

    /** 本地目录页中所有可点击和可调进度节点均应提供可读文本或内容描述。 */
    @Test
    fun folderScreen_actionableNodes_allExposeReadableLabels() {
        val state = FolderState("本地目录", listOf(BrowserEntry("movie", "影片", PlayerRoute("fixture"))))
        compose.setContent { FolderScreen(state = state, onIntent = {}) }

        assertAllActionableNodesHaveReadableLabels("本地目录")
    }

    /** 局域网目录网格中所有可操作节点均应提供可读名称。 */
    @Test
    fun lanFolderGrid_actionableNodes_allExposeReadableLabels() {
        val remoteNode = LanRemoteNode("movie.mkv", "影片.mkv", directory = false, sizeBytes = 1_024L, lastModifiedEpochMs = 0L)
        val state =
            LanDirectoryState(
                folder = FolderState("共享目录", listOf(BrowserEntry("movie", "影片.mkv", PlayerRoute("fixture")))),
                files = mapOf("movie" to remoteNode),
            )
        compose.setContent { LanFolderGrid(state, rememberLazyListState(), { _, _ -> null }, {}) }

        assertAllActionableNodesHaveReadableLabels("局域网目录")
    }

    /** 本地目录授权管理页中所有可操作节点均应提供可读名称。 */
    @Test
    fun localDirectoriesManageScreen_actionableNodes_allExposeReadableLabels() {
        val state = DirectoryState(listOf(AuthorizedDirectory("tree", "电影", "Movies", 0L)))
        compose.setContent { LocalDirectoriesManageScreen(state = state, onIntent = {}) }

        assertAllActionableNodesHaveReadableLabels("授权目录管理")
    }

    /** 局域网服务器管理页中所有可操作节点均应提供可读名称。 */
    @Test
    fun lanServersManageScreen_actionableNodes_allExposeReadableLabels() {
        val server =
            MonitoredServer(
                LanServerConfig(displayName = "共享", protocol = LanProtocol.SMB, host = "fixture.invalid", shareOrBasePath = "media"),
                ProbeResult.Online(AuthStatus.AUTHENTICATED),
            )
        compose.setContent { LanServersManageScreen(ServersState(LanPermissionState.GRANTED, listOf(server)), {}, {}) }

        assertAllActionableNodesHaveReadableLabels("服务器管理")
    }

    /** 局域网服务器编辑表单中所有可操作节点均应提供可读名称。 */
    @Test
    fun serverEditor_actionableNodes_allExposeReadableLabels() {
        val config = LanServerConfig(displayName = "共享", protocol = LanProtocol.SMB, host = "fixture.invalid", shareOrBasePath = "media")
        compose.setContent { ServerEditor(config, login = false, existing = false, busy = false, error = null) {} }

        assertAllActionableNodesHaveReadableLabels("服务器编辑")
    }

    /** 播放列表管理页中所有可操作节点均应提供可读名称。 */
    @Test
    fun playlistsScreen_actionableNodes_allExposeReadableLabels() {
        val state =
            PlaylistsState(
                playlists = listOf(PlaylistSummary(1L, "示例列表", 0L)),
                selectedId = 1L,
                items = listOf(PlaylistItem(1L, 1L, 0, MediaSource.LanVideo("srv", "a.mkv", "a.mkv", ContentSignature(0L, 0L)))),
            )
        compose.setContent { PlaylistsScreen(state, {}, {}) }

        assertAllActionableNodesHaveReadableLabels("播放列表")
    }

    /** 全局设置页中所有可操作节点均应提供可读名称。 */
    @Test
    fun settingsScreen_actionableNodes_allExposeReadableLabels() {
        compose.setContent { SettingsScreen(SettingsState(settings = AppSettings()), null, {}, {}, {}, {}) }

        assertAllActionableNodesHaveReadableLabels("设置首页")
    }

    /** 默认暂停状态下应隐藏逐帧步进按钮，逐帧开关宣告已关闭，且全部图标按钮具备无障碍描述。 */
    @Test
    fun playerScreen_defaultPausedState_hidesFrameStepArrowsAndLabelsIconButtons() {
        val playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, durationMs = 9_000L, seekable = true)
        compose.setContent { PlayerScreen(PlayerUiState(playback = playback), ControlState(), true, {}, {}) {} }

        compose.onNode(stateDescription("已关闭") and hasContentDescription("逐帧查看")).assertExists()
        compose.onNodeWithContentDescription("上一帧").assertDoesNotExist()
        assertAllActionableNodesHaveReadableLabels("播放器默认暂停", iconButtonsOnly = true)
    }

    /** 启用逐帧查看且处于首帧时，上一帧按钮应禁用并播报已到达首帧状态。 */
    @Test
    fun playerScreen_frameStepAtFirstFrame_disablesPreviousArrowWithBoundaryDescription() {
        val playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, durationMs = 9_000L, seekable = true)
        val control = ControlState(frameStepEnabled = true)
        compose.setContent { PlayerScreen(PlayerUiState(playback = playback), control, true, {}, {}) {} }

        compose.onNode(stateDescription("已开启") and hasContentDescription("逐帧查看")).assertExists()
        compose.onNode(stateDescription("已到达首帧") and hasContentDescription("上一帧")).assertIsNotEnabled()
    }

    /** 启用逐帧查看且处于尾帧时，下一帧按钮应禁用并播报已到达尾帧状态。 */
    @Test
    fun playerScreen_frameStepAtLastFrame_disablesNextArrowWithBoundaryDescription() {
        val playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, durationMs = 9_000L, seekable = true)
        val control =
            ControlState(
                frameStepEnabled = true,
                frame = FrameStepResult.Success(9_000_000L, atFirstFrame = false, atLastFrame = true),
            )
        compose.setContent { PlayerScreen(PlayerUiState(playback = playback), control, true, {}, {}) {} }

        compose.onNode(stateDescription("已到达尾帧") and hasContentDescription("下一帧")).assertIsNotEnabled()
    }

    /** 播放器控制层锁定时应提供两个带锁定状态描述的解锁图标按钮。 */
    @Test
    fun playerScreen_lockedControls_exposesTwoLabeledUnlockButtons() {
        val playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, durationMs = 9_000L, seekable = true)
        compose.setContent { PlayerScreen(PlayerUiState(playback = playback), ControlState(locked = true), true, {}, {}) {} }

        val unlockNodes =
            compose.onAllNodes(stateDescription("控制层已锁定") and hasContentDescription("解锁控制层")).fetchSemanticsNodes()
        assertEquals(2, unlockNodes.size)
        assertAllActionableNodesHaveReadableLabels("播放器已锁定", iconButtonsOnly = true)
    }

    /** 播放器更多操作面板首页应暴露单片循环开关状态，且所有可操作项均可朗读。 */
    @Test
    fun playerOptionsSheet_rootMenu_exposesLoopStateAndReadableActions() {
        val playback =
            PlaybackSessionState(
                status = PlaybackStatus.PLAYING,
                audioTracks = listOf(EngineTrack("audio", "中文", true)),
                seekable = true,
                durationMs = 12_000L,
            )
        compose.setContent {
            PlayerOptionsSheet(
                state = PlayerUiState(playback = playback),
                control = ControlState(equalizer = EqualizerCurve()),
                dispatch = {},
                close = {},
                calibrate = {},
            )
        }

        compose.onNode(stateDescription("已关闭") and hasText("单片循环")).assertExists()
        assertAllActionableNodesHaveReadableLabels("更多操作", iconButtonsOnly = true)
    }

    /** 音轨与字幕选择面板中所有可操作项均应具备可读名称。 */
    @Test
    fun subtitleSelectionSheet_actionableNodes_allExposeReadableLabels() {
        val playback =
            PlaybackSessionState(
                status = PlaybackStatus.PLAYING,
                audioTracks = listOf(EngineTrack("audio/1", "中文", true)),
                subtitleTracks = listOf(EngineTrack("spu/1", "简体中文", true)),
            )
        compose.setContent { SubtitleSelectionSheet(PlayerUiState(playback = playback), {}, {}) }

        assertAllActionableNodesHaveReadableLabels("音轨与字幕")
    }

    private fun stateDescription(text: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)

    private fun assertAllActionableNodesHaveReadableLabels(
        screen: String,
        iconButtonsOnly: Boolean = false,
    ) {
        val action = hasClickAction() or SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)
        val nodes = compose.onAllNodes(action).fetchSemanticsNodes()
        assertTrue("$screen 缺少可操作节点", nodes.isNotEmpty())
        for (node in nodes) {
            val values = node.config
            val hasTextLabel = values.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.isNotBlank() }
            val hasDescription = values.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.isNotBlank() }
            assertTrue("$screen 存在未命名的可操作节点，id=${node.id} $values", hasTextLabel || hasDescription)
            if (iconButtonsOnly && values.getOrNull(SemanticsProperties.Role) == Role.Button) {
                assertTrue("$screen 图标按钮包含文字或缺少描述，id=${node.id} $values", !hasTextLabel && hasDescription)
            }
        }
    }
}
