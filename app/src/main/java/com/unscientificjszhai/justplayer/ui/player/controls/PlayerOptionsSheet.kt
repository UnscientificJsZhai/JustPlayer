package com.unscientificjszhai.justplayer.ui.player.controls

import android.os.SystemClock
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.EqualizerPreset
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import com.unscientificjszhai.justplayer.ui.player.PlayerUiState
import com.unscientificjszhai.justplayer.ui.player.canRequestPlayerOrientation
import com.unscientificjszhai.justplayer.ui.player.playbackTime
import com.unscientificjszhai.justplayer.ui.settings.ChoiceSetting
import com.unscientificjszhai.justplayer.ui.settings.ToggleSetting
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 标识更多操作面板中可切换的子页面。
 *
 * @param label 子页面标题的字符串资源。
 */
private enum class Panel(
    val label: Int,
) {
    OPTIONS(R.string.more_player),
    PICTURE(R.string.picture_controls),
    TIMING(R.string.timing_controls),
    EQUALIZER(R.string.equalizer),
    LISTS(R.string.playlists),
    MEDIA(R.string.media_info),
}

/** 区分待校准轨道及其参照事件，延迟为正时会推迟该轨道。 */
internal enum class DelayTrack(
    val label: Int,
    val trackMark: Int,
    val referenceMark: Int,
) {
    AUDIO(R.string.calibrate_audio, R.string.mark_sound_heard, R.string.mark_scene_seen),
    SUBTITLE(R.string.calibrate_subtitle, R.string.mark_subtitle_seen, R.string.mark_voice_heard),
}

/** 保存先观察到的事件类型及单调时钟时间，供第二次点击计算校正量。 */
private data class DelayMark(
    val isTrack: Boolean,
    val elapsedMs: Long,
)

