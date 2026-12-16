package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.data.lan.bridge.LoopbackRangeMediaServer
import com.unscientificjszhai.justplayer.data.lan.bridge.SegmentedRemoteStreamCache
import com.unscientificjszhai.justplayer.data.lan.bridge.loopbackRequest
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** 通过本机协议端点检查服务器状态、WebDAV 目录认证和播放器实际收到的字节范围。 */
class LanProtocolBehaviorTest {
    private fun MockWebServer.startLoopback() = start(InetAddress.getByName("127.0.0.1"), 0)

    private inline fun <R> LoopbackRangeMediaServer.useAndAwaitForTest(block: (LoopbackRangeMediaServer) -> R): R =
        try {
            use(block)
        } finally {
            assertTrue("回环媒体桥工作线程未在时限内退出", awaitTerminationForTest())
        }

    private fun endpoint(
        port: Int,
        protocol: LanProtocol = LanProtocol.WEBDAV_HTTP,
    ) = LanServerConfig(displayName = "共享", protocol = protocol, host = "127.0.0.1", port = port, shareOrBasePath = "media")

    private fun probeWithResponder(
        respond: (Socket) -> Unit,
        probe: (Int) -> ProbeResult,
    ): ProbeResult =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5_000
            val executor = Executors.newSingleThreadExecutor()
            try {
                val responder = executor.submit { listener.accept().use(respond) }
                val result = probe(listener.localPort)
                responder.get(5, TimeUnit.SECONDS)
                result
            } finally {
                executor.shutdownNow()
            }
        }

    /** 使用没有已存密码的 SMB 账号探测，服务端接入后立即断开，确认无法握手时归入离线区。 */
    @Test fun smbWithoutPasswordMustReachServerBeforeReportingLoginRequired() {
        val result =
            probeWithResponder(respond = {}) { port ->
                val config = endpoint(port, LanProtocol.SMB).copy(anonymousAccess = false, username = "reader")
                SmbProtocolClient().probe(config, null)
            }
        assertTrue(result is ProbeResult.Offline)
    }

    /** FTP 服务明确返回暂不可用时，探测保留为已收到协议响应，并与需要口令区分。 */
    @Test fun ftpServiceUnavailableResponseStillIdentifiesAnOnlineServer() {
        val result =
            probeWithResponder(respond = { it.getOutputStream().write("421 Service unavailable\r\n".toByteArray()) }) { port ->
                FtpProtocolClient().probe(endpoint(port, LanProtocol.FTP), null)
            }
        assertEquals(ProbeResult.Online(AuthStatus.SHARE_UNAVAILABLE), result)
    }

    /** 探测缺失的 WebDAV 共享与要求凭据的共享，确认两台均在线且显示不同的访问状态。 */
    @Test fun webDavResponseSeparatesBrokenShareFromAuthenticationChallenge() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"private\""))
            server.startLoopback()
            val client = WebDavProtocolClient()
            assertEquals(ProbeResult.Online(AuthStatus.SHARE_UNAVAILABLE), client.probe(endpoint(server.port), null))
            assertEquals(ProbeResult.Online(AuthStatus.REQUIRED), client.probe(endpoint(server.port), null))
            server.recordedRequests(2).forEach { assertEquals("0", it.getHeader("Depth")) }
        }
    }

    /** 连续请求受 Basic 认证保护的 WebDAV 列表，确认首次质询后复用预授权头跳过后续 401 往返。 */
    @Test fun webDavCachesPreemptiveAuthorizationAfterFirstChallenge() {
        MockWebServer().use { server ->
            val xml = """<D:multistatus xmlns:D="DAV:"/>"""
            server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"media\""))
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.startLoopback()
            val client = WebDavProtocolClient()
            val config = endpoint(server.port)
            val credentials = LanCredentials("reader", "fixture")

            client.list(config, credentials, "")
            client.list(config, credentials, "movies")

            val (firstChallenge, firstAuthed, cachedHit) = server.recordedRequests(3)
            assertNull(firstChallenge.getHeader("Authorization"))
            assertTrue(firstAuthed.getHeader("Authorization")!!.startsWith("Basic "))
            assertTrue(cachedHit.getHeader("Authorization")!!.startsWith("Basic "))
            assertEquals("/media/movies/", cachedHit.path)
        }
    }

    /** 公开目录不接受密码验证；切换至受保护子目录后，在该路径完成挑战和认证。 */
    @Test fun credentialsAreVerifiedAtTheChallengingSubdirectory() {
        MockWebServer().use { server ->
            val xml = """<D:multistatus xmlns:D="DAV:"/>"""
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"private\""))
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.startLoopback()
            val client = WebDavProtocolClient()
            val config = endpoint(server.port)
            val credentials = LanCredentials("reader", "fixture")
            assertThrows(IOException::class.java) { client.verify(config, credentials) }
            client.verify(config, credentials, "season/private")
            val (publicDirectory, challenge, authenticated) = server.recordedRequests(3)
            assertEquals("/media/", publicDirectory.path)
            assertEquals("/media/season/private/", challenge.path)
            assertNull(challenge.getHeader("Authorization"))
            assertEquals(challenge.path, authenticated.path)
            assertTrue(authenticated.getHeader("Authorization")!!.startsWith("Basic "))
        }
    }

    /** WebDAV 目录缺少文件长度但 Range 响应给出真实长度时，播放器经回环桥可从尾部读取正确的范围和媒体字节。 */
    @Test fun rangeTotalRestoresSeekingWhenDirectoryDoesNotProvideFileSize() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 0-0/8").setBody("a"))
            server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 5-7/8").setBody("fgh"))
            server.startLoopback()
            val client = WebDavProtocolClient()
            val file = LanRemoteNode("clip.mp4", "clip.mp4", false, -1, 0)
            client.open(endpoint(server.port), null, file).use { remote ->
                LoopbackRangeMediaServer().useAndAwaitForTest { bridge ->
                    val url = bridge.registerSession { remote }.loopbackUrl
                    val request = loopbackRequest(url, "bytes=5-")
                    try {
                        assertEquals(206, request.responseCode)
                        assertEquals("bytes 5-7/8", request.getHeaderField("Content-Range"))
                        assertArrayEquals("fgh".toByteArray(), request.inputStream.use { it.readBytes() })
                    } finally {
                        request.disconnect()
                    }
                }
            }
        }
    }

    /** 将 WebDAV 流接入分块缓存与回环桥，确认多次有界区间定位复用同一条 Keep-Alive 连接且回退直接命中本地缓存。 */
    @Test fun webDavWithSegmentedCache_reusesKeepAliveConnectionAndServesRewindFromCache() {
        val sample = Random(42).nextBytes(1024 * 1024)
        val sequenceNumbers = CopyOnWriteArrayList<Int>()
        val requestCount = AtomicInteger()
        MockWebServer().use { server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        requestCount.incrementAndGet()
                        sequenceNumbers += request.sequenceNumber
                        val range = request.getHeader("Range").orEmpty().removePrefix("bytes=")
                        val start = range.substringBefore('-').toInt()
                        val end = range.substringAfter('-').toIntOrNull() ?: sample.lastIndex
                        val slice = sample.copyOfRange(start, end + 1)
                        return MockResponse()
                            .setResponseCode(206)
                            .addHeader("Content-Range", "bytes $start-$end/${sample.size}")
                            .setBody(Buffer().write(slice))
                    }
                }
            server.startLoopback()
            val client = WebDavProtocolClient()
            val file = LanRemoteNode("clip.mp4", "clip.mp4", false, sample.size.toLong(), 0)
            val remote = client.open(endpoint(server.port), null, file)
            SegmentedRemoteStreamCache(
                upstream = remote,
                cacheDirectory = null,
                maxMemoryBytes = 4L * 1024 * 1024,
                maxDiskBytes = 0L,
                prefetchAheadBytes = 0L,
            ).use { cached ->
                val shared =
                    object : RandomAccessRemoteStream by cached {
                        override fun close() = Unit
                    }
                LoopbackRangeMediaServer().useAndAwaitForTest { bridge ->
                    val url = bridge.registerSession { shared }.loopbackUrl

                    assertArrayEquals(sample.copyOfRange(0, 65_536), fetchRange(url, 0, 65_535))
                    assertArrayEquals(sample.copyOfRange(524_288, 589_824), fetchRange(url, 524_288, 589_823))
                    val requestsBeforeRewind = requestCount.get()

                    // 回退重读前段区间应 100% 命中缓存，不向 WebDAV 发起新请求。
                    assertArrayEquals(sample.copyOfRange(0, 65_536), fetchRange(url, 0, 65_535))
                    assertArrayEquals(sample.copyOfRange(131_072, 196_608), fetchRange(url, 131_072, 196_607))
                    assertEquals(requestsBeforeRewind, requestCount.get())
                    assertTrue(
                        "多次有界 Range 请求应持续复用同一条 Keep-Alive 连接：$sequenceNumbers",
                        sequenceNumbers.count { it > 0 } >= 2,
                    )
                }
            }
        }
    }

    private fun fetchRange(
        url: String,
        start: Int,
        end: Int,
    ): ByteArray {
        val connection = loopbackRequest(url, "bytes=$start-$end")
        try {
            assertEquals(206, connection.responseCode)
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    /** 搭建本机模拟 FTP 服务验证 open 阶段登录后的控制连接在连续多次随机 readRange 与 openAt 定位中仅认证一次，并能吸收 426 与 226 双响应后继续复用会话。 */
    @Test fun ftpOpen_reusesControlSessionAcrossMultipleRandomReads() {
        val sample = Random(42).nextBytes(512 * 1024)
        val userCommands = AtomicInteger()
        val restartOffsets = CopyOnWriteArrayList<Long>()
        val sessions = CopyOnWriteArrayList<Future<*>>()
        val workers = Executors.newCachedThreadPool()
        val server: Future<*>
        try {
            ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { controlListener ->
                server =
                    workers.submit {
                        while (!controlListener.isClosed) {
                            val socket =
                                try {
                                    controlListener.accept()
                                } catch (_: IOException) {
                                    break
                                }
                            sessions += workers.submit { serveFtpControlSession(socket, sample, userCommands, restartOffsets) }
                        }
                    }

                val config = endpoint(controlListener.localPort, LanProtocol.FTP)
                val file = LanRemoteNode("clip.mp4", "clip.mp4", false, sample.size.toLong(), 0)
                FtpProtocolClient().open(config, null, file).use { stream ->
                    assertTrue(stream.isExactSeekSupported)
                    assertArrayEquals(sample.copyOfRange(0, 4096), stream.readRange(0L, 4096))
                    assertArrayEquals(sample.copyOfRange(262_144, 266_240), stream.readRange(262_144L, 4096))
                    assertArrayEquals(sample.copyOfRange(1024, 5120), stream.readRange(1024L, 4096))
                    val fromOpenAt =
                        stream.openAt(400_000L).use { input ->
                            ByteArray(4096).also { java.io.DataInputStream(input).readFully(it) }
                        }
                    assertArrayEquals(sample.copyOfRange(400_000, 404_096), fromOpenAt)
                }
            }
            server.get(5, TimeUnit.SECONDS)
            sessions.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals("连续多次随机区间定位应复用初始已认证 FTP 控制会话", 1, userCommands.get())
            assertEquals(listOf(262_144L, 1024L, 400_000L), restartOffsets.filter { it != 0L })
        } finally {
            workers.shutdownNow()
            assertTrue("FTP 服务线程未退出", workers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private fun serveFtpControlSession(
        socket: Socket,
        sample: ByteArray,
        userCommands: AtomicInteger,
        restartOffsets: MutableList<Long>,
    ) {
        socket.use { clientSocket ->
            clientSocket.soTimeout = 5_000
            val reader = BufferedReader(InputStreamReader(clientSocket.getInputStream(), StandardCharsets.UTF_8))
            val writer = OutputStreamWriter(clientSocket.getOutputStream(), StandardCharsets.UTF_8)

            fun reply(line: String) {
                writer.write("$line\r\n")
                writer.flush()
            }

            var restartOffset = 0L
            var dataListener: ServerSocket? = null
            var retrCount = 0
            reply("220 Mock FTP Ready")
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    val verb = line.substringBefore(' ').uppercase()
                    val arg = line.substringAfter(' ', "")
                    when (verb) {
                        "USER" -> {
                            userCommands.incrementAndGet()
                            reply("331 Password required")
                        }

                        "PASS" -> {
                            reply("230 Logged in")
                        }

                        "OPTS" -> {
                            reply("200 UTF8 enabled")
                        }

                        "TYPE" -> {
                            reply("200 Binary mode")
                        }

                        "FEAT" -> {
                            writer.write("211-Features:\r\n REST STREAM\r\n211 End\r\n")
                            writer.flush()
                        }

                        "NOOP" -> {
                            reply("200 OK")
                        }

                        "PASV" -> {
                            runCatching { dataListener?.close() }
                            val listener = openPassiveFtpListener()
                            dataListener = listener
                            val p = listener.localPort
                            reply("227 Entering Passive Mode (127,0,0,1,${p / 256},${p % 256}).")
                        }

                        "REST" -> {
                            restartOffset = arg.toLongOrNull() ?: 0L
                            restartOffsets += restartOffset
                            reply("350 Restarting at $restartOffset")
                        }

                        "RETR" -> {
                            retrCount = handleMockFtpRetr(dataListener, sample, restartOffset, retrCount, ::reply)
                            dataListener = null
                            restartOffset = 0L
                        }

                        else -> {
                            reply("200 OK")
                        }
                    }
                }
            } finally {
                runCatching { dataListener?.close() }
            }
        }
    }

    private fun handleMockFtpRetr(
        listener: ServerSocket?,
        sample: ByteArray,
        restartOffset: Long,
        previousRetrCount: Int,
        reply: (String) -> Unit,
    ): Int {
        if (listener == null) {
            reply("425 Use PASV first")
            return previousRetrCount
        }
        val retrCount = previousRetrCount + 1
        val offset = restartOffset.toInt().coerceIn(0, sample.size)
        reply("150 Opening binary data connection")
        listener.use { server ->
            val accepted = server.accept()
            try {
                accepted.use { dataSocket ->
                    val length = minOf(8192, sample.size - offset)
                    dataSocket.getOutputStream().write(sample, offset, length)
                    dataSocket.getOutputStream().flush()
                }
            } catch (_: IOException) {
                // 客户端读满请求区间后提前关闭数据连接，可能触发 Broken pipe 或 Connection reset。
            }
        }
        // 依次模拟提前断流的 426+226 双响应、单独 426 以及标准 226 完成响应。
        if (retrCount <= 2) reply("426 Transfer aborted")
        if (retrCount != 2) reply("226 Transfer complete")
        return retrCount
    }

    private fun openPassiveFtpListener(): ServerSocket =
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).apply {
            soTimeout = 5_000
        }

    /** 验证 FTP MLSx 原始条目中 RFC 3659 的 create 时间戳解析及缺失时返回空的回退行为。 */
    @Test fun parseFtpMlsxCreateTime_parsesUtcTimestampAndReturnsNullWhenAbsent() {
        val withMillis = parseFtpMlsxCreateTime("type=file;size=1024;modify=20261021072800;create=20260501123045.125; clip.mp4")
        assertEquals(Instant.parse("2026-05-01T12:30:45.125Z").toEpochMilli(), withMillis)

        val secondsOnly = parseFtpMlsxCreateTime("type=dir;Modify=20261021072800;Create=20260501123045; Movies")
        assertEquals(Instant.parse("2026-05-01T12:30:45Z").toEpochMilli(), secondsOnly)

        assertEquals(null, parseFtpMlsxCreateTime("type=file;size=1024;modify=20261021072800; clip.mp4"))
        assertEquals(null, parseFtpMlsxCreateTime("-rw-r--r-- 1 user group 1024 Oct 21 07:28 clip.mp4"))
        assertEquals(null, parseFtpMlsxCreateTime(null))
    }
}
