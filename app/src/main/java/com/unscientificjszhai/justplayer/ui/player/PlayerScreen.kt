package com.unscientificjszhai.justplayer.ui.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.domain.model.LanAccessIssue
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.lan.LanPermissionActions
import com.unscientificjszhai.justplayer.ui.lan.LanServersHost
import com.unscientificjszhai.justplayer.ui.lan.ServersIntent
import com.unscientificjszhai.justplayer.ui.navigation.LanFolderRoute
import com.unscientificjszhai.justplayer.ui.player.controls.ControlAction
import com.unscientificjszhai.justplayer.ui.player.controls.ControlState
import com.unscientificjszhai.justplayer.ui.player.controls.DelayCalibration
import com.unscientificjszhai.justplayer.ui.player.controls.DelayTrack
import com.unscientificjszhai.justplayer.ui.player.controls.FrameControls
import com.unscientificjszhai.justplayer.ui.player.controls.PlaybackButtonBar
import com.unscientificjszhai.justplayer.ui.player.controls.PlayerGestures
import com.unscientificjszhai.justplayer.ui.player.controls.PlayerOptionsSheet
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val MINUTES_PER_HOUR = 60L
private const val SECONDS_PER_HOUR = SECONDS_PER_MINUTE * MINUTES_PER_HOUR

private const val MENU_ENTER_DURATION_MS = 220
private const val MENU_EXIT_DURATION_MS = 180
internal const val DEFAULT_CONTROLS_AUTO_HIDE_MS = 4_000
private const val SYSTEM_BARS_SHOW_DELAY_MS = 180L
private val MenuFadeEasing = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1.0f)

/** 允许在测试中注入模拟的系统安全区边距，默认读取窗口实际 [WindowInsets.safeDrawing]。 */
internal val LocalPlayerSafeDrawingInsets = compositionLocalOf<WindowInsets?> { null }

/**
 * 绑定播放状态、视频与字幕 Surface、文档选择器以及返回导航。
 *
 * @param onBack 退出播放器并回到来源页面。
 * @param model 持有当前媒体会话的视图模型。
 */
@Composable
fun PlayerDestination(
    onBack: () -> Unit,
    model: PlayerViewModel = hiltViewModel(),
) {
    val state by model.uiState.collectAsStateWithLifecycle()
    val back by rememberUpdatedState(onBack)
    val context = LocalContext.current
    val resources = LocalResources.current
    val localFile =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                try {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                    // 单次授权的 provider 仍能为当前会话提供字幕。
                }
                model.dispatch(PlayerIntent.Subtitle(uri.toString()))
            }
            model.dispatch(PlayerIntent.PickerReturned)
        }
    val folder =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) model.dispatch(PlayerIntent.GrantDirectory(uri.toString()))
            model.dispatch(PlayerIntent.PickerReturned)
        }
    val controls by model.controlState.collectAsStateWithLifecycle()
    val activity =
        remember(context) { generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<PlayerActivity>().first() }
    val window = rememberPlayerWindow(activity, model, state, controls)
    LaunchedEffect(model, resources) {
        model.effect.collect { effect ->
            when (effect) {
                PlayerEffect.Leave -> {
                    window.clearPipParams()
                    back()
                }

                is PlayerEffect.PlaylistChanged -> {
                    Toast.makeText(context, resources.getString(R.string.playlist_switched, effect.title), Toast.LENGTH_SHORT).show()
                }

                is PlayerEffect.SubtitleFailed -> {
                    Toast.makeText(context, effect.reason, Toast.LENGTH_SHORT).show()
                }

                PlayerEffect.PickFile -> {
                    localFile.launch(arrayOf("*/*"))
                }

                is PlayerEffect.PickTree -> {
                    folder.launch(effect.initialUri)
                }
            }
        }
    }
    BackHandler { model.dispatch(PlayerIntent.Leave) }
    PlayerScreen(state, controls, window.pipAvailable, { if (!window.enterPip()) model.pauseAudio() }, model::dispatch) {
        VideoSurface(model::attach, model::detach)
    }
}

