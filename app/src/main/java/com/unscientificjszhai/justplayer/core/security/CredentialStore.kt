package com.unscientificjszhai.justplayer.core.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

private const val GCM_TAG_BYTES = 16

/**
 * 将服务器身份、端点、共享目录和账号绑定为加密认证数据。
 *
 * @return 用于校验密码是否属于当前连接配置的字符串。
 */
internal fun LanServerConfig.credentialBinding(): String =
    listOf(
        serverId,
        protocol.name,
        host.lowercase(),
        port.toString(),
        shareOrBasePath,
        username,
        anonymousAccess.toString(),
    ).joinToString("\u0000")

/**
 * 使用 Android Keystore 密钥加密共享密码，并将密文保存在不参与备份的私有目录。
 *
 * @param context 提供不备份私有目录的应用上下文。
 */
@Singleton
class CredentialStore
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
    ) : CredentialVault {
        private val directory = File(context.noBackupFilesDir, "lan_credentials")

        private fun file(id: String): AtomicFile = AtomicFile(File(directory, UUID.fromString(id).toString()))

        private fun masterKey(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            val spec =
                KeyGenParameterSpec
                    .Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
        }

        /**
         * 使用当前服务器与账号的绑定信息加密密码，并原子替换已存密文。
         *
         * @param config 已验证的服务器及账号配置。
         * @param password 待加密保存的密码。
         */
        @Synchronized
        override fun put(
            config: LanServerConfig,
            password: String,
        ) {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建私有凭据目录")
            val encrypted = Cipher.getInstance(TRANSFORM)
            encrypted.init(Cipher.ENCRYPT_MODE, masterKey())
            encrypted.updateAAD(config.credentialBinding().toByteArray())
            val bytes = password.toByteArray()
            val ciphertext =
                try {
                    encrypted.doFinal(bytes)
                } finally {
                    bytes.fill(0)
                }
            val file = file(config.serverId)
            val stream = file.startWrite()
            var finished = false
            try {
                stream.write(encrypted.iv)
                stream.write(ciphertext)
                file.finishWrite(stream)
                finished = true
            } finally {
                if (!finished) file.failWrite(stream)
            }
        }

        /**
         * 按服务器配置读取并验证已存的加密密码。
         *
         * @param config 必须与保存时身份信息匹配的服务器配置。
         * @return 解密后的密码；无可用凭据时为空。
         */
        @Synchronized
        override fun get(config: LanServerConfig): String? {
            val file = file(config.serverId)
            val data =
                try {
                    file.readFully()
                } catch (_: FileNotFoundException) {
                    return null
                }
            if (data.size < IV_SIZE + GCM_TAG_BYTES) return null
            return try {
                val decrypted = Cipher.getInstance(TRANSFORM)
                decrypted.init(Cipher.DECRYPT_MODE, masterKey(), GCMParameterSpec(GCM_TAG_BYTES * Byte.SIZE_BITS, data, 0, IV_SIZE))
                decrypted.updateAAD(config.credentialBinding().toByteArray())
                val bytes = decrypted.doFinal(data, IV_SIZE, data.size - IV_SIZE)
                try {
                    bytes.toString(Charsets.UTF_8)
                } finally {
                    bytes.fill(0)
                }
            } catch (_: GeneralSecurityException) {
                // 恢复备份、密钥失效或记录的端点已改变，重新请求登录。
                null
            }
        }

        /**
         * 删除指定服务器对应的密码密文。
         *
         * @param serverId 已保存服务器的 UUID。
         */
        @Synchronized
        override fun delete(serverId: String) {
            val file = file(serverId)
            file.delete()
            if (file.baseFile.exists()) throw IOException("无法清除凭据")
        }

        /** 定义 Android Keystore 别名及密码密文的加密参数。 */
        companion object {
            private const val KEY_ALIAS = "justplayer_lan_cred_master_key"
            private const val TRANSFORM = "AES/GCM/NoPadding"
            private const val IV_SIZE = 12
        }
    }
