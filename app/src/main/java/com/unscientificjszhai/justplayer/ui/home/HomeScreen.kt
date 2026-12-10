package com.unscientificjszhai.justplayer.ui.home

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.core.permissions.launchAllFilesAccessSettings
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.ui.browser.BrowserActionTarget
import com.unscientificjszhai.justplayer.ui.browser.FolderIcon
import com.unscientificjszhai.justplayer.ui.browser.MediaBrowserRow
import com.unscientificjszhai.justplayer.ui.browser.VideoThumbnail
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.FileSortMenuButton
import com.unscientificjszhai.justplayer.ui.components.LocalBottomSystemInset
import com.unscientificjszhai.justplayer.ui.components.ObserveSortScrollReset
import com.unscientificjszhai.justplayer.ui.components.rememberFileListRefresh
import com.unscientificjszhai.justplayer.ui.lan.LanServersHost
import com.unscientificjszhai.justplayer.ui.lan.ServersIntent
import com.unscientificjszhai.justplayer.ui.lan.lanServerItems
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.LocalFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlaylistsRoute
import com.unscientificjszhai.justplayer.ui.navigation.SettingsRoute

/**
 * 连接首页状态、按系统版本划分的存储或媒体权限请求及导航，并在每次打开时尝试自动请求未授予的权限。
 *
 * @param onOpen 打开设置、播放列表、本地目录、局域网目录或播放器。
 * @param model 观察本地媒体索引并处理权限变化的视图模型。
 * @param onLongPressLocalTarget 长按首页本地目录或直属视频时触发的菜单回调，为空时禁用长按菜单。
 */
