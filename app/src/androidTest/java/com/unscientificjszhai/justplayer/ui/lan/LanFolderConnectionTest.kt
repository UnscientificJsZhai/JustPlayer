package com.unscientificjszhai.justplayer.ui.lan

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.domain.model.AuthStatus
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.ui.browser.BrowserEntry
import com.unscientificjszhai.justplayer.ui.browser.FolderIntent
import com.unscientificjszhai.justplayer.ui.browser.FolderState
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态 [LanFolderContent] 上验证服务器离线、重试、认证恢复与局域网权限拒绝的界面行为。 */
@RunWith(AndroidJUnit4::class)
class LanFolderConnectionTest {
    @get:Rule
    val compose = createComposeRule()

    private val currentServer =
        LanServerConfig(
            serverId = "server-current",
            displayName = "共享",
            protocol = LanProtocol.FTP,
            host = "example.lan",
            shareOrBasePath = "",
        )
    private val otherServer =
        LanServerConfig(serverId = "server-other", displayName = "其他", protocol = LanProtocol.FTP, host = "other.lan", shareOrBasePath = "")
    private val online = ProbeResult.Online(AuthStatus.AUTHENTICATED)
    private val offline = ProbeResult.Offline("网络不可达")

    /** 当前服务器离线时，隐藏目录项并在错误区域居中展示连接失败提示与重试按钮。 */
    @Test
    fun lanFolderContent_currentServerOffline_showsCenteredFailureAndRetryButton() {
        val state = directoryWithEntry("old.mp4")
        val servers =
            ServersState(
                LanPermissionState.GRANTED,
                listOf(MonitoredServer(currentServer, offline)),
                offlineServerIds = setOf(currentServer.serverId),
            )
        compose.setContent {
            LanFolderContent(currentServer.serverId, state, servers, onBack = {}, onFolderIntent = {}, onServerIntent = {})
        }

        compose.onNodeWithText("old.mp4").assertDoesNotExist()
        compose.onNodeWithText("无法连接服务器，请检查网络、地址和共享路径后重试。").assertIsDisplayed()
        compose.onNodeWithText("重试连接").assertIsDisplayed()
        val area = compose.onNodeWithTag("lan-folder-error-area").fetchSemanticsNode().boundsInRoot
        val content = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInRoot
        assertEquals(area.center.x, content.center.x, 1f)
        assertEquals(area.center.y, content.center.y, 1f)
    }

    /** 仅其他无关服务器离线时，当前在线服务器仍正常展示目录条目。 */
    @Test
    fun lanFolderContent_otherServerOffline_keepsDirectoryEntriesVisible() {
        val state = directoryWithEntry("movie.mp4")
        val servers =
            ServersState(
                LanPermissionState.GRANTED,
                listOf(MonitoredServer(currentServer, online), MonitoredServer(otherServer, offline)),
                offlineServerIds = setOf(otherServer.serverId),
            )
        compose.setContent {
            LanFolderContent(currentServer.serverId, state, servers, onBack = {}, onFolderIntent = {}, onServerIntent = {})
        }

        compose.onNodeWithText("movie.mp4").assertIsDisplayed()
        compose.onNodeWithText("重试连接").assertDoesNotExist()
    }

    /** 当前服务器离线状态下点击“重试连接”，同时分发服务器重试与目录刷新意图。 */
    @Test
    fun lanFolderContent_clickRetryOnOfflineServer_dispatchesServerRetryAndFolderRefresh() {
        val folderIntents = mutableListOf<FolderIntent>()
        val serverIntents = mutableListOf<ServersIntent>()
        val state = directoryWithEntry("old.mp4")
        val servers =
            ServersState(
                LanPermissionState.GRANTED,
                listOf(MonitoredServer(currentServer, offline)),
                offlineServerIds = setOf(currentServer.serverId),
            )
        compose.setContent {
            LanFolderContent(
                serverId = currentServer.serverId,
                state = state,
                servers = servers,
                onBack = {},
                onFolderIntent = folderIntents::add,
                onServerIntent = serverIntents::add,
            )
        }

        compose.onNodeWithText("重试连接").performClick()

        compose.runOnIdle {
            assertEquals(listOf(ServersIntent.Retry(currentServer.serverId)), serverIntents)
            assertEquals(listOf(FolderIntent.Refresh), folderIntents)
        }
    }

    /** 目录处于认证失败状态时展示“登录服务器”按钮，点击后分发带当前远程路径的认证意图。 */
    @Test
    fun lanFolderContent_loginFailedState_showsLoginServerButton() {
        val serverIntents = mutableListOf<ServersIntent>()
        val state = LanDirectoryState(folder = FolderState("影片"), error = R.string.lan_login_failed)
        val servers = ServersState(LanPermissionState.GRANTED, listOf(MonitoredServer(currentServer, online)))
        compose.setContent {
            LanFolderContent(
                serverId = currentServer.serverId,
                state = state,
                servers = servers,
                onBack = {},
                onFolderIntent = {},
                onServerIntent = serverIntents::add,
                remotePath = "Movies",
            )
        }

        compose.onNodeWithText("登录服务器").assertIsDisplayed().performClick()

        compose.runOnIdle {
            assertEquals(listOf(ServersIntent.Authenticate(currentServer, LanLoginTarget("Movies"))), serverIntents)
        }
    }

    /** 局域网权限被拒绝或撤销时展示授权与系统设置按钮，点击后分别分发对应服务器意图。 */
    @Test
    fun lanFolderContent_deniedLanPermission_showsAuthorizeAndSystemSettingsButtons() {
        val serverIntents = mutableListOf<ServersIntent>()
        val state = directoryWithEntry("movie.mp4")
        val servers = ServersState(LanPermissionState.DENIED_OR_REVOKED, listOf(MonitoredServer(currentServer, null)))
        compose.setContent {
            LanFolderContent(
                serverId = currentServer.serverId,
                state = state,
                servers = servers,
                onBack = {},
                onFolderIntent = {},
                onServerIntent = serverIntents::add,
            )
        }

        compose.onNodeWithText("授权访问局域网").assertIsDisplayed().performClick()
        compose.onNodeWithText("打开系统应用设置").assertIsDisplayed().performClick()

        compose.runOnIdle {
            assertEquals(listOf(ServersIntent.Authorize, ServersIntent.OpenSettings), serverIntents)
        }
    }

    private fun directoryWithEntry(fileName: String): LanDirectoryState {
        val node = LanRemoteNode("Movies/$fileName", fileName, directory = false, sizeBytes = 100L, lastModifiedEpochMs = 0L)
        return LanDirectoryState(
            folder = FolderState("影片", listOf(BrowserEntry(node.relativePath, fileName, PlayerRoute(node.relativePath)))),
            files = mapOf(node.relativePath to node),
        )
    }
}
