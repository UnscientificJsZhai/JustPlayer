package com.unscientificjszhai.justplayer.ui.player

import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.usecase.MatchExternalSubtitlesUseCase
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.lan.LanServersHost
import com.unscientificjszhai.justplayer.ui.lan.ServersIntent
import com.unscientificjszhai.justplayer.ui.lan.connectionError
import com.unscientificjszhai.justplayer.ui.navigation.LanFolderRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 描述局域网字幕选择器的当前位置及目录读取结果。
 *
 * @property folder 当前共享目录，为空时显示服务器列表。
 * @property nodes 可进入的子目录及支持的字幕文件。
 * @property loading 是否正在请求目录内容。
 * @property error 列目录失败时的字符串资源。
 */
@Immutable
data class SubtitleBrowserState(
    val folder: LanFolderRoute? = null,
    val nodes: List<LanRemoteNode> = emptyList(),
    val loading: Boolean = false,
    val error: Int? = null,
) : UiState

/** 表示局域网字幕选择器中的层级导航。 */
sealed interface SubtitleBrowserIntent : UiIntent {
    /**
     * 进入所选共享目录以列举字幕文件。
     *
     * @property folder 目标服务器和目录位置。
     */
    data class Enter(
        val folder: LanFolderRoute,
    ) : SubtitleBrowserIntent

    /** 返回可供选择的服务器列表。 */
    data object Servers : SubtitleBrowserIntent
}

/**
 * 读取共享目录，只保留子目录及支持的字幕文件，并在切换目录时取消旧请求。
 *
 * @param browser 访问已配置局域网共享的仓库。
 */
@HiltViewModel
class SubtitleBrowserViewModel
    @Inject
    constructor(
        private val browser: LanFileBrowserRepository,
    ) : MviViewModel<SubtitleBrowserState, SubtitleBrowserIntent, UiEffect>(SubtitleBrowserState()) {
        private var listing: Job? = null

        /**
         * 按选择返回服务器列表或加载目标目录。
         *
         * @param intent 字幕浏览器中的导航操作。
         */
        override fun dispatch(intent: SubtitleBrowserIntent) {
            listing?.cancel()
            if (intent == SubtitleBrowserIntent.Servers) {
                updateState { SubtitleBrowserState() }
                return
            }
            val route = (intent as SubtitleBrowserIntent.Enter).folder
            updateState { SubtitleBrowserState(route, loading = true) }
            listing =
                viewModelScope.launch {
                    try {
                        val nodes =
                            browser.list(route.serverId, route.remotePath).filter {
                                it.directory ||
                                    MatchExternalSubtitlesUseCase.supported(it.name)
                            }
                        updateState { state ->
                            state.copy(
                                nodes =
                                    nodes.sortedWith(
                                        compareByDescending<LanRemoteNode> { it.directory }.thenBy { it.name.lowercase() },
                                    ),
                                loading = false,
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        updateState { it.copy(loading = false, error = connectionError(error)) }
                    }
                }
        }
    }

/**
 * 供用户从已配置的共享中逐级选择外挂字幕。
 *
 * @param onSelect 接收选中字幕的远程媒体键和显示文件名。
 * @param onClose 关闭远程选择并返回原字幕面板。
 * @param model 管理当前目录和异步列举操作的视图模型。
 */
@Composable
fun RemoteSubtitlePicker(
    onSelect: (String, String) -> Unit,
    onClose: () -> Unit,
    model: SubtitleBrowserViewModel = hiltViewModel(),
) {
    val state by model.uiState.collectAsStateWithLifecycle()
    val folder = state.folder
    LanServersHost(
        onOpen = { if (it is LanFolderRoute) model.dispatch(SubtitleBrowserIntent.Enter(it)) },
        iconLoginActions = true,
    ) { servers, handle ->
        AccessibleIconButton(R.drawable.ic_back, R.string.back) {
            if (folder == null) {
                onClose()
            } else if (folder.remotePath.isEmpty()) {
                model.dispatch(SubtitleBrowserIntent.Servers)
            } else {
                model.dispatch(SubtitleBrowserIntent.Enter(folder.copy(remotePath = folder.remotePath.substringBeforeLast('/', ""))))
            }
        }
        when {
            servers.permission != LanPermissionState.GRANTED -> {
                Text(stringResource(R.string.lan_permission_needed))
                Row {
                    AccessibleIconButton(R.drawable.ic_lock_open, R.string.allow_lan) { handle(ServersIntent.Authorize) }
                    AccessibleIconButton(R.drawable.ic_settings, R.string.system_app_settings) {
                        handle(ServersIntent.OpenSettings)
                    }
                }
            }

            folder == null -> {
                Text(stringResource(R.string.pick_lan_subtitle))
                if (servers.servers.isEmpty()) Text(stringResource(R.string.no_servers))
                servers.servers.forEach { server ->
                    SubtitleBrowserItem(server.config.displayName, R.drawable.ic_server, enabled = server.status is ProbeResult.Online) {
                        handle(ServersIntent.Browse(server))
                    }
                }
                AccessibleIconButton(R.drawable.ic_refresh, R.string.refresh_servers) { handle(ServersIntent.Refresh) }
            }

            else -> {
                Text(folder.remotePath.ifEmpty { folder.title })
                state.error?.let {
                    Text(stringResource(it))
                    Row {
                        if (it == R.string.lan_login_failed) {
                            servers.servers.find { server -> server.config.serverId == folder.serverId }?.let { server ->
                                AccessibleIconButton(R.drawable.ic_lock_open, R.string.login_server) {
                                    handle(ServersIntent.Authenticate(server.config, LanLoginTarget(folder.remotePath)))
                                }
                            }
                        }
                        AccessibleIconButton(R.drawable.ic_refresh, R.string.retry_lan) {
                            model.dispatch(SubtitleBrowserIntent.Enter(folder))
                        }
                    }
                }
                if (state.loading) Text(stringResource(R.string.loading_subtitle_folder))
                state.nodes.forEach { node ->
                    SubtitleBrowserItem(node.name, if (node.directory) R.drawable.ic_folder else R.drawable.ic_subtitles) {
                        if (node.directory) {
                            model.dispatch(SubtitleBrowserIntent.Enter(folder.copy(remotePath = node.relativePath)))
                        } else {
                            onSelect(LanMediaKey(folder.serverId, node.relativePath).encode(), node.name)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SubtitleBrowserItem(
    name: String,
    @DrawableRes icon: Int,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(name) },
        leadingContent = { Icon(painterResource(icon), contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick).alpha(if (enabled) 1f else 0.38f),
    )
}
