package com.unscientificjszhai.justplayer.core.security

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 验证加密的服务器密码只能由匹配的端点配置读取，且可彻底删除。 */
@RunWith(AndroidJUnit4::class)
class CredentialStoreTest {
    /** 保存密码并重开凭据库，确认磁盘无明文、原端点能读回密码，改主机或改动密文后均无法读取，删除后文件消失。 */
    @Test
    fun encryptedPassword_survivesReopenAndRejectsChangedEndpointOrTamperedCiphertext() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val config =
            LanServerConfig(displayName = "本地测试", protocol = LanProtocol.FTP, host = "127.0.0.1", shareOrBasePath = "", username = "user")
        val password = "test-only-" + config.serverId
        val vault = CredentialStore(context)
        val blob = File(context.noBackupFilesDir, "lan_credentials/${config.serverId}")
        try {
            vault.put(config, password)
            assertFalse(blob.readBytes().toString(Charsets.UTF_8).contains(password))
            val reopened = CredentialStore(context)
            assertEquals(password, reopened.get(config))
            assertNull(reopened.get(config.copy(host = "other.example")))
            val data = blob.readBytes()
            data[data.lastIndex] = (data.last().toInt() xor 1).toByte()
            blob.writeBytes(data)
            assertNull(reopened.get(config))
        } finally {
            vault.delete(config.serverId)
        }
        assertFalse(blob.exists())
        assertNull(vault.get(config))
    }
}
