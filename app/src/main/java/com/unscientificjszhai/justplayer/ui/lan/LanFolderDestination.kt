package com.unscientificjszhai.justplayer.ui.lan

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.ui.browser.FolderEffect
import com.unscientificjszhai.justplayer.ui.browser.FolderIcon
import com.unscientificjszhai.justplayer.ui.browser.FolderIntent
import com.unscientificjszhai.justplayer.ui.browser.FolderScreen
import com.unscientificjszhai.justplayer.ui.browser.VideoThumbnail
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.LanFolderRoute
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull

/**
 * 显示共享目录内容及访问错误，并为视口中的远程视频请求缩略图。
 *
 * @param onOpen 打开共享子目录或播放器。
 * @param onBack 返回上一级。
 * @param model 此服务器和目录对应的视图模型。
 * @param serversModel 提供局域网权限检查与登录交互的服务器宿主视图模型。
 */
@Composable
fun LanFolderDestination(
    onOpen: (AppDestination) -> Unit,
    onBack: () -> Unit,
    model: LanFolderViewModel = hiltViewModel(),
    serversModel: LanServersViewModel = hiltViewModel(),
) {
    val state by model.uiState.collectAsStateWithLifecycle()
    val navigate by rememberUpdatedState(onOpen)
    val back by rememberUpdatedState(onBack)
    LaunchedEffect(model) {
        model.effect.collect {
            when (it) {
                FolderEffect.Back -> back()
                is FolderEffect.Open -> navigate(it.destination)
            }
        }
    }
    LanServersHost(
        onOpen = { destination -> if (destination is LanFolderRoute) model.dispatch(FolderIntent.Refresh) else navigate(destination) },
        model = serversModel,
    ) { servers, handleServer ->
        LifecycleStartEffect(model, servers.permission) {
            model.dispatch(FolderIntent.EnsureLoaded)
            onStopOrDispose {}
        }
        val grid = rememberLazyGridState()
        LaunchedEffect(grid, state.folder.entries, state.files) {
            snapshotFlow {
                grid.layoutInfo.visibleItemsInfo
                    .lastOrNull()
                    ?.index
            }.filterNotNull()
                .distinctUntilChanged()
                .collect { lastIndex ->
                    val ahead =
                        state.folder.entries
                            .drop(lastIndex + 1)
                            .mapNotNull { entry -> state.files[entry.key] }
                            .take(4)
                    if (ahead.isNotEmpty()) model.prefetch(ahead)
                }
        }
        if (servers.permission != LanPermissionState.GRANTED || state.error != null) {
            AppPage(state.folder.title, onBack) {
                Column(Modifier.padding(16.dp)) {
                    if (servers.permission != LanPermissionState.GRANTED) {
                        Text(stringResource(R.string.lan_permission_needed))
                        Button({ handleServer(ServersIntent.Authorize) }) { Text(stringResource(R.string.allow_lan)) }
                        if (servers.permission == LanPermissionState.DENIED_OR_REVOKED) {
                            TextButton({ handleServer(ServersIntent.OpenSettings) }) { Text(stringResource(R.string.system_app_settings)) }
                        }
                    } else {
                        Text(stringResource(state.error ?: R.string.lan_connection_failed))
                        Button({ model.dispatch(FolderIntent.Refresh) }) { Text(stringResource(R.string.retry_lan)) }
                        if (state.error == R.string.lan_login_failed) {
                            servers.servers.find { it.config.serverId == model.route.serverId }?.let {
                                TextButton(
                                    { handleServer(ServersIntent.Authenticate(it.config, model.route.remotePath)) },
                                ) { Text(stringResource(R.string.login_server)) }
                            }
                        }
                    }
                }
            }
        } else {
            val visible by remember(grid) { derivedStateOf { grid.layoutInfo.visibleItemsInfo.mapTo(mutableSetOf()) { it.key } } }
            FolderScreen(
                state.folder,
                grid,
                leadingContent = { entry ->
                    val node = state.files[entry.key]
                    if (node != null) {
                        key(entry.key, node.lastModifiedEpochMs, node.sizeBytes) {
                            val inViewport = entry.key in visible
                            val image by produceState<Bitmap?>(null, inViewport) {
                                if (inViewport && value == null) value = model.thumbnail(node)
                            }
                            VideoThumbnail(image)
                        }
                    } else {
                        FolderIcon()
                    }
                },
                onIntent = model::dispatch,
            )
        }
    }
}
