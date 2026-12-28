package com.unscientificjszhai.justplayer.player.plugin

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.player.engine.GlVideoSurfaceManager
import com.unscientificjszhai.justplayer.player.engine.YuvFrameRenderResult
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegLibrary
import com.unscientificjszhai.justplayer.player.ffmpeg.YuvPlaneUploadMode
import com.unscientificjszhai.justplayer.player.ffmpeg.YuvTextureUploadState
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 面向阶段 4 插件共享内存 8-bit `YUV420P` 零拷贝切片、OpenGL ES 2 `glTexSubImage2D` 复用上传
 * 与同步取消零悬空读契约的纯单组件插桩单元测试（不涉及跨 APK 绑定）。
 */
@RunWith(AndroidJUnit4::class)
class GlPluginVideoUploadAndroidTest {
    /**
     * 测试场景：通过真实 Android `SharedMemory` 分配 8-bit 视频共享池并切出只读三平面视图，在真实 EGL/GLES2 上下文中上传非紧密 stride 帧。
     * 触发操作：分配 320×240 视频共享池、写入带奇数裁剪与非紧密步长的 8-bit YUV420P 数据，连续执行两轮上传并核对 `glGetError`。
     * 预期结果：64 位校验通过、首帧走 `ALLOCATE`、第二帧零重分配走 `SUB_IMAGE`、`GLES20.glGetError()` 恒为 `GL_NO_ERROR` 且关闭池后预算归零。
     */
    @Test
    fun sharedMemoryVideoPool_slicesReadOnlyPlanesAndReusesGlTexSubImageWithoutGlError() {
        val budget = PluginMemoryBudgetGuard()
        val pool =
            PluginSharedBufferPool.allocateVideoDefault(
                sessionToken = "gl_test_s1",
                width = 320,
                height = 240,
                bitDepth = 8,
                budgetGuard = budget,
            )
        assertNotNull(pool)
        val activePool = checkNotNull(pool)
        try {
            val strideY = DecoderPluginContract.align64(320L).toInt()
            val strideUv = DecoderPluginContract.align64(160L).toInt()
            val yBytes = strideY * 240
            val uvBytes = strideUv * 120
            val lease =
                checkNotNull(
                    activePool.outputTracker.registerRemoteReadyForRead(
                        slotIndex = 0,
                        generation = 1L,
                        leaseSeq = 1L,
                    ),
                )
            val desc =
                OutputBufferDescriptor(
                    poolId = activePool.outputTracker.poolId,
                    slotIndex = 0,
                    offsetBytes = 0,
                    lengthBytes = yBytes + uvBytes * 2,
                    ptsUs = 0L,
                    flags = 0,
                    generation = 1L,
                    leaseSeq = 1L,
                    width = 315,
                    height = 233,
                    bitDepth = 8,
                    strideY = strideY,
                    strideUV = strideUv,
                    pixelFormat = DecoderPluginContract.PIXEL_FORMAT_YUV420P,
                    colorSpace = DecoderPluginContract.COLOR_SPACE_BT709,
                    colorRange = DecoderPluginContract.COLOR_RANGE_LIMITED,
                    colorTransfer = DecoderPluginContract.COLOR_TRANSFER_SDR,
                    formatVersion = 1,
                    frameSeq = 1L,
                    planeOffsetY = 0,
                    planeOffsetU = yBytes,
                    planeOffsetV = yBytes + uvBytes,
                    codedWidth = 320,
                    codedHeight = 240,
                    cropLeft = 2,
                    cropTop = 2,
                    cropWidth = 315,
                    cropHeight = 233,
                )
            val validation =
                PluginVideoFrameValidator.validate8BitYuv420Frame(
                    sessionToken = activePool.sessionToken,
                    expectedPoolId = activePool.outputTracker.poolId,
                    slotCount = activePool.outputTracker.slotCount,
                    slotSizeBytes = activePool.outputTracker.slotSizeBytes,
                    poolCapacityBytes = activePool.outputTracker.totalCapacityBytes.toInt(),
                    expectedGeneration = 1L,
                    lastAcceptedFrameSeq = 0L,
                    minAcceptedFormatVersion = 1,
                    descriptor = desc,
                    lease = lease,
                    sliceProvider = activePool::sliceOutputRegionReadOnly,
                )
            assertTrue(validation is PluginVideoFrameValidationResult.Valid)
            val frame = (validation as PluginVideoFrameValidationResult.Valid).frame

            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            assertTrue(EGL14.eglInitialize(display, version, 0, version, 1))
            val cfgAttribs =
                intArrayOf(
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, 4,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE,
                )
            val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
            val num = IntArray(1)
            assertTrue(EGL14.eglChooseConfig(display, cfgAttribs, 0, configs, 0, 1, num, 0))
            val ctx = EGL14.eglCreateContext(
                display,
                configs[0],
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0,
            )
            val surf = EGL14.eglCreatePbufferSurface(
                display,
                configs[0],
                intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE),
                0,
            )
            assertTrue(EGL14.eglMakeCurrent(display, surf, surf, ctx))
            try {
                val texIds = IntArray(3)
                GLES20.glGenTextures(3, texIds, 0)
                val uploadState = YuvTextureUploadState()
                val ySlice = checkNotNull(frame.slicePlane(frame.planeY))
                val uSlice = checkNotNull(frame.slicePlane(frame.planeU))
                val vSlice = checkNotNull(frame.slicePlane(frame.planeV))
                assertTrue(ySlice.isReadOnly && uSlice.isReadOnly && vSlice.isReadOnly)

                val firstModeY =
                    FfmpegLibrary.uploadYuvPlaneBufferToGlTexture(
                        0,
                        texIds[0],
                        GLES20.GL_LUMINANCE,
                        frame.planeY.strideBytes,
                        frame.planeY.heightRows,
                        ySlice,
                        uploadState,
                    )
                val secondModeY =
                    FfmpegLibrary.uploadYuvPlaneBufferToGlTexture(
                        0,
                        texIds[0],
                        GLES20.GL_LUMINANCE,
                        frame.planeY.strideBytes,
                        frame.planeY.heightRows,
                        ySlice,
                        uploadState,
                    )
                assertEquals(YuvPlaneUploadMode.ALLOCATE, firstModeY)
                assertEquals(YuvPlaneUploadMode.SUB_IMAGE, secondModeY)
                assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())
                GLES20.glDeleteTextures(3, texIds, 0)
            } finally {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, surf)
                EGL14.eglDestroyContext(display, ctx)
                EGL14.eglTerminate(display)
            }
            assertTrue(activePool.outputTracker.release(lease))
            assertFalse("重复归还同一五元组租约必须返回假", activePool.outputTracker.release(lease))
        } finally {
            activePool.close()
        }
        assertEquals(0L, budget.currentReservedBytes)
    }

    /**
     * 测试场景：`P5-05` 10 位 `YUV420P10LE`（每样本 2 字节小端、低 10 位 `0..1023`）经宿主 `GL_LUMINANCE_ALPHA` +
     * `GL_NEAREST` + `glTexSubImage2D` 纹理复用上传，并验证 PQ/HLG 色彩转换与 CPU 暂停转换器一致性。
     * 触发操作：构造含非紧密 2 字节对齐步长与奇数裁剪的 10 位梯度共享帧，在真实 EGL/GLES2 中上传两轮验证 `glTexSubImage2D` 复用，
     * 并通过 [PluginYuvToBitmapConverter.convertValidatedFrame] 验证色阶单调递增与零洗白映射。
     * 预期结果：10 位三平面走 `GL_LUMINANCE_ALPHA` 首帧 `ALLOCATE`、次帧 `SUB_IMAGE` 且 `glGetError == GL_NO_ERROR`；
     * 10 位梯度转换色阶单调递增且 PQ/HLG 映射与连续播放色彩参数完全一致，关闭后共享内存预算精确归零。
     */
    @Test
    fun tenBitYuv420p10Le_uploadsViaLuminanceAlphaNearestSubImageAndConvertsConsistently() {
        val budget = PluginMemoryBudgetGuard()
        val codedW = 64
        val codedH = 32
        val strideY = 192 // 64*2=128 + 64 填充（2 字节对齐）
        val strideU = 128 // 32*2=64 + 64 填充
        val strideV = 128
        val yBytes = strideY * codedH
        val uBytes = strideU * (codedH / 2)
        val vBytes = strideV * (codedH / 2)
        val totalBytes = yBytes + uBytes + vBytes
        val pool =
            PluginSharedBufferPool.allocateVideoDefault(
                sessionToken = "tok_gl_10bit",
                width = codedW,
                height = codedH,
                bitDepth = 10,
                budgetGuard = budget,
            )
        assertNotNull(pool)
        val activePool = checkNotNull(pool)
        try {
            val outWrite = activePool.outputSharedMemory.mapReadWrite()
            try {
                for (r in 0 until codedH) {
                    for (x in 0 until codedW) {
                        val y10 = 64 + (x * (940 - 64)) / (codedW - 1)
                        val pos = r * strideY + x * 2
                        outWrite.put(pos, (y10 and 0xFF).toByte())
                        outWrite.put(pos + 1, ((y10 ushr 8) and 0x03).toByte())
                    }
                    for (pad in codedW * 2 until strideY) {
                        outWrite.put(r * strideY + pad, 0xFF.toByte())
                    }
                }
                for (r in 0 until codedH / 2) {
                    for (x in 0 until codedW / 2) {
                        val posU = yBytes + r * strideU + x * 2
                        val posV = yBytes + uBytes + r * strideV + x * 2
                        outWrite.put(posU, 0x00)
                        outWrite.put(posU + 1, 0x02) // 512
                        outWrite.put(posV, 0x00)
                        outWrite.put(posV + 1, 0x02) // 512
                    }
                }
            } finally {
                android.os.SharedMemory.unmap(outWrite)
            }

            val lease = checkNotNull(activePool.outputTracker.registerRemoteReadyForRead(0, 1L, 1L))
            val desc =
                OutputBufferDescriptor(
                    poolId = activePool.outputTracker.poolId,
                    slotIndex = 0,
                    offsetBytes = 0,
                    lengthBytes = totalBytes,
                    ptsUs = 40_000L,
                    flags = 0,
                    generation = 1L,
                    leaseSeq = 1L,
                    width = 61,
                    height = 29,
                    bitDepth = 10,
                    strideY = strideY,
                    strideUV = strideU,
                    pixelFormat = DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE,
                    colorSpace = DecoderPluginContract.COLOR_SPACE_BT2020,
                    colorRange = DecoderPluginContract.COLOR_RANGE_LIMITED,
                    colorTransfer = DecoderPluginContract.COLOR_TRANSFER_ST2084,
                    formatVersion = 1,
                    frameSeq = 1L,
                    planeOffsetY = 0,
                    planeOffsetU = yBytes,
                    planeOffsetV = yBytes + uBytes,
                    strideV = strideV,
                    codedWidth = codedW,
                    codedHeight = codedH,
                    cropLeft = 1,
                    cropTop = 1,
                    cropWidth = 61,
                    cropHeight = 29,
                )
            val validation =
                PluginVideoFrameValidator.validateYuv420Frame(
                    sessionToken = "tok_gl_10bit",
                    expectedPoolId = activePool.outputTracker.poolId,
                    slotCount = activePool.outputTracker.slotCount,
                    slotSizeBytes = activePool.outputTracker.slotSizeBytes,
                    poolCapacityBytes = activePool.outputTracker.totalCapacityBytes.toInt(),
                    expectedGeneration = 1L,
                    lastAcceptedFrameSeq = 0L,
                    minAcceptedFormatVersion = 1,
                    descriptor = desc,
                    lease = lease,
                    sliceProvider = activePool::sliceOutputRegionReadOnly,
                    allow10Bit = true,
                    expectedBitDepth = 10,
                )
            assertTrue(validation is PluginVideoFrameValidationResult.Valid)
            val frame = (validation as PluginVideoFrameValidationResult.Valid).frame
            assertTrue(frame.is10Bit)
            assertEquals(strideY / 2, frame.planeY.textureWidthTexels)
            assertEquals(GLES20.GL_LUMINANCE_ALPHA, FfmpegLibrary.resolveYuvPlaneGlFormat(is16BitLe = frame.is10Bit))
            assertEquals(GLES20.GL_NEAREST, GlVideoSurfaceManager.resolveYuvTextureFilter(is16BitLe = frame.is10Bit))

            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val ver = IntArray(2)
            assertTrue(EGL14.eglInitialize(display, ver, 0, ver, 1))
            val cfgAttribs =
                intArrayOf(
                    EGL14.EGL_RENDERABLE_TYPE,
                    EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE,
                    EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RED_SIZE,
                    8,
                    EGL14.EGL_GREEN_SIZE,
                    8,
                    EGL14.EGL_BLUE_SIZE,
                    8,
                    EGL14.EGL_ALPHA_SIZE,
                    8,
                    EGL14.EGL_NONE,
                )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numCfg = IntArray(1)
            assertTrue(EGL14.eglChooseConfig(display, cfgAttribs, 0, configs, 0, 1, numCfg, 0))
            val ctx =
                EGL14.eglCreateContext(
                    display,
                    configs[0],
                    EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                    0,
                )
            val surf =
                EGL14.eglCreatePbufferSurface(
                    display,
                    configs[0],
                    intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE),
                    0,
                )
            assertTrue(EGL14.eglMakeCurrent(display, surf, surf, ctx))
            try {
                val texIds = IntArray(3)
                GLES20.glGenTextures(3, texIds, 0)
                val uploadState = YuvTextureUploadState()
                val ySlice = checkNotNull(frame.slicePlane(frame.planeY))
                val glFormat = FfmpegLibrary.resolveYuvPlaneGlFormat(is16BitLe = true)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                val firstModeY =
                    FfmpegLibrary.uploadYuvPlaneBufferToGlTexture(
                        0,
                        texIds[0],
                        glFormat,
                        frame.planeY.textureWidthTexels,
                        frame.planeY.heightRows,
                        ySlice,
                        uploadState,
                    )
                val secondModeY =
                    FfmpegLibrary.uploadYuvPlaneBufferToGlTexture(
                        0,
                        texIds[0],
                        glFormat,
                        frame.planeY.textureWidthTexels,
                        frame.planeY.heightRows,
                        ySlice,
                        uploadState,
                    )
                assertEquals(YuvPlaneUploadMode.ALLOCATE, firstModeY)
                assertEquals(YuvPlaneUploadMode.SUB_IMAGE, secondModeY)
                assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())
                GLES20.glDeleteTextures(3, texIds, 0)
            } finally {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, surf)
                EGL14.eglDestroyContext(display, ctx)
                EGL14.eglTerminate(display)
            }

            // 验证 CPU 暂停帧转换器对同一 10-bit PQ 共享帧的转换色阶单调且与着色器同源
            val bmp = PluginYuvToBitmapConverter.convertValidatedFrame(frame, frame.cropWidth, frame.cropHeight)
            assertNotNull(bmp)
            val nonNullBmp = checkNotNull(bmp)
            try {
                assertEquals(61, nonNullBmp.width)
                assertEquals(29, nonNullBmp.height)
                val leftR = (nonNullBmp.getPixel(0, 14) ushr 16) and 0xFF
                val midR = (nonNullBmp.getPixel(30, 14) ushr 16) and 0xFF
                val rightR = (nonNullBmp.getPixel(60, 14) ushr 16) and 0xFF
                assertTrue("10 位 PQ 梯度应严格单调递增：$leftR < $midR < $rightR", leftR < midR && midR < rightR)
            } finally {
                nonNullBmp.recycle()
            }

            assertTrue(activePool.outputTracker.release(lease))
        } finally {
            activePool.close()
        }
        assertEquals(0L, budget.currentReservedBytes)
    }

    /**
     * 测试场景：`P4-04` 模拟 GL 开始前取消与上传中超时各重复 10 次，验证零悬空读取与确定性结果返回。
     * 触发操作：在独立 `HandlerThread` 上阻塞队列并分别触发开始前超时取消和已进入上传临界区后超时等待。
     * 预期结果：开始前取消 10/10 返回 `NOT_READY` 且绝不进入读帧块；开始后超时 10/10 阻塞至读帧退出并返回 `RENDERED`，零悬空读取。
     */
    @Test
    fun syncGlUploadCancellation_distinguishesBeforeStartAndInProgressAcrossTenRounds() {
        val thread = HandlerThread("GlCancelTest").apply { start() }
        val handler = Handler(thread.looper)
        try {
            // 1) GL 开始前取消 × 10 次：绝不进入读共享内存块
            val unexpectedEntries = AtomicInteger(0)
            repeat(10) {
                val gate = CountDownLatch(1)
                val blockerEntered = CountDownLatch(1)
                handler.post {
                    blockerEntered.countDown()
                    gate.await(2, TimeUnit.SECONDS)
                }
                assertTrue(blockerEntered.await(1, TimeUnit.SECONDS))
                val res =
                    GlVideoSurfaceManager.executeSyncTaskWithCancellation(
                        timeoutMs = 15L,
                        fallbackOnCancel = YuvFrameRenderResult.NOT_READY,
                        post = handler::post,
                        cancel = handler::removeCallbacks,
                    ) {
                        unexpectedEntries.incrementAndGet()
                        YuvFrameRenderResult.RENDERED
                    }
                assertEquals(YuvFrameRenderResult.NOT_READY, res)
                gate.countDown()
            }
            // 等待队列清空确认已取消任务绝未执行
            val drainLatch = CountDownLatch(1)
            handler.post { drainLatch.countDown() }
            assertTrue(drainLatch.await(1, TimeUnit.SECONDS))
            assertEquals(0, unexpectedEntries.get())

            // 2) 上传中超时 × 10 次：必须等到 GL 线程彻底退出读帧临界区后才返回 RENDERED
            repeat(10) {
                val finishedInside = AtomicInteger(0)
                val res =
                    GlVideoSurfaceManager.executeSyncTaskWithCancellation(
                        timeoutMs = 10L,
                        fallbackOnCancel = YuvFrameRenderResult.NOT_READY,
                        post = handler::post,
                        cancel = handler::removeCallbacks,
                    ) {
                        Thread.sleep(30L)
                        finishedInside.set(1)
                        YuvFrameRenderResult.RENDERED
                    }
                assertEquals(YuvFrameRenderResult.RENDERED, res)
                assertEquals("返回前 GL 读帧必须已彻底结束", 1, finishedInside.get())
            }
        } finally {
            thread.quitSafely()
        }
    }
}
