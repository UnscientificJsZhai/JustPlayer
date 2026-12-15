package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.Gravity
import android.view.SurfaceView
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 将双层表面等比缩到宿主可用空间。保留测试指定的视口比例，以便观测视频缩放前后的黑边。
 *
 * @param video 视频层。
 * @param captions 字幕层。
 * @param maxWidthPx 参考视口宽度，单位为像素。
 * @param maxHeightPx 参考视口高度，单位为像素。
 */
internal fun FrameLayout.addVideoLayers(video: SurfaceView, captions: SurfaceView, maxWidthPx: Int, maxHeightPx: Int) {
    val viewport =
        object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val scale =
                    minOf(
                        1f,
                        MeasureSpec.getSize(widthMeasureSpec).toFloat() / maxWidthPx,
                        MeasureSpec.getSize(heightMeasureSpec).toFloat() / maxHeightPx,
                    )
                super.onMeasure(
                    MeasureSpec.makeMeasureSpec((maxWidthPx * scale).roundToInt(), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec((maxHeightPx * scale).roundToInt(), MeasureSpec.EXACTLY),
                )
            }
        }
    viewport.addView(video)
    viewport.addView(captions)
    addView(viewport, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
}

/**
 * 读取包含视频和字幕的系统合成画面，按目标尺寸归一化，交由调用方回收。
 *
 * @param outputWidth 输出宽度，单位为像素。
 * @param outputHeight 输出高度，单位为像素。
 * @param contentWidth 原始视频宽度，传入时只截取等比适配后的画面。
 * @param contentHeight 原始视频高度，传入时只截取等比适配后的画面。
 * @return 目标位图，表面还未就绪或系统暂时无法截图时返回空。
 */
internal suspend fun SurfaceView.captureVideoFrame(
    outputWidth: Int,
    outputHeight: Int,
    contentWidth: Int = 0,
    contentHeight: Int = 0,
): Bitmap? {
    val bounds =
        withContext(Dispatchers.Main) {
            if (!holder.surface.isValid || !isShown || width <= 0 || height <= 0) {
                return@withContext null
            }
            val point = IntArray(2)
            getLocationOnScreen(point)
            val area = Rect(0, 0, width, height)
            if (contentWidth > 0 && contentHeight > 0) {
                val scale = minOf(area.width().toFloat() / contentWidth, area.height().toFloat() / contentHeight)
                area.inset(
                    ((area.width() - contentWidth * scale) / 2).roundToInt(),
                    ((area.height() - contentHeight * scale) / 2).roundToInt(),
                )
            }
            area.offset(point[0], point[1])
            area
        } ?: return null
    val screen = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return null
    var crop: Bitmap? = null
    var output: Bitmap? = null
    try {
        check(Rect(0, 0, screen.width, screen.height).contains(bounds)) {
            "视口 $bounds 超出截图 ${screen.width}×${screen.height}，密度 ${resources.displayMetrics.densityDpi} dpi"
        }
        crop = Bitmap.createBitmap(screen, bounds.left, bounds.top, bounds.width(), bounds.height())
        output = Bitmap.createScaledBitmap(crop, outputWidth, outputHeight, true)
        return output
    } finally {
        if (crop !== output && crop !== screen) crop?.recycle()
        if (screen !== output) screen.recycle()
    }
}
