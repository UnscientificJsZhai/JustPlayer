package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证播放态定位过渡保护、缓冲门控、单调恢复以及毫秒截断暂停锚点校准逻辑。 */
class ActiveSeekAndAnchorTest {
    /** 模拟从 10 秒定位至 50 秒时乱序到达的旧时间与缓冲前事件，确认在缓冲完成并输出新帧前进度锁定在目标点而不回跳。 */
    @Test fun activeSeekGuard_blocksStaleOriginEventsUntilPostBufferOutput() {
        val guard = ActiveSeekGuard()
        guard.start(targetMs = 50_000L, originMs = 10_000L, precise = true, nowElapsedMs = 1_000L)
        assertTrue(guard.isActive)
        assertFalse(guard.isReadyForOutputConfirmation(nowElapsedMs = 1_020L))

        // 缓冲重置完成前，即使旧位置或目标点伴随事件到达也不解除保护。
        assertEquals(50_000L, guard.resolveTimeChanged(reportedMs = 10_033L, hasPostBufferOutput = false, nowElapsedMs = 1_020L))
        assertTrue(guard.isActive)
        assertEquals(50_000L, guard.resolveTimeChanged(reportedMs = 50_000L, hasPostBufferOutput = false, nowElapsedMs = 1_030L))
        assertTrue(guard.isActive)

        // 收到 Buffering(100%) 后旧时间仍被拒绝，直到真正输出新位置画面才交还实时时钟。
        guard.onBuffering(50f)
        assertFalse(guard.isBufferingCompleted)
        guard.onBuffering(100f)
        assertTrue(guard.isBufferingCompleted)
        assertEquals(50_000L, guard.resolveTimeChanged(reportedMs = 10_066L, hasPostBufferOutput = true, nowElapsedMs = 1_080L))
        assertTrue(guard.isActive)
        assertEquals(50_040L, guard.resolveTimeChanged(reportedMs = 50_040L, hasPostBufferOutput = true, nowElapsedMs = 1_180L))
        assertFalse(guard.isActive)
    }

    /** 模拟逐帧查看仅短距离前进 4 帧或后退 3 帧后恢复播放，验证缓冲前旧 FIFO 残帧和微幅早于目标的帧都不会触发进度抖动。 */
    @Test fun activeSeekGuard_shortFrameStepResumeBlocksPreBufferFifoAndStaysMonotonic() {
        val guard = ActiveSeekGuard()
        guard.start(
            targetMs = 10_133L,
            originMs = 10_000L,
            precise = true,
            nowElapsedMs = 5_000L,
            monotonicFromTarget = true,
        )

        // 即使步进距离仅 133ms，Buffering(100%) 完成前吐出的旧 FIFO 帧 10_033ms 必须被拦截。
        assertEquals(10_133L, guard.resolveTimeChanged(reportedMs = 10_033L, hasPostBufferOutput = true, nowElapsedMs = 5_020L))
        assertTrue(guard.isActive)

        // Buffering(100%) 后第一帧略早于目标 3ms（10_130ms），单调模式应继续保持 10_133ms 防止跨整秒闪烁，直到达到 >= 10_133ms 才解锁。
        guard.onBuffering(100f)
        assertEquals(10_133L, guard.resolveTimeChanged(reportedMs = 10_130L, hasPostBufferOutput = true, nowElapsedMs = 5_120L))
        assertTrue(guard.isActive)
        assertEquals(10_166L, guard.resolveTimeChanged(reportedMs = 10_166L, hasPostBufferOutput = true, nowElapsedMs = 5_155L))
        assertFalse(guard.isActive)

        // 反向短距离步进 3 帧（从 10_000ms 退至 9_900ms）后恢复播放，旧缓冲 10_033ms 同样被拦截。
        guard.start(
            targetMs = 9_900L,
            originMs = 10_000L,
            precise = true,
            nowElapsedMs = 6_000L,
            monotonicFromTarget = true,
        )
        assertEquals(9_900L, guard.resolveTimeChanged(reportedMs = 10_033L, hasPostBufferOutput = true, nowElapsedMs = 6_015L))
        assertTrue(guard.isActive)
        guard.onBuffering(100f)
        assertEquals(9_933L, guard.resolveTimeChanged(reportedMs = 9_933L, hasPostBufferOutput = true, nowElapsedMs = 6_140L))
        assertFalse(guard.isActive)
    }

