package com.unscientificjszhai.justplayer.ui.player.controls

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.player.playbackTime
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

private val PlaybackSpeedPresets = listOf(.25f, .5f, .75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f, 4f)
private val PlaybackSpeedRange = PlaybackSpeedPresets.first()..PlaybackSpeedPresets.last()

/** 睡眠倒计时使用的单调时钟，与控制层的定时截止时间采用相同的毫秒时间基准。 */
internal val LocalSleepTimerClock = compositionLocalOf<() -> Long> { SystemClock::elapsedRealtime }

private val SleepMinutes = listOf(0, 5, 15, 30, 60, 120, 240)
private val MarkedLoopPointColor = Color(0xFFB9DEFF)
private const val SPEED_DRAG_STEP = .05f
private const val SPEED_PRECISION = 100
private const val MILLIS_PER_SECOND = 1_000L
private const val SPEED_SAMPLE_TEMPLATE_VALUE = 8.88f

/**
 * 连接快捷栏与播放浮层的面板及调速状态。
 * @property abVisible 当前是否展开 A–B 面板。
 * @property toggleFrame 切换到逐帧操作或关闭逐帧模式。
 * @property toggleAb 展开或收起 A–B 面板。
 * @property speedPreview 更新屏幕中央的目标倍率。
 * @property send 发送调节指令。
 */
internal data class PlaybackQuickActions(
    val abVisible: Boolean,
    val toggleFrame: () -> Unit,
    val toggleAb: () -> Unit,
    val speedPreview: (Float?) -> Unit,
    val send: (ControlAction) -> Unit,
)

/**
 * 显示逐帧、A–B 循环、睡眠定时和速度的快捷操作。
 *
 * @param playback 当前媒体的播放状态和可定位能力。
 * @param control 当前已生效的循环、定时和速度设置。
 * @param actions 连接面板、倍率提示及指令处理。
 */
@Composable
internal fun PlaybackQuickControls(
    playback: PlaybackSessionState,
    control: ControlState,
    actions: PlaybackQuickActions,
) {
    val ready = playback.status in setOf(PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING, PlaybackStatus.PAUSED)
    val frameVisible = control.frameStepEnabled && !actions.abVisible
    val frameLabel = when {
        !playback.seekable && ready -> R.string.frame_not_seekable
        frameVisible -> R.string.setting_enabled
        else -> R.string.setting_disabled
    }
    Row(
        Modifier.fillMaxWidth().testTag("player-top-action-strip").horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AccessibleIconButton(
            R.drawable.ic_frame_inspect,
            R.string.frame_step_mode,
            enabled = (playback.seekable && ready) || control.frameStepEnabled,
            stateLabel = stringResource(frameLabel),
            colors = quickIconColors(frameVisible),
            onClick = actions.toggleFrame,
        )
        val loopActive = control.a != null && control.b != null && !control.stopAfterCurrent
        AccessibleIconButton(
            R.drawable.ic_ab_loop,
            R.string.ab_loop,
            enabled = playback.seekable && ready,
            stateLabel = stringResource(if (loopActive) R.string.setting_enabled else R.string.setting_disabled),
            colors = quickIconColors(actions.abVisible || loopActive),
            onClick = actions.toggleAb,
        )
        SleepButton(control) { actions.send(ControlAction.Sleep(it)) }
        SpeedButton(control.speed, ready, actions.speedPreview, actions.send)
    }
}

/**
 * 在进度条左上角紧凑显示两个可独立设置或清除的端点。
 *
 * @param control 已记录的区间。
 * @param modifier 在底栏中的对齐方式。
 * @param send 发送端点操作。
 */
