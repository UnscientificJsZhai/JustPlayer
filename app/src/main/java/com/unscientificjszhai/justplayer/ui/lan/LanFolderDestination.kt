package com.unscientificjszhai.justplayer.ui.lan

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.ui.browser.BrowserActionTarget
import com.unscientificjszhai.justplayer.ui.browser.FolderEffect
import com.unscientificjszhai.justplayer.ui.browser.FolderIcon
import com.unscientificjszhai.justplayer.ui.browser.FolderIntent
import com.unscientificjszhai.justplayer.ui.browser.FolderScreen
import com.unscientificjszhai.justplayer.ui.browser.VideoThumbnail
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.FileListRefresh
import com.unscientificjszhai.justplayer.ui.components.LocalBottomSystemInset
import com.unscientificjszhai.justplayer.ui.components.rememberFileListRefresh
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.LanFolderRoute

/**
 * 显示共享目录内容及访问错误，并为视口中的远程视频请求缩略图。
 *
 * @param onOpen 打开共享子目录或播放器。
 * @param onBack 返回上一级。
 * @param model 此服务器和目录对应的视图模型。
 * @param serversModel 提供局域网权限检查与登录交互的服务器宿主视图模型。
 * @param onLongPressEntry 长按远程视频条目时触发的菜单回调，为空时禁用长按菜单。
 */
@Composable
fun LanFolderDestination(
    onOpen: (AppDestination) -> Unit,
    onBack: () -> Unit,
    model: LanFolderViewModel = hiltViewModel(),
    serversModel: LanServersViewModel = hiltViewModel(),
    onLongPressEntry: ((BrowserActionTarget) -> Unit)? = null,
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
        LanFolderContent(
            serverId = model.route.serverId,
            state = state,
            servers = servers,
            onBack = onBack,
            onFolderIntent = model::dispatch,
            onServerIntent = handleServer,
            remotePath = model.route.remotePath,
            listState = rememberLazyListState(),
            thumbnail = model::thumbnail,
            onLongPressEntry = onLongPressEntry,
        )
    }
}

/**
 * 根据局域网权限、服务器连接状态和目录快照呈现共享目录或错误恢复页。
 *
 * @param serverId 当前打开的服务器标识。
 * @param state 共享目录列表项与错误状态。
 * @param servers 当前局域网权限及已保存服务器的探测状态。
 * @param onBack 返回上一级页面。
 * @param onFolderIntent 处理目录加载、刷新、排序与导航操作。
 * @param onServerIntent 处理权限授权、重试连接与登录操作。
 * @param remotePath 当前共享目录相对路径，用于需要认证时指定登录目标。
 * @param listState 控制目录列表滚动与可视区域计算的列表状态。
 * @param thumbnail 按当前可见性加载远程视频缩略图。
 * @param onLongPressEntry 长按远程视频条目时触发的回调，为空时禁用长按菜单。
 */
