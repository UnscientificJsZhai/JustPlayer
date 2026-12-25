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
import androidx.compose.runtime.MutableState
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
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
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
import com.unscientificjszhai.justplayer.core.permissions.isLanHost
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
 * @param hasLanPermission 当前是否具备局域网访问权限。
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
    hasLanPermission: Boolean = true,
    onIntent: (ServersIntent) -> Unit,
) {
    val details = rememberServerEndpoint(initial, login)
    val credentials = rememberServerCredentials(initial, login)
    val advanced = rememberServerAdvancedFields(initial.serverId, login)
    var attempted by rememberSaveable(initial.serverId, login) { mutableStateOf(false) }

    LaunchedEffect(error) {
        when (error) {
            R.string.lan_authentication_required -> {
                credentials.anonymous = false
                attempted = false
            }

            R.string.lan_login_failed -> {
                credentials.anonymous = false
            }

            R.string.lan_browse_root_failed, R.string.lan_smb_shares_unavailable -> {
                advanced.expanded = true
            }
        }
    }

    val endpoint = validateServerEndpoint(details, attempted, login)
    val credentialsRequired = login || !existing
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current

    val submit: () -> Unit = submit@{
        if (busy) return@submit
        attempted = true
        if (!credentials.valid(credentialsRequired)) return@submit
        if (!login && endpoint.parsed != null && endpoint.resolved == null) {
            advanced.expanded = true
        }
        val submittedEndpoint = if (login) null else endpoint.resolved ?: return@submit
        val config = serverConfig(initial, submittedEndpoint, details.name, credentials)
        keyboard?.hide()
        focus.clearFocus()
        onIntent(
            ServersIntent.Save(
                config,
                credentials.password.takeIf { !credentials.anonymous && it.isNotEmpty() },
                openAfter = credentialsRequired,
                existing = existing,
            ),
        )
    }

    ServerFormDialog(
        presentation = serverDialogPresentation(login, existing, busy, iconActions, cancelEnabled),
        modifier = modifier,
        onDismiss = { onIntent(ServersIntent.Dismiss) },
        onConfirm = submit,
    ) {
        if (login) {
            Text(initial.displayName, style = MaterialTheme.typography.titleMedium)
        } else {
            ServerBasicFields(details, endpoint, busy, submit, hasLanPermission) {
                onIntent(ServersIntent.Authorize)
            }
        }
        error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        if (!login) AnonymousAccessSwitch(credentials.anonymous, enabled = !busy) { credentials.anonymous = it }
        if (!credentials.anonymous) {
            ServerCredentialFields(credentials, busy, attempted, credentialsRequired, submit) {
                if (existing && initial.savePasswordEnabled) onIntent(ServersIntent.DisableSaving(initial))
            }
        }
        if (!login) {
            ServerAdvancedFields(details, advanced, endpoint, busy, submit) {
                if (existing) {
                    TextButton({
                        credentials.password = ""
                        onIntent(ServersIntent.Forget(initial.serverId))
                    }, enabled = !busy) { Text(stringResource(R.string.forget_password)) }
                    TextButton({ onIntent(ServersIntent.Remove(initial)) }, enabled = !busy) {
                        Text(stringResource(R.string.remove_server))
                    }
                }
            }
        }
    }
}

/** 地址与覆盖字段共享的表单状态，输入由各自的可保存状态持有。 */
private class ServerEndpointFields(
    address: MutableState<String>,
    name: MutableState<String>,
    protocol: MutableState<LanProtocol>,
    port: MutableState<String>,
    path: MutableState<String>,
) {
    var address by address
    var name by name
    var protocol by protocol
    var port by port
    var path by path
}

/** 认证字段状态，密码只在当前表单实例中保留。 */
private class ServerCredentialsFields(
    anonymous: MutableState<Boolean>,
    username: MutableState<String>,
    password: MutableState<String>,
    rememberPassword: MutableState<Boolean>,
) {
    var anonymous by anonymous
    var username by username
    var password by password
    var rememberPassword by rememberPassword

    fun valid(passwordRequired: Boolean): Boolean =
        anonymous || (username.isNotBlank() && (!passwordRequired || password.isNotEmpty()))
}

/** 高级选项的展开状态和首次显示时的定位请求。 */
private class ServerAdvancedState(
    expanded: MutableState<Boolean>,
    reveal: MutableState<Boolean>,
) {
    var expanded by expanded
    var reveal by reveal
}

/**
 * 对连接字段的一次解析及对应的表单反馈。
 *
 * @property parsed 服务器地址直接提供的连接信息。
 * @property resolved 合并端口和路径覆盖后的连接信息。
 * @property protocol 当前输入使用的连接协议。
 * @property addressError 地址输入框显示的错误资源。
 * @property portError 端口输入框显示的错误资源。
 * @property pathError 路径输入框显示的错误资源。
 */
private data class ServerEndpointValidation(
    val parsed: LanServerAddress?,
    val resolved: LanServerAddress?,
    val protocol: LanProtocol,
    val addressError: Int?,
    val portError: Int?,
    val pathError: Int?,
)

