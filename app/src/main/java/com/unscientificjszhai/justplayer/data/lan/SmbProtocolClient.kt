package com.unscientificjszhai.justplayer.data.lan

import android.annotation.SuppressLint
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.PipeShare
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.SmbShareEnumerationUnavailable
import kotlinx.coroutines.CancellationException
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject

private const val PREFETCH_GROWTH_FACTOR = 4

private const val REQUEST_TIMEOUT_SECONDS = 10L
private const val SOCKET_TIMEOUT_SECONDS = 8L
private const val RPC_PIPE_BUFFER_BYTES = 65_536
private const val STATUS_WRONG_PASSWORD_CODE = 0xC000006AL

/** 使用 SMBJ 访问 SMB 共享目录并按文件偏移读取数据。 */
class SmbProtocolClient
    @Inject
    constructor() : LanProtocolClient {
        private val config =
            SmbConfig
                .builder()
                .withDialects(
                    SMB2Dialect.SMB_2_0_2,
                    SMB2Dialect.SMB_2_1,
                    SMB2Dialect.SMB_3_0,
                    SMB2Dialect.SMB_3_0_2,
                    SMB2Dialect.SMB_3_1_1,
                ).withReadBufferSize(SMB_READ_BUFFER_BYTES)
                .withTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .withSoTimeout(SOCKET_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()

        /**
         * 持有已连接的 SMB 客户端、共享磁盘及目标在共享内的路径。
         *
         * @param client 拥有当前连接的 SMB 客户端。
         * @param disk 已连接的 SMB 磁盘共享。
         * @param path 使用 SMB 分隔符拼接的目标路径，空字符串表示共享根。
         */
        private class ShareConnection(
            val client: SMBClient,
            val disk: DiskShare,
            val path: String,
        ) : Closeable {
            /** 关闭 SMB 客户端并释放该共享连接。 */
            override fun close() = client.close()
        }

        /**
         * 持有单个可独立读取且可复用的 SMB 文件句柄及所属共享连接。
         *
         * @property share 当前文件所在的 SMB 共享会话。
         * @property file 已以只读方式打开的远端文件句柄。
         */
        private class PooledHandle(
            val share: ShareConnection,
            val file: com.hierynomus.smbj.share.File,
        ) : Closeable {
            /** 先关闭远端文件句柄，再断开关联的 SMB 共享会话。 */
            override fun close() {
                runCatching { file.close() }
                runCatching { share.close() }
            }
        }

        private fun connectShare(
            server: LanServerConfig,
            credentials: LanCredentials?,
            relativePath: String,
        ): ShareConnection {
            val path = cleanPath(server.shareOrBasePath) + cleanPath(relativePath)
            require(path.isNotEmpty()) { "请输入 SMB 共享名" }
            return connect(server, credentials) { client, session ->
                val disk = session.connectShare(path.first()) as? DiskShare ?: throw ShareUnavailable("此共享不是磁盘目录")
                ShareConnection(client, disk, path.drop(1).joinToString("\\"))
            }
        }

        private fun <T> connect(
            server: LanServerConfig,
            credentials: LanCredentials?,
            open: (SMBClient, Session) -> T,
        ): T {
            if (server.anonymousAccess) {
                return try {
                    connectSession(server, null, open = open)
                } catch (_: AuthenticationRequired) {
                    connectSession(server, null, alternateGuestLogin = true, open = open)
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
            return connectSession(server, auth, open = open)
        }

        private fun <T> connectSession(
            server: LanServerConfig,
            auth: AuthenticationContext?,
            alternateGuestLogin: Boolean = false,
            open: (SMBClient, Session) -> T,
        ): T {
            val client = SMBClient(config)
            var transferred = false
            try {
                val connection = client.connect(server.host, server.port)
                val session = authenticate(connection, auth, alternateGuestLogin, server.anonymousAccess)
                val result = open(client, session)
                transferred = true
                return result
            } catch (failure: SMBApiException) {
                throw if (failure.isLoginDenied()) {
                    AuthenticationRequired(cause = failure)
                } else {
                    ShareUnavailable("SMB 服务器无法打开此共享")
                }
            } catch (failure: SMBRuntimeException) {
                throw classifySmbRuntimeFailure(failure)
            } finally {
                if (!transferred) runCatching { client.close() }
            }
        }

        private fun authenticate(
            connection: Connection,
            auth: AuthenticationContext?,
            alternateGuestLogin: Boolean,
            anonymousAllowed: Boolean,
        ): Session {
            if (!anonymousAllowed && auth == null) throw AuthenticationRequired()
            // Samba 的 SMB 2 来宾会话与 SMB 3 使用不同的身份协商，前者优先使用空身份。
            val smb2 = connection.negotiatedProtocol.dialect in setOf(SMB2Dialect.SMB_2_0_2, SMB2Dialect.SMB_2_1)
            val identity = auth ?: if (smb2 != alternateGuestLogin) AuthenticationContext.anonymous() else AuthenticationContext.guest()
            val session = establishSession(connection, identity)
            if (!anonymousAllowed && (session.isGuest || session.isAnonymous)) throw AuthenticationRequired()
            return session
        }

        private fun establishSession(connection: Connection, identity: AuthenticationContext): Session =
            try {
                connection.authenticate(identity)
            } catch (failure: SMBApiException) {
                // SESSION_SETUP 的拒绝代表该认证方式不可用；共享路径尚未参与请求。
                throw AuthenticationRequired(cause = failure)
            } catch (failure: SMBRuntimeException) {
                throw classifySmbSessionFailure(failure)
            }

        private fun SMBApiException.isLoginDenied() =
            status in setOf(NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCESS_DENIED) || statusCode == STATUS_WRONG_PASSWORD_CODE

        override fun probeEndpoint(
            server: LanServerConfig,
            credentials: LanCredentials?,
        ) {
            if (cleanPath(server.shareOrBasePath).isEmpty()) {
                listShares(server, credentials)
                return
            }
            connectShare(server, credentials, "").use { share ->
                try {
                    share.disk
                        .openDirectory(
                            share.path,
                            setOf(AccessMask.FILE_LIST_DIRECTORY),
                            null,
                            SMB2ShareAccess.ALL,
                            SMB2CreateDisposition.FILE_OPEN,
                            null,
                        ).close()
                } catch (error: SMBApiException) {
                    if (error.status == NtStatus.STATUS_ACCESS_DENIED) throw AuthenticationRequired()
                    throw ShareUnavailable("SMB 服务器无法打开此目录")
                }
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
        ): List<LanRemoteNode> {
            if (cleanPath(server.shareOrBasePath).isEmpty() && cleanPath(relativePath).isEmpty()) {
                return listShares(server, credentials).map { name -> LanRemoteNode(name, name, true, -1, 0) }
            }
            return connectShare(server, credentials, relativePath).use { share ->
                val entries =
                    try {
                        share.disk.list(share.path)
                    } catch (error: SMBApiException) {
                        if (error.status == NtStatus.STATUS_ACCESS_DENIED) throw AuthenticationRequired()
                        throw ShareUnavailable("SMB 服务器无法列出此目录")
                    }
                entries.mapNotNull { item ->
                    val path = childPath(relativePath, item.fileName) ?: return@mapNotNull null
                    val modified = item.lastWriteTime.toEpochMillis()
                    val created = item.creationTime.toEpochMillis().takeIf { it > 0L } ?: modified
                    LanRemoteNode(
                        path,
                        item.fileName,
                        item.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L,
                        item.endOfFile,
                        modified,
                        created,
                    )
                }
            }
        }

        private fun listShares(
            server: LanServerConfig,
            credentials: LanCredentials?,
        ): List<String> =
            connect(server, credentials) { client, session ->
                client.use {
                    try {
                        val ipc = session.connectShare("IPC$") as? PipeShare ?: throw SmbShareEnumerationUnavailable()
                        ipc
                            .open(
                                "srvsvc",
                                SMB2ImpersonationLevel.Impersonation,
                                setOf(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                                null,
                                SMB2ShareAccess.ALL,
                                SMB2CreateDisposition.FILE_OPEN,
                                null,
                            ).use { pipe ->
                                val buffer = ByteArray(RPC_PIPE_BUFFER_BYTES)

                                fun readPipe(): ByteArray = buffer.copyOf(pipe.read(buffer).coerceAtLeast(0))
                                SmbShareDirectory.listShares(
                                    transact = { request ->
                                        if (pipe.write(request) != request.size) throw IOException("SMB 共享枚举请求未完整发送")
                                        readPipe()
                                    },
                                    read = ::readPipe,
                                )
                            }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: SmbShareEnumerationUnavailable) {
                        throw failure
                    } catch (denied: SmbShareDirectory.AccessDenied) {
                        throw shareListDenied(server, denied)
                    } catch (failure: SMBApiException) {
                        throw if (failure.status == NtStatus.STATUS_ACCESS_DENIED) {
                            shareListDenied(server, failure)
                        } else {
                            SmbShareEnumerationUnavailable(failure)
                        }
                    } catch (failure: SMBRuntimeException) {
                        throw SmbShareEnumerationUnavailable(failure)
                    } catch (failure: IOException) {
                        throw SmbShareEnumerationUnavailable(failure)
                    } catch (failure: IllegalArgumentException) {
                        throw SmbShareEnumerationUnavailable(failure)
                    }
                }
            }

        private fun shareListDenied(
            server: LanServerConfig,
            failure: Exception,
        ): IOException =
            if (server.anonymousAccess) AuthenticationRequired(cause = failure) else SmbShareEnumerationUnavailable(failure)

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
                private val lock = Any()
                private val idle = ArrayDeque<PooledHandle>()

                @Volatile private var closed = false

                private fun fileHandle(disk: ShareConnection) =
                    disk.disk.openFile(
                        disk.path,
                        setOf(AccessMask.GENERIC_READ),
                        null,
                        SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN,
                        null,
                    )

                @SuppressLint("SyntheticAccessor") // 连接由客户端创建，池化句柄只对远程流可见。
                private fun acquireHandle(): PooledHandle {
                    synchronized(lock) {
                        ensureStreamOpen(closed)
                        if (idle.isNotEmpty()) return idle.removeLast()
                    }
                    val connection = connectShare(server, credentials, file.relativePath)
                    var acquired = false
                    val opened =
                        try {
                            PooledHandle(connection, fileHandle(connection)).also { acquired = true }
                        } catch (failure: SMBApiException) {
                            throw failure.asReadFailure()
                        } finally {
                            if (!acquired) runCatching { connection.close() }
                        }
                    val stale = synchronized(lock) { closed }
                    if (stale) opened.close()
                    ensureStreamOpen(stale)
                    return opened
                }

                private fun ensureStreamOpen(closed: Boolean) {
                    if (closed) throw IOException("SMB 远程流已关闭")
                }

                private fun SMBApiException.asReadFailure(): Exception =
                    if (status == NtStatus.STATUS_ACCESS_DENIED) AuthenticationRequired(cause = this) else this

                private fun releaseHandle(
                    entry: PooledHandle,
                    broken: Boolean,
                ) {
                    if (broken) {
                        entry.close()
                        return
                    }
                    val keep =
                        synchronized(lock) {
                            if (!closed && idle.size < MAX_IDLE_HANDLES) {
                                idle.addLast(entry)
                                true
                            } else {
                                false
                            }
                        }
                    if (!keep) entry.close()
                }

                private fun readWithRetry(
                    holder: Array<PooledHandle?>,
                    position: Long,
                    bytes: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    if (length == 0) return 0
                    var lastFailure: Exception? = null
                    for (attempt in 0..1) {
                        val current = holder[0] ?: acquireHandle().also { holder[0] = it }
                        val attemptLength = if (attempt == 0) length else minOf(length, INITIAL_STREAM_CHUNK_BYTES)
                        var complete = false
                        lastFailure =
                            try {
                                val count = current.file.read(bytes, position, offset, attemptLength)
                                complete = true
                                return count
                            } catch (failure: SMBApiException) {
                                failure.asReadFailure()
                            } catch (failure: SMBRuntimeException) {
                                failure
                            } catch (failure: AuthenticationRequired) {
                                failure
                            } catch (failure: IOException) {
                                failure
                            } finally {
                                if (!complete) {
                                    holder[0] = null
                                    releaseHandle(current, broken = true)
                                }
                            }
                        if (closed || lastFailure is AuthenticationRequired) break
                    }
                    throw checkNotNull(lastFailure)
                }

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray {
                    require(count >= 0 && byteOffset >= 0 && (totalLengthBytes < 0 || byteOffset + count <= totalLengthBytes))
                    if (count == 0) return ByteArray(0)
                    val holder = arrayOf<PooledHandle?>(null)
                    try {
                        val result = ByteArray(count)
                        var done = 0
                        while (done < count) {
                            val n = readWithRetry(holder, byteOffset + done, result, done, count - done)
                            if (n <= 0) throw IOException("SMB 区间读取提前结束")
                            done += n
                        }
                        return result
                    } finally {
                        holder[0]?.let { releaseHandle(it, broken = false) }
                    }
                }

                override fun <T> withRangeReader(block: ((Long, Int) -> ByteArray) -> T): T {
                    val holder = arrayOf<PooledHandle?>(null)
                    val window = ByteArray(RANGE_PREFETCH_BYTES)
                    var windowStart = 0L
                    var windowLen = 0
                    var nextPrefetchBytes = INITIAL_STREAM_CHUNK_BYTES
                    try {
                        return block { position, count ->
                            if (count == 0) return@block ByteArray(0)
                            val hitOffset = position - windowStart
                            if (windowLen > 0 && hitOffset >= 0 && hitOffset + count <= windowLen) {
                                val from = hitOffset.toInt()
                                return@block window.copyOfRange(from, from + count)
                            }
                            if (count <= window.size) {
                                val desired = minOf(nextPrefetchBytes, window.size)
                                val remaining =
                                    if (totalLengthBytes > position) totalLengthBytes - position else count.toLong()
                                val target =
                                    minOf(window.size.toLong(), maxOf(count.toLong(), minOf(desired.toLong(), remaining))).toInt()
                                val n = readWithRetry(holder, position, window, 0, target)
                                if (n <= 0) throw IOException("SMB 索引提前结束")
                                if (nextPrefetchBytes < RANGE_PREFETCH_BYTES) {
                                    nextPrefetchBytes = minOf(RANGE_PREFETCH_BYTES, nextPrefetchBytes * PREFETCH_GROWTH_FACTOR)
                                }
                                if (n >= count) {
                                    windowStart = position
                                    windowLen = n
                                    return@block window.copyOfRange(0, count)
                                }
                                windowLen = 0
                                val result = ByteArray(count)
                                window.copyInto(result, 0, 0, n)
                                var done = n
                                while (done < count) {
                                    val extra = readWithRetry(holder, position + done, result, done, count - done)
                                    if (extra <= 0) throw IOException("SMB 索引提前结束")
                                    done += extra
                                }
                                return@block result
                            }
                            val bytes = ByteArray(count)
                            var done = 0
                            while (done < count) {
                                val n = readWithRetry(holder, position + done, bytes, done, count - done)
                                if (n <= 0) throw IOException("SMB 索引提前结束")
                                done += n
                            }
                            bytes
                        }
                    } finally {
                        holder[0]?.let { releaseHandle(it, broken = false) }
                    }
                }

                @SuppressLint("SyntheticAccessor") // 输入流通过所属远程流的私有句柄池进行读取和释放。
                override fun openAt(byteOffset: Long): InputStream {
                    require(byteOffset >= 0)
                    val holder = arrayOf<PooledHandle?>(acquireHandle())
                    return object : InputStream() {
                        private var position = byteOffset
                        private val one = ByteArray(1)
                        private var streamClosed = false
                        private var chunk = ByteArray(INITIAL_STREAM_CHUNK_BYTES)
                        private var chunkOffset = 0
                        private var chunkLimit = 0
                        private var nextChunkBytes = INITIAL_STREAM_CHUNK_BYTES

                        override fun read(): Int = if (read(one, 0, 1) == 1) one[0].toUByte().toInt() else -1

                        override fun read(
                            bytes: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int {
                            if (length == 0) return 0
                            return synchronized(holder) {
                                if (streamClosed) throw IOException("SMB 读取流已关闭")
                                if (chunkOffset >= chunkLimit) {
                                    val target =
                                        if (totalLengthBytes > position) {
                                            minOf(nextChunkBytes.toLong(), totalLengthBytes - position).toInt().coerceAtLeast(1)
                                        } else {
                                            INITIAL_STREAM_CHUNK_BYTES
                                        }
                                    if (chunk.size < target) chunk = ByteArray(target)
                                    val fetched = readWithRetry(holder, position, chunk, 0, target)
                                    if (fetched <= 0) return@synchronized -1
                                    position += fetched
                                    chunkOffset = 0
                                    chunkLimit = fetched
                                    if (nextChunkBytes < RANGE_PREFETCH_BYTES) {
                                        nextChunkBytes = minOf(RANGE_PREFETCH_BYTES, nextChunkBytes * PREFETCH_GROWTH_FACTOR)
                                    }
                                }
                                val count = minOf(length, chunkLimit - chunkOffset)
                                chunk.copyInto(bytes, offset, chunkOffset, chunkOffset + count)
                                chunkOffset += count
                                count
                            }
                        }

                        override fun close() {
                            val entry =
                                synchronized(holder) {
                                    streamClosed = true
                                    holder[0].also { holder[0] = null }
                                }
                            if (entry != null) releaseHandle(entry, broken = false)
                        }
                    }
                }

                override fun close() {
                    closed = true
                    val drained =
                        synchronized(lock) {
                            idle.toList().also { idle.clear() }
                        }
                    drained.forEach { it.close() }
                }
            }

        /** 控制同一远程流复用句柄池大小、SMB 读取缓冲上限、重连初始读取块与顺序预读窗口上限。 */
        private companion object {
            const val MAX_IDLE_HANDLES = 4
            const val SMB_READ_BUFFER_BYTES = 4 * 1024 * 1024
            const val INITIAL_STREAM_CHUNK_BYTES = 256 * 1024
            const val RANGE_PREFETCH_BYTES = 2 * 1024 * 1024
        }
    }

/**
 * 将 SMB 会话认证阶段抛出的运行时异常归类为认证失败或底层传输异常。
 *
 * @param failure SMBJ 在建立会话期间抛出的运行时异常。
 * @return 供上层展示对应提示的 [AuthenticationRequired] 或传输 [IOException]。
 */
internal fun classifySmbSessionFailure(failure: SMBRuntimeException): IOException =
    when {
        failure is SMB2GuestSigningRequiredException -> AuthenticationRequired(cause = failure)
        failure.cause is IOException -> failure.cause as IOException
        else -> AuthenticationRequired(cause = failure)
    }

/**
 * 将 SMB 共享访问阶段抛出的运行时异常归类为认证失败或连接异常，避免直接落入通用失败提示。
 *
 * @param failure SMBJ 在共享连接与读写期间抛出的运行时异常。
 * @return 供上层识别的 [AuthenticationRequired] 或 [IOException]。
 */
internal fun classifySmbRuntimeFailure(failure: SMBRuntimeException): IOException =
    when {
        failure is SMB2GuestSigningRequiredException -> AuthenticationRequired(cause = failure)
        failure.cause is IOException -> failure.cause as IOException
        else -> IOException("SMB 协议通信异常", failure)
    }
