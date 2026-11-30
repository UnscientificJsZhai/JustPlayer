package com.unscientificjszhai.justplayer.ui.lan

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.data.lan.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** 验证局域网服务器管理界面的权限说明和恢复入口。 */
class LanManagementPermissionTest {
    @get:Rule
    val compose = createComposeRule()

    /** 已保存服务器遇到系统撤权时，打开管理页会显示受限状态，授权与系统设置按钮均可操作。 */
    @Test fun deniedPermissionProvidesActionsInsteadOfPendingProbe() {
        val server = LanServerConfig(displayName = "共享", protocol = LanProtocol.FTP, host = "example.lan", shareOrBasePath = "")
        val intents = mutableListOf<ServersIntent>()
        compose.setContent {
            LanServersManageScreen(
                ServersState(LanPermissionState.DENIED_OR_REVOKED, listOf(MonitoredServer(server, null))),
                { intents.add(it) },
                {},
            )
        }
        compose.onNodeWithText("正在检测连接…").assertDoesNotExist()
        compose.onNodeWithText("局域网访问权限已拒绝或撤销").assertExists()
        compose.onNodeWithText("授权访问局域网").performClick()
        compose.onNodeWithText("打开系统应用设置").performClick()
        compose.runOnIdle { assertEquals(listOf(ServersIntent.Authorize, ServersIntent.OpenSettings), intents) }
    }
}
