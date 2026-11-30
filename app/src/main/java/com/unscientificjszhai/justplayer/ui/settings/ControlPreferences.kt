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
 * 显示手势、快速跳转按钮及音量增益等全局控制偏好。
 *
 * @param control 当前控制设置。
 * @param dispatch 保存用户更改的设置操作。
 */
@Composable
internal fun ControlPreferences(
    control: ControlSettings,
    dispatch: (SettingsIntent) -> Unit,
) {
    ToggleSetting(stringResource(R.string.gesture_brightness), control.brightnessGestureEnabled) { value ->
        dispatch(SettingsIntent.Controls { it.copy(brightnessGestureEnabled = value) })
    }
    ToggleSetting(stringResource(R.string.gesture_volume), control.volumeGestureEnabled) { value ->
        dispatch(SettingsIntent.Controls { it.copy(volumeGestureEnabled = value) })
    }
    ToggleSetting(stringResource(R.string.gesture_scrub), control.seekDragGestureEnabled) { value ->
        dispatch(SettingsIntent.Controls { it.copy(seekDragGestureEnabled = value) })
    }
    ToggleSetting(stringResource(R.string.gesture_double_tap), control.doubleTapGestureEnabled) { value ->
        dispatch(SettingsIntent.Controls { it.copy(doubleTapGestureEnabled = value) })
    }
    ToggleSetting(stringResource(R.string.seek_step_buttons), control.showSeekStepButtons) { value ->
        dispatch(SettingsIntent.Controls { it.copy(showSeekStepButtons = value) })
    }
    ToggleSetting(stringResource(R.string.enable_audio_boost), control.audioBoostEnabled) { value ->
        dispatch(SettingsIntent.Controls { it.copy(audioBoostEnabled = value) })
    }
}

/**
 * 显示影响 LibVLC 播放行为的高级选项。
 *
 * @param advanced 当前网络和解码等高级设置。
 * @param dispatch 处理用户确认的高级设置更新。
 */
@Composable
internal fun AdvancedPreferences(
    advanced: AdvancedPlaybackSettings,
    dispatch: (SettingsIntent) -> Unit,
) {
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
                }) { Text(stringResource(R.string.save_setting)) }
            },
            dismissButton = { TextButton({ input = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
