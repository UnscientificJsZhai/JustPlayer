package com.unscientificjszhai.justplayer.ui.navigation

import android.os.Build
import android.view.RoundedCorner
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.util.lerp
import kotlin.math.abs
import kotlin.math.sign

/** Android 15 跨 Activity 预测返回的提交动画时长，单位为毫秒。 */
internal const val PREDICTIVE_BACK_COMMIT_MILLIS = 450

/** 系统回退手势曲线对前后两张卡片采用相同的缩放进度。 */
private val BackGestureEasing = CubicBezierEasing(0.1f, 0.1f, 0f, 1f)

/**
 * 一张返回预览卡片以其中心为基准的变换。
 *
 * @property scale 等比缩放系数。
 * @property translation 缩放后卡片中心的位移，单位为像素。
 */
internal data class BackCardTransform(
    val scale: Float = 1f,
    val translation: Offset = Offset.Zero,
)

/**
 * 按 Android 15 WindowManager Shell 的默认跨 Activity 转场计算卡片几何。
 *
 * @property viewport 宿主内容区域的大小，单位为像素。
 * @property enteringOffset 底层卡片初始左移的距离，单位为像素。
 * @property margin 卡片接近视口边缘时使用的边距，单位为像素。
 */
internal data class PredictiveBackMotion(
    val viewport: Size,
    val enteringOffset: Float,
    val margin: Float,
) {
    /**
     * 根据手势进度计算前后两张卡片中的一张。
     *
     * @param progress 系统返回手势进度。
     * @param fromRight 是否从右缘起手。
     * @param touchDeltaY 当前触点相对起手位置的纵向位移。
     * @param closing 是否为正在退出的前景卡片。
     * @return 该卡片的缩放与位移。
     */
    fun preview(
        progress: Float,
        fromRight: Boolean,
        touchDeltaY: Float,
        closing: Boolean,
    ): BackCardTransform {
        val fraction = BackGestureEasing.transform(progress.coerceIn(0f, 1f))
        val scale = lerp(1f, 0.9f, fraction)
        val verticalRatio = if (viewport.height > 0f) (abs(touchDeltaY) * 2f / viewport.height).coerceAtMost(1f) else 0f
        val verticalLimit = (viewport.height * (1f - scale) / 2f - margin).coerceAtLeast(0f)
        val verticalShift = verticalLimit * (1f - (1f - verticalRatio) * (1f - verticalRatio)) * touchDeltaY.sign
        val horizontalShift =
            when {
                !closing -> -enteringOffset
                fromRight -> 0f
                else -> (viewport.width * 0.05f - margin) * fraction
            }
        return BackCardTransform(scale, Offset(horizontalShift, verticalShift))
    }

    /**
     * 从松手前的卡片姿态过渡到提交结束的位置。
     *
     * @param start 松手时该卡片的位置和缩放。
     * @param fraction 应用提交缓动之后的进度。
     * @param flingScale 快速松手时附加的弹簧缩放。
     * @param closing 是否为正在退出的前景卡片。
     * @return 提交动画中该卡片的缩放与位移。
     */
    fun commit(
        start: BackCardTransform,
        fraction: Float,
        flingScale: Float,
        closing: Boolean,
    ): BackCardTransform {
        val targetX =
            if (closing) start.translation.x + viewport.width * (1f - start.scale) / 2f + enteringOffset else 0f
        return BackCardTransform(
            scale = lerp(start.scale, 1f, fraction) * flingScale.coerceAtMost(1f),
            translation = Offset(lerp(start.translation.x, targetX, fraction), lerp(start.translation.y, 0f, fraction)),
        )
    }
}

/** 返回设备窗口圆角，供手势预览期间裁剪两张卡片。 */
@Composable
internal fun rememberPredictiveBackShape(): RoundedCornerShape {
    val view = LocalView.current
    val density = LocalDensity.current
    val radius =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            view.rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0
        } else {
            0
        }
    return remember(radius, density) {
        RoundedCornerShape(with(density) { radius.toDp() })
    }
}
