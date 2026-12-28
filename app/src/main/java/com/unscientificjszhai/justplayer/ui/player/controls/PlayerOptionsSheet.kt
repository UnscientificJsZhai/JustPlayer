package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.player.engine.ActiveDecoderInfo
import com.unscientificjszhai.justplayer.player.engine.HybridDecodePolicy
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import com.unscientificjszhai.justplayer.ui.player.PlayerModalBottomSheet
import com.unscientificjszhai.justplayer.ui.player.PlayerSheetEasing
import com.unscientificjszhai.justplayer.ui.player.PlayerUiState
import com.unscientificjszhai.justplayer.ui.player.canRequestPlayerOrientation
import com.unscientificjszhai.justplayer.ui.player.playbackTime
import com.unscientificjszhai.justplayer.ui.settings.ChoiceSetting
import com.unscientificjszhai.justplayer.ui.settings.ToggleSetting
import com.unscientificjszhai.justplayer.ui.settings.decodeModeLabelRes
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.math.roundToLong
private const val MICROS_PER_MILLISECOND = 1_000L
private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val DELAY_LIMIT_US = 3_600_000_000L
private const val DELAY_STEP_US = 50_000L
private const val MAX_SPLIT_TIME_PARTS = 3
private const val MAX_TIME_COMPONENT = 359_999L
private val TwoColumnOptionsMinWidth = 480.dp

/**
 * 标识更多操作面板中可切换的子页面。
 *
 * @param label 子页面标题的字符串资源。
 * @param icon 子页面入口的 Material 图标。
 */
private enum class Panel(
    @get:StringRes val label: Int,
    @get:DrawableRes val icon: Int,
) {
    OPTIONS(R.string.more_player, R.drawable.ic_more_horiz),
    PICTURE(R.string.picture_controls, R.drawable.ic_aspect_ratio_rounded),
    TIMING(R.string.timing_controls, R.drawable.ic_access_time),
    EQUALIZER(R.string.equalizer, R.drawable.ic_equalizer),
    LISTS(R.string.playlists, R.drawable.ic_playlist),
    MEDIA(R.string.media_info, R.drawable.ic_info),
}

/**
 * 更多菜单中的页面入口。
 *
 * @property label 入口名称的字符串资源。
 * @property icon 入口图标资源。
 * @property enabled 是否可以打开对应页面。
 * @property open 打开页面时执行的操作。
 */
