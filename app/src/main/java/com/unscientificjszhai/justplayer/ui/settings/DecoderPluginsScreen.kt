package com.unscientificjszhai.justplayer.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPolicy
import com.unscientificjszhai.justplayer.player.plugin.ManagedPluginSnapshot
import com.unscientificjszhai.justplayer.player.plugin.PluginDiagnosticCode
import com.unscientificjszhai.justplayer.player.plugin.PluginDiagnosticsMapper
import com.unscientificjszhai.justplayer.player.plugin.PluginDisplayStatus
import com.unscientificjszhai.justplayer.player.plugin.PluginPreferenceCodec
import com.unscientificjszhai.justplayer.player.plugin.UnauthorizedPluginPreferenceRef
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.LocalBottomSystemInset
import com.unscientificjszhai.justplayer.ui.components.isWideWindow

private const val BYTES_PER_KIB = 1024

/**
 * 绑定 Hilt [DecoderPluginsViewModel] 并托管返回前台自动刷新对账的解码器插件管理页面入口。
 *
 * @param onBack 返回上一级设置页面的回调。
 */
@Composable
internal fun DecoderPluginsDestination(onBack: () -> Unit) {
    val viewModel: DecoderPluginsViewModel = hiltViewModel()
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    viewModel.dispatch(DecoderPluginsIntent.Refresh)
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    DecoderPluginsScreen(
        state = state,
        onIntent = viewModel::dispatch,
        onOpenAppDetails = { pkg -> openPluginAppDetails(context, pkg) },
        onBack = onBack,
    )
}

/**
 * 渲染支持手机单栏与平板双栏自适应布局的第三方解码器插件管理、信任确认与音视频排序页面。
 *
 * 已开放音频与 8/10 位视频（含宿主 SDR 色调映射与独立协商的精确逐帧）插件策略、排序与按格式首选；
 * 未授权插件仅展示静态包声明与“能力尚未验证”标记；所有错误均使用宿主脱敏诊断文案。
 *
 * @param state 当前插件管理页不可变界面状态。
 * @param onIntent 分发用户操作到 ViewModel。
 * @param onOpenAppDetails 跳转至目标插件系统应用详情页的回调。
 * @param onBack 返回上一页回调。
 */
