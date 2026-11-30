package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import kotlinx.coroutines.flow.Flow

/** 观察和管理已添加的共享服务器及其凭据。 */
interface LanServerRepository {
    val servers: Flow<List<LanServerConfig>>

    /**
     * 验证并保存新增或编辑后的共享配置。
     *
     * @param config 待验证的连接与认证设置。
     * @param password 用户本次输入的密码，可为空。
     */
    suspend fun save(
        config: LanServerConfig,
        password: String? = null,
    )

    /**
     * 为已保存的服务器验证新密码。
     *
     * @param serverId 要登录的服务器标识。
     * @param password 本次登录使用的密码。
     * @param savePassword 验证后是否加密持久保存密码。
     */
    suspend fun login(
        serverId: String,
        password: String,
        savePassword: Boolean,
    )

    /**
     * 清除该服务器的会话密码和已持久保存的密码。
     *
     * @param serverId 需要清除凭据的服务器标识。
     */
    suspend fun clearPassword(serverId: String)

    /**
     * 移除服务器并清理对应凭据。
     *
     * @param serverId 待移除的服务器标识。
     */
    suspend fun remove(serverId: String)
}
