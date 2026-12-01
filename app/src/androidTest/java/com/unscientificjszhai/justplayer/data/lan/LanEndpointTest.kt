package com.unscientificjszhai.justplayer.data.lan

import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** 使用插桩参数指定的真实共享端点验证认证、目录枚举与随机读取。未提供端点参数时跳过这些用例。 */
class LanEndpointTest {
    /** 探测指定共享、列出样片并比较两个偏移读取的重叠字节，检查认证成功和错误密码状态；在拒绝证书的场景检查端点不可达。 */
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
                LanProtocol.WEBDAV_HTTP, LanProtocol.WEBDAV_HTTPS -> WebDavProtocolClient()
            }
        val creds = args.getString("lanUser")?.let { LanCredentials(it, checkNotNull(args.getString("lanPassword"))) }
        if (args.getString("rejectCertificate") == "true") {
            assertTrue(client.probe(server, creds) is ProbeResult.Offline)
            return
        }
        assertTrue(client.list(server, creds, "").any { it.directory && it.name == "local" })
        assertEquals(ProbeResult.Online(AuthStatus.AUTHENTICATED), client.probe(server, creds))
        if (creds !=
            null
        ) {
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