private data class OptionEntry(
    @get:StringRes val label: Int,
    @get:DrawableRes val icon: Int,
    val enabled: Boolean,
    val open: () -> Unit,
)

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
 * @param close 关闭当前操作面板。
 * @param calibrate 在播放画面上打开所选轨道的打点控件。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerOptionsSheet(
    state: PlayerUiState,
    control: ControlState,
    dispatch: (PlayerIntent) -> Unit,
    close: () -> Unit,
    calibrate: (DelayTrack) -> Unit,
) {
    var panel by rememberSaveable { mutableStateOf(Panel.OPTIONS) }
    val latestDispatch by rememberUpdatedState(dispatch)
    val latestClose by rememberUpdatedState(close)
    val send = remember { { action: ControlAction -> latestDispatch(PlayerIntent.Control(action)) } }
    LaunchedEffect(panel, state.playback.decoderInfo) {
        if (panel == Panel.MEDIA) send(ControlAction.MediaInfo)
    }
    val hasAudio = state.playback.audioTracks.any { it.id != "-1" }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismissWithAnimation: (() -> Unit) -> Unit =
        remember(sheetState, scope) {
            {
                afterHide ->
                scope.launch { sheetState.hide() }.invokeOnCompletion {
                    if (!sheetState.isVisible) afterHide()
                }
            }
        }
    val openPanel = remember { { target: Panel -> panel = target } }
    val openSettings =
        remember(dismissWithAnimation) {
            {
                dismissWithAnimation {
                    latestClose()
                    latestDispatch(PlayerIntent.OpenSettings)
                }
            }
        }
    PlayerModalBottomSheet(onDismissRequest = close, sheetState = sheetState) {
        AnimatedContent(
            targetState = panel,
            transitionSpec = {
                fadeIn(
                    animationSpec =
                        tween(
                            durationMillis = 180,
                            easing = PlayerSheetEasing,
                        ),
                ) togetherWith
                    fadeOut(animationSpec = tween(durationMillis = 120, easing = LinearEasing))
            },
            label = "player-options-panel",
        ) { currentPanel ->
            val title = stringResource(currentPanel.label)
            Column(Modifier.fillMaxWidth().semantics { paneTitle = title }) {
                OptionsHeader(title, showBack = currentPanel != Panel.OPTIONS) { panel = Panel.OPTIONS }
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
                    when (currentPanel) {
                        Panel.OPTIONS -> PlaybackOptions(
                            playback = state.playback,
                            control = control,
                            openPanel = openPanel,
                            send = send,
                            openSettings = openSettings,
                        )

                        Panel.PICTURE -> PictureOptions(control, send)

                        Panel.TIMING -> {
                            TimingOptions(state, control, hasAudio, { position ->
                                dispatch(PlayerIntent.Seek(position))
                                dismissWithAnimation(close)
                            }, calibrate, send)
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
    }
}

@Composable
private fun OptionsHeader(title: String, showBack: Boolean, back: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) {
            AccessibleIconButton(R.drawable.ic_back, R.string.back, onClick = back)
        }
        Text(
            title,
            modifier = Modifier.padding(vertical = 8.dp).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
        )
    }
}

@Composable
private fun PlaybackOptions(
    playback: PlaybackSessionState,
    control: ControlState,
    openPanel: (Panel) -> Unit,
    send: (ControlAction) -> Unit,
    openSettings: () -> Unit,
) {
    val decoderInfo = playback.decoderInfo
    val hasAudio = playback.audioTracks.any { it.id != "-1" }
    val canSwitchDecodeMode = HybridDecodePolicy.canRebuildSessionAtPosition(playback.canResume, playback.positionMs)
    val panels = listOf(Panel.PICTURE, Panel.EQUALIZER, Panel.TIMING, Panel.LISTS, Panel.MEDIA)
    val entries = panels.map { panel -> OptionEntry(panel.label, panel.icon, panel != Panel.EQUALIZER || hasAudio) { openPanel(panel) } }
    OptionsEntries(entries + OptionEntry(R.string.settings, R.drawable.ic_settings, true, openSettings))
    val summaryLabels =
        DecodeModeSummaryLabels(
            hardwarePrefer = stringResource(R.string.decode_mode_hardware_prefer),
            softwareOnly = stringResource(R.string.decode_mode_software_only),
            videoPrefix = stringResource(R.string.decoder_summary_video_prefix),
            audioPrefix = stringResource(R.string.decoder_summary_audio_prefix),
            videoHardware = stringResource(R.string.decoder_summary_video_hardware),
            videoSoftware = stringResource(R.string.decoder_summary_video_software),
            audioSystem = stringResource(R.string.decoder_summary_audio_system),
            ffmpeg = stringResource(R.string.decoder_summary_ffmpeg),
            plugin = stringResource(R.string.decoder_summary_plugin),
            preparing = stringResource(R.string.decoder_summary_preparing),
        )
    val decodeModeSummary = formatSessionDecodeModeSummary(decoderInfo, summaryLabels)
    val decodeModeSupportingText =
        if (canSwitchDecodeMode) {
            decodeModeSummary
        } else {
            "$decodeModeSummary · ${stringResource(R.string.session_decode_mode_unavailable_sequential)}"
        }
    ChoiceSetting(
        title = stringResource(R.string.session_decode_mode),
        selected = decoderInfo.effectiveMode,
        options = VideoDecodeMode.entries,
        label = { stringResource(decodeModeLabelRes(it)) },
        supportingText = decodeModeSupportingText,
        dismissIcon = R.drawable.ic_close,
        enabled = canSwitchDecodeMode,
    ) { mode ->
        if (mode != decoderInfo.effectiveMode || decoderInfo.autoFallbackTriggered) {
            send(ControlAction.SessionDecodeMode(mode))
        }
    }
    SessionDecoderPickers(
        decoderInfo = decoderInfo,
        hasAudio = hasAudio,
        canSwitchDecodeMode = canSwitchDecodeMode,
        send = send,
    )
    ToggleSetting(stringResource(R.string.single_loop), control.loop) { send(ControlAction.ToggleLoop) }
    ToggleSetting(stringResource(R.string.sleep_after_current), control.stopAfterCurrent) {
        send(if (it) ControlAction.SleepAfterCurrent else ControlAction.Sleep(0))
    }
}

@Composable
private fun SessionDecoderPickers(
    decoderInfo: ActiveDecoderInfo,
    hasAudio: Boolean,
    canSwitchDecodeMode: Boolean,
    send: (ControlAction) -> Unit,
) {
    if (decoderInfo.availableSessionVideoBackends.size > 1) {
        val currentVideoKey = decoderInfo.sessionVideoBackendOverrideKey
        val videoOptions = decoderInfo.availableSessionVideoBackends
        val selectedVideoOption =
            videoOptions.firstOrNull { it.backendKey == currentVideoKey } ?: videoOptions.first()
        val videoSupporting =
            if (canSwitchDecodeMode) {
                selectedVideoOption.label
            } else {
                "${selectedVideoOption.label} · ${stringResource(R.string.session_video_decoder_unavailable_sequential)}"
            }
        ChoiceSetting(
            title = stringResource(R.string.session_video_decoder_title),
            selected = selectedVideoOption.backendKey,
            options = videoOptions.map { it.backendKey },
            label = { key ->
                videoOptions.firstOrNull { it.backendKey == key }?.label
                    ?: stringResource(R.string.session_audio_decoder_follow_global)
            },
            supportingText = videoSupporting,
            dismissIcon = R.drawable.ic_close,
            enabled = canSwitchDecodeMode,
        ) { targetKey ->
            if (targetKey != currentVideoKey) {
                send(ControlAction.SessionVideoDecoder(targetKey))
            }
        }
    }
    if (hasAudio && decoderInfo.availableSessionAudioBackends.size > 1) {
        val currentAudioKey = decoderInfo.sessionAudioBackendOverrideKey
        val audioOptions = decoderInfo.availableSessionAudioBackends
        val selectedOption =
            audioOptions.firstOrNull { it.backendKey == currentAudioKey } ?: audioOptions.first()
        val audioSupporting =
            if (canSwitchDecodeMode) {
                selectedOption.label
            } else {
                "${selectedOption.label} · ${stringResource(R.string.session_audio_decoder_unavailable_sequential)}"
            }
        ChoiceSetting(
            title = stringResource(R.string.session_audio_decoder_title),
            selected = selectedOption.backendKey,
            options = audioOptions.map { it.backendKey },
            label = { key ->
                audioOptions.firstOrNull { it.backendKey == key }?.label
                    ?: stringResource(R.string.session_audio_decoder_follow_global)
            },
            supportingText = audioSupporting,
            dismissIcon = R.drawable.ic_close,
            enabled = canSwitchDecodeMode,
        ) { targetKey ->
            if (targetKey != currentAudioKey) {
                send(ControlAction.SessionAudioDecoder(targetKey))
            }
        }
    }
}

@Composable
private fun OptionsEntries(entries: List<OptionEntry>) {
    Layout(
        modifier = Modifier.fillMaxWidth(),
        content = {
            entries.forEach { entry ->
                ListItem(
                    headlineContent = { Text(stringResource(entry.label)) },
                    leadingContent = { Icon(painterResource(entry.icon), null) },
                    trailingContent = { Icon(painterResource(R.drawable.ic_arrow_forward), null) },
                    supportingContent = if (entry.enabled) null else ({ Text(stringResource(R.string.no_audio)) }),
                    modifier = Modifier.clickable(enabled = entry.enabled, onClick = entry.open),
                )
            }
        },
    ) { measurables, constraints ->
        val columns = if (constraints.maxWidth >= TwoColumnOptionsMinWidth.roundToPx()) 2 else 1
        val itemWidth = constraints.maxWidth / columns
        val itemConstraints = Constraints.fixedWidth(itemWidth)
        val placeables = measurables.map { it.measure(itemConstraints) }
        val rows = placeables.chunked(columns)
        val rowHeights = rows.map { row -> row.maxOf { it.height } }
        val totalHeight = rowHeights.sum()
        layout(constraints.maxWidth, totalHeight) {
            var y = 0
            rows.forEachIndexed { rowIndex, row ->
                row.forEachIndexed { colIndex, placeable ->
                    placeable.placeRelative(colIndex * itemWidth, y)
                }
                y += rowHeights[rowIndex]
            }
        }
    }
}

@Composable
private fun PictureOptions(
    control: ControlState,
    send: (ControlAction) -> Unit,
) {
    ChoiceSetting(
        stringResource(R.string.picture_scale),
        control.scale,
        VideoScaleMode.entries,
        label = { stringResource(scaleLabel(it)) },
        dismissIcon = R.drawable.ic_close,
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
    val brightness = control.brightness ?: .5f
    val brightnessLabel = stringResource(R.string.brightness_value, (brightness * 100).roundToInt())
    Text(brightnessLabel)
    Slider(
        brightness,
        { send(ControlAction.Brightness(it)) },
        modifier = Modifier.semantics { contentDescription = brightnessLabel },
        valueRange = .01f..1f,
    )
    val volumeLabel = stringResource(R.string.volume_value, control.volume)
    Text(volumeLabel)
    Slider(
        control.volume.toFloat(),
        { send(ControlAction.Volume(it.roundToInt())) },
        modifier = Modifier.semantics { contentDescription = volumeLabel },
        valueRange = 0f..100f,
    )
}

@Composable
private fun TimingOptions(
    state: PlayerUiState,
    control: ControlState,
    hasAudio: Boolean,
    seek: (Long) -> Unit,
    calibrate: (DelayTrack) -> Unit,
    send: (ControlAction) -> Unit,
) {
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
        AccessibleIconButton(
            R.drawable.ic_arrow_forward,
            R.string.jump,
            enabled = parsed != null && parsed <= state.playback.durationMs,
        ) {
            parsed?.let(seek)
        }
    }
    if (hasAudio) {
        DelayEditor(R.string.audio_delay, control.audioDelayUs) { send(ControlAction.AudioDelay(it)) }
        AccessibleIconButton(R.drawable.ic_flag, DelayTrack.AUDIO.label) {
            calibrate(DelayTrack.AUDIO)
        }
    } else {
        Text(stringResource(R.string.no_audio))
    }
    DelayEditor(R.string.subtitle_delay, control.subtitleDelayUs) { send(ControlAction.SubtitleDelay(it)) }
    AccessibleIconButton(R.drawable.ic_flag, DelayTrack.SUBTITLE.label) {
        calibrate(DelayTrack.SUBTITLE)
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
    // 缓冲、暂停或变速会中断这次对时。使用单调时钟以免受低频进度回调的量化误差影响。
    val elapsedRealtime = LocalSleepTimerClock.current
    var firstMark by remember(track, status, control.speed, delay) { mutableStateOf<DelayMark?>(null) }
    val mark = { isTrack: Boolean ->
        val now = elapsedRealtime()
        val first = firstMark
        if (first == null || first.isTrack == isTrack) {
            firstMark = DelayMark(isTrack, now)
        } else {
            val elapsedUs = ((now - first.elapsedMs) * MICROS_PER_MILLISECOND.toDouble() * control.speed).roundToLong()
            val offsetUs = (delay + if (isTrack) -elapsedUs else elapsedUs).coerceIn(-DELAY_LIMIT_US, DELAY_LIMIT_US)
            val action = if (track == DelayTrack.AUDIO) ControlAction.AudioDelay(offsetUs) else ControlAction.SubtitleDelay(offsetUs)
            firstMark = null
            dispatch(PlayerIntent.Control(action))
        }
    }
    Surface(modifier, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(R.string.calibration_delay, stringResource(track.label), delay / MICROS_PER_MILLISECOND))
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
        AccessibleIconButton(R.drawable.ic_remove, R.string.decrease_delay) { set(valueUs - DELAY_STEP_US) }
        AccessibleIconButton(R.drawable.ic_add, R.string.increase_delay) { set(valueUs + DELAY_STEP_US) }
        val parsed = value.toLongOrNull()?.takeIf { it in -3_600_000L..3_600_000L }
        AccessibleIconButton(
            R.drawable.ic_check,
            R.string.apply_value,
            enabled = parsed != null,
        ) { parsed?.let { set(it * MICROS_PER_MILLISECOND) } }
        AccessibleIconButton(R.drawable.ic_restart, R.string.reset_value) { set(0) }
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
        ChoiceSetting(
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
            dismissIcon = R.drawable.ic_close,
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
        AccessibleIconButton(R.drawable.ic_save, R.string.save_preset, enabled = name.isNotBlank()) {
            send(ControlAction.SavePreset(name, curve))
            name = ""
        }
        val selectedPreset = control.selectedPreset
        if (selectedPreset != null && !selectedPreset.builtIn) {
            AccessibleIconButton(R.drawable.ic_delete, R.string.delete_preset) { send(ControlAction.DeletePreset(selectedPreset.name)) }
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
    AccessibleIconButton(R.drawable.ic_playlist_add, R.string.create_and_add, enabled = name.isNotBlank()) {
        send(ControlAction.NewPlaylist(name))
        name = ""
    }
    control.playlists.forEach { list ->
        val selectedList = list.playlistId == control.queueId
        Text(list.name, color = if (selectedList) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            AccessibleIconButton(
                R.drawable.ic_playlist,
                playlistActionLabel(R.string.open_playlist, list.name),
                { send(ControlAction.Queue(list.playlistId)) },
                stateLabel = if (selectedList) stringResource(R.string.current_playlist) else null,
            )
            AccessibleIconButton(
                R.drawable.ic_add,
                playlistActionLabel(R.string.add_current, list.name),
                { send(ControlAction.AddToPlaylist(list.playlistId)) },
            )
            AccessibleIconButton(
                R.drawable.ic_edit,
                playlistActionLabel(R.string.rename_playlist, list.name),
                {
                    renamingId = list.playlistId
                    renamingText = list.name
                },
            )
            AccessibleIconButton(
                R.drawable.ic_delete,
                playlistActionLabel(R.string.delete_playlist, list.name),
                { deletingId = list.playlistId },
            )
        }
    }
    if (control.queueId != null) PlaylistQueue(control, send)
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
                AccessibleIconButton(R.drawable.ic_check, R.string.save, enabled = valid) {
                    send(ControlAction.RenamePlaylist(id, renamingText))
                    renamingId = null
                }
            },
            dismissButton = { AccessibleIconButton(R.drawable.ic_close, R.string.cancel) { renamingId = null } },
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
                AccessibleIconButton(R.drawable.ic_delete, R.string.delete_playlist) {
                    send(ControlAction.DeletePlaylist(id))
                    deletingId = null
                }
            },
            dismissButton = { AccessibleIconButton(R.drawable.ic_close, R.string.cancel) { deletingId = null } },
        )
    }
}

@Composable
private fun PlaylistQueue(control: ControlState, send: (ControlAction) -> Unit) {
    val selected = control.playlists.find { it.playlistId == control.queueId }
    selected?.let { Text(it.name, style = MaterialTheme.typography.titleMedium) }
    val playingLabel = stringResource(R.string.current_playing)
    control.queue.forEachIndexed { index, item ->
        val isCurrent = item.itemId == control.itemId
        val title = item.source.displayName
        Text(
            if (isCurrent) "$title · $playingLabel" else title,
            color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            AccessibleIconButton(
                R.drawable.ic_play,
                playlistActionLabel(R.string.play_video, title),
                { send(ControlAction.PlayItem(item)) },
                stateLabel = playingLabel.takeIf { isCurrent },
            )
            AccessibleIconButton(
                R.drawable.ic_arrow_upward,
                playlistActionLabel(R.string.move_up, title),
                { send(ControlAction.MovePlaylistItem(item.playlistId, item.itemId, index - 1)) },
                enabled = index > 0,
            )
            AccessibleIconButton(
                R.drawable.ic_arrow_downward,
                playlistActionLabel(R.string.move_down, title),
                { send(ControlAction.MovePlaylistItem(item.playlistId, item.itemId, index + 1)) },
                enabled = index < control.queue.lastIndex,
            )
            AccessibleIconButton(
                R.drawable.ic_remove,
                playlistActionLabel(R.string.remove_playlist_item, title),
                { send(ControlAction.RemovePlaylistItem(item.itemId)) },
            )
        }
    }
}

@Composable
private fun playlistActionLabel(
    @StringRes action: Int,
    target: String,
): String = stringResource(R.string.player_action_target, stringResource(action), target)

/**
 * 将输入的秒、分秒或时分秒转换为媒体定位时间。
 *
 * @param raw 用户输入的非负时间文本，可用冒号分隔。
 * @return 对应的毫秒数，字段数量、字符或数值范围无效时为空。
 */
internal fun parsePlaybackTime(raw: String): Long? {
    val parts = raw.trim().split(':')
    if (parts.size !in 1..MAX_SPLIT_TIME_PARTS || parts.any { it.isEmpty() || !it.all(Char::isDigit) }) return null
    var seconds = 0L
    for ((index, part) in parts.withIndex()) {
        val n = part.toLongOrNull() ?: return null
        if ((index > 0 && n >= SECONDS_PER_MINUTE) || n > MAX_TIME_COMPONENT) return null
        seconds = seconds * SECONDS_PER_MINUTE + n
    }
    return seconds * MILLIS_PER_SECOND
}

/**
 * 返回视频画面比例或缩放模式对应的界面展示名称资源。
 *
 * @param mode 视频画面缩放模式。
 * @return 字符串资源标识。
 */
internal fun scaleLabel(mode: VideoScaleMode): Int =
    when (mode) {
        VideoScaleMode.BEST_FIT -> R.string.scale_best
        VideoScaleMode.FIT_SCREEN -> R.string.scale_fit
        VideoScaleMode.FILL_CROP -> R.string.scale_fill
        VideoScaleMode.ORIGINAL_CENTER -> R.string.scale_original
        VideoScaleMode.RATIO_16_9 -> R.string.scale_16_9
        VideoScaleMode.RATIO_4_3 -> R.string.scale_4_3
    }

/**
 * 格式化「解码模式（当前视频）」实时副标题所需的本地化标签集合。
 *
 * @property hardwarePrefer 硬件优先模式文案。
 * @property softwareOnly 软件解码模式文案。
 * @property videoPrefix 视频解码器段前缀。
 * @property audioPrefix 音频解码器段前缀。
 * @property videoHardware 真实硬件视频解码器分类名。
 * @property videoSoftware 非 FFmpeg 软件视频解码器分类名。
 * @property audioSystem 系统音频解码器分类名。
 * @property ffmpeg FFmpeg 软解器统一前缀。
 * @property plugin 第三方插件解码器统一前缀。
 * @property preparing 等待首块输出时的准备中文案。
 */
internal data class DecodeModeSummaryLabels(
    val hardwarePrefer: String = "硬件优先",
    val softwareOnly: String = "软件解码",
    val videoPrefix: String = "视频",
    val audioPrefix: String = "音频",
    val videoHardware: String = "硬件",
    val videoSoftware: String = "软件",
    val audioSystem: String = "系统",
    val ffmpeg: String = "FFmpeg",
    val plugin: String = "插件",
    val preparing: String = "准备中",
)

/**
 * 将当前会话的 [ActiveDecoderInfo] 格式化为「更多操作」一级面板中的实时副标题。
 *
 * 展示当前选定模式与实际工作的音视频解码器简称；解码器未就绪或不存在对应轨道时优雅省略该段，
 * 避免出现空括号或多余分隔符。
 *
 * @param info 引擎实时上报的解码器与渲染管线状态。
 * @param labels 用于拼装各段文字的本地化标签集合。
 * @return 可直接展示于列表项 `supportingContent` 的实时状态摘要。
 */
internal fun formatSessionDecodeModeSummary(
    info: ActiveDecoderInfo,
    labels: DecodeModeSummaryLabels = DecodeModeSummaryLabels(),
): String {
    val modeLabel =
        when (info.effectiveMode) {
            VideoDecodeMode.HARDWARE_PREFER -> labels.hardwarePrefer
            VideoDecodeMode.SOFTWARE_ONLY -> labels.softwareOnly
        }
    val parts = mutableListOf(modeLabel)
    formatVideoDecoderShortLabel(info, labels)?.let { videoLabel ->
        parts += "${labels.videoPrefix}：$videoLabel"
    }
    formatAudioDecoderShortLabel(info, labels)?.let { audioLabel ->
        parts += "${labels.audioPrefix}：$audioLabel"
    }
    return parts.joinToString(" · ")
}

private fun formatVideoDecoderShortLabel(
    info: ActiveDecoderInfo,
    labels: DecodeModeSummaryLabels,
): String? {
    val rawName = info.videoDecoderName?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val base =
        when {
            info.videoIsPlugin || HybridDecodePolicy.isPluginDecoderName(rawName) -> {
                val inner = rawName.removePrefix("Plugin").trim().removePrefix("(").removeSuffix(")").trim()
                if (inner.isNotEmpty()) "${labels.plugin} ($inner)" else labels.plugin
            }

            info.videoIsHardware -> "${labels.videoHardware} ($rawName)"
            HybridDecodePolicy.isFfmpegDecoderName(rawName) -> normalizeFfmpegDecoderLabel(rawName, labels.ffmpeg)
            else -> "${labels.videoSoftware} ($rawName)"
        }
    return if (info.videoPreparing) "$base · ${labels.preparing}" else base
}

private fun formatAudioDecoderShortLabel(
    info: ActiveDecoderInfo,
    labels: DecodeModeSummaryLabels,
): String? {
    val rawName = info.audioDecoderName?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val base =
        when {
            info.audioIsPlugin || HybridDecodePolicy.isPluginDecoderName(rawName) -> {
                val inner = rawName.removePrefix("Plugin").trim().removePrefix("(").removeSuffix(")").trim()
                if (inner.isNotEmpty()) "${labels.plugin} ($inner)" else labels.plugin
            }

            info.audioIsFfmpeg || HybridDecodePolicy.isFfmpegDecoderName(rawName) ->
                normalizeFfmpegDecoderLabel(rawName, labels.ffmpeg)

            else -> "${labels.audioSystem} ($rawName)"
        }
    return if (info.audioPreparing) "$base · ${labels.preparing}" else base
}

private fun normalizeFfmpegDecoderLabel(
    rawName: String,
    ffmpegLabel: String,
): String {
    val openIndex = rawName.indexOf('(')
    val closeIndex = rawName.lastIndexOf(')')
    val hasParentheses = openIndex in 0..<closeIndex
    return when {
        rawName.startsWith("FFmpeg", ignoreCase = true) && hasParentheses -> {
            val codec = rawName.substring(openIndex + 1, closeIndex).trim()
            if (codec.isNotEmpty()) "$ffmpegLabel ($codec)" else ffmpegLabel
        }

        rawName.startsWith("FFmpeg", ignoreCase = true) ||
            rawName.startsWith("JustPlayerFfmpeg", ignoreCase = true) -> ffmpegLabel

        else -> "$ffmpegLabel ($rawName)"
    }
}
