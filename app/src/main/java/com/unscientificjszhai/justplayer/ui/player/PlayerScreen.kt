package com.unscientificjszhai.justplayer.ui.player

import android.content.Intent
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import java.util.Locale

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
    LifecycleStartEffect(model) {
        model.dispatch(PlayerIntent.Foreground)
        onStopOrDispose { model.dispatch(PlayerIntent.Background) }
    }
    LaunchedEffect(model) {
        model.effect.collect { effect ->
            when (effect) {
                PlayerEffect.Leave -> back()
                PlayerEffect.PickFile -> localFile.launch(arrayOf("*/*"))
                is PlayerEffect.PickTree -> folder.launch(effect.initialUri)
            }
        }
    }
    BackHandler { model.dispatch(PlayerIntent.Leave) }
    PlayerScreen(state, model::dispatch) {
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
 * @param onIntent 接收定位、轨道切换等播放操作。
 * @param video 绘制引擎输出的视频和字幕画面。
 */
@Composable
fun PlayerScreen(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
    video: @Composable () -> Unit,
) {
    var tracks by rememberSaveable { mutableStateOf(false) }
    var controlsHeight by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val playback = state.playback
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val density = LocalDensity.current
        val bottomInset = controlsHeight + WindowInsets.safeDrawing.getBottom(density)
        Box(Modifier.fillMaxSize().padding(bottom = with(density) { bottomInset.toDp() })) { video() }
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    AccessibleIconButton(R.drawable.ic_back, stringResource(R.string.back), { onIntent(PlayerIntent.Leave) })
                    Text(state.source?.displayName ?: stringResource(R.string.player), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (state.error != null) {
                Surface(Modifier.align(Alignment.CenterHorizontally)) {
                    Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(state.error))
                        Button({ onIntent(PlayerIntent.Retry) }) { Text(stringResource(R.string.retry_player)) }
                    }
                }
            }
            Surface(Modifier.onSizeChanged { controlsHeight = it.height }, color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Text(
                        when (playback.status) {
                            PlaybackStatus.IDLE, PlaybackStatus.OPENING -> stringResource(R.string.opening_video)
                            PlaybackStatus.BUFFERING -> stringResource(R.string.buffering_video, playback.buffering.toInt())
                            PlaybackStatus.PLAYING -> stringResource(R.string.playing_video)
                            PlaybackStatus.PAUSED -> stringResource(R.string.paused_video)
                            PlaybackStatus.COMPLETED -> stringResource(R.string.completed_video)
                            PlaybackStatus.ERROR -> stringResource(R.string.player_network_or_file_error)
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                    state.notice?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
                    var drag by remember { mutableStateOf<Float?>(null) }
                    val duration = playback.durationMs.coerceAtLeast(0)
                    val shown = drag?.let { (it * duration).toLong() } ?: playback.positionMs
                    Text("${playbackTime(shown)} / ${playbackTime(duration)}", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = drag ?: if (duration > 0) (shown.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                        onValueChange = { drag = it },
                        onValueChangeFinished = {
                            drag?.let { onIntent(PlayerIntent.Seek((it * duration).toLong())) }
                            drag = null
                        },
                        enabled = playback.seekable && duration > 0,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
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
                            Text(
                                stringResource(
                                    if (playback.status in
                                        setOf(PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING)
                                    ) {
                                        R.string.pause_video
                                    } else {
                                        R.string.play_video
                                    },
                                ),
                            )
                        }
                        TextButton({ tracks = true }) { Text(stringResource(R.string.audio_subtitles)) }
                        if (state.canRestart) {
                            TextButton(
                                { onIntent(PlayerIntent.Resume(0)) },
                            ) { Text(stringResource(R.string.restart_video)) }
                        }
                    }
                }
            }
        }
    }
    if (tracks) SubtitleSelectionSheet(state, onIntent, onDismiss = { tracks = false })
    state.askResumeMs?.let { saved ->
        AlertDialog(
            onDismissRequest = { onIntent(PlayerIntent.Leave) },
            title = { Text(stringResource(R.string.resume_question)) },
            text = { Text(stringResource(R.string.resume_position, playbackTime(saved))) },
            confirmButton = { TextButton({ onIntent(PlayerIntent.Resume(saved)) }) { Text(stringResource(R.string.continue_video)) } },
            dismissButton = { TextButton({ onIntent(PlayerIntent.Resume(0)) }) { Text(stringResource(R.string.restart_video)) } },
        )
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
