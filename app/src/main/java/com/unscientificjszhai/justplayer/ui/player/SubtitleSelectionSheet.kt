package com.unscientificjszhai.justplayer.ui.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import kotlinx.coroutines.launch

/**
 * 列出可切换的视频轨、音轨、内置和外挂字幕，并提供授权与手动选择入口。
 *
 * @param state 提供原生轨道、目录匹配与已确认的字幕选择。
 * @param onIntent 接收轨道切换、关闭及文件选择请求。
 * @param onDismiss 关闭轨道选择面板。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubtitleSelectionSheet(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
    onDismiss: () -> Unit,
) {
    var showRemote by rememberSaveable { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismissWithAnimation: () -> Unit = {
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            if (!sheetState.isVisible) onDismiss()
        }
    }
    ModalBottomSheet(onDismiss, sheetMaxWidth = 640.dp, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
            val scopeLabel = if (state.hasVideoTrackChoice) R.string.video_track_selection_scope else R.string.track_selection_scope
            Text(stringResource(scopeLabel), style = MaterialTheme.typography.labelMedium)
            AnimatedContent(
                targetState = showRemote,
                transitionSpec = {
                    fadeIn(
                        animationSpec =
                            tween(
                                durationMillis = 180,
                                easing = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1.0f),
                            ),
                    ) togetherWith
                        fadeOut(animationSpec = tween(durationMillis = 120, easing = LinearEasing))
                },
                label = "subtitle-selection-content",
            ) { remote ->
                if (remote) {
                    RemoteSubtitlePicker(
                        onSelect = { key, name ->
                            onIntent(PlayerIntent.Subtitle(key, name))
                            dismissWithAnimation()
                        },
                        onClose = { showRemote = false },
                    )
                } else {
                    Column(Modifier.fillMaxWidth()) {
                        if (state.hasVideoTrackChoice) {
                            Column(Modifier.selectableGroup()) {
                                Text(stringResource(R.string.video_tracks), style = MaterialTheme.typography.titleMedium)
                                state.playback.videoTracks.forEach { track ->
                                    TrackChoice(track.label, track.selected) { onIntent(PlayerIntent.Video(track.id)) }
                                }
                            }
                            HorizontalDivider()
                        }
                        Text(stringResource(R.string.audio_tracks), style = MaterialTheme.typography.titleMedium)
                        val audio = state.playback.audioTracks
                        if (audio.isEmpty()) {
                            Text(stringResource(R.string.no_audio))
                        } else {
                            TrackChoice(
                                stringResource(R.string.audio_off),
                                audio.none { it.selected && it.id != "-1" },
                            ) { onIntent(PlayerIntent.Audio("-1")) }
                            audio.filter { it.id != "-1" }.forEach { track ->
                                TrackChoice(track.label, track.selected) { onIntent(PlayerIntent.Audio(track.id)) }
                            }
                        }
                        HorizontalDivider()
                        Text(stringResource(R.string.subtitles), style = MaterialTheme.typography.titleMedium)
                        val selected = state.playback.subtitleTracks.filter { it.selected }
                        val off = selected.isEmpty()
                        TrackChoice(stringResource(R.string.subtitle_off), off) { onIntent(PlayerIntent.Subtitle("OFF")) }
                        state.playback.subtitleTracks.filter { it.id != "-1" && !it.external }.forEach { track ->
                            TrackChoice(track.label, track.selected) { onIntent(PlayerIntent.Subtitle("track:" + track.id)) }
                        }
                        val externalActive = selected.any { it.external && it.id == state.chosenExternalTrackId }
                        state.matches.forEach { item ->
                            TrackChoice(
                                item.displayName,
                                externalActive && state.chosenSubtitle == item.key,
                            ) { onIntent(PlayerIntent.Subtitle(item.key, item.displayName)) }
                        }
                        val chosen = state.chosenSubtitle
                        if (externalActive && chosen != null && state.directorySubtitles.none { it.key == chosen }) {
                            TrackChoice(state.chosenExternalName ?: stringResource(R.string.manual_subtitle), true) {
                                onIntent(PlayerIntent.Subtitle(chosen, state.chosenExternalName))
                            }
                        }
                        if (state.needsDirectory) {
                            Text(stringResource(R.string.no_subtitle_directory))
                        }
                        Row {
                            if (state.needsDirectory) {
                                AccessibleIconButton(R.drawable.ic_folder, R.string.grant_subtitle_directory) {
                                    onIntent(PlayerIntent.PickDirectory)
                                }
                            }
                            AccessibleIconButton(R.drawable.ic_subtitles, R.string.pick_local_subtitle) {
                                onIntent(PlayerIntent.PickSubtitleFile)
                            }
                            AccessibleIconButton(R.drawable.ic_server, R.string.pick_lan_subtitle) { showRemote = true }
                        }
                        val other = state.directorySubtitles.filter { sub -> state.matches.none { it.key == sub.key } }
                        if (other.isNotEmpty()) {
                            Text(stringResource(R.string.other_subtitles), style = MaterialTheme.typography.titleSmall)
                            other.forEach {
                                TrackChoice(
                                    it.displayName,
                                    externalActive && state.chosenSubtitle == it.key,
                                ) { onIntent(PlayerIntent.Subtitle(it.key, it.displayName)) }
                            }
                        }
                        state.notice?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackChoice(
    title: String,
    selected: Boolean,
    select: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        leadingContent = { RadioButton(selected, onClick = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.selectable(selected, role = Role.RadioButton, onClick = select),
    )
}
