package com.unscientificjszhai.justplayer.data.lan

import android.annotation.SuppressLint
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPReply
import java.io.DataInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import javax.inject.Inject

/** 使用 FTP 列举目录并在服务端支持 REST 时按偏移读取视频。 */
class FtpProtocolClient
    @Inject
    constructor() : LanProtocolClient {
        private fun connect(
            server: LanServerConfig,
            credentials: LanCredentials?,
        ): FTPClient {
            val ftp =
                FTPClient().apply {
                    connectTimeout = 4_000
                    defaultTimeout = 8_000
                    dataTimeout = Duration.ofSeconds(10)
                    controlEncoding = "UTF-8"
                }
            try {
                ftp.connect(server.host, server.port)
                if (!FTPReply.isPositiveCompletion(ftp.replyCode)) throw ShareUnavailable("FTP 服务暂不可用")
                if (!server.anonymousAccess && credentials == null) throw AuthenticationRequired()
                val user = credentials?.username ?: "anonymous"
                val password = credentials?.password ?: "anonymous@"
                if (!ftp.login(user, password)) {
                    if (ftp.replyCode == 530 || ftp.replyCode == 332) throw AuthenticationRequired()
                    throw ShareUnavailable("FTP 服务器当前不能登录")
                }
                ftp.enterLocalPassiveMode()
                ftp.sendCommand("OPTS", "UTF8 ON")
                if (!ftp.setFileType(FTP.BINARY_FILE_TYPE)) throw ShareUnavailable("FTP 不支持二进制传输")
                return ftp
            } catch (e: Exception) {
                val unavailable = ftp.replyCode == 421
                if (ftp.isConnected) ftp.disconnect()
                if (unavailable) throw ShareUnavailable("FTP 服务暂不可用")
                throw e
            }
        }

        private fun path(
            server: LanServerConfig,
            relative: String,
        ) = (cleanPath(server.shareOrBasePath) + cleanPath(relative)).joinToString("/", prefix = "/")

        private fun FTPClient.readFile(target: String): InputStream =
            retrieveFileStream(target) ?: when (replyCode) {
                530, 332 -> throw AuthenticationRequired()
                else -> throw IOException("FTP 无法读取文件")
            }

        override fun probeEndpoint(
            server: LanServerConfig,
            credentials: LanCredentials?,
        ) {
            val ftp = connect(server, credentials)
            try {
                if (!ftp.changeWorkingDirectory(path(server, ""))) throw ShareUnavailable("无法进入 FTP 目录")
            } finally {
                ftp.disconnect()
            }
        }

        /**
         * 登录 FTP 服务器并列出配置根目录下的直接子项。
         *
         * @param server 连接参数和共享根路径。
         * @param credentials 可选的 FTP 登录凭据。
         * @param relativePath 相对配置根路径的目录。
         * @return 可用于继续浏览和打开文件的目录项。
         */
        override fun list(
            server: LanServerConfig,
            credentials: LanCredentials?,
            relativePath: String,
        ): List<LanRemoteNode> {
            val ftp = connect(server, credentials)
            try {
                val target = path(server, relativePath)
                if (!ftp.changeWorkingDirectory(target)) throw ShareUnavailable("无法进入 FTP 目录")
                val entries = if (ftp.hasFeature("MLST")) ftp.mlistDir() else ftp.listFiles()
                if (!FTPReply.isPositiveCompletion(ftp.replyCode)) throw ShareUnavailable("无法列出 FTP 目录")
                return entries.mapNotNull { entry ->
                    val child = childPath(relativePath, entry.name) ?: return@mapNotNull null
                    LanRemoteNode(child, entry.name, entry.isDirectory, entry.size, entry.timestamp?.timeInMillis ?: 0)
                }
            } finally {
                ftp.disconnect()
            }
        }

        /**
         * 探测 FTP 重启偏移能力，为文件提供复用控制连接的下载与随机读取流。
         *
         * @param server FTP 服务器配置。
         * @param credentials 可选的 FTP 登录凭据。
         * @param file 要打开的远端文件。
         * @return 带长度和精确定位能力说明的远程媒体流。
         */
        @SuppressLint("SyntheticAccessor") // 区间读取与连接池回调复用客户端的私有 FTP 连接辅助方法。
        override fun open(
            server: LanServerConfig,
            credentials: LanCredentials?,
            file: LanRemoteNode,
        ): RandomAccessRemoteStream {
            val target = path(server, file.relativePath)
            val initialSession = connect(server, credentials)
            val canSeek =
                try {
                    val supported =
                        initialSession.hasFeature("REST", "STREAM") || initialSession.sendCommand("REST", "0") == 350
                    initialSession.restartOffset = 0L
                    supported
                } catch (failure: Exception) {
                    runCatching { initialSession.disconnect() }
                    throw failure
                }
            return object : RandomAccessRemoteStream {
                override val totalLengthBytes = file.sizeBytes
                override val isExactSeekSupported = canSeek
                private val poolLock = Any()
                private val idle = ArrayDeque<FTPClient>().apply { addLast(initialSession) }

                @Volatile
                private var closed = false

                private fun acquireSession(): Pair<FTPClient, Boolean> {
                    synchronized(poolLock) {
                        if (closed) throw IOException("FTP 远程流已关闭")
                        while (idle.isNotEmpty()) {
                            val candidate = idle.removeLast()
                            if (candidate.isConnected) return candidate to true
                            runCatching { candidate.disconnect() }
                        }
                    }
                    val fresh = connect(server, credentials)
                    if (synchronized(poolLock) { closed }) {
                        runCatching { fresh.disconnect() }
                        throw IOException("FTP 远程流已关闭")
                    }
                    return fresh to false
                }

                private fun recycleSession(
                    session: FTPClient,
                    dataStream: InputStream?,
                ) {
                    val reusable =
                        try {
                            dataStream?.close()
                            if (closed || !session.isConnected) {
                                false
                            } else {
                                session.completePendingCommand()
                                // 提前关闭 RETR 后部分服务会同时返回 426 和 226；等到 NOOP 的 200 后才能安全复用控制流。
                                var reply = session.noop()
                                if (reply == 226) reply = session.reply
                                reply == 200
                            }
                        } catch (_: Exception) {
                            false
                        }
                    if (!reusable) {
                        runCatching { session.disconnect() }
                        return
                    }
                    val kept =
                        synchronized(poolLock) {
                            if (!closed && idle.size < MAX_IDLE_SESSIONS) {
                                session.restartOffset = 0L
                                idle.addLast(session)
                                true
                            } else {
                                false
                            }
                        }
                    if (!kept) runCatching { session.disconnect() }
                }

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray {
                    require(count >= 0 && byteOffset >= 0 && (byteOffset == 0L || canSeek))
                    if (count == 0) return ByteArray(0)
                    for (attempt in 0..1) {
                        val (session, reused) = acquireSession()
                        var input: InputStream? = null
                        try {
                            session.restartOffset = byteOffset
                            val raw = session.readFile(target)
                            input = raw
                            val bytes = ByteArray(count)
                            DataInputStream(raw).readFully(bytes)
                            recycleSession(session, raw)
                            return bytes
                        } catch (failure: Exception) {
                            runCatching { input?.close() }
                            runCatching { session.disconnect() }
                            if (!reused || attempt == 1 || closed || failure is AuthenticationRequired) throw failure
                        }
                    }
                    throw IOException("FTP 区间读取失败")
                }

                override fun <T> withRangeReader(block: ((Long, Int) -> ByteArray) -> T): T {
                    var ftp: FTPClient? = null
                    var input: DataInputStream? = null
                    var position = 0L
                    var skipBudget = 5L * 1024 * 1024
                    try {
                        return block { offset, count ->
                            val session = ftp ?: acquireSession().first.also { ftp = it }
                            val ahead = offset - position
                            if (input == null || ahead !in 0L..minOf(48 * 1024L, skipBudget)) {
                                if (input != null) {
                                    input?.close()
                                    session.completePendingCommand()
                                    // 提前关闭 RETR 后部分服务会同时返回 426 和 226；等到 NOOP 的 200 后才能复用控制流。
                                    var reply = session.noop()
                                    if (reply == 226) reply = session.reply
                                    if (reply != 200) throw IOException("FTP 无法继续按区间读取")
                                }
                                session.restartOffset = offset
                                input = DataInputStream(session.readFile(target))
                            } else {
                                var left = ahead
                                while (left > 0) {
                                    val skipped = input.skip(left)
                                    if (skipped <= 0) throw IOException("FTP 索引提前结束")
                                    left -= skipped
                                }
                                skipBudget -= ahead
                            }
                            ByteArray(count).also {
                                input.readFully(it)
                                position = offset + count
                            }
                        }
                    } finally {
                        val session = ftp
                        if (session != null) {
                            recycleSession(session, input)
                        } else {
                            runCatching { input?.close() }
                        }
                    }
                }

                override fun openAt(byteOffset: Long): InputStream {
                    require(byteOffset >= 0 && (byteOffset == 0L || canSeek))
                    for (attempt in 0..1) {
                        val (session, reused) = acquireSession()
                        try {
                            session.restartOffset = byteOffset
                            val input = session.readFile(target)
                            return object : FilterInputStream(input) {
                                private var streamClosed = false

                                override fun close() {
                                    if (streamClosed) return
                                    streamClosed = true
                                    recycleSession(session, `in`)
                                }
                            }
                        } catch (failure: Exception) {
                            runCatching { session.disconnect() }
                            if (!reused || attempt == 1 || closed || failure is AuthenticationRequired) throw failure
                        }
                    }
                    throw IOException("FTP 无法打开文件流")
                }

                override fun close() {
                    closed = true
                    val drained =
                        synchronized(poolLock) {
                            idle.toList().also { idle.clear() }
                        }
                    drained.forEach { runCatching { it.disconnect() } }
                }
            }
        }

        /** 控制单个远端文件保留的空闲 FTP 控制连接上限。 */
        private companion object {
            const val MAX_IDLE_SESSIONS = 2
        }
    }