@Composable
fun DecoderPluginsScreen(
    state: DecoderPluginsState,
    onIntent: (DecoderPluginsIntent) -> Unit,
    onOpenAppDetails: (String) -> Unit,
    onBack: () -> Unit,
) {
    val wide = isWideWindow()
    val selected = state.selectedPlugin
    val showingCompactDetail = !wide && selected != null
    val title =
        if (showingCompactDetail) {
            selected.displayName
        } else {
            stringResource(R.string.decoder_plugins_title)
        }
    val handleBack = {
        if (showingCompactDetail) {
            onIntent(DecoderPluginsIntent.SelectPlugin(null))
        } else {
            onBack()
        }
    }
    AppPage(
        title = title,
        onBack = handleBack,
        actions = {
            AccessibleIconButton(
                icon = R.drawable.ic_refresh,
                label = R.string.decoder_plugins_refresh,
                onClick = { onIntent(DecoderPluginsIntent.Refresh) },
            )
        },
    ) {
        if (state.writeFailed) {
            Text(
                text = stringResource(R.string.settings_write_error),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        val bottomInset = LocalBottomSystemInset.current + 24.dp
        if (wide) {
            DecoderPluginsWideLayout(state, selected, bottomInset, onIntent, onOpenAppDetails)
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if (selected != null) {
                    Column(Modifier.padding(16.dp)) {
                        PluginDetailContent(selected, onIntent, onOpenAppDetails)
                    }
                } else {
                    PluginListAndPreferencesColumn(state, onIntent)
                }
                Spacer(Modifier.height(bottomInset))
            }
        }
    }

    DecoderPluginsDialogs(state, onIntent)
}

@Composable
private fun DecoderPluginsWideLayout(
    state: DecoderPluginsState,
    selected: ManagedPluginSnapshot?,
    bottomInset: androidx.compose.ui.unit.Dp,
    onIntent: (DecoderPluginsIntent) -> Unit,
    onOpenAppDetails: (String) -> Unit,
) {
    Row(Modifier.fillMaxSize()) {
        Column(
            modifier =
                Modifier
                    .widthIn(min = 320.dp, max = 420.dp)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
        ) {
            PluginListAndPreferencesColumn(state, onIntent)
            Spacer(Modifier.height(bottomInset))
        }
        VerticalDivider(Modifier.fillMaxHeight())
        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
        ) {
            if (selected != null) {
                PluginDetailContent(selected, onIntent, onOpenAppDetails)
            } else {
                Text(
                    text = stringResource(R.string.plugin_detail_select_prompt),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(bottomInset))
        }
    }
}

@Composable
private fun DecoderPluginsDialogs(
    state: DecoderPluginsState,
    onIntent: (DecoderPluginsIntent) -> Unit,
) {
    state.pendingTrustPlugin?.let { plugin ->
        PluginTrustConfirmDialog(
            plugin = plugin,
            onConfirm = { onIntent(DecoderPluginsIntent.ConfirmTrustAndSelfCheck(plugin.component)) },
            onDismiss = { onIntent(DecoderPluginsIntent.DismissTrustDialog) },
        )
    }

    state.pendingRevokePlugin?.let { plugin ->
        AlertDialog(
            onDismissRequest = { onIntent(DecoderPluginsIntent.DismissRevokeDialog) },
            title = { Text(stringResource(R.string.plugin_revoke_dialog_title)) },
            text = { Text(stringResource(R.string.plugin_revoke_dialog_body)) },
            confirmButton = {
                TextButton(onClick = { onIntent(DecoderPluginsIntent.ConfirmRevoke(plugin.component)) }) {
                    Text(stringResource(R.string.plugin_action_revoke))
                }
            },
            dismissButton = {
                TextButton(onClick = { onIntent(DecoderPluginsIntent.DismissRevokeDialog) }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun PluginListAndPreferencesColumn(
    state: DecoderPluginsState,
    onIntent: (DecoderPluginsIntent) -> Unit,
) {
    ChoiceSetting(
        title = stringResource(R.string.decoder_plugins_policy_title),
        selected = state.preferences.policy,
        options = DecoderPluginPolicy.entries,
        label = { stringResource(PluginPreferenceCodec.policyLabelRes(it)) },
    ) { policy ->
        onIntent(DecoderPluginsIntent.SetPolicy(policy))
    }

    if (state.unauthorizedReferences.isNotEmpty()) {
        UnauthorizedBackupBanner(
            references = state.unauthorizedReferences,
            onClear = { onIntent(DecoderPluginsIntent.ClearUnauthorizedReferences) },
        )
    }

    if (state.orderedAudioPlugins.size > 1) {
        HorizontalDivider()
        PluginOrderSection(
            titleRes = R.string.plugin_audio_order_title,
            summaryRes = R.string.plugin_audio_order_summary,
            orderedPlugins = state.orderedAudioPlugins,
            onMove = { key, delta -> onIntent(DecoderPluginsIntent.MoveAudioPlugin(key, delta)) },
        )
    }

    if (state.configurableAudioMimes.isNotEmpty()) {
        HorizontalDivider()
        AudioFormatPreferenceSection(
            mimes = state.configurableAudioMimes,
            state = state,
            onSelect = { mime, backendKey -> onIntent(DecoderPluginsIntent.SetAudioFormatPreferred(mime, backendKey)) },
        )
    }

    if (state.orderedVideoPlugins.size > 1) {
        HorizontalDivider()
        PluginOrderSection(
            titleRes = R.string.plugin_video_order_title,
            summaryRes = R.string.plugin_video_order_summary,
            orderedPlugins = state.orderedVideoPlugins,
            onMove = { key, delta -> onIntent(DecoderPluginsIntent.MoveVideoPlugin(key, delta)) },
        )
    }

    if (state.configurableVideoMimes.isNotEmpty()) {
        HorizontalDivider()
        VideoFormatPreferenceSection(
            mimes = state.configurableVideoMimes,
            state = state,
            onSelect = { mime, backendKey -> onIntent(DecoderPluginsIntent.SetVideoFormatPreferred(mime, backendKey)) },
        )
    }

    HorizontalDivider()
    if (state.plugins.isEmpty()) {
        EmptyPluginsNoticeCard()
    } else {
        state.plugins.forEach { plugin ->
            PluginSummaryRow(
                plugin = plugin,
                onSelect = { onIntent(DecoderPluginsIntent.SelectPlugin(plugin.component.flattenedKey)) },
            )
        }
    }
}

@Composable
private fun UnauthorizedBackupBanner(
    references: List<UnauthorizedPluginPreferenceRef>,
    onClear: () -> Unit,
) {
    val summaryKeys = references.joinToString("、") { it.componentKey.substringBefore('/') }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.plugin_unauthorized_backup_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.plugin_unauthorized_backup_body, summaryKeys),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            OutlinedButton(onClick = onClear) {
                Text(stringResource(R.string.plugin_unauthorized_backup_clear))
            }
        }
    }
}

@Composable
private fun PluginOrderSection(
    @StringRes titleRes: Int,
    @StringRes summaryRes: Int,
    orderedPlugins: List<ManagedPluginSnapshot>,
    onMove: (String, Int) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(
            text = stringResource(titleRes),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(horizontal = 16.dp).semantics { heading() },
        )
        Text(
            text = stringResource(summaryRes),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        orderedPlugins.forEachIndexed { index, plugin ->
            val key = plugin.component.flattenedKey
            val moveUpLabel = stringResource(R.string.plugin_move_up, plugin.displayName)
            val moveDownLabel = stringResource(R.string.plugin_move_down, plugin.displayName)
            ListItem(
                headlineContent = { Text("${index + 1}. ${plugin.displayName}") },
                supportingContent = { Text(plugin.component.packageName) },
                trailingContent = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(
                            onClick = { onMove(key, -1) },
                            enabled = index > 0,
                            modifier = Modifier.semantics { contentDescription = moveUpLabel },
                        ) {
                            Text(
                                text = "↑",
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                        OutlinedButton(
                            onClick = { onMove(key, 1) },
                            enabled = index < orderedPlugins.lastIndex,
                            modifier = Modifier.semantics { contentDescription = moveDownLabel },
                        ) {
                            Text(
                                text = "↓",
                                modifier = Modifier.clearAndSetSemantics {},
                            )
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun AudioFormatPreferenceSection(
    mimes: List<String>,
    state: DecoderPluginsState,
    onSelect: (String, String?) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(
            text = stringResource(R.string.plugin_format_preferred_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { heading() },
        )
        mimes.forEach { mime ->
            val supportingPlugins =
                state.orderedAudioPlugins.filter { plugin ->
                    plugin.verifiedSnapshot?.codecs?.any {
                        it.mediaType == DecoderPluginContract.MEDIA_TYPE_AUDIO && it.mimeType.equals(mime, ignoreCase = true)
                    } == true
                }
            val options =
                buildList<String?> {
                    add(null)
                    add(PluginPreferenceCodec.BACKEND_KEY_SYSTEM)
                    add(PluginPreferenceCodec.BACKEND_KEY_FFMPEG)
                    supportingPlugins.forEach { add(PluginPreferenceCodec.encodePluginBackendKey(it.component)) }
                }
            val current = state.preferences.audioFormatPreferred[mime]
            val selectedKey = if (current in options) current else null
            ChoiceSetting(
                title = mime,
                selected = selectedKey,
                options = options,
                label = { key -> formatPreferredBackendLabel(key, supportingPlugins) },
            ) { chosen ->
                onSelect(mime, chosen)
            }
        }
    }
}

@Composable
private fun VideoFormatPreferenceSection(
    mimes: List<String>,
    state: DecoderPluginsState,
    onSelect: (String, String?) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(
            text = stringResource(R.string.plugin_video_format_preferred_title),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { heading() },
        )
        mimes.forEach { mime ->
            val supportingPlugins =
                state.orderedVideoPlugins.filter { plugin ->
                    plugin.verifiedSnapshot?.codecs?.any {
                        it.mediaType == DecoderPluginContract.MEDIA_TYPE_VIDEO && it.mimeType.equals(mime, ignoreCase = true)
                    } == true
                }
            val options =
                buildList<String?> {
                    add(null)
                    add(PluginPreferenceCodec.BACKEND_KEY_HARDWARE_VIDEO)
                    add(PluginPreferenceCodec.BACKEND_KEY_FFMPEG)
                    supportingPlugins.forEach { add(PluginPreferenceCodec.encodePluginBackendKey(it.component)) }
                    add(PluginPreferenceCodec.BACKEND_KEY_FALLBACK_SYSTEM_VIDEO)
                }
            val current = state.preferences.videoFormatPreferred[mime]
            val selectedKey = if (current in options) current else null
            ChoiceSetting(
                title = mime,
                selected = selectedKey,
                options = options,
                label = { key -> formatPreferredBackendLabel(key, supportingPlugins) },
            ) { chosen ->
                onSelect(mime, chosen)
            }
        }
    }
}

@Composable
private fun formatPreferredBackendLabel(
    backendKey: String?,
    plugins: List<ManagedPluginSnapshot>,
): String =
    when {
        backendKey == null -> stringResource(R.string.plugin_format_preferred_auto)
        backendKey == PluginPreferenceCodec.BACKEND_KEY_HARDWARE_VIDEO -> stringResource(R.string.plugin_format_preferred_hardware)
        backendKey == PluginPreferenceCodec.BACKEND_KEY_SYSTEM -> stringResource(R.string.plugin_format_preferred_system)
        backendKey == PluginPreferenceCodec.BACKEND_KEY_FFMPEG -> stringResource(R.string.plugin_format_preferred_ffmpeg)
        backendKey == PluginPreferenceCodec.BACKEND_KEY_FALLBACK_SYSTEM_VIDEO ->
            stringResource(R.string.plugin_format_preferred_fallback_system)

        backendKey.startsWith(PluginPreferenceCodec.BACKEND_KEY_PLUGIN_PREFIX) -> {
            val compKey = backendKey.removePrefix(PluginPreferenceCodec.BACKEND_KEY_PLUGIN_PREFIX)
            val name = plugins.firstOrNull { it.component.flattenedKey == compKey }?.displayName ?: compKey
            stringResource(R.string.plugin_format_preferred_plugin, name)
        }

        else -> stringResource(R.string.plugin_format_preferred_auto)
    }

@Composable
private fun EmptyPluginsNoticeCard() {
    Card(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.plugin_empty_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.plugin_empty_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun PluginSummaryRow(
    plugin: ManagedPluginSnapshot,
    onSelect: () -> Unit,
) {
    val statusText = stringResource(pluginStatusLabelRes(plugin.status))
    val unverifiedSuffix =
        if (!plugin.isVerified) " · ${stringResource(R.string.plugin_unverified_capabilities_badge)}" else ""
    val diagRes = PluginDiagnosticsMapper.messageRes(plugin.diagnosticCode)
    ListItem(
        headlineContent = { Text(plugin.displayName) },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("${plugin.component.packageName} · v${plugin.versionName}$unverifiedSuffix")
                if (diagRes != null) {
                    Text(
                        text = stringResource(diagRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        trailingContent = {
            PluginStatusBadge(statusText = statusText)
        },
        modifier =
            Modifier
                .semantics { stateDescription = statusText }
                .clickable(onClick = onSelect),
    )
}

@Composable
private fun PluginStatusBadge(statusText: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Text(
            text = statusText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PluginDetailContent(
    plugin: ManagedPluginSnapshot,
    onIntent: (DecoderPluginsIntent) -> Unit,
    onOpenAppDetails: (String) -> Unit,
) {
    val statusText = stringResource(pluginStatusLabelRes(plugin.status))
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = plugin.displayName,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            PluginStatusBadge(statusText = statusText)
        }

        PluginDiagnosticsMapper.messageRes(plugin.diagnosticCode)?.let { msgRes ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.plugin_detail_last_error, stringResource(msgRes)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    if (PluginDiagnosticsMapper.needsAssociatedStartGuide(plugin.diagnosticCode)) {
                        OutlinedButton(onClick = { onOpenAppDetails(plugin.component.packageName) }) {
                            Text(stringResource(R.string.plugin_action_guide_associated_start))
                        }
                    }
                }
            }
        }

        PluginMetadataCard(plugin)
        PluginFormatsAndLimitsCard(plugin)

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val isChecking = plugin.status == PluginDisplayStatus.CHECKING
            if (!plugin.isAuthorized || plugin.isSignatureChanged || !plugin.isEnabled) {
                Button(
                    onClick = { onIntent(DecoderPluginsIntent.RequestEnable(plugin.component)) },
                    enabled = !isChecking && plugin.status != PluginDisplayStatus.INCOMPATIBLE,
                ) {
                    Text(stringResource(R.string.plugin_action_enable))
                }
            }
            if (plugin.isAuthorized && plugin.isEnabled) {
                OutlinedButton(
                    onClick = { onIntent(DecoderPluginsIntent.DisablePlugin(plugin.component)) },
                    enabled = !isChecking,
                ) {
                    Text(stringResource(R.string.plugin_action_disable))
                }
            }
            if (plugin.isAuthorized && plugin.isQuarantined) {
                Button(
                    onClick = { onIntent(DecoderPluginsIntent.RecheckPlugin(plugin.component)) },
                    enabled = !isChecking,
                ) {
                    Text(stringResource(R.string.plugin_action_clear_quarantine))
                }
            } else if (plugin.isAuthorized && plugin.status != PluginDisplayStatus.INCOMPATIBLE) {
                OutlinedButton(
                    onClick = { onIntent(DecoderPluginsIntent.RecheckPlugin(plugin.component)) },
                    enabled = !isChecking,
                ) {
                    Text(stringResource(R.string.plugin_action_recheck))
                }
            }
            if (plugin.isAuthorized) {
                OutlinedButton(
                    onClick = { onIntent(DecoderPluginsIntent.RequestRevoke(plugin.component)) },
                    enabled = !isChecking,
                ) {
                    Text(stringResource(R.string.plugin_action_revoke))
                }
            }
            OutlinedButton(onClick = { onOpenAppDetails(plugin.component.packageName) }) {
                Text(stringResource(R.string.plugin_action_open_app_info))
            }
        }
    }
}

@Composable
private fun PluginMetadataCard(plugin: ManagedPluginSnapshot) {
    val fingerprintText = plugin.signingFingerprints.joinToString("\n").ifBlank { "—" }
    val abiText =
        if (plugin.nativeAbis.isEmpty()) {
            stringResource(R.string.plugin_detail_abi_none, plugin.devicePrimaryAbi.ifBlank { "—" })
        } else {
            stringResource(
                R.string.plugin_detail_abi,
                plugin.nativeAbis.sorted().joinToString(", "),
                plugin.devicePrimaryAbi.ifBlank { "—" },
            )
        }
    val permissionsText =
        if (plugin.requestedPermissions.isEmpty()) {
            stringResource(R.string.plugin_detail_permissions_none)
        } else {
            stringResource(R.string.plugin_detail_permissions, plugin.requestedPermissions.joinToString(", "))
        }
    val licenseText =
        stringResource(
            R.string.plugin_detail_license,
            plugin.licenseSummary.ifBlank { stringResource(R.string.plugin_detail_license_undeclared) },
        )
    val selfCheckStatus =
        when {
            plugin.selfCheckPassed == true || plugin.isVerified -> stringResource(R.string.plugin_detail_self_check_pass)
            plugin.selfCheckPassed == false || plugin.diagnosticCode != PluginDiagnosticCode.NONE ->
                stringResource(R.string.plugin_detail_self_check_fail)
            else -> stringResource(R.string.plugin_detail_self_check_none)
        }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.plugin_detail_package, plugin.component.packageName), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.plugin_detail_component, plugin.component.className), style = MaterialTheme.typography.bodySmall)
            Text(
                stringResource(R.string.plugin_detail_version, plugin.versionName, plugin.versionCode),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                stringResource(
                    R.string.plugin_detail_protocol,
                    plugin.minProtocolMajor,
                    plugin.maxProtocolMajor,
                    plugin.protocolMinor,
                ),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(abiText, style = MaterialTheme.typography.bodySmall)
            Text(permissionsText, style = MaterialTheme.typography.bodySmall)
            Text(licenseText, style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.plugin_detail_self_check, selfCheckStatus), style = MaterialTheme.typography.bodySmall)
            Text(
                stringResource(R.string.plugin_detail_fingerprint, fingerprintText),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun PluginFormatsAndLimitsCard(plugin: ManagedPluginSnapshot) {
    val snapshot = plugin.verifiedSnapshot
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (snapshot != null) {
                Text(
                    text = stringResource(R.string.plugin_detail_formats_verified),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.semantics { heading() },
                )
                val audioCodecs = snapshot.codecs.filter { it.mediaType == DecoderPluginContract.MEDIA_TYPE_AUDIO }
                val videoCodecs = snapshot.codecs.filter { it.mediaType == DecoderPluginContract.MEDIA_TYPE_VIDEO }
                if (audioCodecs.isNotEmpty()) {
                    Text(
                        text =
                            "音频：" +
                                audioCodecs.joinToString("、") {
                                    "${it.mimeType}（最多 ${it.maxAudioChannels} 声道）"
                                },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (videoCodecs.isNotEmpty()) {
                    Text(
                        text =
                            "视频：" +
                                videoCodecs.joinToString("、") { codec ->
                                    val caps =
                                        buildList {
                                            if ((codec.supportedBitDepths and (1 shl 8)) != 0) add("8 位")
                                            if ((codec.supportedBitDepths and (1 shl 10)) != 0 &&
                                                (snapshot.negotiatedFeatures and DecoderPluginContract.FEATURE_VIDEO_10BIT_DECODE) != 0L
                                            ) {
                                                add("10 位 HDR")
                                            }
                                            if (codec.supportsFrameStep &&
                                                (snapshot.negotiatedFeatures and DecoderPluginContract.FEATURE_FRAME_STEP) != 0L
                                            ) {
                                                add("精确逐帧")
                                            }
                                        }
                                    val capSuffix = if (caps.isEmpty()) "" else " · ${caps.joinToString("/")}"
                                    "${codec.mimeType}（最大 ${codec.maxVideoWidth}×${codec.maxVideoHeight}$capSuffix）"
                                },
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = stringResource(R.string.plugin_video_8bit_scope_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text =
                        stringResource(
                            R.string.plugin_detail_limits,
                            snapshot.effectiveMaxInputBytes / BYTES_PER_KIB,
                            snapshot.effectiveMaxConcurrentSessions,
                        ),
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Text(
                    text = stringResource(R.string.plugin_detail_formats_unverified),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.semantics { heading() },
                )
                val audioStatic = plugin.declaredAudioMimes
                val videoStatic = plugin.declaredVideoMimes
                if (audioStatic.isEmpty() && videoStatic.isEmpty()) {
                    Text(stringResource(R.string.plugin_detail_formats_none), style = MaterialTheme.typography.bodySmall)
                } else {
                    if (audioStatic.isNotEmpty()) {
                        Text("音频（未验证）：${audioStatic.joinToString("、")}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (videoStatic.isNotEmpty()) {
                        Text("视频（未验证）：${videoStatic.joinToString("、")}", style = MaterialTheme.typography.bodySmall)
                        Text(
                            text = stringResource(R.string.plugin_video_8bit_scope_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PluginTrustConfirmDialog(
    plugin: ManagedPluginSnapshot,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val permissionsNote =
        if (plugin.requestedPermissions.isEmpty()) {
            stringResource(R.string.plugin_trust_dialog_no_extra_permissions)
        } else {
            stringResource(R.string.plugin_trust_dialog_extra_permissions, plugin.requestedPermissions.joinToString(", "))
        }
    val fingerprint = plugin.signingFingerprints.joinToString("\n").ifBlank { "—" }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.plugin_trust_dialog_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text =
                        stringResource(
                            R.string.plugin_trust_dialog_body,
                            plugin.displayName,
                            plugin.component.packageName,
                            fingerprint,
                            permissionsNote,
                        ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text(stringResource(R.string.plugin_trust_dialog_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/**
 * 返回 8 态插件展示枚举对应的本地化标签资源。
 *
 * @param status 规范插件展示状态。
 * @return 字符串资源 ID。
 */
@StringRes
internal fun pluginStatusLabelRes(status: PluginDisplayStatus): Int =
    when (status) {
        PluginDisplayStatus.DISABLED -> R.string.plugin_status_disabled
        PluginDisplayStatus.CHECKING -> R.string.plugin_status_checking
        PluginDisplayStatus.AVAILABLE -> R.string.plugin_status_available
        PluginDisplayStatus.IN_USE -> R.string.plugin_status_in_use
        PluginDisplayStatus.INCOMPATIBLE -> R.string.plugin_status_incompatible
        PluginDisplayStatus.UNTRUSTED -> R.string.plugin_status_untrusted
        PluginDisplayStatus.ERROR -> R.string.plugin_status_error
        PluginDisplayStatus.QUARANTINED -> R.string.plugin_status_quarantined
    }

private fun openPluginAppDetails(
    context: Context,
    packageName: String,
) {
    val intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    runCatching { context.startActivity(intent) }
}
