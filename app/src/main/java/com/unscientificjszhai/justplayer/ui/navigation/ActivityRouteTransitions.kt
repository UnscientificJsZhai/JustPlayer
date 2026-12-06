package com.unscientificjszhai.justplayer.ui.navigation

import android.os.Build
import android.view.animation.AnimationUtils
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * 同一任务内普通前进和返回的页面过渡。
 *
 * @property openEnter 前进时新页面的进入动画。
 * @property openExit 前进时原页面的退出动画。
 * @property closeEnter 返回时上一页的进入动画。
 * @property closeExit 返回时当前页的退出动画。
 */
internal data class ActivityRouteTransitions(
    val openEnter: EnterTransition,
    val openExit: ExitTransition,
    val closeEnter: EnterTransition,
    val closeExit: ExitTransition,
)

/** 根据系统版本和布局方向选择普通页面切换过渡。 */
@Composable
internal fun rememberActivityRouteTransitions(): ActivityRouteTransitions {
    val easing = rememberSystemEmphasizedEasing()
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    val fixedSlideDistance = with(LocalDensity.current) { 96.dp.roundToPx() }
    return remember(easing, direction, fixedSlideDistance) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val endOffset: (Int) -> Int =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    { fixedSlideDistance * direction }
                } else {
                    { width -> (width * 0.1f).roundToInt() * direction }
                }
            val motion = tween<IntOffset>(450, easing = easing)
            ActivityRouteTransitions(
                openEnter =
                    slideInHorizontally(motion, endOffset) +
                        fadeIn(tween(durationMillis = 83, delayMillis = 50, easing = LinearEasing)),
                openExit = slideOutHorizontally(motion) { width -> -endOffset(width) },
                closeEnter = slideInHorizontally(motion) { width -> -endOffset(width) },
                closeExit =
                    slideOutHorizontally(motion, endOffset) +
                        fadeOut(tween(durationMillis = 83, delayMillis = 35, easing = LinearEasing)),
            )
        } else {
            val motion = tween<Float>(400, easing = easing)
            ActivityRouteTransitions(
                openEnter =
                    scaleIn(motion, initialScale = 0.85f) +
                        fadeIn(tween(durationMillis = 50, delayMillis = 50, easing = LinearEasing)),
                openExit =
                    scaleOut(motion, targetScale = 1.05f) +
                        fadeOut(tween(durationMillis = 167, delayMillis = 83, easing = LinearEasing), targetAlpha = 0.4f),
                closeEnter = scaleIn(motion, initialScale = 1.1f),
                closeExit =
                    scaleOut(motion, targetScale = 0.9f) +
                        fadeOut(tween(durationMillis = 50, delayMillis = 33, easing = LinearEasing)),
            )
        }
    }
}

/** 返回 Android 系统 `fast_out_extra_slow_in` 曲线。 */
@Composable
internal fun rememberSystemEmphasizedEasing(): Easing {
    val context = LocalContext.current
    return remember(context) {
        val interpolator = AnimationUtils.loadInterpolator(context, android.R.interpolator.fast_out_extra_slow_in)
        Easing(interpolator::getInterpolation)
    }
}
