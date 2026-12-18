package com.unscientificjszhai.justplayer.player.engine

import android.opengl.GLES20
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 验证 OpenGL ES 2 YUV 三平面渲染的参数解析、信号范围归一化、色彩矩阵、直出安全回退与着色器源码完整性。 */
class GlYuvShaderTest {
    /** 验证标准 8-bit BT.709 SDR、10-bit BT.2020 PQ 与 12-bit BT.601 HLG 三种典型 10 项参数数组的解析结果。 */
    @Test
    fun parseYuvFrameParams_parsesStandardProfilesAccurately() {
        val sdr8Bit =
            floatArrayOf(
                1920f / 1984f,
                960f / 992f,
                0f,
                255f,
                GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT709.toFloat(),
                0f,
                GlVideoSurfaceManager.YUV_TRANSFER_SDR.toFloat(),
                1920f,
                1080f,
                0f,
            )
        val parsedSdr = GlVideoSurfaceManager.parseYuvFrameParams(sdr8Bit)
        assertEquals(1920f / 1984f, parsedSdr.crop.validRatioY, EPSILON)
        assertEquals(960f / 992f, parsedSdr.crop.validRatioUV, EPSILON)
        assertTrue(parsedSdr.crop.maxCoordY < parsedSdr.crop.validRatioY)
        assertTrue(parsedSdr.crop.maxCoordUV < parsedSdr.crop.validRatioUV)
        assertFalse(parsedSdr.is16BitLe)
        assertEquals(255f, parsedSdr.bitDepthMax, EPSILON)
        assertEquals(YuvColorMatrix.BT709, parsedSdr.colorMatrix)
        assertFalse(parsedSdr.isFullRange)
        assertEquals(YuvTransferFunction.SDR, parsedSdr.transfer)
        assertEquals(PixelDimensions(1920, 1080), parsedSdr.frameSize)

        val hdr10Bit =
            floatArrayOf(
                1f,
                1f,
                1f,
                1023f,
                GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT2020.toFloat(),
                0f,
                GlVideoSurfaceManager.YUV_TRANSFER_PQ.toFloat(),
                3840f,
                2160f,
                0f,
            )
        val parsedHdr = GlVideoSurfaceManager.parseYuvFrameParams(hdr10Bit)
        assertEquals(1f, parsedHdr.crop.validRatioY, EPSILON)
        assertEquals(1f, parsedHdr.crop.maxCoordY, EPSILON)
        assertEquals(1f, parsedHdr.crop.maxCoordUV, EPSILON)
        assertTrue(parsedHdr.is16BitLe)
        assertEquals(1023f, parsedHdr.bitDepthMax, EPSILON)
        assertEquals(YuvColorMatrix.BT2020, parsedHdr.colorMatrix)
        assertFalse(parsedHdr.isFullRange)
        assertEquals(YuvTransferFunction.PQ, parsedHdr.transfer)
        assertEquals(PixelDimensions(3840, 2160), parsedHdr.frameSize)

        val hlg12Bit =
            floatArrayOf(
                1f,
                1f,
                1f,
                4095f,
                GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT601.toFloat(),
                1f,
                GlVideoSurfaceManager.YUV_TRANSFER_HLG.toFloat(),
                1280f,
                720f,
                0f,
            )
        val parsedHlg = GlVideoSurfaceManager.parseYuvFrameParams(hlg12Bit)
        assertTrue(parsedHlg.is16BitLe)
        assertEquals(4095f, parsedHlg.bitDepthMax, EPSILON)
        assertEquals(YuvColorMatrix.BT601, parsedHlg.colorMatrix)
        assertTrue(parsedHlg.isFullRange)
        assertEquals(YuvTransferFunction.HLG, parsedHlg.transfer)
        assertEquals(PixelDimensions(1280, 720), parsedHlg.frameSize)
    }

