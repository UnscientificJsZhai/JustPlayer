package com.unscientificjszhai.justplayer.player.engine

import android.content.Context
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
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassSystemFontConfig
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

private const val SEMI_TRANSPARENT_ALPHA = 128
private const val OPAQUE_ALPHA = 255
private const val PLAIN_TEXT_BASE_REF_HEIGHT = 360f
private const val PLAIN_TEXT_BOTTOM_MARGIN_RATIO = 0.06f
private const val PLAIN_TEXT_MAX_WIDTH_RATIO = 0.9f
private const val PLAIN_TEXT_BOX_PADDING_RATIO = 0.25f
private const val PLAIN_TEXT_STACK_GAP_RATIO = 0.35f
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
private const val MAX_ASS_RENDER_DIM = 2_560
private const val BOUNDS_ARRAY_SIZE = 4
private const val BOUNDS_LEFT_INDEX = 0
private const val BOUNDS_TOP_INDEX = 1
private const val BOUNDS_RIGHT_INDEX = 2
private const val BOUNDS_BOTTOM_INDEX = 3

/**
 * 封装单次字幕渲染帧所需的文档模板、生效事件、图形字幕、采样时刻、视频存储尺寸与样式设置。
 *
 * @property document 当前字幕文档模板，可为空。
 * @property activeCues 当前生效文本与矢量字幕事件列表。
 * @property bitmapCues 来自 Media3 的图形位图字幕列表。
 * @property sampleTimeUs 扣除用户字幕延迟后的媒体采样时刻，单位为微秒。
 * @property settings 全局字幕样式设置。
 * @property storageWidth 视频原始显示宽度（供 `libass` 推导单边 `PlayRes` 与宽高比），未知时为 `0`。
 * @property storageHeight 视频原始显示高度，未知时为 `0`。
 */
@OptIn(UnstableApi::class)
internal data class SubtitleRenderPayload(
    val document: SubtitleDocument?,
    val activeCues: List<SubtitleCueEvent>,
    val bitmapCues: List<Cue>,
    val sampleTimeUs: Long,
    val settings: SubtitleSettings,
    val storageWidth: Int = 0,
    val storageHeight: Int = 0,
)

/**
 * 负责将文本字幕（SRT/WebVTT/TX3G）、高级样式与矢量图形字幕（ASS/SSA）以及图形字幕（PGS/VobSub/DVB）
 * 渲染到透明字幕 `SurfaceView` 或透明位图上。
 *
 * ASS/SSA 字幕在原生库可用时优先交由原生 `libass`（FreeType + HarfBuzz + FriBidi）渲染，
 * 精确还原字体、内封字体附件、字号度量、多段样式、碰撞避让与动画特效；纯 JVM 测试环境下自动降级到 Canvas 回退路径。
 * 画幅几何严格与 [PausedVideoLayer] 及 [FrameAnchorCalibrator] 保持一致。
 *
 * @param context 应用上下文，用于准备 `libass` 精选系统字体符号链接目录，单元测试时可为空。
 * @param systemFonts 获取当前会话可用的系统字体，设备测试可限制字体来源以验证附件。
 */
