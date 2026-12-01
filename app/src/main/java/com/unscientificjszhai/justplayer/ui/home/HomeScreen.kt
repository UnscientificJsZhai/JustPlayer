package com.unscientificjszhai.justplayer.ui.home

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.isWideWindow
import com.unscientificjszhai.justplayer.ui.lan.LanServersHost
import com.unscientificjszhai.justplayer.ui.lan.LanServersSection
import com.unscientificjszhai.justplayer.ui.lan.ServersIntent
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.LocalDirectoriesManageRoute
import com.unscientificjszhai.justplayer.ui.navigation.LocalFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlaylistsRoute
import com.unscientificjszhai.justplayer.ui.navigation.SettingsRoute

/**
 * 连接首页状态、系统媒体权限请求与导航，并在回到前台时重新检查访问范围。
 *
 * @param onOpen 打开设置、来源管理或媒体目录。
 * @param model 观察本地媒体索引并处理权限变化的视图模型。
 */
@Composable
fun HomeDestination(
    onOpen: (AppDestination) -> Unit,
    model: HomeViewModel = hiltViewModel(),
) {
    val state by model.uiState.collectAsStateWithLifecycle()
    val navigate by rememberUpdatedState(onOpen)
    val context = LocalContext.current
    var requested by rememberSaveable { mutableStateOf(false) }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            requested = true
            model.dispatch(HomeIntent.Refresh)
        }
    LifecycleStartEffect(model) {
        model.dispatch(HomeIntent.Refresh)
        onStopOrDispose {}
    }
    LaunchedEffect(model, context) {
        model.effect.collect { effect ->
            when (effect) {
                is HomeEffect.Navigate -> {
                    navigate(effect.destination)
                }

                is HomeEffect.RequestPermission -> {
                    launcher.launch(effect.permissions.toTypedArray())
                }

                HomeEffect.OpenSystemSettings -> {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                    )
                }
            }
        }
    }
    LanServersHost(onOpen) { servers, dispatch ->
        HomeScreen(
            state,
            requested,
            model::dispatch,
            refreshing = servers.permission == LanPermissionState.GRANTED && servers.servers.any { it.status == null },
            onRefresh = {
                model.dispatch(HomeIntent.Refresh)
                dispatch(ServersIntent.Refresh)
            },
        ) { LanServersSection(servers, dispatch) }
    }
}

/**
 * 展示本地和局域网媒体入口，并提供设置及来源管理导航。
 *
 * @param state 本地目录列表、加载进度及媒体授权状态。
 * @param requestedPermission 本页面是否已经收到过媒体权限申请结果，用于决定是否显示系统设置入口。
 * @param onIntent 接收本地权限、目录选择或设置操作。
 * @param refreshing 是否显示下拉刷新指示。
 * @param onRefresh 请求重新扫描本地目录并探测服务器状态。
 * @param servers 绘制首页局域网来源区域的内容。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: HomeState,
    requestedPermission: Boolean,
    onIntent: (HomeIntent) -> Unit,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    servers: @Composable () -> Unit,
) {
    AppPage(
        stringResource(R.string.app_name),
        actions = {
            AccessibleIconButton(
                R.drawable.ic_playlist,
                stringResource(R.string.playlists),
                { onIntent(HomeIntent.Open(PlaylistsRoute)) },
            )
            AccessibleIconButton(R.drawable.ic_settings, stringResource(R.string.settings), { onIntent(HomeIntent.Open(SettingsRoute())) })
        },
    ) {
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = onRefresh) {
            LazyVerticalGrid(
                columns = if (isWideWindow()) GridCells.Adaptive(240.dp) else GridCells.Fixed(1),
                contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val permissionText =
                            stringResource(
                                when (state.permission) {
                                    MediaPermissionState.FULL -> R.string.all_media_granted
                                    MediaPermissionState.PARTIAL -> R.string.partial_media
                                    MediaPermissionState.DENIED -> R.string.denied_media
                                },
                            )
                        Text(
                            stringResource(R.string.local_media),
                            modifier =
                                Modifier.semantics {
                                    stateDescription = permissionText
                                },
                            style = MaterialTheme.typography.titleLarge,
                        )
                        if (state.permission == MediaPermissionState.FULL) Text(permissionText)
                        if (state.permission != MediaPermissionState.FULL) {
                            val partial = state.permission == MediaPermissionState.PARTIAL
                            Text(stringResource(if (partial) R.string.partial_media else R.string.denied_media))
                            OutlinedButton({ onIntent(HomeIntent.RequestPermission) }) {
                                Text(stringResource(if (partial) R.string.adjust_media else R.string.allow_media))
                            }
                            if (requestedPermission || partial) {
                                TextButton(
                                    { onIntent(HomeIntent.OpenSystemSettings) },
                                ) { Text(stringResource(R.string.system_app_settings)) }
                            }
                        }
                        TextButton(
                            { onIntent(HomeIntent.Open(LocalDirectoriesManageRoute)) },
                        ) { Text(stringResource(R.string.manage_local)) }
                        if (state.loading || state.folders.isEmpty()) {
                            Text(stringResource(if (state.loading) R.string.scanning_local else R.string.no_folders))
                        }
                    }
                }
                items(state.folders, key = { listOf(it.id.bucketKey, it.id.relativePath) }) { folder ->
                    ElevatedCard(
                        onClick = {
                            onIntent(
                                HomeIntent.Open(LocalFolderRoute(folder.id.bucketKey, folder.id.relativePath, folder.title)),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(painterResource(R.drawable.ic_folder), contentDescription = null)
                                Column {
                                    Text(folder.title, style = MaterialTheme.typography.titleMedium)
                                    Text(folder.subtitle, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    servers()
                }
            }
        }
    }
}
