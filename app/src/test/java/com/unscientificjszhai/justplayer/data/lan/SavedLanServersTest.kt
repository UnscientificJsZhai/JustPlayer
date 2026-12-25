package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.core.permissions.LanAccessChecker
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.security.CredentialVault
import com.unscientificjszhai.justplayer.core.security.credentialBinding
import com.unscientificjszhai.justplayer.data.local.db.LanServerDao
import com.unscientificjszhai.justplayer.data.local.db.LanServerEntity
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/** 用内存 DAO、凭据库、权限检查与协议客户端替身验证 [SavedLanServers] 的添加校验、凭据隔离、端点变更与删除清理。 */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedLanServersTest {
    private val dao = FakeLanServerDao()
    private val vault = FakeCredentialVault()
    private val access = FakeLanAccessChecker()

    /** 匿名添加要求认证的 SMB 服务器时应抛出认证异常，且不保留任何服务器条目。 */
    @Test
    fun add_guestRejectedByServer_throwsAndDoesNotPersistServer() =
        runTest {
            val servers = createRepository(FakeLanProtocolClient(acceptedPassword = "fixture"))
            val guestConfig = baseConfig(protocol = LanProtocol.SMB, anonymous = true, savePassword = false)

            assertSuspendedThrows<AuthenticationRequired> { servers.add(guestConfig, null) }

            assertEquals(emptyList<LanServerConfig>(), servers.servers.first())
        }

    /** 缺少局域网访问权限时添加服务器应抛出安全异常，既不连接服务器也不保留条目。 */
    @Test
    fun add_lanAccessDenied_throwsSecurityExceptionWithoutContactingServer() =
        runTest {
            val client = FakeLanProtocolClient(acceptedPassword = "fixture")
            val servers = createRepository(client)
            access.granted = false

            assertSuspendedThrows<SecurityException> {
                servers.add(baseConfig(protocol = LanProtocol.SMB, anonymous = false, savePassword = true), "fixture")
            }

            assertEquals(0, client.requestCount)
            assertEquals(emptyList<LanServerConfig>(), servers.servers.first())
        }

    /** 提交回调在持久化前取消协程时，应传播取消异常且不留残留配置。 */
    @Test
    fun add_cancelledInCommitHook_throwsAndDoesNotPersistServer() =
        runTest {
            val servers = createRepository(FakeLanProtocolClient(acceptedPassword = "fixture"))
            val accountConfig = baseConfig(protocol = LanProtocol.SMB, anonymous = false, savePassword = false)

            assertSuspendedThrows<CancellationException> {
                servers.add(accountConfig, "fixture") { throw CancellationException("取消写入") }
            }

            assertEquals(emptyList<LanServerConfig>(), servers.servers.first())
        }

    /** 关闭保存密码开关添加服务器时，当前会话可读取凭据但凭据库保持为空。 */
    @Test
    fun add_savePasswordDisabled_keepsCredentialsInSessionOnly() =
        runTest {
            val servers = createRepository(FakeLanProtocolClient(acceptedPassword = "fixture"))
            val accountConfig = baseConfig(protocol = LanProtocol.SMB, anonymous = false, savePassword = false)

            val saved = servers.add(accountConfig, "fixture")

            assertEquals("fixture", servers.access(saved.serverId).second?.password)
            assertTrue(vault.storedIds.isEmpty())
        }

    /** 仅修改已保存服务器的显示名时，保留原 `serverId` 与已验证的持久密码。 */
    @Test
    fun save_updatedDisplayName_preservesServerIdAndStoredPassword() =
        runTest {
            val servers = createRepository(FakeLanProtocolClient(acceptedPassword = "fixture"))
            val original = baseConfig(protocol = LanProtocol.FTP, anonymous = false, savePassword = true)
            servers.save(original, "fixture")

            val renamed = servers.save(original.copy(displayName = "新名称"), requireExisting = true)

            assertEquals(original.serverId, renamed.serverId)
            assertEquals("fixture", vault.get(renamed))
        }

    /** 更改共享根路径时应分配全新 `serverId`，删除旧凭据且不将旧密码复用到新端点。 */
    @Test
    fun save_changedSharePath_assignsNewServerIdAndClearsPreviousVaultEntry() =
        runTest {
            val servers = createRepository(FakeLanProtocolClient(acceptedPassword = "fixture"))
            val original = baseConfig(protocol = LanProtocol.FTP, anonymous = false, savePassword = true, sharePath = "first")
            servers.save(original, "fixture")

            val changed = servers.save(original.copy(shareOrBasePath = "second"), requireExisting = true)

            assertNotEquals(original.serverId, changed.serverId)
            assertEquals(listOf(changed), servers.servers.first())
            assertTrue(vault.storedIds.isEmpty())
            assertNull(servers.access(changed.serverId).second)
        }

    /** 按受保护文件目标验证登录时，通过文件随机读校验后才写入持久密码。 */
    @Test
    fun save_fileLoginTarget_verifiesFileRangeBeforePersistingPassword() =
        runTest {
            val client = FakeLanProtocolClient(acceptedPassword = "secret", requiredFilePath = "nested/movie.mp4")
            val servers = createRepository(client)
            val anonymousConfig = baseConfig(protocol = LanProtocol.WEBDAV_HTTP, anonymous = true, savePassword = false)
            servers.save(anonymousConfig)
            val accountConfig = anonymousConfig.copy(anonymousAccess = false, username = "reader", savePasswordEnabled = true)

            servers.save(accountConfig, "secret", LanLoginTarget("nested/movie.mp4", isFile = true), requireExisting = true)

            assertEquals(listOf("nested/movie.mp4"), client.verifiedFilePaths)
            assertEquals("secret", vault.get(accountConfig))
        }

    /** 使用错误密码登录已有服务器时应抛出认证异常，且不向凭据库写入任何密码。 */
    @Test
    fun login_invalidPassword_throwsAndLeavesVaultEmpty() =
        runTest {
            val servers = createRepository(FakeLanProtocolClient(acceptedPassword = "valid-secret"))
            val config = baseConfig(protocol = LanProtocol.FTP, anonymous = false, savePassword = true)
            servers.save(config)

            assertSuspendedThrows<AuthenticationRequired> { servers.login(config.serverId, "invalid", savePassword = true) }

            assertTrue(vault.storedIds.isEmpty())
        }

    /** 清除已登录服务器的密码后，会话内存凭据和凭据库均被清空。 */
    @Test
    fun clearPassword_authenticatedServer_clearsSessionAndVaultCredentials() =
        runTest {
            val servers = createRepository(FakeLanProtocolClient(acceptedPassword = "valid-secret"))
            val config = baseConfig(protocol = LanProtocol.FTP, anonymous = false, savePassword = true)
            servers.save(config)
            servers.login(config.serverId, "valid-secret", savePassword = true)

            servers.clearPassword(config.serverId)

            assertNull(servers.access(config.serverId).second)
            assertTrue(vault.storedIds.isEmpty())
        }

    /** 移除已保存的服务器时，同步删除服务器记录和凭据库中的密码。 */
    @Test
    fun remove_existingServer_deletesServerRowAndVaultCredentials() =
        runTest {
            val servers = createRepository(FakeLanProtocolClient(acceptedPassword = "valid-secret"))
            val config = baseConfig(protocol = LanProtocol.FTP, anonymous = false, savePassword = true)
            servers.save(config)
            servers.login(config.serverId, "valid-secret", savePassword = true)

            servers.remove(config.serverId)

            assertNull(dao.get(config.serverId))
            assertFalse(config.serverId in vault.storedIds)
        }

    private fun TestScope.createRepository(client: LanProtocolClient): SavedLanServers =
        SavedLanServers(
            dao,
            vault,
            LanClientRegistry(LanProtocol.entries.associateWith { client }),
            access,
            UnconfinedTestDispatcher(testScheduler),
        )

    private fun baseConfig(
        protocol: LanProtocol,
        anonymous: Boolean,
        savePassword: Boolean,
        sharePath: String = "",
    ): LanServerConfig =
        LanServerConfig(
            serverId = FIXED_SERVER_ID,
            displayName = "测试共享",
            protocol = protocol,
            host = "fixture.lan",
            shareOrBasePath = sharePath,
            anonymousAccess = anonymous,
            username = "reader",
            savePasswordEnabled = savePassword,
        )

    private suspend inline fun <reified T : Throwable> assertSuspendedThrows(crossinline block: suspend () -> Unit) {
        try {
            block()
            fail("期望抛出 ${T::class.java.simpleName}，但调用正常返回")
        } catch (error: Throwable) {
            if (error !is T) throw error
        }
    }

    /** 以内存映射模拟 Room 中的服务器配置表，按创建时间和主键排序输出。 */
    private class FakeLanServerDao : LanServerDao {
        private val rows = MutableStateFlow<Map<String, LanServerEntity>>(emptyMap())

        override fun observeAllServers(): Flow<List<LanServerEntity>> =
            rows.map { all -> all.values.sortedWith(compareBy({ it.createdAtEpochMs }, { it.serverId })) }

        override suspend fun get(id: String): LanServerEntity? = rows.value[id]

        override suspend fun upsert(entity: LanServerEntity) {
            rows.update { it + (entity.serverId to entity) }
        }

        override suspend fun delete(id: String) {
            rows.update { it - id }
        }
    }

    /**
     * 以内存映射模拟凭据库，读取时与真实实现一样校验端点及账号绑定信息。
     *
     * @property storedIds 当前保存有密码的服务器标识集合。
     */
    private class FakeCredentialVault : CredentialVault {
        private val entries = mutableMapOf<String, Pair<String, String>>()

        val storedIds: Set<String> get() = entries.keys.toSet()

        override fun put(
            config: LanServerConfig,
            password: String,
        ) {
            entries[config.serverId] = config.credentialBinding() to password
        }

        override fun get(config: LanServerConfig): String? =
            entries[config.serverId]?.takeIf { (binding, _) -> binding == config.credentialBinding() }?.second

        override fun delete(serverId: String) {
            entries.remove(serverId)
        }
    }

    /**
     * 可切换授权结果的局域网访问检查替身。
     *
     * @property granted 为假时局域网连接检查将抛出安全异常。
     */
    private class FakeLanAccessChecker : LanAccessChecker {
        var granted = true

        override fun currentState() = if (granted) LanPermissionState.GRANTED else LanPermissionState.DENIED_OR_REVOKED

        override fun markRequested() = Unit
    }

    /**
     * 仅在内存中校验凭据与受保护文件路径的假协议客户端。
     *
     * @param acceptedPassword 唯一允许通过认证的密码。
     * @param requiredFilePath 文件级认证模式下要求访问的相对路径，为空时不限路径。
     * @property verifiedFilePaths 已通过文件随机读校验的相对路径。
     * @property requestCount 收到的列目录与打开文件请求总数。
     */
    private class FakeLanProtocolClient(
        private val acceptedPassword: String,
        private val requiredFilePath: String? = null,
    ) : LanProtocolClient {
        val verifiedFilePaths = mutableListOf<String>()
        var requestCount = 0
            private set

        override fun list(
            server: LanServerConfig,
            credentials: LanCredentials?,
            relativePath: String,
        ): List<LanRemoteNode> {
            requestCount++
            if (credentials?.password != acceptedPassword) throw AuthenticationRequired()
            return emptyList()
        }

        override fun open(
            server: LanServerConfig,
            credentials: LanCredentials?,
            file: LanRemoteNode,
        ): RandomAccessRemoteStream {
            requestCount++
            if (credentials?.password != acceptedPassword) throw AuthenticationRequired()
            if (requiredFilePath != null && file.relativePath != requiredFilePath) throw AuthenticationRequired()
            verifiedFilePaths += file.relativePath
            return object : RandomAccessRemoteStream {
                override val totalLengthBytes: Long = 1L
                override val isExactSeekSupported: Boolean = true

                override fun openAt(byteOffset: Long): InputStream = ByteArrayInputStream(byteArrayOf(1))
            }
        }
    }

    /** 存放当前测试类共用的固定合法 UUID。 */
    private companion object {
        private const val FIXED_SERVER_ID = "00000000-0000-4000-8000-000000000002"
    }
}