    /** 模拟快速定位模式下吸附至前序关键帧与超时兜底场景，确认不会永久锁定进度条。 */
    @Test fun activeSeekGuard_handlesFastSeekKeyframeLandingAndTimeoutFallback() {
        val guard = ActiveSeekGuard()
        guard.start(targetMs = 50_000L, originMs = 80_000L, precise = false, nowElapsedMs = 2_000L)

        // 反向拖动后旧起点 80 秒的在途事件被屏蔽。
        assertEquals(50_000L, guard.resolveTimeChanged(reportedMs = 80_020L, hasPostBufferOutput = false, nowElapsedMs = 2_030L))
        assertTrue(guard.isActive)

        // 快速定位完成缓冲落到前序关键帧 46 秒并确认输出后，立即释放保护。
        guard.onBuffering(100f)
        assertEquals(46_000L, guard.resolveTimeChanged(reportedMs = 46_000L, hasPostBufferOutput = true, nowElapsedMs = 2_200L))
        assertFalse(guard.isActive)

        // 超过最大保护时长后自动释放，避免异常流永久卡住显示位置。
        guard.start(targetMs = 20_000L, originMs = 5_000L, precise = true, nowElapsedMs = 3_000L, timeoutMs = 500L)
        assertEquals(20_000L, guard.resolveTimeChanged(reportedMs = 5_040L, hasPostBufferOutput = false, nowElapsedMs = 3_499L))
        assertTrue(guard.isActive)
        assertEquals(19_800L, guard.resolveTimeChanged(reportedMs = 19_800L, hasPostBufferOutput = false, nowElapsedMs = 3_500L))
        assertFalse(guard.isActive)
    }

    /** 验证 30fps 与 24fps 非整毫秒帧被向下截断为整数毫秒后仍精准吸附到本帧，且长静帧中途仍锁定当前展示帧。 */
    @Test fun resolvePauseAnchorPtsUs_compensatesMillisecondTruncationWithoutSteppingBack() {
        val samples30 = listOf(1_000_000L, 1_033_333L, 1_066_666L, 1_100_000L)
        assertEquals(1_000_000L, resolvePauseAnchorPtsUs(samples30, reportedTimeMs = 1_000L, durationUs = 10_000_000L))
        assertEquals(1_033_333L, resolvePauseAnchorPtsUs(samples30, reportedTimeMs = 1_033L, durationUs = 10_000_000L))
        assertEquals(1_066_666L, resolvePauseAnchorPtsUs(samples30, reportedTimeMs = 1_066L, durationUs = 10_000_000L))

        val samples24 = listOf(0L, 41_667L, 83_333L, 125_000L)
        assertEquals(41_667L, resolvePauseAnchorPtsUs(samples24, reportedTimeMs = 41L, durationUs = 5_000_000L))
        assertEquals(83_333L, resolvePauseAnchorPtsUs(samples24, reportedTimeMs = 83L, durationUs = 5_000_000L))

        val longHold = listOf(0L, 100_000L, 1_100_000L)
        assertEquals(100_000L, resolvePauseAnchorPtsUs(longHold, reportedTimeMs = 900L, durationUs = 2_000_000L))
    }

