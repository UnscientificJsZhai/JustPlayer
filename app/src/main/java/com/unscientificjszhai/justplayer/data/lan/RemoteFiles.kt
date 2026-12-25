package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.core.permissions.LanAccessChecker
import com.unscientificjszhai.justplayer.core.permissions.withServerAccess
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * 在权限检查后使用已保存的服务器和凭据浏览、读取局域网文件。
 *
 * @param servers 提供服务器配置和可用凭据的仓库。
 * @param clients 按协议选择实现的客户端注册表。
 * @param permissions 访问局域网前检查的权限管理器。
 * @param io 执行协议调用的 I/O 调度器。
 */
class RemoteFiles
    @Inject
    constructor(
        private val servers: SavedLanServers,
        private val clients: LanClientRegistry,
        private val permissions: LanAccessChecker,
        @param:IoDispatcher private val io: CoroutineDispatcher,
    ) : LanFileBrowserRepository {
        /**
         * 按服务器配置列出共享目录中的直接子项。
         *
         * @param serverId 已保存服务器的标识。
         * @param relativePath 相对共享根的目录路径。
         * @return 该目录中的文件及子目录。
         */
        override suspend fun list(
            serverId: String,
            relativePath: String,
        ): List<LanRemoteNode> =
            withContext(io) {
                val (config, credentials) = servers.access(serverId)
                permissions.withServerAccess(config.host) {
                    clients[config.protocol].list(config, credentials, relativePath)
                }
            }

        /**
         * 通过对应的共享协议打开远端文件。
         *
         * @param serverId 已保存服务器的标识。
         * @param file 目标远程文件节点。
         * @return 可按协议能力定位的远程输入。
         */
        override suspend fun open(
            serverId: String,
            file: LanRemoteNode,
        ): RandomAccessRemoteStream =
            withContext(io) {
                val (config, credentials) = servers.access(serverId)
                require(!file.directory) { "请选择文件" }
                permissions.withServerAccess(config.host) {
                    clients[config.protocol].open(config, credentials, file)
                }
            }
    }
