package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.core.permissions.LanAccessChecker
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionRequired
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.withServerAccess
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.time.Duration.Companion.milliseconds

/** 验证已保存服务器的探测范围、认证状态和局域网权限处理。 */
class ServerStatusMonitorTest {
    private val configs =
        listOf("guest", "private", "offline").map { name ->
            LanServerConfig(displayName = name, protocol = LanProtocol.FTP, host = "$name.lan", shareOrBasePath = "")
        }

    /** 在局域网权限被撤销时获取服务器快照，确认配置仍保留、仅受限的服务器显示等待授权。 */
    @Test
    fun revokedPermission_doesNotPreventPublicProbe() =
        runTest {
            val publicServer = configs.first().copy(host = "files.example.com")
            val saved = listOf(publicServer, configs.last())
            val snapshot =
                probeSavedServers(saved) { server ->
                    if (server != publicServer) throw LanPermissionRequired()
                    ProbeResult.Online(AuthStatus.AUTHENTICATED)
                }.last()
            assertEquals(saved, snapshot.map { it.config })
            assertEquals(ProbeResult.Online(AuthStatus.AUTHENTICATED), snapshot.first().status)
            assertEquals(ProbeResult.PermissionRequired, snapshot.last().status)
        }

    /** 未获局域网权限时使用 [classifyProbe] 探测公网地址，遇到系统权限异常应识别为等待授权，普通超时仍归类为离线。 */
    @Test
    fun probeWithServerAccess_reclassifiesSystemPermissionErrorAndKeepsTimeoutOffline() =
        runTest {
            val denied =
                object : LanAccessChecker {
                    override fun currentState() = LanPermissionState.DENIED_OR_REVOKED

                    override fun markRequested() = Unit
                }
            val blockedServer = configs.first().copy(displayName = "blocked", host = "203.0.113.1")
            val timeoutServer = configs.last().copy(displayName = "timeout", host = "203.0.113.2")
            val saved = listOf(blockedServer, timeoutServer)
            val snapshot =
                probeSavedServers(saved) { server ->
                    classifyProbe(credentials = null) {
                        denied.withServerAccess(server.host) {
                            if (server == blockedServer) {
                                throw IOException(SecurityException("Missing ${LanPermissionManager.PERMISSION}"))
                            }
                            throw SocketTimeoutException()
                        }
                    }
                }.last()
            assertEquals(ProbeResult.PermissionRequired, snapshot[0].status)
            assertTrue(snapshot[1].status is ProbeResult.Offline)
        }

    /** 对离线服务器触发单台重试，确认只重置并重探该服务器而保持其他服务器现有状态不变。 */
    @Test
    fun retrySingleServer_reprobesOnlyTargetAndPreservesSiblingStatuses() =
        runTest {
            val retries = MutableSharedFlow<String>(extraBufferCapacity = 4)
            val probed = mutableListOf<String>()
            var recoverOffline = false
            val snapshots =
                probeSavedServers(configs, retries) { server ->
                    probed += server.displayName
                    when (server.displayName) {
                        "guest" -> ProbeResult.Online(AuthStatus.AUTHENTICATED)
                        "private" -> ProbeResult.Online(AuthStatus.REQUIRED)
                        else -> if (recoverOffline) ProbeResult.Online(AuthStatus.AUTHENTICATED) else ProbeResult.Offline("连接超时")
                    }
                }.produceIn(backgroundScope)
            val afterInitial =
                withTimeout(5_000L.milliseconds) {
                    retries.subscriptionCount.first { it > 0 }
                    snapshots.receiveAsFlow().first { rows -> rows.all { it.status != null } }
                }
            assertEquals(
                listOf(
                    ProbeResult.Online(AuthStatus.AUTHENTICATED),
                    ProbeResult.Online(AuthStatus.REQUIRED),
                    ProbeResult.Offline("连接超时"),
                ),
                afterInitial.map { it.status },
            )
            probed.clear()
            recoverOffline = true
            retries.emit(configs[2].serverId)
            val resettingSnapshot = withTimeout(5_000L.milliseconds) { snapshots.receive() }
            assertEquals(ProbeResult.Online(AuthStatus.AUTHENTICATED), resettingSnapshot[0].status)
            assertEquals(ProbeResult.Online(AuthStatus.REQUIRED), resettingSnapshot[1].status)
            assertNull(resettingSnapshot[2].status)
            val updated = withTimeout(5_000L.milliseconds) { snapshots.receive() }
            assertEquals(listOf("offline"), probed)
            assertEquals(
                listOf(
                    ProbeResult.Online(AuthStatus.AUTHENTICATED),
                    ProbeResult.Online(AuthStatus.REQUIRED),
                    ProbeResult.Online(AuthStatus.AUTHENTICATED),
                ),
                updated.map { it.status },
            )
        }
}
