package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceView
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegLibrary
import com.unscientificjszhai.justplayer.player.ffmpeg.YuvPlaneUploadMode
import com.unscientificjszhai.justplayer.player.ffmpeg.YuvTextureUploadState
import com.unscientificjszhai.justplayer.player.plugin.ValidatedPluginVideoFrame
import com.unscientificjszhai.justplayer.player.plugin.ValidatedYuvPlaneLayout
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

private const val GL_THREAD_TIMEOUT_MS = 1_500L
private const val GL_DRAIN_TIMEOUT_MS = 100L
private const val EGL_CREATE_MAX_ATTEMPTS = 5
private const val EGL_CREATE_RETRY_DELAY_MS = 10L
private const val PBUFFER_SIDE_PX = 1
private const val FLOATS_PER_VERTEX = 4
private const val STRIDE_BYTES = FLOATS_PER_VERTEX * Float.SIZE_BYTES
private const val MATRIX_SIZE = 16
private const val EGL_OPENGL_ES2_BIT_VALUE = 4
private const val DIRECT_BACKDROP_LAYER_Z = 0
private const val DIRECT_VIDEO_LAYER_Z = 1
private const val QUAD_VERTEX_COUNT = 4
private const val MIN_VIDEO_ZOOM = 0.25f
private const val MAX_VIDEO_ZOOM = 4.0f
private const val YUV_PLANE_COUNT = 3
private const val YUV_TEXTURE_UNIT_Y = 0
private const val YUV_TEXTURE_UNIT_U = 1
private const val YUV_TEXTURE_UNIT_V = 2
private const val UNPACK_ALIGNMENT_BYTE = 1
private const val MIN_VALID_RATIO = 1e-4f
private const val HALF_TEXEL_OFFSET = 0.5f
private const val FLAG_THRESHOLD = 0.5f
private const val BIT_DEPTH_MAX_8 = 255f
private const val BIT_DEPTH_MAX_10 = 1023f
private const val BIT_DEPTH_MAX_16 = 65535f
private const val SHIFT_DIVISOR_8BIT = 256f
private const val CHROMA_CENTER_8BIT = 128f
private const val LIMITED_Y_MIN_8BIT = 16f
private const val LIMITED_Y_SPAN_8BIT = 219f
private const val LIMITED_UV_SPAN_8BIT = 224f
private const val SYNC_TASK_PENDING = 0
private const val SYNC_TASK_RUNNING = 1
private const val SYNC_TASK_CANCELLED = 2

/**
 * 描述 OpenGL ES 2 YUV 软解帧上传与渲染调用的执行结果。
 *
 * 用于明确区分「渲染管线暂未就绪（帧未被消费，调用方可保留重试）」与「已尝试上传/绘制但失败（调用方应丢弃该帧）」。
 */
internal enum class YuvFrameRenderResult {
    /** 纹理上传并成功交换显示缓冲。 */
    RENDERED,

    /** OpenGL 窗口尚未就绪或上传任务在进入 GL 线程前已被取消，原始帧未被消费。 */
    NOT_READY,

    /** 上传回调已执行但纹理上传或绘制失败，调用方应释放当前帧避免管线阻塞。 */
    FAILED,
}

/**
 * YUV 软解帧的色彩空间转换矩阵类型。
 *
 * @property code 与 FFmpeg JNI 约定一致的色彩矩阵编码值。
 */
internal enum class YuvColorMatrix(val code: Int) {
    /** ITU-R BT.601（标清视频）。 */
    BT601(GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT601),

    /** ITU-R BT.709（高清 SDR 视频）。 */
    BT709(GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT709),

    /** ITU-R BT.2020 NCL（超高清与 HDR 视频）。 */
    BT2020(GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT2020),
}

/**
 * YUV 软解帧的光电传递特性（EOTF）。
 *
 * @property code 与 FFmpeg JNI 约定一致的传递函数编码值。
 */
internal enum class YuvTransferFunction(val code: Int) {
    /** 标准动态范围（SDR），无需 GPU 色调映射。 */
    SDR(GlVideoSurfaceManager.YUV_TRANSFER_SDR),

    /** HDR10 PQ（SMPTE ST.2084），在 GPU 内执行 PQ EOTF 与色调映射。 */
    PQ(GlVideoSurfaceManager.YUV_TRANSFER_PQ),

    /** HLG（ARIB STD-B67），在 GPU 内执行 HLG EOTF 与色调映射。 */
    HLG(GlVideoSurfaceManager.YUV_TRANSFER_HLG),
}

/**
 * YUV 三平面行步长对齐裁剪与线性滤波安全边界参数。
 *
 * @property validRatioY Y 平面水平有效宽比例（`width / textureWidthY`），钳制在 `(0, 1]`。
 * @property validRatioUV U/V 平面水平有效宽比例（`chromaWidth / textureWidthUV`），钳制在 `(0, 1]`。
 * @property maxCoordY Y 平面采样最大安全 U 坐标，避免线性滤波混入步长填充字节。
 * @property maxCoordUV U/V 平面采样最大安全 U 坐标，避免线性滤波混入步长填充字节。
 */
internal data class YuvPlaneCropParams(
    val validRatioY: Float,
    val validRatioUV: Float,
    val maxCoordY: Float,
    val maxCoordUV: Float,
)

/**
 * YUV 信号范围归一化参数（`normalized = (raw - offset) * scale`）。
 *
 * @property yOffset Y 分量黑电平偏移量。
 * @property yScale Y 分量有效动态范围缩放系数。
 * @property uvOffset Cb/Cr 分量中性灰偏移量。
 * @property uvScale Cb/Cr 分量有效动态范围缩放系数。
 */
internal data class YuvRangeParams(
    val yOffset: Float,
    val yScale: Float,
    val uvOffset: Float,
    val uvScale: Float,
)

/**
 * 描述单个 YUV 平面在归一化纹理坐标系下的精确矩形裁剪与半像素安全钳制范围。
 *
 * @property originU 裁剪区左边界在纹理 U 轴的归一化起点。
 * @property originV 裁剪区上边界在纹理 V 轴的归一化起点。
 * @property spanU 裁剪区宽度在纹理 U 轴的归一化跨度。
 * @property spanV 裁剪区高度在纹理 V 轴的归一化跨度。
 * @property minU 线性滤波安全最小 U 坐标（防止向左侧被裁剪像素渗色）。
 * @property minV 线性滤波安全最小 V 坐标（防止向上侧被裁剪像素渗色）。
 * @property maxU 线性滤波安全最大 U 坐标（防止向右采样到行步长填充字节）。
 * @property maxV 线性滤波安全最大 V 坐标（防止向下采样到被裁剪像素）。
 */
internal data class YuvSinglePlaneCropRect(
    val originU: Float,
    val originV: Float,
    val spanU: Float,
    val spanV: Float,
    val minU: Float,
    val minV: Float,
    val maxU: Float,
    val maxV: Float,
)

/**
 * 聚合 Y、U、V 三平面独立裁剪坐标与步长安全边界参数（支持非零 `cropLeft/cropTop`、奇数宽高裁剪与不等 `strideU/strideV`）。
 *
 * @property y Y 亮度平面裁剪参数。
 * @property u U 色度平面裁剪参数。
 * @property v V 色度平面裁剪参数。
 */
internal data class YuvTriPlaneCropRect(
    val y: YuvSinglePlaneCropRect,
    val u: YuvSinglePlaneCropRect,
    val v: YuvSinglePlaneCropRect,
)

/**
 * 解析并钳制后的单帧 YUV OpenGL ES 2 着色器渲染参数。
 *
 * @property crop Y 与 U/V 平面行步长有效采样裁剪参数。
 * @property is16BitLe 是否为 10/12-bit 小端 `GL_LUMINANCE_ALPHA` 平面格式；为假表示 8-bit `GL_LUMINANCE`。
 * @property bitDepthMax 像素位深最大整数值（`255f` / `1023f` / `4095f`）。
 * @property colorMatrix YCbCr 转 RGB 色彩空间矩阵类型。
 * @property isFullRange 是否为 Full Range，为假表示 Limited Range。
 * @property transfer 光电传递特性（SDR / PQ / HLG）。
 * @property frameSize 当前帧有效像素宽高（未知时为 0×0）。
 * @property customTriPlaneCrop 可选的三平面独立裁剪矩形（非空时着色器启用精确左/上/奇数裁剪及独立 U/V 步长采样）。
 */
internal data class YuvFrameShaderParams(
    val crop: YuvPlaneCropParams,
    val is16BitLe: Boolean,
    val bitDepthMax: Float,
    val colorMatrix: YuvColorMatrix,
    val isFullRange: Boolean,
    val transfer: YuvTransferFunction,
    val frameSize: PixelDimensions,
    val customTriPlaneCrop: YuvTriPlaneCropRect? = null,
) {
    /** 按位深与信号范围预计算的 Y/UV 归一化偏移与缩放系数。 */
    val rangeParams: YuvRangeParams = GlVideoSurfaceManager.computeYuvRangeParams(bitDepthMax, isFullRange)
}

/**
 * 管理视频输出表面，在不修改外部 `videoView` 布局尺寸的前提下，实现全部六种 [VideoScaleMode]
 * 画幅缩放、黑边清屏以及 OpenGL ES 2 / Android Surface 直出两种后端切换。
 *
 * - `useOpenGl = true`：在专用 EGL/GLES2 渲染线程同时支持硬解 `SurfaceTexture`（OES 纹理）与
 *   FFmpeg 软解 8-bit/10-bit/12-bit YUV 三平面 2D 纹理双管线融合渲染，复用统一视口矩形计算与
 *   BT.601/BT.709/BT.2020 色彩矩阵及 PQ/HLG → sRGB 色调映射。
 * - `useOpenGl = false`：通过子 `SurfaceControl` 图层与 `setGeometry` 缩放，保留 HDR10 直通输出。
 *
 * @param useOpenGl 是否启用 OpenGL ES 2 渲染后端。
 * @param onFirstFrameRendered OpenGL 后端首次向目标窗口提交有效视频帧时的可选回调。
 * @param onDecoderSurfaceChanged 提供给播放器的解码输入 `Surface` 变化时的回调（主线程或调用方线程）。
 */
