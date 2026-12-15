package com.unscientificjszhai.justplayer.ui.lan

import android.content.Context
import android.os.Build
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.security.CredentialStore
import com.unscientificjszhai.justplayer.data.lan.LanClientRegistry
import com.unscientificjszhai.justplayer.data.lan.SavedLanServers
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.domain.model.AuthStatus
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LanServerMonitor
import com.unscientificjszhai.justplayer.domain.repository.LanThumbnailRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** 验证共享目录在加载、服务器探测离线和重试时的表现。 */
class LanFolderConnectionTest {
    @get:Rule
    val compose = createComposeRule()

    /**
     * 只有当前服务器离线才居中显示失败，重试后重新加载目录。首读的前半秒只显示加载提示，继续等待才显示指示器；
     * 点击重试和下拉刷新立即显示指示器，直到目录读取和服务器探测都结束才收起。
     */
    @Test fun currentServerOffline_centersFailureAndRetryReloadsDirectory() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (Build.VERSION.SDK_INT >= 37) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                context.packageName,
                LanPermissionManager.PERMISSION,
            )
        }
        val permissions = LanPermissionManager(context)
        val server = LanServerConfig(displayName = "共享", protocol = LanProtocol.FTP, host = "example.lan", shareOrBasePath = "")
        val other = server.copy(serverId = "other", host = "other.lan")
        val online = ProbeResult.Online(AuthStatus.AUTHENTICATED)
        val offline = ProbeResult.Offline("网络不可达")
        val probeResults = MutableStateFlow(listOf(MonitoredServer(server, online), MonitoredServer(other, online)))
        val retried = mutableListOf<String>()
        val monitor =
            object : LanServerMonitor {
                override val servers = probeResults

                override fun refresh() = Unit

                override fun refreshServer(serverId: String) {
                    retried += serverId
                    probeResults.value = listOf(MonitoredServer(server, null), MonitoredServer(other, offline))
                }
            }
        val firstListing = CompletableDeferred<List<LanRemoteNode>>()
        val retryListing = CompletableDeferred<List<LanRemoteNode>>()
        val refreshedListing = CompletableDeferred<List<LanRemoteNode>>()
        val listings = ArrayDeque(listOf(firstListing, retryListing, refreshedListing))
        val browser =
            object : LanFileBrowserRepository {
                override suspend fun list(
                    serverId: String,
                    relativePath: String,
                ): List<LanRemoteNode> = listings.removeFirst().await()

                override suspend fun open(
                    serverId: String,
                    file: LanRemoteNode,
                ) = error("本测试仅浏览目录")
            }
        val thumbnails =
            object : LanThumbnailRepository {
                override suspend fun load(
                    serverId: String,
                    file: LanRemoteNode,
                    visible: Boolean,
                ) = null
            }
        val database = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
        val repository =
            SavedLanServers(database.lanServers(), CredentialStore(context), LanClientRegistry(emptyMap()), permissions, Dispatchers.IO)
        val serversModel = LanServersViewModel(monitor, repository, permissions)
        val folderModel =
            LanFolderViewModel(
                SavedStateHandle(mapOf("serverId" to server.serverId, "remotePath" to "Movies", "title" to "影片")),
                browser,
                permissions,
                thumbnails,
            )
        val failure = compose.onNodeWithText("无法连接服务器，请检查网络、地址和共享路径后重试。")
        val retry = compose.onNodeWithText("重试连接")
        val indicator = compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
        try {
            compose.mainClock.autoAdvance = false
            compose.setContent { LanFolderDestination({}, {}, folderModel, serversModel) }
            compose.mainClock.advanceTimeBy(448)
            compose.onNodeWithText("正在读取共享目录…").assertIsDisplayed()
            indicator.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(128)
            indicator.assertIsDisplayed()
            compose.mainClock.autoAdvance = true

            compose.runOnIdle {
                probeResults.value = listOf(MonitoredServer(server, online), MonitoredServer(other, offline))
                firstListing.complete(listOf(LanRemoteNode("Movies/old.mp4", "old.mp4", false, 1, 0)))
            }
            compose.onNodeWithText("old.mp4").assertIsDisplayed()
            indicator.assertDoesNotExist()
            failure.assertDoesNotExist()

            compose.runOnIdle {
                probeResults.value = listOf(MonitoredServer(server, offline), MonitoredServer(other, offline))
            }
            compose.onNodeWithText("old.mp4").assertDoesNotExist()
            failure.assertIsDisplayed()
            retry.assertIsDisplayed()
            val area = compose.onNodeWithTag("lan-folder-error-area").fetchSemanticsNode().boundsInRoot
            val message = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInRoot
            assertEquals(area.center.x, message.center.x, 1f)
            assertEquals(area.center.y, message.center.y, 1f)
            indicator.assertDoesNotExist()

            retry.performClick()
            failure.assertIsDisplayed()
            indicator.assertIsDisplayed()
            compose.onNodeWithText("old.mp4").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(listOf(server.serverId), retried)
                retryListing.complete(listOf(LanRemoteNode("Movies/new.mp4", "new.mp4", false, 1, 0)))
            }
            failure.assertIsDisplayed()
            indicator.assertIsDisplayed()
            compose.runOnIdle { probeResults.value = listOf(MonitoredServer(server, online), MonitoredServer(other, offline)) }
            compose.onNodeWithText("new.mp4").assertIsDisplayed()
            failure.assertDoesNotExist()
            indicator.assertDoesNotExist()

            compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
            compose.onNodeWithText("new.mp4").assertIsDisplayed()
            indicator.assertIsDisplayed()
            compose.runOnIdle { refreshedListing.complete(emptyList()) }
            compose.onNodeWithText("目录为空").assertIsDisplayed()
            indicator.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
            folderModel.viewModelScope.cancel()
            serversModel.viewModelScope.cancel()
            database.close()
        }
    }
}
