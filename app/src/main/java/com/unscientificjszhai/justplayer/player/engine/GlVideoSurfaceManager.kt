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
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

/**
 * 管理视频输出表面，在不修改外部 `videoView` 布局尺寸的前提下，实现全部六种 [VideoScaleMode]
 * 画幅缩放、黑边清屏以及 OpenGL ES 2 / Android Surface 直出两种后端切换。
 *
 * - `useOpenGl = true`：在专用 EGL/GLES2 渲染线程创建 `SurfaceTexture` 接收解码器帧，
 *   计算与 [PausedVideoLayer] 一致的视口矩形渲染至 `videoView.holder.surface`，
 *   并按需对硬件解码输出的 HDR10 ST.2084 帧执行 BT.2020 → BT.709 sRGB 色调映射。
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

    // OpenGL ES 2 后端状态（仅在 glThread 上读写）
    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var eglPbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var boundWindowSurface: Surface? = null
    private var program = 0
    private var oesTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var hasReceivedFrame = false
    private var glSurfaceWidth = 0
    private var glSurfaceHeight = 0
    private val stMatrix = FloatArray(MATRIX_SIZE)
    private var vertexBuffer: FloatBuffer? = null

    // Android SurfaceControl 直出后端状态
    private var directBackdrop: SurfaceControl? = null
    private var directVideoControl: SurfaceControl? = null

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
            setupDirectLayers(view)
        }
    }

    /** 宿主 `SurfaceView` 表面销毁时释放窗口表面，避免解码器向失效窗口提交缓冲区。 */
    fun onTargetSurfaceDestroyed() {
        if (useOpenGl) {
            val handler = glHandler ?: return
            val latch = CountDownLatch(1)
            handler.post {
                try {
                    destroyEglWindowOnlyLocked()
                } finally {
                    latch.countDown()
                }
            }
            latch.await(GL_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } else {
            releaseDirectLayers()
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
                    glHandler?.post {
                        glSurfaceWidth = w
                        glSurfaceHeight = h
                        if (hasReceivedFrame && eglSurface != EGL14.EGL_NO_SURFACE) {
                            renderCurrentFrameLocked()
                        }
                    }
                }
            }
        } else {
            val view = synchronized(lock) { targetView } ?: return
            layoutDirectLayers(view)
        }
    }

    /** 等待 GL 渲染线程上已排队的帧绘制任务全部提交完毕，用于暂停前确保屏幕上画面稳定。 */
    fun drainPendingDraws() {
        if (!useOpenGl || closed) return
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        if (handler.post { latch.countDown() }) {
            latch.await(GL_DRAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** 解除视图绑定并销毁底层渲染管线与线程。 */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            targetView = null
        }
        onDecoderSurfaceChanged(null)
        if (useOpenGl) {
            val handler = glHandler
            if (handler != null) {
                val latch = CountDownLatch(1)
                handler.post {
                    try {
                        releaseAllGlResourcesLocked()
                    } finally {
                        latch.countDown()
                    }
                }
                latch.await(GL_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
            glThread?.quitSafely()
            glThread = null
            glHandler = null
        } else {
            releaseDirectLayers()
        }
        synchronized(lock) { currentDecoderSurface = null }
    }

    private fun ensureGlThread() {
        synchronized(lock) {
            if (glThread != null) return
            val thread = HandlerThread("JustPlayerGlVideo").apply { start() }
            glThread = thread
            glHandler = Handler(thread.looper)
        }
    }

    private fun runOnGlSync(block: () -> Unit) {
        val handler = glHandler ?: return
        val latch = CountDownLatch(1)
        handler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        latch.await(GL_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun ensureDecoderSurfaceLocked() {
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            initEglContextLocked()
        }
        if (eglDisplay == EGL14.EGL_NO_DISPLAY || eglContext == EGL14.EGL_NO_CONTEXT) return
        val activeSurface =
            when {
                eglSurface != EGL14.EGL_NO_SURFACE -> eglSurface
                eglPbufferSurface != EGL14.EGL_NO_SURFACE -> eglPbufferSurface
                else -> return
            }
        if (!EGL14.eglMakeCurrent(eglDisplay, activeSurface, activeSurface, eglContext)) return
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
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            initEglContextLocked()
        }
        val contextReady = eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT
        if (!contextReady) return
        val reused =
            eglSurface != EGL14.EGL_NO_SURFACE &&
                boundWindowSurface === windowSurface &&
                windowSurface.isValid &&
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
        if (reused) {
            glSurfaceWidth = width
            glSurfaceHeight = height
            ensureDecoderSurfaceLocked()
            return
        }
        destroyEglWindowOnlyLocked()
        val config = eglConfig ?: return
        val created = createWindowSurfaceWithRetryLocked(config, windowSurface) ?: return
        eglSurface = created
        boundWindowSurface = windowSurface
        glSurfaceWidth = width
        glSurfaceHeight = height
        if (EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            ensureDecoderSurfaceLocked()
        } else {
            destroyEglWindowOnlyLocked()
        }
    }

    private fun createWindowSurfaceWithRetryLocked(
        config: EGLConfig,
        windowSurface: Surface,
    ): EGLSurface? {
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        repeat(EGL_CREATE_MAX_ATTEMPTS) { attempt ->
            if (!windowSurface.isValid) return null
            val created = EGL14.eglCreateWindowSurface(eglDisplay, config, windowSurface, surfaceAttribs, 0)
            if (created != null && created != EGL14.EGL_NO_SURFACE) return created
            if (attempt + 1 < EGL_CREATE_MAX_ATTEMPTS) {
                try {
                    Thread.sleep(EGL_CREATE_RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
        return null
    }

    private fun initEglContextLocked() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return
        val config = chooseEglConfig(display, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT)
            ?: chooseEglConfig(display, EGL14.EGL_WINDOW_BIT)
        if (config == null) {
            EGL14.eglTerminate(display)
            return
        }
        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        val context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (context == null || context == EGL14.EGL_NO_CONTEXT) {
            EGL14.eglTerminate(display)
            return
        }
        val pbufferAttribs =
            intArrayOf(
                EGL14.EGL_WIDTH,
                PBUFFER_SIDE_PX,
                EGL14.EGL_HEIGHT,
                PBUFFER_SIDE_PX,
                EGL14.EGL_NONE,
            )
        val pbuffer = EGL14.eglCreatePbufferSurface(display, config, pbufferAttribs, 0)
        eglDisplay = display
        eglConfig = config
        eglContext = context
        eglPbufferSurface = if (pbuffer != null && pbuffer != EGL14.EGL_NO_SURFACE) pbuffer else EGL14.EGL_NO_SURFACE
    }

    private fun chooseEglConfig(
        display: EGLDisplay,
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
        val matched = EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        return if (matched && numConfigs[0] > 0) configs[0] else null
    }

    private fun initGlPipelineLocked() {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER_SOURCE)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER_SOURCE)
        val linked = GLES20.glCreateProgram()
        GLES20.glAttachShader(linked, vertexShader)
        GLES20.glAttachShader(linked, fragmentShader)
        GLES20.glLinkProgram(linked)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        program = linked

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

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

    private fun createDecoderSurfaceTextureLocked() {
        val texture = SurfaceTexture(oesTextureId)
        texture.setOnFrameAvailableListener(
            {
                if (closed) return@setOnFrameAvailableListener
                val hasWindow = eglSurface != EGL14.EGL_NO_SURFACE
                val targetSurface = if (hasWindow) eglSurface else eglPbufferSurface
                if (targetSurface == EGL14.EGL_NO_SURFACE) return@setOnFrameAvailableListener
                if (!EGL14.eglMakeCurrent(eglDisplay, targetSurface, targetSurface, eglContext)) {
                    return@setOnFrameAvailableListener
                }
                try {
                    texture.updateTexImage()
                    texture.getTransformMatrix(stMatrix)
                    hasReceivedFrame = true
                    if (hasWindow && renderCurrentFrameLocked()) {
                        markFrameRendered()
                    }
                } catch (_: Exception) {
                    // 表面切换瞬间的更新异常忽略，等待下一帧。
                }
            },
            glHandler,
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
        if (eglSurface == EGL14.EGL_NO_SURFACE) return
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return
        GLES20.glViewport(0, 0, glSurfaceWidth.coerceAtLeast(1), glSurfaceHeight.coerceAtLeast(1))
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun renderCurrentFrameLocked(): Boolean {
        if (eglSurface == EGL14.EGL_NO_SURFACE || program == 0) return false
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return false
        val sw = glSurfaceWidth.coerceAtLeast(1)
        val sh = glSurfaceHeight.coerceAtLeast(1)
        GLES20.glViewport(0, 0, sw, sh)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val dst = computeDestinationRect(sw, sh, videoWidth, videoHeight, scaleMode, videoZoom)
        val glY = sh - dst.bottom
        GLES20.glViewport(dst.left, glY, dst.width().coerceAtLeast(1), dst.height().coerceAtLeast(1))

        GLES20.glUseProgram(program)
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        val matLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        val toneLoc = GLES20.glGetUniformLocation(program, "uToneMap")
        val samplerLoc = GLES20.glGetUniformLocation(program, "uTexture")

        val vertices = vertexBuffer ?: return false
        vertices.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, vertices)
        vertices.position(2)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, STRIDE_BYTES, vertices)

        GLES20.glUniformMatrix4fv(matLoc, 1, false, stMatrix, 0)
        GLES20.glUniform1i(toneLoc, if (toneMapHdrInShader) 1 else 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(samplerLoc, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, QUAD_VERTEX_COUNT)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(texLoc)
        return EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    private fun destroyEglWindowOnlyLocked() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                if (EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                    GLES20.glFinish()
                }
                if (eglPbufferSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, eglPbufferSurface, eglPbufferSurface, eglContext)
                } else {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                eglSurface = EGL14.EGL_NO_SURFACE
            }
        }
        boundWindowSurface = null
    }

    private fun releaseAllGlResourcesLocked() {
        val oldSurface = synchronized(lock) { currentDecoderSurface.also { currentDecoderSurface = null } }
        oldSurface?.release()
        surfaceTexture?.setOnFrameAvailableListener(null)
        surfaceTexture?.release()
        surfaceTexture = null
        hasReceivedFrame = false
        boundWindowSurface = null
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (eglSurface != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                GLES20.glFinish()
            }
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (program != 0) {
                GLES20.glDeleteProgram(program)
                program = 0
            }
            if (oesTextureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                oesTextureId = 0
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglPbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglPbufferSurface)
                eglPbufferSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            EGL14.eglTerminate(eglDisplay)
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun setupDirectLayers(view: SurfaceView) {
        if (directVideoControl != null) {
            layoutDirectLayers(view)
            return
        }
        val parent = view.surfaceControl ?: return
        val backdrop =
            SurfaceControl
                .Builder()
                .setName("JustPlayer 直出底色")
                .setParent(parent)
                .setBufferSize(1, 1)
                .setFormat(PixelFormat.RGBA_8888)
                .setOpaque(true)
                .build()
        val bgSurface = Surface(backdrop)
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
        directBackdrop = backdrop
        directVideoControl = videoLayer
        val surface = Surface(videoLayer)
        synchronized(lock) { currentDecoderSurface = surface }
        layoutDirectLayers(view)
        onDecoderSurfaceChanged(surface)
    }

    @Suppress("DEPRECATION")
    private fun layoutDirectLayers(view: SurfaceView) {
        val backdrop = directBackdrop ?: return
        val videoLayer = directVideoControl ?: return
        if (view.width <= 0 || view.height <= 0) return
        val viewport = view.holder.surfaceFrame
        val vpW = viewport.width().takeIf { it > 0 } ?: view.width
        val vpH = viewport.height().takeIf { it > 0 } ?: view.height
        val dst = computeDestinationRect(vpW, vpH, videoWidth, videoHeight, scaleMode, videoZoom)
        val srcW = bufferWidth.takeIf { it > 0 } ?: videoWidth
        val srcH = bufferHeight.takeIf { it > 0 } ?: videoHeight
        val rawSrc = if (srcW > 0 && srcH > 0) Rect(0, 0, srcW, srcH) else null
        val (clippedSrc, clippedDst) = clipGeometryToViewport(rawSrc, dst, vpW, vpH)
        SurfaceControl.Transaction().use { tx ->
            if (rawSrc != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                tx.setBufferSize(videoLayer, srcW, srcH)
            }
            tx
                .setLayer(backdrop, DIRECT_BACKDROP_LAYER_Z)
                .setGeometry(backdrop, Rect(0, 0, 1, 1), Rect(0, 0, vpW, vpH), Surface.ROTATION_0)
                .setVisibility(backdrop, true)
                .setLayer(videoLayer, DIRECT_VIDEO_LAYER_Z)
                .setGeometry(videoLayer, clippedSrc, clippedDst, Surface.ROTATION_0)
                .setVisibility(videoLayer, true)
                .apply()
        }
    }

    private fun releaseDirectLayers() {
        val oldSurface = synchronized(lock) { currentDecoderSurface.also { currentDecoderSurface = null } }
        val videoLayer = directVideoControl.also { directVideoControl = null }
        val backdrop = directBackdrop.also { directBackdrop = null }
        if (oldSurface != null) onDecoderSurfaceChanged(null)
        SurfaceControl.Transaction().use { tx ->
            videoLayer?.let { tx.reparent(it, null) }
            backdrop?.let { tx.reparent(it, null) }
            tx.apply()
        }
        oldSurface?.release()
        videoLayer?.release()
        backdrop?.release()
    }

    private fun compileShader(
        type: Int,
        source: String,
    ): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        return shader
    }

    /** 提供与 [PausedVideoLayer] 及 [SubtitleOverlayRenderer] 一致的缩放视口计算和 GL 着色器源码。 */
    internal companion object {
        private val QUAD_VERTICES =
            floatArrayOf(
                -1f, -1f, 0f, 0f,
                1f, -1f, 1f, 0f,
                -1f, 1f, 0f, 1f,
                1f, 1f, 1f, 1f,
            )

        private const val VERTEX_SHADER_SOURCE =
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

        private const val FRAGMENT_SHADER_SOURCE =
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

        private fun PixelBounds.toRect(): Rect = Rect(left, top, right, bottom)
    }
}
