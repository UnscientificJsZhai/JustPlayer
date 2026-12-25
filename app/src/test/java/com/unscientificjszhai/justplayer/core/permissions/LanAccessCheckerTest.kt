package com.unscientificjszhai.justplayer.core.permissions

import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/** 验证局域网主机字面量识别及底层权限异常重分类逻辑。 */
class LanAccessCheckerTest {
    private val denied =
        object : LanAccessChecker {
            override fun currentState() = LanPermissionState.DENIED_OR_REVOKED

            override fun markRequested() = Unit
        }

    /** 未获局域网权限时执行连接，确认仅将携带系统本地网络权限错误信息的异常重分类为 [LanPermissionRequired]，超时等错误保持原样。 */
    @Test
    fun connect_onlyReclassifiesLocalNetworkPermissionFailures() {
        val rejected = IOException(SecurityException("Missing ${LanPermissionManager.PERMISSION}"))
        val blocked =
            assertThrows(LanPermissionRequired::class.java) {
                denied.withServerAccess("203.0.113.1") { throw rejected }
            }
        assertSame(rejected, blocked.cause)

        val timeout = SocketTimeoutException()
        assertSame(timeout, assertThrows(SocketTimeoutException::class.java) { denied.withServerAccess("203.0.113.1") { throw timeout } })
    }

    /** 传入局域网后缀主机名、单标签主机名以及私网/链路本地/ULA IP 地址，确认 [isLanHost] 均识别为局域网主机。 */
    @Test
    fun localNamesAndPrivateAddressRanges_showHint() {
        listOf(
            "NAS", "nas.LOCAL.", "media.lan", "video.home.arpa",
            "10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.1.2", "169.254.0.1",
            "fc00::1", "fdff::2", "fe80::2%wlan0", "::ffff:192.168.1.9",
        ).forEach { assertTrue(it, isLanHost(it)) }
    }

    /** 传入不完整地址、公网域名与 IP 以及回环地址，确认 [isLanHost] 返回假且不误触发局域网授权提示。 */
    @Test
    fun incompletePublicAndLoopbackAddresses_doNotShowHint() {
        listOf(
            "", "192.168.", "192.168.1.256", "10.0.0", "nas.local.example.com", "files.example.org",
            "172.15.255.255", "172.32.0.1", "192.169.1.1", "2001:db8::1", "127.0.0.1", "localhost", "::1",
        ).forEach { assertFalse(it, isLanHost(it)) }
    }
}
