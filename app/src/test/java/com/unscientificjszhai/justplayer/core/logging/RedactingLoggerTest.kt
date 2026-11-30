package com.unscientificjszhai.justplayer.core.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证网络地址与异常诊断文本中的凭据会被遮蔽。 */
class RedactingLoggerTest {
    /** 清理带用户信息的 SMB 和 HTTPS 地址，确认用户名和密码被遮蔽，主机、端口与路径仍可诊断。 */
    @Test
    fun uriCredentialsAreRemovedWhileHostAndPathRemain() {
        assertEquals(
            "smb://***:***@192.168.1.10/movies and https://***:***@nas.local:5006/dav",
            RedactingLogger.sanitize("smb://admin:P@ssw0rd!@192.168.1.10/movies and https://user:secret@nas.local:5006/dav"),
        )
    }

    /** 传入带认证头的异常链、查询令牌和 JSON 密码，确认诊断文本保留上下文并移除敏感值。 */
    @Test
    fun authorizationHeadersAndQuotedSecretsAreRemovedFromNestedFailures() {
        val cause = IllegalStateException("Authorization: Basic dXNlcjpwYXNz")
        val exception = IllegalArgumentException("Proxy-Authorization: Digest username=\"user\", response=\"digest_value\"", cause)
        val output = RedactingLogger.diagnostic("""GET /path?token=private_token {"password":"private phrase"}""", exception)
        listOf("dXNlcjpwYXNz", "digest_value", "private_token", "private phrase").forEach { assertFalse(output.contains(it)) }
        assertTrue(output.contains("IllegalStateException"))
        assertTrue(output.contains("/path?token=[REDACTED]"))
    }
}
