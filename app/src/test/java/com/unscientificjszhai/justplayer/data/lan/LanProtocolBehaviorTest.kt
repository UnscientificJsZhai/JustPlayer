package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.data.lan.bridge.LoopbackRangeMediaServer
import com.unscientificjszhai.justplayer.data.lan.bridge.SegmentedRemoteStreamCache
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
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** 通过本机协议端点检查服务器状态、WebDAV 目录认证和播放器实际收到的字节范围。 */
class LanProtocolBehaviorTest {
    private fun endpoint(
        port: Int,
        protocol: LanProtocol = LanProtocol.WEBDAV_HTTP,
    ) = LanServerConfig(displayName = "共享", protocol = protocol, host = "127.0.0.1", port = port, shareOrBasePath = "media")

    /** 使用没有监听进程的本机端口和没有已存密码的 SMB 账号探测，确认无法握手时归入离线区。 */
    @Test fun smbWithoutPasswordMustReachServerBeforeReportingLoginRequired() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val config = endpoint(port, LanProtocol.SMB).copy(anonymousAccess = false, username = "reader")
        assertTrue(SmbProtocolClient().probe(config, null) is ProbeResult.Offline)
    }

    /** FTP 服务明确返回暂不可用时，探测保留为已收到协议响应，并与需要口令区分。 */
    @Test fun ftpServiceUnavailableResponseStillIdentifiesAnOnlineServer() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            val responder =
                Thread {
                    listener.accept().use { socket ->
                        socket.getOutputStream().write("421 Service unavailable\r\n".toByteArray())
                    }
                }.apply { isDaemon = true }
            responder.start()
            assertEquals(
                ProbeResult.Online(AuthStatus.SHARE_UNAVAILABLE),
                FtpProtocolClient().probe(endpoint(listener.localPort, LanProtocol.FTP), null),
            )
            responder.join(5_000)
        }
    }

    /** 探测缺失的 WebDAV 共享与要求凭据的共享，确认两台均在线且显示不同的访问状态。 */
    @Test fun webDavResponseSeparatesBrokenShareFromAuthenticationChallenge() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"private\""))
            server.start()
            val client = WebDavProtocolClient()
            assertEquals(ProbeResult.Online(AuthStatus.SHARE_UNAVAILABLE), client.probe(endpoint(server.port), null))
            assertEquals("0", server.takeRequest().getHeader("Depth"))
            assertEquals(ProbeResult.Online(AuthStatus.REQUIRED), client.probe(endpoint(server.port), null))
            assertEquals("0", server.takeRequest().getHeader("Depth"))
        }
    }

    /** 连续请求受 Basic 认证保护的 WebDAV 列表，确认首次质询后复用预授权头跳过 401 往返，令牌失效收到 401 时失效缓存并重认证。 */
    @Test fun webDavCachesPreemptiveAuthorizationAndRefreshesAfter401() {
        MockWebServer().use { server ->
            val xml = """<D:multistatus xmlns:D="DAV:"/>"""
            server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"media\""))
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"rotated\""))
            server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"rotated\""))
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.start()
            val client = WebDavProtocolClient()
            val config = endpoint(server.port)
            val credentials = LanCredentials("reader", "fixture")

            client.list(config, credentials, "")
            client.list(config, credentials, "movies")
            client.list(config, credentials, "series")

            val firstChallenge = server.takeRequest()
            assertNull(firstChallenge.getHeader("Authorization"))
            val firstAuthed = server.takeRequest()
            assertTrue(firstAuthed.getHeader("Authorization")!!.startsWith("Basic "))

            val cachedHit = server.takeRequest()
            assertTrue(cachedHit.getHeader("Authorization")!!.startsWith("Basic "))
            assertEquals("/media/movies/", cachedHit.path)

            val expiredAttempt = server.takeRequest()
            assertTrue(expiredAttempt.getHeader("Authorization")!!.startsWith("Basic "))
            val refreshedChallenge = server.takeRequest()
            assertNull(refreshedChallenge.getHeader("Authorization"))
            val refreshedAuthed = server.takeRequest()
            assertTrue(refreshedAuthed.getHeader("Authorization")!!.startsWith("Basic "))
        }
    }

    /** 公开目录不接受密码验证；切换至受保护子目录后，在该路径完成挑战和认证。 */
    @Test fun credentialsAreVerifiedAtTheChallengingSubdirectory() {
        MockWebServer().use { server ->
            val xml = """<D:multistatus xmlns:D="DAV:"/>"""
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.enqueue(MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"private\""))
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.start()
            val client = WebDavProtocolClient()
            val config = endpoint(server.port)
            val credentials = LanCredentials("reader", "fixture")
            assertThrows(IOException::class.java) { client.verify(config, credentials) }
            client.verify(config, credentials, "season/private")
            assertEquals("/media/", server.takeRequest().path)
            val challenge = server.takeRequest()
            assertEquals("/media/season/private/", challenge.path)
            assertNull(challenge.getHeader("Authorization"))
            val authenticated = server.takeRequest()
            assertEquals(challenge.path, authenticated.path)
            assertTrue(authenticated.getHeader("Authorization")!!.startsWith("Basic "))
        }
    }

    /** WebDAV 目录缺少文件长度但 Range 响应给出真实长度时，播放器经回环桥可从尾部读取正确的范围和媒体字节。 */
    @Test fun rangeTotalRestoresSeekingWhenDirectoryDoesNotProvideFileSize() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 0-0/8").setBody("a"))
            server.enqueue(MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 5-7/8").setBody("fgh"))
            server.start()
            val client = WebDavProtocolClient()
            val file = LanRemoteNode("clip.mp4", "clip.mp4", false, -1, 0)
            client.open(endpoint(server.port), null, file).use { remote ->
                LoopbackRangeMediaServer().use { bridge ->
                    val url = bridge.registerSession { remote }.loopbackUrl
                    val request = URI(url).toURL().openConnection() as HttpURLConnection
                    try {
                        request.setRequestProperty("Range", "bytes=5-")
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
        val sample = ByteArray(1024 * 1024) { index -> ((index * 17) and 0xff).toByte() }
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
            server.start()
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
                LoopbackRangeMediaServer().use { bridge ->
                    val url = bridge.registerSession { shared }.loopbackUrl

                    fun fetch(
                        start: Int,
                        end: Int,
                    ): ByteArray {
                        val connection = URI(url).toURL().openConnection() as HttpURLConnection
                        try {
                            connection.setRequestProperty("Range", "bytes=$start-$end")
                            assertEquals(206, connection.responseCode)
                            return connection.inputStream.use { it.readBytes() }
                        } finally {
                            connection.disconnect()
                        }
                    }

                    assertArrayEquals(sample.copyOfRange(0, 65_536), fetch(0, 65_535))
                    assertArrayEquals(sample.copyOfRange(524_288, 589_824), fetch(524_288, 589_823))
                    val requestsBeforeRewind = requestCount.get()

                    // 回退重读前段区间应 100% 命中缓存，不向 WebDAV 发起新请求。
                    assertArrayEquals(sample.copyOfRange(0, 65_536), fetch(0, 65_535))
                    assertArrayEquals(sample.copyOfRange(131_072, 196_608), fetch(131_072, 196_607))
                    assertEquals(requestsBeforeRewind, requestCount.get())
                    assertTrue("有界 Range 请求应复用已有 Keep-Alive 连接：$sequenceNumbers", sequenceNumbers.any { it > 0 })
                }
            }
        }
    }

    /** 搭建本机模拟 FTP 服务验证 open 阶段登录后的控制连接在连续多次随机 readRange 与 openAt 定位中仅认证一次。 */
    @Test fun ftpOpen_reusesControlSessionAcrossMultipleRandomReads() {
        val sample = ByteArray(512 * 1024) { index -> ((index * 13 + 7) and 0xff).toByte() }
        val userCommands = AtomicInteger()
        ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { controlListener ->
            val serverThread =
                Thread {
                    while (!controlListener.isClosed) {
                        val socket =
                            try {
                                controlListener.accept()
                            } catch (_: IOException) {
                                break
                            }
                        Thread {
                            socket.use { clientSocket ->
                                val reader = BufferedReader(InputStreamReader(clientSocket.getInputStream(), StandardCharsets.UTF_8))
                                val writer = OutputStreamWriter(clientSocket.getOutputStream(), StandardCharsets.UTF_8)

                                fun reply(line: String) {
                                    writer.write("$line\r\n")
                                    writer.flush()
                                }

                                var restartOffset = 0L
                                var dataListener: ServerSocket? = null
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
                                                dataListener?.close()
                                                val listener = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
                                                dataListener = listener
                                                val p = listener.localPort
                                                reply("227 Entering Passive Mode (127,0,0,1,${p / 256},${p % 256}).")
                                            }

                                            "REST" -> {
                                                restartOffset = arg.toLongOrNull() ?: 0L
                                                reply("350 Restarting at $restartOffset")
                                            }

                                            "RETR" -> {
                                                val listener = dataListener ?: continue
                                                val offset = restartOffset.toInt().coerceIn(0, sample.size)
                                                restartOffset = 0L
                                                reply("150 Opening binary data connection")
                                                val aborted =
                                                    try {
                                                        listener.accept().use { dataSocket ->
                                                            dataSocket.getOutputStream().write(sample, offset, sample.size - offset)
                                                            dataSocket.getOutputStream().flush()
                                                        }
                                                        false
                                                    } catch (_: IOException) {
                                                        true
                                                    } finally {
                                                        runCatching { listener.close() }
                                                        dataListener = null
                                                    }
                                                reply(if (aborted) "426 Transfer aborted" else "226 Transfer complete")
                                            }

                                            "QUIT" -> {
                                                reply("221 Bye")
                                                break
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
                        }.apply { isDaemon = true }.start()
                    }
                }.apply { isDaemon = true }
            serverThread.start()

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
            assertEquals("连续多次随机区间定位应复用初始已认证 FTP 控制会话", 1, userCommands.get())
        }
    }
}
