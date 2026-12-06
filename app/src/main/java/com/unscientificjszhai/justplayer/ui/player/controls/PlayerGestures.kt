package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.player.engine.UNITY_VOLUME_PERCENT
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val SEEK_BACK_TAP_LIMIT = 0.3f
private const val SEEK_FORWARD_TAP_LIMIT = 0.7f
private const val DEFAULT_SCREEN_BRIGHTNESS = 0.5f
private const val MIN_SCREEN_BRIGHTNESS = 0.01f
private const val MAX_SCRUB_RANGE_MS = 120_000L

/**
 * 记录一次双击快进或快退波纹动画的触发位置、方向和累计秒数。
 *
 * @property id 单调递增的触发序号，用于在连击时重置动画。
 * @property isForward 为真表示右侧快进，为假表示左侧快退。
 * @property origin 双击触点在手势容器内的坐标，单位为像素。
 * @property seconds 本次累计显示的跳转秒数。
 */
private data class DoubleTapSeekRipple(
    val id: Long,
    val isForward: Boolean,
    val origin: Offset,
    val seconds: Int,
)

/**
 * 将单击、双击与不同方向的拖动转换为控制层、播放、定位、亮度或音量操作，并在双击快进快退时播放对应侧波纹动画。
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
    var ripple by remember { mutableStateOf<DoubleTapSeekRipple?>(null) }
    var rippleSeq by remember { mutableLongStateOf(0L) }
    LaunchedEffect(control.locked, preferences.doubleTapGestureEnabled, seekable) {
        if (control.locked || !preferences.doubleTapGestureEnabled || !seekable) {
            ripple = null
        }
    }
    val toggle = { dispatch(PlayerIntent.Control(ControlAction.ToggleVisible)) }
    val reveal = Modifier.revealPlayerControls(control.visible, control.locked, toggle)
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .testTag("player-gestures")
                .then(reveal)
                .pointerInput(control.locked, preferences.doubleTapGestureEnabled, seekable) {
                    val doubleTapSlopPx = 100.dp.toPx()
                    awaitEachGesture {
                        awaitFirstDown()
                        val firstUp = waitForUpOrCancellation() ?: return@awaitEachGesture
                        firstUp.consume()

                        val canDoubleTap = !control.locked && preferences.doubleTapGestureEnabled
                        if (!canDoubleTap) {
                            dispatch(PlayerIntent.Control(ControlAction.ToggleVisible))
                            return@awaitEachGesture
                        }

                        val initialVisible = current.visible
                        val suppressImmediateToggle = ripple != null
                        if (!suppressImmediateToggle) {
                            dispatch(PlayerIntent.Control(ControlAction.ToggleVisible))
                        }

                        val secondDown = awaitSecondTapDown(firstUp.uptimeMillis)

                        if (secondDown == null) {
                            if (suppressImmediateToggle) {
                                dispatch(PlayerIntent.Control(ControlAction.ToggleVisible))
                            }
                            return@awaitEachGesture
                        }

                        if ((secondDown.position - firstUp.position).getDistance() > doubleTapSlopPx) {
                            val distantUp = waitForUpOrCancellation() ?: return@awaitEachGesture
                            distantUp.consume()
                            dispatch(PlayerIntent.Control(ControlAction.ToggleVisible))
                            return@awaitEachGesture
                        }

                        val secondUp = waitForUpOrCancellation() ?: return@awaitEachGesture
                        secondUp.consume()

                        if (!suppressImmediateToggle) {
                            dispatch(PlayerIntent.Control(ControlAction.SetVisible(initialVisible)))
                        }
                        val fraction = secondUp.position.x / size.width.coerceAtLeast(1)
                        val forward = seekDirection(fraction, seekable)
                        if (forward != null) {
                            val delta = if (forward) QUICK_SEEK_STEP_MS else -QUICK_SEEK_STEP_MS
                            dispatch(PlayerIntent.Seek(currentPosition + delta))
                            val previousSeconds = ripple?.takeIf { it.isForward == forward }?.seconds ?: 0
                            val stepSeconds = (QUICK_SEEK_STEP_MS / MILLIS_PER_SECOND).toInt()
                            ripple = DoubleTapSeekRipple(++rippleSeq, forward, secondUp.position, previousSeconds + stepSeconds)
                        } else if (fraction in SEEK_BACK_TAP_LIMIT..SEEK_FORWARD_TAP_LIMIT) {
                            dispatch(PlayerIntent.TogglePlay)
                        }
                    }
                }.observePlaybackDrag(
                    locked = control.locked,
                    preferences = preferences,
                    seekable = seekable,
                    playback = { DragStart(current, currentPosition) },
                    targetForDrag = { origin, dx, width -> scrubTargetMs(origin, dx, width, duration) },
                    dispatch = { dispatch(it) },
                ),
        )
        ripple?.let { active ->
            DoubleTapSeekRippleOverlay(active) {
                if (ripple?.id == active.id) ripple = null
            }
        }
    }
}

private suspend fun AwaitPointerEventScope.awaitSecondTapDown(firstUpTimeMs: Long): PointerInputChange? =
    withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) {
        val minUptime = firstUpTimeMs + viewConfiguration.doubleTapMinTimeMillis
        var candidate: PointerInputChange
        do {
            candidate = awaitFirstDown()
        } while (candidate.uptimeMillis < minUptime)
        candidate
    }

private fun resolveDragAxis(distance: Offset, touchSlop: Float): Boolean? {
    val horizontal = abs(distance.x)
    val vertical = abs(distance.y)
    return (horizontal >= vertical).takeIf { horizontal > touchSlop || vertical > touchSlop }
}

private fun seekRipplePath(forward: Boolean, width: Float, height: Float): Path {
    val arcDepth = width * 0.28f
    val arcControlOffset = arcDepth * 0.5f
    return Path().apply {
            if (forward) {
                moveTo(width, 0f)
                lineTo(arcDepth, 0f)
                quadraticTo(-arcControlOffset, height / 2f, arcDepth, height)
                lineTo(width, height)
                close()
            } else {
                moveTo(0f, 0f)
                lineTo(width - arcDepth, 0f)
                quadraticTo(width + arcControlOffset, height / 2f, width - arcDepth, height)
                lineTo(0f, height)
                close()
            }
        }
}

private const val MILLIS_PER_SECOND = 1_000L

private fun seekDirection(fraction: Float, seekable: Boolean): Boolean? =
    when {
        !seekable -> null
        fraction < SEEK_BACK_TAP_LIMIT -> false
        fraction > SEEK_FORWARD_TAP_LIMIT -> true
        else -> null
    }

@Composable
private fun Modifier.revealPlayerControls(visible: Boolean, locked: Boolean, toggle: () -> Unit): Modifier {
    if (visible) return this
    val label = stringResource(if (locked) R.string.show_unlock else R.string.show_controls)
    return semantics {
        contentDescription = label
        role = Role.Button
        onClick {
            toggle()
            true
        }
    }.onKeyEvent { event ->
        when (event.key) {
            Key.Enter, Key.NumPadEnter, Key.DirectionCenter, Key.Spacebar -> {
                if (event.type == KeyEventType.KeyUp) toggle()
                true
            }

            else -> {
                false
            }
        }
    }.focusable()
}

/**
 * 保存一次拖动开始时的播放状态。
 *
 * @property controls 用于计算亮度和音量变化的初始控制状态。
 * @property positionMs 拖动开始时的媒体位置，单位毫秒。
 */
