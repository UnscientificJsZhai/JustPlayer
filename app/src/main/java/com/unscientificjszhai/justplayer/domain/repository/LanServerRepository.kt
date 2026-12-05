package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import kotlinx.coroutines.flow.Flow

/** 观察和管理已添加的共享服务器及其凭据。 */
interface LanServerRepository {
    val servers: Flow<List<LanServerConfig>>

    /**
     * 在确认账号或访客可以浏览配置的入口后，添加服务器。
     * @param config 待添加的服务器配置。
     * @param password 用户本次输入的密码，访客访问时为空。
     * @param onCommit 开始持久化前调用，连接验证或取消失败时不会进入持久化。
     * @return 已验证并保存的服务器。
     */
    suspend fun add(
        config: LanServerConfig,
        password: String?,
        onCommit: suspend () -> Unit = {},
    ): LanServerConfig = save(config, password, LanLoginTarget(), requireExisting = false, onCommit = onCommit)

    /**
     * 验证并保存新增或编辑后的共享配置。
     *
     * @param config 待验证的连接与认证设置。
     * @param password 用户本次输入的密码，可为空。
     * @param verificationPath 需要用新凭据验证的实际相对目录。
     * @param requireExisting 编辑或登录已有配置时为真，防止过期表单重新创建已移除的媒体源。
     * @return 已保存的配置，更换端点或共享根后使用新的媒体源标识。
     */
    suspend fun save(
        config: LanServerConfig,
        password: String? = null,
        verificationPath: String = "",
        requireExisting: Boolean = false,
    ): LanServerConfig = save(config, password, LanLoginTarget(verificationPath), requireExisting)

    /**
     * 在触发登录请求的目录或文件上验证凭据后，再保存配置及密码。
     *
     * @param config 本次提交的服务器配置。
     * @param password 用户本次输入的密码。
     * @param target 要验证凭据的具体资源及访问方式。
     * @param requireExisting 是否要求服务器配置仍存在。
     * @param onCommit 开始持久化前调用，用于结束可取消的连接验证阶段。
     * @return 已保存的服务器配置。
     */
    suspend fun save(
        config: LanServerConfig,
        password: String?,
        target: LanLoginTarget,
        requireExisting: Boolean,
        onCommit: suspend () -> Unit = {},
    ): LanServerConfig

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
