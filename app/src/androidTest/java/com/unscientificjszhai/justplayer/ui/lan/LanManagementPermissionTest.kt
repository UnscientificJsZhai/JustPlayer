package com.unscientificjszhai.justplayer.ui.lan

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.AuthStatus
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.ui.home.HomeScreen
import com.unscientificjszhai.justplayer.ui.home.HomeState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态局域网管理页与首页服务器分组上验证权限被拒绝或撤销时的提示与意图分发。 */
@RunWith(AndroidJUnit4::class)
class LanManagementPermissionTest {
    @get:Rule
    val compose = createComposeRule()

    private val sampleServer =
        LanServerConfig(displayName = "卧室 NAS", protocol = LanProtocol.SMB, host = "nas.local", shareOrBasePath = "video")

    /** 局域网权限被拒时，服务器管理页不显示探测中提示，并可在点击授权按钮时分发 `Authorize`。 */
    @Test
    fun lanServersManageScreen_deniedPermission_hidesPendingProbeAndDispatchesAuthorize() {
        val intents = mutableListOf<ServersIntent>()
        val state = ServersState(LanPermissionState.DENIED_OR_REVOKED, listOf(MonitoredServer(sampleServer, null)))
        compose.setContent { LanServersManageScreen(state, intents::add, onBack = {}) }

        compose.onNodeWithText("正在检测连接…").assertDoesNotExist()
        compose.onNodeWithText("局域网访问权限已拒绝或撤销").assertIsDisplayed()
        compose.onNodeWithText("授权访问局域网").performClick()

        compose.runOnIdle { assertEquals(listOf(ServersIntent.Authorize), intents) }
    }

    /** 局域网权限被拒时，在服务器管理页点击系统应用设置按钮分发 `OpenSettings`。 */
    @Test
    fun lanServersManageScreen_deniedPermission_clickSettingsDispatchesOpenSettings() {
        val intents = mutableListOf<ServersIntent>()
        val state = ServersState(LanPermissionState.DENIED_OR_REVOKED, listOf(MonitoredServer(sampleServer, null)))
        compose.setContent { LanServersManageScreen(state, intents::add, onBack = {}) }

        compose.onNodeWithText("打开系统应用设置").performClick()

        compose.runOnIdle { assertEquals(listOf(ServersIntent.OpenSettings), intents) }
    }

    /** 同时保存公网和局域网服务器时，缺少局域网权限不影响公网浏览。 */
    @Test
    fun homeLanSection_mixedServers_onlyLocalRowRequestsPermission() {
        val intents = mutableListOf<ServersIntent>()
        val publicServer =
            MonitoredServer(
                sampleServer.copy(serverId = "public", displayName = "远程服务器", host = "files.example.com"),
                ProbeResult.Online(AuthStatus.AUTHENTICATED),
            )
        val state = ServersState(LanPermissionState.NOT_REQUESTED, listOf(MonitoredServer(sampleServer, null), publicServer))
        compose.setContent {
            LazyColumn { lanServerItems(state, false, {}, intents::add) }
        }

        compose.onNodeWithText("远程服务器", useUnmergedTree = true).performTouchInput { click() }
        compose.onNodeWithText("卧室 NAS", useUnmergedTree = true).performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(ServersIntent.Browse(publicServer), ServersIntent.Authorize), intents) }
    }

    /** 首页局域网服务器遇撤权时，展示权限提示，点击服务器标题分发 `Authorize`。 */
    @Test
    fun homeLanSection_revokedPermission_clickServerTitleDispatchesAuthorize() {
        val intents = mutableListOf<ServersIntent>()
        compose.setContent { HomeWithRevokedServer(sampleServer, intents::add) }

        compose.onNodeWithText("需要局域网访问权限 · 点击授权").assertIsDisplayed()
        compose.onNodeWithText("卧室 NAS", useUnmergedTree = true).assertIsDisplayed().performTouchInput { click() }

        compose.runOnIdle { assertEquals(listOf(ServersIntent.Authorize), intents) }
    }

    /** 首页局域网服务器遇撤权时，长按服务器标题仍可分发 `Edit` 进入编辑。 */
    @Test
    fun homeLanSection_revokedPermission_longPressServerTitleDispatchesEdit() {
        val intents = mutableListOf<ServersIntent>()
        compose.setContent { HomeWithRevokedServer(sampleServer, intents::add) }

        compose.onNodeWithText("卧室 NAS", useUnmergedTree = true).assertIsDisplayed().performTouchInput { longClick() }

        compose.runOnIdle { assertEquals(listOf(ServersIntent.Edit(sampleServer)), intents) }
    }

    @androidx.compose.runtime.Composable
    private fun HomeWithRevokedServer(
        server: LanServerConfig,
        onIntent: (ServersIntent) -> Unit,
    ) {
        HomeScreen(
            state = HomeState(permission = MediaPermissionState.ALL_FILES, loading = false),
            onIntent = {},
            onRefresh = {},
            hasServers = true,
            serverItems = { expanded, toggle ->
                lanServerItems(
                    ServersState(LanPermissionState.DENIED_OR_REVOKED, listOf(MonitoredServer(server, null))),
                    expanded,
                    toggle,
                    onIntent,
                )
            },
        )
    }
}
