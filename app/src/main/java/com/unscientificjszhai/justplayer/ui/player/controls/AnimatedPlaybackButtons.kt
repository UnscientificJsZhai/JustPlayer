package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/** 底栏箭头的操作说明、时间方向和图形类型。 */
internal enum class PlaybackArrow(
    @StringRes val label: Int,
    val forward: Boolean,
    val seek: Boolean,
) {
    PREVIOUS(R.string.previous_video, forward = false, seek = false),
    REWIND(R.string.rewind_video, forward = false, seek = true),
    FORWARD(R.string.forward_video, forward = true, seek = true),
    NEXT(R.string.next_video, forward = true, seek = false),
}

// 图层位移与 Material Symbols Rounded 矢量资源使用同一个 960 × 960 视口。
private const val VIEWPORT = 960f
private const val ARROW_DURATION_MS = 300
private const val PLAY_PAUSE_DURATION_MS = 280

/**
 * 随播放状态切换图标，播放三角形向上淡出时，暂停双竖条从下方依次滑入。暂停时沿原路径返回。
 *
 * @param status 引擎报告的当前播放状态。
 * @param onClick 请求切换播放状态，不等待动画结束。
 */
@Composable
internal fun PlayPauseButton(
    status: PlaybackStatus,
    onClick: () -> Unit,
) {
    val playing = status == PlaybackStatus.PLAYING || status == PlaybackStatus.BUFFERING
    val enabled = playing || status == PlaybackStatus.PAUSED || status == PlaybackStatus.COMPLETED
    val target = if (playing) 1f else 0f
    // 首次显示或加载结束直接呈现当前状态，切换途中反向则从当前帧继续。
    val progress = remember(enabled) { Animatable(target) }
    LaunchedEffect(progress, target) {
        val distance = abs(target - progress.value)
        if (distance > 0f) {
            val duration = (PLAY_PAUSE_DURATION_MS * distance.coerceAtLeast(0.15f)).roundToInt()
            progress.animateTo(target, tween(duration, easing = LinearEasing))
        }
    }
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(64.dp),
        colors =
            IconButtonDefaults.iconButtonColors(
                contentColor = Color.White,
                disabledContentColor = Color.White.copy(alpha = 0.38f),
            ),
    ) {
        val label = stringResource(if (playing) R.string.pause_video else R.string.play_video)
        Box(Modifier.size(40.dp).semantics { contentDescription = label }) {
            IconLayer(R.drawable.ic_play_rounded) {
                val exit = smoothStep(progress.value / 0.61f)
                val offset = -355f * exit
                val zoom = 1f - 0.28f * exit
                transform(y = offset, zoom = zoom, opacity = 1f - exit)
            }
            // 右竖条由左竖条镜像得到，晚 15% 的动画时长起步。
            repeat(2) { index ->
                val start = 0.18f + index * 0.15f
                IconLayer(R.drawable.ic_player_pause_bar) {
                    val enter = smoothStep((progress.value - start) / 0.67f)
                    val offset = 340f * (1f - enter)
                    val zoom = 0.76f + 0.24f * enter
                    transform(y = offset, zoom = zoom, opacity = enter, mirror = index == 1)
                }
            }
        }
    }
}

/**
 * 点击时立即分发操作，重复点击会重启动画，不等待上一轮结束。
 *
 * @param arrow 按钮的动作类型和方向。
 * @param enabled 是否允许点击并触发动效。
 * @param onClick 点击时执行的播放操作。
 */
@Composable
internal fun PlaybackArrowButton(
    arrow: PlaybackArrow,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    IconButton(
        enabled = enabled,
        onClick = {
            scope.launch {
                progress.snapTo(0f)
                progress.animateTo(1f, tween(ARROW_DURATION_MS, easing = LinearEasing))
            }
            onClick()
        },
    ) {
        val label = stringResource(arrow.label)
        Box(
            Modifier
                .size(24.dp)
                .semantics { contentDescription = label }
                .scale(scaleX = if (arrow.forward) 1f else -1f, scaleY = 1f),
        ) {
            if (arrow.seek) {
                SeekArrows(progress.asState())
            } else {
                SkipArrow(progress.asState())
            }
        }
    }
}

// 后一个箭头滑到前一个的位置，两端分别淡入、淡出，首尾两帧重合。
@Composable
private fun SeekArrows(progress: State<Float>) {
    val rear = -216f
    val front = 184f
    val travel = 240f
    val shrink = 0.24f
    IconLayer(R.drawable.ic_player_arrow) {
        val u = smoothStep(progress.value)
        transform(x = rear + (front - rear) * u)
    }
    IconLayer(R.drawable.ic_player_arrow) {
        val u = smoothStep(progress.value)
        val fadeOut = smoothStep(u * 1.45f)
        transform(x = front + travel * u, zoom = 1f - shrink * u, opacity = 1f - fadeOut)
    }
    IconLayer(R.drawable.ic_player_arrow) {
        val u = smoothStep(progress.value)
        val fadeIn = smoothStep((u - 0.31f) * 1.45f)
        transform(x = rear - travel * (1f - u), zoom = 1f - shrink * (1f - u), opacity = fadeIn)
    }
}

// 切换条目时，箭头向竖线收拢，由后方补入新箭头，竖线稍后回弹。
@Composable
private fun SkipArrow(progress: State<Float>) {
    val origin = -96f
    IconLayer(R.drawable.ic_player_arrow) {
        val u = smoothStep(progress.value)
        val offset = origin + 230f * u
        val zoom = 1f - 0.42f * u
        val fadeOut = smoothStep(u * 1.55f)
        transform(x = offset, zoom = zoom, opacity = 1f - fadeOut)
    }
    IconLayer(R.drawable.ic_player_arrow) {
        val u = smoothStep(progress.value)
        val offset = origin - 275f * (1f - u)
        val zoom = 0.68f + 0.32f * u
        val fadeIn = smoothStep((u - 0.13f) / 0.7f)
        transform(x = offset, zoom = zoom, opacity = fadeIn)
    }
    IconLayer(R.drawable.ic_player_skip_bar) {
        val hit = sin(PI * ((progress.value - 0.22f) / 0.78f).coerceIn(0f, 1f)).toFloat()
        val offset = 220f + 68f * hit
        val zoom = 1f - 0.12f * hit
        transform(x = offset, zoom = zoom)
    }
}

// 动画进度仅在图层中读取，按钮统一提供无障碍说明。
@Composable
private fun IconLayer(
    @DrawableRes resource: Int,
    motion: GraphicsLayerScope.() -> Unit,
) {
    Icon(
        painter = painterResource(resource),
        contentDescription = null,
        modifier = Modifier.fillMaxSize().graphicsLayer(motion),
    )
}

private fun GraphicsLayerScope.transform(
    x: Float = 0f,
    y: Float = 0f,
    zoom: Float = 1f,
    opacity: Float = 1f,
    mirror: Boolean = false,
) {
    translationX = x * size.width / VIEWPORT
    translationY = y * size.height / VIEWPORT
    scaleX = if (mirror) -zoom else zoom
    scaleY = zoom
    alpha = opacity
}

@Suppress("MagicNumber") // 三次平滑插值的固定系数。
private fun smoothStep(value: Float): Float {
    val t = value.coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}
