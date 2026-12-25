package com.unscientificjszhai.justplayer.ui.player.controls

import android.media.AudioManager
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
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
private const val MIN_PINCH_ZOOM = 0.25f
private const val MAX_PINCH_ZOOM = 4.0f
private const val PINCH_ZOOM_SLOP = 0.02f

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
 * @param playing 当前视频是否正在播放，可在播放期间进入临时两倍速。
 */
@Composable
fun PlayerGestures(
    preferences: ControlSettings,
    control: ControlState,
    positionMs: Long,
    durationMs: Long,
    seekable: Boolean,
    send: (PlayerIntent) -> Unit,
    playing: Boolean = false,
) {
    val dispatch by rememberUpdatedState(send)
    val current by rememberUpdatedState(control)
    val currentPosition by rememberUpdatedState(positionMs)
    val duration by rememberUpdatedState(durationMs)
    val isPlaying by rememberUpdatedState(playing)
    val context = LocalContext.current
    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    var holding by remember { mutableStateOf(false) }
    var pinching by remember { mutableStateOf(false) }
    var ripple by remember { mutableStateOf<DoubleTapSeekRipple?>(null) }
    var rippleSeq by remember { mutableLongStateOf(0L) }
    if (holding && control.isHoldDoubleSpeedActive) VirtualKeyHapticEffect()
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
                .observePinchZoom(
                    enabled = preferences.pinchToZoomEnabled && !control.locked,
                    currentZoom = { current.zoom },
                    onPinchingChanged = { active ->
                        pinching = active
                        if (active && holding) {
                            holding = false
                            dispatch(PlayerIntent.Control(ControlAction.HoldDoubleSpeed(false)))
                        }
                    },
                    dispatch = { dispatch(it) },
                ).pointerInput(control.locked, preferences, seekable) {
                    detectPlaybackTaps(
                        rules =
                            PlaybackTapRules(
                                locked = control.locked,
                                tapPlayback = preferences.tapPlaybackEnabled,
                                holdForDoubleSpeed = preferences.holdForDoubleSpeed,
                                seekEnabled = seekable && preferences.doubleTapGestureEnabled,
                            ),
                        read = { PlaybackTapState(isPlaying, pinching) },
                        dispatch = { dispatch(it) },
                        hold = { active ->
                            holding = active
                            dispatch(PlayerIntent.Control(ControlAction.HoldDoubleSpeed(active)))
                        },
                        onSeekDoubleTap = { position, forward ->
                            val delta = if (forward) QUICK_SEEK_STEP_MS else -QUICK_SEEK_STEP_MS
                            dispatch(PlayerIntent.Seek(currentPosition + delta))
                            val previousSeconds = ripple?.takeIf { it.isForward == forward }?.seconds ?: 0
                            val stepSeconds = (QUICK_SEEK_STEP_MS / MILLIS_PER_SECOND).toInt()
                            ripple = DoubleTapSeekRipple(++rippleSeq, forward, position, previousSeconds + stepSeconds)
                        },
                    )
                }.observePlaybackDrag(
                    locked = control.locked,
                    seekable = seekable,
                    holding = { holding || pinching },
                    playback = { DragStart(current.brightness, systemMediaVolume(audio), currentPosition, isPlaying) },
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

/** 在长按操作生效和结束时各触发一次虚拟按键触感。 */
@Composable
internal fun VirtualKeyHapticEffect() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        onDispose { view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY_RELEASE) }
    }
}

/**
 * 点按判定期间需要读取的播放浮层状态。
 * @property playing 媒体是否正在播放。
 * @property pinching 当前是否正在执行双指缩放手势。
 */
private data class PlaybackTapState(
    val playing: Boolean,
    val pinching: Boolean,
)

/**
 * 点按识别在一次手势监听周期内保持不变的规则。
 * @property locked 控制层是否已锁定，锁定时单击只唤出解锁入口。
 * @property tapPlayback 单击是否切换播放状态；为假时单击切换控制层。
 * @property holdForDoubleSpeed 是否允许长按临时两倍速。
 * @property seekEnabled 左右两侧双击是否用于快进快退。
 */
private data class PlaybackTapRules(
    val locked: Boolean,
    val tapPlayback: Boolean,
    val holdForDoubleSpeed: Boolean,
    val seekEnabled: Boolean,
)