/**
 * 控制服务器表单对话框的标题、忙碌提示和操作方式。
 *
 * @property title 对话框及窗口标题。
 * @property confirm 确认操作的文案。
 * @property busy 是否显示连接进度。
 * @property iconActions 是否使用图标按钮。
 * @property cancelEnabled 当前是否允许关闭表单。
 */
private data class ServerDialogPresentation(
    val title: String,
    val confirm: String,
    val busy: Boolean,
    val iconActions: Boolean,
    val cancelEnabled: Boolean,
)

@Composable
private fun rememberServerEndpoint(initial: LanServerConfig, login: Boolean): ServerEndpointFields {
    val id = initial.serverId
    return ServerEndpointFields(
        address = rememberSaveable(id, login) { mutableStateOf(initial.host) },
        name = rememberSaveable(id, login) { mutableStateOf(initial.displayName) },
        protocol = rememberSaveable(id, login) { mutableStateOf(initial.protocol) },
        port = rememberSaveable(id, login) {
            mutableStateOf(initial.port.takeUnless { it == initial.protocol.defaultPort }?.toString().orEmpty())
        },
        path = rememberSaveable(id, login) { mutableStateOf(initial.shareOrBasePath) },
    )
}

@Composable
private fun rememberServerCredentials(initial: LanServerConfig, login: Boolean): ServerCredentialsFields {
    val id = initial.serverId
    return ServerCredentialsFields(
        anonymous = rememberSaveable(id, login) { mutableStateOf(initial.anonymousAccess && !login) },
        username = rememberSaveable(id, login) { mutableStateOf(initial.username) },
        // 密码只存活于当前表单，可跨布局变化保留。
        password = remember(id, login) { mutableStateOf("") },
        rememberPassword = rememberSaveable(id, login) {
            mutableStateOf((login && initial.anonymousAccess) || initial.savePasswordEnabled)
        },
    )
}

@Composable
private fun rememberServerAdvancedFields(id: String, login: Boolean): ServerAdvancedState =
    ServerAdvancedState(
        expanded = rememberSaveable(id, login) { mutableStateOf(false) },
        reveal = remember(id, login) { mutableStateOf(false) },
    )

private fun serverConfig(
    initial: LanServerConfig,
    submittedEndpoint: LanServerAddress?,
    name: String,
    credentials: ServerCredentialsFields,
): LanServerConfig =
    initial.copy(
        displayName = submittedEndpoint?.let { name.trim().ifEmpty { it.host } } ?: initial.displayName,
        protocol = submittedEndpoint?.protocol ?: initial.protocol,
        host = submittedEndpoint?.host ?: initial.host,
        port = submittedEndpoint?.port ?: initial.port,
        shareOrBasePath = submittedEndpoint?.path ?: initial.shareOrBasePath,
        anonymousAccess = credentials.anonymous,
        username = if (credentials.anonymous) "" else credentials.username.trim(),
        savePasswordEnabled = !credentials.anonymous && credentials.rememberPassword,
    )

private fun validateServerEndpoint(fields: ServerEndpointFields, attempted: Boolean, login: Boolean): ServerEndpointValidation {
    val showErrors = attempted && !login
    val parsed = parseLanServerAddress(fields.address, fields.protocol)
    val resolved = resolveLanServerAddress(fields.address, fields.protocol, fields.port, fields.path)
    val invalidAddress = showErrors && parsed == null
    val invalidPort = showErrors && fields.port.isNotBlank() && parseLanServerPort(fields.port.trim()) == null
    val invalidPath = showErrors && parsed != null && !invalidPort && resolved == null
    return ServerEndpointValidation(
        parsed,
        resolved,
        parsed?.protocol ?: fields.protocol,
        R.string.server_address_invalid.takeIf { invalidAddress },
        R.string.server_port_invalid.takeIf { invalidPort },
        R.string.lan_invalid_config.takeIf { invalidPath },
    )
}

@Composable
private fun ServerBasicFields(
    fields: ServerEndpointFields,
    validation: ServerEndpointValidation,
    busy: Boolean,
    submit: () -> Unit,
    hasLanPermission: Boolean,
    onAuthorize: () -> Unit,
) {
    ServerTextField(
        value = fields.address,
        change = { next ->
            val endpoint = parseLanServerAddress(next, fields.protocol)
            if (endpoint != null) {
                if ("://" in next || endpoint.explicitPort) fields.port = ""
                if ("://" in next || endpoint.path.isNotEmpty()) fields.path = ""
            }
            fields.address = next
        },
        label = R.string.server_address,
        enabled = !busy,
        keyboardType = KeyboardType.Uri,
        error = validation.addressError,
        onDone = submit,
    )
    if (!hasLanPermission && validation.parsed?.host?.let(::isLanHost) == true) {
        LanPermissionHint(enabled = !busy, onAuthorize = onAuthorize)
    }
    ProtocolPicker(validation.protocol, enabled = !busy) { next ->
        val prefix =
            when (next) {
                LanProtocol.SMB -> "smb"
                LanProtocol.FTP -> "ftp"
                LanProtocol.WEBDAV_HTTP -> "http"
                LanProtocol.WEBDAV_HTTPS -> "https"
            }
        if (fields.address.contains("://")) fields.address = prefix + "://" + fields.address.substringAfter("://")
        fields.protocol = next
    }
}