@Suppress("TooManyFunctions") // 集中管理 EGL/GLES2 与 SurfaceControl 双渲染后端生命周期。
internal class GlVideoSurfaceManager(
    private val useOpenGl: Boolean,
    private val onFirstFrameRendered: (() -> Unit)? = null,
    private val onDecoderSurfaceChanged: (Surface?) -> Unit,
) : Closeable {
    private val renderedFrames = AtomicLong(0L)
    private val lock = Any()

    @Volatile
    private var closed = false

    @Volatile
    private var videoWidth = 0

    @Volatile
    private var videoHeight = 0

    @Volatile
    private var bufferWidth = 0

    @Volatile
    private var bufferHeight = 0

    @Volatile
    private var scaleMode = VideoScaleMode.BEST_FIT

    @Volatile
    private var videoZoom = 1f

    @Volatile
    private var toneMapHdrInShader = false

    private var targetView: SurfaceView? = null
    private var currentDecoderSurface: Surface? = null

    // OpenGL ES 2 后端状态（仅在 glThread 上读写，延迟初始化避免直出模式与 JVM 单测触碰 EGL14）
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private val eglSession = EglWindowSession()
    private var program = 0
    private var oesTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val yuvPipeline = GlYuvPipeline()
    private var activeContentSource = ActiveContentSource.NONE
    private var hasReceivedFrame = false
    private var glSurfaceWidth = 0
    private var glSurfaceHeight = 0
    private val stMatrix = FloatArray(MATRIX_SIZE)
    private var vertexBuffer: FloatBuffer? = null

    // Android SurfaceControl 直出后端状态
    private val directLayers = DirectSurfaceLayers()

    /** 返回当前实例是否处于 OpenGL ES 2 渲染后端模式。 */
    val isOpenGlEnabled: Boolean
        get() = useOpenGl

    /** 返回本表面管理器向屏幕提交的累计视频帧数（OpenGL 后端精确递增）。 */
    val renderedFrameCount: Long
        get() = renderedFrames.get()

    /** 返回当前供给视频解码器的输入 [Surface]，未就绪时为空。 */
    val decoderSurface: Surface?
        get() = synchronized(lock) { currentDecoderSurface }

    /**
     * 绑定目标视频 `SurfaceView` 并创建对应的解码输出表面。
     *
     * @param view 宿主页面的视频 `SurfaceView`。
     */
    fun attach(view: SurfaceView) {
        synchronized(lock) {
            if (closed) return
            targetView = view
        }
        val holderSurface = view.holder.surface
        if (holderSurface != null && holderSurface.isValid) {
            val frame = view.holder.surfaceFrame
            val width = frame.width().takeIf { it > 0 } ?: view.width.coerceAtLeast(1)
            val height = frame.height().takeIf { it > 0 } ?: view.height.coerceAtLeast(1)
            onTargetSurfaceReady(view, width, height)
        } else if (useOpenGl) {
            ensureGlThread()
            runOnGlSync { ensureDecoderSurfaceLocked() }
        }
    }

    /**
     * 在宿主 `SurfaceHolder.Callback.surfaceCreated` / `surfaceChanged` 时更新渲染目标。
     *
     * @param view 宿主视频视图。
     * @param width 表面像素宽度。
     * @param height 表面像素高度。
     */
    fun onTargetSurfaceReady(
        view: SurfaceView,
        width: Int,
        height: Int,
    ) {
        if (closed || width <= 0 || height <= 0) return
        synchronized(lock) { targetView = view }
        if (useOpenGl) {
            ensureGlThread()
            val surface = view.holder.surface
            if (!surface.isValid) return
            runOnGlSync {
                setupEglWindowLocked(surface, width, height)
                if (hasReceivedFrame) {
                    if (renderCurrentFrameLocked()) {
                        markFrameRendered()
                    }
                } else {
                    clearWindowBlackLocked()
                }
            }
        } else {
            directLayers.setup(
                view = view,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
                bufferWidth = bufferWidth,
                bufferHeight = bufferHeight,
                scaleMode = scaleMode,
                videoZoom = videoZoom,
                onSurfaceCreated = { surface ->
                    synchronized(lock) { currentDecoderSurface = surface }
                    onDecoderSurfaceChanged(surface)
                },
            )
        }
    }

    /** 宿主 `SurfaceView` 表面销毁时释放窗口表面，避免解码器向失效窗口提交缓冲区。 */
    fun onTargetSurfaceDestroyed() {
        if (useOpenGl) {
            val handler = synchronized(lock) { glHandler } ?: return
            val latch = CountDownLatch(1)
            if (handler.post {
                    try {
                        eglSession.destroyWindowOnly()
                    } finally {
                        latch.countDown()
                    }
                }
            ) {
                latch.await(GL_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
        } else {
            releaseDirectLayersLocked()
        }
    }

    /**
     * 更新视频显示宽高与解码缓冲区宽高并立即重算画幅几何。
     *
     * @param width 计入像素比与旋转后的视频显示宽度。
     * @param height 计入像素比与旋转后的视频显示高度。
     * @param bufferWidth 解码旋转后的缓冲区像素宽度，直出模式用于 `setGeometry` 源裁剪。
     * @param bufferHeight 解码旋转后的缓冲区像素高度，直出模式用于 `setGeometry` 源裁剪。
     */
    fun updateVideoSize(
        width: Int,
        height: Int,
        bufferWidth: Int = width,
        bufferHeight: Int = height,
    ) {
        if (width <= 0 || height <= 0) return
        val resolvedBufW = bufferWidth.takeIf { it > 0 } ?: width
        val resolvedBufH = bufferHeight.takeIf { it > 0 } ?: height
        if (videoWidth == width && videoHeight == height &&
            this.bufferWidth == resolvedBufW && this.bufferHeight == resolvedBufH
        ) {
            return
        }
        videoWidth = width
        videoHeight = height
        this.bufferWidth = resolvedBufW
        this.bufferHeight = resolvedBufH
        requestRelayout()
    }

    /**
     * 更新视频缩放模式并立即刷新输出画幅。
     *
     * @param mode 目标画面缩放方式。
     */
    fun updateScaleMode(mode: VideoScaleMode) {
        if (scaleMode == mode) return
        scaleMode = mode
        requestRelayout()
    }

    /**
     * 更新视频画面的自由缩放倍率并立即重算输出画幅。
     *
     * @param zoom 目标缩放倍率，自动限幅在 0.25× 至 4.0×。
     */
    fun updateZoom(zoom: Float) {
        val clamped = zoom.coerceIn(MIN_VIDEO_ZOOM, MAX_VIDEO_ZOOM)
        if (videoZoom == clamped) return
        videoZoom = clamped
        requestRelayout()
    }

    /**
     * 控制 OpenGL 片元着色器是否执行 HDR10 → SDR 色调映射。
     * 仅在硬解输出 HDR10 至 SDR 屏幕时开启，避免 FFmpeg 软解已色调映射后的二次压缩。
     *
     * @param enabled 是否启用着色器色调映射。
     */
    fun setShaderToneMappingEnabled(enabled: Boolean) {
        if (toneMapHdrInShader == enabled) return
        toneMapHdrInShader = enabled
        requestRelayout()
    }

    /** 宿主视图布局尺寸变更时重新计算绘制视口或图层几何。 */
    fun requestRelayout() {
        if (closed) return
        if (useOpenGl) {
            val view = synchronized(lock) { targetView }
            if (view != null && view.holder.surface.isValid) {
                val frame = view.holder.surfaceFrame
                val w = frame.width().takeIf { it > 0 } ?: view.width
                val h = frame.height().takeIf { it > 0 } ?: view.height
                if (w > 0 && h > 0) {
                    currentGlHandler()?.post {
                        glSurfaceWidth = w
                        glSurfaceHeight = h
                        if (hasReceivedFrame && eglSession.hasWindow) {
                            renderCurrentFrameLocked()
                        }
                    }
                }
            }
        } else {
            val view = synchronized(lock) { targetView } ?: return
            directLayers.layout(view, videoWidth, videoHeight, bufferWidth, bufferHeight, scaleMode, videoZoom)
        }
    }

    /** 等待 GL 渲染线程上已排队的帧绘制任务全部提交完毕，用于暂停前确保屏幕上画面稳定。 */
    fun drainPendingDraws() {
        if (!useOpenGl || closed) return
        val handler = currentGlHandler() ?: return
        val latch = CountDownLatch(1)
        if (handler.post { latch.countDown() }) {
            latch.await(GL_DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * 在 OpenGL ES 2 线程上同步上传一帧软解 YUV 三平面并立即渲染至当前目标窗口。
     *
     * 若未启用 OpenGL 管线、实例已关闭、EGL 窗口尚未就绪，或同步等待超时且任务尚未开始，
     * 则安全取消任务并返回 [YuvFrameRenderResult.NOT_READY]；若任务已在 GL 线程进入上传阶段，
     * 即使等待超时或线程被中断也会阻塞至 GL 线程完全结束访问原生帧后再返回，杜绝悬空内存读取。
     *
     * @param uploader 在 GL 线程执行三平面纹理上传的回调，依次接收 `(texY, texU, texV, outParams)`。
     * @return 本次软解帧上传与渲染的精确结果状态。
     */
    fun renderYuvFrame(
        uploader: (texY: Int, texU: Int, texV: Int, outParams: FloatArray) -> Boolean,
    ): YuvFrameRenderResult =
        renderYuvFrameWithUploadState { texY, texU, texV, outParams, _ ->
            uploader(texY, texU, texV, outParams)
        }

    /**
     * 在 OpenGL ES 2 线程上同步上传一帧软解 YUV 三平面并传入与纹理池绑定的 [YuvTextureUploadState]，
     * 供调用方在纹理规格未变化时直接复用 `glTexSubImage2D`。
     *
     * @param uploader 在 GL 线程执行三平面纹理上传的回调，依次接收 `(texY, texU, texV, outParams, uploadState)`。
     * @return 本次软解帧上传与渲染的精确结果状态。
     */
    fun renderYuvFrameWithUploadState(
        uploader: (
            texY: Int,
            texU: Int,
            texV: Int,
            outParams: FloatArray,
            uploadState: YuvTextureUploadState,
        ) -> Boolean,
    ): YuvFrameRenderResult {
        if (!useOpenGl || closed) return YuvFrameRenderResult.NOT_READY
        ensureGlThread()
        return runOnGlSyncResult(YuvFrameRenderResult.NOT_READY) {
            renderYuvFrameOnGlThreadLocked(uploader)
        }
    }

    /**
     * 在 OpenGL ES 2 线程上同步上传单帧经 64 位校验通过的插件 8-bit `YUV420P` 共享内存视频帧并渲染上屏。
     *
     * 复用与当前纹理池绑定的 [YuvTextureUploadState] 走 `glTexSubImage2D`，对非零裁剪区、奇数宽高、
     * 非紧密行步长与独立 U/V 步长按精确半像素边界采样；全程依托 [executeSyncTaskWithCancellation]
     * 确保返回前 GL 线程已完全退出对共享内存只读切片的访问，彻底消除悬空读取。
     *
     * @param frame 经 [com.unscientificjszhai.justplayer.player.plugin.PluginVideoFrameValidator] 校验通过的视频帧。
     * @return 本次渲染执行结果（`NOT_READY` 保留租约，`RENDERED`/`FAILED` 由调用方归还一次租约）。
     */
    fun renderPluginYuvFrame(frame: ValidatedPluginVideoFrame): YuvFrameRenderResult {
        if (!useOpenGl || closed) return YuvFrameRenderResult.NOT_READY
        ensureGlThread()
        return runOnGlSyncResult(YuvFrameRenderResult.NOT_READY) {
            renderPluginYuvFrameOnGlThreadLocked(frame)
        }
    }

    /** 解除视图绑定并销毁底层渲染管线与线程。 */
    override fun close() {
        val handlerToClose: Handler?
        val threadToQuit: HandlerThread?
        synchronized(lock) {
            if (closed) return
            closed = true
            targetView = null
            handlerToClose = glHandler
            threadToQuit = glThread
            glHandler = null
            glThread = null
        }
        onDecoderSurfaceChanged(null)
        if (useOpenGl) {
            if (handlerToClose != null) {
                val latch = CountDownLatch(1)
                if (handlerToClose.post {
                        try {
                            releaseAllGlResourcesLocked()
                        } finally {
                            latch.countDown()
                        }
                    }
                ) {
                    latch.await(GL_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
            }
            threadToQuit?.quitSafely()
        } else {
            releaseDirectLayersLocked()
        }
        synchronized(lock) { currentDecoderSurface = null }
    }

    private fun ensureGlThread() {
        synchronized(lock) {
            if (closed || glThread != null) return
            val thread = HandlerThread("JustPlayerGlVideo").apply { start() }
            glThread = thread
            glHandler = Handler(thread.looper)
        }
    }

    private fun currentGlHandler(): Handler? = synchronized(lock) { if (closed) null else glHandler }

    private fun runOnGlSync(block: () -> Unit) {
        val handler = currentGlHandler() ?: return
        val latch = CountDownLatch(1)
        val posted =
            handler.post {
                try {
                    block()
                } finally {
                    latch.countDown()
                }
            }
        if (!posted) return
        try {
            latch.await(GL_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun <T> runOnGlSyncResult(
        fallbackOnCancel: T,
        block: () -> T,
    ): T {
        val handler = currentGlHandler() ?: return fallbackOnCancel
        return executeSyncTaskWithCancellation(
            timeoutMs = GL_THREAD_TIMEOUT_MS,
            fallbackOnCancel = fallbackOnCancel,
            post = handler::post,
            cancel = handler::removeCallbacks,
            block = block,
        )
    }

    private fun ensureDecoderSurfaceLocked() {
        if (!eglSession.makeAnySurfaceCurrent()) return
        if (program == 0) {
            initGlPipelineLocked()
        }
        if (surfaceTexture == null) {
            createDecoderSurfaceTextureLocked()
        }
    }

    private fun setupEglWindowLocked(
        windowSurface: Surface,
        width: Int,
        height: Int,
    ) {
        if (!eglSession.attachWindow(windowSurface)) return
        glSurfaceWidth = width
        glSurfaceHeight = height
        ensureDecoderSurfaceLocked()
    }

    private fun initGlPipelineLocked() {
        program = linkGlProgram(OES_VERTEX_SHADER_SOURCE, OES_FRAGMENT_SHADER_SOURCE)

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        ensureVertexBufferLocked()
    }

    private fun ensureVertexBufferLocked() {
        if (vertexBuffer != null) return
        vertexBuffer =
            ByteBuffer
                .allocateDirect(QUAD_VERTICES.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(QUAD_VERTICES)
                    position(0)
                }
    }

    private fun renderYuvFrameOnGlThreadLocked(
        uploader: (
            texY: Int,
            texU: Int,
            texV: Int,
            outParams: FloatArray,
            uploadState: YuvTextureUploadState,
        ) -> Boolean,
    ): YuvFrameRenderResult {
        if (closed || !eglSession.makeWindowCurrent()) return YuvFrameRenderResult.NOT_READY
        ensureVertexBufferLocked()
        if (!yuvPipeline.uploadFrame(uploader)) return YuvFrameRenderResult.FAILED

        activeContentSource = ActiveContentSource.YUV
        hasReceivedFrame = true
        val rendered = renderCurrentFrameLocked()
        if (rendered) {
            markFrameRendered()
            return YuvFrameRenderResult.RENDERED
        }
        return YuvFrameRenderResult.FAILED
    }

    private fun renderPluginYuvFrameOnGlThreadLocked(frame: ValidatedPluginVideoFrame): YuvFrameRenderResult {
        if (closed || !eglSession.makeWindowCurrent()) return YuvFrameRenderResult.NOT_READY
        ensureVertexBufferLocked()
        if (!yuvPipeline.uploadPluginFrame(frame)) return YuvFrameRenderResult.FAILED

        activeContentSource = ActiveContentSource.YUV
        hasReceivedFrame = true
        val rendered = renderCurrentFrameLocked()
        if (rendered) {
            markFrameRendered()
            return YuvFrameRenderResult.RENDERED
        }
        return YuvFrameRenderResult.FAILED
    }

    private fun createDecoderSurfaceTextureLocked() {
        val texture = SurfaceTexture(oesTextureId)
        texture.setOnFrameAvailableListener(
            {
                if (closed) return@setOnFrameAvailableListener
                val hasWindow = eglSession.hasWindow
                if (!eglSession.makeAnySurfaceCurrent()) return@setOnFrameAvailableListener
                try {
                    texture.updateTexImage()
                    texture.getTransformMatrix(stMatrix)
                    activeContentSource = ActiveContentSource.OES
                    hasReceivedFrame = true
                    if (hasWindow && renderCurrentFrameLocked()) {
                        markFrameRendered()
                    }
                } catch (_: Exception) {
                    // 表面切换瞬间的更新异常忽略，等待下一帧。
                }
            },
            synchronized(lock) { glHandler },
        )
        surfaceTexture = texture
        val surface = Surface(texture)
        synchronized(lock) { currentDecoderSurface = surface }
        onDecoderSurfaceChanged(surface)
    }

    private fun markFrameRendered() {
        if (renderedFrames.incrementAndGet() == 1L) {
            onFirstFrameRendered?.invoke()
        }
    }

    private fun clearWindowBlackLocked() {
        if (!eglSession.makeWindowCurrent()) return
        GLES20.glViewport(0, 0, glSurfaceWidth.coerceAtLeast(1), glSurfaceHeight.coerceAtLeast(1))
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        eglSession.swapWindowBuffers()
    }

    private fun renderCurrentFrameLocked(): Boolean =
        when (activeContentSource) {
            ActiveContentSource.OES -> renderOesFrameLocked()
            ActiveContentSource.YUV -> renderYuvFrameLocked()
            ActiveContentSource.NONE -> false
        }

    private fun renderOesFrameLocked(): Boolean {
        if (program == 0 || !eglSession.makeWindowCurrent()) return false
        val sw = glSurfaceWidth.coerceAtLeast(1)
        val sh = glSurfaceHeight.coerceAtLeast(1)
        prepareViewportAndClearLocked(sw, sh, videoWidth, videoHeight)

        GLES20.glUseProgram(program)
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        val matLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        val toneLoc = GLES20.glGetUniformLocation(program, "uToneMap")
        val samplerLoc = GLES20.glGetUniformLocation(program, "uTexture")

        val vertices = vertexBuffer ?: return false
        bindQuadVertexAttributes(vertices, posLoc, texLoc)

        GLES20.glUniformMatrix4fv(matLoc, 1, false, stMatrix, 0)
        GLES20.glUniform1i(toneLoc, if (toneMapHdrInShader) 1 else 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(samplerLoc, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, QUAD_VERTEX_COUNT)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
        return eglSession.swapWindowBuffers()
    }

    private fun renderYuvFrameLocked(): Boolean {
        val params = yuvPipeline.lastParams ?: return false
        val vertices = vertexBuffer ?: return false
        if (!eglSession.makeWindowCurrent()) return false

        val sw = glSurfaceWidth.coerceAtLeast(1)
        val sh = glSurfaceHeight.coerceAtLeast(1)
        val effectiveVideoWidth = videoWidth.takeIf { it > 0 } ?: params.frameSize.width
        val effectiveVideoHeight = videoHeight.takeIf { it > 0 } ?: params.frameSize.height
        prepareViewportAndClearLocked(sw, sh, effectiveVideoWidth, effectiveVideoHeight)
        return yuvPipeline.draw(vertices) && eglSession.swapWindowBuffers()
    }

    private fun prepareViewportAndClearLocked(
        surfaceWidth: Int,
        surfaceHeight: Int,
        contentWidth: Int,
        contentHeight: Int,
    ) {
        GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val dst = computeDestinationRect(surfaceWidth, surfaceHeight, contentWidth, contentHeight, scaleMode, videoZoom)
        val glY = surfaceHeight - dst.bottom
        GLES20.glViewport(dst.left, glY, dst.width().coerceAtLeast(1), dst.height().coerceAtLeast(1))
    }

    private fun releaseAllGlResourcesLocked() {
        val oldSurface = synchronized(lock) { currentDecoderSurface.also { currentDecoderSurface = null } }
        oldSurface?.release()
        surfaceTexture?.setOnFrameAvailableListener(null)
        surfaceTexture?.release()
        surfaceTexture = null
        activeContentSource = ActiveContentSource.NONE
        hasReceivedFrame = false
        vertexBuffer = null
        eglSession.releaseAll { deleteGlObjectsLocked() }
        program = 0
        oesTextureId = 0
        yuvPipeline.resetState()
    }

    private fun deleteGlObjectsLocked() {
        if (program != 0) {
            GLES20.glDeleteProgram(program)
            program = 0
        }
        if (oesTextureId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
            oesTextureId = 0
        }
        yuvPipeline.releaseGlObjects()
    }

    private fun releaseDirectLayersLocked() {
        val oldSurface = synchronized(lock) { currentDecoderSurface.also { currentDecoderSurface = null } }
        if (oldSurface != null) onDecoderSurfaceChanged(null)
        directLayers.release(oldSurface)
    }

    /** 提供与 [PausedVideoLayer] 及 [SubtitleOverlayRenderer] 一致的缩放视口计算、YUV 参数解析与 GL 着色器源码。 */
    internal companion object {
        /** `renderYuvFrame` 上传回调参数数组长度（含索引 9 的预留扩展槽位，与原生 JNI 契约对齐）。 */
        internal const val YUV_PARAM_COUNT = 10

        /** Y 平面有效宽比例索引（`width / textureWidthY`）。 */
        internal const val YUV_PARAM_VALID_RATIO_Y = 0

        /** U/V 平面有效宽比例索引（`chromaWidth / textureWidthUV`）。 */
        internal const val YUV_PARAM_VALID_RATIO_UV = 1

        /** 10/12-bit 小端平面标记索引（`1f` = `GL_LUMINANCE_ALPHA`，`0f` = `GL_LUMINANCE`）。 */
        internal const val YUV_PARAM_IS_16BIT_LE = 2

        /** 像素位深最大值索引（`255f` / `1023f` / `4095f`）。 */
        internal const val YUV_PARAM_BIT_DEPTH_MAX = 3

        /** 色彩矩阵编码索引（`0f` = BT.601，`1f` = BT.709，`2f` = BT.2020）。 */
        internal const val YUV_PARAM_COLOR_MATRIX = 4

        /** 信号范围标记索引（`1f` = Full Range，`0f` = Limited Range）。 */
        internal const val YUV_PARAM_FULL_RANGE = 5

        /** 光电传递特性编码索引（`0f` = SDR，`1f` = PQ ST.2084，`2f` = HLG）。 */
        internal const val YUV_PARAM_TRANSFER = 6

        /** 帧有效像素宽度索引。 */
        internal const val YUV_PARAM_WIDTH = 7

        /** 帧有效像素高度索引。 */
        internal const val YUV_PARAM_HEIGHT = 8

        /** BT.601 色彩矩阵编码值。 */
        internal const val YUV_COLOR_MATRIX_BT601 = 0

        /** BT.709 色彩矩阵编码值。 */
        internal const val YUV_COLOR_MATRIX_BT709 = 1

        /** BT.2020 NCL 色彩矩阵编码值。 */
        internal const val YUV_COLOR_MATRIX_BT2020 = 2

        /** SDR 传递函数编码值。 */
        internal const val YUV_TRANSFER_SDR = 0

        /** HDR10 PQ ST.2084 传递函数编码值。 */
        internal const val YUV_TRANSFER_PQ = 1

        /** HLG ARIB STD-B67 传递函数编码值。 */
        internal const val YUV_TRANSFER_HLG = 2

        /** 供 YUV 三平面软解管线使用的 GLES2 顶点着色器源码（翻转 V 坐标使顶行在首的帧正立显示）。 */
        internal const val YUV_VERTEX_SHADER_SOURCE = YUV_VERTEX_SHADER_CODE

        /** 供 YUV 三平面软解管线使用的 GLES2 片元着色器源码（支持 8/10/12-bit、色彩矩阵及 PQ/HLG 色调映射）。 */
        internal const val YUV_FRAGMENT_SHADER_SOURCE = YUV_FRAGMENT_SHADER_CODE

        /**
         * 将需要访问调用方共享内存（如原生 `AVFrame`）的同步任务投递至目标线程执行，并保证返回时零悬空访问。
         *
         * 同步等待超时或当前线程被中断时：
         * - 若任务尚未进入 [block]，通过原子状态切换将其标记为已取消并尝试从队列移除，立即返回 [fallbackOnCancel]，
         *   确保目标线程即使稍后调度到该 `Runnable` 也不会进入 [block]；
         * - 若任务已经开始执行 [block]，则持续等待直至目标线程彻底退出临界区后再返回其真实执行结果，
         *   避免调用方提前释放原生帧内存导致竞态崩溃。
         *
         * @param T 任务返回值类型。
         * @param timeoutMs 首次有限等待超时时间，单位毫秒。
         * @param fallbackOnCancel 投递失败或在任务开始前取消时返回的默认值。
         * @param post 向目标线程投递 `Runnable` 的回调。
         * @param cancel 从目标线程队列移除尚未开始任务的回调。
         * @param block 在目标线程中执行的实际业务逻辑。
         * @return 任务实际返回值或安全取消后的 [fallbackOnCancel]。
         */
        internal fun <T> executeSyncTaskWithCancellation(
            timeoutMs: Long,
            fallbackOnCancel: T,
            post: (Runnable) -> Boolean,
            cancel: (Runnable) -> Unit,
            block: () -> T,
        ): T {
            val state = AtomicInteger(SYNC_TASK_PENDING)
            val latch = CountDownLatch(1)
            var result: T = fallbackOnCancel
            val task =
                Runnable {
                    if (!state.compareAndSet(SYNC_TASK_PENDING, SYNC_TASK_RUNNING)) {
                        return@Runnable
                    }
                    try {
                        result = block()
                    } finally {
                        latch.countDown()
                    }
                }
            if (!post(task)) return fallbackOnCancel
            var interrupted = false
            val completed =
                try {
                    latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                    false
                }
            if (completed) {
                return result
            }
            if (state.compareAndSet(SYNC_TASK_PENDING, SYNC_TASK_CANCELLED)) {
                cancel(task)
                if (interrupted) Thread.currentThread().interrupt()
                return fallbackOnCancel
            }
            while (true) {
                try {
                    latch.await()
                    break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            return result
        }

        /**
         * 解析并安全钳制上传回调输出的 10 项 YUV 着色器参数数组。
         *
         * @param raw 长度为 10 的原始浮点参数数组（不足长度或含非法值时自动安全回退）。
         * @return 规范化后的单帧 YUV 着色器参数。
         */
        internal fun parseYuvFrameParams(raw: FloatArray): YuvFrameShaderParams = GlYuvShaderMath.parseYuvFrameParams(raw)

        /**
         * 从已校验通过的插件 8-bit `YUV420P` 视频帧构建带精确三平面裁剪与独立步长信息的着色器参数。
         *
         * @param frame 宿主已完成 64 位边界校验的不可变插件视频帧。
         * @return 包含精确 `customTriPlaneCrop`、色彩矩阵与信号范围的 [YuvFrameShaderParams]。
         */
        internal fun buildPluginYuvShaderParams(frame: ValidatedPluginVideoFrame): YuvFrameShaderParams =
            GlYuvShaderMath.buildPluginYuvShaderParams(frame)

        /**
         * 根据位深最大值与信号范围计算 ITU-R 标准 Y/UV 归一化偏移与缩放系数。
         *
         * @param bitDepthMax 像素位深最大值（如 8-bit 为 `255f`，10-bit 为 `1023f`，12-bit 为 `4095f`）。
         * @param isFullRange 是否为 Full Range；为假时应用 Limited Range 标准黑/白电平映射。
         * @return 对应的 [YuvRangeParams] 归一化参数。
         */
        internal fun computeYuvRangeParams(
            bitDepthMax: Float,
            isFullRange: Boolean,
        ): YuvRangeParams = GlYuvShaderMath.computeYuvRangeParams(bitDepthMax, isFullRange)

        /**
         * 将 JNI 色彩矩阵编码映射为 [YuvColorMatrix]，非法值安全回退为 [YuvColorMatrix.BT709]。
         *
         * @param code 浮点色彩矩阵编码值。
         * @return 解析后的色彩矩阵枚举。
         */
        internal fun resolveColorMatrix(code: Float): YuvColorMatrix = GlYuvShaderMath.resolveColorMatrix(code)

        /**
         * 将 JNI 传递函数编码映射为 [YuvTransferFunction]，非法值安全回退为 [YuvTransferFunction.SDR]。
         *
         * @param code 浮点传递函数编码值。
         * @return 解析后的传递函数枚举。
         */
        internal fun resolveTransferFunction(code: Float): YuvTransferFunction = GlYuvShaderMath.resolveTransferFunction(code)

        /**
         * 返回指定色彩空间对应的 3×3 列主序 YCbCr → RGB 转换矩阵副本。
         *
         * @param colorMatrix 目标色彩空间矩阵类型。
         * @return 长度为 9 的列主序浮点矩阵副本，可直接传给 `GLES20.glUniformMatrix3fv`。
         */
        internal fun yuvColorMatrix3x3(colorMatrix: YuvColorMatrix): FloatArray = GlYuvShaderMath.colorMatrix3x3(colorMatrix)

        /**
         * 按像素位深布局选择 YUV 平面 2D 纹理的采样滤波模式：
         * 8-bit `GL_LUMINANCE` 使用 `GL_LINEAR`；10/12-bit 小端 `GL_LUMINANCE_ALPHA` 使用 `GL_NEAREST`，
         * 防止低/高字节进位（如 511 ↔ 512）在 8-bit 硬件定点插值器中舍入误差放大 256 倍引发色度斑块。
         *
         * @param is16BitLe 是否为 10/12-bit 小端 `GL_LUMINANCE_ALPHA` 平面格式。
         * @return 对应的 OpenGL 滤波模式常量（`GL_NEAREST` 或 `GL_LINEAR`）。
         */
        internal fun resolveYuvTextureFilter(is16BitLe: Boolean): Int = GlYuvShaderMath.resolveTextureFilter(is16BitLe)

        /**
         * 按 [VideoScaleMode] 与缩放倍率计算视频在目标表面中的像素绘制矩形。
         *
         * @param viewportWidth 目标表面像素宽度。
         * @param viewportHeight 目标表面像素高度。
         * @param videoWidth 视频显示宽度。
         * @param videoHeight 视频显示高度。
         * @param mode 当前缩放模式。
         * @param zoom 额外画面缩放倍率，默认 `1f`。
         * @return 视频在表面内的目标绘制矩形。
         */
        fun computeDestinationRect(
            viewportWidth: Int,
            viewportHeight: Int,
            videoWidth: Int,
            videoHeight: Int,
            mode: VideoScaleMode,
            zoom: Float = 1f,
        ): Rect = computeDestinationBounds(viewportWidth, viewportHeight, videoWidth, videoHeight, mode, zoom).toRect()

        /**
         * 计算视频在给定视口尺寸、缩放模式与缩放倍率下的目标像素边界。
         *
         * @param viewportWidth 视口像素宽度。
         * @param viewportHeight 视口像素高度。
         * @param videoWidth 计入旋转与像素宽高比后的视频显示宽度。
         * @param videoHeight 计入旋转与像素宽高比后的视频显示高度。
         * @param mode 当前画面缩放模式。
         * @param zoom 额外画面缩放倍率，默认 `1f`。
         * @return 视频在表面内的目标绘制边界。
         */
        internal fun computeDestinationBounds(
            viewportWidth: Int,
            viewportHeight: Int,
            videoWidth: Int,
            videoHeight: Int,
            mode: VideoScaleMode,
            zoom: Float = 1f,
        ): PixelBounds = GlSurfaceGeometry.computeDestinationBounds(viewportWidth, viewportHeight, videoWidth, videoHeight, mode, zoom)

        /**
         * 将可能超出视口的目标矩形裁剪至视口内，并按对应比例同步裁剪源缓冲矩形，避免 `SurfaceControl.setGeometry` 越界。
         *
         * @param src 原始源缓冲矩形，可为空。
         * @param dst 原始目标绘制矩形。
         * @param viewportWidth 视口像素宽度。
         * @param viewportHeight 视口像素高度。
         * @return 裁剪后的源矩形与目标矩形对。
         */
        fun clipGeometryToViewport(
            src: Rect?,
            dst: Rect,
            viewportWidth: Int,
            viewportHeight: Int,
        ): Pair<Rect?, Rect> {
            val (clippedSrc, clippedDst) =
                clipBoundsToViewport(
                    src = src?.let { PixelBounds(it.left, it.top, it.right, it.bottom) },
                    dst = PixelBounds(dst.left, dst.top, dst.right, dst.bottom),
                    viewportWidth = viewportWidth,
                    viewportHeight = viewportHeight,
                )
            return clippedSrc?.toRect() to clippedDst.toRect()
        }

        /**
         * 将可能超出视口的目标边界裁剪至视口内，并按对应比例同步裁剪源缓冲边界。
         *
         * @param src 原始源缓冲边界，可为空。
         * @param dst 原始目标绘制边界。
         * @param viewportWidth 视口像素宽度。
         * @param viewportHeight 视口像素高度。
         * @return 裁剪后的源边界与目标边界对。
         */
        internal fun clipBoundsToViewport(
            src: PixelBounds?,
            dst: PixelBounds,
            viewportWidth: Int,
            viewportHeight: Int,
        ): Pair<PixelBounds?, PixelBounds> = GlSurfaceGeometry.clipBoundsToViewport(src, dst, viewportWidth, viewportHeight)

        private fun PixelBounds.toRect(): Rect = Rect(left, top, right, bottom)
    }
}

/** 标识当前 OpenGL 渲染表面持有的最新内容帧来源，用于窗口重绘时分发至对应着色器管线。 */
private enum class ActiveContentSource {
    NONE,
    OES,
    YUV,
}

private fun isValidEglDisplay(display: EGLDisplay?): Boolean = display != null && display != EGL14.EGL_NO_DISPLAY

private fun isValidEglContext(context: EGLContext?): Boolean = context != null && context != EGL14.EGL_NO_CONTEXT

private fun isValidEglSurface(surface: EGLSurface?): Boolean = surface != null && surface != EGL14.EGL_NO_SURFACE

/** 封装 EGLDisplay、EGLContext、Pbuffer 与窗口 EGLSurface 的完整生命周期（仅在 GL 线程访问）。 */
private class EglWindowSession {
    private var display: EGLDisplay? = null
    private var context: EGLContext? = null
    private var config: EGLConfig? = null
    private var pbufferSurface: EGLSurface? = null
    private var windowSurface: EGLSurface? = null
    private var boundWindow: Surface? = null

    val hasWindow: Boolean
        get() = isValidEglSurface(windowSurface)

    fun makeAnySurfaceCurrent(): Boolean {
        if (!ensureContext()) return false
        val dpy = display ?: return false
        val ctx = context ?: return false
        val target = windowSurface.takeIf(::isValidEglSurface) ?: pbufferSurface.takeIf(::isValidEglSurface) ?: return false
        return EGL14.eglMakeCurrent(dpy, target, target, ctx)
    }

    fun makeWindowCurrent(): Boolean {
        val dpy = display.takeIf(::isValidEglDisplay) ?: return false
        val ctx = context.takeIf(::isValidEglContext) ?: return false
        val win = windowSurface.takeIf(::isValidEglSurface) ?: return false
        return EGL14.eglMakeCurrent(dpy, win, win, ctx)
    }

    fun swapWindowBuffers(): Boolean {
        val dpy = display.takeIf(::isValidEglDisplay) ?: return false
        val win = windowSurface.takeIf(::isValidEglSurface) ?: return false
        return EGL14.eglSwapBuffers(dpy, win)
    }

    fun attachWindow(targetSurface: Surface): Boolean {
        if (!ensureContext()) return false
        val dpy = display ?: return false
        val ctx = context ?: return false
        val existing = windowSurface
        val reused =
            isValidEglSurface(existing) &&
                boundWindow === targetSurface &&
                targetSurface.isValid &&
                EGL14.eglMakeCurrent(dpy, existing, existing, ctx)
        if (reused) return true
        destroyWindowOnly()
        val cfg = config ?: return false
        val created = createWindowSurfaceWithRetry(dpy, cfg, targetSurface) ?: return false
        windowSurface = created
        boundWindow = targetSurface
        val bound = EGL14.eglMakeCurrent(dpy, created, created, ctx)
        if (!bound) destroyWindowOnly()
        return bound
    }

    fun destroyWindowOnly() {
        val dpy = display.takeIf(::isValidEglDisplay)
        val win = windowSurface.takeIf(::isValidEglSurface)
        if (dpy != null && win != null) {
            val ctx = context.takeIf(::isValidEglContext)
            if (ctx != null && EGL14.eglMakeCurrent(dpy, win, win, ctx)) {
                GLES20.glFinish()
            }
            val pbuffer = pbufferSurface.takeIf(::isValidEglSurface)
            if (ctx != null && pbuffer != null) {
                EGL14.eglMakeCurrent(dpy, pbuffer, pbuffer, ctx)
            } else {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            EGL14.eglDestroySurface(dpy, win)
            windowSurface = null
        }
        boundWindow = null
    }

    fun releaseAll(onBeforeUnbind: () -> Unit) {
        boundWindow = null
        val dpy = display.takeIf(::isValidEglDisplay)
        if (dpy != null) {
            val activeSurface = windowSurface.takeIf(::isValidEglSurface) ?: pbufferSurface.takeIf(::isValidEglSurface)
            val ctx = context.takeIf(::isValidEglContext)
            if (activeSurface != null && ctx != null && EGL14.eglMakeCurrent(dpy, activeSurface, activeSurface, ctx)) {
                GLES20.glFinish()
                onBeforeUnbind()
            }
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            windowSurface.takeIf(::isValidEglSurface)?.let { EGL14.eglDestroySurface(dpy, it) }
            pbufferSurface.takeIf(::isValidEglSurface)?.let { EGL14.eglDestroySurface(dpy, it) }
            ctx?.let { EGL14.eglDestroyContext(dpy, it) }
            EGL14.eglTerminate(dpy)
        }
        display = null
        context = null
        config = null
        windowSurface = null
        pbufferSurface = null
    }

    private fun ensureContext(): Boolean {
        if (isValidEglDisplay(display) && isValidEglContext(context)) return true
        val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!isValidEglDisplay(dpy) || !EGL14.eglInitialize(dpy, version, 0, version, 1)) return false
        val cfg =
            chooseConfig(dpy, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT)
                ?: chooseConfig(dpy, EGL14.EGL_WINDOW_BIT)
        val ctx =
            cfg?.let {
                val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
                EGL14.eglCreateContext(dpy, it, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
            }
        if (cfg == null || !isValidEglContext(ctx)) {
            EGL14.eglTerminate(dpy)
            return false
        }
        val pbufferAttribs =
            intArrayOf(
                EGL14.EGL_WIDTH,
                PBUFFER_SIDE_PX,
                EGL14.EGL_HEIGHT,
                PBUFFER_SIDE_PX,
                EGL14.EGL_NONE,
            )
        val pbuffer = EGL14.eglCreatePbufferSurface(dpy, cfg, pbufferAttribs, 0)
        display = dpy
        config = cfg
        context = ctx
        pbufferSurface = pbuffer.takeIf(::isValidEglSurface)
        return true
    }

    private fun chooseConfig(
        dpy: EGLDisplay,
        surfaceType: Int,
    ): EGLConfig? {
        val configAttribs =
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT_VALUE,
                EGL14.EGL_SURFACE_TYPE, surfaceType,
                EGL14.EGL_NONE,
            )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val matched = EGL14.eglChooseConfig(dpy, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        return if (matched && numConfigs[0] > 0) configs[0] else null
    }

    private fun createWindowSurfaceWithRetry(
        dpy: EGLDisplay,
        cfg: EGLConfig,
        targetSurface: Surface,
    ): EGLSurface? {
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        var created: EGLSurface? = null
        var attempt = 0
        while (attempt < EGL_CREATE_MAX_ATTEMPTS && created == null && targetSurface.isValid) {
            val candidate = EGL14.eglCreateWindowSurface(dpy, cfg, targetSurface, surfaceAttribs, 0)
            if (isValidEglSurface(candidate)) {
                created = candidate
            } else if (++attempt < EGL_CREATE_MAX_ATTEMPTS) {
                try {
                    Thread.sleep(EGL_CREATE_RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        return created
    }
}

private fun bindQuadVertexAttributes(
    vertices: FloatBuffer,
    posLoc: Int,
    texLoc: Int,
) {
    vertices.position(0)
    GLES20.glEnableVertexAttribArray(posLoc)
    GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, vertices)
    vertices.position(2)
    GLES20.glEnableVertexAttribArray(texLoc)
    GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, vertices)
}

/** 封装 GLES2 三平面 YUV 着色器程序、纹理池与单帧参数状态（仅在 GL 线程访问）。 */
private class GlYuvPipeline {
    private var handles: YuvProgramHandles? = null
    private val textures = IntArray(YUV_PLANE_COUNT)
    private var texturesCreated = false
    private var appliedTextureFilter = 0
    private val paramsScratch = FloatArray(GlVideoSurfaceManager.YUV_PARAM_COUNT)
    private val textureUploadState = YuvTextureUploadState()

    var lastParams: YuvFrameShaderParams? = null
        private set

    fun uploadFrame(
        uploader: (
            texY: Int,
            texU: Int,
            texV: Int,
            outParams: FloatArray,
            uploadState: YuvTextureUploadState,
        ) -> Boolean,
    ): Boolean {
        if (!ensureInitialized()) return false
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, UNPACK_ALIGNMENT_BYTE)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        paramsScratch.fill(0f)
        val uploaded =
            uploader(
                textures[YUV_TEXTURE_UNIT_Y],
                textures[YUV_TEXTURE_UNIT_U],
                textures[YUV_TEXTURE_UNIT_V],
                paramsScratch,
                textureUploadState,
            )
        if (!uploaded) {
            return false
        }
        val parsed = GlYuvShaderMath.parseYuvFrameParams(paramsScratch)
        applyTextureFilterIfNeeded(GlYuvShaderMath.resolveTextureFilter(parsed.is16BitLe))
        lastParams = parsed
        return true
    }

    /**
     * 将经宿主 64 位校验通过的 8 位插件视频帧三平面上传至 OpenGL ES 2 纹理并更新渲染参数。
     *
     * @param frame 不可变插件视频帧描述符及共享内存只读切片提供器。
     * @return 三平面纹理均上传成功时返回真；共享映射已销毁或着色器未就绪时返回假。
     */
    fun uploadPluginFrame(frame: ValidatedPluginVideoFrame): Boolean {
        if (!ensureInitialized()) return false
        val yBuf = frame.slicePlane(frame.planeY) ?: return false
        val uBuf = frame.slicePlane(frame.planeU) ?: return false
        val vBuf = frame.slicePlane(frame.planeV) ?: return false
        val is16BitLe = frame.is10Bit
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, UNPACK_ALIGNMENT_BYTE)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        val glFormat = FfmpegLibrary.resolveYuvPlaneGlFormat(is16BitLe = is16BitLe)
        uploadValidatedPlane(YUV_TEXTURE_UNIT_Y, textures[YUV_TEXTURE_UNIT_Y], glFormat, frame.planeY, yBuf)
        uploadValidatedPlane(YUV_TEXTURE_UNIT_U, textures[YUV_TEXTURE_UNIT_U], glFormat, frame.planeU, uBuf)
        uploadValidatedPlane(YUV_TEXTURE_UNIT_V, textures[YUV_TEXTURE_UNIT_V], glFormat, frame.planeV, vBuf)
        val parsed = GlYuvShaderMath.buildPluginYuvShaderParams(frame)
        applyTextureFilterIfNeeded(GlYuvShaderMath.resolveTextureFilter(parsed.is16BitLe))
        lastParams = parsed
        return true
    }

    private fun uploadValidatedPlane(
        planeIndex: Int,
        textureId: Int,
        glFormat: Int,
        layout: ValidatedYuvPlaneLayout,
        buffer: ByteBuffer,
    ) {
        val texWidthTexels = layout.textureWidthTexels
        if (layout.fullStrideUploadSafe) {
            FfmpegLibrary.uploadYuvPlaneBufferToGlTexture(
                planeIndex = planeIndex,
                textureId = textureId,
                glFormat = glFormat,
                width = texWidthTexels,
                height = layout.heightRows,
                buffer = buffer,
                textureState = textureUploadState,
            )
            return
        }
        // 最后一行紧密贴合槽尾且无行尾填充时，严禁让 GPU 驱动读取最后一行超出 validRowPixels 的填充字节
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        val mode = textureUploadState.resolveUploadMode(planeIndex, textureId, glFormat, texWidthTexels, layout.heightRows)
        if (mode == YuvPlaneUploadMode.ALLOCATE) {
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                glFormat,
                texWidthTexels,
                layout.heightRows,
                0,
                glFormat,
                GLES20.GL_UNSIGNED_BYTE,
                null,
            )
            textureUploadState.recordAllocated(planeIndex, textureId, glFormat, texWidthTexels, layout.heightRows)
        }
        val bodyRows = layout.heightRows - 1
        if (bodyRows > 0) {
            val bodySlice = buffer.duplicate()
            bodySlice.position(0)
            bodySlice.limit(bodyRows * layout.strideBytes)
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                0,
                0,
                texWidthTexels,
                bodyRows,
                glFormat,
                GLES20.GL_UNSIGNED_BYTE,
                bodySlice,
            )
        }
        val lastRowOffset = bodyRows * layout.strideBytes
        val lastRowSlice = buffer.duplicate()
        lastRowSlice.position(lastRowOffset)
        lastRowSlice.limit(lastRowOffset + layout.validRowPixels * layout.bytesPerSample)
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            0,
            bodyRows,
            layout.validRowPixels,
            1,
            glFormat,
            GLES20.GL_UNSIGNED_BYTE,
            lastRowSlice,
        )
    }

    fun draw(vertices: FloatBuffer): Boolean {
        val programHandles = handles ?: return false
        val params = lastParams ?: return false
        if (!texturesCreated) return false

        GLES20.glUseProgram(programHandles.program)
        bindQuadVertexAttributes(vertices, programHandles.positionLoc, programHandles.texCoordLoc)
        GLES20.glUniform1f(programHandles.validRatioYLoc, params.crop.validRatioY)
        GLES20.glUniform1f(programHandles.validRatioUVLoc, params.crop.validRatioUV)
        GLES20.glUniform1f(programHandles.maxCoordYLoc, params.crop.maxCoordY)
        GLES20.glUniform1f(programHandles.maxCoordUVLoc, params.crop.maxCoordUV)
        val customCrop = params.customTriPlaneCrop
        if (customCrop != null) {
            GLES20.glUniform1i(programHandles.useCustomCropLoc, 1)
            GLES20.glUniform4f(
                programHandles.cropYLoc,
                customCrop.y.originU,
                customCrop.y.originV,
                customCrop.y.spanU,
                customCrop.y.spanV,
            )
            GLES20.glUniform4f(
                programHandles.clampYLoc,
                customCrop.y.minU,
                customCrop.y.minV,
                customCrop.y.maxU,
                customCrop.y.maxV,
            )
            GLES20.glUniform4f(
                programHandles.cropULoc,
                customCrop.u.originU,
                customCrop.u.originV,
                customCrop.u.spanU,
                customCrop.u.spanV,
            )
            GLES20.glUniform4f(
                programHandles.clampULoc,
                customCrop.u.minU,
                customCrop.u.minV,
                customCrop.u.maxU,
                customCrop.u.maxV,
            )
            GLES20.glUniform4f(
                programHandles.cropVLoc,
                customCrop.v.originU,
                customCrop.v.originV,
                customCrop.v.spanU,
                customCrop.v.spanV,
            )
            GLES20.glUniform4f(
                programHandles.clampVLoc,
                customCrop.v.minU,
                customCrop.v.minV,
                customCrop.v.maxU,
                customCrop.v.maxV,
            )
        } else {
            GLES20.glUniform1i(programHandles.useCustomCropLoc, 0)
        }
        GLES20.glUniform1i(programHandles.is16BitLeLoc, if (params.is16BitLe) 1 else 0)
        GLES20.glUniform1f(programHandles.bitDepthMaxLoc, params.bitDepthMax)
        val range = params.rangeParams
        GLES20.glUniform4f(programHandles.yuvRangeLoc, range.yOffset, range.yScale, range.uvOffset, range.uvScale)
        GLES20.glUniformMatrix3fv(
            programHandles.colorMatrixLoc,
            1,
            false,
            GlYuvShaderMath.colorMatrixRef(params.colorMatrix),
            0,
        )
        GLES20.glUniform1i(programHandles.transferLoc, params.transfer.code)

        bindPlaneTexture(GLES20.GL_TEXTURE0, textures[YUV_TEXTURE_UNIT_Y], programHandles.texYLoc, YUV_TEXTURE_UNIT_Y)
        bindPlaneTexture(GLES20.GL_TEXTURE1, textures[YUV_TEXTURE_UNIT_U], programHandles.texULoc, YUV_TEXTURE_UNIT_U)
        bindPlaneTexture(GLES20.GL_TEXTURE2, textures[YUV_TEXTURE_UNIT_V], programHandles.texVLoc, YUV_TEXTURE_UNIT_V)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, QUAD_VERTEX_COUNT)
        GLES20.glDisableVertexAttribArray(programHandles.positionLoc)
        GLES20.glDisableVertexAttribArray(programHandles.texCoordLoc)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        return true
    }

    fun releaseGlObjects() {
        handles?.let { current ->
            if (current.program != 0) {
                GLES20.glDeleteProgram(current.program)
            }
            handles = null
        }
        if (texturesCreated) {
            GLES20.glDeleteTextures(YUV_PLANE_COUNT, textures, 0)
            textures.fill(0)
            texturesCreated = false
            appliedTextureFilter = 0
        }
        textureUploadState.reset()
    }

    fun resetState() {
        handles = null
        textures.fill(0)
        texturesCreated = false
        appliedTextureFilter = 0
        lastParams = null
        textureUploadState.reset()
    }

    private fun ensureInitialized(): Boolean {
        if (handles == null) {
            val linked = linkGlProgram(YUV_VERTEX_SHADER_CODE, YUV_FRAGMENT_SHADER_CODE)
            if (linked == 0) return false
            handles = YuvProgramHandles(linked)
        }
        if (!texturesCreated) {
            GLES20.glGenTextures(YUV_PLANE_COUNT, textures, 0)
            for (index in 0 until YUV_PLANE_COUNT) {
                val textureId = textures[index]
                if (textureId == 0) {
                    GLES20.glDeleteTextures(YUV_PLANE_COUNT, textures, 0)
                    textures.fill(0)
                    return false
                }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            }
            texturesCreated = true
            applyTextureFilterIfNeeded(GLES20.GL_LINEAR)
        }
        return true
    }

    private fun applyTextureFilterIfNeeded(targetFilter: Int) {
        if (appliedTextureFilter == targetFilter) return
        for (index in 0 until YUV_PLANE_COUNT) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[index])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, targetFilter)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, targetFilter)
        }
        appliedTextureFilter = targetFilter
    }

    private fun bindPlaneTexture(
        textureUnit: Int,
        textureId: Int,
        uniformLoc: Int,
        unitIndex: Int,
    ) {
        GLES20.glActiveTexture(textureUnit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glUniform1i(uniformLoc, unitIndex)
    }
}

/** 封装 Android SurfaceControl 直出后端的底色层与视频层生命周期。 */
private class DirectSurfaceLayers {
    private var backdrop: SurfaceControl? = null
    private var videoControl: SurfaceControl? = null

    @Suppress("LongParameterList") // 直接透传当前视频几何配置与创建回调，避免额外包装对象。
    fun setup(
        view: SurfaceView,
        videoWidth: Int,
        videoHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        scaleMode: VideoScaleMode,
        videoZoom: Float,
        onSurfaceCreated: (Surface) -> Unit,
    ) {
        if (videoControl != null) {
            layout(view, videoWidth, videoHeight, bufferWidth, bufferHeight, scaleMode, videoZoom)
            return
        }
        val parent = view.surfaceControl ?: return
        val createdBackdrop =
            SurfaceControl
                .Builder()
                .setName("JustPlayer 直出底色")
                .setParent(parent)
                .setBufferSize(1, 1)
                .setFormat(PixelFormat.RGBA_8888)
                .setOpaque(true)
                .build()
        val bgSurface = Surface(createdBackdrop)
        try {
            val canvas = bgSurface.lockCanvas(null)
            canvas.drawColor(Color.BLACK)
            bgSurface.unlockCanvasAndPost(canvas)
        } finally {
            bgSurface.release()
        }
        val videoLayer =
            SurfaceControl
                .Builder()
                .setName("JustPlayer 直出视频")
                .setParent(parent)
                .setOpaque(true)
                .build()
        backdrop = createdBackdrop
        videoControl = videoLayer
        val surface = Surface(videoLayer)
        layout(view, videoWidth, videoHeight, bufferWidth, bufferHeight, scaleMode, videoZoom)
        onSurfaceCreated(surface)
    }

    @Suppress("DEPRECATION", "LongParameterList") // 兼容旧版 setBufferSize 并集中计算几何。
    fun layout(
        view: SurfaceView,
        videoWidth: Int,
        videoHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        scaleMode: VideoScaleMode,
        videoZoom: Float,
    ) {
        val bgLayer = backdrop ?: return
        val videoLayer = videoControl ?: return
        if (view.width <= 0 || view.height <= 0) return
        val viewport = view.holder.surfaceFrame
        val vpW = viewport.width().takeIf { it > 0 } ?: view.width
        val vpH = viewport.height().takeIf { it > 0 } ?: view.height
        val dst = GlVideoSurfaceManager.computeDestinationRect(vpW, vpH, videoWidth, videoHeight, scaleMode, videoZoom)
        val srcW = bufferWidth.takeIf { it > 0 } ?: videoWidth
        val srcH = bufferHeight.takeIf { it > 0 } ?: videoHeight
        val rawSrc = if (srcW > 0 && srcH > 0) Rect(0, 0, srcW, srcH) else null
        val (clippedSrc, clippedDst) = GlVideoSurfaceManager.clipGeometryToViewport(rawSrc, dst, vpW, vpH)
        SurfaceControl.Transaction().use { tx ->
            if (rawSrc != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                tx.setBufferSize(videoLayer, srcW, srcH)
            }
            tx
                .setLayer(bgLayer, DIRECT_BACKDROP_LAYER_Z)
                .setGeometry(bgLayer, Rect(0, 0, 1, 1), Rect(0, 0, vpW, vpH), Surface.ROTATION_0)
                .setVisibility(bgLayer, true)
                .setLayer(videoLayer, DIRECT_VIDEO_LAYER_Z)
                .setGeometry(videoLayer, clippedSrc, clippedDst, Surface.ROTATION_0)
                .setVisibility(videoLayer, true)
                .apply()
        }
    }

    fun release(oldSurface: Surface?) {
        val videoLayer = videoControl.also { videoControl = null }
        val bgLayer = backdrop.also { backdrop = null }
        if (videoLayer != null || bgLayer != null) {
            SurfaceControl.Transaction().use { tx ->
                videoLayer?.let { tx.reparent(it, null) }
                bgLayer?.let { tx.reparent(it, null) }
                tx.apply()
            }
        }
        oldSurface?.release()
        videoLayer?.release()
        bgLayer?.release()
    }
}

/** 缓存 YUV GLES2 着色器程序的 attribute 与 uniform 句柄，避免逐帧重复按名称查询。 */
private class YuvProgramHandles(
    val program: Int,
) {
    val positionLoc: Int = GLES20.glGetAttribLocation(program, "aPosition")
    val texCoordLoc: Int = GLES20.glGetAttribLocation(program, "aTexCoord")
    val texYLoc: Int = GLES20.glGetUniformLocation(program, "uTexY")
    val texULoc: Int = GLES20.glGetUniformLocation(program, "uTexU")
    val texVLoc: Int = GLES20.glGetUniformLocation(program, "uTexV")
    val validRatioYLoc: Int = GLES20.glGetUniformLocation(program, "uValidRatioY")
    val validRatioUVLoc: Int = GLES20.glGetUniformLocation(program, "uValidRatioUV")
    val maxCoordYLoc: Int = GLES20.glGetUniformLocation(program, "uMaxCoordY")
    val maxCoordUVLoc: Int = GLES20.glGetUniformLocation(program, "uMaxCoordUV")
    val useCustomCropLoc: Int = GLES20.glGetUniformLocation(program, "uUseCustomCrop")
    val cropYLoc: Int = GLES20.glGetUniformLocation(program, "uCropY")
    val clampYLoc: Int = GLES20.glGetUniformLocation(program, "uClampY")
    val cropULoc: Int = GLES20.glGetUniformLocation(program, "uCropU")
    val clampULoc: Int = GLES20.glGetUniformLocation(program, "uClampU")
    val cropVLoc: Int = GLES20.glGetUniformLocation(program, "uCropV")
    val clampVLoc: Int = GLES20.glGetUniformLocation(program, "uClampV")
    val is16BitLeLoc: Int = GLES20.glGetUniformLocation(program, "uIs16BitLe")
    val bitDepthMaxLoc: Int = GLES20.glGetUniformLocation(program, "uBitDepthMax")
    val yuvRangeLoc: Int = GLES20.glGetUniformLocation(program, "uYuvRange")
    val colorMatrixLoc: Int = GLES20.glGetUniformLocation(program, "uColorMatrix")
    val transferLoc: Int = GLES20.glGetUniformLocation(program, "uTransfer")
}

private fun linkGlProgram(
    vertexSource: String,
    fragmentSource: String,
): Int {
    val vertexShader = compileGlShader(GLES20.GL_VERTEX_SHADER, vertexSource)
    if (vertexShader == 0) return 0
    val fragmentShader = compileGlShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
    var linked = 0
    if (fragmentShader != 0) {
        val candidate = GLES20.glCreateProgram()
        if (candidate != 0) {
            GLES20.glAttachShader(candidate, vertexShader)
            GLES20.glAttachShader(candidate, fragmentShader)
            GLES20.glLinkProgram(candidate)
            val status = IntArray(1)
            GLES20.glGetProgramiv(candidate, GLES20.GL_LINK_STATUS, status, 0)
            if (status[0] == GLES20.GL_TRUE) {
                linked = candidate
            } else {
                GLES20.glDeleteProgram(candidate)
            }
        }
        GLES20.glDeleteShader(fragmentShader)
    }
    GLES20.glDeleteShader(vertexShader)
    return linked
}

private fun compileGlShader(
    type: Int,
    source: String,
): Int {
    val shader = GLES20.glCreateShader(type)
    if (shader == 0) return 0
    GLES20.glShaderSource(shader, source)
    GLES20.glCompileShader(shader)
    val status = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
    if (status[0] != GLES20.GL_TRUE) {
        GLES20.glDeleteShader(shader)
        return 0
    }
    return shader
}

private val QUAD_VERTICES =
    floatArrayOf(
        -1f, -1f, 0f, 0f,
        1f, -1f, 1f, 0f,
        -1f, 1f, 0f, 1f,
        1f, 1f, 1f, 1f,
    )

private const val OES_VERTEX_SHADER_SOURCE =
    """
    attribute vec4 aPosition;
    attribute vec4 aTexCoord;
    uniform mat4 uTexMatrix;
    varying vec2 vTexCoord;
    void main() {
        gl_Position = aPosition;
        vTexCoord = (uTexMatrix * aTexCoord).xy;
    }
    """

private const val OES_FRAGMENT_SHADER_SOURCE =
    """
    #extension GL_OES_EGL_image_external : require
    precision mediump float;
    varying vec2 vTexCoord;
    uniform samplerExternalOES uTexture;
    uniform int uToneMap;

    vec3 pqToLinear(vec3 v) {
        vec3 p = pow(clamp(v, 0.0, 1.0), vec3(1.0 / 78.84375));
        vec3 num = max(p - 0.8359375, 0.0);
        vec3 den = max(18.8515625 - 18.6875 * p, 0.0001);
        return pow(num / den, vec3(1.0 / 0.1593017578125)) * 10000.0;
    }

    vec3 linearToSrgb(vec3 c) {
        vec3 cl = clamp(c, 0.0, 1.0);
        return mix(12.92 * cl, 1.055 * pow(cl, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, cl));
    }

    void main() {
        vec4 color = texture2D(uTexture, vTexCoord);
        if (uToneMap == 1) {
            vec3 lin2020 = pqToLinear(color.rgb) / 203.0;
            vec3 lin709 = vec3(
                1.6605 * lin2020.r - 0.5876 * lin2020.g - 0.0728 * lin2020.b,
                -0.1246 * lin2020.r + 1.1329 * lin2020.g - 0.0083 * lin2020.b,
                -0.0182 * lin2020.r - 0.1006 * lin2020.g + 1.1187 * lin2020.b
            );
            lin709 = max(lin709, 0.0);
            float lum = dot(lin709, vec3(0.2126, 0.7152, 0.0722));
            float scale = lum > 0.0001 ? ((lum / (1.0 + lum)) / lum) : 1.0;
            color.rgb = linearToSrgb(lin709 * scale);
        }
        gl_FragColor = vec4(color.rgb, 1.0);
    }
    """

private const val YUV_VERTEX_SHADER_CODE =
    """
    attribute vec4 aPosition;
    attribute vec4 aTexCoord;
    varying vec2 vTexCoord;
    void main() {
        gl_Position = aPosition;
        vTexCoord = vec2(aTexCoord.x, 1.0 - aTexCoord.y);
    }
    """

private const val YUV_FRAGMENT_SHADER_CODE =
    """
    #ifdef GL_FRAGMENT_PRECISION_HIGH
    precision highp float;
    #else
    precision mediump float;
    #endif
    varying vec2 vTexCoord;
    uniform sampler2D uTexY;
    uniform sampler2D uTexU;
    uniform sampler2D uTexV;
    uniform float uValidRatioY;
    uniform float uValidRatioUV;
    uniform float uMaxCoordY;
    uniform float uMaxCoordUV;
    uniform int uUseCustomCrop;
    uniform vec4 uCropY;
    uniform vec4 uClampY;
    uniform vec4 uCropU;
    uniform vec4 uClampU;
    uniform vec4 uCropV;
    uniform vec4 uClampV;
    uniform int uIs16BitLe;
    uniform float uBitDepthMax;
    uniform vec4 uYuvRange;
    uniform mat3 uColorMatrix;
    uniform int uTransfer;

    float unpackSample(vec4 s) {
        if (uIs16BitLe == 1) {
            return (s.r + s.a * 256.0) * (255.0 / uBitDepthMax);
        }
        return s.r;
    }

    vec3 pqToLinear(vec3 v) {
        vec3 p = pow(clamp(v, 0.0, 1.0), vec3(1.0 / 78.84375));
        vec3 num = max(p - 0.8359375, 0.0);
        vec3 den = max(18.8515625 - 18.6875 * p, 0.0001);
        return pow(num / den, vec3(1.0 / 0.1593017578125)) * 10000.0;
    }

    float hlgInverseOetfChannel(float e) {
        if (e <= 0.5) {
            return (e * e) / 3.0;
        }
        return (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;
    }

    vec3 hlgToLinear(vec3 v) {
        vec3 cl = clamp(v, 0.0, 1.0);
        vec3 scene = vec3(
            hlgInverseOetfChannel(cl.r),
            hlgInverseOetfChannel(cl.g),
            hlgInverseOetfChannel(cl.b)
        );
        float ys = dot(scene, vec3(0.2627, 0.6780, 0.0593));
        float ootfGain = pow(max(ys, 0.00001), 0.2);
        return scene * ootfGain * 1000.0;
    }

    vec3 linearToSrgb(vec3 c) {
        vec3 cl = clamp(c, 0.0, 1.0);
        return mix(12.92 * cl, 1.055 * pow(cl, vec3(1.0 / 2.4)) - 0.055, step(0.0031308, cl));
    }

    vec3 toneMapBt2020LinearToSrgb(vec3 lin2020) {
        vec3 lin709 = vec3(
            1.6605 * lin2020.r - 0.5876 * lin2020.g - 0.0728 * lin2020.b,
            -0.1246 * lin2020.r + 1.1329 * lin2020.g - 0.0083 * lin2020.b,
            -0.0182 * lin2020.r - 0.1006 * lin2020.g + 1.1187 * lin2020.b
        );
        lin709 = max(lin709, 0.0);
        float lum = dot(lin709, vec3(0.2126, 0.7152, 0.0722));
        float scale = 1.0 / (1.0 + lum);
        return linearToSrgb(lin709 * scale);
    }

    void main() {
        vec2 coordY;
        vec2 coordU;
        vec2 coordV;
        if (uUseCustomCrop == 1) {
            coordY = clamp(uCropY.xy + vTexCoord * uCropY.zw, uClampY.xy, uClampY.zw);
            coordU = clamp(uCropU.xy + vTexCoord * uCropU.zw, uClampU.xy, uClampU.zw);
            coordV = clamp(uCropV.xy + vTexCoord * uCropV.zw, uClampV.xy, uClampV.zw);
        } else {
            coordY = vec2(min(vTexCoord.x * uValidRatioY, uMaxCoordY), vTexCoord.y);
            vec2 coordUV = vec2(min(vTexCoord.x * uValidRatioUV, uMaxCoordUV), vTexCoord.y);
            coordU = coordUV;
            coordV = coordUV;
        }
        float rawY = unpackSample(texture2D(uTexY, coordY));
        float rawU = unpackSample(texture2D(uTexU, coordU));
        float rawV = unpackSample(texture2D(uTexV, coordV));

        float y = (rawY - uYuvRange.x) * uYuvRange.y;
        float u = (rawU - uYuvRange.z) * uYuvRange.w;
        float v = (rawV - uYuvRange.z) * uYuvRange.w;

        vec3 rgb = clamp(uColorMatrix * vec3(y, u, v), 0.0, 1.0);
        if (uTransfer == 1) {
            vec3 lin2020 = pqToLinear(rgb) / 203.0;
            rgb = toneMapBt2020LinearToSrgb(lin2020);
        } else if (uTransfer == 2) {
            vec3 lin2020 = hlgToLinear(rgb) / 203.0;
            rgb = toneMapBt2020LinearToSrgb(lin2020);
        }
        gl_FragColor = vec4(rgb, 1.0);
    }
    """

/** 提供 YUV 着色器参数解析、范围归一化、滤波策略与 BT.601/BT.709/BT.2020 色彩矩阵计算。 */
private object GlYuvShaderMath {
    private val bt601Matrix =
        floatArrayOf(
            1f, 1f, 1f,
            0f, -0.344136f, 1.772f,
            1.402f, -0.714136f, 0f,
        )

    private val bt709Matrix =
        floatArrayOf(
            1f, 1f, 1f,
            0f, -0.187324f, 1.8556f,
            1.5748f, -0.468124f, 0f,
        )

    private val bt2020Matrix =
        floatArrayOf(
            1f, 1f, 1f,
            0f, -0.164553f, 1.8814f,
            1.4746f, -0.571353f, 0f,
        )

    fun parseYuvFrameParams(raw: FloatArray): YuvFrameShaderParams {
        val validRatioY = clampValidRatio(raw.getOrElse(GlVideoSurfaceManager.YUV_PARAM_VALID_RATIO_Y) { 1f })
        val validRatioUV = clampValidRatio(raw.getOrElse(GlVideoSurfaceManager.YUV_PARAM_VALID_RATIO_UV) { 1f })
        val is16BitLe = isFlagEnabled(raw.getOrElse(GlVideoSurfaceManager.YUV_PARAM_IS_16BIT_LE) { 0f })
        val rawBitDepth = raw.getOrElse(GlVideoSurfaceManager.YUV_PARAM_BIT_DEPTH_MAX) { 0f }
        val bitDepthMax = resolveBitDepthMax(is16BitLe, rawBitDepth)
        val colorMatrix =
            resolveColorMatrix(
                raw.getOrElse(GlVideoSurfaceManager.YUV_PARAM_COLOR_MATRIX) {
                    GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT709.toFloat()
                },
            )
        val isFullRange = isFlagEnabled(raw.getOrElse(GlVideoSurfaceManager.YUV_PARAM_FULL_RANGE) { 0f })
        val transfer =
            resolveTransferFunction(
                raw.getOrElse(GlVideoSurfaceManager.YUV_PARAM_TRANSFER) {
                    GlVideoSurfaceManager.YUV_TRANSFER_SDR.toFloat()
                },
            )
        val frameWidth = clampPositiveDimension(raw.getOrElse(GlVideoSurfaceManager.YUV_PARAM_WIDTH) { 0f })
        val frameHeight = clampPositiveDimension(raw.getOrElse(GlVideoSurfaceManager.YUV_PARAM_HEIGHT) { 0f })
        val maxCoordY = computeSafeMaxCoord(validRatioY, frameWidth, HALF_TEXEL_OFFSET)
        val maxCoordUV = computeSafeMaxCoord(validRatioUV, frameWidth, 1f)
        return YuvFrameShaderParams(
            crop = YuvPlaneCropParams(validRatioY, validRatioUV, maxCoordY, maxCoordUV),
            is16BitLe = is16BitLe,
            bitDepthMax = bitDepthMax,
            colorMatrix = colorMatrix,
            isFullRange = isFullRange,
            transfer = transfer,
            frameSize = PixelDimensions(frameWidth, frameHeight),
        )
    }

    /**
     * 根据经校验的插件视频帧几何裁剪区、独立 U/V 行步长与色彩属性构建着色器渲染参数。
     *
     * @param frame 经 64 位边界校验通过的插件视频帧。
     * @return 包含三平面精确裁剪与安全钳制边界的 [YuvFrameShaderParams]。
     */
    fun buildPluginYuvShaderParams(frame: ValidatedPluginVideoFrame): YuvFrameShaderParams {
        val texWidthY = frame.planeY.textureWidthTexels.toFloat()
        val texWidthU = frame.planeU.textureWidthTexels.toFloat()
        val texWidthV = frame.planeV.textureWidthTexels.toFloat()
        val yCrop =
            computeSinglePlaneCrop(
                cropLeftPx = frame.cropLeft.toFloat(),
                cropTopPx = frame.cropTop.toFloat(),
                cropWidthPx = frame.cropWidth.toFloat(),
                cropHeightPx = frame.cropHeight.toFloat(),
                texWidthPx = texWidthY,
                texHeightPx = frame.planeY.heightRows.toFloat(),
                validMaxPixelX = (frame.cropLeft + frame.cropWidth).toFloat(),
                validMaxPixelY = (frame.cropTop + frame.cropHeight).toFloat(),
            )
        val chromaLeft = frame.cropLeft * HALF_TEXEL_OFFSET
        val chromaTop = frame.cropTop * HALF_TEXEL_OFFSET
        val chromaWidth = frame.cropWidth * HALF_TEXEL_OFFSET
        val chromaHeight = frame.cropHeight * HALF_TEXEL_OFFSET
        val chromaMaxX = ((frame.cropLeft + frame.cropWidth + 1) / 2).toFloat().coerceAtMost(frame.planeU.validRowPixels.toFloat())
        val chromaMaxY = ((frame.cropTop + frame.cropHeight + 1) / 2).toFloat().coerceAtMost(frame.planeU.heightRows.toFloat())
        val uCrop =
            computeSinglePlaneCrop(
                cropLeftPx = chromaLeft,
                cropTopPx = chromaTop,
                cropWidthPx = chromaWidth,
                cropHeightPx = chromaHeight,
                texWidthPx = texWidthU,
                texHeightPx = frame.planeU.heightRows.toFloat(),
                validMaxPixelX = chromaMaxX,
                validMaxPixelY = chromaMaxY,
            )
        val vCrop =
            computeSinglePlaneCrop(
                cropLeftPx = chromaLeft,
                cropTopPx = chromaTop,
                cropWidthPx = chromaWidth,
                cropHeightPx = chromaHeight,
                texWidthPx = texWidthV,
                texHeightPx = frame.planeV.heightRows.toFloat(),
                validMaxPixelX = chromaMaxX,
                validMaxPixelY = chromaMaxY,
            )
        val colorMatrix =
            when (frame.colorSpace) {
                DecoderPluginContract.COLOR_SPACE_BT601 -> YuvColorMatrix.BT601
                DecoderPluginContract.COLOR_SPACE_BT2020 -> YuvColorMatrix.BT2020
                else -> YuvColorMatrix.BT709
            }
        val transfer =
            when (frame.colorTransfer) {
                DecoderPluginContract.COLOR_TRANSFER_ST2084 -> YuvTransferFunction.PQ
                DecoderPluginContract.COLOR_TRANSFER_HLG -> YuvTransferFunction.HLG
                else -> YuvTransferFunction.SDR
            }
        val isFullRange = frame.colorRange == DecoderPluginContract.COLOR_RANGE_FULL
        val is16BitLe = frame.is10Bit
        val validRatioY = clampValidRatio(frame.cropWidth.toFloat() / texWidthY)
        val validRatioUV = clampValidRatio(chromaWidth / texWidthU)
        return YuvFrameShaderParams(
            crop = YuvPlaneCropParams(validRatioY, validRatioUV, yCrop.maxU, uCrop.maxU),
            is16BitLe = is16BitLe,
            bitDepthMax = if (is16BitLe) BIT_DEPTH_MAX_10 else BIT_DEPTH_MAX_8,
            colorMatrix = colorMatrix,
            isFullRange = isFullRange,
            transfer = transfer,
            frameSize = PixelDimensions(frame.cropWidth, frame.cropHeight),
            customTriPlaneCrop = YuvTriPlaneCropRect(y = yCrop, u = uCrop, v = vCrop),
        )
    }

    @Suppress("LongParameterList") // 集中计算单平面在归一化纹理坐标系下的裁剪起点、跨度与半像素安全边界。
    private fun computeSinglePlaneCrop(
        cropLeftPx: Float,
        cropTopPx: Float,
        cropWidthPx: Float,
        cropHeightPx: Float,
        texWidthPx: Float,
        texHeightPx: Float,
        validMaxPixelX: Float,
        validMaxPixelY: Float,
    ): YuvSinglePlaneCropRect {
        val safeTexW = texWidthPx.coerceAtLeast(1f)
        val safeTexH = texHeightPx.coerceAtLeast(1f)
        val originU = (cropLeftPx / safeTexW).coerceIn(0f, 1f)
        val originV = (cropTopPx / safeTexH).coerceIn(0f, 1f)
        val spanU = (cropWidthPx / safeTexW).coerceIn(MIN_VALID_RATIO, 1f)
        val spanV = (cropHeightPx / safeTexH).coerceIn(MIN_VALID_RATIO, 1f)
        val minU = ((kotlin.math.floor(cropLeftPx.toDouble()).toFloat() + HALF_TEXEL_OFFSET) / safeTexW).coerceIn(0f, 1f)
        val minV = ((kotlin.math.floor(cropTopPx.toDouble()).toFloat() + HALF_TEXEL_OFFSET) / safeTexH).coerceIn(0f, 1f)
        val maxU = ((validMaxPixelX - HALF_TEXEL_OFFSET) / safeTexW).coerceIn(minU, 1f)
        val maxV = ((validMaxPixelY - HALF_TEXEL_OFFSET) / safeTexH).coerceIn(minV, 1f)
        return YuvSinglePlaneCropRect(
            originU = originU,
            originV = originV,
            spanU = spanU,
            spanV = spanV,
            minU = minU,
            minV = minV,
            maxU = maxU,
            maxV = maxV,
        )
    }

    fun computeYuvRangeParams(
        bitDepthMax: Float,
        isFullRange: Boolean,
    ): YuvRangeParams {
        val maxVal =
            if (bitDepthMax.isFinite() && bitDepthMax >= BIT_DEPTH_MAX_8) {
                bitDepthMax
            } else {
                BIT_DEPTH_MAX_8
            }
        val shift = (maxVal + 1f) / SHIFT_DIVISOR_8BIT
        val uvOffset = (CHROMA_CENTER_8BIT * shift) / maxVal
        if (isFullRange) {
            return YuvRangeParams(
                yOffset = 0f,
                yScale = 1f,
                uvOffset = uvOffset,
                uvScale = 1f,
            )
        }
        return YuvRangeParams(
            yOffset = (LIMITED_Y_MIN_8BIT * shift) / maxVal,
            yScale = maxVal / (LIMITED_Y_SPAN_8BIT * shift),
            uvOffset = uvOffset,
            uvScale = maxVal / (LIMITED_UV_SPAN_8BIT * shift),
        )
    }

    fun resolveColorMatrix(code: Float): YuvColorMatrix {
        if (!code.isFinite()) return YuvColorMatrix.BT709
        return when (code.roundToInt()) {
            GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT601 -> YuvColorMatrix.BT601
            GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT709 -> YuvColorMatrix.BT709
            GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT2020 -> YuvColorMatrix.BT2020
            else -> YuvColorMatrix.BT709
        }
    }

    fun resolveTransferFunction(code: Float): YuvTransferFunction {
        if (!code.isFinite()) return YuvTransferFunction.SDR
        return when (code.roundToInt()) {
            GlVideoSurfaceManager.YUV_TRANSFER_SDR -> YuvTransferFunction.SDR
            GlVideoSurfaceManager.YUV_TRANSFER_PQ -> YuvTransferFunction.PQ
            GlVideoSurfaceManager.YUV_TRANSFER_HLG -> YuvTransferFunction.HLG
            else -> YuvTransferFunction.SDR
        }
    }

    fun colorMatrix3x3(colorMatrix: YuvColorMatrix): FloatArray = colorMatrixRef(colorMatrix).copyOf()

    fun colorMatrixRef(colorMatrix: YuvColorMatrix): FloatArray =
        when (colorMatrix) {
            YuvColorMatrix.BT601 -> bt601Matrix
            YuvColorMatrix.BT709 -> bt709Matrix
            YuvColorMatrix.BT2020 -> bt2020Matrix
        }

    fun resolveTextureFilter(is16BitLe: Boolean): Int = if (is16BitLe) GLES20.GL_NEAREST else GLES20.GL_LINEAR

    private fun clampValidRatio(ratio: Float): Float =
        if (ratio.isFinite() && ratio > 0f) {
            ratio.coerceIn(MIN_VALID_RATIO, 1f)
        } else {
            1f
        }

    private fun isFlagEnabled(flag: Float): Boolean = flag.isFinite() && flag >= FLAG_THRESHOLD

    private fun resolveBitDepthMax(
        is16BitLe: Boolean,
        rawBitDepth: Float,
    ): Float {
        if (!is16BitLe) return BIT_DEPTH_MAX_8
        return if (rawBitDepth.isFinite() && rawBitDepth > 0f) {
            rawBitDepth.coerceIn(BIT_DEPTH_MAX_8, BIT_DEPTH_MAX_16)
        } else {
            BIT_DEPTH_MAX_10
        }
    }

    private fun clampPositiveDimension(value: Float): Int =
        if (value.isFinite() && value > 0f) {
            value.roundToInt().coerceAtLeast(0)
        } else {
            0
        }

    private fun computeSafeMaxCoord(
        validRatio: Float,
        frameWidth: Int,
        pixelMargin: Float,
    ): Float {
        if (validRatio >= 1f || frameWidth <= 1 || pixelMargin >= frameWidth) return validRatio
        return (validRatio * (1f - pixelMargin / frameWidth)).coerceIn(0f, validRatio)
    }
}

/** 负责按 [VideoScaleMode] 与缩放倍率计算视频视口目标边界及越界源/目标同步裁剪。 */
private object GlSurfaceGeometry {
    fun computeDestinationBounds(
        viewportWidth: Int,
        viewportHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
        mode: VideoScaleMode,
        zoom: Float = 1f,
    ): PixelBounds {
        if (viewportWidth <= 0 || viewportHeight <= 0) return PixelBounds(0, 0, 1, 1)
        val clampedZoom = zoom.coerceIn(MIN_VIDEO_ZOOM, MAX_VIDEO_ZOOM)
        if (videoWidth <= 0 || videoHeight <= 0) {
            val targetW = (viewportWidth * clampedZoom).roundToInt().coerceAtLeast(1)
            val targetH = (viewportHeight * clampedZoom).roundToInt().coerceAtLeast(1)
            val left = (viewportWidth - targetW) / 2
            val top = (viewportHeight - targetH) / 2
            return PixelBounds(left, top, left + targetW, top + targetH)
        }
        val ratio =
            when (mode) {
                VideoScaleMode.FIT_SCREEN -> viewportWidth.toFloat() / viewportHeight.toFloat()
                VideoScaleMode.RATIO_16_9 -> 16f / 9f
                VideoScaleMode.RATIO_4_3 -> 4f / 3f
                else -> videoWidth.toFloat() / videoHeight.toFloat()
            }
        val fitHeight = minOf(viewportHeight.toFloat(), viewportWidth.toFloat() / ratio)
        val displayHeight =
            when (mode) {
                VideoScaleMode.FIT_SCREEN -> viewportHeight.toFloat()
                VideoScaleMode.ORIGINAL_CENTER -> videoHeight.toFloat()
                VideoScaleMode.FILL_CROP -> maxOf(viewportHeight.toFloat(), viewportWidth.toFloat() / ratio)
                else -> fitHeight
            }
        val targetWidth = (displayHeight * ratio * clampedZoom).roundToInt().coerceAtLeast(1)
        val targetHeight = (displayHeight * clampedZoom).roundToInt().coerceAtLeast(1)
        val left = (viewportWidth - targetWidth) / 2
        val top = (viewportHeight - targetHeight) / 2
        return PixelBounds(left, top, left + targetWidth, top + targetHeight)
    }

    fun clipBoundsToViewport(
        src: PixelBounds?,
        dst: PixelBounds,
        viewportWidth: Int,
        viewportHeight: Int,
    ): Pair<PixelBounds?, PixelBounds> {
        val dstW = dst.right - dst.left
        val dstH = dst.bottom - dst.top
        if (dstW <= 0 || dstH <= 0 || viewportWidth <= 0 || viewportHeight <= 0) return src to dst
        val clippedLeft = dst.left.coerceIn(0, viewportWidth)
        val clippedTop = dst.top.coerceIn(0, viewportHeight)
        val clippedRight = dst.right.coerceIn(clippedLeft, viewportWidth)
        val clippedBottom = dst.bottom.coerceIn(clippedTop, viewportHeight)
        if (clippedLeft == dst.left && clippedTop == dst.top &&
            clippedRight == dst.right && clippedBottom == dst.bottom
        ) {
            return src to dst
        }
        val clippedDst =
            PixelBounds(
                clippedLeft,
                clippedTop,
                clippedRight.coerceAtLeast(clippedLeft + 1),
                clippedBottom.coerceAtLeast(clippedTop + 1),
            )
        val srcW = (src?.right ?: 0) - (src?.left ?: 0)
        val srcH = (src?.bottom ?: 0) - (src?.top ?: 0)
        if (src == null || srcW <= 0 || srcH <= 0) return src to clippedDst
        val cropLeft = (src.left + (clippedDst.left - dst.left) * srcW.toFloat() / dstW).roundToInt().coerceIn(src.left, src.right - 1)
        val cropTop = (src.top + (clippedDst.top - dst.top) * srcH.toFloat() / dstH).roundToInt().coerceIn(src.top, src.bottom - 1)
        val cropRight =
            (src.left + (clippedDst.right - dst.left) * srcW.toFloat() / dstW)
                .roundToInt()
                .coerceIn(cropLeft + 1, src.right)
        val cropBottom =
            (src.top + (clippedDst.bottom - dst.top) * srcH.toFloat() / dstH)
                .roundToInt()
                .coerceIn(cropTop + 1, src.bottom)
        return PixelBounds(cropLeft, cropTop, cropRight, cropBottom) to clippedDst
    }
}
