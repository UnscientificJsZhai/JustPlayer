package com.unscientificjszhai.justplayer.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.ControlSettings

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
    ToggleSetting(stringResource(R.string.preserve_audio_pitch), advanced.timeStretchingAudio) { value ->
        dispatch(SettingsIntent.Advanced { it.copy(timeStretchingAudio = value) })
    }
    ToggleSetting(stringResource(R.string.allow_frame_skipping), advanced.frameSkipEnabled) { value ->
        dispatch(SettingsIntent.Advanced { it.copy(frameSkipEnabled = value) })
    }
}
