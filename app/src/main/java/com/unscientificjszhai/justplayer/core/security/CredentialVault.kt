package com.unscientificjszhai.justplayer.core.security

import com.unscientificjszhai.justplayer.domain.model.LanServerConfig

/**
 * 按服务器保存已验证密码的凭据库，读取时必须校验密码仍属于当前连接配置。
 *
 * 生产实现为 [CredentialStore]；单元测试可用内存替身验证调用方的密码生命周期。
 */
interface CredentialVault {
    /**
     * 保存与服务器端点及账号绑定的密码，覆盖该服务器已有的密码。
     *
     * @param config 已验证的服务器及账号配置。
     * @param password 待保存的密码。
     */
    fun put(
        config: LanServerConfig,
        password: String,
    )

    /**
     * 读取仍与当前端点及账号匹配的密码。
     *
     * @param config 必须与保存时身份信息匹配的服务器配置。
     * @return 匹配的密码；未保存或绑定信息不一致时为空。
     */
    fun get(config: LanServerConfig): String?

    /**
     * 删除指定服务器的已保存密码；未保存时直接返回，无法删除时抛出异常。
     *
     * @param serverId 已保存服务器的 UUID。
     */
    fun delete(serverId: String)
}