    /** 验证空数组、越界比例、NaN/Infinity 与非法枚举编码均被安全钳制并回退到合理默认值。 */
    @Test
    fun parseYuvFrameParams_clampsInvalidAndTruncatedInputsSafely() {
        val emptyParsed = GlVideoSurfaceManager.parseYuvFrameParams(FloatArray(0))
        assertEquals(1f, emptyParsed.crop.validRatioY, EPSILON)
        assertEquals(1f, emptyParsed.crop.validRatioUV, EPSILON)
        assertFalse(emptyParsed.is16BitLe)
        assertEquals(255f, emptyParsed.bitDepthMax, EPSILON)
        assertEquals(YuvColorMatrix.BT709, emptyParsed.colorMatrix)
        assertFalse(emptyParsed.isFullRange)
        assertEquals(YuvTransferFunction.SDR, emptyParsed.transfer)
        assertEquals(PixelDimensions(0, 0), emptyParsed.frameSize)

        val invalidParams =
            floatArrayOf(
                -0.5f,
                2.5f,
                1f,
                Float.NaN,
                99f,
                Float.POSITIVE_INFINITY,
                -3f,
                -100f,
                Float.NaN,
                0f,
            )
        val clamped = GlVideoSurfaceManager.parseYuvFrameParams(invalidParams)
        assertEquals(1f, clamped.crop.validRatioY, EPSILON)
        assertEquals(1f, clamped.crop.validRatioUV, EPSILON)
        assertTrue(clamped.is16BitLe)
        assertEquals(1023f, clamped.bitDepthMax, EPSILON)
        assertEquals(YuvColorMatrix.BT709, clamped.colorMatrix)
        assertFalse(clamped.isFullRange)
        assertEquals(YuvTransferFunction.SDR, clamped.transfer)
        assertEquals(PixelDimensions(0, 0), clamped.frameSize)
    }

    /** 验证 8-bit、10-bit 与 12-bit 下 Limited Range 与 Full Range 归一化偏移及缩放精度。 */
    @Test
    fun computeYuvRangeParams_mapsLimitedAndFullRangeAccuratelyAcrossBitDepths() {
        val limited8 = GlVideoSurfaceManager.computeYuvRangeParams(255f, isFullRange = false)
        assertEquals(0f, (16f / 255f - limited8.yOffset) * limited8.yScale, EPSILON)
        assertEquals(1f, (235f / 255f - limited8.yOffset) * limited8.yScale, EPSILON)
        assertEquals(0f, (128f / 255f - limited8.uvOffset) * limited8.uvScale, EPSILON)
        assertEquals(-0.5f, (16f / 255f - limited8.uvOffset) * limited8.uvScale, EPSILON)
        assertEquals(0.5f, (240f / 255f - limited8.uvOffset) * limited8.uvScale, EPSILON)

        val limited10 = GlVideoSurfaceManager.computeYuvRangeParams(1023f, isFullRange = false)
        assertEquals(0f, (64f / 1023f - limited10.yOffset) * limited10.yScale, EPSILON)
        assertEquals(1f, (940f / 1023f - limited10.yOffset) * limited10.yScale, EPSILON)
        assertEquals(0f, (512f / 1023f - limited10.uvOffset) * limited10.uvScale, EPSILON)
        assertEquals(-0.5f, (64f / 1023f - limited10.uvOffset) * limited10.uvScale, EPSILON)
        assertEquals(0.5f, (960f / 1023f - limited10.uvOffset) * limited10.uvScale, EPSILON)

        val limited12 = GlVideoSurfaceManager.computeYuvRangeParams(4095f, isFullRange = false)
        assertEquals(0f, (256f / 4095f - limited12.yOffset) * limited12.yScale, EPSILON)
        assertEquals(1f, (3760f / 4095f - limited12.yOffset) * limited12.yScale, EPSILON)
        assertEquals(0f, (2048f / 4095f - limited12.uvOffset) * limited12.uvScale, EPSILON)

        val full8 = GlVideoSurfaceManager.computeYuvRangeParams(255f, isFullRange = true)
        assertEquals(0f, full8.yOffset, EPSILON)
        assertEquals(1f, full8.yScale, EPSILON)
        assertEquals(128f / 255f, full8.uvOffset, EPSILON)
        assertEquals(1f, full8.uvScale, EPSILON)

        val full10 = GlVideoSurfaceManager.computeYuvRangeParams(1023f, isFullRange = true)
        assertEquals(0f, full10.yOffset, EPSILON)
        assertEquals(1f, full10.yScale, EPSILON)
        assertEquals(512f / 1023f, full10.uvOffset, EPSILON)
        assertEquals(1f, full10.uvScale, EPSILON)
    }