@OptIn(UnstableApi::class)
@Suppress("TooManyFunctions") // 统筹原生 libass 会话管理、普通文本与图形字幕渲染及几何对齐辅助方法。
internal class SubtitleOverlayRenderer(
    context: Context? = null,
    systemFonts: () -> LibassSystemFontConfig = { LibassBridge.prepareSystemFonts(context) },
) : Closeable {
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
    private val fallbackAssDrawer = FallbackCanvasAssDrawer(fillPaint, strokePaint, boxPaint)

    private val sharedSession = SharedLibassSession(systemFonts)
    private val fontsVersion = AtomicLong(0L)

    @Volatile
    private var containerFonts: List<EmbeddedFontAttachment> = emptyList()

    private var lastSurfaceW = 0
    private var lastSurfaceH = 0
    private val lastContentRect = RectF()
    private var surfaceEmpty = true

    /**
     * 更新当前媒体容器提取出的内封字体附件（如 MKV `Attachments`），供共享 `libass` 会话加载。
     *
     * 若新旧字体列表内容完全一致（含同为空列表），直接短路不递增 [fontsVersion]，避免无意义重载已预热轨道。
     *
     * @param fonts 容器提取出的内封字体附件列表。
     */
    fun setContainerFonts(fonts: List<EmbeddedFontAttachment>) {
        if (fonts == containerFonts) return
        containerFonts = fonts
        fontsVersion.incrementAndGet()
    }

    /**
     * 返回当前容器内封字体的单调版本号，供外挂字幕异步加载器区分不同字体代数。
     *
     * @return 当前容器字体版本号。
     */
    internal fun currentFontsVersion(): Long = fontsVersion.get()

    /** 切换媒体或停止播放时重置共享 `libass` 轨道状态、内封字体缓存与复用位图。 */
    fun resetSession() {
        containerFonts = emptyList()
        fontsVersion.incrementAndGet()
        sharedSession.resetTrackAndFonts()
        lastSurfaceW = 0
        lastSurfaceH = 0
        lastContentRect.setEmpty()
        surfaceEmpty = true
    }

    /**
     * 判断指定字幕文档在当前运行环境下是否应交由原生 `libass` 渲染。
     *
     * @param document 当前字幕文档模板，可为空。
     * @return 原生 `libass` 可用且文档包含索引化 ASS、完整 ASS 脚本或流式 ASS 缓冲时返回真。
     */
    fun canUseLibass(document: SubtitleDocument?): Boolean =
        document != null &&
            document.format == SubtitleFormatKind.ASS_SSA &&
            (document.indexedAssTrack != null || document.rawAssScript != null || document.assStreamBuffer != null) &&
            LibassBridge.isAvailable()

    /**
     * 在后台 IO 线程预热磁盘索引化 ASS 轨道在 [timeMs] 处的时间窗口与脚本内封字体。
     *
     * 磁盘读取与 9 字段规范化在共享会话锁外执行，避免存储抖动阻塞主线程渲染。
     *
     * @param document 待预热的字幕文档。
     * @param timeMs 目标采样时刻，单位毫秒。
     * @param isCancelled 协作式取消检查回调，用于快速中止已过期的后台读盘任务。
     * @return 本次预热实际向原生会话提交了窗口或字体时返回真。
     */
    fun prewarmAssWindow(
        document: SubtitleDocument,
        timeMs: Long,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        if (!canUseLibass(document) || document.indexedAssTrack == null) return false
        return sharedSession.prewarm(
            document = document,
            fonts = containerFonts,
            fontsGen = fontsVersion.get(),
            timeMs = timeMs.coerceAtLeast(0L),
            isCancelled = isCancelled,
        )
    }

    /**
     * 规划磁盘索引化 ASS 轨道在 [timeMs] 处的预计加载窗口覆盖区间，供单飞调度器判断是否复用在途预热任务。
     *
     * @param document 当前字幕文档。
     * @param timeMs 目标采样时刻，单位毫秒。
     * @return 预计覆盖区间，非磁盘索引化 ASS 或会话已关闭时返回空。
     */
    internal fun planAssWindowCoverageBounds(
        document: SubtitleDocument,
        timeMs: Long,
    ): IndexedWindowBounds? {
        if (!canUseLibass(document) || document.indexedAssTrack == null) return null
        return sharedSession.planTargetCoverageBounds(document, timeMs.coerceAtLeast(0L), fontsVersion.get())
    }

    /**
     * 检查磁盘索引化 ASS 轨道在 [timeMs] 处是否需要触发后台窗口预热或因容器字体版本变化重载。
     *
     * @param document 当前字幕文档。
     * @param timeMs 当前采样时刻，单位毫秒。
     * @return 接近窗口边界、尚未加载当前窗口或容器字体版本变化时返回真。
     */
    fun needsAssWindowPrewarm(
        document: SubtitleDocument,
        timeMs: Long,
    ): Boolean {
        if (!canUseLibass(document) || document.indexedAssTrack == null) return false
        return sharedSession.needsPrewarm(document, timeMs.coerceAtLeast(0L), fontsVersion.get())
    }

    /**
     * 在共享会话的复用离屏位图上执行一次实时 `libass` 帧渲染，供 `SurfaceView` 提交与组件单测验证复用脏区隔离。
     *
     * @param document 当前 ASS/SSA 字幕文档。
     * @param timeMs 媒体采样时刻，单位毫秒。
     * @param frameWidth 目标渲染画布宽度，单位像素。
     * @param frameHeight 目标渲染画布高度，单位像素。
     * @param storageWidth 视频原始显示宽度。
     * @param storageHeight 视频原始显示高度。
     * @param forceRedraw 是否强制重绘。
     * @param allowDiskIo 是否允许同步从磁盘加载窗口与内封字体；主线程实时 `SurfaceView` 渲染必须传 `false`。
     * @return 渲染状态、复用位图引用与脏矩形边界。
     */
    @Suppress("LongParameterList") // 对应单次实时复用位图渲染所需的完整画幅与时间参数。
    internal fun renderAssReusableFrame(
        document: SubtitleDocument,
        timeMs: Long,
        frameWidth: Int,
        frameHeight: Int,
        storageWidth: Int = frameWidth,
        storageHeight: Int = frameHeight,
        forceRedraw: Boolean = false,
        allowDiskIo: Boolean = true,
    ): LibassRenderResult =
        sharedSession.renderReusable(
            document = document,
            fonts = containerFonts,
            fontsGen = fontsVersion.get(),
            timeMs = timeMs.coerceAtLeast(0L),
            frameW = frameWidth,
            frameH = frameHeight,
            storageW = storageWidth.takeIf { it > 0 } ?: frameWidth,
            storageH = storageHeight.takeIf { it > 0 } ?: frameHeight,
            forceRedraw = forceRedraw,
            allowDiskIo = allowDiskIo,
        )

    /** 释放持有的原生 `libass` 句柄与复用位图资源。 */
    override fun close() {
        sharedSession.close()
    }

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
     * @param forceRedraw 是否强制重绘（用于画幅、缩放、延迟变更或 Surface 重建场景）。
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
        forceRedraw: Boolean = false,
    ) {
        val view = surfaceView ?: return
        val holder = view.holder
        if (!holder.surface.isValid) return

        if (canUseLibass(document) && bitmapCues.isEmpty()) {
            renderAssToSurfaceWithLibass(
                view = view,
                document = checkNotNull(document),
                sampleTimeUs = sampleTimeUs,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
                scaleMode = scaleMode,
                zoom = zoom,
                forceRedraw = forceRedraw,
            )
            return
        }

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
                drawAll(
                    canvas,
                    contentRect,
                    SubtitleRenderPayload(
                        document = document,
                        activeCues = activeCues,
                        bitmapCues = bitmapCues,
                        sampleTimeUs = sampleTimeUs,
                        settings = settings,
                        storageWidth = videoWidth,
                        storageHeight = videoHeight,
                    ),
                )
                surfaceEmpty = false
            } else {
                surfaceEmpty = true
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
            forceRedraw = true,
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
        if (width <= 0 || height <= 0) return null
        if (canUseLibass(payload.document)) {
            return renderAssToBitmapWithLibass(width, height, payload)
        }
        if (payload.activeCues.isEmpty() && payload.bitmapCues.isEmpty()) return null
        val bitmap = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val contentRect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        drawAll(canvas, contentRect, payload)
        return bitmap
    }

    private fun renderAssToBitmapWithLibass(
        width: Int,
        height: Int,
        payload: SubtitleRenderPayload,
    ): Bitmap? {
        if (payload.sampleTimeUs < 0L) {
            return if (payload.bitmapCues.isEmpty()) null else renderBitmapCuesOnly(width, height, payload.bitmapCues)
        }
        val bitmap = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val storageW = payload.storageWidth.takeIf { it > 0 } ?: width
        val storageH = payload.storageHeight.takeIf { it > 0 } ?: height
        val status =
            sharedSession.renderIntoFreshBitmap(
                document = checkNotNull(payload.document),
                fonts = containerFonts,
                fontsGen = fontsVersion.get(),
                timeMs = (payload.sampleTimeUs / MICROS_PER_MILLISECOND).coerceAtLeast(0L),
                frameW = width,
                frameH = height,
                storageW = storageW,
                storageH = storageH,
                targetBitmap = bitmap,
                outBounds = IntArray(BOUNDS_ARRAY_SIZE),
            )
        val hasAssPixels = status == LibassBridge.RENDER_DRAWN
        if (payload.bitmapCues.isEmpty() && !hasAssPixels) {
            bitmap.recycle()
            return null
        }
        if (payload.bitmapCues.isNotEmpty()) {
            val canvas = Canvas(bitmap)
            val contentRect = RectF(0f, 0f, width.toFloat(), height.toFloat())
            for (cue in payload.bitmapCues) {
                drawBitmapCue(canvas, contentRect, cue)
            }
        }
        return bitmap
    }

    private fun renderBitmapCuesOnly(
        width: Int,
        height: Int,
        bitmapCues: List<Cue>,
    ): Bitmap {
        val bitmap = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val contentRect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        for (cue in bitmapCues) {
            drawBitmapCue(canvas, contentRect, cue)
        }
        return bitmap
    }

    @Suppress("LongParameterList") // 传递单次原生 ASS Surface 合成所需的全部画幅与状态参数。
    private fun renderAssToSurfaceWithLibass(
        view: SurfaceView,
        document: SubtitleDocument,
        sampleTimeUs: Long,
        videoWidth: Int,
        videoHeight: Int,
        scaleMode: VideoScaleMode,
        zoom: Float,
        forceRedraw: Boolean,
    ) {
        val holder = view.holder
        val frame = holder.surfaceFrame
        val surfaceW = frame.width().takeIf { it > 0 } ?: view.width
        val surfaceH = frame.height().takeIf { it > 0 } ?: view.height
        if (surfaceW <= 0 || surfaceH <= 0) return

        val contentRect = computeVideoContentRect(surfaceW, surfaceH, videoWidth, videoHeight, scaleMode, zoom)
        val geometryChanged = surfaceW != lastSurfaceW || surfaceH != lastSurfaceH || contentRect != lastContentRect
        val effectiveForce = forceRedraw || geometryChanged

        if (sampleTimeUs < 0L) {
            clearSurfaceIfNeeded(holder, surfaceW, surfaceH, contentRect, effectiveForce)
            return
        }

        val (renderW, renderH) = computeCappedAssRenderSize(contentRect, surfaceW, surfaceH)
        val result =
            renderAssReusableFrame(
                document = document,
                timeMs = (sampleTimeUs / MICROS_PER_MILLISECOND).coerceAtLeast(0L),
                frameWidth = renderW,
                frameHeight = renderH,
                storageWidth = videoWidth.takeIf { it > 0 } ?: renderW,
                storageHeight = videoHeight.takeIf { it > 0 } ?: renderH,
                forceRedraw = effectiveForce,
                allowDiskIo = false,
            )

        when (result.status) {
            LibassBridge.RENDER_UNCHANGED -> Unit
            LibassBridge.RENDER_EMPTY -> clearSurfaceIfNeeded(holder, surfaceW, surfaceH, contentRect, effectiveForce)
            LibassBridge.RENDER_DRAWN -> {
                blitLibassBitmapToSurface(
                    holder = holder,
                    result = result,
                    surfaceW = surfaceW,
                    surfaceH = surfaceH,
                    renderW = renderW,
                    renderH = renderH,
                    contentRect = contentRect,
                    videoWidth = videoWidth,
                    videoHeight = videoHeight,
                    scaleMode = scaleMode,
                    zoom = zoom,
                )
            }
        }
    }

    private fun clearSurfaceIfNeeded(
        holder: android.view.SurfaceHolder,
        surfaceW: Int,
        surfaceH: Int,
        contentRect: RectF,
        forceClear: Boolean,
    ) {
        if (surfaceEmpty && !forceClear) return
        postSurfaceCanvas(holder) { canvas ->
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        }
        lastSurfaceW = surfaceW
        lastSurfaceH = surfaceH
        lastContentRect.set(contentRect)
        surfaceEmpty = true
    }

    @Suppress("LongParameterList") // 提交脏区位图到字幕 Surface 所需的目标与源几何参数。
    private fun blitLibassBitmapToSurface(
        holder: android.view.SurfaceHolder,
        result: LibassRenderResult,
        surfaceW: Int,
        surfaceH: Int,
        renderW: Int,
        renderH: Int,
        contentRect: RectF,
        videoWidth: Int,
        videoHeight: Int,
        scaleMode: VideoScaleMode,
        zoom: Float,
    ) {
        val renderedBitmap = result.bitmap ?: return
        val srcDirty =
            Rect(
                result.bounds[BOUNDS_LEFT_INDEX],
                result.bounds[BOUNDS_TOP_INDEX],
                result.bounds[BOUNDS_RIGHT_INDEX],
                result.bounds[BOUNDS_BOTTOM_INDEX],
            )
        postSurfaceCanvas(holder) { canvas ->
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val actualRect =
                if (canvas.width == surfaceW && canvas.height == surfaceH) {
                    contentRect
                } else {
                    computeVideoContentRect(canvas.width, canvas.height, videoWidth, videoHeight, scaleMode, zoom)
                }
            val scaleToX = actualRect.width() / renderW.toFloat()
            val scaleToY = actualRect.height() / renderH.toFloat()
            val dstDirty =
                RectF(
                    actualRect.left + srcDirty.left * scaleToX,
                    actualRect.top + srcDirty.top * scaleToY,
                    actualRect.left + srcDirty.right * scaleToX,
                    actualRect.top + srcDirty.bottom * scaleToY,
                )
            canvas.drawBitmap(renderedBitmap, srcDirty, dstDirty, bitmapPaint)
        }
        lastSurfaceW = surfaceW
        lastSurfaceH = surfaceH
        lastContentRect.set(contentRect)
        surfaceEmpty = false
    }

    private fun postSurfaceCanvas(
        holder: android.view.SurfaceHolder,
        draw: (Canvas) -> Unit,
    ) {
        val canvas =
            try {
                holder.lockCanvas()
            } catch (_: Exception) {
                null
            } ?: return
        try {
            draw(canvas)
        } finally {
            try {
                holder.unlockCanvasAndPost(canvas)
            } catch (_: Exception) {
                // 表面销毁竞态下忽略提交异常。
            }
        }
    }

    private fun computeCappedAssRenderSize(
        contentRect: RectF,
        surfaceW: Int,
        surfaceH: Int,
    ): Pair<Int, Int> {
        val rawW = contentRect.width().coerceAtLeast(1f)
        val rawH = contentRect.height().coerceAtLeast(1f)
        val cap = maxOf(surfaceW, surfaceH, 1920).coerceAtMost(MAX_ASS_RENDER_DIM).toFloat()
        val maxSide = maxOf(rawW, rawH)
        val factor = if (maxSide > cap) cap / maxSide else 1f
        return (rawW * factor).roundToInt().coerceAtLeast(1) to (rawH * factor).roundToInt().coerceAtLeast(1)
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
        var nextPlainBottomY: Float? = null
        for (cue in payload.activeCues) {
            if (cue.format == SubtitleFormatKind.ASS_SSA) {
                fallbackAssDrawer.drawAssCue(canvas, contentRect, playResX, playResY, cue, payload.sampleTimeUs)
            } else {
                nextPlainBottomY = drawPlainTextCue(canvas, contentRect, cue, payload.settings, nextPlainBottomY)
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
        previousTopY: Float?,
    ): Float? {
        val fullText = cue.spans.joinToString("") { it.text }.trim()
        if (fullText.isEmpty()) return previousTopY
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
        val maxAllowedWidth = (visibleRect.width() * PLAIN_TEXT_MAX_WIDTH_RATIO).coerceAtLeast(textSize)
        val lines = wrapPlainTextLines(fullText, fillPaint, maxAllowedWidth)
        val fm = fillPaint.fontMetrics
        val lineHeight = (fm.descent - fm.ascent) * LINE_SPACING_MULTIPLIER
        val totalHeight = lineHeight * lines.size
        val maxWidth = lines.maxOfOrNull { fillPaint.measureText(it) } ?: 0f
        val centerX = visibleRect.centerX()
        val stackGap = textSize * PLAIN_TEXT_STACK_GAP_RATIO
        val bottomY =
            if (previousTopY != null) {
                previousTopY - stackGap
            } else {
                visibleRect.bottom - visibleRect.height() * PLAIN_TEXT_BOTTOM_MARGIN_RATIO
            }
        val topY = bottomY - totalHeight

        val boxAlpha =
            when (settings.backgroundStyle) {
                SubtitleBackgroundStyle.NONE -> 0
                SubtitleBackgroundStyle.SEMI_TRANSPARENT_BOX -> SEMI_TRANSPARENT_ALPHA
                SubtitleBackgroundStyle.OPAQUE_BOX -> OPAQUE_ALPHA
            }
        val pad = if (boxAlpha > 0) textSize * PLAIN_TEXT_BOX_PADDING_RATIO else 0f
        if (boxAlpha > 0) {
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
        return topY - pad
    }

    private fun wrapPlainTextLines(
        text: String,
        paint: Paint,
        maxWidth: Float,
    ): List<String> =
        buildList {
            for (paragraph in text.lines()) {
                if (paragraph.isEmpty() || paint.measureText(paragraph) <= maxWidth) {
                    add(paragraph)
                    continue
                }
                var start = 0
                while (start < paragraph.length) {
                    val count = paint.breakText(paragraph, start, paragraph.length, true, maxWidth, null).coerceAtLeast(1)
                    var end = start + count
                    if (end < paragraph.length) {
                        val lastSpace = paragraph.lastIndexOf(' ', end - 1)
                        if (lastSpace > start) {
                            end = lastSpace
                        }
                    }
                    add(paragraph.substring(start, end).trimEnd())
                    start = if (end < paragraph.length && paragraph[end] == ' ') end + 1 else end
                }
            }
        }
}

/**
 * 在纯 JVM 测试或原生 `libass` 不可用时使用的 Canvas ASS/SSA 兜底绘制器。
 *
 * @param fillPaint 复用的填充画笔。
 * @param strokePaint 复用的描边画笔。
 * @param boxPaint 复用的不透明背景框画笔。
 */
private class FallbackCanvasAssDrawer(
    private val fillPaint: Paint,
    private val strokePaint: Paint,
    private val boxPaint: Paint,
) {
    fun drawAssCue(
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
}

/**
 * 封装单次原生 `libass` 帧渲染的输出状态、位图引用与脏矩形边界。
 *
 * @property status [LibassBridge.RENDER_UNCHANGED]、[LibassBridge.RENDER_EMPTY] 或 [LibassBridge.RENDER_DRAWN]。
 * @property bitmap 已绘制预乘像素的可复用位图引用，未绘制时为空。
 * @property bounds 长度为 4 的有效像素边界数组 `[minX, minY, maxX, maxY]`。
 */
internal class LibassRenderResult(
    val status: Int,
    val bitmap: Bitmap?,
    val bounds: IntArray,
)

/**
 * 在单一共享 [LibassTrackSync] 会话上同时支撑实时 `SurfaceView` 复用位图渲染与暂停/逐帧一次性位图渲染，
 * 避免双原生会话造成的字体与轨道内存翻倍，同时严格隔离两类位图的脏矩形擦除与重绘状态。
 *
 * 实时复用位图独立维护 [reusableDirtyTop] / [reusableDirtyBottom] / [reusableTargetDirty]：
 * - `renderReusable` 返回 `RENDER_EMPTY` 时保留旧脏区，待下次 `RENDER_DRAWN` 时精确擦除；
 * - `renderIntoFreshBitmap` 置位 `reusableTargetDirty = true` 且绝不修改复用位图脏区，防止跨位图污染与漏绘；
 * - 通过 [lifecycleGeneration] 与 [closed] 拒绝锁外 `prewarm` 在会话重置或关闭后提交过期数据，防止原生会话泄漏。
 *
 * @param systemFonts 获取当前会话可用的系统字体。
 * @param ops 原生会话操作接口，单元测试可替换为记录替身。
 * @param windowBudget 磁盘索引 ASS 窗口事件数与字节预算，默认使用 [AssWindowBudget.DEFAULT]。
 */
internal class SharedLibassSession(
    systemFonts: () -> LibassSystemFontConfig,
    ops: LibassSessionOps = NativeLibassSessionOps,
    windowBudget: AssWindowBudget = AssWindowBudget.DEFAULT,
) : Closeable {
    private val lock = Any()
    private val track = LibassTrackSync(systemFonts, ops, windowBudget)
    private var reusableBitmap: Bitmap? = null
    private var reusableDirtyTop: Int = 0
    private var reusableDirtyBottom: Int = 0
    private var reusableTargetDirty: Boolean = true
    private var lifecycleGeneration: Long = 0L
    private var closed: Boolean = false
    private val dirtyBounds = IntArray(BOUNDS_ARRAY_SIZE)

    /** 切换媒体或停止播放时递增生命周期代数并清空原生字体、轨道状态与复用位图。 */
    fun resetTrackAndFonts() {
        synchronized(lock) {
            if (closed) return
            lifecycleGeneration++
            track.reset()
            reusableBitmap?.recycle()
            reusableBitmap = null
            reusableDirtyTop = 0
            reusableDirtyBottom = 0
            reusableTargetDirty = true
        }
    }

    /**
     * 检查磁盘索引化 ASS 轨道在 [timeMs] 与容器字体版本 [fontsGen] 下是否需要后台预热或重载。
     *
     * @param document 当前字幕文档。
     * @param timeMs 当前采样时刻，单位毫秒。
     * @param fontsGen 当前容器字体版本号。
     * @return 会话未关闭且需要预热或字体重载时返回真。
     */
    fun needsPrewarm(
        document: SubtitleDocument,
        timeMs: Long,
        fontsGen: Long = 0L,
    ): Boolean =
        synchronized(lock) {
            if (closed) false else track.needsPrewarm(document, timeMs, fontsGen)
        }

    /**
     * 规划磁盘索引化 ASS 轨道在 [timeMs] 与容器字体版本 [fontsGen] 下的预计覆盖时间区间，供在途预热复用判定。
     *
     * @param document 当前字幕文档。
     * @param timeMs 目标采样时刻，单位毫秒。
     * @param fontsGen 当前容器字体版本号。
     * @return 预计覆盖区间，会话已关闭或非磁盘索引 ASS 时返回空。
     */
    fun planTargetCoverageBounds(
        document: SubtitleDocument,
        timeMs: Long,
        fontsGen: Long = 0L,
    ): IndexedWindowBounds? =
        synchronized(lock) {
            if (closed) null else track.planTargetCoverageBounds(document, timeMs, fontsGen)
        }

    /**
     * 在锁外执行磁盘读取与 `[Fonts]` 解码，再在锁内校验生命周期代数一致且未关闭后提交至原生 `libass`。
     *
     * @param document 待预热的字幕文档。
     * @param fonts 容器内封字体附件列表。
     * @param fontsGen 容器字体版本号。
     * @param timeMs 目标采样时刻，单位毫秒。
     * @param onAfterDiskLoad 磁盘预读结束后、第二次加锁提交前执行的回调，供单测确定性注入并发重置或关闭。
     * @param isCancelled 协作式取消检查回调，可在读盘中途或提交前提前放弃过期预热。
     * @return 本次预热实际向原生会话提交了窗口或内封字体时返回真。
     */
    @Suppress("LongParameterList") // 传递锁外预热所需的文档、字体版本、取消检查与测试注入钩子。
    fun prewarm(
        document: SubtitleDocument,
        fonts: List<EmbeddedFontAttachment>,
        fontsGen: Long,
        timeMs: Long,
        onAfterDiskLoad: () -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        val startGen: Long
        val plan: IndexedWindowLoadPlan?
        val decodeScriptFonts: Boolean
        synchronized(lock) {
            if (closed || isCancelled()) return false
            startGen = lifecycleGeneration
            plan = track.planIndexedWindowLoad(document, timeMs, fontsGen)
            decodeScriptFonts = track.needsScriptFontDecode(document, fontsGen)
        }
        val scriptFonts = if (decodeScriptFonts && !isCancelled()) document.indexedAssTrack?.decodeEmbeddedFonts() else null
        val preloadedWindow =
            if (plan != null && !isCancelled()) {
                val batches = plan.track.loadChunksAsBatches(plan.eventIds, track.windowBudget, isCancelled)
                if (batches == null || isCancelled()) null else PreloadedAssWindow(plan, batches)
            } else {
                null
            }
        onAfterDiskLoad()
        if (isCancelled() || (preloadedWindow == null && scriptFonts == null)) return false
        return synchronized(lock) {
            if (closed || lifecycleGeneration != startGen || isCancelled()) {
                false
            } else {
                val prepared =
                    track.prepare(
                        document = document,
                        fonts = fonts,
                        fontsGen = fontsGen,
                        timeMs = timeMs,
                        preloadedWindow = preloadedWindow,
                        preloadedScriptFonts = scriptFonts,
                        allowDiskIo = false,
                    )
                if (prepared != null) {
                    reusableTargetDirty = true
                    true
                } else {
                    false
                }
            }
        }
    }

    /** 永久关闭共享会话并释放原生资源，后续一切渲染与滞后预热提交均会被安全拒绝。 */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            lifecycleGeneration++
            track.release()
            reusableBitmap?.recycle()
            reusableBitmap = null
            reusableDirtyTop = 0
            reusableDirtyBottom = 0
            reusableTargetDirty = true
        }
    }

    /**
     * 在共享会话的复用离屏位图上执行一次实时 `libass` 帧渲染。
     *
     * @param document 当前 ASS/SSA 字幕文档。
     * @param fonts 容器内封字体附件。
     * @param fontsGen 容器字体版本号。
     * @param timeMs 采样时刻，单位毫秒。
     * @param frameW 目标画布宽度，单位像素。
     * @param frameH 目标画布高度，单位像素。
     * @param storageW 视频原始存储显示宽度。
     * @param storageH 视频原始存储显示高度。
     * @param forceRedraw 是否强制重绘。
     * @param allowDiskIo 是否允许本次渲染同步执行磁盘读取；实时主线程渲染须为 `false`，窗口未预热时返回 `RENDER_EMPTY`。
     * @return 渲染状态、复用位图引用与脏矩形边界；会话已关闭或未预热时返回 `RENDER_EMPTY`。
     */
    @Suppress("LongParameterList") // 集中同步字体、轨道与目标帧尺寸至原生 libass 复用缓冲。
    fun renderReusable(
        document: SubtitleDocument,
        fonts: List<EmbeddedFontAttachment>,
        fontsGen: Long,
        timeMs: Long,
        frameW: Int,
        frameH: Int,
        storageW: Int,
        storageH: Int,
        forceRedraw: Boolean,
        allowDiskIo: Boolean = false,
    ): LibassRenderResult {
        synchronized(lock) {
            if (closed) return LibassRenderResult(LibassBridge.RENDER_EMPTY, null, dirtyBounds)
            val prepared = track.prepare(document, fonts, fontsGen, timeMs, allowDiskIo = allowDiskIo)
                ?: return LibassRenderResult(LibassBridge.RENDER_EMPTY, null, dirtyBounds)
            val (bitmap, fresh) = ensureReusableBitmap(frameW, frameH)
            if (fresh) {
                reusableDirtyTop = 0
                reusableDirtyBottom = 0
                reusableTargetDirty = true
            }
            val effectiveForce = forceRedraw || prepared.forceRedraw || reusableTargetDirty
            val status =
                LibassBridge.renderFrame(
                    handle = prepared.handle,
                    timeMs = timeMs,
                    frameWidth = frameW,
                    frameHeight = frameH,
                    storageWidth = storageW,
                    storageHeight = storageH,
                    forceRedraw = effectiveForce,
                    bitmap = bitmap,
                    outBounds = dirtyBounds,
                    clearTop = if (fresh) 0 else reusableDirtyTop,
                    clearBottom = if (fresh) 0 else reusableDirtyBottom,
                    fullClearBitmap = false,
                )
            if (status == LibassBridge.RENDER_DRAWN) {
                reusableDirtyTop = dirtyBounds[BOUNDS_TOP_INDEX]
                reusableDirtyBottom = dirtyBounds[BOUNDS_BOTTOM_INDEX]
                reusableTargetDirty = false
            }
            return LibassRenderResult(status, bitmap.takeIf { status == LibassBridge.RENDER_DRAWN }, dirtyBounds)
        }
    }

    /**
     * 在一次性新建透明位图上执行暂停或逐帧离屏渲染，置位 [reusableTargetDirty] 且不修改复用位图脏区。
     *
     * @param document 当前 ASS/SSA 字幕文档。
     * @param fonts 容器内封字体附件。
     * @param fontsGen 容器字体版本号。
     * @param timeMs 采样时刻，单位毫秒。
     * @param frameW 目标位图宽度，单位像素。
     * @param frameH 目标位图高度，单位像素。
     * @param storageW 视频原始存储显示宽度。
     * @param storageH 视频原始存储显示高度。
     * @param targetBitmap 一次性新建的可变目标位图。
     * @param outBounds 长度为 4 的输出边界数组。
     * @return 原生渲染状态码；会话已关闭时返回 `RENDER_EMPTY`。
     */
    @Suppress("LongParameterList") // 供暂停与逐帧一次性透明位图渲染复用同一原生 libass 会话。
    fun renderIntoFreshBitmap(
        document: SubtitleDocument,
        fonts: List<EmbeddedFontAttachment>,
        fontsGen: Long,
        timeMs: Long,
        frameW: Int,
        frameH: Int,
        storageW: Int,
        storageH: Int,
        targetBitmap: Bitmap,
        outBounds: IntArray,
    ): Int {
        synchronized(lock) {
            if (closed) return LibassBridge.RENDER_EMPTY
            // 渲染到一次性暂停位图会推进 ASS_Renderer 的帧变更检测状态，必须强制下次实时复用渲染重绘且不改复用脏区。
            reusableTargetDirty = true
            val prepared = track.prepare(document, fonts, fontsGen, timeMs) ?: return LibassBridge.RENDER_EMPTY
            return LibassBridge.renderFrame(
                handle = prepared.handle,
                timeMs = timeMs,
                frameWidth = frameW,
                frameHeight = frameH,
                storageWidth = storageW,
                storageHeight = storageH,
                forceRedraw = true,
                bitmap = targetBitmap,
                outBounds = outBounds,
                clearTop = 0,
                clearBottom = 0,
                fullClearBitmap = false,
            )
        }
    }

    private fun ensureReusableBitmap(
        width: Int,
        height: Int,
    ): Pair<Bitmap, Boolean> {
        val existing = reusableBitmap
        if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
            return existing to false
        }
        existing?.recycle()
        val created = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        reusableBitmap = created
        return created to true
    }
}
