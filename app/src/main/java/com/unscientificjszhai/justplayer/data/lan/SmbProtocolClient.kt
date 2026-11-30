package com.unscientificjszhai.justplayer.data.lan

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.share.DiskShare
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/** 使用 SMBJ 访问 SMB 共享目录并按文件偏移读取数据。 */
class SmbProtocolClient
    @Inject
    constructor() : LanProtocolClient {
        private val config =
            SmbConfig
                .builder()
                .withTimeout(10, TimeUnit.SECONDS)
                .withSoTimeout(8, TimeUnit.SECONDS)
                .build()

        /**
         * 持有已连接的 SMB 客户端、共享磁盘及配置的根路径。
         *
         * @param client 拥有当前连接的 SMB 客户端。
         * @param disk 已连接的 SMB 磁盘共享。
         * @param base 共享名之后的配置根路径段。
         */
        private class ShareConnection(
            val client: SMBClient,
            val disk: DiskShare,
            val base: List<String>,
        ) : Closeable {
            /**
             * 将相对路径转成共享内的 SMB 路径。
             *
             * @param relative 相对配置根目录的路径。
             * @return 以 SMB 分隔符连接的共享内路径。
             */
            fun path(relative: String) = (base + cleanPath(relative)).joinToString("\\")

            /** 关闭 SMB 客户端并释放该共享连接。 */
            override fun close() = client.close()
        }

        private fun connect(
            server: LanServerConfig,
            credentials: LanCredentials?,
        ): ShareConnection {
            val path = cleanPath(server.shareOrBasePath)
            require(path.isNotEmpty()) { "请输入 SMB 共享名" }
            if (server.anonymousAccess) {
                return try {
                    connectShare(server, path, null)
                } catch (_: AuthenticationRequired) {
                    connectShare(server, path, null, alternateGuestLogin = true)
                }
            }
            val auth =
                credentials?.let {
                    AuthenticationContext(
                        it.username.substringAfter('\\'),
                        it.password.toCharArray(),
                        it.username.substringBefore('\\', ""),
                    )
                }
            return connectShare(server, path, auth)
        }

        private fun connectShare(
            server: LanServerConfig,
            path: List<String>,
            auth: AuthenticationContext?,
            alternateGuestLogin: Boolean = false,
        ): ShareConnection {
            val client = SMBClient(config)
            try {
                val connection = client.connect(server.host, server.port)
                if (!server.anonymousAccess && auth == null) throw AuthenticationRequired()
                // Samba 的 SMB 2 来宾会话与 SMB 3 使用不同的身份协商，前者优先使用空身份。
                val smb2 = connection.negotiatedProtocol.dialect in setOf(SMB2Dialect.SMB_2_0_2, SMB2Dialect.SMB_2_1)
                val identity = auth ?: if (smb2 != alternateGuestLogin) AuthenticationContext.anonymous() else AuthenticationContext.guest()
                val session = connection.authenticate(identity)
                if (!server.anonymousAccess && (session.isGuest || session.isAnonymous)) throw AuthenticationRequired()
                val disk = session.connectShare(path.first()) as? DiskShare ?: throw ShareUnavailable("此共享不是磁盘目录")
                return ShareConnection(client, disk, path.drop(1))
            } catch (e: Exception) {
                client.close()
                if (e is SMBApiException &&
                    (e.status in setOf(NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCESS_DENIED) || e.statusCode == 0xC000006AL)
                ) {
                    throw AuthenticationRequired()
                }
                if (e is SMBApiException) throw ShareUnavailable("SMB 服务器无法打开此共享")
                throw e
            }
        }

        /**
         * 枚举 SMB 目录并转换为带路径和签名信息的远程节点。
         *
         * @param server SMB 主机及共享配置。
         * @param credentials 可选的 SMB 登录凭据。
         * @param relativePath 相对配置根目录的路径。
         * @return 可浏览的文件及子目录。
         */
        override fun list(
            server: LanServerConfig,
            credentials: LanCredentials?,
            relativePath: String,
        ): List<LanRemoteNode> =
            connect(server, credentials).use { share ->
                val entries =
                    try {
                        share.disk.list(share.path(relativePath))
                    } catch (error: SMBApiException) {
                        if (error.status == NtStatus.STATUS_ACCESS_DENIED) throw AuthenticationRequired()
                        throw ShareUnavailable("SMB 服务器无法列出此目录")
                    }
                entries.mapNotNull { item ->
                    val path = childPath(relativePath, item.fileName) ?: return@mapNotNull null
                    LanRemoteNode(
                        path,
                        item.fileName,
                        item.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L,
                        item.endOfFile,
                        item.lastWriteTime.toEpochMillis(),
                    )
                }
            }

        /**
         * 为 SMB 文件建立支持按偏移读取的远端访问入口。
         *
         * @param server SMB 主机及共享配置。
         * @param credentials 可选的 SMB 登录凭据。
         * @param file 要打开的远端文件节点。
         * @return 支持精确字节偏移的远程流。
         */
        override fun open(
            server: LanServerConfig,
            credentials: LanCredentials?,
            file: LanRemoteNode,
        ): RandomAccessRemoteStream =
            object : RandomAccessRemoteStream {
                override val isExactSeekSupported = true
                override val totalLengthBytes = file.sizeBytes

                private fun fileHandle(share: ShareConnection) =
                    share.disk.openFile(
                        share.path(file.relativePath),
                        setOf(AccessMask.GENERIC_READ),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        null,
                    )

                override fun <T> withRangeReader(block: ((Long, Int) -> ByteArray) -> T): T {
                    var share: ShareConnection? = null
                    var handle: com.hierynomus.smbj.share.File? = null
                    try {
                        return block { position, count ->
                            val disk = share ?: connect(server, credentials).also { share = it }
                            val reader = handle ?: fileHandle(disk).also { handle = it }
                            val bytes = ByteArray(count)
                            var done = 0
                            while (done < count) {
                                val n = reader.read(bytes, position + done, done, count - done)
                                if (n <= 0) throw IOException("SMB 索引提前结束")
                                done += n
                            }
                            bytes
                        }
                    } finally {
                        try {
                            handle?.close()
                        } finally {
                            share?.close()
                        }
                    }
                }

                override fun openAt(byteOffset: Long): InputStream {
                    require(byteOffset >= 0)
                    val share = connect(server, credentials)
                    try {
                        val handle = fileHandle(share)
                        return object : InputStream() {
                            private var position = byteOffset
                            private val one = ByteArray(1)

                            override fun read(): Int = if (read(one, 0, 1) == 1) one[0].toInt() and 255 else -1

                            override fun read(
                                bytes: ByteArray,
                                offset: Int,
                                length: Int,
                            ): Int {
                                if (length == 0) return 0
                                val count = handle.read(bytes, position, offset, length)
                                if (count > 0) position += count
                                return if (count == 0) -1 else count
                            }

                            override fun close() {
                                try {
                                    handle.close()
                                } finally {
                                    share.close()
                                }
                            }
                        }
                    } catch (e: Exception) {
                        share.close()
                        throw e
                    }
                }
            }
    }