    /** 验证 BT.601、BT.709 与 BT.2020 NCL 色彩矩阵列主序变换能精确还原纯白、纯黑与三原色。 */
    @Test
    fun yuvColorMatrix3x3_reconstructsPrimariesForAllStandards() {
        verifyMatrixReconstruction(YuvColorMatrix.BT601, kr = 0.299f, kb = 0.114f)
        verifyMatrixReconstruction(YuvColorMatrix.BT709, kr = 0.2126f, kb = 0.0722f)
        verifyMatrixReconstruction(YuvColorMatrix.BT2020, kr = 0.2627f, kb = 0.0593f)

        // 验证返回值为独立副本，外部修改不会污染全局矩阵常量。
        val copy = GlVideoSurfaceManager.yuvColorMatrix3x3(YuvColorMatrix.BT709)
        copy[0] = -999f
        assertEquals(1f, GlVideoSurfaceManager.yuvColorMatrix3x3(YuvColorMatrix.BT709)[0], EPSILON)
    }

    /** 验证色彩矩阵编码与传递函数编码的解析及异常回退逻辑。 */
    @Test
    fun resolveColorMatrixAndTransferFunction_handleValidAndUnknownCodes() {
        assertEquals(YuvColorMatrix.BT601, GlVideoSurfaceManager.resolveColorMatrix(0f))
        assertEquals(YuvColorMatrix.BT709, GlVideoSurfaceManager.resolveColorMatrix(1f))
        assertEquals(YuvColorMatrix.BT2020, GlVideoSurfaceManager.resolveColorMatrix(2f))
        assertEquals(YuvColorMatrix.BT709, GlVideoSurfaceManager.resolveColorMatrix(-1f))
        assertEquals(YuvColorMatrix.BT709, GlVideoSurfaceManager.resolveColorMatrix(Float.NaN))

        assertEquals(YuvTransferFunction.SDR, GlVideoSurfaceManager.resolveTransferFunction(0f))
        assertEquals(YuvTransferFunction.PQ, GlVideoSurfaceManager.resolveTransferFunction(1f))
        assertEquals(YuvTransferFunction.HLG, GlVideoSurfaceManager.resolveTransferFunction(2f))
        assertEquals(YuvTransferFunction.SDR, GlVideoSurfaceManager.resolveTransferFunction(42f))
        assertEquals(YuvTransferFunction.SDR, GlVideoSurfaceManager.resolveTransferFunction(Float.NEGATIVE_INFINITY))
    }

    /** 验证 8-bit 平面使用线性滤波而 10/12-bit 小端平面切换为最近邻滤波以消除进位色度伪影。 */
    @Test
    fun resolveYuvTextureFilter_usesLinearFor8BitAndNearestFor16BitLe() {
        assertEquals(GLES20.GL_LINEAR, GlVideoSurfaceManager.resolveYuvTextureFilter(is16BitLe = false))
        assertEquals(GLES20.GL_NEAREST, GlVideoSurfaceManager.resolveYuvTextureFilter(is16BitLe = true))
    }

    /** 在直出模式（`useOpenGl = false`）调用 `renderYuvFrame` 时，应跳过上传回调并安全返回 `NOT_READY`。 */
    @Test
    fun renderYuvFrame_returnsNotReadySafelyInDirectSurfaceMode() {
        var firstFrameTriggered = false
        var uploaderInvoked = false
        GlVideoSurfaceManager(
            useOpenGl = false,
            onFirstFrameRendered = { firstFrameTriggered = true },
            onDecoderSurfaceChanged = {},
        ).use { manager ->
            assertFalse(manager.isOpenGlEnabled)
            val result =
                manager.renderYuvFrame { _, _, _, _ ->
                    uploaderInvoked = true
                    true
                }

            assertEquals(YuvFrameRenderResult.NOT_READY, result)
            assertFalse(uploaderInvoked)
            assertFalse(firstFrameTriggered)
            assertEquals(0L, manager.renderedFrameCount)
        }
    }

