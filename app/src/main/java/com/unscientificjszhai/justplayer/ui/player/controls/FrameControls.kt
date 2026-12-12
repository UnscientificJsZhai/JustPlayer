package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.player.engine.FrameStepDirection
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.FrameStepUnavailableReason
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import com.unscientificjszhai.justplayer.ui.player.playbackTime
import java.util.Locale

private const val MILLIS_PER_SECOND = 1_000L
private const val MICROS_PER_MILLISECOND = 1_000L
private const val FRAME_REPEAT_INTERVAL_MS = 167L

/**
 * 在暂停时显示当前帧时间及不可用原因，点按箭头切换一帧，长按以约每秒 6 帧连续步进。
 *
 * @param session 引擎的时钟、可定位能力和媒体状态。
 * @param control 最近一次逐帧结果及正在步进的标记。
 * @param send 提交指定方向的逐帧命令。
 */
@Composable
fun FrameControls(
    session: PlaybackSessionState,
    control: ControlState,
    send: (PlayerIntent) -> Unit,
) {
    val success = control.frame as? FrameStepResult.Success
    val unavailable = control.frame as? FrameStepResult.Unavailable
    val at = success?.presentedPtsUs?.div(MICROS_PER_MILLISECOND) ?: session.positionMs
    val atFirst = success?.atFirstFrame ?: (at == 0L)
    val reason =
        when {
            !session.seekable -> FrameStepUnavailableReason.STREAM_NOT_SEEKABLE
            unavailable != null -> unavailable.reason
            atFirst -> FrameStepUnavailableReason.AT_FIRST_FRAME
            success?.atLastFrame == true -> FrameStepUnavailableReason.AT_LAST_FRAME
            else -> null
        }
    val pending = control.stepping || session.preparingPausedFrame
    val status = describeFramePosition(reason, success != null, pending, at)
    var repeating by remember { mutableStateOf<FrameStepDirection?>(null) }
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        listOf(FrameStepDirection.BACKWARD, FrameStepDirection.FORWARD).forEach { direction ->
            val forward = direction == FrameStepDirection.FORWARD
            if (forward) Text(status)
            // 渲染期间保持长按的箭头可用，避免每次步进都取消手势。
            val canStep = if (repeating == null) !pending else repeating == direction
            val atBoundary = if (forward) success?.atLastFrame == true else atFirst && unavailable == null
            FrameStepButton(
                direction = direction,
                enabled = session.seekable && canStep && unavailable?.direction != direction && !atBoundary,
                pending = pending,
                status = status,
                onRepeatChanged = { repeating = if (it) direction else null },
                onStep = { send(PlayerIntent.Control(ControlAction.Step(direction))) },
            )
        }
    }
}

@Composable
private fun FrameStepButton(
    direction: FrameStepDirection,
    enabled: Boolean,
    pending: Boolean,
    status: String,
    onRepeatChanged: (Boolean) -> Unit,
    onStep: () -> Unit,
) {
    val forward = direction == FrameStepDirection.FORWARD
    val haptics = LocalHapticFeedback.current
    val busy by rememberUpdatedState(pending)
    val step by rememberUpdatedState(onStep)
    val label = if (pending) stringResource(R.string.frame_seeking) else status
    AccessibleIconButton(
        if (forward) R.drawable.ic_frame_next else R.drawable.ic_frame_prev,
        if (forward) R.string.next_frame else R.string.previous_frame,
        modifier = Modifier.pointerInput(direction, enabled, haptics) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                awaitFirstDown(pass = PointerEventPass.Initial)
                if (pressEndedWithin(viewConfiguration.longPressTimeoutMillis, consumeUp = false)) return@awaitEachGesture
                onRepeatChanged(true)
                try {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    do {
                        // 渲染慢时跳过本次请求，避免松手后继续执行积压的步进。
                        if (!busy) step()
                    } while (!pressEndedWithin(FRAME_REPEAT_INTERVAL_MS, consumeUp = true))
                } finally {
                    onRepeatChanged(false)
                }
            }
        },
        stateLabel = if (enabled) null else label,
        enabled = enabled,
        onClick = onStep,
    )
}

// 先于 IconButton 观察抬手事件，仅在长按后消费，避免松手时额外点击一次。滑出按钮或滚动也结束本次按压。
private suspend fun AwaitPointerEventScope.pressEndedWithin(timeoutMs: Long, consumeUp: Boolean): Boolean =
    withTimeoutOrNull(timeoutMs) {
        val up = waitForUpOrCancellation(PointerEventPass.Initial)
        if (consumeUp) up?.consume()
        true
    } ?: false

@Composable
private fun describeFramePosition(reason: FrameStepUnavailableReason?, confirmed: Boolean, pending: Boolean, at: Long): String =
    when (reason) {
            FrameStepUnavailableReason.AT_FIRST_FRAME -> {
                stringResource(R.string.first_frame)
            }

            FrameStepUnavailableReason.AT_LAST_FRAME -> {
                stringResource(R.string.last_frame)
            }

            FrameStepUnavailableReason.STREAM_NOT_SEEKABLE -> {
                stringResource(R.string.frame_not_seekable)
            }

            FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED -> {
                stringResource(R.string.frame_restricted)
            }

            null -> {
                if (!confirmed && pending) {
                    playbackTime(at)
                } else {
                    playbackTime(at) + String.format(Locale.ROOT, ".%03d", at % MILLIS_PER_SECOND)
                }
            }
        }