/**
 * 显示当前视频的画面、时间、均衡器、列表及媒体信息操作。
 *
 * @param state 当前媒体信息及可用轨道和全局设置。
 * @param control 控制面板显示的播放参数和队列。
 * @param dispatch 处理用户选择或调节产生的播放操作。
 * @param tracks 从更多操作切换至音轨及字幕面板。
 * @param close 关闭当前操作面板。
 * @param calibrate 在播放画面上打开所选轨道的打点控件。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerOptionsSheet(
    state: PlayerUiState,
    control: ControlState,
    dispatch: (PlayerIntent) -> Unit,
    tracks: () -> Unit,
    close: () -> Unit,
    calibrate: (DelayTrack) -> Unit,
) {
    var panel by rememberSaveable { mutableStateOf(Panel.OPTIONS) }
    val send: (ControlAction) -> Unit = { dispatch(PlayerIntent.Control(it)) }
    val hasAudio = state.playback.audioTracks.any { it.id != "-1" }
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), sheetMaxWidth = 640.dp) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
            val memory = state.settings.playback
            val scopeLabel =
                when {
                    panel == Panel.PICTURE -> {
                        R.string.picture_scope
                    }

                    panel == Panel.TIMING && memory.rememberPlaybackSpeedPerMedia && memory.rememberAudioDelayPerMedia -> {
                        R.string.speed_delay_memory_scope
                    }

                    panel == Panel.TIMING && memory.rememberPlaybackSpeedPerMedia -> {
                        R.string.speed_memory_scope
                    }

                    panel == Panel.TIMING && memory.rememberAudioDelayPerMedia -> {
                        R.string.delay_memory_scope
                    }

                    panel == Panel.EQUALIZER -> {
                        R.string.equalizer_scope
                    }

                    panel == Panel.LISTS -> {
                        R.string.playlist_scope
                    }

                    panel == Panel.MEDIA || panel == Panel.OPTIONS -> {
                        null
                    }

                    else -> {
                        R.string.current_video_scope
                    }
                }
            if (scopeLabel != null) Text(stringResource(scopeLabel), style = MaterialTheme.typography.labelMedium)
            if (panel != Panel.OPTIONS) TextButton({ panel = Panel.OPTIONS }) { Text(stringResource(R.string.back)) }
            Text(stringResource(panel.label), style = MaterialTheme.typography.titleLarge)
            when (panel) {
                Panel.OPTIONS -> {
                    TextButton(tracks) { Text(stringResource(R.string.audio_subtitles)) }
                    Panel.entries.filter { it != Panel.OPTIONS }.forEach { target ->
                        TextButton(
                            { panel = target },
                            enabled = target != Panel.EQUALIZER || hasAudio,
                        ) { Text(stringResource(target.label)) }
                    }
                    if (!hasAudio) Text(stringResource(R.string.no_audio))
                    ToggleSetting(stringResource(R.string.single_loop), control.loop) { send(ControlAction.ToggleLoop) }
                    if (state.playback.seekable) {
                        val a = control.a
                        val b = control.b
                        when {
                            b != null && a != null -> Text(stringResource(R.string.ab_range, playbackTime(a), playbackTime(b)))
                            a != null -> Text(stringResource(R.string.ab_start, playbackTime(a)))
                        }
                        Row {
                            if (b ==
                                null
                            ) {
                                TextButton({ send(ControlAction.LoopMarker) }) {
                                    Text(
                                        stringResource(
                                            if (a ==
                                                null
                                            ) {
                                                R.string.set_a
                                            } else {
                                                R.string.set_b
                                            },
                                        ),
                                    )
                                }
                            }
                            if (a != null) TextButton({ send(ControlAction.ClearMarkers) }) { Text(stringResource(R.string.clear_ab)) }
                        }
                    }
                    var sleep by rememberSaveable { mutableStateOf("30") }
                    NumberInput(sleep, { sleep = it }, R.string.sleep_minutes)
                    Row {
                        TextButton({
                            send(ControlAction.Sleep(sleep.toInt()))
                        }, enabled = sleep.toIntOrNull() in 1..1440) { Text(stringResource(R.string.set_timer)) }
                        if (control.sleepUntil != null || control.stopAfterCurrent) {
                            TextButton({ send(ControlAction.Sleep(0)) }) { Text(stringResource(R.string.cancel_timer)) }
                        }
                    }
                    ToggleSetting(stringResource(R.string.sleep_after_current), control.stopAfterCurrent) {
                        send(if (it) ControlAction.SleepAfterCurrent else ControlAction.Sleep(0))
                    }
                    control.sleepUntil?.let { until ->
                        val now by produceState(System.currentTimeMillis(), until) {
                            while (true) {
                                value = System.currentTimeMillis()
                                kotlinx.coroutines.delay(1000)
                            }
                        }
                        val remainingMs = (until - now).coerceAtLeast(0L)
                        val targetTime =
                            java.text.DateFormat
                                .getTimeInstance(java.text.DateFormat.SHORT)
                                .format(java.util.Date(until))
                        Text(stringResource(R.string.sleep_remaining, playbackTime(remainingMs), targetTime))
                    }
                }

                Panel.PICTURE -> {
                    if (memory.rememberBrightness) Text(stringResource(R.string.brightness_memory_scope))
                    ChoiceSetting(
                        stringResource(R.string.picture_scale),
                        control.scale,
                        VideoScaleMode.entries,
                        label = { stringResource(scaleLabel(it)) },
                    ) {
                        send(ControlAction.Scale(it))
                    }
                    if (canRequestPlayerOrientation(lockCurrent = true)) {
                        ToggleSetting(
                            stringResource(R.string.lock_orientation),
                            control.orientationLocked,
                        ) { send(ControlAction.ToggleOrientation) }
                    } else {
                        Text(stringResource(R.string.orientation_lock_multi_window))
                    }
                    var draggedBrightness by remember { mutableStateOf<Float?>(null) }
                    val brightness = draggedBrightness ?: control.brightness ?: .5f
                    val brightnessLabel = stringResource(R.string.brightness_value, (brightness * 100).roundToInt())
                    Text(brightnessLabel)
                    Slider(
                        brightness,
                        {
                            draggedBrightness = it
                            send(ControlAction.Brightness(it, false))
                        },
                        modifier = Modifier.semantics { contentDescription = brightnessLabel },
                        valueRange = .01f..1f,
                        onValueChangeFinished = {
                            draggedBrightness?.let { send(ControlAction.Brightness(it, true)) }
                            draggedBrightness = null
                        },
                    )
                    val volumeLabel =
                        stringResource(
                            if (control.volume >
                                100
                            ) {
                                R.string.volume_boost_value
                            } else {
                                R.string.volume_value
                            },
                            control.volume,
                        )
                    Text(volumeLabel)
                    Slider(
                        control.volume.toFloat(),
                        { send(ControlAction.Volume(it.roundToInt())) },
                        modifier = Modifier.semantics { contentDescription = volumeLabel },
                        valueRange =
                            0f..if (state.settings.control.audioBoostEnabled) 200f else 100f,
                    )
                }

                Panel.TIMING -> {
                    ChoiceSetting(
                        stringResource(
                            R.string.speed,
                        ),
                        control.speed,
                        listOf(.25f, .5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f, 4f),
                        label = {
                            "$it×"
                        },
                    ) {
                        send(ControlAction.Speed(it))
                    }
                    var draggedRate by remember { mutableStateOf<Float?>(null) }
                    val rate = draggedRate ?: control.speed
                    val rateLabel = stringResource(R.string.rate_value, rate)
                    Text(rateLabel)
                    Slider(
                        value = rate,
                        onValueChange = { draggedRate = (it * 100).roundToInt() / 100f },
                        onValueChangeFinished = {
                            draggedRate?.let { send(ControlAction.Speed(it)) }
                            draggedRate = null
                        },
                        valueRange = .25f..4f,
                        modifier = Modifier.semantics { contentDescription = rateLabel },
                    )
                    if (hasAudio) {
                        ToggleSetting(
                            stringResource(R.string.preserve_audio_pitch),
                            control.timeStretching,
                        ) { send(ControlAction.TimeStretch(it)) }
                    }
                    if (state.playback.seekable) {
                        var time by rememberSaveable { mutableStateOf(playbackTime(state.playback.positionMs)) }
                        NumberInput(time, { time = it }, R.string.jump_to, KeyboardType.Text)
                        val parsed = parsePlaybackTime(time)
                        TextButton(
                            {
                                parsed?.let {
                                    dispatch(PlayerIntent.Seek(it))
                                    close()
                                }
                            },
                            enabled =
                                parsed != null && parsed <= state.playback.durationMs,
                        ) {
                            Text(stringResource(R.string.jump))
                        }
                    }
                    if (hasAudio) {
                        DelayEditor(R.string.audio_delay, control.audioDelayUs) { send(ControlAction.AudioDelay(it)) }
                        TextButton({ calibrate(DelayTrack.AUDIO) }) { Text(stringResource(DelayTrack.AUDIO.label)) }
                    } else {
                        Text(stringResource(R.string.no_audio))
                    }
                    DelayEditor(R.string.subtitle_delay, control.subtitleDelayUs) { send(ControlAction.SubtitleDelay(it)) }
                    TextButton({ calibrate(DelayTrack.SUBTITLE) }) { Text(stringResource(DelayTrack.SUBTITLE.label)) }
                }

                Panel.EQUALIZER -> {
                    EqualizerPanel(control, send)
                }

                Panel.LISTS -> {
                    PlaylistPanel(control, send)
                }

                Panel.MEDIA -> {
                    Text(state.source?.displayName.orEmpty(), style = MaterialTheme.typography.titleMedium)
                    Text(control.info)
                    Text(stringResource(R.string.duration_info, playbackTime(state.playback.durationMs)))
                }
            }
            control.message?.let { Text(stringResource(it)) }
        }
    }
}

/** 在视频上沿打点，让画面和字幕在对时期间保持可见。 */
@Composable
internal fun DelayCalibration(
    track: DelayTrack,
    control: ControlState,
    status: PlaybackStatus,
    dispatch: (PlayerIntent) -> Unit,
    close: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val delay = if (track == DelayTrack.AUDIO) control.audioDelayUs else control.subtitleDelayUs
    // 缓冲、暂停或变速会中断这次对时。使用单调时钟以免受 VLC 低频进度回调的量化误差影响。
    var firstMark by remember(track, status, control.speed, delay) { mutableStateOf<DelayMark?>(null) }
    val mark = { isTrack: Boolean ->
        val now = SystemClock.elapsedRealtime()
        val first = firstMark
        if (first == null || first.isTrack == isTrack) {
            firstMark = DelayMark(isTrack, now)
        } else {
            val elapsedUs = ((now - first.elapsedMs) * 1000.0 * control.speed).roundToLong()
            val offsetUs = (delay + if (isTrack) -elapsedUs else elapsedUs).coerceIn(-3_600_000_000L, 3_600_000_000L)
            val action = if (track == DelayTrack.AUDIO) ControlAction.AudioDelay(offsetUs) else ControlAction.SubtitleDelay(offsetUs)
            firstMark = null
            dispatch(PlayerIntent.Control(action))
        }
    }
    Surface(modifier, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.calibration_delay, stringResource(track.label), delay / 1000))
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                if (status == PlaybackStatus.PAUSED || status == PlaybackStatus.COMPLETED) {
                    TextButton({ dispatch(PlayerIntent.TogglePlay) }) { Text(stringResource(R.string.play_video)) }
                }
                TextButton({ mark(true) }, enabled = status == PlaybackStatus.PLAYING && firstMark?.isTrack != true) {
                    Text(stringResource(track.trackMark))
                }
                TextButton({ mark(false) }, enabled = status == PlaybackStatus.PLAYING && firstMark?.isTrack != false) {
                    Text(stringResource(track.referenceMark))
                }
                TextButton(close) { Text(stringResource(R.string.close_calibration)) }
            }
        }
    }
}