    /** 关闭 OpenGL 模式实例后再调用 `renderYuvFrame`，应直接跳过上传并返回 `NOT_READY`。 */
    @Test
    fun renderYuvFrame_returnsNotReadyAfterCloseInOpenGlMode() {
        var uploaderInvoked = false
        val manager =
            GlVideoSurfaceManager(
                useOpenGl = true,
                onDecoderSurfaceChanged = {},
            )
        try {
            assertTrue(manager.isOpenGlEnabled)
            manager.close()
            val result =
                manager.renderYuvFrame { _, _, _, _ ->
                    uploaderInvoked = true
                    true
                }

            assertEquals(YuvFrameRenderResult.NOT_READY, result)
            assertFalse(uploaderInvoked)
            assertEquals(0L, manager.renderedFrameCount)
        } finally {
            manager.close()
        }
    }

    /** GL 同步任务在尚未进入执行前超时，应原子取消任务并移除队列，即使后续被调度也绝不再进入上传回调。 */
    @Test
    fun executeSyncTaskWithCancellation_timeoutBeforeStart_cancelsSoBlockNeverRuns() {
        var queued: Runnable? = null
        var cancelledCount = 0
        val blockRuns = AtomicInteger(0)

        val result =
            GlVideoSurfaceManager.executeSyncTaskWithCancellation(
                timeoutMs = 10L,
                fallbackOnCancel = YuvFrameRenderResult.NOT_READY,
                post = { runnable ->
                    queued = runnable
                    true
                },
                cancel = { cancelledCount++ },
                block = {
                    blockRuns.incrementAndGet()
                    YuvFrameRenderResult.RENDERED
                },
            )

        assertEquals(YuvFrameRenderResult.NOT_READY, result)
        assertEquals(1, cancelledCount)
        checkNotNull(queued).run()
        assertEquals(0, blockRuns.get())
    }

    /** GL 同步任务已开始访问帧后触发超时，调用线程必须等待其完全退出上传临界区后再返回，防止悬空内存访问。 */
    @Test
    fun executeSyncTaskWithCancellation_timeoutWhileRunning_waitsForCompletionBeforeReturning() {
        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val blockCompleted = AtomicBoolean(false)
        val worker =
            mutableListOf<Thread>()

        val result =
            GlVideoSurfaceManager.executeSyncTaskWithCancellation(
                timeoutMs = 15L,
                fallbackOnCancel = YuvFrameRenderResult.NOT_READY,
                post = { runnable ->
                    val thread = Thread(runnable, "test-gl-worker")
                    worker += thread
                    thread.start()
                    assertTrue(entered.await(1, TimeUnit.SECONDS))
                    Thread {
                        Thread.sleep(40L)
                        allowFinish.countDown()
                    }.start()
                    true
                },
                cancel = {},
                block = {
                    entered.countDown()
                    assertTrue(allowFinish.await(2, TimeUnit.SECONDS))
                    blockCompleted.set(true)
                    YuvFrameRenderResult.RENDERED
                },
            )

        assertTrue("超时后必须等待已开始执行的 GL 任务退出再返回", blockCompleted.get())
        assertEquals(YuvFrameRenderResult.RENDERED, result)
        worker.forEach { it.join(1_000L) }
    }