    /** 验证精确帧恢复毫秒参数严格落在当前帧与下一帧的半开区间内，防止向下取整造成差一帧偏移。 */
    @Test fun calibratedFrameSeekMs_fallsStrictlyInsideTargetFrameInterval() {
        assertEquals(0L, calibratedFrameSeekMs(targetPtsUs = 0L, nextFramePtsUs = 33_333L))

        val seek28 = calibratedFrameSeekMs(targetPtsUs = 933_333L, nextFramePtsUs = 966_666L)
        assertTrue("校准毫秒 $seek28 应覆盖目标帧 933_333 us 且早于下一帧 966_666 us", seek28 * 1_000L in 933_333L until 966_666L)

        val seekDense = calibratedFrameSeekMs(targetPtsUs = 16_667L, nextFramePtsUs = 33_333L)
        assertTrue("60fps 校准毫秒 $seekDense 应落在目标帧区间内", seekDense * 1_000L in 16_667L until 33_333L)
    }

    /** 模拟连按快进（10s → 20s → 30s）期间沿用首次起跳前的真实起点，确认未落地的旧时钟事件仍被可靠拦截。 */
    @Test fun activeSeekGuard_preservesOriginalOriginAcrossRapidConsecutiveSeeks() {
        val guard = ActiveSeekGuard()
        guard.start(targetMs = 20_000L, originMs = 10_000L, precise = false, nowElapsedMs = 1_000L)
        assertEquals(10_000L, guard.currentOriginMs)

        // 首次定位尚未完成即再次快进 10 秒，传入 currentOriginMs 保留真实起跳点 10 秒。
        guard.start(targetMs = 30_000L, originMs = guard.currentOriginMs, precise = false, nowElapsedMs = 1_120L)
        assertEquals(10_000L, guard.currentOriginMs)

        // 收到旧起点 10 秒附近的在途时钟事件时，仍锁定在最新目标 30 秒，直到新目标落地输出。
        guard.onBuffering(100f)
        assertEquals(30_000L, guard.resolveTimeChanged(reportedMs = 10_040L, hasPostBufferOutput = true, nowElapsedMs = 1_200L))
        assertTrue(guard.isActive)
        assertEquals(29_500L, guard.resolveTimeChanged(reportedMs = 29_500L, hasPostBufferOutput = true, nowElapsedMs = 1_320L))
        assertFalse(guard.isActive)
    }

    /** 构造 95% 背景静止、仅局部移动条与帧号区域变化的候选帧，叠加全局色偏与量化噪声后验证校准能精准选出真实屏幕帧。 */
    @Test fun selectBestAnchorPtsUs_calibratesWhenOnlySmallRegionChangesAcrossFrames() {
        val width = FrameAnchorCalibrator.THUMB_WIDTH
        val height = FrameAnchorCalibrator.THUMB_HEIGHT
        val candidates =
            listOf(
                233_333L to buildLocalMotionFrame(width, height, frameIndex = 7),
                266_666L to buildLocalMotionFrame(width, height, frameIndex = 8),
                300_000L to buildLocalMotionFrame(width, height, frameIndex = 9),
                333_333L to buildLocalMotionFrame(width, height, frameIndex = 10),
            )
        val screenPixels =
            applyBiasAndNoise(
                source = candidates[1].second,
                biasR = 10,
                biasG = -8,
                biasB = 6,
                noiseAmplitude = 2,
            )

        val selected =
            FrameAnchorCalibrator.selectBestAnchorPtsUs(
                screenPixels = screenPixels,
                width = width,
                height = height,
                candidates = candidates,
                defaultAnchorUs = 300_000L,
            )
        assertEquals(266_666L, selected)
    }

