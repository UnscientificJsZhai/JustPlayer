package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

/**
 * 在暂停时显示当前帧时间、前后帧操作及不可用原因。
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
    val at = success?.presentedPtsUs?.div(1000) ?: session.positionMs
    val atFirst = success?.atFirstFrame ?: (at == 0L)
    val reason =
        when {
            !session.seekable -> FrameStepUnavailableReason.STREAM_NOT_SEEKABLE
            unavailable != null -> unavailable.reason
            atFirst -> FrameStepUnavailableReason.AT_FIRST_FRAME
            success?.atLastFrame == true -> FrameStepUnavailableReason.AT_LAST_FRAME
            else -> null
        }
    val status =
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
                if (success == null && (control.stepping || session.preparingPausedFrame)) {
                    playbackTime(at)
                } else {
                    playbackTime(at) + String.format(Locale.ROOT, ".%03d", at % 1000)
                }
            }
        }
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        listOf(FrameStepDirection.BACKWARD, FrameStepDirection.FORWARD).forEach { direction ->
            val forward = direction == FrameStepDirection.FORWARD
            if (forward) Text(status)
            val disabled =
                !session.seekable || session.preparingPausedFrame || control.stepping || unavailable?.direction == direction ||
                    (forward && success?.atLastFrame == true) ||
                    (!forward && (atFirst && unavailable == null))
            val label = if (session.preparingPausedFrame || control.stepping) stringResource(R.string.frame_seeking) else status
            AccessibleIconButton(
                if (forward) R.drawable.ic_frame_next else R.drawable.ic_frame_prev,
                if (forward) R.string.next_frame else R.string.previous_frame,
                stateLabel = if (disabled) label else null,
                enabled = !disabled,
            ) { send(PlayerIntent.Control(ControlAction.Step(direction))) }
        }
    }
}
