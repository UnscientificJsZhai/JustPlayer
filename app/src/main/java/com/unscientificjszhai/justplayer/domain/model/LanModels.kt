package com.unscientificjszhai.justplayer.domain.model

import java.util.UUID

/**
 * 支持的局域网文件协议及其默认连接端口。
 *
 * @param defaultPort 用户未指定端口时的协议默认值。
 */
enum class LanProtocol(
    val defaultPort: Int,
) {
    SMB(445),
    FTP(21),
    WEBDAV_HTTP(80),
    WEBDAV_HTTPS(443),
}

/**
 * 用户保存的共享服务器地址、根路径及认证偏好。
 *
 * @property serverId 区分已添加服务器的稳定标识。
 * @property displayName 用于界面展示的名称。
 * @property protocol 连接所用的共享协议。
 * @property host 服务器主机名或网络地址。
 * @property port 协议服务的端口。
 * @property shareOrBasePath SMB 共享名及子路径，或其他协议的根路径。
 * @property anonymousAccess 是否以匿名身份访问。
 * @property username 需要认证时使用的账号。
 * @property savePasswordEnabled 是否允许持久保存已验证的密码。
 */
data class LanServerConfig(
    val serverId: String = UUID.randomUUID().toString(),
    val displayName: String,
    val protocol: LanProtocol,
    val host: String,
    val port: Int = protocol.defaultPort,
    val shareOrBasePath: String,
    val anonymousAccess: Boolean = true,
    val username: String = "",
    val savePasswordEnabled: Boolean = false,
)

/**
 * 单次协议操作使用的用户名与密码。
 *
 * @param username 登录服务器的账号。
 * @param password 本次认证使用的密码。
 */
class LanCredentials(
    val username: String,
    val password: String,
)

/**
 * 局域网目录列表中的文件或子目录。
 *
 * @property relativePath 相对已配置共享根的路径。
 * @property name 目录项的名称。
 * @property directory 该项是否为目录。
 * @property sizeBytes 已知文件长度，单位为字节。
 * @property lastModifiedEpochMs 远端报告的最后修改时间戳，单位为毫秒。
 */
data class LanRemoteNode(
    val relativePath: String,
    val name: String,
    val directory: Boolean,
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long,
)