@Composable
private fun VideoSurface(
    attach: (SurfaceView, SurfaceView) -> Unit,
    detach: () -> Unit,
) {
    val release by rememberUpdatedState(detach)
    AndroidView(
        factory = { context ->
            FrameLayout(context).apply {
                val video = SurfaceView(context)
                val captions =
                    SurfaceView(context).apply {
                        setZOrderMediaOverlay(true)
                        holder.setFormat(PixelFormat.TRANSLUCENT)
                    }
                val match = ViewGroup.LayoutParams.MATCH_PARENT
                addView(video, FrameLayout.LayoutParams(match, match, Gravity.CENTER))
                addView(captions, FrameLayout.LayoutParams(match, match, Gravity.CENTER))
                attach(video, captions)
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
    DisposableEffect(Unit) { onDispose { release() } }
}

/**
 * 显示播放画面、进度和轨道选择入口，并将用户操作交给播放会话处理。
 *
 * @param state 当前媒体、播放进度和字幕选择状态。
 * @param control 播放控制层、逐帧、循环和列表的会话状态。
 * @param pipAvailable 当前设备是否提供系统画中画。
 * @param enterPip 主动请求将当前视频切入系统画中画。
 * @param onIntent 接收定位、轨道切换等播放操作。
 * @param video 绘制引擎输出的视频和字幕画面。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(
    state: PlayerUiState,
    control: ControlState,
    pipAvailable: Boolean,
    enterPip: () -> Unit,
    onIntent: (PlayerIntent) -> Unit,
    video: @Composable () -> Unit,
) {
    var tracks by rememberSaveable { mutableStateOf(false) }
    var options by rememberSaveable { mutableStateOf(false) }
    var calibration by remember(state.source?.mediaKey, control.itemId) { mutableStateOf<DelayTrack?>(null) }
    val canOpenDialogs = !control.inPip && !control.locked
    val calibrating = calibration?.takeIf { canOpenDialogs && state.error == null && state.askResumeMs == null }
    BackHandler(enabled = calibrating != null) { calibration = null }
    val playback = state.playback
    // 使用忽略系统栏当前可见性的安全区与挖孔边距，防止系统栏隐藏或展开时顶底控制栏位移跳动。
    val defaultSafeDrawing = WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
    val safeDrawing = LocalPlayerSafeDrawingInsets.current ?: defaultSafeDrawing
    val controlsShown = calibrating == null && canOpenDialogs && (control.visible || state.error != null)
    UpdatePlayerSystemBars(control, controlsShown, options, tracks, state.askResumeMs != null)
    var isDraggingSlider by remember { mutableStateOf(false) }
    var isPointerDown by remember { mutableStateOf(false) }
    var interactionNonce by remember { mutableIntStateOf(0) }
    val hasScreenInteraction = options || tracks || isDraggingSlider || isPointerDown
    val shouldAutoHideControls = controlsShown && !hasScreenInteraction && canAutoHideControls(state, control)
    HideIdlePlayerControls(shouldAutoHideControls, interactionNonce, state.source?.mediaKey, control, onIntent)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .observePlayerPointer { down ->
                isPointerDown = down
                interactionNonce++
            },
    ) {
        Box(Modifier.fillMaxSize()) { video() }
        if (playback.status == PlaybackStatus.ERROR || playback.status == PlaybackStatus.OPENING) {
            Box(Modifier.fillMaxSize().background(Color.Black))
        }
        if (!control.inPip) {
            if (calibrating == null) {
                PlayerGestures(state.settings.control, control, playback.positionMs, playback.durationMs, playback.seekable, onIntent)
            }
            PlayerFeedbackOverlay(calibrating, playback, control, safeDrawing, onIntent) { calibration = null }
            PlayerControlsOverlay(
                visible = controlsShown,
                state = state,
                control = control,
                safeDrawing = safeDrawing,
                pipAvailable = pipAvailable,
                actions = PlayerOverlayActions(
                    enterPip = enterPip,
                    openOptions = { options = true },
                    openTracks = { tracks = true },
                    draggingChanged = { isDraggingSlider = it },
                    dispatch = onIntent,
                ),
            )
        }
    }
    if (canOpenDialogs) {
        if (options) {
            PlayerOptionsSheet(state, control, onIntent, {
                options = false
                tracks = true
            }, { options = false }, { track ->
                options = false
                calibration = track
            })
        }
        if (tracks) SubtitleSelectionSheet(state, onIntent, onDismiss = { tracks = false })
        state.askResumeMs?.let { ResumePlaybackDialog(it, onIntent) }
    }
}

@Composable
private fun UpdatePlayerSystemBars(
    control: ControlState,
    controlsShown: Boolean,
    options: Boolean,
    tracks: Boolean,
    asksToResume: Boolean,
) {
    val systemBarsShown =
        !control.inPip &&
            (controlsShown || (!control.locked && (options || tracks || asksToResume)))
    SyncPlayerSystemBars(visible = systemBarsShown)
}

@Composable
private fun HideIdlePlayerControls(
    enabled: Boolean,
    interactionNonce: Int,
    mediaKey: String?,
    control: ControlState,
    onIntent: (PlayerIntent) -> Unit,
) {
    val context = LocalContext.current
    val latestOnIntent by rememberUpdatedState(onIntent)
    LaunchedEffect(
        enabled,
        interactionNonce,
        mediaKey,
        control.speed,
        control.scale,
        control.loop,
        control.a,
        control.b,
    ) {
        if (!enabled) return@LaunchedEffect
        val timeoutMs = resolveControlsTimeoutMs(context)
        if (timeoutMs == Long.MAX_VALUE) return@LaunchedEffect
        delay(timeoutMs.milliseconds)
        latestOnIntent(PlayerIntent.Control(ControlAction.SetVisible(false)))
    }
}

private fun canAutoHideControls(state: PlayerUiState, control: ControlState): Boolean {
    val playing = state.playback.status == PlaybackStatus.PLAYING
    val awaitingResponse = state.error != null || state.askResumeMs != null
    val showingPreview = control.scrubPreviewMs != null || control.hud != null
    return playing && !awaitingResponse && !showingPreview
}

private fun Modifier.observePlayerPointer(onPointerDown: (Boolean) -> Unit): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
            onPointerDown(true)
            try {
                do {
                    val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                } while (event.changes.any { it.pressed })
            } finally {
                onPointerDown(false)
            }
        }
    }

@Composable
private fun BoxScope.PlayerFeedbackOverlay(
    calibrating: DelayTrack?,
    playback: PlaybackSessionState,
    control: ControlState,
    safeDrawing: WindowInsets,
    onIntent: (PlayerIntent) -> Unit,
    closeCalibration: () -> Unit,
) {
    var lastCalibrating by remember { mutableStateOf<DelayTrack?>(null) }
    if (calibrating != null) lastCalibrating = calibrating
    FadeOverlay(
        visible = calibrating != null,
        modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(safeDrawing),
    ) {
        lastCalibrating?.let { activeTrack ->
            DelayCalibration(
                activeTrack,
                control,
                playback.status,
                onIntent,
                closeCalibration,
            )
        }
    }
    val activeHud: Pair<String, Boolean>? =
        if (calibrating != null) {
            null
        } else {
            val previewTarget = control.scrubPreviewMs
            if (previewTarget != null) {
                val sign = if (control.scrubDeltaMs >= 0L) "+" else "-"
                val deltaText = sign + playbackTime(abs(control.scrubDeltaMs))
                stringResource(
                    R.string.scrub_preview,
                    deltaText,
                    playbackTime(previewTarget),
                    playbackTime(playback.durationMs.coerceAtLeast(0)),
                ) to false
            } else {
                control.hud?.let { label ->
                    stringResource(
                        label,
                        if (label == R.string.brightness_value) {
                            ((control.brightness ?: .5f) * 100).toInt()
                        } else {
                            control.volume
                        },
                    ) to (label == R.string.volume_boost_value)
                }
            }
        }
    var lastHud by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    if (activeHud != null) lastHud = activeHud
    FadeOverlay(
        visible = activeHud != null,
        modifier = Modifier.align(Alignment.Center),
        enterDurationMs = 150,
    ) {
        lastHud?.let { (text, emphasized) ->
            Surface(shape = MaterialTheme.shapes.medium) {
                Text(
                    text,
                    modifier = Modifier.padding(16.dp),
                    color =
                        if (emphasized) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                )
            }
        }
    }
    FadeOverlay(
        visible = calibrating == null && control.locked && control.visible,
        modifier = Modifier.align(Alignment.Center),
    ) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            AccessibleIconButton(
                R.drawable.ic_lock_open,
                R.string.unlock_controls,
                stateLabel = stringResource(R.string.controls_locked),
            ) { onIntent(PlayerIntent.Control(ControlAction.ToggleLock)) }
        }
    }
}

@Composable
private fun ResumePlaybackDialog(saved: Long, onIntent: (PlayerIntent) -> Unit) {
    AlertDialog(
        onDismissRequest = { onIntent(PlayerIntent.Leave) },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.resume_question)) },
        text = { Text(stringResource(R.string.resume_position, playbackTime(saved))) },
        confirmButton = {
            AccessibleIconButton(R.drawable.ic_play, R.string.continue_video) { onIntent(PlayerIntent.Resume(saved)) }
        },
        dismissButton = {
            AccessibleIconButton(R.drawable.ic_restart, R.string.restart_video) { onIntent(PlayerIntent.Resume(0)) }
        },
    )
}

/**
 * 播放控制栏使用的宿主操作。
 *
 * @property enterPip 请求系统画中画。
 * @property openOptions 显示播放选项。
 * @property openTracks 显示轨道选择。
 * @property draggingChanged 接收进度条拖动状态。
 * @property dispatch 分发播放动作。
 */
private data class PlayerOverlayActions(
    val enterPip: () -> Unit,
    val openOptions: () -> Unit,
    val openTracks: () -> Unit,
    val draggingChanged: (Boolean) -> Unit,
    val dispatch: (PlayerIntent) -> Unit,
)

@Composable
private fun PlaybackErrorCard(
    state: PlayerUiState,
    error: Int,
    safeDrawing: WindowInsets,
    modifier: Modifier,
    retry: () -> Unit,
) {
    val playback = state.playback
    Surface(
        modifier
            .windowInsetsPadding(safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val target = state.lanAccessTarget
            if (target != null) {
                LanPlaybackRecovery(
                    target,
                    error,
                    (playback.lanAccessIssue as? LanAccessIssue.Login)?.target,
                ) { retry() }
            } else {
                Text(playback.message ?: stringResource(error))
                AccessibleIconButton(R.drawable.ic_refresh, R.string.retry_player, onClick = retry)
            }
        }
    }
}

@Composable
private fun PlayerControlsOverlay(
    visible: Boolean,
    state: PlayerUiState,
    control: ControlState,
    safeDrawing: WindowInsets,
    pipAvailable: Boolean,
    actions: PlayerOverlayActions,
) {
    val alpha = rememberOverlayAlpha(visible) ?: return
    val playback = state.playback
    val topGradient =
        remember {
            Brush.verticalGradient(
                0f to Color.Black.copy(alpha = 0.85f),
                0.6f to Color.Black.copy(alpha = 0.45f),
                1f to Color.Transparent,
            )
        }
    val bottomGradient =
        remember {
            Brush.verticalGradient(
                0f to Color.Transparent,
                0.35f to Color.Black.copy(alpha = 0.48f),
                1f to Color.Black.copy(alpha = 0.88f),
            )
        }
    // 分别作用于顶栏、错误卡片与底栏各自的紧凑硬件层，避免整屏离屏合成并跳过动画帧重组。
    val barAlphaModifier = Modifier.graphicsLayer { this.alpha = alpha.value }
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Surface(
            modifier = barAlphaModifier,
            color = Color.Transparent,
            contentColor = Color.White,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .testTag("player-top-scrim")
                    .background(topGradient)
                    .windowInsetsPadding(safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(bottom = 8.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AccessibleIconButton(R.drawable.ic_back, R.string.back) { actions.dispatch(PlayerIntent.Leave) }
                    Text(
                        state.source?.displayName ?: stringResource(R.string.player),
                        Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (pipAvailable && playback.videoWidth > 0 && playback.videoHeight > 0) {
                        AccessibleIconButton(R.drawable.ic_pip, R.string.enter_pip, onClick = actions.enterPip)
                    }
                    AccessibleIconButton(R.drawable.ic_more_horiz, R.string.more_player, onClick = actions.openOptions)
                }
                PlayerTopActionStrip(playback = playback, control = control, onIntent = actions.dispatch)
            }
        }
        state.error?.let { error ->
            PlaybackErrorCard(
                state,
                error,
                safeDrawing,
                Modifier.align(Alignment.CenterHorizontally).then(barAlphaModifier),
            ) { actions.dispatch(PlayerIntent.Retry) }
        }
        Surface(
            modifier = barAlphaModifier,
            color = Color.Transparent,
            contentColor = Color.White,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .testTag("player-bottom-scrim")
                    .background(bottomGradient)
                    .windowInsetsPadding(safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                    .padding(top = 16.dp, start = 12.dp, end = 12.dp),
            ) {
                if (control.frameStepEnabled && playback.status == PlaybackStatus.PAUSED) {
                    FrameControls(playback, control, actions.dispatch)
                }
                PlaybackProgressSection(state, control, actions.draggingChanged, actions.dispatch)
                PlaybackButtonBar(state, control, actions.dispatch, onTracks = actions.openTracks)
            }
        }
    }
}

@Composable
private fun PlayerTopActionStrip(
    playback: com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState,
    control: ControlState,
    onIntent: (PlayerIntent) -> Unit,
) {
    val readyForFrameStep =
        playback.status in setOf(PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING, PlaybackStatus.PAUSED)
    val canEnableFrameStep = playback.seekable && readyForFrameStep
    val frameStepStateLabel =
        when {
            !playback.seekable && readyForFrameStep -> stringResource(R.string.frame_not_seekable)
            control.frameStepEnabled -> stringResource(R.string.setting_enabled)
            else -> stringResource(R.string.setting_disabled)
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag("player-top-action-strip")
                .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AccessibleIconButton(
            icon = R.drawable.ic_frame_inspect,
            label = R.string.frame_step_mode,
            enabled = canEnableFrameStep || control.frameStepEnabled,
            stateLabel = frameStepStateLabel,
            colors =
                IconButtonDefaults.iconButtonColors(
                    containerColor = if (control.frameStepEnabled) Color.White.copy(alpha = 0.24f) else Color.Transparent,
                    contentColor = Color.White,
                    disabledContainerColor = Color.Transparent,
                    disabledContentColor = Color.White.copy(alpha = 0.38f),
                ),
        ) { onIntent(PlayerIntent.Control(ControlAction.ToggleFrameStepMode)) }
    }
}

@Composable
private fun PlaybackProgressSection(
    state: PlayerUiState,
    control: ControlState,
    onDraggingChanged: (Boolean) -> Unit,
    onIntent: (PlayerIntent) -> Unit,
) {
    val playback = state.playback
    val label =
        when (playback.status) {
            PlaybackStatus.IDLE, PlaybackStatus.OPENING -> stringResource(R.string.opening_video)
            PlaybackStatus.BUFFERING, PlaybackStatus.PLAYING, PlaybackStatus.PAUSED -> null
            PlaybackStatus.COMPLETED -> stringResource(R.string.completed_video)
            PlaybackStatus.ERROR -> stringResource(R.string.player_network_or_file_error)
        }
    val message = state.notice ?: control.message
    var drag by remember(state.source?.mediaKey) { mutableStateOf<Float?>(null) }
    val latestDraggingChanged by rememberUpdatedState(onDraggingChanged)
    DisposableEffect(state.source?.mediaKey) {
        latestDraggingChanged(false)
        onDispose { latestDraggingChanged(false) }
    }
    val duration = playback.durationMs.coerceAtLeast(0)
    val shown = drag?.let { (it * duration).toLong() } ?: control.scrubPreviewMs ?: playback.positionMs
    val prefix = if (label != null) "$label   " else ""
    val suffix = message?.let { "   " + stringResource(it) }.orEmpty()
    Text(
        "$prefix${playbackTime(shown)} / ${playbackTime(duration)}$suffix",
        style = MaterialTheme.typography.labelMedium,
    )
    val progress = stringResource(R.string.video_progress)
    Slider(
        modifier = Modifier.semantics { contentDescription = progress },
        value = drag ?: if (duration > 0) (shown.toFloat() / duration).coerceIn(0f, 1f) else 0f,
        onValueChange = {
            drag = it
            latestDraggingChanged(true)
        },
        onValueChangeFinished = {
            drag?.let { onIntent(PlayerIntent.Seek((it * duration).toLong())) }
            drag = null
            latestDraggingChanged(false)
        },
        enabled = playback.seekable && duration > 0,
    )
}

@Composable
private fun SyncPlayerSystemBars(visible: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val context = LocalContext.current
    val activity =
        remember(context) {
            generateSequence(context) { (it as? ContextWrapper)?.baseContext }
                .filterIsInstance<Activity>()
                .firstOrNull()
        } ?: return
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentVisible by rememberUpdatedState(visible)

    fun applyBars(show: Boolean) {
        val window = activity.window ?: return
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (show) {
            controller.show(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    LaunchedEffect(visible) {
        if (visible) {
            // 稍作延后以规避全屏沉浸态下双击手势首击引发的系统栏短暂抽动，并等待顶底栏深色衬底铺开。
            delay(SYSTEM_BARS_SHOW_DELAY_MS.milliseconds)
        }
        applyBars(visible)
    }

    DisposableEffect(activity, lifecycleOwner, view) {
        val focusListener =
            ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                if (hasFocus && !currentVisible) {
                    applyBars(false)
                }
            }
        val lifecycleObserver =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME && !currentVisible) {
                    applyBars(false)
                }
            }
        view.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            }
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            applyBars(true)
        }
    }
}

private fun resolveControlsTimeoutMs(context: Context): Long {
    val manager = context.getSystemService(AccessibilityManager::class.java) ?: return DEFAULT_CONTROLS_AUTO_HIDE_MS.toLong()
    val recommended =
        manager.getRecommendedTimeoutMillis(
            DEFAULT_CONTROLS_AUTO_HIDE_MS,
            AccessibilityManager.FLAG_CONTENT_CONTROLS,
        )
    return if (recommended == Int.MAX_VALUE) {
        Long.MAX_VALUE
    } else {
        recommended.toLong().coerceAtLeast(DEFAULT_CONTROLS_AUTO_HIDE_MS.toLong())
    }
}

@Composable
private fun FadeOverlay(
    visible: Boolean,
    modifier: Modifier = Modifier,
    enterDurationMs: Int = MENU_ENTER_DURATION_MS,
    exitDurationMs: Int = MENU_EXIT_DURATION_MS,
    content: @Composable () -> Unit,
) {
    val alpha = rememberOverlayAlpha(visible, enterDurationMs, exitDurationMs) ?: return
    Box(modifier = modifier.graphicsLayer { this.alpha = alpha.value }) {
        content()
    }
}

@Composable
private fun rememberOverlayAlpha(
    visible: Boolean,
    enterDurationMs: Int = MENU_ENTER_DURATION_MS,
    exitDurationMs: Int = MENU_EXIT_DURATION_MS,
): Animatable<Float, AnimationVector1D>? {
    var shouldCompose by remember { mutableStateOf(visible) }
    if (visible && !shouldCompose) {
        shouldCompose = true
    }
    val alpha = remember { Animatable(if (visible) 1f else 0f) }
    LaunchedEffect(visible) {
        if (visible) {
            alpha.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = enterDurationMs, easing = MenuFadeEasing),
            )
        } else {
            if (!shouldCompose && alpha.value == 0f) return@LaunchedEffect
            alpha.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = exitDurationMs, easing = MenuFadeEasing),
            )
            shouldCompose = false
        }
    }
    return alpha.takeIf { shouldCompose }
}

