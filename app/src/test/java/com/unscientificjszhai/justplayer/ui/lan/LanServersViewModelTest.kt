package com.unscientificjszhai.justplayer.ui.lan

import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanAccessChecker
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionRequired
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.requireAccess
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.repository.LanServerMonitor
import com.unscientificjszhai.justplayer.domain.repository.LanServerRepository
import com.unscientificjszhai.justplayer.ui.ViewModelTestRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress
import java.net.SocketTimeoutException

/** 验证新增流程延迟请求授权、继续原提交及拒绝后的恢复。 */
@OptIn(ExperimentalCoroutinesApi::class)
class LanServersViewModelTest {
    @get:Rule
    val rule = ViewModelTestRule(UnconfinedTestDispatcher())

    private val access = TestAccess()
    private val monitor = TestMonitor(access)
    private val repository = TestRepository()
    private val model by lazy { LanServersViewModel(monitor, repository, access).also(rule::track) }

    /** 添加解析到公网 IP 的服务器时直接完成保存并导航，确认不触发局域网权限申请且关闭编辑表单。 */
    @Test
    fun add_publicServerOpensAndConnectsWithoutPermission() =
        runTest {
            submit("203.0.113.1")
            assertTrue(model.effect.first() is ServersEffect.Navigate)
            assertEquals(0, access.requests)
            assertNull(model.uiState.value.editing)
        }

    /** 添加解析到私网 IP 的域名服务器时先挂起请求授权，授予权限后自动重试一次并完成导航。 */
    @Test
    fun add_domainResolvedToPrivateAddress_resumesOnceAfterGrant() =
        runTest {
            submit("192.168.0.2")
            assertEquals(ServersEffect.Permission, model.effect.first())
            assertTrue(model.uiState.value.busy)
            access.state = LanPermissionState.GRANTED
            model.dispatch(ServersIntent.PermissionResult(true))
            assertTrue(model.effect.first() is ServersEffect.Navigate)
            assertEquals(1, access.requests)
            assertEquals(2, repository.attempts)
            assertFalse(model.uiState.value.busy)
        }

    /** 提交局域网服务器被拒绝授权时保留编辑表单并弹出设置引导，关闭后可跳转系统设置页。 */
    @Test
    fun add_denied_keepsEditorAndOffersSettings() =
        runTest {
            submit("fd00::20")
            assertEquals(ServersEffect.Permission, model.effect.first())
            model.dispatch(ServersIntent.PermissionResult(false))
            assertTrue(model.uiState.value.showPermissionPrompt)
            assertNotNull(model.uiState.value.editing)
            assertFalse(model.uiState.value.busy)
            assertEquals(1, repository.attempts)
            model.dispatch(ServersIntent.DismissPermissionPrompt)
            model.dispatch(ServersIntent.OpenSettings)
            assertEquals(ServersEffect.SystemSettings, model.effect.first())
            assertFalse(model.uiState.value.showPermissionPrompt)
        }

    /** 权限引导弹窗展示期间在系统设置中开启权限并触发刷新，确认同步权限为已授予且自动收起引导弹窗。 */
    @Test
    fun refresh_afterGrantInSystemSettings_dismissesPermissionPrompt() =
        runTest {
            submit("fd00::20")
            assertEquals(ServersEffect.Permission, model.effect.first())
            model.dispatch(ServersIntent.PermissionResult(false))
            assertTrue(model.uiState.value.showPermissionPrompt)

            val countBeforeRefresh = monitor.refreshCount
            access.state = LanPermissionState.GRANTED
            model.dispatch(ServersIntent.Refresh)

            assertEquals(LanPermissionState.GRANTED, model.uiState.value.permission)
            assertFalse(model.uiState.value.showPermissionPrompt)
            assertEquals(countBeforeRefresh + 1, monitor.refreshCount)
        }

