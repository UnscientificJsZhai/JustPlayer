package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
