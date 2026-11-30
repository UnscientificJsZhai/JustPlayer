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
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

/** 验证服务器密码从登录验证、会话复用到持久化与删除的完整流程。 */
@RunWith(AndroidJUnit4::class)
class SavedLanServersLifecycleTest {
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
