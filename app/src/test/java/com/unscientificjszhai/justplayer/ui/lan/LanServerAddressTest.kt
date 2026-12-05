package com.unscientificjszhai.justplayer.ui.lan

import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 覆盖添加表单使用的地址解析和连接选项合并行为。 */
class LanServerAddressTest {
    /** 裸地址在所有支持的协议中均可提交，并沿用各自的默认端口。 */
    @Test
    fun bareAddress_usesSelectedProtocolDefaultPort() {
        val defaults =
            mapOf(
                LanProtocol.SMB to 445,
                LanProtocol.FTP to 21,
                LanProtocol.WEBDAV_HTTP to 80,
                LanProtocol.WEBDAV_HTTPS to 443,
            )
        defaults.forEach { (protocol, port) ->
            val result = requireNotNull(resolveLanServerAddress(" nas.local ", protocol, "", ""))
            assertEquals("nas.local", result.host)
            assertEquals(protocol, result.protocol)
            assertEquals(port, result.port)
            assertFalse(result.explicitPort)
            assertEquals("", result.path)
        }
    }

    /** 粘贴完整地址后读取协议、端口和路径，中文、空格和加号保留原义。 */
    @Test
    fun fullUrls_extractProtocolPortAndPath() {
        assertEquals(
            LanServerAddress(LanProtocol.SMB, "nas.local", 445, "媒体库/家庭 录像+A", false),
            parseLanServerAddress("smb://nas.local/媒体库/家庭%20录像+A", LanProtocol.FTP),
        )
        assertEquals(
            LanServerAddress(LanProtocol.FTP, "192.168.31.3", 2121, "media", true),
            parseLanServerAddress("ftp://192.168.31.3:2121/media", LanProtocol.SMB),
        )
        assertEquals(
            LanServerAddress(LanProtocol.WEBDAV_HTTPS, "fd00::1", 8443, "dav", true),
            parseLanServerAddress("https://[fd00::1]:8443/dav/", LanProtocol.SMB),
        )
        assertEquals("fd00::1", parseLanServerAddress("fd00::1", LanProtocol.SMB)?.host)
    }

    /** 明确填写的端口和路径可以覆盖地址里的值。 */
    @Test
    fun moreOptions_overrideUrlValues() {
        val result =
            requireNotNull(resolveLanServerAddress("http://nas.local:8080/dav", LanProtocol.SMB, " 8181 ", "/films/"))
        assertEquals(8181, result.port)
        assertEquals("films", result.path)
        assertTrue(result.explicitPort)
    }

    /** 非法端口、内嵌凭据和可能改写路径层级的 URL 片段均不提交。 */
    @Test
    fun malformedAddressOrOptions_areRejected() {
        listOf(
            "smb://account:password@nas.local/share",
            "ftp://nas.local:0/",
            "http://nas.local:65536/",
            "http://nas.local:/",
            "smb://nas.local/share/%2e%2e",
            "smb://nas.local/share/%2fescape",
            "smb://nas.local/share/%",
            "sftp://nas.local/path",
            "http://nas.local/path?section=videos",
        ).forEach { assertNull(it, parseLanServerAddress(it, LanProtocol.SMB)) }
        assertNull(resolveLanServerAddress("nas.local", LanProtocol.SMB, "-1", ""))
        assertNull(resolveLanServerAddress("nas.local", LanProtocol.SMB, "", "share/../private"))
    }
}
