package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.domain.model.AuthStatus
import com.unscientificjszhai.justplayer.domain.model.AuthenticationRequired
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException

/**
 * 在同步操作返回后核对请求总数，并限时取出当前场景的全部记录。
 *
 * @param expected 预期发送的请求总数。
 * @return 按到达顺序排列的请求。
 */
internal fun MockWebServer.recordedRequests(expected: Int): List<RecordedRequest> {
    assertEquals(expected, requestCount)
    return List(expected) { index ->
        checkNotNull(takeRequest(5, TimeUnit.SECONDS)) { "未收到第 ${index + 1} 个请求" }
    }
}

/** 使用本地 WebDAV 模拟服务验证认证挑战、摘要计数、未受信任 TLS 证书拦截与多状态目录解析。 */
class WebDavTest {
    private val xml = """<D:multistatus xmlns:D="DAV:">
        <D:response><D:href>/dav/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>
        <D:response><D:href>/dav/%E5%BD%B1%E7%89%87.mkv</D:href><D:propstat><D:prop><D:getcontentlength>128</D:getcontentlength></D:prop></D:propstat></D:response>
        <D:response><D:href>/dav/deep/sub/other</D:href></D:response></D:multistatus>"""

    private fun MockWebServer.startLoopback() = start(InetAddress.getByName("127.0.0.1"), 0)

    private fun config(
        server: MockWebServer,
        tls: Boolean = false,
    ) = LanServerConfig(
        displayName = "NAS",
        protocol = if (tls) LanProtocol.WEBDAV_HTTPS else LanProtocol.WEBDAV_HTTP,
        host = "127.0.0.1",
        port = server.port,
        shareOrBasePath = "dav",
    )

