package com.unscientificjszhai.justplayer.ui.lan

import android.content.Context
import android.os.Build
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.core.security.CredentialStore
import com.unscientificjszhai.justplayer.data.lan.AuthenticationRequired
import com.unscientificjszhai.justplayer.data.lan.LanClientRegistry
import com.unscientificjszhai.justplayer.data.lan.LanProtocolClient
import com.unscientificjszhai.justplayer.data.lan.MonitoredServer
import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.data.lan.RemoteFiles
import com.unscientificjszhai.justplayer.data.lan.SavedLanServers
import com.unscientificjszhai.justplayer.data.lan.ServerStatusMonitor
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.repository.LanThumbnailRepository
import com.unscientificjszhai.justplayer.ui.home.HomeScreen
import com.unscientificjszhai.justplayer.ui.home.HomeState
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.LanFolderRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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

    /** 首页在无局域网权限时点击添加按钮先请求授权；已保存服务器遇撤权时在顶部服务器行提示权限并支持长按编辑。 */
    @Test fun homeLanSection_promptsPermissionOnRevokedServersAndRequestsOnAdd() {
        val server = LanServerConfig(displayName = "卧室 NAS", protocol = LanProtocol.SMB, host = "nas.local", shareOrBasePath = "video")
        val intents = mutableListOf<ServersIntent>()
        compose.setContent {
            HomeScreen(
                state = HomeState(permission = MediaPermissionState.ALL_FILES, loading = false),
                onIntent = {},
                refreshing = false,
                onRefresh = {},
                onAddServer = { intents.add(ServersIntent.RequestAdd) },
                hasServers = true,
                serverItems = { expanded, toggle ->
                    lanServerItems(
                        ServersState(LanPermissionState.DENIED_OR_REVOKED, listOf(MonitoredServer(server, null))),
                        expanded,
                        toggle,
                        intents::add,
                    )
                },
            )
        }
        compose.onNodeWithText("卧室 NAS").assertIsDisplayed()
        compose.onNodeWithText("需要局域网访问权限 · 点击授权").assertIsDisplayed()
        compose.onNodeWithContentDescription("添加服务器").performClick()
        compose.onNodeWithText("卧室 NAS").performClick()
        compose.onNodeWithText("卧室 NAS").performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(
                listOf(
                    ServersIntent.RequestAdd,
                    ServersIntent.Authorize,
                    ServersIntent.Edit(server),
                ),
                intents,
            )
        }
    }

    /** 仅粘贴 SMB 地址后访客被拒，表单保留地址并显示登录项；登录一次即进入服务器根并可访问两个共享。 */
    @Test fun addSmbFromAddress_guestRejectionKeepsDraftAndOneLoginOpensBothShares() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (Build.VERSION.SDK_INT >= 37) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                context.packageName,
                LanPermissionManager.PERMISSION,
            )
        }
        val database = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
        val serverAddress = "smb://fixture.lan"
        val password = "fixture-password"
        val shares = listOf("媒体库", "下载")
        val protocolClient =
            object : LanProtocolClient {
                override fun list(
                    server: LanServerConfig,
                    credentials: LanCredentials?,
                    relativePath: String,
                ): List<LanRemoteNode> {
                    if (credentials?.username != "reader" || credentials.password != password) throw AuthenticationRequired()
                    return if (relativePath.isEmpty()) {
                        shares.map { LanRemoteNode(it, it, true, 0L, 0L) }
                    } else {
                        listOf(LanRemoteNode("$relativePath/video.mp4", "video.mp4", false, 4096L, 0L))
                    }
                }

                override fun open(
                    server: LanServerConfig,
                    credentials: LanCredentials?,
                    file: LanRemoteNode,
                ): RandomAccessRemoteStream = error("本测试只浏览共享目录")
            }
        val permissions = LanPermissionManager(context)
        val registry = LanClientRegistry(mapOf(LanProtocol.SMB to protocolClient))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val vault = CredentialStore(context)
        val saved = SavedLanServers(database.lanServers(), vault, registry, permissions, Dispatchers.IO)
        val monitor = ServerStatusMonitor(context, saved, registry, permissions, Dispatchers.IO, scope)
        val model = LanServersViewModel(monitor, saved, permissions)
        var folder by mutableStateOf<LanFolderRoute?>(null)
        try {
            compose.setContent {
                LanServersHost(onOpen = { folder = it as? LanFolderRoute }, model = model) { _, dispatch ->
                    TextButton({ dispatch(ServersIntent.RequestAdd) }) { Text("添加服务器") }
                }
            }

            compose.onNodeWithText("添加服务器").performClick()
            compose.onNodeWithText("服务器地址").performTextReplacement(serverAddress)
            compose.onNodeWithText("用户名").assertDoesNotExist()
            compose.onNodeWithText("连接并添加").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("用户名")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(serverAddress).assertIsDisplayed()
            assertEquals(emptyList<LanServerConfig>(), runBlocking { saved.servers.first() })

            compose.onNodeWithText("用户名").performScrollTo().performTextReplacement("reader")
            compose.onNodeWithText("密码").performScrollTo().performTextReplacement(password)
            compose
                .onNode(hasClickAction() and hasText("在此设备上保存已验证的密码"))
                .performScrollTo()
                .performClick()
            compose.onNodeWithText("连接并添加").performClick()
            compose.waitUntil(5_000) { folder != null }

            val route = compose.runOnIdle { requireNotNull(folder) }
            val files = RemoteFiles(saved, registry, permissions, Dispatchers.IO)
            val config = runBlocking { saved.servers.first().single() }
            assertEquals(config.serverId, route.serverId)
            assertEquals(false, config.savePasswordEnabled)
            assertEquals("fixture.lan", route.title)
            assertEquals("", route.remotePath)
            assertEquals(shares, runBlocking { files.list(route.serverId, "").map { it.name } })
            shares.forEach { share ->
                assertEquals("$share/video.mp4", runBlocking { files.list(route.serverId, share).single().relativePath })
            }
        } finally {
            model.viewModelScope.cancel()
            scope.cancel()
            runBlocking { saved.servers.first().forEach { vault.delete(it.serverId) } }
            database.close()
        }
    }

    /** 在真实端到端界面链路中拒绝错误密码、保存正确密码打开目录，重建仓库和界面模拟冷重启后无需重新登录即可直接浏览目录。 */
    @Test fun authenticatedServer_persistsVerifiedPasswordAndReopensDirectoryAfterRestart() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (Build.VERSION.SDK_INT >= 37) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                context.packageName,
                LanPermissionManager.PERMISSION,
            )
        }
        val database = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
        val vault = CredentialStore(context)
        val validPassword = "verified-secret"
        val protocolClient =
            object : LanProtocolClient {
                override fun list(
                    server: LanServerConfig,
                    credentials: LanCredentials?,
                    relativePath: String,
                ): List<LanRemoteNode> {
                    if (credentials?.username != "reader" || credentials.password != validPassword) {
                        throw AuthenticationRequired()
                    }
                    return listOf(LanRemoteNode("movie.mp4", "movie.mp4", false, 4096L, 1_700_000_000_000L))
                }

                override fun open(
                    server: LanServerConfig,
                    credentials: LanCredentials?,
                    file: LanRemoteNode,
                ): RandomAccessRemoteStream = error("本测试仅验证登录持久化与目录枚举")
            }
        val permissions = LanPermissionManager(context)
        val registry = LanClientRegistry(mapOf(LanProtocol.WEBDAV_HTTP to protocolClient))
        val serverConfig =
            LanServerConfig(
                displayName = "认证测试共享",
                protocol = LanProtocol.WEBDAV_HTTP,
                host = "fixture.lan",
                port = 8080,
                shareOrBasePath = "dav",
                anonymousAccess = false,
                username = "reader",
                savePasswordEnabled = true,
            )
        val thumbnails =
            object : LanThumbnailRepository {
                override suspend fun load(
                    serverId: String,
                    file: LanRemoteNode,
                    visible: Boolean,
                ) = null
            }

        val scopeOne = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val scopeTwo = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val savedOne = SavedLanServers(database.lanServers(), vault, registry, permissions, Dispatchers.IO)
            runBlocking { savedOne.save(serverConfig) }
            val monitorOne = ServerStatusMonitor(context, savedOne, registry, permissions, Dispatchers.IO, scopeOne)

            var sessionGeneration by mutableStateOf(1)
            var currentFolder by mutableStateOf<LanFolderRoute?>(null)

            compose.setContent {
                if (sessionGeneration == 1) {
                    val serversModel = remember { LanServersViewModel(monitorOne, savedOne, permissions) }
                    val route = currentFolder
                    if (route == null) {
                        LanServersHost(
                            onOpen = { dest: AppDestination ->
                                if (dest is LanFolderRoute) currentFolder = dest
                            },
                            model = serversModel,
                        ) { state, dispatch ->
                            LanServersSection(state, dispatch)
                        }
                    } else {
                        val folderModel =
                            remember(route) {
                                LanFolderViewModel(
                                    SavedStateHandle(
                                        mapOf(
                                            "serverId" to route.serverId,
                                            "remotePath" to route.remotePath,
                                            "title" to route.title,
                                        ),
                                    ),
                                    RemoteFiles(savedOne, registry, permissions, Dispatchers.IO),
                                    permissions,
                                    thumbnails,
                                )
                            }
                        LanFolderDestination(
                            onOpen = {},
                            onBack = { currentFolder = null },
                            model = folderModel,
                            serversModel = serversModel,
                        )
                    }
                } else {
                    val savedTwo =
                        remember {
                            SavedLanServers(database.lanServers(), CredentialStore(context), registry, permissions, Dispatchers.IO)
                        }
                    val monitorTwo =
                        remember {
                            ServerStatusMonitor(context, savedTwo, registry, permissions, Dispatchers.IO, scopeTwo)
                        }
                    val serversModelTwo = remember { LanServersViewModel(monitorTwo, savedTwo, permissions) }
                    val route = currentFolder
                    if (route == null) {
                        LanServersHost(
                            onOpen = { dest: AppDestination ->
                                if (dest is LanFolderRoute) currentFolder = dest
                            },
                            model = serversModelTwo,
                        ) { state, dispatch ->
                            LanServersSection(state, dispatch)
                        }
                    } else {
                        val folderModelTwo =
                            remember(route) {
                                LanFolderViewModel(
                                    SavedStateHandle(
                                        mapOf(
                                            "serverId" to route.serverId,
                                            "remotePath" to route.remotePath,
                                            "title" to route.title,
                                        ),
                                    ),
                                    RemoteFiles(savedTwo, registry, permissions, Dispatchers.IO),
                                    permissions,
                                    thumbnails,
                                )
                            }
                        LanFolderDestination(
                            onOpen = {},
                            onBack = { currentFolder = null },
                            model = folderModelTwo,
                            serversModel = serversModelTwo,
                        )
                    }
                }
            }

            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("在线 · 需要验证凭据")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("认证测试共享").performClick()
            compose.onNodeWithText("密码").performTextReplacement("wrong-secret")
            compose.onNode(hasClickAction() and hasText("登录服务器")).performClick()

            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("服务器未接受登录凭据，请检查用户名和密码。")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("密码").performTextReplacement(validPassword)
            compose.onNode(hasClickAction() and hasText("登录服务器")).performClick()

            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("movie.mp4")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("movie.mp4").assertIsDisplayed()

            compose.runOnIdle {
                currentFolder = null
                sessionGeneration = 2
            }

            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("在线 · 可访问")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("认证测试共享").performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText("movie.mp4")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("movie.mp4").assertIsDisplayed()
            compose.onNodeWithText("密码").assertDoesNotExist()
        } finally {
            scopeOne.cancel()
            scopeTwo.cancel()
            vault.delete(serverConfig.serverId)
            database.close()
        }
    }
}
