package com.unscientificjszhai.justplayer.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.BackgroundPlayAction
import com.unscientificjszhai.justplayer.domain.model.DefaultScreenOrientation
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.SubtitleBackgroundStyle
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import com.unscientificjszhai.justplayer.domain.usecase.SubtitleLanguageMatcher
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.player.canRequestPlayerOrientation

private val SubtitleFontSizesSp = listOf(12, 16, 20, 24, 28, 32, 40, 48)
private const val DISABLED_CONTENT_ALPHA = 0.38f

/**
 * 显示全局播放偏好，并将用户更改发送给设置视图模型。
 *
 * @param playback 当前播放偏好。
 * @param dispatch 处理续播、解码、后台策略等设置操作。
 */
@Composable
internal fun PlaybackPreferences(
    playback: PlaybackSettings,
    dispatch: (SettingsIntent) -> Unit,
) {
    ChoiceSetting(
        title = stringResource(R.string.decode_mode),
        selected = playback.decodeMode,
        options = VideoDecodeMode.entries,
        label = { stringResource(decodeModeLabelRes(it)) },
    ) { value -> dispatch(SettingsIntent.Playback { it.copy(decodeMode = value) }) }
    ChoiceSetting(stringResource(R.string.default_orientation), playback.defaultOrientation, DefaultScreenOrientation.entries, label = {
        stringResource(
            when (it) {
                DefaultScreenOrientation.SENSOR_AUTO -> R.string.follow_sensor
                DefaultScreenOrientation.LANDSCAPE -> R.string.lock_landscape
                DefaultScreenOrientation.PORTRAIT -> R.string.lock_portrait
                DefaultScreenOrientation.MATCH_VIDEO -> R.string.match_video
            },
        )
    }) { value -> dispatch(SettingsIntent.Playback { it.copy(defaultOrientation = value) }) }
    if (!canRequestPlayerOrientation()) {
        Text(stringResource(R.string.orientation_managed_by_system), Modifier.padding(horizontal = 16.dp))
    }
    ChoiceSetting(
        stringResource(R.string.resume_policy),
        playback.resumePolicy,
        ResumePolicy.entries,
        label = {
            stringResource(
                when (it) {
                    ResumePolicy.DIRECT_RESUME -> R.string.direct_resume
                    ResumePolicy.ASK_ON_OPEN -> R.string.ask_on_open
                    ResumePolicy.START_FROM_BEGINNING -> R.string.restart_video
                },
            )
        },
    ) { value -> dispatch(SettingsIntent.Playback { it.copy(resumePolicy = value) }) }
    ChoiceSetting(
        stringResource(R.string.background_action),
        playback.backgroundAction,
        BackgroundPlayAction.entries,
        label = { mode ->
            stringResource(
                when (mode) {
                    BackgroundPlayAction.PAUSE_AND_SAVE -> R.string.pause_and_save
                    BackgroundPlayAction.AUTO_PIP -> R.string.automatic_pip
                    BackgroundPlayAction.BACKGROUND_AUDIO -> R.string.continue_audio
                },
            )
        },
    ) { value -> dispatch(SettingsIntent.Playback { it.copy(backgroundAction = value) }) }
    ToggleSetting(stringResource(R.string.fast_seek), playback.fastSeekEnabled) { value ->
        dispatch(SettingsIntent.Playback { it.copy(fastSeekEnabled = value) })
    }
    ToggleSetting(stringResource(R.string.remember_audio_delay), playback.rememberAudioDelayPerMedia) { value ->
        dispatch(SettingsIntent.Playback { it.copy(rememberAudioDelayPerMedia = value) })
    }
    ToggleSetting(stringResource(R.string.remember_playback_speed), playback.rememberPlaybackSpeedPerMedia) { value ->
        dispatch(SettingsIntent.Playback { it.copy(rememberPlaybackSpeedPerMedia = value) })
    }
    var confirming by rememberSaveable { mutableStateOf(false) }
    ListItem(headlineContent = { Text(stringResource(R.string.clear_progress)) }, modifier = Modifier.clickable { confirming = true })
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.clear_progress)) },
            text = { Text(stringResource(R.string.clear_progress_question)) },
            confirmButton = {
                TextButton({
                    confirming = false
                    dispatch(SettingsIntent.ClearHistory)
                }) { Text(stringResource(R.string.clear_progress)) }
            },
            dismissButton = { TextButton({ confirming = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/**
 * 显示外挂字幕自动加载、字幕语言及文本相关偏好。
 *
 * @param subtitles 当前全局字幕设置。
 * @param dispatch 处理用户选中的字幕偏好。
 */
@Composable
internal fun SubtitlePreferences(
    subtitles: SubtitleSettings,
    dispatch: (SettingsIntent) -> Unit,
) {
    ToggleSetting(stringResource(R.string.auto_subtitles), subtitles.autoLoadExternalSubtitles) { value ->
        dispatch(SettingsIntent.Subtitles { it.copy(autoLoadExternalSubtitles = value) })
    }
    var customLanguage by rememberSaveable { mutableStateOf<String?>(null) }
    val languages = listOf("zh-Hans", "zh-Hant", "en", "ja", "ko", "fr", "de", "es", subtitles.preferredLanguageTag).distinct()
    ChoiceSetting(
        stringResource(R.string.subtitle_language),
        subtitles.preferredLanguageTag,
        languages + listOf(null),
        label = {
            if (it == null) {
                stringResource(R.string.custom_subtitle_language)
            } else {
                java.util.Locale
                    .forLanguageTag(it)
                    .displayName
            }
        },
    ) { value ->
        if (value ==
            null
        ) {
            customLanguage = subtitles.preferredLanguageTag
        } else {
            dispatch(SettingsIntent.Subtitles { it.copy(preferredLanguageTag = value) })
        }
    }
    customLanguage?.let { raw ->
        val tag = raw.trim().takeUnless { '.' in it }?.let(SubtitleLanguageMatcher::parseLanguageSuffix)
        AlertDialog(
            onDismissRequest = { customLanguage = null },
            title = { Text(stringResource(R.string.custom_subtitle_language)) },
            text = {
                OutlinedTextField(
                    raw,
                    { customLanguage = it },
                    singleLine = true,
                    isError = raw.isNotBlank() && tag == null,
                    label = { Text(stringResource(R.string.subtitle_language_tag)) },
                )
            },
            confirmButton = {
                TextButton({
                    tag?.let { value -> dispatch(SettingsIntent.Subtitles { it.copy(preferredLanguageTag = value) }) }
                    customLanguage = null
                }, enabled = tag != null) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton({ customLanguage = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    ChoiceSetting(stringResource(R.string.subtitle_font_size), subtitles.fontSizeSp, SubtitleFontSizesSp, label = {
        "$it sp"
    }) { value ->
        dispatch(SettingsIntent.Subtitles { it.copy(fontSizeSp = value) })
    }
    val colors =
        mapOf(
            0xffffffffL to R.string.color_white,
            0xffffff00L to R.string.color_yellow,
            0xff808080L to R.string.color_gray,
            0xffff80abL to R.string.color_pink,
            0xff0000ffL to R.string.color_blue,
            0xff00ff00L to R.string.color_green,
            0xff000000L to R.string.color_black,
        )
    ChoiceSetting(stringResource(R.string.subtitle_text_color), subtitles.textColorArgb, colors.keys.toList(), label = {
        colors[it]?.let { label -> stringResource(label) } ?: "#%08X".format(it)
    }) { value -> dispatch(SettingsIntent.Subtitles { it.copy(textColorArgb = value) }) }
    ChoiceSetting(stringResource(R.string.subtitle_background), subtitles.backgroundStyle, SubtitleBackgroundStyle.entries, label = {
        stringResource(
            when (it) {
                SubtitleBackgroundStyle.NONE -> R.string.no_box
                SubtitleBackgroundStyle.SEMI_TRANSPARENT_BOX -> R.string.translucent_box
                SubtitleBackgroundStyle.OPAQUE_BOX -> R.string.opaque_box
            },
        )
    }) { value -> dispatch(SettingsIntent.Subtitles { it.copy(backgroundStyle = value) }) }
    ToggleSetting(stringResource(R.string.bold_subtitle), subtitles.boldText) { value ->
        dispatch(SettingsIntent.Subtitles { it.copy(boldText = value) })
    }
    ChoiceSetting(
        stringResource(R.string.subtitle_encoding),
        subtitles.defaultTextEncoding,
        listOf("UTF-8", "GB18030", "Big5", "Shift_JIS", "windows-1252"),
        label = { it },
    ) { value -> dispatch(SettingsIntent.Subtitles { it.copy(defaultTextEncoding = value) }) }
}

/**
 * 返回主解码策略对应的本地化名称字符串资源。
 *
 * @param mode 视频与混合管线的主解码策略。
 * @return 对应的字符串资源标识。
 */
@StringRes
internal fun decodeModeLabelRes(mode: VideoDecodeMode): Int =
    when (mode) {
        VideoDecodeMode.HARDWARE_PREFER -> R.string.decode_mode_hardware_prefer
        VideoDecodeMode.SOFTWARE_ONLY -> R.string.decode_mode_software_only
    }

/**
 * 将标题和开关组成带选择语义的整行设置项。
 *
 * @param title 供界面与辅助服务显示的选项名。
 * @param checked 当前开关是否启用。
 * @param supportingText 可选的辅助说明文案，为空时不展示副标题。
 * @param change 接收用户希望设置的新值。
 */
@Composable
internal fun ToggleSetting(
    title: String,
    checked: Boolean,
    supportingText: String? = null,
    change: (Boolean) -> Unit,
) {
    val toggleState = stringResource(if (checked) R.string.setting_enabled else R.string.setting_disabled)
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = supportingText?.let { text -> { Text(text) } },
        trailingContent = { Switch(checked, onCheckedChange = null) },
        modifier = Modifier.semantics { stateDescription = toggleState }.toggleable(checked, role = Role.Switch, onValueChange = change),
    )
}

/**
 * 显示当前选项，并在点击后弹出单选列表。
 *
 * @param T 可选设置值的类型。
 * @param title 设置项和选择对话框的标题。
 * @param selected 当前选项值。
 * @param options 可供选择的值，顺序与对话框显示顺序一致。
 * @param label 将选项值转换为用户可读的名称。
 * @param supportingText 可选的自定义副标题，为空时展示当前选中项的 [label] 文本。
 * @param dismissIcon 调用方提供的取消图标，默认显示文字按钮。
 * @param enabled 是否允许用户点击修改该设置项，默认为真。
 * @param select 用户确认某个选项时接收该值。
 */
@Composable
internal fun <T> ChoiceSetting(
    title: String,
    selected: T,
    options: List<T>,
    label: @Composable (T) -> String,
    supportingText: String? = null,
    @DrawableRes dismissIcon: Int? = null,
    enabled: Boolean = true,
    select: (T) -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val itemColors =
        if (enabled) {
            ListItemDefaults.colors()
        } else {
            ListItemDefaults.colors(
                headlineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA),
                supportingColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DISABLED_CONTENT_ALPHA),
            )
        }
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(supportingText ?: label(selected)) },
        colors = itemColors,
        modifier = Modifier.clickable(enabled = enabled) { open = true },
    )
    if (open && enabled) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup()) {
                    options.forEach { item ->
                        ListItem(
                            headlineContent = { Text(label(item)) },
                            leadingContent = { RadioButton(item == selected, onClick = null) },
                            modifier =
                                Modifier.selectable(item == selected, role = Role.RadioButton) {
                                    open = false
                                    select(item)
                                },
                        )
                    }
                }
            },
            confirmButton = {
                val cancel = stringResource(R.string.cancel)
                if (dismissIcon != null) {
                    AccessibleIconButton(dismissIcon, cancel, { open = false })
                } else {
                    TextButton({ open = false }) { Text(cancel) }
                }
            },
        )
    }
}
