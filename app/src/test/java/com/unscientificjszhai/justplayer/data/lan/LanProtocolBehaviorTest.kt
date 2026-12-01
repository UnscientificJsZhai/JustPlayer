package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.data.lan.bridge.LoopbackRangeMediaServer
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI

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
}