private fun Modifier.observePinchZoom(
    enabled: Boolean,
    currentZoom: () -> Float,
    onPinchingChanged: (Boolean) -> Unit,
    dispatch: (PlayerIntent) -> Unit,
): Modifier =
    pointerInput(enabled) {
        if (!enabled) {
            onPinchingChanged(false)
            return@pointerInput
        }
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var activeZoom = currentZoom()
            var zoomed = false
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val pressedCount = event.changes.count { it.pressed }
                    if (pressedCount == 0) break
                    if (pressedCount >= 2) {
                        val zoomDelta = event.calculateZoom()
                        if (zoomed || abs(zoomDelta - 1f) > PINCH_ZOOM_SLOP) {
                            if (!zoomed) {
                                zoomed = true
                                activeZoom = currentZoom()
                                onPinchingChanged(true)
                            }
                            activeZoom = (activeZoom * zoomDelta).coerceIn(MIN_PINCH_ZOOM, MAX_PINCH_ZOOM)
                            dispatch(PlayerIntent.Control(ControlAction.Zoom(activeZoom, pinching = true)))
                        }
                        event.changes.forEach { it.consume() }
                    } else if (zoomed) {
                        event.changes.forEach { it.consume() }
                    }
                }
            } finally {
                if (zoomed) {
                    onPinchingChanged(false)
                    dispatch(PlayerIntent.Control(ControlAction.Zoom(activeZoom, pinching = false)))
                }
            }
        }
    }

/**
 * 识别播放画面上的单击、双击与长按。
 *
 * 中央区域（或未启用双击跳转时的整个画面）的首击会立即执行单击动作，不再等待双击超时；
 * 若随后构成双击，首击效果保留，再叠加执行双击动作。左右两侧可双击跳转时，首击仍等待双击超时，
 * 确认不是双击后才回退为单击，避免快进快退时闪出控制层或误切播放状态。
 */
private suspend fun PointerInputScope.detectPlaybackTaps(
    rules: PlaybackTapRules,
    read: () -> PlaybackTapState,
    dispatch: (PlayerIntent) -> Unit,
    hold: (Boolean) -> Unit,
    onSeekDoubleTap: (Offset, Boolean) -> Unit,
) {
    val doubleTapSlopPx = 132.dp.toPx()
    val locked = rules.locked
    val seekEnabled = rules.seekEnabled
    val tapPlayback = rules.tapPlayback && !locked
    val toggle = PlayerIntent.Control(ControlAction.ToggleVisible)
    val singleTap = if (tapPlayback) PlayerIntent.TogglePlay else toggle
    awaitEachGesture {
        val firstDown = awaitFirstDown()
        val startState = read()
        if (startState.pinching) return@awaitEachGesture
        val allowHold = rules.holdForDoubleSpeed && !locked && startState.playing
        val firstUp = awaitTapOrHold(firstDown, allowHold, { read().pinching }, hold) ?: return@awaitEachGesture
        if (read().pinching) return@awaitEachGesture
        firstUp.consume()
        if (locked) {
            dispatch(toggle)
            return@awaitEachGesture
        }
        val width = size.width.coerceAtLeast(1)
        // 首击落在双击跳转区以外时立即响应单击，消除等待双击超时带来的延迟。
        val singleTapApplied = seekDirection(firstUp.position.x / width, seekEnabled) == null
        if (singleTapApplied) dispatch(singleTap)
        val secondUp =
            awaitSecondTapRelease(firstUp.position, doubleTapSlopPx, allowHold, read, hold) {
                if (!singleTapApplied) dispatch(singleTap)
            } ?: return@awaitEachGesture
        // 首击已按单击生效时，整个手势按中央双击处理，避免出现单击效果叠加快进快退。
        val forward = if (singleTapApplied) null else seekDirection(secondUp.position.x / width, seekEnabled)
        when {
            forward != null -> {
                onSeekDoubleTap(secondUp.position, forward)
            }

            tapPlayback -> {
                // 单击切换播放、双击显示面板：保留首击的播放切换，只额外弹出控制层。
                dispatch(PlayerIntent.Control(ControlAction.SetVisible(true)))
            }

            else -> {
                // 单击切换面板、双击切换播放：保留首击的面板切换，只额外切换播放状态。
                dispatch(PlayerIntent.TogglePlay)
            }
        }
    }
}

private suspend fun AwaitPointerEventScope.awaitSecondTapRelease(
    firstUpPosition: Offset,
    doubleTapSlopPx: Float,
    allowHold: Boolean,
    read: () -> PlaybackTapState,
    hold: (Boolean) -> Unit,
    onSingleTapFallback: () -> Unit,
): PointerInputChange? {
    val secondDown = awaitSecondTapDown()
    if (secondDown == null) {
        if (!read().pinching) onSingleTapFallback()
        return null
    }
    // 一旦在双击超时窗口内检测到第二次按下，不再回退触发单击，避免双击时误触单击动作。
    val validSecondDown = !read().pinching && (secondDown.position - firstUpPosition).getDistance() <= doubleTapSlopPx
    val secondUp = if (validSecondDown) awaitTapOrHold(secondDown, allowHold, { read().pinching }, hold) else null
    return secondUp?.takeUnless { read().pinching }?.also { it.consume() }
}