    /** 验证候选画面无法区分时普通逐帧保留时钟锚点，而要求像素确认的暂停字幕恢复不替换画面。 */
    @Test fun selectBestAnchorPtsUs_keepsDefaultAnchorWhenCandidatesAreIdenticalOrUniform() {
        val width = FrameAnchorCalibrator.THUMB_WIDTH
        val height = FrameAnchorCalibrator.THUMB_HEIGHT
        val staticBase = buildLocalMotionFrame(width, height, frameIndex = 8)
        val identicalCandidates =
            listOf(
                233_333L to applyBiasAndNoise(staticBase, 0, 0, 0, noiseAmplitude = 1),
                266_666L to staticBase.copyOf(),
                300_000L to applyBiasAndNoise(staticBase, 0, 0, 0, noiseAmplitude = 1),
            )
        val staticScreen = applyBiasAndNoise(staticBase, biasR = 4, biasG = -3, biasB = 2, noiseAmplitude = 1)
        assertEquals(
            300_000L,
            FrameAnchorCalibrator.selectBestAnchorPtsUs(
                screenPixels = staticScreen,
                width = width,
                height = height,
                candidates = identicalCandidates,
                defaultAnchorUs = 300_000L,
            ),
        )
        assertNull(
            FrameAnchorCalibrator.selectBestAnchorPtsUs(
                screenPixels = staticScreen,
                width = width,
                height = height,
                candidates = identicalCandidates,
                defaultAnchorUs = 300_000L,
                requirePixelMatch = true,
            ),
        )

        val uniformScreen = IntArray(width * height) { argb(40, 120, 200) }
        val varyingCandidates =
            listOf(
                233_333L to IntArray(width * height) { argb(40, 120, 200) },
                266_666L to buildLocalMotionFrame(width, height, frameIndex = 8),
                300_000L to buildLocalMotionFrame(width, height, frameIndex = 9),
            )
        assertTrue(FrameAnchorCalibrator.isUniformPixels(uniformScreen, width, height))
        assertEquals(
            300_000L,
            FrameAnchorCalibrator.selectBestAnchorPtsUs(
                screenPixels = uniformScreen,
                width = width,
                height = height,
                candidates = varyingCandidates,
                defaultAnchorUs = 300_000L,
            ),
        )
    }

    /** 验证非同比例视口下计算出的视频裁剪区域能剥离黑边，而铺满视口或填充裁剪越界时返回空以回退全表面拷贝。 */
    @Test fun computeVideoCaptureBounds_stripsBlackBarsAndSkipsOutOfBoundsCrop() {
        assertEquals(
            PixelBounds(left = 240, top = 0, right = 2160, bottom = 1080),
            FrameAnchorCalibrator.computeVideoCaptureBounds(
                viewWidth = 2400,
                viewHeight = 1080,
                surfaceWidth = 2400,
                surfaceHeight = 1080,
                videoWidth = 1280,
                videoHeight = 720,
                mode = VideoScaleMode.BEST_FIT,
            ),
        )
        assertNull(
            FrameAnchorCalibrator.computeVideoCaptureBounds(
                viewWidth = 1920,
                viewHeight = 1080,
                surfaceWidth = 1920,
                surfaceHeight = 1080,
                videoWidth = 1280,
                videoHeight = 720,
                mode = VideoScaleMode.BEST_FIT,
            ),
        )
        assertNull(
            FrameAnchorCalibrator.computeVideoCaptureBounds(
                viewWidth = 2400,
                viewHeight = 1080,
                surfaceWidth = 2400,
                surfaceHeight = 1080,
                videoWidth = 1280,
                videoHeight = 720,
                mode = VideoScaleMode.FILL_CROP,
            ),
        )
    }

    /** 验证正常播放后暂停时已确认时间与暂停时钟同步，而在途未落地定位或尚未确认输出时不覆写已确认位置。 */
    @Test fun resolvePausedConfirmedPositionMs_syncsConfirmedTimeOnlyWithoutUnconfirmedSeek() {
        assertEquals(
            8_234L,
            resolvePausedConfirmedPositionMs(
                previousConfirmedMs = 8_356L,
                pausePositionMs = 8_234L,
                hasActiveUnconfirmedSeek = false,
            ),
        )
        assertEquals(
            8_356L,
            resolvePausedConfirmedPositionMs(
                previousConfirmedMs = 8_356L,
                pausePositionMs = 15_000L,
                hasActiveUnconfirmedSeek = true,
            ),
        )
        assertNull(
            resolvePausedConfirmedPositionMs(
                previousConfirmedMs = null,
                pausePositionMs = 1_200L,
                hasActiveUnconfirmedSeek = false,
            ),
        )
    }

