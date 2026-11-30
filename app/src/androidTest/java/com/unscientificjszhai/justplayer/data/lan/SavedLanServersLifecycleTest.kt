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
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/** 验证服务器密码从登录验证、会话复用到持久化与删除的完整流程。 */
@RunWith(AndroidJUnit4::class)
class SavedLanServersLifecycleTest {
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
            try {
                repo.save(original)
                repo.save(original, "fixture", verificationPath = "private", requireExisting = true)
                val renamed = repo.save(original.copy(displayName = "新名称"), requireExisting = true)
                assertEquals(original.serverId, renamed.serverId)
                val media = MediaSource.LanVideo(original.serverId, "video.mp4", "video.mp4", ContentSignature(128, 1000))
                val history = WatchProgressRepository(database)
                history.save(history.open(media, ResumePolicy.DIRECT_RESUME), 6_000, 12_000)
                val lists = PlaylistRepositoryImpl(database)
                val list = lists.createAndAdd("播放列表", media)
                val changed = repo.save(renamed.copy(shareOrBasePath = "second"), requireExisting = true)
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
                assertEquals(ResumeDecision.AutoResume(6_000), history.open(media, ResumePolicy.DIRECT_RESUME).decision)
            } finally {
                vault.delete(original.serverId)
                database.close()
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