@Composable
private fun LanPermissionHint(enabled: Boolean, onAuthorize: () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.lan_address_hint),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = onAuthorize, enabled = enabled) { Text(stringResource(R.string.lan_authorize)) }
        }
    }
}

@Composable
private fun ServerCredentialFields(
    credentials: ServerCredentialsFields,
    busy: Boolean,
    attempted: Boolean,
    passwordRequired: Boolean,
    submit: () -> Unit,
    onDisableSaving: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ServerTextField(
            value = credentials.username,
            change = { credentials.username = it },
            label = R.string.server_user,
            enabled = !busy,
            keyboardType = KeyboardType.Ascii,
            error = R.string.server_field_required.takeIf { attempted && credentials.username.isBlank() },
        )
        ServerTextField(
            value = credentials.password,
            change = { credentials.password = it },
            label = R.string.server_password,
            enabled = !busy,
            keyboardType = KeyboardType.Password,
            error = R.string.server_field_required.takeIf { attempted && passwordRequired && credentials.password.isEmpty() },
            onDone = submit,
        )
        CheckRow(R.string.remember_password, credentials.rememberPassword, enabled = !busy) {
            credentials.rememberPassword = it
            if (!it) onDisableSaving()
        }
    }
}

@Composable
private fun ServerAdvancedFields(
    fields: ServerEndpointFields,
    advanced: ServerAdvancedState,
    validation: ServerEndpointValidation,
    busy: Boolean,
    submit: () -> Unit,
    existingActions: @Composable () -> Unit,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    MoreOptionsButton(advanced.expanded, enabled = !busy) {
        if (keyboardVisible) {
            focus.clearFocus()
            keyboard?.hide()
        }
        advanced.reveal = !advanced.expanded
        advanced.expanded = !advanced.expanded
    }
    if (advanced.expanded) {
        val parsed = validation.parsed
        ServerTextField(
            fields.name,
            { fields.name = it },
            R.string.server_name,
            enabled = !busy,
            placeholder = parsed?.host,
            revealOnShow = advanced.reveal,
        )
        ServerTextField(
            fields.port,
            { fields.port = it },
            R.string.server_port,
            enabled = !busy,
            keyboardType = KeyboardType.Number,
            placeholder =
                if (parsed?.explicitPort == true) {
                    parsed.port.toString()
                } else {
                    stringResource(R.string.server_default_port, validation.protocol.defaultPort)
                },
            error = validation.portError,
        )
        ServerTextField(
            fields.path,
            { fields.path = it },
            if (validation.protocol == LanProtocol.SMB) R.string.smb_share else R.string.server_path,
            enabled = !busy,
            keyboardType = KeyboardType.Uri,
            placeholder = parsed?.path?.takeIf { it.isNotEmpty() },
            error = validation.pathError,
            onDone = submit,
        )
        existingActions()
    }
}

@Composable
private fun serverDialogPresentation(
    login: Boolean,
    existing: Boolean,
    busy: Boolean,
    iconActions: Boolean,
    cancelEnabled: Boolean,
): ServerDialogPresentation {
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
    return ServerDialogPresentation(title, confirm, busy, iconActions, cancelEnabled)
}

@Composable
private fun ServerFormDialog(
    presentation: ServerDialogPresentation,
    modifier: Modifier,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    content: @Composable () -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val fullScreen = LocalWindowInfo.current.containerDpSize.height < 600.dp * fontScale
    val scroll = rememberScrollState()
    Dialog(
        onDismissRequest = { if (presentation.cancelEnabled) onDismiss() },
        properties =
            DialogProperties(
                dismissOnClickOutside = false,
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
                windowTitle = presentation.title,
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
                                presentation.title,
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
                        ServerFormActions(
                            presentation.confirm,
                            presentation.busy,
                            presentation.cancelEnabled,
                            presentation.iconActions,
                            onDismiss,
                            onConfirm,
                        )
                        ServerFormActions(presentation.confirm, presentation.busy, presentation.cancelEnabled, true, onDismiss, onConfirm)
                        Box {
                            if (presentation.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    },
                ) { children, constraints ->
                    measureServerForm(children, constraints, fullScreen, fontScale)
                }
            }
        }
    }
}

private fun MeasureScope.measureServerForm(
    children: List<Measurable>,
    constraints: Constraints,
    fullScreen: Boolean,
    fontScale: Float,
): MeasureResult {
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
    return layout(width, bodyTop + contentHeight + bottomPadding) {
        if (showTitle) header.placeRelative(0, 0)
        progress.placeRelative(0, header.height)
        fields.placeRelative(0, bodyTop)
        // 极矮横屏把操作放到输入区右侧，两者共用键盘上方的高度。
        val buttonTop = if (sideBySide) bodyTop + (contentHeight - actions.height) / 2 else bodyTop + fields.height
        actions.placeRelative(width - actions.width, buttonTop)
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
        modifier = Modifier.rotate(degrees = if (expanded) 180f else 0f),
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
