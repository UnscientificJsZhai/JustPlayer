package com.unscientificjszhai.justplayer.ui.lan

import android.content.Context
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** 验证共享目录在加载、服务器探测离线和重试时的表现。 */
class LanFolderConnectionTest {
    @get:Rule
    val compose = createComposeRule()

    /** 等待共享目录时显示远程加载提示，只有当前服务器离线才居中显示失败，重试后重新加载目录。 */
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
        var listings = 0
        val browser =
            object : LanFileBrowserRepository {
                override suspend fun list(
                    serverId: String,
                    relativePath: String,
                ): List<LanRemoteNode> = if (++listings == 1) firstListing.await() else retryListing.await()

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
                SavedStateHandle(mapOf("serverId" to server.serverId, "remotePath" to "", "title" to server.displayName)),
                browser,
                permissions,
                thumbnails,
            )
        val failure = compose.onNodeWithText("无法连接服务器，请检查网络、地址和共享路径后重试。")
        val retry = compose.onNodeWithText("重试连接")
        try {
            compose.setContent { LanFolderDestination({}, {}, folderModel, serversModel) }
            val loadingBounds = compose.onNodeWithText("正在读取共享目录…").assertIsDisplayed().getUnclippedBoundsInRoot()
            compose.onNodeWithText("正在读取本地视频…").assertDoesNotExist()

            compose.runOnIdle {
                probeResults.value = listOf(MonitoredServer(server, online), MonitoredServer(other, offline))
                firstListing.complete(listOf(LanRemoteNode("old.mp4", "old.mp4", false, 1, 0)))
            }
            compose.onNodeWithText("old.mp4").assertIsDisplayed()
            failure.assertDoesNotExist()

            compose.runOnIdle {
                probeResults.value = listOf(MonitoredServer(server, offline), MonitoredServer(other, offline))
            }
            compose.onNodeWithText("old.mp4").assertDoesNotExist()
            val rootBounds = compose.onRoot().getUnclippedBoundsInRoot()
            val failureBounds = failure.assertIsDisplayed().getUnclippedBoundsInRoot()
            val retryBounds = retry.assertIsDisplayed().getUnclippedBoundsInRoot()
            val centerX = (rootBounds.left + rootBounds.right) / 2
            assertEquals(centerX.value, ((failureBounds.left + failureBounds.right) / 2).value, 2f)
            assertEquals(centerX.value, ((retryBounds.left + retryBounds.right) / 2).value, 2f)
            val loadingCenterY = (loadingBounds.top + loadingBounds.bottom) / 2
            val failureGroupCenterY = (failureBounds.top + retryBounds.bottom) / 2
            assertEquals(loadingCenterY.value, failureGroupCenterY.value, 16f)
            assertTrue(retryBounds.top >= failureBounds.bottom)

            retry.performClick()
            failure.assertIsDisplayed()
            compose.onNodeWithText("old.mp4").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(listOf(server.serverId), retried)
                probeResults.value = listOf(MonitoredServer(server, online), MonitoredServer(other, offline))
                retryListing.complete(listOf(LanRemoteNode("new.mp4", "new.mp4", false, 1, 0)))
            }
            compose.onNodeWithText("new.mp4").assertIsDisplayed()
            failure.assertDoesNotExist()
        } finally {
            folderModel.viewModelScope.cancel()
            serversModel.viewModelScope.cancel()
            database.close()
        }
    }
}
