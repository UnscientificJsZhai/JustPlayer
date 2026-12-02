package com.unscientificjszhai.justplayer.ui.lan

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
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
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.domain.model.AuthStatus
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.ui.components.AppPage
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
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { model.dispatch(ServersIntent.Refresh) }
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
}

/**
 * 展示首页的在线服务器、可展开的离线服务器和权限入口。
 *
 * @param state 已配置服务器的探测结果及局域网权限。
 * @param onIntent 处理授权、刷新、登录、浏览与管理操作。
 */
@Composable
fun LanServersSection(
    state: ServersState,
    onIntent: (ServersIntent) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val permissionText =
            stringResource(
                when (state.permission) {
                    LanPermissionState.GRANTED -> R.string.lan_granted
                    LanPermissionState.NOT_REQUESTED -> R.string.lan_not_requested
                    LanPermissionState.DENIED_OR_REVOKED -> R.string.lan_denied
                },
            )
        Text(
            stringResource(R.string.lan_servers),
            modifier =
                Modifier.semantics {
                    stateDescription = permissionText
                },
            style = MaterialTheme.typography.titleLarge,
        )
        Text(permissionText)
        if (state.permission != LanPermissionState.GRANTED) {
            LanPermissionActions(state.permission, onIntent)
        } else {
            if (state.servers.isEmpty()) Text(stringResource(R.string.no_servers))
            state.servers.filter { it.status !is ProbeResult.Offline }.forEach { server ->
                ServerRow(server, Modifier.clickable(enabled = server.status != null) { onIntent(ServersIntent.Browse(server)) })
            }
            val offline = state.servers.filter { it.status is ProbeResult.Offline }
            if (offline.isNotEmpty()) {
                val expansion = stringResource(if (expanded) R.string.offline_expanded else R.string.offline_collapsed, offline.size)
                TextButton({ expanded = !expanded }, Modifier.semantics { stateDescription = expansion }) {
                    Text(stringResource(if (expanded) R.string.hide_offline else R.string.show_offline, offline.size))
                }
                if (expanded) {
                    offline.forEach { server ->
                        ListItem(
                            headlineContent = { Text(server.config.displayName) },
                            supportingContent = { Text((server.status as ProbeResult.Offline).reason) },
                            trailingContent = {
                                TextButton(
                                    { onIntent(ServersIntent.Retry(server.config.serverId)) },
                                ) { Text(stringResource(R.string.retry_lan)) }
                            },
                        )
                    }
                }
            }
        }
        Row {
            TextButton({ onIntent(ServersIntent.Manage) }) { Text(stringResource(R.string.manage_lan)) }
            if (state.permission == LanPermissionState.GRANTED && state.servers.isNotEmpty()) {
                TextButton({ onIntent(ServersIntent.Refresh) }) { Text(stringResource(R.string.refresh_servers)) }
            }
        }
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
private fun ServerRow(
    server: MonitoredServer,
    modifier: Modifier,
    permission: LanPermissionState = LanPermissionState.GRANTED,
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
    ListItem(
        headlineContent = { Text(server.config.displayName) },
        supportingContent = { Text(status) },
        leadingContent = { Icon(painterResource(R.drawable.ic_server), contentDescription = null) },
        modifier = modifier,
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
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.permission != LanPermissionState.GRANTED) {
                item { Column { LanPermissionActions(state.permission, onIntent) } }
            }
            item { Button({ onIntent(ServersIntent.Add) }) { Text(stringResource(R.string.add_server)) } }
            items(state.servers, key = { it.config.serverId }) { server ->
                ServerRow(server, Modifier.fillMaxWidth().clickable { onIntent(ServersIntent.Edit(server.config)) }, state.permission)
            }
            if (state.servers.isEmpty()) item { Text(stringResource(R.string.no_servers)) }
        }
    }
}