private data class DragStart(val controls: ControlState, val positionMs: Long)

private fun Modifier.observePlaybackDrag(
    locked: Boolean,
    preferences: ControlSettings,
    seekable: Boolean,
    playback: () -> DragStart,
    targetForDrag: (Long, Float, Int) -> Long,
    dispatch: (PlayerIntent) -> Unit,
): Modifier = pointerInput(locked, preferences, seekable) {
    var start = Offset.Zero
    var distance = Offset.Zero
    var axis: Boolean? = null
    var initial = playback()
    var brightness = 0.5f
    val canScrub = seekable && preferences.seekDragGestureEnabled
    fun adjustsBrightness(): Boolean = start.x < size.width / 2 && preferences.brightnessGestureEnabled
    fun adjustsVolume(): Boolean = start.x >= size.width / 2 && preferences.volumeGestureEnabled
    detectDragGestures(
        onDragStart = { point ->
            start = point
            distance = Offset.Zero
            axis = null
            initial = playback()
        },
        onDragEnd = {
            if (locked) return@detectDragGestures
            if (axis == true && canScrub) {
                val target = targetForDrag(initial.positionMs, distance.x, size.width)
                dispatch(PlayerIntent.Seek(target))
                dispatch(PlayerIntent.Control(ControlAction.ScrubPreview(null)))
            } else if (axis == false && adjustsBrightness()) {
                dispatch(PlayerIntent.Control(ControlAction.Brightness(brightness, true)))
            }
        },
        onDragCancel = {
            if (axis == true) dispatch(PlayerIntent.Control(ControlAction.ScrubPreview(null)))
        },
    ) { change, delta ->
        change.consume()
        if (locked) return@detectDragGestures
        distance += delta
        if (axis == null) axis = resolveDragAxis(distance, viewConfiguration.touchSlop)
        if (axis == true && canScrub) {
            val target = targetForDrag(initial.positionMs, distance.x, size.width)
            dispatch(PlayerIntent.Control(ControlAction.ScrubPreview(target, target - initial.positionMs)))
        } else if (axis == false) {
            val fraction = -distance.y / size.height.coerceAtLeast(1)
            if (adjustsBrightness()) {
                brightness = ((initial.controls.brightness ?: DEFAULT_SCREEN_BRIGHTNESS) + fraction).coerceIn(MIN_SCREEN_BRIGHTNESS, 1f)
                dispatch(PlayerIntent.Control(ControlAction.Brightness(brightness, false)))
            } else if (adjustsVolume()) {
                dispatch(
                    PlayerIntent.Control(
                        ControlAction.Volume(initial.controls.volume + (fraction * UNITY_VOLUME_PERCENT).roundToInt()),
                    ),
                )
            }
        }
    }
}

