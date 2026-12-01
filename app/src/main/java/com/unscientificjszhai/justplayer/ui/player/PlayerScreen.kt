package com.unscientificjszhai.justplayer.ui.player

import android.content.ContextWrapper
import android.content.Intent
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.domain.model.LanAccessIssue
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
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
import com.unscientificjszhai.justplayer.ui.player.controls.PlayerGestures
import com.unscientificjszhai.justplayer.ui.player.controls.PlayerOptionsSheet
import java.util.Locale
import kotlin.math.abs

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
        remember(context) { generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<MainActivity>().first() }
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
    val calibrating = calibration?.takeIf { !control.inPip && !control.locked && state.error == null && state.askResumeMs == null }
    BackHandler(enabled = calibrating != null) { calibration = null }
    var controlsHeight by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val playback = state.playback
    val gradients = listOf(Color.Black.copy(alpha = 0.82f), Color.Transparent)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val controlsShown = calibrating == null && !control.inPip && !control.locked && (control.visible || state.error != null)
        val density = LocalDensity.current
        val needsCaptionSpace = controlsShown && playback.subtitleTracks.any { it.selected }
        val bottomInset = if (needsCaptionSpace) controlsHeight + WindowInsets.safeDrawing.getBottom(density) else 0
        Box(Modifier.fillMaxSize().padding(bottom = with(density) { bottomInset.toDp() })) { video() }
        if (playback.status == PlaybackStatus.ERROR || playback.status == PlaybackStatus.OPENING) {
            Box(Modifier.fillMaxSize().background(Color.Black))
        }
        if (calibrating != null) {
            DelayCalibration(
                calibrating,
                control,
                playback.status,
                onIntent,
                { calibration = null },
                Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing),
            )
        } else if (!control.inPip) {
            PlayerGestures(state.settings.control, control, playback.positionMs, playback.durationMs, playback.seekable, onIntent)
            val previewTarget = control.scrubPreviewMs
            if (previewTarget != null) {
                val sign = if (control.scrubDeltaMs >= 0L) "+" else "-"
                val deltaText = sign + playbackTime(abs(control.scrubDeltaMs))
                Surface(Modifier.align(Alignment.Center), shape = MaterialTheme.shapes.medium) {
                    Text(
                        stringResource(
                            R.string.scrub_preview,
                            deltaText,
                            playbackTime(previewTarget),
                            playbackTime(playback.durationMs.coerceAtLeast(0)),
                        ),
                        modifier = Modifier.padding(16.dp),
                    )
                }
            } else {
                control.hud?.let { label ->
                    Surface(Modifier.align(Alignment.Center), shape = MaterialTheme.shapes.medium) {
                        Text(
                            stringResource(
                                label,
                                if (label ==
                                    R.string.brightness_value
                                ) {
                                    ((control.brightness ?: .5f) * 100).toInt()
                                } else {
                                    control.volume
                                },
                            ),
                            modifier = Modifier.padding(16.dp),
                            color =
                                if (label ==
                                    R.string.volume_boost_value
                                ) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                        )
                    }
                }
            }
            if (control.locked) {
                if (control.visible) {
                    val locked = stringResource(R.string.controls_locked)
                    Button(
                        { onIntent(PlayerIntent.Control(ControlAction.ToggleLock)) },
                        Modifier.align(Alignment.Center).semantics {
                            stateDescription =
                                locked
                        },
                    ) {
                        Icon(painterResource(R.drawable.ic_lock_open), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.unlock_controls))
                    }
                }
            } else if (control.visible || state.error != null) {
                Column(
                    Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Surface(color = Color.Transparent, contentColor = Color.White) {
                        Row(
                            Modifier.fillMaxWidth().background(Brush.verticalGradient(gradients)),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AccessibleIconButton(R.drawable.ic_back, stringResource(R.string.back), { onIntent(PlayerIntent.Leave) })
                            Text(
                                state.source?.displayName ?: stringResource(R.string.player),
                                Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (pipAvailable && playback.videoWidth > 0 && playback.videoHeight > 0) {
                                OverlayButton(R.string.enter_pip, icon = R.drawable.ic_pip, onClick = enterPip)
                            }
                            OverlayButton(
                                R.string.more_player,
                                icon = R.drawable.ic_more_horiz,
                            ) {
                                onIntent(PlayerIntent.Control(ControlAction.MediaInfo))
                                options = true
                            }
                        }
                    }
                    state.error?.let { error ->
                        Surface(Modifier.align(Alignment.CenterHorizontally)) {
                            Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                val target = state.lanAccessTarget
                                if (target != null) {
                                    LanPlaybackRecovery(
                                        target,
                                        error,
                                        (playback.lanAccessIssue as? LanAccessIssue.Login)?.target,
                                    ) { onIntent(PlayerIntent.Retry) }
                                } else {
                                    Text(playback.message ?: stringResource(error))
                                    Button({ onIntent(PlayerIntent.Retry) }) { Text(stringResource(R.string.retry_player)) }
                                }
                            }
                        }
                    }
                    Surface(Modifier.onSizeChanged { controlsHeight = it.height }, color = Color.Transparent, contentColor = Color.White) {
                        Column(
                            Modifier.fillMaxWidth().background(Brush.verticalGradient(gradients.reversed())).padding(horizontal = 12.dp),
                        ) {
                            val label =
                                when (playback.status) {
                                    PlaybackStatus.IDLE, PlaybackStatus.OPENING -> stringResource(R.string.opening_video)
                                    PlaybackStatus.BUFFERING -> stringResource(R.string.buffering_video, playback.buffering.toInt())
                                    PlaybackStatus.PLAYING -> stringResource(R.string.playing_video)
                                    PlaybackStatus.PAUSED -> stringResource(R.string.paused_video)
                                    PlaybackStatus.COMPLETED -> stringResource(R.string.completed_video)
                                    PlaybackStatus.ERROR -> stringResource(R.string.player_network_or_file_error)
                                }
                            if (playback.status == PlaybackStatus.PAUSED) FrameControls(playback, control, onIntent)
                            val message = state.notice ?: control.message
                            var drag by remember(state.source?.mediaKey) { mutableStateOf<Float?>(null) }
                            val duration = playback.durationMs.coerceAtLeast(0)
                            val shown = drag?.let { (it * duration).toLong() } ?: control.scrubPreviewMs ?: playback.positionMs
                            Text(
                                "$label   ${playbackTime(shown)} / ${playbackTime(duration)}" +
                                    (message?.let { "   " + stringResource(it) }.orEmpty()),
                                style = MaterialTheme.typography.labelMedium,
                            )
                            val progress = stringResource(R.string.video_progress)
                            Slider(
                                modifier = Modifier.semantics { contentDescription = progress },
                                value = drag ?: if (duration > 0) (shown.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                                onValueChange = { drag = it },
                                onValueChangeFinished = {
                                    drag?.let { onIntent(PlayerIntent.Seek((it * duration).toLong())) }
                                    drag = null
                                },
                                enabled = playback.seekable && duration > 0,
                            )
                            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                                val unlocked = stringResource(R.string.controls_unlocked)
                                OverlayButton(
                                    R.string.lock_controls,
                                    icon = R.drawable.ic_lock,
                                    modifier =
                                        Modifier.semantics {
                                            stateDescription = unlocked
                                        },
                                ) { onIntent(PlayerIntent.Control(ControlAction.ToggleLock)) }
                                if (control.itemId != null) {
                                    OverlayButton(
                                        R.string.previous_video,
                                        control.adjacentItem(-1) != null,
                                        icon = R.drawable.ic_skip_previous,
                                    ) { onIntent(PlayerIntent.Control(ControlAction.Move(-1))) }
                                    OverlayButton(
                                        R.string.next_video,
                                        control.adjacentItem(1) != null,
                                        icon = R.drawable.ic_skip_next,
                                    ) { onIntent(PlayerIntent.Control(ControlAction.Move(1))) }
                                }
                                if (playback.seekable && state.settings.control.showSeekStepButtons) {
                                    OverlayButton(R.string.rewind_video, icon = R.drawable.ic_replay_10) {
                                        onIntent(PlayerIntent.Seek(playback.positionMs - 10000))
                                    }
                                }
                                val isPlaying =
                                    playback.status in setOf(PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING)
                                Button(
                                    { onIntent(PlayerIntent.TogglePlay) },
                                    enabled =
                                        playback.status in
                                            setOf(
                                                PlaybackStatus.PLAYING,
                                                PlaybackStatus.PAUSED,
                                                PlaybackStatus.BUFFERING,
                                                PlaybackStatus.COMPLETED,
                                            ),
                                ) {
                                    Icon(
                                        painterResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        stringResource(
                                            if (isPlaying) R.string.pause_video else R.string.play_video,
                                        ),
                                    )
                                }
                                if (playback.seekable && state.settings.control.showSeekStepButtons) {
                                    OverlayButton(R.string.forward_video, icon = R.drawable.ic_forward_10) {
                                        onIntent(PlayerIntent.Seek(playback.positionMs + 10000))
                                    }
                                }
                                OverlayButton(R.string.audio_subtitles, icon = R.drawable.ic_subtitles) { tracks = true }
                                if (state.canRestart) {
                                    OverlayButton(R.string.restart_video, icon = R.drawable.ic_restart) {
                                        onIntent(PlayerIntent.Resume(0))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (!control.inPip && !control.locked) {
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
        state.askResumeMs?.let { saved ->
            AlertDialog(
                onDismissRequest = { onIntent(PlayerIntent.Leave) },
                properties = DialogProperties(dismissOnClickOutside = false),
                title = { Text(stringResource(R.string.resume_question)) },
                text = { Text(stringResource(R.string.resume_position, playbackTime(saved))) },
                confirmButton = { TextButton({ onIntent(PlayerIntent.Resume(saved)) }) { Text(stringResource(R.string.continue_video)) } },
                dismissButton = { TextButton({ onIntent(PlayerIntent.Resume(0)) }) { Text(stringResource(R.string.restart_video)) } },
            )
        }
    }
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
            if (loginTarget != null) {
                servers.servers.find { it.config.serverId == target.serverId }?.let { server ->
                    Button({ dispatch(ServersIntent.Authenticate(server.config, loginTarget)) }) {
                        Text(stringResource(R.string.login_server))
                    }
                }
            }
            TextButton(retry) { Text(stringResource(R.string.retry_player)) }
        }
    }
}

@Composable
private fun OverlayButton(
    label: Int,
    enabled: Boolean = true,
    @DrawableRes icon: Int? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val tint = Color.White.copy(alpha = if (enabled) 1f else .5f)
    TextButton(onClick, modifier = modifier, enabled = enabled) {
        if (icon != null) {
            Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(4.dp))
        }
        Text(stringResource(label), color = tint)
    }
}

/**
 * 将播放时间格式化为分秒，超过一小时后显示时分秒。
 *
 * @param ms 媒体时间，单位为毫秒。
 * @return 补齐分秒的时间文本，负数按零处理。
 */
fun playbackTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    return if (seconds >= 3600) {
        String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
    }
}
