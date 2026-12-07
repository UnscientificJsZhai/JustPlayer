package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.domain.model.SubtitleBackgroundStyle
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import kotlin.math.max
import kotlin.math.roundToInt

private const val SEMI_TRANSPARENT_ALPHA = 128
private const val OPAQUE_ALPHA = 255
private const val PLAIN_TEXT_BASE_REF_HEIGHT = 360f
private const val PLAIN_TEXT_BOTTOM_MARGIN_RATIO = 0.06f
private const val PLAIN_TEXT_BOX_PADDING_RATIO = 0.25f
private const val LINE_SPACING_MULTIPLIER = 1.2f
private const val OUTLINE_STROKE_MULTIPLIER = 2f
private const val PERCENT_DIVISOR = 100f
private const val MICROS_PER_MILLISECOND = 1_000L
private const val PLAIN_TEXT_OUTLINE_RATIO = 0.1f
private const val ALIGN_GRID_SIZE = 3
private const val BORDER_STYLE_OPAQUE_BOX = 3
private const val MIN_BOX_PADDING_PX = 4f
private const val MIN_PLAIN_TEXT_PX = 12f
private const val MIN_ASS_TEXT_PX = 10f

/**
 * 封装单次字幕渲染帧所需的文档模板、生效事件、图形字幕、采样时刻与样式设置。
 *
 * @property document 当前字幕文档模板，可为空。
 * @property activeCues 当前生效文本与矢量字幕事件列表。
 * @property bitmapCues 来自 Media3 的图形位图字幕列表。
 * @property sampleTimeUs 扣除用户字幕延迟后的媒体采样时刻，单位为微秒。
 * @property settings 全局字幕样式设置。
 */
@OptIn(UnstableApi::class)
internal data class SubtitleRenderPayload(
    val document: SubtitleDocument?,
    val activeCues: List<SubtitleCueEvent>,
    val bitmapCues: List<Cue>,
    val sampleTimeUs: Long,
    val settings: SubtitleSettings,
)

/**
 * 负责将文本字幕（SRT/WebVTT）、高级样式与矢量图形字幕（ASS/SSA）以及图形字幕（PGS/VobSub/DVB）
 * 渲染到透明字幕 `SurfaceView` 或透明位图上。
 *
 * 画幅几何严格与 [PausedVideoLayer] 及 [FrameAnchorCalibrator] 保持一致，
 * 确保在所有 [VideoScaleMode] 下字幕都与视频内容精确对齐。
 */