@Composable
internal fun LanFolderContent(
    serverId: String,
    state: LanDirectoryState,
    servers: ServersState,
    onBack: () -> Unit,
    onFolderIntent: (FolderIntent) -> Unit,
    onServerIntent: (ServersIntent) -> Unit,
    remotePath: String = "",
    listState: LazyListState = rememberLazyListState(),
    thumbnail: suspend (LanRemoteNode, Boolean) -> Bitmap? = { _, _ -> null },
    onLongPressEntry: ((BrowserActionTarget) -> Unit)? = null,
) {
    val hasPermission = !servers.needsPermission(serverId, state.error)
    val error =
        if (serverId in servers.offlineServerIds && state.error != R.string.lan_tls_error) {
            R.string.lan_connection_failed
        } else {
            state.error
        }
    val checkingServer = error != null && servers.servers.any { it.config.serverId == serverId && it.status == null }
    val refresh =
        rememberFileListRefresh(
            loading = hasPermission && (state.folder.isLoadingOrRefreshing || checkingServer),
            manuallyRefreshing = state.folder.refreshing,
        ) {
            if (error != null) onServerIntent(ServersIntent.Retry(serverId))
            onFolderIntent(FolderIntent.Refresh)
        }
    if (!hasPermission || error != null) {
        AppPage(state.folder.title, onBack) {
            PullToRefreshBox(
                isRefreshing = refresh.isRefreshing,
                onRefresh = {
                    if (hasPermission) {
                        refresh.onRefresh()
                    } else {
                        onServerIntent(ServersIntent.Refresh)
                        onFolderIntent(FolderIntent.Refresh)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(
                            start = 16.dp,
                            top = 16.dp,
                            end = 16.dp,
                            bottom = LocalBottomSystemInset.current + 16.dp,
                        )
                        .testTag("lan-folder-error-area"),
                    contentAlignment = if (hasPermission) Alignment.Center else Alignment.TopStart,
                ) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        horizontalAlignment = if (hasPermission) Alignment.CenterHorizontally else Alignment.Start,
                    ) {
                        if (!hasPermission) {
                            Text(stringResource(R.string.lan_permission_needed))
                            Button({ onServerIntent(ServersIntent.Authorize) }) { Text(stringResource(R.string.allow_lan)) }
                            if (servers.permission == LanPermissionState.DENIED_OR_REVOKED) {
                                TextButton({ onServerIntent(ServersIntent.OpenSettings) }) {
                                    Text(stringResource(R.string.system_app_settings))
                                }
                            }
                        } else {
                            Text(
                                stringResource(error ?: R.string.lan_connection_failed),
                                textAlign = TextAlign.Center,
                            )
                            Button(onClick = refresh.onRefresh, enabled = !state.folder.refreshing) {
                                Text(stringResource(R.string.retry_lan))
                            }
                            if (state.error == R.string.lan_login_failed) {
                                servers.servers.find { it.config.serverId == serverId }?.let { server ->
                                    val loginTarget = LanLoginTarget(remotePath)
                                    TextButton({ onServerIntent(ServersIntent.Authenticate(server.config, loginTarget)) }) {
                                        Text(stringResource(R.string.login_server))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    } else {
        LanFolderGrid(state, listState, thumbnail, onFolderIntent, onLongPressEntry, refresh)
    }
}

/**
 * 为屏幕中的列表项及后续四个视频加载预览。视口变更会取消离开的任务并以新优先级提交进入的项。
 *
 * @param state 目录列表项和相应的远程文件。
 * @param listState 提供当前实际布局的列表状态。
 * @param thumbnail 按当前可见性加载缩略图。
 * @param onIntent 处理目录刷新及导航操作。
 * @param onLongPressEntry 长按远程视频条目时触发的回调，为空时禁用长按菜单。
 * @param refresh 目录与连接错误页共用的刷新反馈。
 */
@Composable
internal fun LanFolderGrid(
    state: LanDirectoryState,
    listState: LazyListState,
    thumbnail: suspend (LanRemoteNode, Boolean) -> Bitmap?,
    onIntent: (FolderIntent) -> Unit,
    onLongPressEntry: ((BrowserActionTarget) -> Unit)? = null,
    refresh: FileListRefresh? = null,
) {
    val visible by remember(listState, state.files) {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.mapNotNull { state.files[it.key] } }
    }
    val ahead by remember(listState, state.folder.entries, state.files) {
        derivedStateOf {
            val entries = state.folder.entries
            val last =
                listState.layoutInfo.visibleItemsInfo
                    .lastOrNull()
                    ?.index ?: return@derivedStateOf emptyList()
            entries
                .subList((last + 1).coerceAtMost(entries.size), entries.size)
                .asSequence()
                .mapNotNull { state.files[it.key] }
                .take(4)
                .toList()
        }
    }
    val images =
        visible.associateWith { node ->
            key(node) { produceState<Bitmap?>(null) { value = thumbnail(node, true) }.value }
        }
    ahead.forEach { node ->
        key(node) { LaunchedEffect(node) { thumbnail(node, false) } }
    }
    FolderScreen(
        state.folder,
        listState,
        leadingContent = { entry ->
            val node = state.files[entry.key]
            if (node == null) {
                FolderIcon()
            } else {
                VideoThumbnail(images[node], progress = entry.watchProgress)
            }
        },
        loadingMessage = R.string.lan_loading_folder,
        onLongPressEntry = onLongPressEntry,
        refresh = refresh,
        onIntent = onIntent,
    )
}