@Composable
private fun NumberInput(
    value: String,
    change: (String) -> Unit,
    label: Int,
    keyboard: KeyboardType = KeyboardType.Number,
) {
    OutlinedTextField(
        value,
        change,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
    )
}

@Composable
private fun DelayEditor(
    title: Int,
    valueUs: Long,
    set: (Long) -> Unit,
) {
    var value by rememberSaveable(valueUs) { mutableStateOf((valueUs / 1000).toString()) }
    NumberInput(value, { value = it }, title, KeyboardType.Text)
    Row {
        TextButton({ set(valueUs - 50000) }) { Text("−50 ms") }
        TextButton({ set(valueUs + 50000) }) { Text("+50 ms") }
        val parsed = value.toLongOrNull()?.takeIf { it in -3_600_000L..3_600_000L }
        TextButton({ parsed?.let { set(it * 1000) } }, enabled = parsed != null) { Text(stringResource(R.string.apply_value)) }
        TextButton({ set(0) }) { Text(stringResource(R.string.reset_value)) }
    }
}

@Composable
private fun EqualizerPanel(
    control: ControlState,
    send: (ControlAction) -> Unit,
) {
    val curve = control.equalizer
    ToggleSetting(stringResource(R.string.equalizer), curve != null) { send(ControlAction.Equalize(if (it) EqualizerCurve() else null)) }
    if (curve == null) return
    if (control.presets.isNotEmpty()) {
        ChoiceSetting<EqualizerPreset?>(
            stringResource(R.string.eq_presets),
            control.selectedPreset,
            control.presets,
            label = {
                when {
                    it == null -> stringResource(R.string.eq_custom)
                    it.builtIn -> stringResource(R.string.eq_builtin_name, it.name)
                    else -> stringResource(R.string.eq_custom_name, it.name)
                }
            },
        ) { preset ->
            if (preset != null) send(ControlAction.Equalize(preset.curve, preset))
        }
    }
    val preamp = stringResource(R.string.preamp, curve.preAmp)
    Text(preamp)
    Slider(
        curve.preAmp,
        { send(ControlAction.Equalize(curve.copy(preAmp = it))) },
        modifier =
            Modifier.semantics {
                contentDescription =
                    preamp
            },
        valueRange = -20f..20f,
    )
    curve.bands.forEachIndexed { index, gain ->
        val band = stringResource(R.string.band_gain, control.frequencies.getOrNull(index)?.roundToInt() ?: index, gain)
        Text(band)
        Slider(
            gain,
            { value -> send(ControlAction.Equalize(curve.copy(bands = curve.bands.toMutableList().apply { set(index, value) }))) },
            modifier = Modifier.semantics { contentDescription = band },
            valueRange =
                -20f..20f,
        )
    }
    var name by rememberSaveable { mutableStateOf("") }
    NumberInput(name, { name = it }, R.string.eq_preset_name, KeyboardType.Text)
    Row {
        TextButton({
            send(ControlAction.SavePreset(name, curve))
            name = ""
        }, enabled = name.isNotBlank()) { Text(stringResource(R.string.save_preset)) }
        val selectedPreset = control.selectedPreset
        if (selectedPreset != null && !selectedPreset.builtIn) {
            TextButton({ send(ControlAction.DeletePreset(selectedPreset.name)) }) {
                Text(stringResource(R.string.delete_preset))
            }
        }
    }
}

