package com.unscientificjszhai.justplayer.ui.settings

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.AppearanceSettings
import com.unscientificjszhai.justplayer.domain.model.ThemeMode
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.isWideWindow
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
 * 按窗口宽度在分类列表和设置详情之间切换，或将两者并排显示。
 *
 * @param state 全局设置快照及操作反馈。
 * @param initialCategory 导航要求预选的分类名称，可为空。
 * @param onIntent 接收设置项目的修改操作。
 * @param onOpen 打开目录、服务器或许可证等关联页面。
 * @param onBack 退出整个设置页面的回调。
 */
@Composable
fun SettingsScreen(
    state: SettingsState,
    initialCategory: String?,
    onIntent: (SettingsIntent) -> Unit,
    onOpen: (AppDestination) -> Unit,
    onBack: () -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf(SettingsCategory.entries.find { it.name == initialCategory }) }
    val wide = isWideWindow()
    val detail = selected ?: SettingsCategory.APPEARANCE.takeIf { wide }
    val backFromCategory = !wide && selected != null
    BackHandler(enabled = backFromCategory) { selected = null }
    AppPage(
        title = stringResource(if (backFromCategory) checkNotNull(detail).title else R.string.settings),
        onBack = { if (backFromCategory) selected = null else onBack() },
    ) {
        Text(
            stringResource(R.string.global_scope),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (state.writeFailed) {
            Text(stringResource(R.string.settings_write_error), color = MaterialTheme.colorScheme.error)
        }
        Row(Modifier.fillMaxWidth()) {
            if (wide || detail == null) {
                Column(
                    (if (wide) Modifier.widthIn(max = 256.dp) else Modifier)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .selectableGroup(),
                ) {
                    SettingsCategory.entries.forEach { category ->
                        ListItem(
                            headlineContent = { Text(stringResource(category.title)) },
                            modifier = Modifier.selectable(category == detail, role = Role.Tab) { selected = category },
                        )
                    }
                    HorizontalDivider()
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.licenses)) },
                        modifier = Modifier.clickable { onOpen(OpenSourceLicensesRoute) },
                    )
                }
            }
            if (wide) VerticalDivider(Modifier.fillMaxHeight())
            if (detail != null) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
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
                            SettingsCategory.ADVANCED -> AdvancedPreferences(settings.advanced, onIntent)
                        }
                    }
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
    ListItem(
        headlineContent = { Text(stringResource(R.string.manage_local)) },
        modifier = Modifier.clickable { onOpen(LocalDirectoriesManageRoute) },
    )
    ListItem(
        headlineContent = { Text(stringResource(R.string.manage_lan)) },
        modifier = Modifier.clickable { onOpen(LanServersManageRoute) },
    )
}
