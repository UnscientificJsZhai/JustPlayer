package com.unscientificjszhai.justplayer.ui.lan

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton

/**
 * 显示自适应的服务器添加、编辑或登录表单。
 *
 * @param initial 当前编辑或登录所用的初始配置。
 * @param login 为真时仅填写认证所需信息。
 * @param existing 是否正在处理已经保存的服务器。
 * @param busy 当前是否正在连接服务器。
 * @param error 可显示的操作错误字符串资源。
 * @param modifier 应用于表单外层的布局修饰符。
 * @param iconActions 使用图标显示确认与取消动作。
 * @param cancelEnabled 验证期间可取消，配置开始写入后关闭取消入口。
 * @param onIntent 接收表单提交、凭据清理、删除及关闭动作。
 */
@Composable
internal fun ServerEditor(
    initial: LanServerConfig,
    login: Boolean,
    existing: Boolean,
    busy: Boolean,
    error: Int?,
    modifier: Modifier = Modifier,
    iconActions: Boolean = false,
    cancelEnabled: Boolean = true,
    onIntent: (ServersIntent) -> Unit,
) {
    val id = initial.serverId
    var address by rememberSaveable(id, login) { mutableStateOf(initial.host) }
    var name by rememberSaveable(id, login) { mutableStateOf(initial.displayName) }
    var protocol by rememberSaveable(id, login) { mutableStateOf(initial.protocol) }
    var port by rememberSaveable(id, login) {
        mutableStateOf(
            initial.port
                .takeUnless { it == initial.protocol.defaultPort }
                ?.toString()
                .orEmpty(),
        )
    }
    var path by rememberSaveable(id, login) { mutableStateOf(initial.shareOrBasePath) }
    var anonymous by rememberSaveable(id, login) { mutableStateOf(initial.anonymousAccess && !login) }
    var username by rememberSaveable(id, login) { mutableStateOf(initial.username) }
    // 密码只存活于当前表单，可跨布局变化保留。
    var password by remember(id, login) { mutableStateOf("") }
    var rememberPassword by rememberSaveable(id, login) {
        mutableStateOf((login && initial.anonymousAccess) || initial.savePasswordEnabled)
    }
    var moreOptions by rememberSaveable(id, login) { mutableStateOf(false) }
    var revealAdvancedFields by remember(id, login) { mutableStateOf(false) }
    var attempted by rememberSaveable(id, login) { mutableStateOf(false) }

    LaunchedEffect(error) {
        when (error) {
            R.string.lan_authentication_required -> {
                anonymous = false
                attempted = false
            }

            R.string.lan_login_failed -> {
                anonymous = false
            }

            R.string.lan_browse_root_failed, R.string.lan_smb_shares_unavailable -> {
                moreOptions = true
            }
        }
    }

    val parsed = parseLanServerAddress(address, protocol)
    val currentProtocol = parsed?.protocol ?: protocol
    val resolved = resolveLanServerAddress(address, protocol, port, path)
    val invalidAddress = attempted && !login && parsed == null
    val invalidPort = attempted && !login && port.isNotBlank() && parseLanServerPort(port.trim()) == null
    val invalidPath = attempted && !login && parsed != null && !invalidPort && resolved == null
    val invalidUsername = attempted && !anonymous && username.isBlank()
    val invalidPassword = attempted && !anonymous && (login || !existing) && password.isEmpty()
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current

    val submit: () -> Unit = submit@{
        if (busy) return@submit
        attempted = true
        if (!anonymous && (username.isBlank() || ((login || !existing) && password.isEmpty()))) return@submit
        if (!login && parsed != null && resolved == null) {
            moreOptions = true
        }
        val endpoint = if (login) null else resolved ?: return@submit
        val config =
            initial.copy(
                displayName = endpoint?.let { name.trim().ifEmpty { it.host } } ?: initial.displayName,
                protocol = endpoint?.protocol ?: initial.protocol,
                host = endpoint?.host ?: initial.host,
                port = endpoint?.port ?: initial.port,
                shareOrBasePath = endpoint?.path ?: initial.shareOrBasePath,
                anonymousAccess = anonymous,
                username = if (anonymous) "" else username.trim(),
                savePasswordEnabled = !anonymous && rememberPassword,
            )
        keyboard?.hide()
        focus.clearFocus()
        onIntent(
            ServersIntent.Save(
                config,
                password.takeIf { !anonymous && it.isNotEmpty() },
                openAfter = login || !existing,
                existing = existing,
            ),
        )
    }

    val title =
        stringResource(
            when {
                login -> R.string.login_server
                existing -> R.string.edit_server
                else -> R.string.add_server
            },
        )
    val confirm =
        stringResource(
            when {
                busy -> R.string.server_connecting
                login -> R.string.login_server
                existing -> R.string.save
                else -> R.string.server_connect_add
            },
        )
    ServerFormDialog(
        title = title,
        confirm = confirm,
        busy = busy,
        modifier = modifier,
        iconActions = iconActions,
        cancelEnabled = cancelEnabled,
        onDismiss = { onIntent(ServersIntent.Dismiss) },
        onConfirm = submit,
    ) {
        if (login) {
            Text(initial.displayName, style = MaterialTheme.typography.titleMedium)
        } else {
            ServerTextField(
                value = address,
                change = { next ->
                    val nextEndpoint = parseLanServerAddress(next, protocol)
                    if (nextEndpoint != null) {
                        if ("://" in next || nextEndpoint.explicitPort) port = ""
                        if ("://" in next || nextEndpoint.path.isNotEmpty()) path = ""
                    }
                    address = next
                },
                label = R.string.server_address,
                enabled = !busy,
                keyboardType = KeyboardType.Uri,
                error = R.string.server_address_invalid.takeIf { invalidAddress },
                onDone = submit,
            )
            ProtocolPicker(currentProtocol, enabled = !busy) { next ->
                val prefix =
                    when (next) {
                        LanProtocol.SMB -> "smb"
                        LanProtocol.FTP -> "ftp"
                        LanProtocol.WEBDAV_HTTP -> "http"
                        LanProtocol.WEBDAV_HTTPS -> "https"
                    }
                if (address.contains("://")) {
                    address = prefix + "://" + address.substringAfter("://")
                }
                protocol = next
            }
        }
        error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        if (!login) {
            AnonymousAccessSwitch(anonymous, enabled = !busy) { enabled ->
                anonymous = enabled
            }
        }
        if (!anonymous) {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                ServerTextField(
                    value = username,
                    change = { username = it },
                    label = R.string.server_user,
                    enabled = !busy,
                    keyboardType = KeyboardType.Ascii,
                    error = R.string.server_field_required.takeIf { invalidUsername },
                )
                ServerTextField(
                    value = password,
                    change = { password = it },
                    label = R.string.server_password,
                    enabled = !busy,
                    keyboardType = KeyboardType.Password,
                    error = R.string.server_field_required.takeIf { invalidPassword },
                    onDone = submit,
                )
                CheckRow(R.string.remember_password, rememberPassword, enabled = !busy) {
                    rememberPassword = it
                    if (!it && existing && initial.savePasswordEnabled) onIntent(ServersIntent.DisableSaving(initial))
                }
            }
        }

        if (!login) {
            val dialogKeyboard = LocalSoftwareKeyboardController.current
            val dialogFocus = LocalFocusManager.current
            val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            MoreOptionsButton(moreOptions, enabled = !busy) {
                if (keyboardVisible) {
                    dialogFocus.clearFocus()
                    dialogKeyboard?.hide()
                }
                revealAdvancedFields = !moreOptions
                moreOptions = !moreOptions
            }
            if (moreOptions) {
                ServerTextField(
                    name,
                    { name = it },
                    R.string.server_name,
                    enabled = !busy,
                    placeholder = parsed?.host,
                    revealOnShow = revealAdvancedFields,
                )
                ServerTextField(
                    port,
                    { port = it },
                    R.string.server_port,
                    enabled = !busy,
                    keyboardType = KeyboardType.Number,
                    placeholder =
                        if (parsed?.explicitPort == true) {
                            parsed.port.toString()
                        } else {
                            stringResource(R.string.server_default_port, currentProtocol.defaultPort)
                        },
                    error = R.string.server_port_invalid.takeIf { invalidPort },
                )
                ServerTextField(
                    path,
                    { path = it },
                    if (currentProtocol == LanProtocol.SMB) R.string.smb_share else R.string.server_path,
                    enabled = !busy,
                    keyboardType = KeyboardType.Uri,
                    placeholder = parsed?.path?.takeIf { it.isNotEmpty() },
                    error = R.string.lan_invalid_config.takeIf { invalidPath },
                    onDone = submit,
                )
                if (existing) {
                    TextButton({
                        password = ""
                        onIntent(ServersIntent.Forget(id))
                    }, enabled = !busy) { Text(stringResource(R.string.forget_password)) }
                    TextButton({ onIntent(ServersIntent.Remove(initial)) }, enabled = !busy) {
                        Text(stringResource(R.string.remove_server))
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerFormDialog(
    title: String,
    confirm: String,
    busy: Boolean,
    modifier: Modifier,
    iconActions: Boolean,
    cancelEnabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    content: @Composable () -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val fullScreen = LocalWindowInfo.current.containerDpSize.height < 600.dp * fontScale
    val scroll = rememberScrollState()
    Dialog(
        onDismissRequest = { if (cancelEnabled) onDismiss() },
        properties =
            DialogProperties(
                dismissOnClickOutside = false,
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
                windowTitle = title,
            ),
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier =
                    if (fullScreen) {
                        modifier.fillMaxSize()
                    } else {
                        modifier
                            .windowInsetsPadding(WindowInsets.safeDrawing)
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                            .widthIn(max = 520.dp)
                            .fillMaxWidth()
                    },
                shape = if (fullScreen) RectangleShape else MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Layout(
                    modifier =
                        Modifier
                            .then(if (fullScreen) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier)
                            .padding(horizontal = if (fullScreen) 20.dp else 24.dp),
                    content = {
                        Column {
                            Text(
                                title,
                                modifier = Modifier.padding(top = if (fullScreen) 16.dp else 24.dp, bottom = 12.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.headlineSmall,
                            )
                        }
                        Column(
                            modifier =
                                Modifier
                                    .verticalScroll(scroll)
                                    .padding(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            content()
                        }
                        ServerFormActions(confirm, busy, cancelEnabled, iconActions, onDismiss, onConfirm)
                        ServerFormActions(confirm, busy, cancelEnabled, true, onDismiss, onConfirm)
                        Box {
                            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    },
                ) { children, constraints ->
                    val width = constraints.maxWidth
                    // 软键盘占用大部分窗口时，只保留水平方向的常规内边距。
                    val bottomPadding = if (constraints.maxHeight >= 264.dp.roundToPx()) 16.dp.roundToPx() else 0
                    val height = constraints.maxHeight - bottomPadding
                    val showTitle = height >= 224.dp.roundToPx()
                    val sideBySide = width >= 220.dp.roundToPx() && height < 156.dp.roundToPx()
                    val compactActions = sideBySide && width < (380 * fontScale.coerceAtLeast(1f)).dp.roundToPx()
                    val gap = if (sideBySide) 12.dp.roundToPx() else 0
                    val header = children[0].measure(Constraints(maxWidth = width, maxHeight = if (showTitle) height else 0))
                    val progress = children[4].measure(Constraints(maxWidth = width, maxHeight = height - header.height))
                    val bodyTop = header.height + progress.height
                    val actions =
                        children[if (compactActions) 3 else 2].measure(
                            Constraints(
                                minWidth = if (sideBySide) 0 else width,
                                maxWidth = if (sideBySide) width / 2 else width,
                                maxHeight = height - bodyTop,
                            ),
                        )
                    val bodyWidth = if (sideBySide) width - actions.width - gap else width
                    val bodyHeight = if (sideBySide) height - bodyTop else height - bodyTop - actions.height
                    val fields =
                        children[1].measure(
                            Constraints(
                                minWidth = bodyWidth,
                                maxWidth = bodyWidth,
                                minHeight = if (fullScreen) bodyHeight else 0,
                                maxHeight = bodyHeight,
                            ),
                        )
                    val contentHeight = if (sideBySide) maxOf(fields.height, actions.height) else fields.height + actions.height
                    layout(width, bodyTop + contentHeight + bottomPadding) {
                        if (showTitle) header.placeRelative(0, 0)
                        progress.placeRelative(0, header.height)
                        fields.placeRelative(0, bodyTop)
                        // 极矮横屏把操作放到输入区右侧，两者共用键盘上方的高度。
                        val buttonTop = if (sideBySide) bodyTop + (contentHeight - actions.height) / 2 else bodyTop + fields.height
                        actions.placeRelative(width - actions.width, buttonTop)
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerFormActions(
    confirm: String,
    busy: Boolean,
    cancelEnabled: Boolean,
    iconActions: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    Row(
        modifier = Modifier.padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ServerDialogAction(
            stringResource(R.string.cancel),
            if (iconActions) R.drawable.ic_close else null,
            enabled = cancelEnabled,
            primary = false,
            onClick = onDismiss,
        )
        ServerDialogAction(
            confirm,
            if (iconActions) R.drawable.ic_check else null,
            enabled = !busy,
            primary = true,
            onClick = onConfirm,
        )
    }
}

@Composable
private fun ServerDialogAction(
    label: String,
    @DrawableRes icon: Int?,
    enabled: Boolean,
    primary: Boolean,
    onClick: () -> Unit,
) {
    when {
        icon != null -> AccessibleIconButton(icon, label, onClick, enabled = enabled)
        primary -> Button(onClick, enabled = enabled) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        else -> TextButton(onClick, enabled = enabled) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

@Composable
private fun ProtocolPicker(
    protocol: LanProtocol,
    enabled: Boolean,
    onSelected: (LanProtocol) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth(),
            enabled = enabled,
            shape = MaterialTheme.shapes.medium,
        ) {
            Text(
                stringResource(R.string.protocol_selection, protocolLabel(protocol)),
                modifier = Modifier.weight(1f),
            )
            ExpandIndicator(expanded)
        }
        DropdownMenu(expanded, { expanded = false }) {
            LanProtocol.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(protocolLabel(option)) },
                    onClick = {
                        onSelected(option)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun AnonymousAccessSwitch(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
                    .heightIn(min = 56.dp)
                    .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.anonymous_access),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
            )
            Switch(checked = checked, onCheckedChange = null, enabled = enabled)
        }
    }
}

@Composable
private fun MoreOptionsButton(
    expanded: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val description = stringResource(if (expanded) R.string.server_more_expanded else R.string.server_more_collapsed)
    Surface(
        onClick = onClick,
        modifier =
            Modifier
                .fillMaxWidth()
                .semantics {
                    role = Role.Button
                    stateDescription = description
                },
        enabled = enabled,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier.heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.server_more_options),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
            )
            ExpandIndicator(expanded)
        }
    }
}

@Composable
private fun ExpandIndicator(expanded: Boolean) {
    Icon(
        painter = painterResource(R.drawable.ic_expand_more),
        contentDescription = null,
        modifier = Modifier.rotate(if (expanded) 180f else 0f),
    )
}

@Composable
private fun ServerTextField(
    value: String,
    change: (String) -> Unit,
    label: Int,
    enabled: Boolean,
    keyboardType: KeyboardType = KeyboardType.Text,
    error: Int? = null,
    placeholder: String? = null,
    revealOnShow: Boolean = false,
    onDone: (() -> Unit)? = null,
) {
    val requester = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(revealOnShow) {
        if (revealOnShow) {
            // 展开时把首个新字段移入可见区域，避免新内容只出现在当前视口下方。
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    LaunchedEffect(focused, imeBottom) {
        if (focused) {
            withFrameNanos { }
            requester.bringIntoView()
        }
    }
    OutlinedTextField(
        value = value,
        onValueChange = change,
        label = { Text(stringResource(label)) },
        placeholder = placeholder?.let { { Text(it) } },
        enabled = enabled,
        singleLine = true,
        isError = error != null,
        supportingText = error?.let { { Text(stringResource(it)) } },
        visualTransformation = if (keyboardType == KeyboardType.Password) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions =
            KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = keyboardType,
                imeAction = if (onDone == null) ImeAction.Next else ImeAction.Done,
            ),
        keyboardActions = KeyboardActions(onDone = onDone?.let { { it() } }),
        modifier =
            Modifier
                .fillMaxWidth()
                .bringIntoViewRequester(requester)
                .onFocusChanged { focused = it.hasFocus },
    )
}

@Composable
private fun CheckRow(
    label: Int,
    checked: Boolean,
    enabled: Boolean,
    change: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = change),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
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
