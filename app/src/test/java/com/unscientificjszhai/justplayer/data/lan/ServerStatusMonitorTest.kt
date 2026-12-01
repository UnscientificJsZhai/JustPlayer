package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 验证已保存服务器的探测范围、认证状态和局域网权限处理。 */
class ServerStatusMonitorTest {
    private val configs =
        listOf("guest", "private", "offline").map { name ->
            LanServerConfig(displayName = name, protocol = LanProtocol.FTP, host = "$name.lan", shareOrBasePath = "")
        }

    /** 收集探测开始及完成时的状态，确认只访问已保存的主机，需要认证的回复归为在线，连接超时归为离线。 */
    @Test
    fun checksOnlySavedHosts_andRetainsAuthenticationResponseAsOnline() =
        runTest {
            val targets = mutableListOf<String>()
            val observed =
                probeSavedServers(configs, { true }) { server ->
                    targets += server.host
                    when (server.displayName) {
                        "guest" -> ProbeResult.Online(AuthStatus.AUTHENTICATED)
                        "private" -> ProbeResult.Online(AuthStatus.REQUIRED)
                        else -> ProbeResult.Offline("连接超时")
                    }
                }.toList()
            assertEquals(configs.map { it.host }.sorted(), targets.sorted())
            observed.first().forEach { assertNull(it.status) }
            assertEquals(
                listOf(ProbeResult.Online(AuthStatus.AUTHENTICATED), ProbeResult.Online(AuthStatus.REQUIRED), ProbeResult.Offline("连接超时")),
                observed.last().map { it.status },
            )
        }

    /** 在局域网权限被撤销时获取服务器快照，确认配置仍保留、状态未知且未发起探测。 */
    @Test
    fun revokedPermission_doesNotOpenAnyConnections() =
        runTest {
            val snapshot = probeSavedServers(configs, { false }) { error("未授权时不能探测地址") }.last()
            assertEquals(configs, snapshot.map { it.config })
            snapshot.forEach { assertNull(it.status) }
        }

    /** 对离线服务器触发单台重试，确认只重置并重探该服务器而保持其他服务器现有状态不变。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun retrySingleServer_reprobesOnlyTargetAndPreservesSiblingStatuses() =
        runTest {
            val retries = MutableSharedFlow<String>(extraBufferCapacity = 4)
            val probed = mutableListOf<String>()
            var recoverOffline = false
            val snapshots = mutableListOf<List<MonitoredServer>>()
            val collector =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    probeSavedServers(configs, { true }, retries) { server ->
                        probed += server.displayName
                        when (server.displayName) {
                            "guest" -> ProbeResult.Online(AuthStatus.AUTHENTICATED)
                            "private" -> ProbeResult.Online(AuthStatus.REQUIRED)
                            else -> if (recoverOffline) ProbeResult.Online(AuthStatus.AUTHENTICATED) else ProbeResult.Offline("连接超时")
                        }
                    }.collect { snapshots += it }
                }
            advanceUntilIdle()
            val afterInitial = snapshots.last()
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
            advanceUntilIdle()

            assertEquals(listOf("offline"), probed)
            val updated = snapshots.last()
            assertEquals(
                listOf(
                    ProbeResult.Online(AuthStatus.AUTHENTICATED),
                    ProbeResult.Online(AuthStatus.REQUIRED),
                    ProbeResult.Online(AuthStatus.AUTHENTICATED),
                ),
                updated.map { it.status },
            )
            val resettingSnapshot = snapshots[snapshots.size - 2]
            assertEquals(ProbeResult.Online(AuthStatus.AUTHENTICATED), resettingSnapshot[0].status)
            assertEquals(ProbeResult.Online(AuthStatus.REQUIRED), resettingSnapshot[1].status)
            assertNull(resettingSnapshot[2].status)
            collector.cancel()
        }
}