@Composable
internal fun AbLoopPanel(control: ControlState, modifier: Modifier = Modifier, send: (ControlAction) -> Unit) {
    val timeStyle = LocalTextStyle.current.copy(fontFeatureSettings = "tnum")
    Surface(
        modifier = modifier.testTag("player-ab-loop-panel"),
        shape = MaterialTheme.shapes.medium,
        color = Color.Black.copy(alpha = .64f),
    ) {
        FlowRow(Modifier.padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            LoopPoint.entries.forEach { point ->
                val time = if (point == LoopPoint.A) control.a else control.b
                val value = time?.let { "${playbackTime(it)}.${(it % MILLIS_PER_SECOND).toString().padStart(3, '0')}" }
                val clearDescription = value?.let { stringResource(R.string.ab_clear_point, point.name, it) }
                TextButton(
                    onClick = { send(ControlAction.LoopMarker(point)) },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    modifier =
                        if (clearDescription != null) {
                            Modifier.semantics { contentDescription = clearDescription }
                        } else {
                            Modifier
                        },
                ) {
                    Text(
                        text = value ?: stringResource(R.string.ab_set_point, point.name),
                        color = if (value == null) Color.White else MarkedLoopPointColor,
                        style = if (value == null) LocalTextStyle.current else timeStyle,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun quickIconColors(selected: Boolean) =
    IconButtonDefaults.iconButtonColors(
        containerColor = if (selected) Color.White.copy(alpha = 0.24f) else Color.Transparent,
        contentColor = Color.White,
        disabledContentColor = Color.White.copy(alpha = 0.38f),
    )

@Composable
private fun SleepButton(control: ControlState, select: (Int) -> Unit) {
    val until = control.sleepUntil
    val minutes = control.sleepMinutes
    val next = SleepMinutes.getOrElse(SleepMinutes.indexOf(minutes) + 1) { 0 }
    val elapsedRealtime = LocalSleepTimerClock.current
    val now by produceState(elapsedRealtime(), until, elapsedRealtime) {
        value = elapsedRealtime()
        while (until != null && value < until) {
            delay(250.milliseconds)
            value = elapsedRealtime()
        }
    }
    val state = until?.let { playbackTime((it - now + 999).coerceAtLeast(0L)) } ?: stringResource(R.string.sleep_timer_off)
    val label = stringResource(R.string.sleep_timer)
    TextButton(
        onClick = { select(next) },
        modifier = Modifier.testTag("player-sleep-timer").semantics {
            contentDescription = label
            stateDescription = state
        },
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painterResource(if (until == null) R.drawable.ic_alarm_off else R.drawable.ic_access_time),
                contentDescription = null,
                tint = Color.White,
            )
            if (until != null) {
                Text(state, modifier = Modifier.clearAndSetSemantics {}, color = Color.White, maxLines = 1)
            }
        }
    }
}

@Composable
private fun SpeedButton(speed: Float, enabled: Boolean, preview: (Float?) -> Unit, send: (ControlAction) -> Unit) {
    val density = LocalDensity.current
    val pixelsPerStep = with(density) { 4.dp.toPx() }
    val textMeasurer = rememberTextMeasurer()
    val tabularStyle = LocalTextStyle.current.copy(fontFeatureSettings = "tnum")
    val sampleRateLabel = stringResource(R.string.speed_multiplier, SPEED_SAMPLE_TEMPLATE_VALUE)
    val fixedLabelWidth =
        remember(sampleRateLabel, tabularStyle, density) {
            val widthPx = textMeasurer.measure(text = sampleRateLabel, style = tabularStyle).size.width
            with(density) { widthPx.toDp() + 2.dp }
        }
    var target by remember { mutableStateOf<Float?>(null) }
    var adjusting by remember { mutableStateOf(false) }
    var suppressNextClick by remember { mutableStateOf(false) }
    val current by rememberUpdatedState(speed)
    val showPreview by rememberUpdatedState(preview)
    val dispatch by rememberUpdatedState(send)
    DisposableEffect(Unit) {
        onDispose { showPreview(null) }
    }
    val label = stringResource(R.string.speed)
    val displayedSpeed = target ?: speed
    val rateLabel = stringResource(R.string.speed_multiplier, displayedSpeed)
    TextButton(
        onClick = {
            if (suppressNextClick) {
                suppressNextClick = false
                return@TextButton
            }
            send(ControlAction.Speed(PlaybackSpeedPresets.firstOrNull { it > speed } ?: PlaybackSpeedPresets.first()))
        },
        enabled = enabled,
        modifier =
            Modifier
                .testTag("player-speed")
                .semantics {
                    contentDescription = label
                    stateDescription = rateLabel
                    if (enabled) {
                        progressBarRangeInfo = ProgressBarRangeInfo(speed, PlaybackSpeedRange)
                        setProgress { rate ->
                            send(ControlAction.Speed(roundPlaybackSpeed(rate)))
                            true
                        }
                    }
                }.observeSpeedAdjustment(
                    enabled = enabled,
                    pixelsPerStep = pixelsPerStep,
                    currentSpeed = { current },
                    onStart = { baseline ->
                        adjusting = true
                        suppressNextClick = true
                        target = baseline
                        showPreview(baseline)
                    },
                    onUpdate = { rate ->
                        target = rate
                        showPreview(rate)
                        dispatch(ControlAction.Speed(rate, persist = false))
                    },
                    onFinish = { baseline, finalRate, cancelled ->
                        if (cancelled) {
                            if (finalRate != baseline) dispatch(ControlAction.Speed(baseline, persist = false))
                        } else if (finalRate != baseline) {
                            dispatch(ControlAction.Speed(finalRate))
                        }
                        adjusting = false
                        target = null
                        showPreview(null)
                    },
                ),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            val tint = if (enabled) Color.White else Color.White.copy(alpha = .38f)
            Icon(painterResource(R.drawable.ic_speed), contentDescription = null, tint = tint)
            if (adjusting || displayedSpeed != 1f) {
                Text(
                    text = rateLabel,
                    modifier = Modifier.width(fixedLabelWidth).testTag("player-speed-label").clearAndSetSemantics {},
                    color = tint,
                    maxLines = 1,
                    softWrap = false,
                    textAlign = TextAlign.Center,
                    style = tabularStyle,
                )
            }
        }
    }
}

private fun Modifier.observeSpeedAdjustment(
    enabled: Boolean,
    pixelsPerStep: Float,
    currentSpeed: () -> Float,
    onStart: (Float) -> Unit,
    onUpdate: (Float) -> Unit,
    onFinish: (Float, Float, Boolean) -> Unit,
): Modifier =
    pointerInput(enabled, pixelsPerStep) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val baseline = currentSpeed()
            var dragPixels = 0f
            var active = false
            var latestRate = baseline
            var cancelled = false
            var lastUptimeMs = down.uptimeMillis
            val longPressDeadline = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
            try {
                while (true) {
                    val remainingMs = longPressDeadline - lastUptimeMs
                    val event =
                        if (!active) {
                            if (remainingMs <= 0L) null else withTimeoutOrNull(remainingMs) { awaitPointerEvent() }
                        } else {
                            awaitPointerEvent()
                        }
                    if (event == null) {
                        active = true
                        onStart(baseline)
                        continue
                    }
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (change == null || !change.pressed) {
                        if (active) change?.consume()
                        break
                    }
                    lastUptimeMs = change.uptimeMillis
                    dragPixels += change.positionChange().x
                    if (!active && abs(dragPixels) > viewConfiguration.touchSlop) {
                        active = true
                        onStart(baseline)
                    }
                    if (active) {
                        change.consume()
                        val rate = roundPlaybackSpeed(baseline + (dragPixels / pixelsPerStep).roundToInt() * SPEED_DRAG_STEP)
                        if (rate != latestRate) {
                            latestRate = rate
                            onUpdate(rate)
                        }
                    }
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw error
            } finally {
                if (active) onFinish(baseline, latestRate, cancelled)
            }
        }
    }

private fun roundPlaybackSpeed(rate: Float): Float =
    (rate.coerceIn(PlaybackSpeedRange) * SPEED_PRECISION).roundToInt() / SPEED_PRECISION.toFloat()