    /** 调用线程在 GL 任务尚未开始前被中断时，应取消任务、返回 `NOT_READY` 并保留线程中断标记。 */
    @Test
    fun executeSyncTaskWithCancellation_interruptedBeforeStart_cancelsAndRestoresInterruptFlag() {
        var queued: Runnable? = null
        val blockRuns = AtomicInteger(0)
        try {
            Thread.currentThread().interrupt()
            val result =
                GlVideoSurfaceManager.executeSyncTaskWithCancellation(
                    timeoutMs = 1_000L,
                    fallbackOnCancel = YuvFrameRenderResult.NOT_READY,
                    post = { runnable ->
                        queued = runnable
                        true
                    },
                    cancel = {},
                    block = {
                        blockRuns.incrementAndGet()
                        YuvFrameRenderResult.RENDERED
                    },
                )
            assertEquals(YuvFrameRenderResult.NOT_READY, result)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        checkNotNull(queued).run()
        assertEquals(0, blockRuns.get())
    }

    /** 检查 YUV 顶点与片元着色器的外部 uniform 契约声明和大括号配对完整性。 */
    @Test
    fun yuvShaderSources_exposeRequiredUniformContractsAndBalancedBraces() {
        val vertex = GlVideoSurfaceManager.YUV_VERTEX_SHADER_SOURCE
        assertTrue(vertex.contains("attribute vec4 aPosition;"))
        assertTrue(vertex.contains("attribute vec4 aTexCoord;"))
        assertTrue(vertex.contains("varying vec2 vTexCoord;"))
        assertBalancedBraces(vertex)

        val fragment = GlVideoSurfaceManager.YUV_FRAGMENT_SHADER_SOURCE
        val requiredUniforms =
            listOf(
                "uniform sampler2D uTexY;",
                "uniform sampler2D uTexU;",
                "uniform sampler2D uTexV;",
                "uniform float uValidRatioY;",
                "uniform float uValidRatioUV;",
                "uniform float uMaxCoordY;",
                "uniform float uMaxCoordUV;",
                "uniform int uIs16BitLe;",
                "uniform float uBitDepthMax;",
                "uniform vec4 uYuvRange;",
                "uniform mat3 uColorMatrix;",
                "uniform int uTransfer;",
                "gl_FragColor",
            )
        requiredUniforms.forEach { uniform ->
            assertTrue("YUV 片元着色器缺少必需 uniform 契约：$uniform", fragment.contains(uniform))
        }
        assertBalancedBraces(fragment)
    }

    private fun verifyMatrixReconstruction(
        colorMatrix: YuvColorMatrix,
        kr: Float,
        kb: Float,
    ) {
        val kg = 1f - kr - kb
        val matrix = GlVideoSurfaceManager.yuvColorMatrix3x3(colorMatrix)
        assertEquals(MATRIX_3X3_SIZE, matrix.size)

        val primaries =
            listOf(
                floatArrayOf(0f, 0f, 0f),
                floatArrayOf(1f, 1f, 1f),
                floatArrayOf(1f, 0f, 0f),
                floatArrayOf(0f, 1f, 0f),
                floatArrayOf(0f, 0f, 1f),
            )
        for (rgb in primaries) {
            val r = rgb[0]
            val g = rgb[1]
            val b = rgb[2]
            val y = kr * r + kg * g + kb * b
            val u = (b - y) / (2f * (1f - kb))
            val v = (r - y) / (2f * (1f - kr))
            val outR = matrix[0] * y + matrix[3] * u + matrix[6] * v
            val outG = matrix[1] * y + matrix[4] * u + matrix[7] * v
            val outB = matrix[2] * y + matrix[5] * u + matrix[8] * v
            assertEquals("[$colorMatrix] R 重建误差超限", r, outR, MATRIX_EPSILON)
            assertEquals("[$colorMatrix] G 重建误差超限", g, outG, MATRIX_EPSILON)
            assertEquals("[$colorMatrix] B 重建误差超限", b, outB, MATRIX_EPSILON)
        }
    }

    private fun assertBalancedBraces(source: String) {
        var depth = 0
        for (ch in source) {
            when (ch) {
                '{' -> depth++
                '}' -> depth--
            }
            assertTrue("着色器大括号嵌套非法", depth >= 0)
        }
        assertEquals("着色器大括号未闭合", 0, depth)
    }

    private companion object {
        private const val EPSILON = 1e-5f
        private const val MATRIX_EPSILON = 1e-4f
        private const val MATRIX_3X3_SIZE = 9
    }
}
