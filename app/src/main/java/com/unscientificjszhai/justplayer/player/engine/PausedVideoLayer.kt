package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.os.Build
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceView
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

private const val CAPTION_LAYER_Z = 3

/**
 * 将精确解码的暂停帧叠在主播放器的视频层上，保留其独立字幕层，并用黑底遮住画幅以外的旧帧。
 *
 * @param view 当前绑定给播放器的视频输出视图。
 * @param width 画面缓冲区的初始宽度。
 * @param height 画面缓冲区的初始高度。
 */
internal class PausedVideoLayer(
    private val view: SurfaceView,
    width: Int,
    height: Int,
) : Closeable {
    private val backdrop = layer("JustPlayer 暂停底色", 1, 1)
    private val picture = layer("JustPlayer 暂停画面", width.coerceAtLeast(1), height.coerceAtLeast(1))
    private val frameBounds = Rect(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
    private var captions: SurfaceControl? = null
    private var captionBounds = Rect()
    private var targetBounds = Rect()
    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val drawLock = Any()

    @Volatile private var closed = false

    /** 暂停覆盖层是否已向屏幕显示过至少一帧画面。 */
    var isRevealed: Boolean = false
        private set
    val surface = Surface(picture)

    init {
        val background = Surface(backdrop)
        try {
            val canvas = background.lockCanvas(null)
            canvas.drawColor(Color.BLACK)
            background.unlockCanvasAndPost(canvas)
        } finally {
            background.release()
        }
        SurfaceControl.Transaction().use {
            it
                .setLayer(backdrop, 1)
                .setLayer(picture, 2)
                .setVisibility(backdrop, false)
                .setVisibility(picture, false)
                .apply()
        }
    }

    private fun layer(
        name: String,
        width: Int,
        height: Int,
    ): SurfaceControl =
        SurfaceControl
            .Builder()
            .setName(name)
            .setParent(view.surfaceControl)
            .setBufferSize(width, height)
            .setFormat(PixelFormat.RGBA_8888)
            .setOpaque(true)
            .build()

    /**
     * 按当前窗口、视频显示尺寸和用户选择立即调整已呈现的暂停帧。
     *
     * @param width 计入旋转和像素宽高比后的视频宽度。
     * @param height 计入旋转和像素宽高比后的视频高度。
     * @param mode 当前画面比例或缩放方式。
     * @param showPreparedCaption 是否在本次事务中显示已写入缓冲的字幕。
     * @param zoom 额外画面缩放倍率，默认 `1f`。
     * @param onVisible 首次显示时，等图层事务进入显示周期后通知调用方。
     */
    @Suppress("DEPRECATION")
    fun layout(
        width: Int,
        height: Int,
        mode: VideoScaleMode,
        showPreparedCaption: Boolean = false,
        zoom: Float = 1f,
        onVisible: (() -> Unit)? = null,
    ): Boolean {
        if (width <= 0 || height <= 0 || view.width <= 0 || view.height <= 0) return false
        val clampedZoom = zoom.coerceIn(0.25f, 4.0f)
        val ratio =
            when (mode) {
                VideoScaleMode.FIT_SCREEN -> view.width.toFloat() / view.height.toFloat()
                VideoScaleMode.RATIO_16_9 -> 16f / 9
                VideoScaleMode.RATIO_4_3 -> 4f / 3
                else -> width.toFloat() / height
            }
        val fitHeight = minOf(view.height.toFloat(), view.width / ratio)
        val displayHeight =
            when (mode) {
                VideoScaleMode.FIT_SCREEN -> view.height.toFloat()
                VideoScaleMode.ORIGINAL_CENTER -> height.toFloat()
                VideoScaleMode.FILL_CROP -> maxOf(view.height.toFloat(), view.width / ratio)
                else -> fitHeight
            }
        val viewport = view.holder.surfaceFrame
        val targetWidth = (displayHeight * ratio * clampedZoom * viewport.width() / view.width).roundToInt().coerceAtLeast(1)
        val targetHeight = (displayHeight * clampedZoom * viewport.height() / view.height).roundToInt().coerceAtLeast(1)
        val left = (viewport.width() - targetWidth) / 2
        val top = (viewport.height() - targetHeight) / 2
        val destination = Rect(left, top, left + targetWidth, top + targetHeight)
        targetBounds = destination
        val (clippedFrameSrc, clippedFrameDst) =
            GlVideoSurfaceManager.clipGeometryToViewport(frameBounds, destination, viewport.width(), viewport.height())
        SurfaceControl.Transaction().use {
            it
                .setGeometry(backdrop, Rect(0, 0, 1, 1), viewport, Surface.ROTATION_0)
                .setVisibility(backdrop, true)
                .setVisibility(picture, true)
                .setGeometry(picture, clippedFrameSrc, clippedFrameDst, Surface.ROTATION_0)
            captions?.let { overlay ->
                val (clippedCapSrc, clippedCapDst) =
                    GlVideoSurfaceManager.clipGeometryToViewport(captionBounds, targetBounds, viewport.width(), viewport.height())
                it.setGeometry(overlay, clippedCapSrc, clippedCapDst, Surface.ROTATION_0)
                if (showPreparedCaption) it.setLayer(overlay, CAPTION_LAYER_Z).setVisibility(overlay, true)
            }
            if (onVisible != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                it.addTransactionCommittedListener(view.context.mainExecutor) { view.postOnAnimation { onVisible() } }
            }
            it.apply()
        }
        if (onVisible != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            view.postOnAnimation { view.postOnAnimation { onVisible() } }
        }
        isRevealed = true
        return true
    }

    /**
     * 在解码器确认真实输出缓冲区尺寸后同步更新源裁剪边界。
     *
     * @param width 解码帧缓冲区的像素宽度。
     * @param height 解码帧缓冲区的像素高度。
     */
    fun updateBufferSize(
        width: Int,
        height: Int,
    ) {
        frameBounds.set(0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1))
    }

    /**
     * 一起显示目标帧、黑边和已准备好的字幕，并等待首次合成。
     *
     * @param width 计入旋转和像素宽高比后的视频宽度。
     * @param height 计入旋转和像素宽高比后的视频高度。
     * @param mode 当前画面比例或缩放方式。
     * @param preparedCaption 应与画面在同一显示事务提交的字幕图，可为空。
     * @param zoom 额外画面缩放倍率，默认 `1f`。
     * @return 是否成功提交显示事务。等待合成最多 300 毫秒。
     */
    suspend fun reveal(
        width: Int,
        height: Int,
        mode: VideoScaleMode,
        preparedCaption: Bitmap? = null,
        zoom: Float = 1f,
    ): Boolean {
        preparedCaption?.let(::writeCaptions)
        var applied = true
        withTimeoutOrNull(300.milliseconds) {
            suspendCancellableCoroutine { pending ->
                val submitted =
                    layout(width, height, mode, showPreparedCaption = preparedCaption != null, zoom = zoom) {
                        if (pending.isActive) pending.resume(true)
                    }
                if (!submitted) {
                    applied = false
                    if (pending.isActive) pending.resume(false)
                }
            }
        }
        return applied
    }

    /**
     * 将带原生透明度的字幕绘制在精确帧上。整个暂停预览位于原播放器字幕层上方。
     *
     * @param bitmap 当前暂停位置的透明字幕图，为空时隐藏额外覆盖层。
     */
    @Suppress("DEPRECATION")
    fun showCaptions(bitmap: Bitmap?) {
        if (bitmap == null) {
            captions?.let { overlay -> SurfaceControl.Transaction().use { it.setVisibility(overlay, false).apply() } }
            return
        }
        val overlay = writeCaptions(bitmap)
        val viewport = view.holder.surfaceFrame
        val (clippedCapSrc, clippedCapDst) =
            GlVideoSurfaceManager.clipGeometryToViewport(captionBounds, targetBounds, viewport.width(), viewport.height())
        SurfaceControl.Transaction().use {
            it
                .setGeometry(overlay, clippedCapSrc, clippedCapDst, Surface.ROTATION_0)
                .setLayer(overlay, CAPTION_LAYER_Z)
                .setVisibility(overlay, true)
                .apply()
        }
    }

    private fun writeCaptions(bitmap: Bitmap): SurfaceControl {
        val overlay =
            captions ?: SurfaceControl
                .Builder()
                .setName("JustPlayer 暂停字幕")
                .setParent(view.surfaceControl)
                .setBufferSize(bitmap.width, bitmap.height)
                .setFormat(PixelFormat.RGBA_8888)
                .build()
                .also {
                    captions = it
                    SurfaceControl.Transaction().use { transaction -> transaction.setVisibility(it, false).apply() }
                }
        val output = Surface(overlay)
        try {
            val canvas = output.lockCanvas(null)
            captionBounds = Rect(0, 0, canvas.width, canvas.height)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            canvas.drawBitmap(bitmap, null, Rect(0, 0, canvas.width, canvas.height), Paint(Paint.FILTER_BITMAP_FLAG))
            output.unlockCanvasAndPost(canvas)
        } finally {
            output.release()
        }
        return overlay
    }

    /**
     * 将缓存中的精确帧位图直接提交到暂停画面图层，供逐帧查看缓存命中时快速上屏。
     *
     * @param bitmap 已解码并方向校正的帧位图。
     * @return 是否成功将位图提交至图层表面。
     */
    fun drawFrame(bitmap: Bitmap): Boolean =
        synchronized(drawLock) {
            if (closed || !view.holder.surface.isValid || !surface.isValid || bitmap.isRecycled) return false
            val canvas = surface.lockHardwareCanvas()
            try {
                updateBufferSize(canvas.width, canvas.height)
                if (canvas.width == bitmap.width && canvas.height == bitmap.height) {
                    canvas.drawBitmap(bitmap, 0f, 0f, null)
                } else {
                    canvas.drawBitmap(bitmap, null, Rect(0, 0, canvas.width, canvas.height), framePaint)
                }
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            true
        }

    /** 从视频视图移除覆盖层并释放其缓冲区。 */
    override fun close() {
        synchronized(drawLock) {
            if (closed) return
            closed = true
            SurfaceControl.Transaction().use {
                captions?.let { overlay -> it.reparent(overlay, null) }
                it.reparent(picture, null).reparent(backdrop, null).apply()
            }
            captions?.release()
            surface.release()
            picture.release()
            backdrop.release()
        }
    }
}
