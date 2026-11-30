package com.unscientificjszhai.justplayer.data.local.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig

/**
 * 数据库中的共享服务器连接设置，密码由独立凭据存储管理。
 *
 * @property serverId 稳定的服务器主键。
 * @property displayName 界面显示名称。
 * @property protocol 共享协议名称。
 * @property host 服务器主机名或地址。
 * @property port 服务端口。
 * @property shareOrBasePath SMB 共享名及子路径，或其他协议的根路径。
 * @property anonymousAccess 是否匿名访问。
 * @property username 用于认证的账号。
 * @property savePasswordEnabled 是否启用已验证密码的持久保存。
 * @property createdAtEpochMs 最初添加该记录的时间戳，单位为毫秒。
 */
@Entity(tableName = "lan_servers")
data class LanServerEntity(
    @PrimaryKey val serverId: String,
    val displayName: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val shareOrBasePath: String,
    val anonymousAccess: Boolean,
    val username: String,
    val savePasswordEnabled: Boolean,
    val createdAtEpochMs: Long,
) {
    /**
     * 将数据库记录还原为协议客户端使用的配置。
     *
     * @return 包含连接参数和保存偏好的服务器配置。
     */
    fun config(): LanServerConfig =
        LanServerConfig(
            serverId,
            displayName,
            LanProtocol.valueOf(protocol),
            host,
            port,
            shareOrBasePath,
            anonymousAccess,
            username,
            savePasswordEnabled,
        )
}

/**
 * 将共享配置转换为数据库记录并附上创建时间。
 *
 * @param created 最初添加该记录的时间戳，单位为毫秒。
 * @return 用于新增或更新的服务器记录。
 */
internal fun LanServerConfig.toEntity(created: Long): LanServerEntity =
    LanServerEntity(
        serverId,
        displayName,
        protocol.name,
        host,
        port,
        shareOrBasePath,
        anonymousAccess,
        username,
        savePasswordEnabled,
        created,
    )
