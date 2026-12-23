package com.unscientificjszhai.justplayer.ui.player.controls

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import com.unscientificjszhai.justplayer.ui.player.PlayerUiState

internal const val QUICK_SEEK_STEP_MS = 10_000L

/** 将上一项、快退、大号播放/暂停、快进和下一项置于底栏中央，空间不足时将两侧操作移到上一行。 */
@Composable
internal fun PlaybackButtonBar(
    state: PlayerUiState,
    control: ControlState,
    onIntent: (PlayerIntent) -> Unit,
) {
    val playback = state.playback
    val showSeek = state.settings.control.showSeekStepButtons
    val isPlaying = playback.status == PlaybackStatus.PLAYING || playback.status == PlaybackStatus.BUFFERING
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    Layout(
        modifier = Modifier.fillMaxWidth(),
        measurePolicy = playbackButtonBarMeasurePolicy(),
        content = {
            FlowRow {
                AccessibleIconButton(R.drawable.ic_lock, R.string.lock_controls, stateLabel = stringResource(R.string.controls_unlocked)) {
                    onIntent(PlayerIntent.Control(ControlAction.ToggleLock))
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.Center,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                AccessibleIconButton(
                    R.drawable.ic_skip_previous_rounded,
                    R.string.previous_video,
                    enabled = control.adjacentMedia(-1) != null,
                ) {
                    onIntent(PlayerIntent.Control(ControlAction.Move(-1)))
                }
                if (showSeek) {
                    AccessibleIconButton(R.drawable.ic_fast_rewind, R.string.rewind_video, enabled = playback.seekable) {
                        onIntent(PlayerIntent.Seek(playback.positionMs - QUICK_SEEK_STEP_MS))
                    }
                }
                AccessibleIconButton(
                    icon = if (isPlaying) R.drawable.ic_pause_rounded else R.drawable.ic_play_rounded,
                    label = if (isPlaying) R.string.pause_video else R.string.play_video,
                    modifier = Modifier.size(64.dp),
                    enabled = isPlaying || playback.status == PlaybackStatus.PAUSED || playback.status == PlaybackStatus.COMPLETED,
                    iconSize = 40.dp,
                    colors =
                        IconButtonDefaults.iconButtonColors(
                            containerColor = Color.Transparent,
                            contentColor = Color.White,
                            disabledContainerColor = Color.Transparent,
                            disabledContentColor = Color.White.copy(alpha = 0.38f),
                        ),
                ) { onIntent(PlayerIntent.TogglePlay) }
                if (showSeek) {
                    AccessibleIconButton(R.drawable.ic_fast_forward, R.string.forward_video, enabled = playback.seekable) {
                        onIntent(PlayerIntent.Seek(playback.positionMs + QUICK_SEEK_STEP_MS))
                    }
                }
                AccessibleIconButton(
                    R.drawable.ic_skip_next_rounded,
                    R.string.next_video,
                    enabled = control.adjacentMedia(1) != null,
                ) {
                    onIntent(PlayerIntent.Control(ControlAction.Move(1)))
                }
            }
            FlowRow(horizontalArrangement = Arrangement.End) {
                AccessibleIconButton(
                    icon = R.drawable.ic_aspect_ratio_rounded,
                    label = R.string.picture_scale,
                    stateLabel = stringResource(scaleLabel(control.scale)),
                    modifier = Modifier.testTag("player-aspect-ratio"),
                ) {
                    onIntent(PlayerIntent.Control(ControlAction.CycleScale))
                }
                AccessibleIconButton(
                    icon = R.drawable.ic_screen_rotation,
                    label = R.string.rotate_screen,
                    stateLabel = stringResource(if (isLandscape) R.string.orientation_landscape else R.string.orientation_portrait),
                    modifier = Modifier.testTag("player-rotate-screen"),
                ) {
                    onIntent(PlayerIntent.Control(ControlAction.RotateScreen(currentlyLandscape = isLandscape)))
                }
            }
        },
    )
}

private fun playbackButtonBarMeasurePolicy(): MeasurePolicy =
    MeasurePolicy { groups, constraints ->
        val wrapContent = constraints.copy(minWidth = 0, minHeight = 0)
        val (start, center, end) = groups.map { it.measure(wrapContent) }
        val width = constraints.maxWidth
        val centerX = (width - center.width) / 2
        val endX = width - end.width
        val fitsOnOneRow = start.width <= centerX && centerX + center.width <= endX
        if (fitsOnOneRow) {
            val totalHeight = maxOf(start.height, center.height, end.height)
            layout(width, totalHeight) {
                start.placeRelative(0, (totalHeight - start.height) / 2)
                center.placeRelative(centerX, (totalHeight - center.height) / 2)
                end.placeRelative(endX, (totalHeight - end.height) / 2)
            }
        } else {
            val sidesFit = start.width <= endX
            val sidesHeight = if (sidesFit) maxOf(start.height, end.height) else start.height + end.height
            val totalHeight = sidesHeight + center.height
            layout(width, totalHeight) {
                if (sidesFit) {
                    start.placeRelative(0, (sidesHeight - start.height) / 2)
                    end.placeRelative(endX, (sidesHeight - end.height) / 2)
                } else {
                    start.placeRelative(0, 0)
                    end.placeRelative(endX, start.height)
                }
                center.placeRelative(centerX, sidesHeight)
            }
        }
    }
