package com.unscientificjszhai.justplayer.ui.player

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.core.permissions.LanAccessChecker
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LanServerMonitor
import com.unscientificjszhai.justplayer.domain.repository.LanServerRepository
import com.unscientificjszhai.justplayer.ui.lan.LanServersViewModel
import com.unscientificjszhai.justplayer.ui.lan.ServersIntent
import com.unscientificjszhai.justplayer.ui.navigation.LanFolderRoute
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 验证 [RemoteSubtitlePicker] 在子目录因缺少局域网权限失败后，授予权限时自动重载并清除错误提示。 */
@RunWith(AndroidJUnit4::class)
class RemoteSubtitlePickerPermissionTest {
    @get:Rule
    val compose = createComposeRule()

    /** 子目录因缺权限加载失败后授予局域网权限，确认组件自动重新读取目录并展示字幕文件而非残留权限报错。 */
    @Test
    fun remoteSubtitlePicker_permissionGrantedInSubdirectory_reloadsAndClearsError() {
        val access = FakeLanAccessChecker(LanPermissionState.DENIED_OR_REVOKED)
        val browser = FakeFileBrowser(access)
        val subtitleModel = SubtitleBrowserViewModel(browser)
        val serversModel = LanServersViewModel(EmptyServerMonitor, UnusedServerRepository, access)
        subtitleModel.dispatch(SubtitleBrowserIntent.Enter(LanFolderRoute("public", "subs", "字幕")))

        compose.setContent {
            Column {
                RemoteSubtitlePicker(
                    onSelect = { _, _ -> },
                    onClose = {},
                    model = subtitleModel,
                    serversModel = serversModel,
                )
            }
        }

        compose.onNodeWithText("需要局域网访问权限才能连接已添加的服务器。").assertIsDisplayed()
        compose.onNodeWithText("movie.srt").assertDoesNotExist()

        compose.runOnIdle {
            access.state = LanPermissionState.GRANTED
            serversModel.dispatch(ServersIntent.PermissionResult(true))
        }

        compose.onNodeWithText("movie.srt").assertIsDisplayed()
        compose.onNodeWithText("需要局域网访问权限才能连接已添加的服务器。").assertDoesNotExist()
    }

    /** 可在测试中切换局域网权限状态的内存替身。 */
    private class FakeLanAccessChecker(
        var state: LanPermissionState,
    ) : LanAccessChecker {
        override fun currentState() = state

        override fun markRequested() = Unit
    }

    /** 未获权限时抛出安全异常、获批后返回字幕文件的内存文件浏览替身。 */
    private class FakeFileBrowser(
        private val access: FakeLanAccessChecker,
    ) : LanFileBrowserRepository {
        override suspend fun list(
            serverId: String,
            relativePath: String,
        ): List<LanRemoteNode> {
            if (access.currentState() != LanPermissionState.GRANTED) {
                throw SecurityException("需要局域网访问权限")
            }
            return listOf(LanRemoteNode("subs/movie.srt", "movie.srt", directory = false, sizeBytes = 128L, lastModifiedEpochMs = 0L))
        }

        override suspend fun open(
            serverId: String,
            file: LanRemoteNode,
        ): RandomAccessRemoteStream = error("未请求打开文件")
    }

    /** 不推送服务器状态更新的空监控替身。 */
    private object EmptyServerMonitor : LanServerMonitor {
        override val servers = emptyFlow<List<MonitoredServer>>()

        override fun refresh() = Unit

        override fun refreshServer(serverId: String) = Unit
    }

    /** 不应在本测试中调用写入操作的服务器仓库替身。 */
    private object UnusedServerRepository : LanServerRepository {
        override val servers = emptyFlow<List<LanServerConfig>>()

        override suspend fun save(
            config: LanServerConfig,
            password: String?,
            target: LanLoginTarget,
            requireExisting: Boolean,
            onCommit: suspend () -> Unit,
        ): LanServerConfig = error("未请求保存服务器")

        override suspend fun login(
            serverId: String,
            password: String,
            savePassword: Boolean,
        ) = error("未请求登录")

        override suspend fun clearPassword(serverId: String) = error("未请求清除密码")

        override suspend fun remove(serverId: String) = error("未请求移除服务器")
    }
}