@Composable
private fun DoubleTapSeekRippleOverlay(
    ripple: DoubleTapSeekRipple,
    onFinished: () -> Unit,
) {
    val progress = remember { Animatable(0f) }
    val finishedCallback by rememberUpdatedState(onFinished)
    LaunchedEffect(ripple.id) {
        progress.snapTo(0f)
        progress.animateTo(1f, tween(durationMillis = 550, easing = FastOutSlowInEasing))
        finishedCallback()
    }
    val t = progress.value
    val overlayAlpha =
        when {
            t < 0.15f -> t / 0.15f
            t > 0.7f -> ((1f - t) / 0.3f).coerceIn(0f, 1f)
            else -> 1f
        }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val zoneWidthPx = minOf(widthPx * 0.44f, heightPx * 0.65f).coerceAtLeast(1f)
        val zoneWidthDp = with(density) { zoneWidthPx.toDp() }
        val alignment = if (ripple.isForward) Alignment.CenterEnd else Alignment.CenterStart
        Box(
            modifier =
                Modifier
                    .align(alignment)
                    .width(zoneWidthDp)
                    .fillMaxHeight()
                    .testTag(if (ripple.isForward) "double-tap-seek-ripple-right" else "double-tap-seek-ripple-left"),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val clipPath = seekRipplePath(ripple.isForward, size.width, size.height)
                clipPath(clipPath) {
                    drawRect(Color.White.copy(alpha = 0.14f * overlayAlpha))
                    val localOrigin =
                        if (ripple.isForward) {
                            Offset(ripple.origin.x - (widthPx - size.width), ripple.origin.y)
                        } else {
                            ripple.origin
                        }
                    val maxRadius = hypot(size.width, size.height) * 1.1f
                    val startRadius = 16.dp.toPx()
                    val mainRadius = startRadius + (maxRadius - startRadius) * t
                    drawCircle(
                        color = Color.White.copy(alpha = 0.24f * (1f - t)),
                        radius = mainRadius,
                        center = localOrigin,
                    )
                    val ringT = ((t - 0.12f) / 0.88f).coerceIn(0f, 1f)
                    if (ringT > 0f) {
                        val ringRadius = startRadius + (maxRadius - startRadius) * ringT
                        drawCircle(
                            color = Color.White.copy(alpha = 0.32f * (1f - ringT)),
                            radius = ringRadius,
                            center = localOrigin,
                            style = Stroke(width = 2.dp.toPx()),
                        )
                    }
                }
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.graphicsLayer { alpha = overlayAlpha },
            ) {
                Icon(
                    painter = painterResource(if (ripple.isForward) R.drawable.ic_forward_10 else R.drawable.ic_replay_10),
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(36.dp),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text =
                        stringResource(
                            if (ripple.isForward) R.string.double_tap_forward_seconds else R.string.double_tap_rewind_seconds,
                            ripple.seconds,
                        ),
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }
    }
}

/**
 * 根据水平拖动像素距离与视图宽度计算目标预览播放位置。
 *
 * @param originMs 拖动起点播放位置，单位为毫秒。
 * @param distanceX 相对于起点累计的横向位移，单位为像素。
 * @param widthPx 手势容器宽度，单位为像素。
 * @param durationMs 媒体总时长，单位为毫秒。
 * @return 裁剪到有效时长区间内的目标播放时间，单位为毫秒。
 */
internal fun scrubTargetMs(
    originMs: Long,
    distanceX: Float,
    widthPx: Int,
    durationMs: Long,
): Long =
    (originMs + distanceX / widthPx.coerceAtLeast(1) * durationMs.coerceAtMost(MAX_SCRUB_RANGE_MS)).toLong().coerceIn(
        0,
        durationMs.coerceAtLeast(0),
    )
