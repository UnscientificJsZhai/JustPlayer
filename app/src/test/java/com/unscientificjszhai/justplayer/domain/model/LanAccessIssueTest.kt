package com.unscientificjszhai.justplayer.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

/** 验证共享访问错误能从播放器等框架包装后的异常中识别出登录或授权问题。 */
class LanAccessIssueTest {
    private val fallback = LanLoginTarget("Movies/a.mp4", isFile = true)

    /** 认证异常被多层包装时，应沿 cause 链识别为登录问题，并优先使用异常自带的资源。 */
    @Test fun wrappedAuthenticationRequired_returnsLoginWithOriginalTarget() {
        val original = LanLoginTarget("Movies", isFile = false)
        val wrapped = IllegalStateException("播放失败", IOException("读取失败", AuthenticationRequired(original)))

        assertEquals(LanAccessIssue.Login(original), LanAccessIssue.from(wrapped, fallback))
    }

    /** 认证异常未记录资源时，应回退到调用方提供的目标。 */
    @Test fun authenticationRequiredWithoutTarget_usesFallbackTarget() {
        assertEquals(LanAccessIssue.Login(fallback), LanAccessIssue.from(IOException(AuthenticationRequired()), fallback))
    }

    /** 权限异常被包装后，应识别为权限问题。 */
    @Test fun wrappedSecurityException_returnsPermission() {
        assertEquals(LanAccessIssue.Permission, LanAccessIssue.from(IOException(SecurityException("拒绝")), fallback))
    }

    /** cause 链中没有可识别的异常或存在环时，应返回空且不陷入死循环。 */
    @Test fun unrelatedOrCyclicFailure_returnsNull() {
        val first = IOException("第一层")
        val second = IOException("第二层", first)
        first.initCause(second)

        assertNull(LanAccessIssue.from(first, fallback))
        assertNull(LanAccessIssue.from(null, fallback))
    }
}