    /** 页面可见触发 `SyncPermission` 时，权限未变不应重探服务器；权限在系统设置中变更后才收起提示并重探一次。 */
    @Test
    fun syncPermission_onlyReprobesWhenPermissionChanges() =
        runTest {
            submit("fd00::20")
            assertEquals(ServersEffect.Permission, model.effect.first())
            model.dispatch(ServersIntent.PermissionResult(false))
            val countAfterPermissionResult = monitor.refreshCount
            assertTrue(model.uiState.value.showPermissionPrompt)

            model.dispatch(ServersIntent.SyncPermission)
            model.dispatch(ServersIntent.SyncPermission)
            assertEquals(countAfterPermissionResult, monitor.refreshCount)

            access.state = LanPermissionState.GRANTED
            model.dispatch(ServersIntent.SyncPermission)
            assertEquals(LanPermissionState.GRANTED, model.uiState.value.permission)
            assertFalse(model.uiState.value.showPermissionPrompt)
            assertEquals(countAfterPermissionResult + 1, monitor.refreshCount)

            model.dispatch(ServersIntent.SyncPermission)
            assertEquals(countAfterPermissionResult + 1, monitor.refreshCount)
        }

    /** 公网连接超时不申请局域网权限，且授权后仍遇权限异常时最多请求一次而不陷入死循环。 */
    @Test
    fun add_publicTimeoutOrRepeatedBlock_doesNotLoop() {
        repository.failure = SocketTimeoutException()
        submit("203.0.113.1")
        assertEquals(R.string.lan_connection_failed, model.uiState.value.error)
        assertEquals(0, access.requests)

        repository.failure = LanPermissionRequired()
        submit("203.0.113.1")
        access.state = LanPermissionState.GRANTED
        model.dispatch(ServersIntent.PermissionResult(true))
        assertEquals(1, access.requests)
        assertFalse(model.uiState.value.busy)
        assertNotNull(model.uiState.value.error)
    }

    private fun submit(ip: String) {
        model.dispatch(ServersIntent.RequestAdd)
        val draft = checkNotNull(model.uiState.value.editing)
        val server = draft.copy(displayName = "NAS", host = "files.example.com")
        repository.ip = InetAddress.getByName(ip)
        model.dispatch(ServersIntent.Save(server, null, openAfter = true, existing = false))
    }

    /** 可控制授权状态并统计请求次数的局域网权限检查替身。 */
    private class TestAccess : LanAccessChecker {
        var state = LanPermissionState.NOT_REQUESTED
        var requests = 0

        override fun currentState() = state

        override fun markRequested() {
            requests++
            state = LanPermissionState.DENIED_OR_REVOKED
        }
    }

    /** 记录强制重探与按权限变化重探次数的服务器状态监控测试替身。 */
    private class TestMonitor(
        private val access: TestAccess,
    ) : LanServerMonitor {
        var refreshCount = 0
        private var lastProbedPermission: LanPermissionState = access.currentState()
        override val servers = emptyFlow<List<MonitoredServer>>()

        override fun refresh() {
            lastProbedPermission = access.currentState()
            refreshCount += 1
        }

        override fun refreshIfPermissionChanged() {
            val current = access.currentState()
            if (lastProbedPermission != current) {
                lastProbedPermission = current
                refreshCount += 1
            }
        }

        override fun refreshServer(serverId: String) = Unit
    }

    /** 模拟解析目标 IP 与可注入失败异常的服务器保存仓库替身。 */
    private inner class TestRepository : LanServerRepository {
        override val servers = emptyFlow<List<LanServerConfig>>()
        lateinit var ip: InetAddress
        var attempts = 0
        var failure: Exception? = null

        override suspend fun save(
            config: LanServerConfig,
            password: String?,
            target: LanLoginTarget,
            requireExisting: Boolean,
            onCommit: suspend () -> Unit,
        ): LanServerConfig {
            attempts++
            access.requireAccess(config.host) { arrayOf(ip) }
            failure?.let { throw it }
            onCommit()
            return config
        }

        override suspend fun login(serverId: String, password: String, savePassword: Boolean) = error("未请求登录")

        override suspend fun clearPassword(serverId: String) = error("未请求清除密码")

        override suspend fun remove(serverId: String) = error("未请求移除服务器")
    }
}
