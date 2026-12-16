package com.unscientificjszhai.justplayer.data.lan.bridge

import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

private const val CLIENT_READ_TIMEOUT_MS = 15_000
private const val DEFAULT_TEST_AWAIT_CLOSE_MS = 5_000L
private const val LOOPBACK_BRIDGE_THREAD_NAME = "JustPlayer-LoopbackBridge"
private const val MAX_REQUEST_HEADER_BYTES = 32 * 1024
private const val MAX_REQUEST_LINE_BYTES = 8 * 1024

/**
 * 回环播放器请求中与媒体转发相关的字段。
 *
 * @property method HTTP 方法。
 * @property path 去除查询字符串后的请求路径。
 * @property range 媒体字节范围请求头，省略时访问整个媒体。
 */
private data class MediaRequest(
    val method: String,
    val path: String,
    val range: String?,
)

/**
 * 监听 IPv4 回环地址，将局域网文件的字节流以支持 HTTP Range 的会话地址提供给播放器。
 *
 * @param onReadFailure 远端文件打开或读取失败时通知播放层的回调。
 */
class LoopbackRangeMediaServer(
    private val onReadFailure: (Exception) -> Unit = {},
) : Closeable {
    /**
     * 保存播放器访问和撤销同一回环会话所用的信息。
     *
     * @property sessionToken 用于撤销会话的随机令牌。
     * @property loopbackUrl 包含令牌的本机 HTTP 播放地址。
     */
    data class SessionHandle(
        val sessionToken: String,
        val loopbackUrl: String,
    )

    /**
     * 跟踪一次已注册的远程媒体会话及仍在读取它的连接。
     *
     * @property token 会话路径中用于校验访问的随机令牌。
     * @property mimeType 媒体响应的内容类型。
     * @property streamProvider 为每个 HTTP 请求打开远端媒体流的工厂。
     * @property revoked 会话是否已撤销的线程安全标记。
     * @property activeSockets 撤销会话时需要关闭的活动客户端连接。
     */
    private data class RegisteredSession(
        val token: String,
        val mimeType: String,
        val streamProvider: () -> RandomAccessRemoteStream,
        val revoked: AtomicBoolean = AtomicBoolean(false),
        val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet(),
    )

    private val secureRandom = SecureRandom()
    private val sessions = ConcurrentHashMap<String, RegisteredSession>()
    private val isClosed = AtomicBoolean(false)

    // 显式绑定 IPv4 127.0.0.1，规避 Android 15+ getLoopbackAddress() 返回 ::1 导致连接被拒
    private val serverSocket = ServerSocket(0, 64, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))

    // 使用并发线程池处理客户端连接，避免播放器并发读取 MP4 尾部 moov 原子时发生单线程死锁
    private val connectionPool: ExecutorService =
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, LOOPBACK_BRIDGE_THREAD_NAME).apply { isDaemon = true }
        }

    val port: Int get() = serverSocket.localPort

    init {
        connectionPool.execute { acceptLoop() }
    }

    /**
     * 为远端媒体分配随机令牌和本机播放地址。
     *
     * @param mimeType 写入响应头的媒体类型。
     * @param streamProvider 为单个客户端请求创建远程流的工厂。
     * @return 包含播放地址和撤销令牌的会话句柄。
     */
    fun registerSession(
        mimeType: String = "application/octet-stream",
        streamProvider: () -> RandomAccessRemoteStream,
    ): SessionHandle {
        check(!isClosed.get()) { "LoopbackRangeMediaServer 已关闭" }
        val tokenBytes = ByteArray(32)
        secureRandom.nextBytes(tokenBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        sessions[token] = RegisteredSession(token = token, mimeType = mimeType, streamProvider = streamProvider)
        return SessionHandle(token, "http://127.0.0.1:$port/stream/$token")
    }

    /**
     * 移除指定令牌并关闭仍在使用该会话的连接。
     *
     * @param sessionToken 注册会话时返回的令牌。
     */
    fun revokeSession(sessionToken: String) {
        val removed = sessions.remove(sessionToken) ?: return
        removed.revoked.set(true)
        removed.activeSockets.forEach { runCatching { it.close() } }
        removed.activeSockets.clear()
    }

    private fun acceptLoop() {
        while (!isClosed.get()) {
            val client =
                try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    continue
                }
            try {
                connectionPool.execute { handleClientConnection(client) }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                client.close()
                return
            }
        }
    }

    private fun handleClientConnection(socket: Socket) {
        var matchedSession: RegisteredSession? = null
        try {
            socket.soTimeout = CLIENT_READ_TIMEOUT_MS
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream(), STREAM_BUFFER_SIZE)

            val request = readRequest(input) ?: return
            if (request.method != "GET" && request.method != "HEAD") {
                writeSimpleResponse(output, "405 Method Not Allowed", "Method Not Allowed")
                return
            }

            val token =
                request.path.removePrefix("/stream/").takeIf {
                    request.path.startsWith("/stream/") && it.isNotBlank() && !it.contains('/')
                }
            val session = token?.let { sessions[it] }
            if (session == null || session.revoked.get()) {
                writeSimpleResponse(output, "403 Forbidden", "Forbidden")
                return
            }

            matchedSession = session
            session.activeSockets.add(socket)
            if (session.revoked.get()) return
            val stream = readRemote(recover = { throw remoteFailure(it) }) { session.streamProvider() }
            readRemote(
                recover = { failure ->
                    if (failure !is RuntimeException) throw failure
                    // 协议实现关闭已取消的远端流时也可能抛出未受检异常。
                    if (!isClosed.get() && !session.revoked.get()) onReadFailure(failure)
                },
            ) {
                stream.use { remoteStream ->
                    serveStream(request.method, request.range, session.mimeType, remoteStream, session, output)
                }
            }
        } catch (_: SocketException) {
            // Seek 切换取消旧连接时的正常流控关闭
        } catch (_: IOException) {
            // 远端网络中断交由上层播放器转换至可恢复错误态
        } finally {
            matchedSession?.activeSockets?.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun readRequest(input: InputStream): MediaRequest? {
        val parts = readHttpLine(input)?.split(' ') ?: return null
        if (parts.size < 2) return null
        var headerBytes = 0
        var range: String? = null
        while (true) {
            val line = readHttpLine(input)?.takeUnless(String::isEmpty) ?: break
            headerBytes += line.length + 2
            if (headerBytes > MAX_REQUEST_HEADER_BYTES) return null
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("range", ignoreCase = true)) {
                range = line.substring(colon + 1).trim()
            }
        }
        return MediaRequest(parts[0].uppercase(Locale.ROOT), parts[1].substringBefore('?'), range)
    }

    private fun serveStream(
        method: String,
        rangeHeader: String?,
        mimeType: String,
        remoteStream: RandomAccessRemoteStream,
        session: RegisteredSession,
        output: OutputStream,
    ) {
        val totalLen = remoteStream.totalLengthBytes
        val seekable = remoteStream.isExactSeekSupported && totalLen >= 0

        // 不支持随机定位的受限流（如无 REST 的 FTP）：返回 200 OK 且不附带 Accept-Ranges
        if (!seekable || rangeHeader.isNullOrBlank()) {
            val sb = StringBuilder("HTTP/1.1 200 OK\r\nContent-Type: $mimeType\r\n")
            if (seekable) sb.append("Accept-Ranges: bytes\r\n")
            if (totalLen >= 0L) sb.append("Content-Length: $totalLen\r\n")
            sb.append("Connection: close\r\n\r\n")
            output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
            output.flush()
            if (method == "GET") {
                copyBytes(remoteStream, 0L, totalLen, output, session)
            }
            return
        }

        val range = parseByteRange(rangeHeader, totalLen)
        if (range == null) {
            val sb = StringBuilder("HTTP/1.1 416 Range Not Satisfiable\r\n")
            sb.append("Content-Range: bytes */$totalLen\r\n")
            sb.append("Connection: close\r\n\r\n")
            output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
            output.flush()
            return
        }

        val (start, endInclusive) = range
        val contentLen = if (endInclusive != null) endInclusive - start + 1L else -1L
        val sb = StringBuilder("HTTP/1.1 206 Partial Content\r\nContent-Type: $mimeType\r\nAccept-Ranges: bytes\r\n")
        if (endInclusive != null && totalLen > 0L) {
            sb.append("Content-Range: bytes $start-$endInclusive/$totalLen\r\n")
            sb.append("Content-Length: $contentLen\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        output.flush()

        if (method == "GET") {
            copyBytes(remoteStream, start, contentLen, output, session)
        }
    }

    private fun parseByteRange(
        rangeHeader: String,
        totalLength: Long,
    ): Pair<Long, Long?>? {
        if (totalLength == 0L) return null
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
        val spec = trimmed.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()
        return if (startPart.isEmpty()) {
            parseSuffixRange(endPart, totalLength)
        } else {
            parseAbsoluteRange(startPart, endPart, totalLength)
        }
    }

    private fun parseSuffixRange(
        endPart: String,
        totalLength: Long,
    ): Pair<Long, Long>? {
        val suffix = endPart.toLongOrNull() ?: return null
        if (suffix <= 0L || totalLength <= 0L) return null
        return (totalLength - suffix).coerceAtLeast(0L) to (totalLength - 1L)
    }

    private fun parseAbsoluteRange(
        startPart: String,
        endPart: String,
        totalLength: Long,
    ): Pair<Long, Long?>? {
        val start = startPart.toLongOrNull() ?: return null
        if (start < 0L || totalLength in 1..start) return null
        val last = if (totalLength > 0L) totalLength - 1 else null
        return if (endPart.isEmpty()) {
            start to last
        } else {
            endPart.toLongOrNull()?.takeIf { it >= start }?.let { end -> start to (last?.let { min(it, end) } ?: end) }
        }
    }

    private fun copyBytes(
        remote: RandomAccessRemoteStream,
        start: Long,
        length: Long,
        output: OutputStream,
        session: RegisteredSession,
    ) {
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
        var delivered = 0L
        var retries = 0
        var source: InputStream? = null
        try {
            while ((length !in 0..delivered) && !session.revoked.get() && !isClosed.get()) {
                val count =
                    readRemote(
                        recover = { failure ->
                            runCatching { source?.close() }
                            source = null
                            if (session.revoked.get() || isClosed.get()) return
                            if (remote.isExactSeekSupported && retries < 2) {
                                retries++
                                continue
                            }
                            throw remoteFailure(failure)
                        },
                    ) {
                        val upstream = source ?: remote.openAt(start + delivered).also { source = it }
                        val wanted = if (length < 0) buffer.size else minOf(buffer.size.toLong(), length - delivered).toInt()
                        val read = upstream.read(buffer, 0, wanted)
                        if (read < 0 && length >= 0) throw java.io.EOFException()
                        read
                    }
                if (count < 0) break
                // 写入已取消的播放器连接会失败，这不代表远端共享中断。
                output.write(buffer, 0, count)
                delivered += count
            }
            output.flush()
        } finally {
            runCatching { source?.close() }
        }
    }

    // 远端流由多个协议实现提供。集中处理读取失败，再由调用点决定重试或停止。
    @Suppress("TooGenericExceptionCaught")
    private inline fun <T> readRemote(
        recover: (Exception) -> T,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (failure: Exception) {
            recover(failure)
        }

    private fun remoteFailure(failure: Exception): IOException {
        if (!isClosed.get()) onReadFailure(failure)
        return IOException("共享服务器读取失败", failure)
    }

    private fun readHttpLine(input: InputStream): String? {
        val bos = java.io.ByteArrayOutputStream(128)
        var seen = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (seen) bos.toString(StandardCharsets.US_ASCII.name()) else null
            seen = true
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                bos.write(b)
                if (bos.size() > MAX_REQUEST_LINE_BYTES) throw IOException("HTTP 请求头超长")
            }
        }
        return bos.toString(StandardCharsets.US_ASCII.name())
    }

    private fun writeSimpleResponse(
        output: OutputStream,
        status: String,
        body: String,
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val hdr =
            "HTTP/1.1 $status\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    /** 撤销所有会话，关闭监听套接字并停止接收新的客户端任务，不阻塞等待可能正阻塞于远端读取的工作线程。 */
    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        runCatching { serverSocket.close() }
        sessions.keys.toList().forEach { revokeSession(it) }
        connectionPool.shutdown()
    }

    /**
     * 等待已发起关闭的回环桥工作线程池彻底退出，仅供测试在销毁外层模拟服务端前同步收尾。
     *
     * @param timeoutMs 最长等待时间，单位为毫秒。
     * @return 线程池在时限内完全终止时为真。
     */
    internal fun awaitTerminationForTest(timeoutMs: Long = DEFAULT_TEST_AWAIT_CLOSE_MS): Boolean {
        check(isClosed.get()) { "调用 awaitTerminationForTest 前必须先关闭 LoopbackRangeMediaServer" }
        return connectionPool.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** 定义转发远端媒体字节时的缓冲区大小，与分块缓存的 256 KB 块粒度对齐。 */
    private companion object {
        const val STREAM_BUFFER_SIZE = 256 * 1024
    }
}
