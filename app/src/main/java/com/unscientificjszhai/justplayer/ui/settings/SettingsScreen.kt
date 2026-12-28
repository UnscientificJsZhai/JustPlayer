package com.unscientificjszhai.justplayer.ui.settings

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.core.permissions.launchAllFilesAccessSettings
import com.unscientificjszhai.justplayer.domain.model.AppearanceSettings
import com.unscientificjszhai.justplayer.domain.model.ThemeMode
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.LocalBottomSystemInset
import com.unscientificjszhai.justplayer.ui.components.isWideWindow
import com.unscientificjszhai.justplayer.ui.navigation.AboutRoute
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.LanServersManageRoute
import com.unscientificjszhai.justplayer.ui.navigation.LocalDirectoriesManageRoute
import com.unscientificjszhai.justplayer.ui.navigation.OpenSourceLicensesRoute

/**
 * 定义全局设置分类及用于显示分类名称的字符串资源。
 *
 * @param title 分类名称的字符串资源。
 */
enum class SettingsCategory(
    @field:StringRes val title: Int,
) {
    APPEARANCE(R.string.appearance),
    PLAYBACK(R.string.play_video),
    CONTROLS(R.string.controls),
    SUBTITLES(R.string.subtitles),
    ADVANCED(R.string.advanced),
}

/**
 * 显示窄屏分类列表、单个分类详情或宽屏双栏设置。
 *
 * @param state 全局设置快照及操作反馈。
 * @param category 当前选中的分类，分类列表传入空值。
 * @param onIntent 接收设置项目的修改操作。
 * @param onOpen 打开分类详情、目录、服务器或许可证等页面。
 * @param onBack 返回导航栈中的上一页。
 * @param onSelectCategory 选择分类时打开详情或切换双栏中的详情。
 */
@Composable
fun SettingsScreen(
    state: SettingsState,
    category: String?,
    onIntent: (SettingsIntent) -> Unit,
    onOpen: (AppDestination) -> Unit,
    onBack: () -> Unit,
    onSelectCategory: (SettingsCategory) -> Unit,
) {
    val wide = isWideWindow()
    val detail = SettingsCategory.entries.find { it.name == category } ?: SettingsCategory.APPEARANCE.takeIf { wide }
    val categoriesScroll = rememberScrollState()
    val detailScroll = key(detail) { rememberScrollState() }
    SettingsPage(
        state = state,
        pane = SettingsPane(detail, wide, categoriesScroll, detailScroll),
        onIntent = onIntent,
        onOpen = onOpen,
        onBack = onBack,
        onSelect = onSelectCategory,
    )
}

/**
 * 布局模式、当前分类及两个独立的滚动位置。
 *
 * @property detail 当前选中的分类。
 * @property wide 是否同时显示分类和详情。
 * @property categoriesScroll 分类列表的滚动位置。
 * @property detailScroll 详情内容的滚动位置。
 */
private data class SettingsPane(
    val detail: SettingsCategory?,
    val wide: Boolean,
    val categoriesScroll: ScrollState,
    val detailScroll: ScrollState,
)

@Composable
private fun SettingsPage(
    state: SettingsState,
    pane: SettingsPane,
    onIntent: (SettingsIntent) -> Unit,
    onOpen: (AppDestination) -> Unit,
    onBack: () -> Unit,
    onSelect: (SettingsCategory) -> Unit,
) {
    val detail = pane.detail
    val wide = pane.wide
    AppPage(
        title = stringResource(if (wide) R.string.settings else detail?.title ?: R.string.settings),
        onBack = onBack,
    ) {
        if (state.writeFailed) {
            Text(stringResource(R.string.settings_write_error), color = MaterialTheme.colorScheme.error)
        }
        val bottomPadding = LocalBottomSystemInset.current + 24.dp
        Row(Modifier.weight(1f).fillMaxWidth()) {
            if (wide || detail == null) {
                Column(
                    (if (wide) Modifier.widthIn(max = 256.dp) else Modifier)
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .verticalScroll(pane.categoriesScroll)
                        .selectableGroup(),
                ) {
                    SettingsCategory.entries.forEach { category ->
                        ListItem(
                            headlineContent = { Text(stringResource(category.title)) },
                            modifier = Modifier.selectable(category == detail, role = Role.Tab) { onSelect(category) },
                        )
                    }
                    HorizontalDivider()
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.about)) },
                        modifier = Modifier.clickable { onOpen(AboutRoute) },
                    )
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.licenses)) },
                        modifier = Modifier.clickable { onOpen(OpenSourceLicensesRoute) },
                    )
                    Spacer(Modifier.height(bottomPadding))
                }
            }
            if (wide) VerticalDivider(Modifier.fillMaxHeight())
            if (detail != null) {
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(pane.detailScroll)) {
                    if (wide) {
                        Text(
                            stringResource(detail.title),
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    state.settings?.let { settings ->
                        when (detail) {
                            SettingsCategory.APPEARANCE -> AppearanceControls(settings.appearance, onIntent, onOpen)
                            SettingsCategory.PLAYBACK -> PlaybackPreferences(settings.playback, onIntent)
                            SettingsCategory.SUBTITLES -> SubtitlePreferences(settings.subtitle, onIntent)
                            SettingsCategory.CONTROLS -> ControlPreferences(settings.control, onIntent)
                            SettingsCategory.ADVANCED ->
                                AdvancedPreferences(
                                    advanced = settings.advanced,
                                    enabledPluginCount = state.enabledPluginCount,
                                    onOpenPlugins = { onOpen(com.unscientificjszhai.justplayer.ui.navigation.DecoderPluginsRoute) },
                                    dispatch = onIntent,
                                )
                        }
                    }
                    Spacer(Modifier.height(bottomPadding))
                }
            }
        }
    }
}