private suspend fun AwaitPointerEventScope.awaitTapOrHold(
    down: PointerInputChange,
    holdEnabled: Boolean,
    isPinching: () -> Boolean,
    hold: (Boolean) -> Unit,
): PointerInputChange? {
    if (!holdEnabled) return waitForTapUpWithinSlop(down)
    var timedOut = true
    val up =
        withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            waitForTapUpWithinSlop(down).also { timedOut = false }
        }
    if (!timedOut) return up
    if (isPinching()) return null
    hold(true)
    try {
        do {
            val event = awaitPointerEvent(PointerEventPass.Final)
            if (isPinching() || event.changes.count { it.pressed } >= 2) break
        } while (event.changes.any { it.id == down.id && it.pressed })
    } finally {
        hold(false)
    }
    return null
}

private suspend fun AwaitPointerEventScope.waitForTapUpWithinSlop(down: PointerInputChange): PointerInputChange? {
    val touchSlop = viewConfiguration.touchSlop
    var result: PointerInputChange? = null
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Main)
        val change = event.changes.firstOrNull { it.id == down.id }
        val withinSlop = change != null && (change.position - down.position).getDistance() <= touchSlop
        val cancelled = event.changes.count { it.pressed } >= 2 || change == null || change.isConsumed || !withinSlop
        if (cancelled) break
        if (!change.pressed) {
            result = change
            break
        }
    }
    return result
}

private suspend fun AwaitPointerEventScope.awaitSecondTapDown(): PointerInputChange? =
    withTimeoutOrNull(viewConfiguration.doubleTapTimeoutMillis) {
        awaitFirstDown()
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
 * @property brightness 拖动开始时的窗口亮度。
 * @property volume 拖动开始时直接读取的系统媒体音量。
 * @property positionMs 拖动开始时的媒体位置，单位毫秒。
 * @property wasPlaying 拖动开始前媒体是否正在播放，松手时用于决定是否恢复播放。
 */
private data class DragStart(
    val brightness: Float?,
    val volume: Int,
    val positionMs: Long,
    val wasPlaying: Boolean,
)

private fun Modifier.observePlaybackDrag(
    locked: Boolean,
    seekable: Boolean,
    holding: () -> Boolean,
    playback: () -> DragStart,
    targetForDrag: (Long, Float, Int) -> Long,
    dispatch: (PlayerIntent) -> Unit,
): Modifier = pointerInput(locked, seekable) {
    var start = Offset.Zero
    var distance = Offset.Zero
    var axis: Boolean? = null
    var initial = playback()
    detectDragGestures(
        onDragStart = { point ->
            start = point
            distance = Offset.Zero
            axis = null
            initial = playback()
        },
        onDragEnd = {
            if (locked || holding()) {
                if (axis == true) dispatch(PlayerIntent.Control(ControlAction.ScrubPreview(null)))
                return@detectDragGestures
            }
            if (axis == true && seekable) {
                val target = targetForDrag(initial.positionMs, distance.x, size.width)
                dispatch(PlayerIntent.Control(ControlAction.ScrubPreview(null)))
                dispatch(PlayerIntent.Seek(target, resumePlayback = initial.wasPlaying))
            }
        },
        onDragCancel = {
            if (axis == true) dispatch(PlayerIntent.Control(ControlAction.ScrubPreview(null)))
        },
    ) { change, delta ->
        change.consume()
        if (locked || holding()) return@detectDragGestures
        distance += delta
        if (axis == null) axis = resolveDragAxis(distance, viewConfiguration.touchSlop)
        if (axis == true && seekable) {
            val target = targetForDrag(initial.positionMs, distance.x, size.width)
            dispatch(PlayerIntent.Control(ControlAction.ScrubPreview(target, target - initial.positionMs)))
        } else if (axis == false) {
            val fraction = -distance.y / size.height.coerceAtLeast(1)
            if (start.x < size.width / 2) {
                val brightness = ((initial.brightness ?: DEFAULT_SCREEN_BRIGHTNESS) + fraction).coerceIn(MIN_SCREEN_BRIGHTNESS, 1f)
                dispatch(PlayerIntent.Control(ControlAction.Brightness(brightness)))
            } else {
                dispatch(
                    PlayerIntent.Control(
                        ControlAction.Volume(initial.volume + (fraction * UNITY_VOLUME_PERCENT).roundToInt()),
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