@Composable
private fun LanPlaybackRecovery(
    target: LanMediaKey,
    error: Int,
    loginTarget: LanLoginTarget?,
    retry: () -> Unit,
) {
    LanServersHost(onOpen = { if (it is LanFolderRoute && it.serverId == target.serverId) retry() }) { servers, dispatch ->
        var awaitingPermission by rememberSaveable(target) { mutableStateOf(false) }
        LaunchedEffect(target, servers.permission) {
            if (servers.permission != LanPermissionState.GRANTED) {
                awaitingPermission = true
            } else if (awaitingPermission) {
                awaitingPermission = false
                retry()
            }
        }
        if (servers.permission != LanPermissionState.GRANTED) {
            LanPermissionActions(servers.permission, dispatch)
        } else {
            Text(stringResource(error))
            Row {
                if (loginTarget != null) {
                    servers.servers.find { it.config.serverId == target.serverId }?.let { server ->
                        AccessibleIconButton(R.drawable.ic_lock_open, R.string.login_server) {
                            dispatch(ServersIntent.Authenticate(server.config, loginTarget))
                        }
                    }
                }
                AccessibleIconButton(R.drawable.ic_refresh, R.string.retry_player, onClick = retry)
            }
        }
    }
}

/**
 * 将播放时间格式化为分秒，超过一小时后显示时分秒。
 *
 * @param ms 媒体时间，单位为毫秒。
 * @return 补齐分秒的时间文本，负数按零处理。
 */
fun playbackTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / MILLIS_PER_SECOND
    return if (seconds >= SECONDS_PER_HOUR) {
        String.format(
            Locale.ROOT,
            "%d:%02d:%02d",
            seconds / SECONDS_PER_HOUR,
            seconds / SECONDS_PER_MINUTE % MINUTES_PER_HOUR,
            seconds % SECONDS_PER_MINUTE,
        )
    } else {
        String.format(Locale.ROOT, "%02d:%02d", seconds / SECONDS_PER_MINUTE, seconds % SECONDS_PER_MINUTE)
    }
}
