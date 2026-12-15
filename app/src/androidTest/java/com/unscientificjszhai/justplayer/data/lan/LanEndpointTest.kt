package com.unscientificjszhai.justplayer.data.lan

import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.RequiresLanEndpoint
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * 限制整个 WebDAV 请求的时长，避免持续收到少量字节时一直阻塞。
 *
 * @return 保留连接、读取与重定向限制的设备验收客户端。
 */
internal fun testWebDavClient(): WebDavProtocolClient =
    WebDavProtocolClient(
        OkHttpClient
            .Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build(),
    )

/** 使用插桩参数指定的真实共享端点验证认证、目录枚举与随机读取。未提供端点参数时跳过这些用例。 */
@RequiresLanEndpoint
class LanEndpointTest {
    /** 探测指定共享、列出样片并比较两个偏移读取的重叠字节，检查认证成功和错误密码状态；拒绝证书时确认失败来自证书校验。 */
    @Test fun configuredServer_listsDirectoryAuthenticatesAndReadsAtOffset() {
        val args = InstrumentationRegistry.getArguments()
        assumeNotNull(args.getString("lanHost"))
        val protocol = LanProtocol.valueOf(checkNotNull(args.getString("lanProtocol")))
        val server =
            LanServerConfig(
                displayName = "验收",
                protocol = protocol,
                host = checkNotNull(args.getString("lanHost")),
                port = args.getString("lanPort")!!.toInt(),
                shareOrBasePath = args.getString("lanRoot") ?: "/",
                anonymousAccess = args.getString("lanUser") == null,
            )
        val client: LanProtocolClient =
            when (protocol) {
                LanProtocol.SMB -> SmbProtocolClient()
                LanProtocol.FTP -> FtpProtocolClient()
                LanProtocol.WEBDAV_HTTP, LanProtocol.WEBDAV_HTTPS -> testWebDavClient()
            }
        val creds = args.getString("lanUser")?.let { LanCredentials(it, checkNotNull(args.getString("lanPassword"))) }
        if (args.getString("rejectCertificate") == "true") {
            assertEquals(LanProtocol.WEBDAV_HTTPS, protocol)
            val error = runCatching { client.probeEndpoint(server, creds) }.exceptionOrNull()
            assertTrue(
                "服务应响应 TLS 握手并在信任链或主机名校验时被拒绝，实际为 $error",
                error is SSLPeerUnverifiedException ||
                    (error is SSLHandshakeException && generateSequence<Throwable>(error) { it.cause }.any { it is CertificateException }),
            )
            assertEquals(ProbeResult.Offline("证书不受信任或主机名不匹配"), client.probe(server, creds))
            return
        }
        assertTrue(client.list(server, creds, "").any { it.directory && it.name == "local" })
        assertEquals(ProbeResult.Online(AuthStatus.AUTHENTICATED), client.probe(server, creds))
        if (creds != null) {
            assertEquals(ProbeResult.Online(AuthStatus.REJECTED), client.probe(server, LanCredentials(creds.username, "invalid")))
        }
        val unavailable = server.copy(shareOrBasePath = server.shareOrBasePath.trimEnd('/') + "/missing-justplayer-acceptance")
        assertEquals(ProbeResult.Online(AuthStatus.SHARE_UNAVAILABLE), client.probe(unavailable, creds))
        if (protocol == LanProtocol.SMB && creds != null) {
            assertEquals(ProbeResult.Online(AuthStatus.REQUIRED), client.probe(server, null))
        }
        val file = client.list(server, creds, "local").single { it.name == "frame_step_cfr_gop30.mp4" }
        client.open(server, creds, file).use { remote ->
            assertTrue(remote.isExactSeekSupported)
            assertEquals(file.sizeBytes, remote.totalLengthBytes)

            fun part(
                offset: Long,
                bytes: Int,
            ): ByteArray =
                remote.openAt(offset).use {
                    val result = ByteArray(bytes)
                    java.io.DataInputStream(it).readFully(result)
                    result
                }
            assertArrayEquals(part(0, 12288).copyOfRange(8192, 12288), part(8192, 4096))
        }
    }
}
