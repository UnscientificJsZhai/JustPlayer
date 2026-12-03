package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import com.unscientificjszhai.justplayer.ui.player.PlayerUiState

/** 将基本播放操作置于底栏中央，空间不足时将两侧操作移到上一行。 */
@Composable
internal fun PlaybackButtonBar(
    state: PlayerUiState,
    control: ControlState,
    onIntent: (PlayerIntent) -> Unit,
    onTracks: () -> Unit,
) {
    val playback = state.playback
    val showSeek = playback.seekable && state.settings.control.showSeekStepButtons
    val isPlaying = playback.status == PlaybackStatus.PLAYING || playback.status == PlaybackStatus.BUFFERING
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            FlowRow {
                AccessibleIconButton(R.drawable.ic_lock, R.string.lock_controls, stateLabel = stringResource(R.string.controls_unlocked)) {
                    onIntent(PlayerIntent.Control(ControlAction.ToggleLock))
                }
                if (control.itemId != null) {
                    AccessibleIconButton(R.drawable.ic_skip_previous, R.string.previous_video, enabled = control.adjacentItem(-1) != null) {
                        onIntent(PlayerIntent.Control(ControlAction.Move(-1)))
                    }
                    AccessibleIconButton(R.drawable.ic_skip_next, R.string.next_video, enabled = control.adjacentItem(1) != null) {
                        onIntent(PlayerIntent.Control(ControlAction.Move(1)))
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.Center) {
                if (showSeek) {
                    AccessibleIconButton(R.drawable.ic_replay_10, R.string.rewind_video) {
                        onIntent(PlayerIntent.Seek(playback.positionMs - 10000))
                    }
                }
                AccessibleIconButton(
                    if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
                    if (isPlaying) R.string.pause_video else R.string.play_video,
                    enabled = isPlaying || playback.status == PlaybackStatus.PAUSED || playback.status == PlaybackStatus.COMPLETED,
                ) { onIntent(PlayerIntent.TogglePlay) }
                if (showSeek) {
                    AccessibleIconButton(R.drawable.ic_forward_10, R.string.forward_video) {
                        onIntent(PlayerIntent.Seek(playback.positionMs + 10000))
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.End) {
                AccessibleIconButton(R.drawable.ic_subtitles, state.trackSelectionLabel, onClick = onTracks)
                if (state.canRestart) {
                    AccessibleIconButton(R.drawable.ic_restart, R.string.restart_video) { onIntent(PlayerIntent.Resume(0)) }
                }
            }
        },
    ) { groups, constraints ->
        val wrapContent = constraints.copy(minWidth = 0, minHeight = 0)
        val (start, center, end) = groups.map { it.measure(wrapContent) }
        val width = constraints.maxWidth
        val centerX = (width - center.width) / 2
        val endX = width - end.width
        val endY = if (start.width <= endX) 0 else start.height
        val sidesHeight = maxOf(start.height, endY + end.height)
        val fitsOnOneRow = start.width <= centerX && centerX + center.width <= endX
        val centerY = if (fitsOnOneRow) 0 else sidesHeight
        layout(width, maxOf(sidesHeight, centerY + center.height)) {
            start.placeRelative(0, 0)
            center.placeRelative(centerX, centerY)
            end.placeRelative(endX, endY)
        }
    }
}
