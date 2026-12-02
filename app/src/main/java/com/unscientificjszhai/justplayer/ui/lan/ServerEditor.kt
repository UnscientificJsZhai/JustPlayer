package com.unscientificjszhai.justplayer.ui.lan

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton

/**
 * 显示服务器配置或登录表单，并只在输入有效时允许提交。
 *
 * @param initial 当前编辑或登录所用的初始配置。
 * @param login 为真时仅填写认证所需信息。
 * @param existing 是否正在处理已经保存的服务器。
 * @param busy 提交尚未完成时禁用重复操作。
 * @param error 可显示的操作错误字符串资源。
 * @param iconActions 使用图标显示确认与取消动作。
 * @param onIntent 接收表单提交、凭据清理、删除及关闭动作。
 */
@Composable
internal fun ServerEditor(
    initial: LanServerConfig,
    login: Boolean,
    existing: Boolean,
    busy: Boolean,
    error: Int?,
    iconActions: Boolean = false,
    onIntent: (ServersIntent) -> Unit,
) {
    val id = initial.serverId
    var name by rememberSaveable(id) { mutableStateOf(initial.displayName) }
    var protocol by rememberSaveable(id) { mutableStateOf(initial.protocol) }
    var host by rememberSaveable(id) { mutableStateOf(initial.host) }
    var port by rememberSaveable(id) { mutableStateOf(initial.port.toString()) }
    var base by rememberSaveable(id) { mutableStateOf(initial.shareOrBasePath) }
    var anonymous by rememberSaveable(id) { mutableStateOf(initial.anonymousAccess && !login) }
    var username by rememberSaveable(id) { mutableStateOf(initial.username) }
    // 密码只在本次输入中存活，不写入 savedInstanceState。
    var password by remember(id) { mutableStateOf("") }
    var rememberPassword by rememberSaveable(id) {
        mutableStateOf(
            if (login &&
                initial.anonymousAccess
            ) {
                true
            } else {
                initial.savePasswordEnabled
            },
        )
    }
    var options by remember { mutableStateOf(false) }
    val validPort = port.toIntOrNull()?.takeIf { it in 1..65535 }
    val valid =
        name.isNotBlank() && host.isNotBlank() && validPort != null &&
            (anonymous || username.isNotBlank()) && (protocol != LanProtocol.SMB || base.isNotBlank()) && (!login || password.isNotEmpty())
    AlertDialog(
        onDismissRequest = { if (!busy) onIntent(ServersIntent.Dismiss) },
        title = {
            Text(
                stringResource(
                    if (login) {
                        R.string.login_server
                    } else if (existing) {
                        R.string.edit_server
                    } else {
                        R.string.add_server
                    },
                ),
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (login) {
                    Text(initial.displayName, style = MaterialTheme.typography.titleMedium)
                } else {
                    ServerTextField(name, { name = it }, R.string.server_name, KeyboardOptions(autoCorrectEnabled = false))
                    TextButton({ options = true }) { Text(stringResource(R.string.protocol_selection, protocolLabel(protocol))) }
                    DropdownMenu(options, { options = false }) {
                        LanProtocol.entries.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(protocolLabel(option)) },
                                onClick = {
                                    if (port.toIntOrNull() == protocol.defaultPort) port = option.defaultPort.toString()
                                    protocol = option
                                    options = false
                                },
                            )
                        }
                    }
                    ServerTextField(
                        host,
                        { host = it },
                        R.string.server_host,
                        KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            autoCorrectEnabled = false,
                            capitalization = KeyboardCapitalization.None,
                        ),
                    )
                    OutlinedTextField(port, {
                        port = it
                    }, label = {
                        Text(stringResource(R.string.server_port))
                    }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    ServerTextField(
                        base,
                        { base = it },
                        if (protocol == LanProtocol.SMB) R.string.smb_share else R.string.server_path,
                        KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            autoCorrectEnabled = false,
                            capitalization = KeyboardCapitalization.None,
                        ),
                    )
                    CheckRow(R.string.anonymous_access, anonymous) { anonymous = it }
                }
                if (!anonymous) {
                    ServerTextField(
                        username,
                        { username = it },
                        R.string.server_user,
                        KeyboardOptions(
                            keyboardType = KeyboardType.Ascii,
                            autoCorrectEnabled = false,
                            capitalization = KeyboardCapitalization.None,
                        ),
                    )
                    OutlinedTextField(
                        password,
                        { password = it },
                        label = { Text(stringResource(R.string.server_password)) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    CheckRow(R.string.remember_password, rememberPassword) {
                        rememberPassword = it
                        if (!it && existing && initial.savePasswordEnabled) onIntent(ServersIntent.DisableSaving(initial))
                    }
                }
                if (existing && !login) {
                    TextButton({
                        password = ""
                        onIntent(ServersIntent.Forget(id))
                    }, enabled = !busy) { Text(stringResource(R.string.forget_password)) }
                    TextButton(
                        { onIntent(ServersIntent.Remove(initial)) },
                        enabled = !busy,
                    ) { Text(stringResource(R.string.remove_server)) }
                }
                error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            ServerDialogAction(
                label = stringResource(if (login) R.string.login_server else R.string.save_server),
                icon = if (iconActions) R.drawable.ic_check else null,
                enabled = !busy && valid,
                onClick = {
                    val config =
                        initial.copy(
                            displayName = name.trim(),
                            protocol = protocol,
                            host = host.trim(),
                            port = checkNotNull(validPort),
                            shareOrBasePath = base.trim(),
                            anonymousAccess = anonymous,
                            username = if (anonymous) "" else username.trim(),
                            savePasswordEnabled = !anonymous && rememberPassword,
                        )
                    onIntent(ServersIntent.Save(config, password.takeIf { !anonymous && it.isNotEmpty() }, login, existing))
                },
            )
        },
        dismissButton = {
            ServerDialogAction(stringResource(R.string.cancel), if (iconActions) R.drawable.ic_close else null, enabled = !busy) {
                onIntent(ServersIntent.Dismiss)
            }
        },
    )
}

@Composable
private fun ServerDialogAction(
    label: String,
    @DrawableRes icon: Int?,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    if (icon == null) {
        TextButton(onClick, enabled = enabled) { Text(label) }
    } else {
        AccessibleIconButton(icon, label, onClick, enabled = enabled)
    }
}

@Composable
private fun ServerTextField(
    value: String,
    change: (String) -> Unit,
    label: Int,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
) {
    OutlinedTextField(
        value,
        change,
        label = { Text(stringResource(label)) },
        singleLine = true,
        keyboardOptions = keyboardOptions,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun CheckRow(
    label: Int,
    checked: Boolean,
    change: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null)
        Text(stringResource(label))
    }
}

private fun protocolLabel(protocol: LanProtocol): String =
    when (protocol) {
        LanProtocol.SMB -> "SMB 2/3"
        LanProtocol.FTP -> "FTP"
        LanProtocol.WEBDAV_HTTP -> "WebDAV (HTTP)"
        LanProtocol.WEBDAV_HTTPS -> "WebDAV (HTTPS)"
    }