@OptIn(UnstableApi::class)
internal class SubtitleOverlayRenderer {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
        }
    private val boxPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * 计算视频画面在容器视口内的绘制矩形，与 [PausedVideoLayer] 几何公式完全一致。
     *
     * @param viewportWidth 目标画布宽度，单位为像素。
     * @param viewportHeight 目标画布高度，单位为像素。
     * @param videoWidth 视频显示宽度，单位为像素。
     * @param videoHeight 视频显示高度，单位为像素。
     * @param scaleMode 当前画面缩放模式。
     * @param zoom 额外画面缩放倍率，默认 `1f`。
     * @return 视频内容占据的矩形区域。
     */
    fun computeVideoContentRect(
        viewportWidth: Int,
        viewportHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
        scaleMode: VideoScaleMode,
        zoom: Float = 1f,
    ): RectF {
        if (viewportWidth <= 0 || viewportHeight <= 0) return RectF()
        val clampedZoom = zoom.coerceIn(0.25f, 4.0f)
        if (videoWidth <= 0 || videoHeight <= 0) {
            val targetW = (viewportWidth * clampedZoom).coerceAtLeast(1f)
            val targetH = (viewportHeight * clampedZoom).coerceAtLeast(1f)
            val left = (viewportWidth - targetW) / 2f
            val top = (viewportHeight - targetH) / 2f
            return RectF(left, top, left + targetW, top + targetH)
        }
        val ratio =
            when (scaleMode) {
                VideoScaleMode.FIT_SCREEN -> viewportWidth.toFloat() / viewportHeight.toFloat()
                VideoScaleMode.RATIO_16_9 -> 16f / 9f
                VideoScaleMode.RATIO_4_3 -> 4f / 3f
                else -> videoWidth.toFloat() / videoHeight.toFloat()
            }
        val fitHeight = minOf(viewportHeight.toFloat(), viewportWidth.toFloat() / ratio)
        val displayHeight =
            when (scaleMode) {
                VideoScaleMode.FIT_SCREEN -> viewportHeight.toFloat()
                VideoScaleMode.ORIGINAL_CENTER -> videoHeight.toFloat()
                VideoScaleMode.FILL_CROP -> maxOf(viewportHeight.toFloat(), viewportWidth.toFloat() / ratio)
                else -> fitHeight
            }
        val targetWidth = (displayHeight * ratio * clampedZoom).coerceAtLeast(1f)
        val targetHeight = (displayHeight * clampedZoom).coerceAtLeast(1f)
        val left = (viewportWidth - targetWidth) / 2f
        val top = (viewportHeight - targetHeight) / 2f
        return RectF(left, top, left + targetWidth, top + targetHeight)
    }

    /**
     * 将当前生效的文本/矢量/图形字幕直接绘制到透明字幕 `SurfaceView`。
     *
     * @param surfaceView 绑定到播放页的字幕图层视图。
     * @param document 当前激活的字幕文档模型，可为空。
     * @param activeCues 当前时刻应显示的字幕事件列表。
     * @param bitmapCues 来自 Media3 的图形位图字幕列表。
     * @param sampleTimeUs 当前扣除字幕延迟后的采样时刻，单位为微秒。
     * @param videoWidth 视频显示宽度。
     * @param videoHeight 视频显示高度。
     * @param scaleMode 当前视频缩放模式。
     * @param settings 全局字幕样式设置。
     * @param zoom 额外画面缩放倍率，默认 `1f`。
     */
    @Suppress("LongParameterList") // 渲染单帧字幕需要完整的画幅、时间、文档与样式上下文。
    fun renderToSurface(
        surfaceView: SurfaceView?,
        document: SubtitleDocument?,
        activeCues: List<SubtitleCueEvent>,
        bitmapCues: List<Cue>,
        sampleTimeUs: Long,
        videoWidth: Int,
        videoHeight: Int,
        scaleMode: VideoScaleMode,
        settings: SubtitleSettings,
        zoom: Float = 1f,
    ) {
        val view = surfaceView ?: return
        val holder = view.holder
        if (!holder.surface.isValid) return
        val canvas =
            try {
                holder.lockCanvas()
            } catch (_: Exception) {
                null
            } ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            if (activeCues.isNotEmpty() || bitmapCues.isNotEmpty()) {
                val contentRect = computeVideoContentRect(canvas.width, canvas.height, videoWidth, videoHeight, scaleMode, zoom)
                drawAll(canvas, contentRect, SubtitleRenderPayload(document, activeCues, bitmapCues, sampleTimeUs, settings))
            }
        } finally {
            try {
                holder.unlockCanvasAndPost(canvas)
            } catch (_: Exception) {
                // 表面销毁竞态下忽略提交异常。
            }
        }
    }

    /**
     * 清空字幕 `SurfaceView` 的所有内容。
     *
     * @param surfaceView 字幕视图。
     */
    fun clearSurface(surfaceView: SurfaceView?) {
        renderToSurface(
            surfaceView = surfaceView,
            document = null,
            activeCues = emptyList(),
            bitmapCues = emptyList(),
            sampleTimeUs = 0L,
            videoWidth = 0,
            videoHeight = 0,
            scaleMode = VideoScaleMode.BEST_FIT,
            settings = SubtitleSettings(),
        )
    }

    /**
     * 将当前时刻生效的字幕离屏渲染为透明 ARGB 位图，供 [PausedVideoLayer.showCaptions] 叠加在暂停帧上。
     *
     * @param width 输出位图宽度，对应视频内容画幅。
     * @param height 输出位图高度，对应视频内容画幅。
     * @param payload 当前时刻字幕渲染载荷。
     * @return 透明字幕位图；当前时刻无有效字幕时返回空。
     */
    fun renderToBitmap(
        width: Int,
        height: Int,
        payload: SubtitleRenderPayload,
    ): Bitmap? {
        if (width <= 0 || height <= 0 || (payload.activeCues.isEmpty() && payload.bitmapCues.isEmpty())) return null
        val bitmap = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val contentRect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        drawAll(canvas, contentRect, payload)
        return bitmap
    }

    private fun drawAll(
        canvas: Canvas,
        contentRect: RectF,
        payload: SubtitleRenderPayload,
    ) {
        for (cue in payload.bitmapCues) {
            drawBitmapCue(canvas, contentRect, cue)
        }
        val playResX = payload.document?.playResX?.takeIf { it > 0f } ?: contentRect.width().coerceAtLeast(1f)
        val playResY = payload.document?.playResY?.takeIf { it > 0f } ?: contentRect.height().coerceAtLeast(1f)
        for (cue in payload.activeCues) {
            if (cue.format == SubtitleFormatKind.ASS_SSA) {
                drawAssCue(canvas, contentRect, playResX, playResY, cue, payload.sampleTimeUs)
            } else {
                drawPlainTextCue(canvas, contentRect, cue, payload.settings)
            }
        }
    }

    private fun drawBitmapCue(
        canvas: Canvas,
        contentRect: RectF,
        cue: Cue,
    ) {
        val bitmap = cue.bitmap ?: return
        val destW =
            if (cue.size != Cue.DIMEN_UNSET) contentRect.width() * cue.size else contentRect.width()
        val destH =
            if (cue.bitmapHeight != Cue.DIMEN_UNSET) {
                contentRect.height() * cue.bitmapHeight
            } else {
                destW * bitmap.height.toFloat() / bitmap.width.coerceAtLeast(1)
            }
        val left =
            if (cue.position != Cue.DIMEN_UNSET) {
                contentRect.left + contentRect.width() * cue.position
            } else {
                contentRect.left + (contentRect.width() - destW) / 2f
            }
        val top =
            if (cue.line != Cue.DIMEN_UNSET) {
                contentRect.top + contentRect.height() * cue.line
            } else {
                contentRect.bottom - destH
            }
        canvas.drawBitmap(bitmap, null, RectF(left, top, left + destW, top + destH), bitmapPaint)
    }

    private fun drawPlainTextCue(
        canvas: Canvas,
        contentRect: RectF,
        cue: SubtitleCueEvent,
        settings: SubtitleSettings,
    ) {
        val fullText = cue.spans.joinToString("") { it.text }.trim()
        if (fullText.isEmpty()) return
        val visibleRect = RectF(contentRect)
        if (canvas.width > 0 && canvas.height > 0) {
            val intersected = visibleRect.intersect(0f, 0f, canvas.width.toFloat(), canvas.height.toFloat())
            if (!intersected) visibleRect.set(0f, 0f, canvas.width.toFloat(), canvas.height.toFloat())
        }
        val scale = visibleRect.height() / PLAIN_TEXT_BASE_REF_HEIGHT
        val textSize = (settings.fontSizeSp * scale).coerceAtLeast(MIN_PLAIN_TEXT_PX)
        fillPaint.apply {
            color = settings.textColorArgb.toInt()
            this.textSize = textSize
            typeface = if (settings.boldText) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            isUnderlineText = false
            isStrikeThruText = false
            textAlign = Paint.Align.CENTER
            clearShadowLayer()
        }
        strokePaint.apply {
            color = Color.argb(OPAQUE_ALPHA, 0, 0, 0)
            this.textSize = textSize
            typeface = fillPaint.typeface
            strokeWidth = max(2f, textSize * PLAIN_TEXT_OUTLINE_RATIO)
            textAlign = Paint.Align.CENTER
        }
        val lines = fullText.lines()
        val fm = fillPaint.fontMetrics
        val lineHeight = (fm.descent - fm.ascent) * LINE_SPACING_MULTIPLIER
        val totalHeight = lineHeight * lines.size
        val maxWidth = lines.maxOfOrNull { fillPaint.measureText(it) } ?: 0f
        val centerX = visibleRect.centerX()
        val bottomY = visibleRect.bottom - visibleRect.height() * PLAIN_TEXT_BOTTOM_MARGIN_RATIO
        val topY = bottomY - totalHeight

        val boxAlpha =
            when (settings.backgroundStyle) {
                SubtitleBackgroundStyle.NONE -> 0
                SubtitleBackgroundStyle.SEMI_TRANSPARENT_BOX -> SEMI_TRANSPARENT_ALPHA
                SubtitleBackgroundStyle.OPAQUE_BOX -> OPAQUE_ALPHA
            }
        if (boxAlpha > 0) {
            val pad = textSize * PLAIN_TEXT_BOX_PADDING_RATIO
            boxPaint.color = Color.argb(boxAlpha, 0, 0, 0)
            canvas.drawRect(
                centerX - maxWidth / 2f - pad,
                topY - pad,
                centerX + maxWidth / 2f + pad,
                bottomY + pad,
                boxPaint,
            )
        }
        lines.forEachIndexed { idx, line ->
            val baseline = topY + idx * lineHeight - fm.ascent
            if (boxAlpha == 0) canvas.drawText(line, centerX, baseline, strokePaint)
            canvas.drawText(line, centerX, baseline, fillPaint)
        }
    }

    private fun drawAssCue(
        canvas: Canvas,
        contentRect: RectF,
        playResX: Float,
        playResY: Float,
        cue: SubtitleCueEvent,
        sampleTimeUs: Long,
    ) {
        val scaleX = contentRect.width() / playResX
        val scaleY = contentRect.height() / playResY
        val hasDrawing = cue.spans.any { it.drawingScale > 0 }
        if (hasDrawing) {
            drawAssVectorCue(canvas, contentRect, scaleX, scaleY, cue, sampleTimeUs)
        } else {
            drawAssTextCue(canvas, contentRect, scaleX, scaleY, cue, sampleTimeUs)
        }
    }

    private fun drawAssVectorCue(
        canvas: Canvas,
        contentRect: RectF,
        scaleX: Float,
        scaleY: Float,
        cue: SubtitleCueEvent,
        sampleTimeUs: Long,
    ) {
        val (anchorX, anchorY) = resolveCuePosition(cue, sampleTimeUs)
        for (span in cue.spans) {
            if (span.drawingScale <= 0) continue
            val path = SubtitleParser.parseDrawingPath(span.text, span.drawingScale) ?: continue
            val bounds = RectF()
            path.computeBounds(bounds, true)
            val spanScaleX = scaleX * (span.scaleX / PERCENT_DIVISOR)
            val spanScaleY = scaleY * (span.scaleY / PERCENT_DIVISOR)
            val matrix = Matrix().apply { postScale(spanScaleX, spanScaleY) }
            path.transform(matrix)
            path.computeBounds(bounds, true)

            val targetX =
                if (anchorX != null) {
                    contentRect.left + anchorX * scaleX
                } else {
                    horizontalDefaultAnchor(contentRect, cue.alignment, cue.marginL * scaleX, cue.marginR * scaleX)
                }
            val targetY =
                if (anchorY != null) {
                    contentRect.top + anchorY * scaleY
                } else {
                    verticalDefaultAnchor(contentRect, cue.alignment, cue.marginV * scaleY)
                }
            val dx = alignOffsetX(targetX, bounds, cue.alignment)
            val dy = alignOffsetY(targetY, bounds, cue.alignment)
            canvas.withSave {
                translate(dx, dy)
                if (span.angle != 0f) rotate(-span.angle, bounds.centerX(), bounds.centerY())
                if (span.outline > 0f && Color.alpha(span.outlineColor) > 0) {
                    strokePaint.color = span.outlineColor
                    strokePaint.strokeWidth = span.outline * minOf(scaleX, scaleY) * OUTLINE_STROKE_MULTIPLIER
                    drawPath(path, strokePaint)
                }
                fillPaint.style = Paint.Style.FILL
                fillPaint.color = span.primaryColor
                drawPath(path, fillPaint)
            }
        }
    }

    private fun drawAssTextCue(
        canvas: Canvas,
        contentRect: RectF,
        scaleX: Float,
        scaleY: Float,
        cue: SubtitleCueEvent,
        sampleTimeUs: Long,
    ) {
        val primarySpan = cue.spans.firstOrNull { it.drawingScale == 0 } ?: return
        val fullText = cue.spans.filter { it.drawingScale == 0 }.joinToString("") { it.text }
        if (fullText.isBlank()) return
        val lines = fullText.split('\n')
        val fontScale = minOf(scaleX, scaleY)
        configureAssTextPaints(primarySpan, cue.alignment, fontScale)
        val fm = fillPaint.fontMetrics
        val lineHeight = (fm.descent - fm.ascent) * LINE_SPACING_MULTIPLIER
        val totalHeight = lineHeight * lines.size
        val maxLineWidth = lines.maxOfOrNull { fillPaint.measureText(it) } ?: 0f
        val (anchorX, anchorY) = resolveCuePosition(cue, sampleTimeUs)
        val x =
            if (anchorX != null) {
                contentRect.left + anchorX * scaleX
            } else {
                horizontalDefaultAnchor(contentRect, cue.alignment, cue.marginL * scaleX, cue.marginR * scaleX)
            }
        val y =
            if (anchorY != null) {
                contentRect.top + anchorY * scaleY
            } else {
                verticalDefaultAnchor(contentRect, cue.alignment, cue.marginV * scaleY)
            }
        val topY = computeAlignedTop(y, totalHeight, cue.alignment)
        val boxLeft = computeAlignedLeft(x, maxLineWidth, cue.alignment)
        if (cue.borderStyle == BORDER_STYLE_OPAQUE_BOX && Color.alpha(primarySpan.backColor) > 0) {
            val pad = max(MIN_BOX_PADDING_PX, primarySpan.outline * fontScale)
            boxPaint.color = primarySpan.backColor
            canvas.drawRect(boxLeft - pad, topY - pad, boxLeft + maxLineWidth + pad, topY + totalHeight + pad, boxPaint)
        }
        val drawStroke = primarySpan.outline > 0f && cue.borderStyle != BORDER_STYLE_OPAQUE_BOX && Color.alpha(primarySpan.outlineColor) > 0
        canvas.withSave {
            if (primarySpan.angle != 0f) rotate(-primarySpan.angle, x, topY + totalHeight / 2f)
            if (primarySpan.scaleX != PERCENT_DIVISOR || primarySpan.scaleY != PERCENT_DIVISOR) {
                scale(primarySpan.scaleX / PERCENT_DIVISOR, primarySpan.scaleY / PERCENT_DIVISOR, x, topY + totalHeight / 2f)
            }
            lines.forEachIndexed { idx, line ->
                val baseline = topY + idx * lineHeight - fm.ascent
                if (drawStroke) drawText(line, x, baseline, strokePaint)
                drawText(line, x, baseline, fillPaint)
            }
        }
    }

    private fun configureAssTextPaints(
        span: SubtitleSpan,
        alignment: Int,
        fontScale: Float,
    ) {
        val textSize = (span.fontSize * fontScale).coerceAtLeast(MIN_ASS_TEXT_PX)
        val styleBits =
            when {
                span.bold && span.italic -> Typeface.BOLD_ITALIC
                span.bold -> Typeface.BOLD
                span.italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
        val typeface = Typeface.create(Typeface.DEFAULT, styleBits)
        val paintAlign =
            when ((alignment - 1) % ALIGN_GRID_SIZE) {
                0 -> Paint.Align.LEFT
                2 -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
        fillPaint.apply {
            style = Paint.Style.FILL
            color = span.primaryColor
            this.textSize = textSize
            this.typeface = typeface
            isUnderlineText = span.underline
            isStrikeThruText = span.strikeOut
            textAlign = paintAlign
            clearShadowLayer()
        }
        strokePaint.apply {
            color = span.outlineColor
            this.textSize = textSize
            this.typeface = typeface
            strokeWidth = span.outline * fontScale * OUTLINE_STROKE_MULTIPLIER
            textAlign = paintAlign
        }
    }

    private fun computeAlignedTop(
        y: Float,
        totalHeight: Float,
        alignment: Int,
    ): Float =
        when ((alignment - 1) / ALIGN_GRID_SIZE) {
            0 -> y - totalHeight
            1 -> y - totalHeight / 2f
            else -> y
        }

    private fun computeAlignedLeft(
        x: Float,
        maxLineWidth: Float,
        alignment: Int,
    ): Float =
        when ((alignment - 1) % ALIGN_GRID_SIZE) {
            0 -> x
            2 -> x - maxLineWidth
            else -> x - maxLineWidth / 2f
        }

    private fun resolveCuePosition(
        cue: SubtitleCueEvent,
        sampleTimeUs: Long,
    ): Pair<Float?, Float?> {
        val x1 = cue.posX ?: return null to null
        val y1 = cue.posY ?: return null to null
        val x2 = cue.moveToX ?: return x1 to y1
        val y2 = cue.moveToY ?: return x1 to y1
        val elapsedMs = ((sampleTimeUs - cue.startUs) / MICROS_PER_MILLISECOND).coerceAtLeast(0L)
        val t1 = cue.moveStartMs ?: 0L
        val t2 = cue.moveEndMs ?: ((cue.endUs - cue.startUs) / MICROS_PER_MILLISECOND).coerceAtLeast(1L)
        val fraction =
            when {
                elapsedMs <= t1 -> 0f
                elapsedMs >= t2 -> 1f
                else -> (elapsedMs - t1).toFloat() / (t2 - t1).coerceAtLeast(1L).toFloat()
            }
        return (x1 + (x2 - x1) * fraction) to (y1 + (y2 - y1) * fraction)
    }

    private fun horizontalDefaultAnchor(
        contentRect: RectF,
        alignment: Int,
        marginL: Float,
        marginR: Float,
    ): Float =
        when ((alignment - 1) % ALIGN_GRID_SIZE) {
            0 -> contentRect.left + marginL
            2 -> contentRect.right - marginR
            else -> contentRect.centerX()
        }

    private fun verticalDefaultAnchor(
        contentRect: RectF,
        alignment: Int,
        marginV: Float,
    ): Float =
        when ((alignment - 1) / ALIGN_GRID_SIZE) {
            0 -> contentRect.bottom - marginV
            1 -> contentRect.centerY()
            else -> contentRect.top + marginV
        }

    private fun alignOffsetX(
        targetX: Float,
        bounds: RectF,
        alignment: Int,
    ): Float =
        when ((alignment - 1) % ALIGN_GRID_SIZE) {
            0 -> targetX - bounds.left
            2 -> targetX - bounds.right
            else -> targetX - bounds.centerX()
        }

    private fun alignOffsetY(
        targetY: Float,
        bounds: RectF,
        alignment: Int,
    ): Float =
        when ((alignment - 1) / ALIGN_GRID_SIZE) {
            0 -> targetY - bounds.bottom
            1 -> targetY - bounds.centerY()
            else -> targetY - bounds.top
        }

    /** 保留与旧测试和截帧逻辑一致的整型矩形边界换算辅助方法。 */
    internal companion object {
        /**
         * 将浮点内容矩形取整为整型 [Rect]。
         *
         * @param rect 浮点内容矩形。
         * @return 取整后的矩形。
         */
        fun toRoundedRect(rect: RectF): Rect =
            Rect(
                rect.left.roundToInt(),
                rect.top.roundToInt(),
                rect.right.roundToInt(),
                rect.bottom.roundToInt(),
            )
    }
}
