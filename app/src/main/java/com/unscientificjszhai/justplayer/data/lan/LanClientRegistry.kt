package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 按共享协议分派到 SMB、FTP 或 WebDAV 客户端。
 *
 * @param clients 从协议到客户端实现的映射。
 */
@Singleton
class LanClientRegistry internal constructor(
    private val clients: Map<LanProtocol, LanProtocolClient>,
) {
    @Inject
    constructor(smb: SmbProtocolClient, ftp: FtpProtocolClient, webDav: WebDavProtocolClient) : this(
        mapOf(LanProtocol.SMB to smb, LanProtocol.FTP to ftp, LanProtocol.WEBDAV_HTTP to webDav, LanProtocol.WEBDAV_HTTPS to webDav),
    )

    /**
     * 取出指定协议的客户端。
     *
     * @param protocol 服务器配置中的共享协议。
     * @return 负责该协议的客户端。
     */
    operator fun get(protocol: LanProtocol): LanProtocolClient = clients.getValue(protocol)
}