@Composable
private fun PlaylistPanel(
    control: ControlState,
    send: (ControlAction) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var renamingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var renamingText by rememberSaveable { mutableStateOf("") }
    var deletingId by rememberSaveable { mutableStateOf<Long?>(null) }
    NumberInput(name, { name = it }, R.string.playlist_name, KeyboardType.Text)
    TextButton({
        send(ControlAction.NewPlaylist(name))
        name = ""
    }, enabled = name.isNotBlank()) { Text(stringResource(R.string.create_and_add)) }
    control.playlists.forEach { list ->
        val selectedList = list.playlistId == control.queueId
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ send(ControlAction.Queue(list.playlistId)) }) {
                Text(
                    list.name,
                    color = if (selectedList) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                )
            }
            TextButton({ send(ControlAction.AddToPlaylist(list.playlistId)) }) { Text(stringResource(R.string.add_current)) }
            TextButton({
                renamingId = list.playlistId
                renamingText = list.name
            }) { Text(stringResource(R.string.rename_playlist)) }
            TextButton({ deletingId = list.playlistId }) { Text(stringResource(R.string.delete_playlist)) }
        }
    }
    if (control.queueId != null) {
        val selected = control.playlists.find { it.playlistId == control.queueId }
        selected?.let { Text(it.name, style = MaterialTheme.typography.titleMedium) }
        val playingLabel = stringResource(R.string.current_playing)
        control.queue.forEachIndexed { index, item ->
            val isCurrent = item.itemId == control.itemId
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    { send(ControlAction.PlayItem(item)) },
                    modifier =
                        Modifier.semantics {
                            if (isCurrent) stateDescription = playingLabel
                        },
                ) {
                    Text(
                        if (isCurrent) "${item.source.displayName} · $playingLabel" else item.source.displayName,
                        color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                }
                TextButton(
                    { send(ControlAction.MovePlaylistItem(item.playlistId, item.itemId, index - 1)) },
                    enabled = index > 0,
                ) { Text(stringResource(R.string.move_up)) }
                TextButton(
                    { send(ControlAction.MovePlaylistItem(item.playlistId, item.itemId, index + 1)) },
                    enabled = index < control.queue.lastIndex,
                ) { Text(stringResource(R.string.move_down)) }
                TextButton({ send(ControlAction.RemovePlaylistItem(item.itemId)) }) {
                    Text(stringResource(R.string.remove_playlist_item))
                }
            }
        }
    }
    renamingId?.let { id ->
        val valid = renamingText.trim().isNotEmpty()
        AlertDialog(
            onDismissRequest = { renamingId = null },
            title = { Text(stringResource(R.string.rename_playlist)) },
            text = {
                OutlinedTextField(
                    value = renamingText,
                    onValueChange = { renamingText = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.playlist_name)) },
                )
            },
            confirmButton = {
                TextButton(
                    {
                        send(ControlAction.RenamePlaylist(id, renamingText))
                        renamingId = null
                    },
                    enabled = valid,
                ) { Text(stringResource(R.string.save_setting)) }
            },
            dismissButton = { TextButton({ renamingId = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deletingId?.let { id ->
        val targetName =
            control.playlists
                .find { it.playlistId == id }
                ?.name
                .orEmpty()
        AlertDialog(
            onDismissRequest = { deletingId = null },
            title = { Text(stringResource(R.string.delete_playlist)) },
            text = { Text(stringResource(R.string.delete_playlist_confirm, targetName)) },
            confirmButton = {
                TextButton({
                    send(ControlAction.DeletePlaylist(id))
                    deletingId = null
                }) { Text(stringResource(R.string.delete_playlist)) }
            },
            dismissButton = { TextButton({ deletingId = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/**
 * 将输入的秒、分秒或时分秒转换为媒体定位时间。
 *
 * @param raw 用户输入的非负时间文本，可用冒号分隔。
 * @return 对应的毫秒数，字段数量、字符或数值范围无效时为空。
 */
internal fun parsePlaybackTime(raw: String): Long? {
    val parts = raw.trim().split(':')
    if (parts.size !in 1..3 || parts.any { it.isEmpty() || !it.all(Char::isDigit) }) return null
    var seconds = 0L
    for ((index, part) in parts.withIndex()) {
        val n = part.toLongOrNull() ?: return null
        if ((index > 0 && n >= 60) || n > 359999L) return null
        seconds = seconds * 60 + n
    }
    return seconds * 1000
}

private fun scaleLabel(mode: VideoScaleMode): Int =
    when (mode) {
        VideoScaleMode.BEST_FIT -> R.string.scale_best
        VideoScaleMode.FIT_SCREEN -> R.string.scale_fit
        VideoScaleMode.FILL_CROP -> R.string.scale_fill
        VideoScaleMode.ORIGINAL_CENTER -> R.string.scale_original
        VideoScaleMode.RATIO_16_9 -> R.string.scale_16_9
        VideoScaleMode.RATIO_4_3 -> R.string.scale_4_3
    }