    /** 模拟 Digest 挑战和带编码路径的多状态响应，检查深度为 1 的 PROPFIND、重试认证头，以及仅包含直接子文件的解码结果。 */
    @Test fun digestChallengeAndEncodedHrefYieldOnlyImmediateChildren() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(
                        401,
                    ).addHeader("WWW-Authenticate", """Digest realm="media", nonce="one", algorithm=SHA-256, qop="auth"""".trimIndent()),
            )
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.startLoopback()
            val files = WebDavProtocolClient().list(config(server), LanCredentials("reader", "secret"), "")
            assertEquals(listOf(LanRemoteNode("影片.mkv", "影片.mkv", false, 128, 0)), files)
            val (challenge, authenticated) = server.recordedRequests(2)
            assertEquals("PROPFIND", challenge.method)
            assertEquals("1", challenge.getHeader("Depth"))
            assertTrue(authenticated.getHeader("Authorization")!!.startsWith("Digest username=\"reader\""))
        }
    }

    /** 严格校验目录、身份重验与分段读取共享的 nonce 计数和摘要，服务端换发 nonce 后从一重新计数。 */
    @Test fun digestCountAdvancesAcrossRequestsAndRestartsOnNewNonce() {
        fun md5(input: String) =
            MessageDigest
                .getInstance("MD5")
                .digest(input.toByteArray(Charsets.ISO_8859_1))
                .joinToString("") { "%02x".format(it) }

        val digestParamRegex = """(\w+)\s*=\s*(?:"((?:\\.|[^"\\])*)"|([^,\s]+))""".toRegex()
        MockWebServer().use { server ->
            val counts = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
            val nonce = AtomicReference("first")
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val currentNonce = nonce.get()
                        val authHeader = request.getHeader("Authorization")
                        if (authHeader == null || !authHeader.startsWith("Digest ")) {
                            return MockResponse()
                                .setResponseCode(401)
                                .addHeader("WWW-Authenticate", """Digest realm="media", nonce="$currentNonce", qop="auth"""")
                        }
                        val fields =
                            digestParamRegex
                                .findAll(authHeader.removePrefix("Digest "))
                                .associate { match ->
                                    val quoted = match.groups[2]?.value?.replace("""\"""", "\"")?.replace("""\\""", "\\")
                                    match.groupValues[1] to (quoted ?: match.groupValues[3])
                                }
                        val nc = fields["nc"]
                        val seen = counts.computeIfAbsent(currentNonce) { CopyOnWriteArrayList() }
                        val ha1 = md5("reader:media:secret")
                        val ha2 = md5("${request.method}:${request.path}")
                        val digest = md5("$ha1:$currentNonce:$nc:${fields["cnonce"]}:auth:$ha2")
                        if (fields["nonce"] != currentNonce || nc == null || nc in seen || fields["response"] != digest) {
                            return MockResponse()
                                .setResponseCode(401)
                                .addHeader("WWW-Authenticate", """Digest realm="media", nonce="$currentNonce", qop="auth"""")
                        }
                        seen += nc
                        return if (request.method == "PROPFIND") {
                            MockResponse().setResponseCode(207).setBody(xml)
                        } else {
                            MockResponse().setResponseCode(206).addHeader("Content-Range", "bytes 0-0/128").setBody("x")
                        }
                    }
                }
            server.startLoopback()
            val client = WebDavProtocolClient()
            val endpoint = config(server)
            val credentials = LanCredentials("reader", "secret")
            val file = client.list(endpoint, credentials, "").single()
            client.verify(endpoint, credentials)
            client.open(endpoint, credentials, file).use { assertEquals("x", it.readRange(0, 1).decodeToString()) }
            nonce.set("second")
            client.list(endpoint, credentials, "")
            assertEquals(listOf("00000001", "00000002", "00000003", "00000004"), counts["first"])
            assertEquals(listOf("00000001"), counts["second"])
        }
    }

    /** 默认客户端连接使用未受信任自签名证书的 HTTPS 端点时，应在 TLS 握手阶段拒绝连接且不发送应用层请求。 */
    @Test fun defaultClient_rejectsUntrustedSelfSignedHttpsCertificate() {
        val host = "127.0.0.1"
        val cert =
            HeldCertificate
                .Builder()
                .commonName(host)
                .addSubjectAlternativeName(host)
                .build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(cert).build()
        MockWebServer().use { server ->
            server.useHttps(serverCertificates.sslSocketFactory(), false)
            server.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            server.start(InetAddress.getByName(host), 0)
            val endpoint = config(server, tls = true).copy(host = host)
            val credentials = LanCredentials("reader", "secret")
            val client = WebDavProtocolClient()

            val failure =
                assertThrows(SSLHandshakeException::class.java) {
                    client.list(endpoint, credentials, "")
                }
            assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it is CertificateException })
            assertEquals(ProbeResult.Offline("证书不受信任或主机名不匹配"), client.probe(endpoint, credentials))
            assertEquals(0, server.requestCount)
        }
    }

    /** 分别在 HTTP 和 HTTPS Basic 认证已建立热缓存后用同账号错误密码探测与列目录，确认拒绝旧缓存并能再次以正确密码恢复。 */
    @Test fun basicAuthCache_rejectsWrongPasswordForSameUserOverHttpAndHttps() {
        val host = "127.0.0.1"
        val cert =
            HeldCertificate
                .Builder()
                .commonName(host)
                .addSubjectAlternativeName(host)
                .build()
        val serverCertificates = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val expectedHeader = Credentials.basic("reader", "secret", Charsets.UTF_8)
        for (tls in listOf(false, true)) {
            MockWebServer().use { server ->
                val davClient =
                    if (tls) {
                        server.useHttps(serverCertificates.sslSocketFactory(), false)
                        val root = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
                        WebDavProtocolClient(
                            OkHttpClient.Builder().sslSocketFactory(root.sslSocketFactory(), root.trustManager).build(),
                        )
                    } else {
                        WebDavProtocolClient()
                    }
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            if (request.getHeader("Authorization") == expectedHeader) {
                                MockResponse().setResponseCode(207).setBody(xml)
                            } else {
                                MockResponse()
                                    .setResponseCode(401)
                                    .addHeader("WWW-Authenticate", """Basic realm="media"""")
                            }
                    }
                server.start(InetAddress.getByName(host), 0)
                val endpoint = config(server, tls).copy(host = host)
                val valid = LanCredentials("reader", "secret")
                val invalid = LanCredentials("reader", "wrong")

                assertEquals("影片.mkv", davClient.list(endpoint, valid, "").single().name)
                assertEquals(ProbeResult.Online(AuthStatus.AUTHENTICATED), davClient.probe(endpoint, valid))
                assertEquals(ProbeResult.Online(AuthStatus.REJECTED), davClient.probe(endpoint, invalid))
                assertThrows(AuthenticationRequired::class.java) { davClient.list(endpoint, invalid, "") }
                assertEquals(ProbeResult.Online(AuthStatus.AUTHENTICATED), davClient.probe(endpoint, valid))
            }
        }
    }

    /** 验证 WebDAV 多状态响应中的 creationdate 被正确解析，并在 creationdate 返回 404 propstat 时回退为最后修改时间。 */
    @Test fun propfindParsesCreationDateAndFallsBackToLastModifiedWhenMissing() {
        val responseXml =
            """<D:multistatus xmlns:D="DAV:">
                <D:response>
                    <D:href>/dav/with-created.mp4</D:href>
                    <D:propstat>
                        <D:prop>
                            <D:getcontentlength>512</D:getcontentlength>
                            <D:getlastmodified>Wed, 21 Oct 2026 07:28:00 GMT</D:getlastmodified>
                            <D:creationdate>2026-05-01T12:30:00Z</D:creationdate>
                        </D:prop>
                        <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                </D:response>
                <D:response>
                    <D:href>/dav/fallback.mp4</D:href>
                    <D:propstat>
                        <D:prop>
                            <D:getcontentlength>256</D:getcontentlength>
                            <D:getlastmodified>Wed, 21 Oct 2026 07:28:00 GMT</D:getlastmodified>
                        </D:prop>
                        <D:status>HTTP/1.1 200 OK</D:status>
                    </D:propstat>
                    <D:propstat>
                        <D:prop><D:creationdate>2025-01-01T00:00:00Z</D:creationdate></D:prop>
                        <D:status>HTTP/1.1 404 Not Found</D:status>
                    </D:propstat>
                </D:response>
            </D:multistatus>"""
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(207).setBody(responseXml))
            server.startLoopback()
            val files = WebDavProtocolClient().list(config(server), null, "")
            val expectedModified = Instant.parse("2026-10-21T07:28:00Z").toEpochMilli()
            val expectedCreated = Instant.parse("2026-05-01T12:30:00Z").toEpochMilli()
            assertEquals(2, files.size)
            assertEquals(expectedCreated, files[0].createdAtEpochMs)
            assertEquals(expectedModified, files[0].lastModifiedEpochMs)
            assertEquals(expectedModified, files[1].createdAtEpochMs)
            assertEquals(expectedModified, files[1].lastModifiedEpochMs)
        }
    }
}
