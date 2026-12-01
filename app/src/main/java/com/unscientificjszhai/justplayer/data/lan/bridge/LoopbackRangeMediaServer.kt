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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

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

    // 使用并发线程池处理客户端连接，避免 LibVLC 并发读取 MP4 尾部 moov 原子时发生单线程死锁
    private val connectionPool: ExecutorService =
        Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "JustPlayer-LoopbackBridge").apply { isDaemon = true }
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
            socket.soTimeout = 15_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream(), STREAM_BUFFER_SIZE)

            val requestLine = readHttpLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val rawPath = parts[1].substringBefore('?')

            val headers = mutableMapOf<String, String>()
            var headerBytes = 0
            while (true) {
                val line = readHttpLine(input) ?: break
                if (line.isEmpty()) break
                headerBytes += line.length + 2
                if (headerBytes > 32768) return
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] = line.substring(idx + 1).trim()
                }
            }

            if (method != "GET" && method != "HEAD") {
                writeSimpleResponse(output, "405 Method Not Allowed", "Method Not Allowed")
                return
            }

            val token =
                rawPath.removePrefix("/stream/").takeIf {
                    rawPath.startsWith("/stream/") && it.isNotBlank() && !it.contains('/')
                }
            val session = token?.let { sessions[it] }
            if (session == null || session.revoked.get()) {
                writeSimpleResponse(output, "403 Forbidden", "Forbidden")
                return
            }

            matchedSession = session
            session.activeSockets.add(socket)
            if (session.revoked.get()) return
            readRemote { session.streamProvider() }.use { remoteStream ->
                serveStream(method, headers["range"], session.mimeType, remoteStream, session, output)
            }
        } catch (_: SocketException) {
            // Seek 切换取消旧连接时的正常流控关闭
        } catch (_: IOException) {
            // 远端网络中断交由上层播放器转换至可恢复错误态
        } catch (failure: RuntimeException) {
            // SMBJ 的关闭操作也可能抛出未受检异常，例如播放器已取消该请求时。
            if (!isClosed.get() && matchedSession?.revoked?.get() == false) onReadFailure(failure)
        } finally {
            matchedSession?.activeSockets?.remove(socket)
            runCatching { socket.close() }
        }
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
            if (totalLen >= 0L) sb.append("Content-Range: bytes */$totalLen\r\n")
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

        if (startPart.isEmpty()) {
            val suffix = endPart.toLongOrNull() ?: return null
            if (suffix <= 0L || totalLength <= 0L) return null
            return (totalLength - suffix).coerceAtLeast(0L) to (totalLength - 1L)
        }
        val start = startPart.toLongOrNull() ?: return null
        if (start < 0L || (totalLength > 0L && start >= totalLength)) return null
        if (endPart.isEmpty()) {
            return start to (if (totalLength > 0L) totalLength - 1L else null)
        }
        val end = endPart.toLongOrNull() ?: return null
        if (end < start) return null
        return start to (if (totalLength > 0L) min(end, totalLength - 1L) else end)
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
            while ((length < 0 || delivered < length) && !session.revoked.get() && !isClosed.get()) {
                val count =
                    try {
                        val upstream = source ?: remote.openAt(start + delivered).also { source = it }
                        val wanted = if (length < 0) buffer.size else minOf(buffer.size.toLong(), length - delivered).toInt()
                        val read = upstream.read(buffer, 0, wanted)
                        if (read < 0 && length >= 0) throw java.io.EOFException()
                        read
                    } catch (failure: Exception) {
                        runCatching { source?.close() }
                        source = null
                        if (session.revoked.get() || isClosed.get()) return
                        if (remote.isExactSeekSupported && retries < 2) {
                            retries++
                            continue
                        }
                        onReadFailure(failure)
                        throw IOException("共享服务器读取失败", failure)
                    }
                if (count < 0) break
                // 写入已取消的 VLC 连接会失败，这不代表远端共享中断。
                output.write(buffer, 0, count)
                delivered += count
            }
            output.flush()
        } finally {
            runCatching { source?.close() }
        }
    }

    private inline fun <T> readRemote(block: () -> T): T =
        try {
            block()
        } catch (failure: Exception) {
            if (!isClosed.get()) onReadFailure(failure)
            throw IOException("共享服务器读取失败", failure)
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
                if (bos.size() > 8192) throw IOException("HTTP 请求头超长")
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

    /** 撤销所有会话，关闭监听套接字并停止接收新的客户端任务。 */
    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        sessions.keys.toList().forEach { revokeSession(it) }
        runCatching { serverSocket.close() }
        connectionPool.shutdown()
    }

    /** 定义转发远端媒体字节时的缓冲区大小。 */
    private companion object {
        const val STREAM_BUFFER_SIZE = 64 * 1024
    }
}
