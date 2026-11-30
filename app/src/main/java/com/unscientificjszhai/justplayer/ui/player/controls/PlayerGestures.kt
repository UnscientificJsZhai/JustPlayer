package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 将单击、双击与不同方向的拖动转换为控制层、播放、定位、亮度或音量操作。
 *
 * @param preferences 分别控制各项手势是否可用的全局偏好。
 * @param control 当前锁定、亮度和音量等会话状态。
 * @param positionMs 拖动开始前的播放位置，单位为毫秒。
 * @param durationMs 视频时长，单位为毫秒，用于限制拖动定位。
 * @param seekable 当前媒体是否支持定位。
 * @param send 接收识别出的播放操作。
 */
@Composable
fun PlayerGestures(
    preferences: ControlSettings,
    control: ControlState,
    positionMs: Long,
    durationMs: Long,
    seekable: Boolean,
    send: (PlayerIntent) -> Unit,
) {
    val dispatch by rememberUpdatedState(send)
    val current by rememberUpdatedState(control)
    val currentPosition by rememberUpdatedState(positionMs)
    val duration by rememberUpdatedState(durationMs)
    Box(
        Modifier
            .fillMaxSize()
            .testTag("player-gestures")
            .pointerInput(control.locked, preferences.doubleTapGestureEnabled, seekable) {
                detectTapGestures(
                    onTap = { dispatch(PlayerIntent.Control(ControlAction.ToggleVisible)) },
                    onDoubleTap =
                        if (!control.locked && preferences.doubleTapGestureEnabled) {
                            (
                                { tap ->
                                    val fraction = tap.x / size.width.coerceAtLeast(1)
                                    when {
                                        fraction < 0.3f && seekable -> dispatch(PlayerIntent.Seek(currentPosition - 10000))
                                        fraction > 0.7f && seekable -> dispatch(PlayerIntent.Seek(currentPosition + 10000))
                                        fraction in 0.3f..0.7f -> dispatch(PlayerIntent.TogglePlay)
                                    }
                                }
                            )
                        } else {
                            null
                        },
                )
            }.pointerInput(control.locked, preferences, seekable) {
                if (control.locked) return@pointerInput
                var start = Offset.Zero
                var distance = Offset.Zero
                var axis: Boolean? = null
                var initial = current
                var originMs = currentPosition
                var brightness = 0.5f
                detectDragGestures(
                    onDragStart = { point ->
                        start = point
                        distance = Offset.Zero
                        axis = null
                        initial = current
                        originMs =
                            currentPosition
                    },
                    onDragEnd = {
                        if (axis == true && seekable && preferences.seekDragGestureEnabled) {
                            val seek = (originMs + distance.x / size.width.coerceAtLeast(1) * duration.coerceAtMost(120000)).toLong()
                            dispatch(PlayerIntent.Seek(seek.coerceIn(0, duration.coerceAtLeast(0))))
                        } else if (axis == false && start.x < size.width / 2 && preferences.brightnessGestureEnabled) {
                            dispatch(PlayerIntent.Control(ControlAction.Brightness(brightness, true)))
                        }
                    },
                ) { change, delta ->
                    change.consume()
                    distance += delta
                    if (axis == null) axis = abs(distance.x) > abs(distance.y)
                    if (axis == false) {
                        val fraction = -distance.y / size.height.coerceAtLeast(1)
                        if (start.x < size.width / 2 && preferences.brightnessGestureEnabled) {
                            brightness = ((initial.brightness ?: 0.5f) + fraction).coerceIn(0.01f, 1f)
                            dispatch(PlayerIntent.Control(ControlAction.Brightness(brightness, false)))
                        } else if (start.x >= size.width / 2 && preferences.volumeGestureEnabled) {
                            dispatch(PlayerIntent.Control(ControlAction.Volume(initial.volume + (fraction * 100).roundToInt())))
                        }
                    }
                }
            },
    )
}