@Composable
fun HomeDestination(
    onOpen: (AppDestination) -> Unit,
    model: HomeViewModel = hiltViewModel(),
    onLongPressLocalTarget: ((BrowserActionTarget) -> Unit)? = null,
) {
    val state by model.uiState.collectAsStateWithLifecycle()
    val navigate by rememberUpdatedState(onOpen)
    val context = LocalContext.current
    val activity = context.findActivity()
    val mediaPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = model.canRequestDialog(activity)))
        }
    val allFilesLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            model.dispatch(HomeIntent.AllFilesSettingsReturned(canRequestDialog = model.canRequestDialog(activity)))
        }
    LifecycleStartEffect(model, activity) {
        model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = model.canRequestDialog(activity)))
        onStopOrDispose {}
    }
    LaunchedEffect(model, context) {
        model.effect.collect { effect ->
            when (effect) {
                is HomeEffect.Navigate -> {
                    navigate(effect.destination)
                }

                HomeEffect.OpenAllFilesAccessSettings -> {
                    val launched = launchAllFilesAccessSettings(context.packageName, allFilesLauncher::launch)
                    if (!launched) {
                        model.dispatch(HomeIntent.AllFilesSettingsReturned(canRequestDialog = model.canRequestDialog(activity)))
                    }
                }

                is HomeEffect.RequestPermission -> {
                    mediaPermissionLauncher.launch(effect.permissions.toTypedArray())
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
            state = state,
            onIntent = model::dispatch,
            refreshingServers = servers.permission == LanPermissionState.GRANTED && servers.servers.any { it.status == null },
            onRefresh = {
                model.dispatch(HomeIntent.Refresh)
                dispatch(ServersIntent.Refresh)
            },
            onAddServer = { dispatch(ServersIntent.RequestAdd) },
            hasServers = servers.servers.isNotEmpty(),
            videoThumbnail = { video ->
                key(video.mediaKey, video.signature) {
                    val bitmap by produceState<Bitmap?>(null) { value = model.thumbnail(video) }
                    bitmap
                }
            },
            serverItems = { expandedOffline, onToggleOffline ->
                lanServerItems(servers, expandedOffline, onToggleOffline, dispatch)
            },
            onLongPressLocalTarget = onLongPressLocalTarget,
        )
    }
}

/**
 * 展示位于顶部的新增服务器与局域网服务器列表、紧随其后的本地文件树根目录内容，以及底部的存储/媒体权限提醒与右下角新增服务器按钮。
 *
 * @param state 本地目录列表、根目录直属视频、加载进度及媒体授权状态。
 * @param onIntent 接收本地权限、目录或设置操作。
 * @param onRefresh 请求重新扫描本地目录并探测服务器状态。
 * @param refreshingServers 是否仍在探测首页中的局域网服务器。
 * @param onAddServer 点击右下角新增局域网服务器按钮的回调。
 * @param hasServers 当前是否已添加至少一台局域网服务器，用于判断是否处于完全空列表状态。
 * @param videoThumbnail 为首页根目录直属视频提供缩略图。
 * @param serverItems 向首页列表顶部填充局域网服务器条目的扩展函数。
 * @param onLongPressLocalTarget 长按首页可管理本地文件夹或直属视频时触发的回调，为空时禁用长按菜单。
 */
@Composable
fun HomeScreen(
    state: HomeState,
    onIntent: (HomeIntent) -> Unit,
    onRefresh: () -> Unit,
    refreshingServers: Boolean = false,
    onAddServer: () -> Unit = {},
    hasServers: Boolean = false,
    videoThumbnail: @Composable (MediaSource.LocalVideo) -> Bitmap? = { null },
    serverItems: LazyListScope.(expandedOffline: Boolean, onToggleOffline: () -> Unit) -> Unit = { _, _ -> },
    onLongPressLocalTarget: ((BrowserActionTarget) -> Unit)? = null,
) {
    var expandedOffline by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val showBottomPermissionNotice = state.permission != MediaPermissionState.ALL_FILES
    val isEmptyContent = !hasServers && state.folders.isEmpty() && state.videos.isEmpty()
    val refresh = rememberFileListRefresh(state.loading || state.refreshing || refreshingServers, onRefresh = onRefresh)

    ObserveSortScrollReset(
        listState = listState,
        loading = state.loading,
        hasItems = !isEmptyContent,
        sortOption = state.sortOption,
    )
    AppPage(
        stringResource(R.string.app_name),
        actions = {
            FileSortMenuButton(
                sortOption = state.sortOption,
                onSortChange = { onIntent(HomeIntent.ChangeSort(it)) },
            )
            AccessibleIconButton(
                R.drawable.ic_playlist,
                stringResource(R.string.playlists),
                { onIntent(HomeIntent.Open(PlaylistsRoute)) },
            )
            AccessibleIconButton(
                R.drawable.ic_settings,
                stringResource(R.string.settings),
                { onIntent(HomeIntent.Open(SettingsRoute)) },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onAddServer) {
                Icon(painterResource(R.drawable.ic_add), contentDescription = stringResource(R.string.add_server))
            }
        },
        bottomBar = {
            if (showBottomPermissionNotice) {
                MediaPermissionBottomBar(
                    state = state,
                    onIntent = onIntent,
                )
            }
        },
    ) {
        PullToRefreshBox(
            isRefreshing = refresh.isRefreshing,
            onRefresh = refresh.onRefresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 8.dp, bottom = LocalBottomSystemInset.current + 88.dp),
            ) {
                serverItems(expandedOffline) { expandedOffline = !expandedOffline }
                homeLocalItems(
                    state = state,
                    videoThumbnail = videoThumbnail,
                    onIntent = onIntent,
                    onLongPressLocalTarget = onLongPressLocalTarget,
                )
                if (isEmptyContent) {
                    item(key = "home-empty") {
                        Box(
                            modifier = Modifier.fillParentMaxSize().padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                stringResource(if (state.loading) R.string.scanning_local else R.string.empty_folder),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
    if (state.showAllFilesRationaleDialog) {
        AllFilesPermissionDialog(onIntent = onIntent)
    }
}

@Composable
private fun AllFilesPermissionDialog(onIntent: (HomeIntent) -> Unit) {
    AlertDialog(
        onDismissRequest = { onIntent(HomeIntent.DismissAllFilesDialog) },
        title = { Text(stringResource(R.string.all_files_prompt_title)) },
        text = { Text(stringResource(R.string.all_files_prompt_message)) },
        confirmButton = {
            TextButton({ onIntent(HomeIntent.ConfirmAllFilesAccess) }) {
                Text(stringResource(R.string.grant_all_files_access))
            }
        },
        dismissButton = {
            TextButton({ onIntent(HomeIntent.FallbackToMediaPermission) }) {
                Text(stringResource(R.string.allow_media_fallback))
            }
        },
    )
}

private fun LazyListScope.homeLocalItems(
    state: HomeState,
    videoThumbnail: @Composable (MediaSource.LocalVideo) -> Bitmap?,
    onIntent: (HomeIntent) -> Unit,
    onLongPressLocalTarget: ((BrowserActionTarget) -> Unit)?,
) {
    items(state.folders, key = { "folder:${it.id.bucketKey}:${it.id.relativePath}" }) { folder ->
        val folderTarget =
            if (folder.id.relativePath.isNotEmpty()) {
                BrowserActionTarget.LocalFolderItem(folder)
            } else {
                null
            }
        val onLongClickFolder: (() -> Unit)? =
            if (folderTarget != null && onLongPressLocalTarget != null) {
                { onLongPressLocalTarget(folderTarget) }
            } else {
                null
            }
        MediaBrowserRow(
            title = folder.title,
            subtitle = folder.subtitle,
            leading = { FolderIcon() },
            onClick = {
                onIntent(
                    HomeIntent.Open(LocalFolderRoute(folder.id.bucketKey, folder.id.relativePath, folder.title)),
                )
            },
            onLongClick = onLongClickFolder,
        )
    }
    items(state.videos, key = { "video:${it.mediaKey}" }) { video ->
        val bitmap = videoThumbnail(video)
        val parentRoot = LocalFolderId("primary", "")
        val onLongClickVideo: (() -> Unit)? =
            if (onLongPressLocalTarget != null) {
                { onLongPressLocalTarget(BrowserActionTarget.LocalVideoItem(video, parentRoot)) }
            } else {
                null
            }
        MediaBrowserRow(
            title = video.displayName,
            leading = { VideoThumbnail(bitmap, progress = state.watchProgress[video.mediaKey]) },
            onClick = { onIntent(HomeIntent.Open(PlayerRoute(video.mediaKey))) },
            onLongClick = onLongClickVideo,
        )
    }
}

@Composable
private fun MediaPermissionBottomBar(
    state: HomeState,
    onIntent: (HomeIntent) -> Unit,
) {
    val permissionText = permissionNoticeText(state)
    val containerColor =
        if (MaterialTheme.colorScheme.background.luminance() > 0.5f) {
            Color.White
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        }
    Surface(
        color = containerColor,
        modifier =
            Modifier
                .fillMaxWidth()
                .semantics { stateDescription = permissionText },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(
                        ScaffoldDefaults.contentWindowInsets.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
                    ),
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    permissionText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    PermissionBarActions(state = state, onIntent = onIntent)
                }
            }
        }
    }
}

@Composable
private fun permissionNoticeText(state: HomeState): String =
    stringResource(
        when (state.permission) {
            MediaPermissionState.ALL_MEDIA -> R.string.all_media_only_notice
            MediaPermissionState.PARTIAL_MEDIA -> R.string.partial_media
            MediaPermissionState.DENIED -> {
                if (state.supportsSpecialAllFilesAccess) R.string.denied_files_and_media else R.string.denied_storage
            }
            MediaPermissionState.ALL_FILES -> R.string.all_media_only_notice
        },
    )

@Composable
private fun PermissionBarActions(
    state: HomeState,
    onIntent: (HomeIntent) -> Unit,
) {
    when (state.permission) {
        MediaPermissionState.ALL_MEDIA -> {
            OutlinedButton({ onIntent(HomeIntent.RequestAllFilesAccess(fallbackToMediaOnReturn = false)) }) {
                Text(stringResource(R.string.grant_all_files_access))
            }
        }

        MediaPermissionState.PARTIAL_MEDIA -> {
            OutlinedButton({ onIntent(HomeIntent.RequestAllFilesAccess(fallbackToMediaOnReturn = false)) }) {
                Text(stringResource(R.string.grant_all_files_access))
            }
            TextButton({ onIntent(HomeIntent.RequestMediaPermission) }) {
                Text(stringResource(R.string.adjust_media))
            }
            TextButton({ onIntent(HomeIntent.OpenSystemSettings) }) {
                Text(stringResource(R.string.system_app_settings))
            }
        }

        MediaPermissionState.DENIED -> {
            DeniedPermissionActions(state = state, onIntent = onIntent)
        }

        MediaPermissionState.ALL_FILES -> Unit
    }
}

@Composable
private fun DeniedPermissionActions(
    state: HomeState,
    onIntent: (HomeIntent) -> Unit,
) {
    if (state.supportsSpecialAllFilesAccess) {
        OutlinedButton({ onIntent(HomeIntent.RequestAllFilesAccess(fallbackToMediaOnReturn = true)) }) {
            Text(stringResource(R.string.grant_all_files_access))
        }
        if (state.canRequestDialog) {
            TextButton({ onIntent(HomeIntent.RequestMediaPermission) }) {
                Text(stringResource(R.string.allow_media_fallback))
            }
        } else {
            TextButton({ onIntent(HomeIntent.OpenSystemSettings) }) {
                Text(stringResource(R.string.system_app_settings))
            }
        }
    } else if (state.canRequestDialog) {
        OutlinedButton({ onIntent(HomeIntent.RequestMediaPermission) }) {
            Text(stringResource(R.string.allow_storage))
        }
        if (state.hasRequestedPermission) {
            TextButton({ onIntent(HomeIntent.OpenSystemSettings) }) {
                Text(stringResource(R.string.system_app_settings))
            }
        }
    } else {
        OutlinedButton({ onIntent(HomeIntent.OpenSystemSettings) }) {
            Text(stringResource(R.string.system_app_settings))
        }
    }
}

private tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
