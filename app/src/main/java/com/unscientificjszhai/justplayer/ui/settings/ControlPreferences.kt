package com.unscientificjszhai.justplayer.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.DeblockingMode
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption

/**
 * 显示播放手势及快速跳转按钮的全局控制偏好。
 *
 * @param control 当前控制设置。
 * @param dispatch 保存用户更改的设置操作。
 */
@Composable
internal fun ControlPreferences(
    control: ControlSettings,
    dispatch: (SettingsIntent) -> Unit,
) {
    ControlSectionTitle(R.string.playback_gestures)
    ToggleSetting(stringResource(R.string.gesture_double_tap), control.doubleTapGestureEnabled) { value ->
        dispatch(SettingsIntent.Controls { it.copy(doubleTapGestureEnabled = value) })
    }
    ToggleSetting(stringResource(R.string.gesture_hold_double_speed), control.holdForDoubleSpeed) { value ->
        dispatch(SettingsIntent.Controls { it.copy(holdForDoubleSpeed = value) })
    }
    ToggleSetting(stringResource(R.string.gesture_tap_playback), control.tapPlaybackEnabled) { value ->
        dispatch(SettingsIntent.Controls { it.copy(tapPlaybackEnabled = value) })
    }
    ToggleSetting(stringResource(R.string.gesture_pinch_zoom), control.pinchToZoomEnabled) { value ->
        dispatch(SettingsIntent.Controls { it.copy(pinchToZoomEnabled = value) })
    }
    ControlSectionTitle(R.string.playback_widgets)
    ToggleSetting(stringResource(R.string.seek_step_buttons), control.showSeekStepButtons) { value ->
        dispatch(SettingsIntent.Controls { it.copy(showSeekStepButtons = value) })
    }
}

@Composable
private fun ControlSectionTitle(@androidx.annotation.StringRes title: Int) {
    Text(
        stringResource(title),
        modifier = Modifier.padding(start = 16.dp, top = 12.dp),
        style = MaterialTheme.typography.titleSmall,
    )
}

/**
 * 显示影响播放引擎解码与缓冲行为的高级选项，以及第三方解码器插件管理入口。
 *
 * @param advanced 当前网络和解码等高级设置。
 * @param enabledPluginCount 当前已启用的第三方解码器插件数量。
 * @param onOpenPlugins 打开解码器插件管理页面的回调。
 * @param dispatch 处理用户确认的高级设置更新。
 */
@Composable
internal fun AdvancedPreferences(
    advanced: AdvancedPlaybackSettings,
    enabledPluginCount: Int = 0,
    onOpenPlugins: () -> Unit = {},
    dispatch: (SettingsIntent) -> Unit,
) {
    val pluginSummary =
        if (enabledPluginCount > 0) {
            stringResource(R.string.decoder_plugins_entry_enabled_count, enabledPluginCount)
        } else {
            stringResource(R.string.decoder_plugins_entry_none)
        }
    ListItem(
        headlineContent = { Text(stringResource(R.string.decoder_plugins_title)) },
        supportingContent = { Text(pluginSummary) },
        modifier = Modifier.clickable(onClick = onOpenPlugins),
    )
    NetworkBufferPreference(advanced.networkCachingMs) { value -> dispatch(SettingsIntent.Advanced { it.copy(networkCachingMs = value) }) }
    ChoiceSetting(stringResource(R.string.renderer_mode), advanced.videoRenderer, VideoRendererOption.entries, label = {
        stringResource(
            when (it) {
                VideoRendererOption.AUTO -> R.string.option_auto
                VideoRendererOption.ANDROID_SURFACE -> R.string.surface_renderer
                VideoRendererOption.OPENGL_ES2 -> R.string.gles_renderer
            },
        )
    }) { value -> dispatch(SettingsIntent.Advanced { it.copy(videoRenderer = value) }) }
    Text(
        stringResource(R.string.hdr_controls_hint),
        modifier = Modifier.padding(horizontal = 16.dp),
        style = MaterialTheme.typography.bodySmall,
    )
    ChoiceSetting(stringResource(R.string.deblocking_level), advanced.deblockingMode, DeblockingMode.entries, label = {
        stringResource(
            when (it) {
                DeblockingMode.AUTO -> R.string.option_auto
                DeblockingMode.DISABLED -> R.string.option_disabled
                DeblockingMode.LOW -> R.string.deblock_low
                DeblockingMode.MEDIUM -> R.string.deblock_medium
                DeblockingMode.FULL -> R.string.deblock_full
            },
        )
    }) { value -> dispatch(SettingsIntent.Advanced { it.copy(deblockingMode = value) }) }
    ToggleSetting(
        title = stringResource(R.string.stereo_downmix),
        checked = advanced.stereoDownmixEnabled,
        supportingText = stringResource(R.string.stereo_downmix_summary),
    ) { value ->
        dispatch(SettingsIntent.Advanced { it.copy(stereoDownmixEnabled = value) })
    }
    ToggleSetting(
        title = stringResource(R.string.prefer_ffmpeg_audio),
        checked = advanced.preferFfmpegAudio,
        supportingText = stringResource(R.string.prefer_ffmpeg_audio_summary),
    ) { value ->
        dispatch(SettingsIntent.Advanced { it.copy(preferFfmpegAudio = value) })
    }
    ToggleSetting(stringResource(R.string.preserve_audio_pitch), advanced.timeStretchingAudio) { value ->
        dispatch(SettingsIntent.Advanced { it.copy(timeStretchingAudio = value) })
    }
    ToggleSetting(stringResource(R.string.allow_frame_skipping), advanced.frameSkipEnabled) { value ->
        dispatch(SettingsIntent.Advanced { it.copy(frameSkipEnabled = value) })
    }
}

@Composable
private fun NetworkBufferPreference(
    current: Int,
    change: (Int) -> Unit,
) {
    var input by rememberSaveable { mutableStateOf<String?>(null) }
    val title = stringResource(R.string.lan_buffer_duration)
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(stringResource(R.string.cache_milliseconds, current)) },
        modifier = Modifier.clickable { input = current.toString() },
    )
    if (input != null) {
        val value = input?.toIntOrNull()?.takeIf { it in SettingsValues.networkCachingMs }
        AlertDialog(
            onDismissRequest = { input = null },
            title = { Text(title) },
            text = {
                OutlinedTextField(
                    value = input.orEmpty(),
                    onValueChange = { input = it },
                    label = { Text(stringResource(R.string.cache_hint)) },
                    isError = value == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(enabled = value != null, onClick = {
                    value?.let(change)
                    input = null
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton({ input = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
