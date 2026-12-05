package com.unscientificjszhai.justplayer.ui.lan

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.domain.model.AuthStatus
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.ui.browser.MediaBrowserLeadingSize
import com.unscientificjszhai.justplayer.ui.browser.MediaBrowserRow
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.LocalBottomSystemInset
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination

/**
 * 绑定服务器状态、权限申请及编辑弹窗，供首页和管理页复用。
 *
 * @param onOpen 打开服务器目录或管理页面。
 * @param model 维护服务器配置、探活状态及对话框的视图模型。
 * @param iconLoginActions 以图标显示播放器字幕浏览器的登录与取消动作。
 * @param content 使用当前服务器状态和操作回调绘制的页面内容。
 */
@Composable
fun LanServersHost(
    onOpen: (AppDestination) -> Unit,
    model: LanServersViewModel = hiltViewModel(),
    iconLoginActions: Boolean = false,
    content: @Composable (ServersState, (ServersIntent) -> Unit) -> Unit,
) {
    val state by model.uiState.collectAsStateWithLifecycle()
    val navigate by rememberUpdatedState(onOpen)
    val context = LocalContext.current
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            model.dispatch(ServersIntent.PermissionResult(granted))
        }
    LifecycleStartEffect(model) {
        model.dispatch(ServersIntent.Refresh)
        onStopOrDispose {}
    }
    LaunchedEffect(model, context) {
        model.effect.collect {
            when (it) {
                ServersEffect.Permission -> {
                    launcher.launch(LanPermissionManager.PERMISSION)
                }

                ServersEffect.SystemSettings -> {
                    context.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                    )
                }

                is ServersEffect.Navigate -> {
                    navigate(it.destination)
                }
            }
        }
    }
    content(state, model::dispatch)
    val config = state.login ?: state.editing
    if (config != null) {
        ServerEditor(
            config,
            state.login != null,
            remember(config.serverId) { state.servers.any { it.config.serverId == config.serverId } },
            state.busy,
            state.error,
            iconActions = iconLoginActions && state.login != null,
            cancelEnabled = state.canCancel,
            onIntent = model::dispatch,
        )
    }
    state.remove?.let { remove ->
        AlertDialog(
            onDismissRequest = { model.dispatch(ServersIntent.Dismiss) },
            title = { Text(stringResource(R.string.remove_server)) },
            text = { Text(stringResource(R.string.remove_server_detail, remove.displayName)) },
            confirmButton = {
                TextButton(
                    { model.dispatch(ServersIntent.ConfirmRemove) },
                    enabled = !state.busy,
                ) { Text(stringResource(R.string.remove_server)) }
            },
            dismissButton = { TextButton({ model.dispatch(ServersIntent.Dismiss) }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (state.showPermissionPrompt) {
        AlertDialog(
            onDismissRequest = { model.dispatch(ServersIntent.DismissPermissionPrompt) },
            title = { Text(stringResource(R.string.lan_permission_dialog_title)) },
            text = { Text(stringResource(R.string.lan_permission_dialog_message)) },
            confirmButton = {
                TextButton(
                    {
                        model.dispatch(ServersIntent.DismissPermissionPrompt)
                        model.dispatch(ServersIntent.OpenSettings)
                    },
                ) { Text(stringResource(R.string.system_app_settings)) }
            },
            dismissButton = {
                TextButton({ model.dispatch(ServersIntent.DismissPermissionPrompt) }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

/**
 * 向首页根列表顶部追加已添加的局域网服务器及可展开离线区；未添加服务器时不渲染任何条目。
 *
 * @param state 已配置服务器的探测结果及局域网权限。
 * @param expandedOffline 离线服务器区是否展开。
 * @param onToggleOffline 切换离线服务器区展开状态的回调。
 * @param onIntent 处理授权、刷新、编辑、重试与浏览操作。
 */
internal fun LazyListScope.lanServerItems(
    state: ServersState,
    expandedOffline: Boolean,
    onToggleOffline: () -> Unit,
    onIntent: (ServersIntent) -> Unit,
) {
    if (state.servers.isEmpty()) return
    if (state.permission != LanPermissionState.GRANTED) {
        items(state.servers, key = { "lan-${it.config.serverId}" }) { server ->
            val permissionText =
                stringResource(
                    if (state.permission == LanPermissionState.NOT_REQUESTED) {
                        R.string.lan_not_requested
                    } else {
                        R.string.lan_denied
                    },
                )
            MediaBrowserRow(
                title = server.config.displayName,
                subtitle = stringResource(R.string.lan_permission_row_hint),
                leading = { ServerIcon() },
                trailing =
                    if (state.permission == LanPermissionState.DENIED_OR_REVOKED) {
                        {
                            TextButton({ onIntent(ServersIntent.OpenSettings) }) {
                                Text(stringResource(R.string.system_app_settings))
                            }
                        }
                    } else {
                        null
                    },
                onClick = { onIntent(ServersIntent.Authorize) },
                onLongClick = { onIntent(ServersIntent.Edit(server.config)) },
                modifier = Modifier.semantics { stateDescription = permissionText },
            )
        }
        return
    }

    val online = state.servers.filter { it.status !is ProbeResult.Offline }
    val offline = state.servers.filter { it.status is ProbeResult.Offline }
    items(online, key = { "lan-${it.config.serverId}" }) { server ->
        ServerRow(
            server = server,
            enabled = server.status != null,
            onClick = { onIntent(ServersIntent.Browse(server)) },
            onLongClick = { onIntent(ServersIntent.Edit(server.config)) },
        )
    }
    if (offline.isNotEmpty()) {
        item(key = "lan-offline-toggle") {
            val expansion = stringResource(if (expandedOffline) R.string.offline_expanded else R.string.offline_collapsed, offline.size)
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onToggleOffline)
                        .semantics { stateDescription = expansion }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(if (expandedOffline) R.string.hide_offline else R.string.show_offline, offline.size),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        if (expandedOffline) {
            items(offline, key = { "lan-offline-${it.config.serverId}" }) { server ->
                ServerRow(
                    server = server,
                    enabled = true,
                    onClick = { onIntent(ServersIntent.Retry(server.config.serverId)) },
                    onLongClick = { onIntent(ServersIntent.Edit(server.config)) },
                    trailing = {
                        TextButton(
                            { onIntent(ServersIntent.Retry(server.config.serverId)) },
                        ) { Text(stringResource(R.string.retry_lan)) }
                    },
                )
            }
        }
    }
}

/**
 * 独立渲染首页局域网服务器列表区域，供单元测试和无障碍检查复用。
 *
 * @param state 已配置服务器的探测结果及局域网权限。
 * @param onIntent 处理授权、刷新、编辑、重试与浏览操作。
 */
@Composable
fun LanServersSection(
    state: ServersState,
    onIntent: (ServersIntent) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    LazyColumn(modifier = Modifier.fillMaxWidth()) {
        lanServerItems(
            state = state,
            expandedOffline = expanded,
            onToggleOffline = { expanded = !expanded },
            onIntent = onIntent,
        )
    }
}

@Composable
internal fun LanPermissionActions(
    permission: LanPermissionState,
    onIntent: (ServersIntent) -> Unit,
) {
    Text(stringResource(R.string.lan_permission_needed))
    OutlinedButton({ onIntent(ServersIntent.Authorize) }) { Text(stringResource(R.string.allow_lan)) }
    if (permission == LanPermissionState.DENIED_OR_REVOKED) {
        TextButton({ onIntent(ServersIntent.OpenSettings) }) { Text(stringResource(R.string.system_app_settings)) }
    }
}

@Composable
private fun ServerIcon() {
    Box(modifier = Modifier.size(MediaBrowserLeadingSize), contentAlignment = Alignment.Center) {
        Icon(painterResource(R.drawable.ic_server), contentDescription = null)
    }
}

@Composable
private fun ServerRow(
    server: MonitoredServer,
    enabled: Boolean = true,
    permission: LanPermissionState = LanPermissionState.GRANTED,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val status =
        if (permission != LanPermissionState.GRANTED) {
            stringResource(if (permission == LanPermissionState.NOT_REQUESTED) R.string.lan_not_requested else R.string.lan_denied)
        } else {
            when (val probe = server.status) {
                null -> {
                    stringResource(R.string.lan_checking)
                }

                is ProbeResult.Online -> {
                    stringResource(
                        when (probe.authStatus) {
                            AuthStatus.AUTHENTICATED -> R.string.lan_online
                            AuthStatus.SHARE_UNAVAILABLE -> R.string.lan_share_unavailable
                            AuthStatus.REQUIRED -> R.string.lan_login_needed
                            AuthStatus.REJECTED -> R.string.lan_credentials_rejected
                        },
                    )
                }

                is ProbeResult.Offline -> {
                    stringResource(R.string.lan_offline, probe.reason)
                }
            }
        }
    MediaBrowserRow(
        title = server.config.displayName,
        subtitle = status,
        leading = { ServerIcon() },
        trailing = trailing,
        enabled = enabled,
        onClick = onClick,
        onLongClick = onLongClick,
    )
}

/**
 * 列出已保存服务器，提供新增及编辑配置入口。
 *
 * @param state 已配置服务器与可用状态。
 * @param onIntent 处理新增或选中配置的操作。
 * @param onBack 离开服务器管理页。
 */
@Composable
fun LanServersManageScreen(
    state: ServersState,
    onIntent: (ServersIntent) -> Unit,
    onBack: () -> Unit,
) {
    AppPage(stringResource(R.string.manage_lan), onBack) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 16.dp, bottom = LocalBottomSystemInset.current + 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.permission != LanPermissionState.GRANTED) {
                item {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        LanPermissionActions(state.permission, onIntent)
                    }
                }
            }
            item {
                Button(
                    { onIntent(ServersIntent.RequestAdd) },
                    modifier = Modifier.padding(horizontal = 16.dp),
                ) { Text(stringResource(R.string.add_server)) }
            }
            items(state.servers, key = { it.config.serverId }) { server ->
                ServerRow(
                    server = server,
                    permission = state.permission,
                    onClick = { onIntent(ServersIntent.Edit(server.config)) },
                )
            }
            if (state.servers.isEmpty()) {
                item {
                    Text(stringResource(R.string.no_servers), Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
}