    /** 验证存在跨解码器色彩增益偏移且底部叠加静态控制栏遮罩与白色按钮时，仍能通过仿射对齐与基线残差准确校准锚点。 */
    @Test fun selectBestAnchorPtsUs_calibratesAcrossColorRangeGainAndStaticUiOverlay() {
        val width = FrameAnchorCalibrator.THUMB_WIDTH
        val height = FrameAnchorCalibrator.THUMB_HEIGHT
        val candidates =
            listOf(
                466_666L to buildLocalMotionFrame(width, height, frameIndex = 3),
                500_000L to buildLocalMotionFrame(width, height, frameIndex = 4),
                533_333L to buildLocalMotionFrame(width, height, frameIndex = 5),
                566_666L to buildLocalMotionFrame(width, height, frameIndex = 6),
            )
        // 模拟 TV/PC 色彩范围拉伸与增益偏差（足以令旧版全局 MAE 超过 12）并在底部 25% 叠加半透明黑底与白色控制按钮。
        val rawScreen = candidates[1].second
        val screenWithGainAndUi =
            IntArray(width * height) { index ->
                val x = index % width
                val y = index / width
                val p = rawScreen[index]
                val r = ((((p ushr 16) and 0xFF) * 1.18) - 18.0).toInt().coerceIn(0, 255)
                val g = ((((p ushr 8) and 0xFF) * 1.16) - 14.0).toInt().coerceIn(0, 255)
                val b = (((p and 0xFF) * 1.15) - 16.0).toInt().coerceIn(0, 255)
                when {
                    y >= height * 75 / 100 && x in (width / 2 - 12)..(width / 2 + 12) && y in (height - 20)..(height - 6) -> {
                        argb(250, 250, 250)
                    }

                    y >= height * 75 / 100 -> {
                        argb((r * 35) / 100, (g * 35) / 100, (b * 35) / 100)
                    }

                    else -> {
                        argb(r, g, b)
                    }
                }
            }
        assertEquals(
            500_000L,
            FrameAnchorCalibrator.selectBestAnchorPtsUs(
                screenPixels = screenWithGainAndUi,
                width = width,
                height = height,
                candidates = candidates,
                defaultAnchorUs = 533_333L,
            ),
        )
    }

    private fun buildLocalMotionFrame(
        width: Int,
        height: Int,
        frameIndex: Int,
    ): IntArray {
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val baseR = 40 + (x * 140 / width)
                val baseG = 50 + (y * 120 / height)
                val baseB = 70 + ((x + y) * 60 / (width + height))
                pixels[y * width + x] = argb(baseR, baseG, baseB)
            }
        }
        // 仅在约 4% 面积的局部区块绘制随帧号位移的高对比滑块，模拟 testsrc2 帧号与局部运动。
        val boxX = 24 + frameIndex * 14
        val boxY = 18
        for (y in boxY until (boxY + 26).coerceAtMost(height - 4)) {
            for (x in boxX until (boxX + 30).coerceAtMost(width - 4)) {
                pixels[y * width + x] = argb(245, 240, 20)
            }
        }
        return pixels
    }

    private fun applyBiasAndNoise(
        source: IntArray,
        biasR: Int,
        biasG: Int,
        biasB: Int,
        noiseAmplitude: Int,
    ): IntArray =
        IntArray(source.size) { index ->
            val p = source[index]
            val delta = ((index * 31) % (noiseAmplitude * 2 + 1)) - noiseAmplitude
            val r = (((p ushr 16) and 0xFF) + biasR + delta).coerceIn(0, 255)
            val g = (((p ushr 8) and 0xFF) + biasG - delta).coerceIn(0, 255)
            val b = ((p and 0xFF) + biasB + delta).coerceIn(0, 255)
            argb(r, g, b)
        }

    private fun argb(
        r: Int,
        g: Int,
        b: Int,
    ): Int = (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
}
