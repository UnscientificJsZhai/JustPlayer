package com.unscientificjszhai.justplayer.core.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 验证 [CredentialStore] 对服务器密码的加密落盘、端点绑定校验、密文防篡改与删除清理。 */
@RunWith(AndroidJUnit4::class)
class CredentialStoreTest {
    private lateinit var context: Context
    private lateinit var vault: CredentialStore
    private lateinit var config: LanServerConfig
    private lateinit var blob: File

    /** 初始化固定服务器配置与凭据存储，保证各用例彼此隔离。 */
    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        vault = CredentialStore(context)
        config =
            LanServerConfig(
                serverId = "00000000-0000-4000-8000-000000000001",
                displayName = "本地测试",
                protocol = LanProtocol.FTP,
                host = "127.0.0.1",
                shareOrBasePath = "",
                username = "user",
            )
        blob = File(context.noBackupFilesDir, "lan_credentials/${config.serverId}")
        vault.delete(config.serverId)
    }

    /** 清理当前用例写入的密文文件。 */
    @After
    fun tearDown() {
        vault.delete(config.serverId)
    }

    /** 写入密码后重新实例化凭据库，确认磁盘文件不含明文且相同端点配置可读回原密码。 */
    @Test
    fun put_validConfig_encryptsSecretOnDiskAndReadsBackAfterReopen() {
        val password = "test-only-secret-value"

        vault.put(config, password)
        val reopened = CredentialStore(context)

        assertFalse(blob.readBytes().toString(Charsets.UTF_8).contains(password))
        assertEquals(password, reopened.get(config))
    }

    /** 使用变更主机名后的端点配置读取已保存密码，确认因附加认证数据不匹配而返回空值。 */
    @Test
    fun get_changedHost_returnsNull() {
        vault.put(config, "test-only-secret-value")

        val secret = CredentialStore(context).get(config.copy(host = "other.example"))

        assertNull(secret)
    }

    /** 翻转磁盘密文文件的末尾比特后再读取，确认完整性校验失败并返回空值。 */
    @Test
    fun get_tamperedCiphertext_returnsNull() {
        vault.put(config, "test-only-secret-value")
        val data = blob.readBytes()
        data[data.lastIndex] = (data.last().toInt() xor 1).toByte()
        blob.writeBytes(data)

        val secret = CredentialStore(context).get(config)

        assertNull(secret)
    }

    /** 删除已保存服务器的凭据，确认密文文件被移除且无法再次读回密码。 */
    @Test
    fun delete_storedServerId_removesCiphertextFileAndReturnsNull() {
        vault.put(config, "test-only-secret-value")

        vault.delete(config.serverId)

        assertFalse(blob.exists())
        assertNull(vault.get(config))
    }
}
