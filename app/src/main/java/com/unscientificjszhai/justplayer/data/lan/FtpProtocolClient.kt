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
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.inject.Inject

private const val CONNECT_TIMEOUT_MS = 4_000
private const val CONTROL_TIMEOUT_MS = 8_000
private val DATA_TIMEOUT = Duration.ofSeconds(10)
private const val MAX_SEQUENTIAL_SKIP_BYTES = 48 * 1024L
private const val MLSX_BASIC_TIME_LENGTH = 14
private const val MLSX_MILLIS_DIGITS = 3
private val MLSX_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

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
                    connectTimeout = CONNECT_TIMEOUT_MS
                    defaultTimeout = CONTROL_TIMEOUT_MS
                    dataTimeout = DATA_TIMEOUT
                    controlEncoding = "UTF-8"
                }
            var ready = false
            try {
                ftp.connect(server.host, server.port)
                if (!FTPReply.isPositiveCompletion(ftp.replyCode)) throw ShareUnavailable("FTP 服务暂不可用")
                ftp.authenticate(server, credentials)
                ftp.configureTransfers()
                ready = true
                return ftp
            } catch (failure: IOException) {
                throw if (ftp.replyCode == FTPReply.SERVICE_NOT_AVAILABLE) ShareUnavailable("FTP 服务暂不可用") else failure
            } finally {
                if (!ready && ftp.isConnected) runCatching { ftp.disconnect() }
            }
        }

        private fun FTPClient.configureTransfers() {
            enterLocalPassiveMode()
            sendCommand("OPTS", "UTF8 ON")
            if (!setFileType(FTP.BINARY_FILE_TYPE)) throw ShareUnavailable("FTP 不支持二进制传输")
        }

        private fun FTPClient.authenticate(
            server: LanServerConfig,
            credentials: LanCredentials?,
        ) {
            if (!server.anonymousAccess && credentials == null) throw AuthenticationRequired()
            if (login(credentials?.username ?: "anonymous", credentials?.password ?: "anonymous@")) return
            throw when (replyCode) {
                FTPReply.NOT_LOGGED_IN, FTPReply.NEED_ACCOUNT -> AuthenticationRequired()
                else -> ShareUnavailable("FTP 服务器当前不能登录")
            }
        }

        private fun path(
            server: LanServerConfig,
            relative: String,
        ) = (cleanPath(server.shareOrBasePath) + cleanPath(relative)).joinToString("/", prefix = "/")

        private fun FTPClient.readFile(target: String): InputStream =
            retrieveFileStream(target) ?: when (replyCode) {
                FTPReply.NOT_LOGGED_IN, FTPReply.NEED_ACCOUNT -> throw AuthenticationRequired()
                else -> throw IOException("FTP 无法读取文件")
            }

        private fun FTPClient.finishTransfer(): Boolean {
            completePendingCommand()
            // 提前关闭 RETR 可能同时收到 426 和 226，读到 NOOP 的 200 后才可复用控制连接。
            val reply = noop()
            return (if (reply == FTPReply.CLOSING_DATA_CONNECTION) this.reply else reply) == FTPReply.COMMAND_OK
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
                    val modified = entry.timestamp?.timeInMillis ?: 0L
                    val created = parseFtpMlsxCreateTime(entry.rawListing) ?: modified
                    LanRemoteNode(child, entry.name, entry.isDirectory, entry.size, modified, created)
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
            var prepared = false
            val canSeek =
                try {
                    val supported =
                        initialSession.hasFeature("REST", "STREAM") ||
                            initialSession.sendCommand("REST", "0") == FTPReply.FILE_ACTION_PENDING
                    initialSession.restartOffset = 0L
                    prepared = true
                    supported
                } finally {
                    if (!prepared) runCatching { initialSession.disconnect() }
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
                            !closed && session.isConnected && session.finishTransfer()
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
                    return withRetry { session ->
                        session.restartOffset = byteOffset
                        val bytes = ByteArray(count)
                        val input = session.readFile(target)
                        var complete = false
                        try {
                            DataInputStream(input).readFully(bytes)
                            complete = true
                        } finally {
                            if (!complete) runCatching { input.close() }
                        }
                        recycleSession(session, input)
                        bytes
                    }
                }

                private fun <T> withRetry(read: (FTPClient) -> T): T {
                    var lastFailure: Exception? = null
                    var retriesLeft = 1
                    while (retriesLeft >= 0) {
                        val (session, reused) = acquireSession()
                        var succeeded = false
                        lastFailure =
                            try {
                                val value = read(session)
                                succeeded = true
                                return value
                            } catch (failure: AuthenticationRequired) {
                                throw failure
                            } catch (failure: IOException) {
                                failure
                            } catch (failure: IllegalArgumentException) {
                                // Commons Net 可能将无效的服务端响应作为解析异常返回。
                                failure
                            } catch (failure: StringIndexOutOfBoundsException) {
                                failure
                            } finally {
                                if (!succeeded) runCatching { session.disconnect() }
                            }
                        if (!reused || closed) break
                        retriesLeft--
                    }
                    throw checkNotNull(lastFailure)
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
                            if (input == null || ahead !in 0L..minOf(MAX_SEQUENTIAL_SKIP_BYTES, skipBudget)) {
                                if (input != null) {
                                    input?.close()
                                    if (!session.finishTransfer()) throw IOException("FTP 无法继续按区间读取")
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
                    return withRetry { session ->
                        session.restartOffset = byteOffset
                        val input = session.readFile(target)
                        object : FilterInputStream(input) {
                            private var streamClosed = false

                            override fun close() {
                                if (streamClosed) return
                                streamClosed = true
                                recycleSession(session, `in`)
                            }
                        }
                    }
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

/**
 * 从 RFC 3659 MLSx 目录行中解析 `create=` 创建时间戳（UTC）。
 *
 * @param rawListing FTP 服务端返回的原始目录条目行。
 * @return 解析成功的毫秒时间戳；条目不含有效 `create=` 属性时为空。
 */
internal fun parseFtpMlsxCreateTime(rawListing: String?): Long? {
    val rawValue =
        rawListing
            ?.takeIf(String::isNotBlank)
            ?.substringBefore(' ', "")
            ?.split(';')
            ?.firstOrNull { it.startsWith("create=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.trim()
            ?.takeIf { it.length >= MLSX_BASIC_TIME_LENGTH }
            ?: return null
    val basePart = rawValue.take(MLSX_BASIC_TIME_LENGTH)
    if (!basePart.all(Char::isDigit)) return null
    val baseMillis =
        runCatching {
            LocalDateTime.parse(basePart, MLSX_TIME_FORMATTER).toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull() ?: return null
    val fractionPart = rawValue.substringAfter('.', "")
    val extraMillis =
        if (fractionPart.isNotEmpty() && fractionPart.all(Char::isDigit)) {
            fractionPart.padEnd(MLSX_MILLIS_DIGITS, '0').take(MLSX_MILLIS_DIGITS).toLongOrNull() ?: 0L
        } else {
            0L
        }
    return (baseMillis + extraMillis).takeIf { it > 0L }
}
