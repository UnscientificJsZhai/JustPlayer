package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.player.engine.FrameStepDirection
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.FrameStepUnavailableReason
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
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
    val reason =
        when {
            !session.seekable -> FrameStepUnavailableReason.STREAM_NOT_SEEKABLE
            unavailable != null -> unavailable.reason
            success?.atFirstFrame == true || at == 0L -> FrameStepUnavailableReason.AT_FIRST_FRAME
            success?.atLastFrame == true -> FrameStepUnavailableReason.AT_LAST_FRAME
            else -> null
        }
    val status =
        when (reason) {
            FrameStepUnavailableReason.AT_FIRST_FRAME -> stringResource(R.string.first_frame)
            FrameStepUnavailableReason.AT_LAST_FRAME -> stringResource(R.string.last_frame)
            FrameStepUnavailableReason.STREAM_NOT_SEEKABLE -> stringResource(R.string.frame_not_seekable)
            FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED -> stringResource(R.string.frame_restricted)
            null -> playbackTime(at) + String.format(Locale.ROOT, ".%03d", at % 1000)
        }
    Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        FrameStepDirection.entries.sortedBy { it != FrameStepDirection.BACKWARD }.forEach { direction ->
            if (direction == FrameStepDirection.FORWARD) Text(status, color = Color.White)
            val disabled =
                !session.seekable || session.preparingPausedFrame || control.stepping || unavailable?.direction == direction ||
                    (direction == FrameStepDirection.FORWARD && success?.atLastFrame == true) ||
                    (direction == FrameStepDirection.BACKWARD && (success?.atFirstFrame == true || (at == 0L && unavailable == null)))
            val label = if (session.preparingPausedFrame || control.stepping) stringResource(R.string.frame_seeking) else status
            TextButton(
                { send(PlayerIntent.Control(ControlAction.Step(direction))) },
                modifier =
                    Modifier.semantics {
                        if (disabled) {
                            stateDescription =
                                label
                        }
                    },
                enabled = !disabled,
            ) {
                val icon = if (direction == FrameStepDirection.FORWARD) R.drawable.ic_frame_next else R.drawable.ic_frame_prev
                val tint = Color.White.copy(alpha = if (disabled) 0.5f else 1f)
                if (direction == FrameStepDirection.BACKWARD) {
                    Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    stringResource(if (direction == FrameStepDirection.FORWARD) R.string.next_frame else R.string.previous_frame),
                    color = tint,
                )
                if (direction == FrameStepDirection.FORWARD) {
                    Spacer(Modifier.width(4.dp))
                    Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}
