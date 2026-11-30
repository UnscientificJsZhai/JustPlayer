package com.unscientificjszhai.justplayer.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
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
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.BackgroundPlayAction
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings

/**
 * 显示全局播放偏好，并将用户更改发送给设置视图模型。
 *
 * @param playback 当前播放偏好。
 * @param dispatch 接收续播、后台播放和逐片记忆等偏好变更。
 */
@Composable
internal fun PlaybackPreferences(
    playback: PlaybackSettings,
    dispatch: (SettingsIntent) -> Unit,
) {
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
    ToggleSetting(stringResource(R.string.show_playlist_transition), playback.playlistTransitionToastEnabled) { value ->
        dispatch(SettingsIntent.Playback { it.copy(playlistTransitionToastEnabled = value) })
    }
    ToggleSetting(stringResource(R.string.remember_audio_delay), playback.rememberAudioDelayPerMedia) { value ->
        dispatch(SettingsIntent.Playback { it.copy(rememberAudioDelayPerMedia = value) })
    }
    ToggleSetting(stringResource(R.string.remember_playback_speed), playback.rememberPlaybackSpeedPerMedia) { value ->
        dispatch(SettingsIntent.Playback { it.copy(rememberPlaybackSpeedPerMedia = value) })
    }
    ToggleSetting(stringResource(R.string.remember_brightness), playback.rememberBrightness) { value ->
        dispatch(SettingsIntent.Playback { it.copy(rememberBrightness = value) })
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
 * 显示自动加载外挂字幕、首选语言和文本编码设置。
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
    ChoiceSetting(
        stringResource(R.string.subtitle_language),
        subtitles.preferredLanguageTag,
        listOf("zh-Hans", "zh-Hant", "en", "ja", "ko", "fr", "de", "es"),
        label = {
            java.util.Locale
                .forLanguageTag(it)
                .getDisplayName(java.util.Locale.getDefault())
        },
    ) { value -> dispatch(SettingsIntent.Subtitles { it.copy(preferredLanguageTag = value) }) }
    ChoiceSetting(
        stringResource(R.string.subtitle_encoding),
        subtitles.defaultTextEncoding,
        listOf("UTF-8", "GB18030", "Big5", "Shift_JIS", "windows-1252"),
        label = { it },
    ) { value -> dispatch(SettingsIntent.Subtitles { it.copy(defaultTextEncoding = value) }) }
}

/**
 * 将标题和开关组成带选择语义的整行设置项。
 *
 * @param title 供界面与辅助服务显示的选项名。
 * @param checked 当前开关是否启用。
 * @param change 接收用户希望设置的新值。
 */
@Composable
internal fun ToggleSetting(
    title: String,
    checked: Boolean,
    change: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        trailingContent = { Switch(checked, onCheckedChange = null) },
        modifier = Modifier.toggleable(checked, role = Role.Switch, onValueChange = change),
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
 * @param select 用户确认某个选项时接收该值。
 */
@Composable
internal fun <T> ChoiceSetting(
    title: String,
    selected: T,
    options: List<T>,
    label: @Composable (T) -> String,
    select: (T) -> Unit,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(label(selected)) },
        modifier = Modifier.clickable { open = true },
    )
    if (open) {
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
            confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
