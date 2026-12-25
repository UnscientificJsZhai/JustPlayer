package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.core.permissions.LanAccessChecker
import com.unscientificjszhai.justplayer.core.permissions.withServerAccess
import com.unscientificjszhai.justplayer.core.security.CredentialVault
import com.unscientificjszhai.justplayer.core.security.credentialBinding
import com.unscientificjszhai.justplayer.data.local.db.LanServerDao
import com.unscientificjszhai.justplayer.data.local.db.LanServerEntity
import com.unscientificjszhai.justplayer.data.local.db.toEntity
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.repository.LanServerRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 协调服务器配置、协议验证、会话密码与加密密码的生命周期。
 *
 * @param dao 保存非敏感服务器配置的 DAO。
 * @param vault 保存已验证密码的加密存储。
 * @param clients 按协议选择客户端的注册表。
 * @param permissions 连接前检查局域网访问权限。
 * @param io 执行协议与持久化操作的调度器。
 */
@Singleton
class SavedLanServers
    @Inject
    constructor(
        private val dao: LanServerDao,
        private val vault: CredentialVault,
        private val clients: LanClientRegistry,
        private val permissions: LanAccessChecker,
        @param:IoDispatcher private val io: CoroutineDispatcher,
    ) : LanServerRepository {
        private val lock = Mutex()
        private val session = mutableMapOf<String, String>()
        private val changes = MutableStateFlow(0L)

        override val servers: Flow<List<LanServerConfig>> =
            combine(dao.observeAllServers(), changes) { rows, _ -> rows.map(LanServerEntity::config) }

        /**
         * 验证并保存共享配置，根据账号变更及保存偏好处理旧密码。
         *
         * @param config 待保存的服务器配置。
         * @param password 用户新输入的密码，未输入时为空。
         * @param target 需要认证的目录或文件。
         * @param requireExisting 是否拒绝已被删除或替换的旧配置。
         * @param onCommit 通知调用方即将写入配置。
         * @return 供后续浏览使用的实际媒体源配置。
         */
        override suspend fun save(
            config: LanServerConfig,
            password: String?,
            target: LanLoginTarget,
            requireExisting: Boolean,
            onCommit: suspend () -> Unit,
        ): LanServerConfig = save(config, password, target, requireExisting, verifyAnonymous = false, onCommit = onCommit)

        override suspend fun add(
            config: LanServerConfig,
            password: String?,
            onCommit: suspend () -> Unit,
        ): LanServerConfig {
            require(config.anonymousAccess || password != null) { "请输入密码" }
            return save(config, password, LanLoginTarget(), requireExisting = false, verifyAnonymous = true, onCommit = onCommit)
        }

        private suspend fun save(
            config: LanServerConfig,
            password: String?,
            target: LanLoginTarget,
            requireExisting: Boolean,
            verifyAnonymous: Boolean,
            onCommit: suspend () -> Unit,
        ): LanServerConfig {
            validate(config)
            cleanPath(target.relativePath)
            return withContext(io) {
                val secret = password?.takeUnless { config.anonymousAccess }
                if (secret != null || (verifyAnonymous && config.anonymousAccess)) verify(config, secret, target)
                lock.withLock {
                    val old = dao.get(config.serverId)
                    require(!requireExisting || old != null) { "服务器已移除" }
                    val endpointChanged =
                        old != null && (
                            old.protocol != config.protocol.name || !old.host.equals(config.host, ignoreCase = true) ||
                                old.port != config.port || cleanPath(old.shareOrBasePath) != cleanPath(config.shareOrBasePath)
                        )
                    val saved = if (endpointChanged) config.copy(serverId = UUID.randomUUID().toString()) else config
                    persist(saved, old, secret, onCommit)
                    saved
                }
            }
        }

        /**
         * 用新密码验证已添加的服务器，并按用户偏好更新密码存储。
         *
         * @param serverId 需要重新登录的服务器标识。
         * @param password 本次输入的登录密码。
         * @param savePassword 是否将验证成功的密码加密保存。
         */
        override suspend fun login(
            serverId: String,
            password: String,
            savePassword: Boolean,
        ) {
            withContext(io) {
                lock.withLock {
                    val old = requireNotNull(dao.get(serverId)) { "服务器已移除" }
                    val config = old.config().copy(anonymousAccess = false, savePasswordEnabled = savePassword)
                    verify(config, password, LanLoginTarget())
                    persist(config, old, password) {}
                }
            }
        }

        private fun validate(config: LanServerConfig) {
            require(runCatching { UUID.fromString(config.serverId).toString() }.getOrNull() == config.serverId) { "无效的服务器标识" }
            require(config.displayName.isNotBlank()) { "请输入服务器名称" }
            require(config.port in 1..UShort.MAX_VALUE.toInt()) { "端口须在 1 至 65535 之间" }
            require(
                config.host.isNotBlank() && config.host.none { it.isWhitespace() || it.isISOControl() || it in "/@?#\\" },
            ) { "请输入主机名或 IP 地址" }
            require(config.username.none(Char::isISOControl)) { "用户名包含无效字符" }
            cleanPath(config.shareOrBasePath)
            require(config.anonymousAccess || config.username.isNotBlank()) { "请输入用户名" }
        }

        private fun verify(
            config: LanServerConfig,
            secret: String?,
            target: LanLoginTarget,
        ) {
            val client = clients[config.protocol]
            val credentials = secret?.let { LanCredentials(config.username, it) }
            permissions.withServerAccess(config.host) {
                if (target.isFile) {
                    client.verifyFile(config, checkNotNull(credentials), target.relativePath)
                } else {
                    client.verify(config, credentials, target.relativePath)
                }
            }
        }

        private suspend fun persist(
            config: LanServerConfig,
            old: LanServerEntity?,
            secret: String?,
            onCommit: suspend () -> Unit,
        ) {
            val id = config.serverId
            val sameAccount = old?.config()?.credentialBinding() == config.credentialBinding()
            val priorSession =
                if (sameAccount && !config.anonymousAccess) {
                    session[id] ?: old.takeIf { it.savePasswordEnabled }?.config()?.let(vault::get)
                } else {
                    null
                }
            onCommit()
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                val verified = secret ?: priorSession
                // 在端点变更或停用保存时先擦除旧密文；任何中断均不能使旧密码流向新端点。
                val row = config.toEntity(old?.createdAtEpochMs ?: System.currentTimeMillis())
                if (!sameAccount || config.anonymousAccess) session.remove(id)
                if (verified != null && config.savePasswordEnabled && !config.anonymousAccess) {
                    vault.put(config, verified)
                } else {
                    vault.delete(id)
                }
                if (old != null && old.serverId != id) {
                    replaceStoredServer(old.serverId, row)
                } else {
                    dao.upsert(row)
                }
                if (verified != null && !config.anonymousAccess) session[id] = verified
                changes.update { it + 1 }
            }
        }

        private suspend fun replaceStoredServer(
            previousId: String,
            replacement: LanServerEntity,
        ) {
            var saved = false
            try {
                vault.delete(previousId)
                dao.replace(previousId, replacement)
                saved = true
            } finally {
                if (!saved) vault.delete(replacement.serverId)
            }
            session.remove(previousId)
        }

        /**
         * 删除该服务器的会话密码和凭据库密文，并通知观察者凭据已变更。
         *
         * @param serverId 需要清除密码的服务器标识。
         */
        override suspend fun clearPassword(serverId: String) {
            withContext(io + NonCancellable) {
                lock.withLock {
                    session.remove(serverId)
                    vault.delete(serverId)
                    changes.update { it + 1 }
                }
            }
        }

        /**
         * 删除服务器配置并清理对应的会话与持久密码。
         *
         * @param serverId 需要移除的服务器标识。
         */
        override suspend fun remove(serverId: String) {
            withContext(io + NonCancellable) {
                lock.withLock {
                    session.remove(serverId)
                    vault.delete(serverId)
                    dao.delete(serverId)
                }
            }
        }

        /**
         * 取出当前连接配置及仍适用于该配置的凭据。
         *
         * @param id 已添加的服务器标识。
         * @return 服务器配置与可用登录凭据，缺少密码或匿名时凭据可为空。
         */
        internal suspend fun access(id: String): Pair<LanServerConfig, LanCredentials?> =
            withContext(io) {
                lock.withLock {
                    val config = requireNotNull(dao.get(id)) { "服务器已移除" }.config()
                    val password =
                        when {
                            config.anonymousAccess -> null
                            else -> session[id] ?: if (config.savePasswordEnabled) vault.get(config) else null
                        }
                    config to password?.let { LanCredentials(config.username, it) }
                }
            }
    }
