package com.unscientificjszhai.justplayer.data.lan

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.security.CredentialStore
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.data.local.db.PlaylistRepositoryImpl
import com.unscientificjszhai.justplayer.data.playback.WatchProgressRepository
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanAccessIssue
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision
import com.unscientificjszhai.justplayer.player.engine.ExoFfmpegPlayerEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/** 验证服务器密码从登录验证、会话复用到持久化与删除的完整流程。 */
@RunWith(AndroidJUnit4::class)
class SavedLanServersLifecycleTest {
    /** 以服务器根添加时先验证访客权限；拒绝和取消均不留条目，一次认证后可打开多个共享。 */
    @Test
    fun addingAnSmbHostVerifiesGuestBeforePersistingAndReusesTheLoginAcrossShares() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            if (Build.VERSION.SDK_INT >= 37) {
                InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                    context.packageName,
                    LanPermissionManager.PERMISSION,
                )
            }
            val database = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
            val vault = CredentialStore(context)
            val permissions = LanPermissionManager(context)
            val client =
                object : LanProtocolClient {
                    override fun list(
                        server: LanServerConfig,
                        credentials: LanCredentials?,
                        relativePath: String,
                    ): List<LanRemoteNode> {
                        if (credentials?.password != "fixture") throw AuthenticationRequired()
                        return when (relativePath) {
                            "" -> listOf("媒体库", "BTDownload").map { LanRemoteNode(it, it, true, -1, 0) }
                            "媒体库", "BTDownload" -> listOf(LanRemoteNode("$relativePath/movie.mp4", "movie.mp4", false, 100, 0))
                            else -> error("未知共享")
                        }
                    }

                    override fun open(
                        server: LanServerConfig,
                        credentials: LanCredentials?,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream = error("此测试只验证目录")
                }
            val clients = LanClientRegistry(mapOf(LanProtocol.SMB to client))
            val servers = SavedLanServers(database.lanServers(), vault, clients, permissions, Dispatchers.IO)
            val config = LanServerConfig(displayName = "nas.local", host = "nas.local", protocol = LanProtocol.SMB, shareOrBasePath = "")
            var savedId: String? = null
            try {
                assertThrows(AuthenticationRequired::class.java) { runBlocking { servers.add(config, null) } }
                assertEquals(emptyList<LanServerConfig>(), servers.servers.first())
                val account = config.copy(anonymousAccess = false, username = "reader")
                assertThrows(CancellationException::class.java) {
                    runBlocking {
                        servers.add(account, "fixture") { throw CancellationException("用户在写入前取消") }
                    }
                }
                assertEquals(emptyList<LanServerConfig>(), servers.servers.first())
                val saved = servers.add(account, "fixture")
                savedId = saved.serverId
                assertEquals(listOf(saved), servers.servers.first())
                assertNull(vault.get(saved))
                val remote = RemoteFiles(servers, clients, permissions, Dispatchers.IO)
                assertEquals(listOf("媒体库", "BTDownload"), remote.list(saved.serverId, "").map { it.name })
                assertEquals(listOf("movie.mp4"), remote.list(saved.serverId, "媒体库").map { it.name })
                assertEquals(listOf("movie.mp4"), remote.list(saved.serverId, "BTDownload").map { it.name })
                assertNull(vault.get(saved))
            } finally {
                savedId?.let(vault::delete)
                database.close()
            }
        }

    /** 为服务器保存进度、列表条目与已验证凭据，修改显示名保持历史，再更换共享根，验证旧条目及进度不会指向新端点。 */
    @Test fun replacingAnEndpointSeparatesHistoryPlaylistAndCredentials() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            if (Build.VERSION.SDK_INT >= 37) {
                InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                    context.packageName,
                    LanPermissionManager.PERMISSION,
                )
            }
            val database = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
            val vault = CredentialStore(context)
            val client =
                object : LanProtocolClient {
                    override fun list(
                        server: LanServerConfig,
                        credentials: LanCredentials?,
                        relativePath: String,
                    ): List<LanRemoteNode> {
                        if (relativePath != "private" || credentials?.password != "fixture") throw AuthenticationRequired()
                        return emptyList()
                    }

                    override fun open(
                        server: LanServerConfig,
                        credentials: LanCredentials?,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream = error("该测试只验证目录凭据")
                }
            val repo =
                SavedLanServers(
                    database.lanServers(),
                    vault,
                    LanClientRegistry(mapOf(LanProtocol.FTP to client)),
                    LanPermissionManager(context),
                    Dispatchers.IO,
                )
            val original =
                LanServerConfig(
                    displayName = "旧名称",
                    host = "example.lan",
                    protocol = LanProtocol.FTP,
                    shareOrBasePath = "first",
                    username = "reader",
                    anonymousAccess = false,
                    savePasswordEnabled = true,
                )
            var changedId: String? = null
            try {
                repo.save(original)
                repo.save(original, "fixture", verificationPath = "private", requireExisting = true)
                val media = MediaSource.LanVideo(original.serverId, "video.mp4", "video.mp4", ContentSignature(128, 1000))
                val history = WatchProgressRepository(database)
                history.save(history.open(media, ResumePolicy.DIRECT_RESUME), 6_000, 12_000)
                val lists = PlaylistRepositoryImpl(database)
                val list = lists.createAndAdd("播放列表", media)

                val renamed = repo.save(original.copy(displayName = "新名称"), requireExisting = true)
                assertEquals(original.serverId, renamed.serverId)
                assertEquals("fixture", vault.get(renamed))
                assertEquals(ResumeDecision.AutoResume(6_000), history.open(media, ResumePolicy.DIRECT_RESUME).decision)

                val changed = repo.save(renamed.copy(shareOrBasePath = "second"), requireExisting = true)
                changedId = changed.serverId
                assertNotEquals(original.serverId, changed.serverId)
                assertEquals(listOf(changed), repo.servers.first())
                assertNull(vault.get(original))
                assertNull(repo.access(changed.serverId).second)
                assertThrows(IllegalArgumentException::class.java) { runBlocking { repo.access(original.serverId) } }
                assertThrows(IllegalArgumentException::class.java) { runBlocking { repo.save(renamed, requireExisting = true) } }
                assertEquals(
                    media,
                    lists
                        .items(list)
                        .first()
                        .single()
                        .source,
                )
                val newMedia = media.copy(serverId = changed.serverId)
                assertEquals(ResumeDecision.StartFromZero, history.open(newMedia, ResumePolicy.DIRECT_RESUME).decision)
            } finally {
                vault.delete(original.serverId)
                changedId?.let(vault::delete)
                database.close()
            }
        }

    /** WebDAV 目录允许匿名列举但视频 GET 要求登录，播放器返回具体文件，只有能读取该文件的密码会被保存。 */
    @Test fun protectedFileInPublicDirectoryVerifiesCredentialsOnItsOwnRangeRequest() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            if (Build.VERSION.SDK_INT >= 37) {
                InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                    context.packageName,
                    LanPermissionManager.PERMISSION,
                )
            }
            val xml = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/dav/nested/movie.mp4</D:href></D:response></D:multistatus>"""
            val valid = Credentials.basic("reader", "secret")
            MockWebServer().use { web ->
                web.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when {
                                request.method == "PROPFIND" && request.path == "/dav/nested/" -> {
                                    MockResponse().setResponseCode(207).setBody(xml)
                                }

                                request.method != "GET" || request.path != "/dav/nested/movie.mp4" || request.getHeader(
                                    "Range",
                                ) != "bytes=0-0" -> {
                                    MockResponse().setResponseCode(404)
                                }

                                request.getHeader("Authorization") != valid -> {
                                    MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", """Basic realm="file"""")
                                }

                                else -> {
                                    MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 0-0/100").setBody("v")
                                }
                            }
                    }
                web.start()
                val config =
                    LanServerConfig(
                        displayName = "DAV",
                        protocol = LanProtocol.WEBDAV_HTTP,
                        host = web.hostName,
                        port = web.port,
                        shareOrBasePath = "dav",
                    )
                val account = config.copy(anonymousAccess = false, username = "reader", savePasswordEnabled = true)
                val database = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
                val vault = CredentialStore(context)
                val clients = LanClientRegistry(mapOf(config.protocol to WebDavProtocolClient()))
                val permissions = LanPermissionManager(context)
                val servers = SavedLanServers(database.lanServers(), vault, clients, permissions, Dispatchers.IO)
                val files = RemoteFiles(servers, clients, permissions, Dispatchers.IO)
                val engine = ExoFfmpegPlayerEngine(context, Dispatchers.IO, files)
                try {
                    servers.save(config)
                    val file = files.list(config.serverId, "nested").single()
                    val source = MediaSource.LanVideo(config.serverId, file.relativePath, file.name, ContentSignature(100, 0))
                    withContext(Dispatchers.Main) { engine.open(source, AppSettings(), 0, false) }
                    val target = (engine.state.value.lanAccessIssue as LanAccessIssue.Login).target
                    assertEquals(LanLoginTarget("nested/movie.mp4", isFile = true), target)
                    assertThrows(AuthenticationRequired::class.java) {
                        runBlocking { servers.save(account, "wrong", target, requireExisting = true) }
                    }
                    assertNull(vault.get(account))
                    assertNull(servers.access(config.serverId).second)
                    servers.save(account, "secret", target, requireExisting = true)
                    assertEquals("secret", vault.get(account))
                    files.open(config.serverId, file).use { assertEquals(100L, it.totalLengthBytes) }
                } finally {
                    withContext(Dispatchers.Main) { engine.close() }
                    vault.delete(config.serverId)
                    database.close()
                }
            }
        }

    /** 尝试错误和正确密码并重开仓库，确认仅已验证的密码可保存；关闭保存仅保留当前会话，清除密码和移除服务器分别删除对应凭据。 */
    @Test
    fun unverifiedSecretIsNeverPersisted_andDisableClearAndDeleteCoverPersistedAndSessionAccess() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            if (Build.VERSION.SDK_INT >= 37) {
                InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                    context.packageName,
                    LanPermissionManager.PERMISSION,
                )
            }
            val database = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
            val vault = CredentialStore(context)
            val valid = "test-only-validated"
            val protocol =
                object : LanProtocolClient {
                    override fun list(
                        server: LanServerConfig,
                        credentials: LanCredentials?,
                        relativePath: String,
                    ): List<LanRemoteNode> {
                        if (credentials?.password != valid) throw AuthenticationRequired()
                        return emptyList()
                    }

                    override fun open(
                        server: LanServerConfig,
                        credentials: LanCredentials?,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream = error("此测试仅验证登录")
                }
            val config =
                LanServerConfig(
                    displayName = "凭据测试",
                    protocol = LanProtocol.FTP,
                    host = "example.lan",
                    shareOrBasePath = "",
                    anonymousAccess = false,
                    savePasswordEnabled = true,
                    username = "user",
                )

            fun repo() =
                SavedLanServers(
                    database.lanServers(),
                    vault,
                    LanClientRegistry(mapOf(LanProtocol.FTP to protocol)),
                    LanPermissionManager(context),
                    Dispatchers.IO,
                )
            try {
                val writer = repo()
                writer.save(config)
                assertThrows(AuthenticationRequired::class.java) { runBlocking { writer.login(config.serverId, "invalid", true) } }
                assertNull(vault.get(config))
                writer.login(config.serverId, valid, true)
                val reopened = repo()
                assertEquals(valid, reopened.access(config.serverId).second?.password)
                reopened.save(config.copy(savePasswordEnabled = false))
                assertEquals(valid, reopened.access(config.serverId).second?.password)
                assertNull(repo().access(config.serverId).second)
                assertNull(vault.get(config))
                reopened.login(config.serverId, valid, true)
                reopened.clearPassword(config.serverId)
                assertNull(reopened.access(config.serverId).second)
                assertNull(repo().access(config.serverId).second)
                reopened.login(config.serverId, valid, true)
                reopened.remove(config.serverId)
                assertNull(database.lanServers().get(config.serverId))
                assertNull(vault.get(config))
            } finally {
                vault.delete(config.serverId)
                database.close()
            }
        }
}