@Composable
private fun AppearanceControls(
    appearance: AppearanceSettings,
    onIntent: (SettingsIntent) -> Unit,
    onOpen: (AppDestination) -> Unit,
) {
    Column(Modifier.selectableGroup()) {
        ThemeMode.entries.forEach { mode ->
            val active = mode == appearance.themeMode
            val label =
                when (mode) {
                    ThemeMode.FOLLOW_SYSTEM -> R.string.theme_system
                    ThemeMode.LIGHT -> R.string.theme_light
                    ThemeMode.DARK -> R.string.theme_dark
                }
            ListItem(
                headlineContent = { Text(stringResource(label)) },
                leadingContent = { RadioButton(selected = active, onClick = null) },
                modifier = Modifier.selectable(active, role = Role.RadioButton) { onIntent(SettingsIntent.SetTheme(mode)) },
            )
        }
    }
    val available = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val checked = available && appearance.useDynamicColor
    ListItem(
        headlineContent = { Text(stringResource(R.string.dynamic_color)) },
        supportingContent = if (available) null else ({ Text(stringResource(R.string.dynamic_unavailable)) }),
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = available) },
        modifier = Modifier.toggleable(checked, enabled = available, role = Role.Switch) { onIntent(SettingsIntent.UseDynamicColor(it)) },
    )
    HorizontalDivider()
    ToggleSetting(stringResource(R.string.show_all_folders), appearance.showAllFolders) {
        onIntent(SettingsIntent.ShowAllFolders(it))
    }
    ListItem(
        headlineContent = { Text(stringResource(R.string.manage_local)) },
        modifier = Modifier.clickable { onOpen(LocalDirectoriesManageRoute) },
    )
    FileAndMediaPermissionItem()
    ListItem(
        headlineContent = { Text(stringResource(R.string.manage_lan)) },
        modifier = Modifier.clickable { onOpen(LanServersManageRoute) },
    )
}

@Composable
private fun FileAndMediaPermissionItem() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val permissionManager = remember(context) { MediaPermissionManager(context.applicationContext) }
    var permissionState by remember(permissionManager) { mutableStateOf(permissionManager.currentState()) }
    val legacyStorageLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            permissionState = permissionManager.currentState()
        }
    DisposableEffect(lifecycleOwner, permissionManager) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    permissionState = permissionManager.currentState()
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val summaryRes =
        when (permissionState) {
            MediaPermissionState.ALL_FILES -> R.string.all_files_access_granted
            MediaPermissionState.ALL_MEDIA -> R.string.all_media_access_summary
            MediaPermissionState.PARTIAL_MEDIA -> R.string.partial_media_access_summary
            MediaPermissionState.DENIED -> R.string.denied_access_summary
        }
    ListItem(
        headlineContent = { Text(stringResource(R.string.file_and_media_permission)) },
        supportingContent = { Text(stringResource(summaryRes)) },
        modifier =
            Modifier.clickable {
                openPermissionGrantEntry(
                    context = context,
                    permissionManager = permissionManager,
                    permissionState = permissionState,
                    requestLegacyStorage = { legacyStorageLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE) },
                )
            },
    )
}

private fun openPermissionGrantEntry(
    context: Context,
    permissionManager: MediaPermissionManager,
    permissionState: MediaPermissionState,
    requestLegacyStorage: () -> Unit,
) {
    if (permissionManager.supportsSpecialAllFilesAccess()) {
        val launched = launchAllFilesAccessSettings(context.packageName, context::startActivity)
        if (!launched) {
            openAppDetailsSettings(context)
        }
        return
    }
    val activity = context.findActivity()
    if (permissionState == MediaPermissionState.DENIED && permissionManager.canRequestDialog(activity)) {
        permissionManager.markRequested()
        requestLegacyStorage()
    } else {
        openAppDetailsSettings(context)
    }
}

private fun openAppDetailsSettings(context: Context) {
    val detailsIntent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    runCatching { context.startActivity(detailsIntent) }
}

private tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }
