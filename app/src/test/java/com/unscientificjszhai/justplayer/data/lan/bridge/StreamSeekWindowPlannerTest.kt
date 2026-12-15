package com.unscientificjszhai.justplayer.data.lan.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证双侧缓存窗口规划器的索引可靠性校验、VBR 动态映射、预算受限收缩、>2 GiB 偏移与回退估算。 */
class StreamSeekWindowPlannerTest {
    private val blockBytes = SegmentedRemoteStreamCache.BLOCK_BYTES

    /** 普通码率（10 Mbps，30 分钟）下 2 GiB 预算应完整容纳前后各 5 分钟且使用原生索引。 */
    @Test fun normalBitrate_coversFullFiveMinutesBothSides() {
        val durationSec = 30L * 60L
        val bytesPerSec = 10L * 1_000_000L / 8L // 1.25 MB/s
        val totalBytes = durationSec * bytesPerSec // 2.25 GB
        val mapper = linearMapper(durationSec * 1_000_000L, totalBytes)
        val planner =
            StreamSeekWindowPlanner(
                totalLengthBytes = totalBytes,
                totalCapacityBlocks = 8192 + 128,
            )

        assertTrue(planner.updateSeekIndex(mapper))
        assertTrue(planner.hasReliableSeekIndex)

        // 播放至 10:00 时，[05:00, 15:00] 共 10 分钟 = 750 MB ≈ 2861 块，远小于 8320 块容量。
        val window = planner.planWindow(positionMs = 10L * 60L * 1000L)
        assertTrue(window.usedSeekIndex)
        assertEquals((5L * 60L * bytesPerSec / blockBytes).toInt(), window.backwardStartBlock)
        assertEquals((10L * 60L * bytesPerSec / blockBytes).toInt(), window.anchorBlock)
        assertEquals((15L * 60L * bytesPerSec / blockBytes).toInt(), window.forwardEndBlock)
        assertTrue(window.totalBlocks <= planner.effectiveCapacityBlocks)
    }

    /** VBR 码率剧烈突变时应按 SeekMap 返回的真实字节区间动态调整，而非按平均码率均匀切分。 */
    @Test fun variableBitrateJump_usesActualSeekIndexByteSpans() {
        val durationSec = 20L * 60L
        val lowRate = 2L * 1024L * 1024L // 前 10 分钟 2 MiB/s
        val highRate = 10L * 1024L * 1024L // 后 10 分钟 10 MiB/s
        val splitSec = 10L * 60L
        val splitBytes = splitSec * lowRate
        val totalBytes = splitBytes + (durationSec - splitSec) * highRate

        val vbrMapper =
            object : SeekPositionMapper {
                override val isSeekable: Boolean = true
                override val durationUs: Long = durationSec * 1_000_000L

                override fun bytePositionAt(timeUs: Long): Long {
                    val sec = (timeUs / 1_000_000L).coerceIn(0L, durationSec)
                    return if (sec <= splitSec) {
                        sec * lowRate
                    } else {
                        splitBytes + (sec - splitSec) * highRate
                    }
                }
            }

        val planner =
            StreamSeekWindowPlanner(
                totalLengthBytes = totalBytes,
                totalCapacityBlocks = 16_384, // 4 GiB 足够容纳
            )
        assertTrue(planner.updateSeekIndex(vbrMapper))

        // 恰好位于 10:00 码率跃迁点：后 5 分钟低码率（600 MiB），前 5 分钟高码率（3000 MiB）。
        val window = planner.planWindow(positionMs = splitSec * 1000L)
        assertTrue(window.usedSeekIndex)
        val expectedBackBlocks = (5L * 60L * lowRate / blockBytes).toInt()
        val expectedFwdBlocks = (5L * 60L * highRate / blockBytes).toInt()
        assertEquals(expectedBackBlocks, window.backwardBlocks)
        assertEquals(expectedFwdBlocks, window.forwardBlocks)
    }

    /** 总容量不足以容纳前后各 5 分钟时，前向先分得除锚点外预算的一半（向上取整），其余留给后向，总块数恰好等于容量。 */
    @Test fun constrainedBudget_shrinksWithForwardPriorityAndNeverExceedsCapacity() {
        val durationSec = 20L * 60L
        val bytesPerSec = 6_250_000L // 50 Mbps
        val totalBytes = durationSec * bytesPerSec // 7.5 GB
        val capacityBlocks = 2000 // 500 MiB 预算，不足以容纳 10 分钟（3.75 GB）
        val planner =
            StreamSeekWindowPlanner(
                totalLengthBytes = totalBytes,
                totalCapacityBlocks = capacityBlocks,
            )
        assertTrue(planner.updateSeekIndex(linearMapper(durationSec * 1_000_000L, totalBytes)))

        val window = planner.planWindow(positionMs = 10L * 60L * 1000L)
        assertEquals(capacityBlocks, window.totalBlocks)
        // 除锚点外预算 1999 块：前向分得 ceil(1999 / 2) = 1000 块，后向 999 块。
        assertEquals(1000, window.forwardBlocks)
        assertEquals(999, window.backwardBlocks)
    }

    /** 靠近文件首尾边界时窗口应安全夹紧在 `[0, totalBlocks - 1]`，并把多余预算让给另一侧。 */
    @Test fun fileStartAndEndBoundaries_clampSafelyAndRedistributeBudget() {
        val durationSec = 20L * 60L
        val bytesPerSec = 5L * 1024L * 1024L // 5 MiB/s
        val totalBytes = durationSec * bytesPerSec // 6000 MiB
        val capacityBlocks = 3000 // 750 MiB
        val planner =
            StreamSeekWindowPlanner(
                totalLengthBytes = totalBytes,
                totalCapacityBlocks = capacityBlocks,
            )
        assertTrue(planner.updateSeekIndex(linearMapper(durationSec * 1_000_000L, totalBytes)))

        // 位于片头 00:00：后向为 0，前向可吸收全部可用预算。
        val atStart = planner.planWindow(positionMs = 0L)
        assertEquals(0, atStart.anchorBlock)
        assertEquals(0, atStart.backwardStartBlock)
        assertEquals(capacityBlocks - 1, atStart.forwardEndBlock)

        // 位于片尾 19:50：前向仅剩约 10 秒，剩余预算自动留给后向历史保护。
        val atEnd = planner.planWindow(positionMs = (durationSec - 10L) * 1000L)
        assertEquals(planner.totalBlocks - 1, atEnd.forwardEndBlock)
        assertEquals(capacityBlocks, atEnd.totalBlocks)
        assertTrue(atEnd.backwardBlocks > atEnd.forwardBlocks)
    }

    /** 文件大小与偏移超过 2 GiB（Int.MAX_VALUE）时全链路 64 位 Long 计算不应溢出或变负。 */
    @Test fun offsetsAboveTwoGiB_computeCorrectlyWithoutIntOverflow() {
        val totalBytes = 6L * 1024L * 1024L * 1024L // 6 GiB (> Int.MAX_VALUE)
        val durationSec = 30L * 60L
        val planner =
            StreamSeekWindowPlanner(
                totalLengthBytes = totalBytes,
                totalCapacityBlocks = 8192, // 2 GiB 磁盘槽位
            )
        assertTrue(planner.updateSeekIndex(linearMapper(durationSec * 1_000_000L, totalBytes)))

        // 20:00 位置对应 4 GiB 偏移，明显超过 Int.MAX_VALUE。
        val window = planner.planWindow(positionMs = 20L * 60L * 1000L)
        val expectedAnchorBlock = (4L * 1024L * 1024L * 1024L / blockBytes).toInt()
        assertEquals(expectedAnchorBlock, window.anchorBlock)
        assertTrue(window.backwardStartBlock in 0 until window.anchorBlock)
        assertTrue(window.forwardEndBlock in (window.anchorBlock + 1) until planner.totalBlocks)
        assertTrue(window.totalBlocks <= 8192)
    }

    /** 类似 FfmpegSeekMap 返回 0L 伪偏移或非单调索引时应被判定不可靠并回退至码率估算。 */
    @Test fun unreliableOrZeroOffsetSeekMap_rejectedAndFallsBackToBitrateEstimate() {
        val totalBytes = 1_200L * 1024L * 1024L // 1200 MiB
        val durationSec = 20L * 60L // 1 MiB/s
        val planner =
            StreamSeekWindowPlanner(
                totalLengthBytes = totalBytes,
                totalCapacityBlocks = 4096,
            )

        // 1. 伪 0L 偏移（对应 FfmpegSeekMap）
        val zeroOffsetMapper =
            object : SeekPositionMapper {
                override val isSeekable: Boolean = true
                override val durationUs: Long = durationSec * 1_000_000L

                override fun bytePositionAt(timeUs: Long): Long = 0L
            }
        assertFalse(planner.updateSeekIndex(zeroOffsetMapper))
        assertFalse(planner.hasReliableSeekIndex)

        // 2. 非单调倒退偏移
        val nonMonotonicMapper =
            object : SeekPositionMapper {
                override val isSeekable: Boolean = true
                override val durationUs: Long = durationSec * 1_000_000L

                override fun bytePositionAt(timeUs: Long): Long =
                    if (timeUs > durationUs / 2L) totalBytes / 4L else totalBytes * timeUs / durationUs
            }
        assertFalse(planner.updateSeekIndex(nonMonotonicMapper))
        assertFalse(planner.hasReliableSeekIndex)

        // 回退模式应自动利用已上报的总时长估算 1 MiB/s 下的前后 5 分钟（各 300 MiB = 1200 块）。
        val fallbackWindow = planner.planWindow(positionMs = 10L * 60L * 1000L, fallbackCursorByte = 600L * 1024L * 1024L)
        assertFalse(fallbackWindow.usedSeekIndex)
        assertEquals((600L * 1024L * 1024L / blockBytes).toInt(), fallbackWindow.anchorBlock)
        assertEquals(1200, fallbackWindow.backwardBlocks)
        assertEquals(1200, fallbackWindow.forwardBlocks)
    }

    /**
     * 播放引擎每 50 ms 上报一次读取位置时，规划器仍应按至少 500 ms 的间隔采样局部码率；
     * 定位后重置基准，跳转前后的位置差不会被当作码率样本。
     */
    @Test fun highFrequencyObservations_stillSampleLocalBitrateAndIgnoreSeekJumps() {
        val mib = 1024L * 1024L
        val totalBytes = 2_400L * mib
        val durationMs = 40L * 60L * 1000L // 平均 1 MiB/s，跳转后前向窗口不会碰到文件末尾
        val planner = StreamSeekWindowPlanner(totalLengthBytes = totalBytes, totalCapacityBlocks = 8192)
        planner.updateDurationMs(durationMs)
        val cursor = 600L * mib
        val baseline = planner.planWindow(positionMs = 10L * 60L * 1000L, fallbackCursorByte = cursor)
        assertEquals(1200, baseline.forwardBlocks)

        // 以 2 MiB/s 的局部码率每 50 ms 上报一次，持续 3 秒。
        val startMs = 10L * 60L * 1000L
        for (step in 0..60) {
            val elapsedMs = step * 50L
            planner.recordObservedRead(startMs + elapsedMs, cursor + elapsedMs * 2L * mib / 1000L)
        }
        // 混合码率 = 0.6 × 1 + 0.4 × 2 = 1.4 MiB/s，前向 5 分钟约 420 MiB = 1680 块。
        val sampled = planner.planWindow(positionMs = startMs + 3_000L, fallbackCursorByte = cursor + 6L * mib)
        assertTrue("应采样到局部码率，实际前向 ${sampled.forwardBlocks} 块", sampled.forwardBlocks in 1670..1690)

        // 定位跳过 500 MiB 后重置基准，随后恢复 2 MiB/s，窗口不应被跳转放大。
        planner.resetObservation()
        val jumpCursor = cursor + 500L * mib
        planner.recordObservedRead(startMs + 5_000L, jumpCursor)
        planner.recordObservedRead(startMs + 5_600L, jumpCursor + 600L * 2L * mib / 1000L)
        val afterSeek = planner.planWindow(positionMs = startMs + 5_600L, fallbackCursorByte = jumpCursor)
        assertTrue("跳转不应被当作码率样本，实际前向 ${afterSeek.forwardBlocks} 块", afterSeek.forwardBlocks in 1670..1690)
    }

    private fun linearMapper(
        durationUs: Long,
        totalBytes: Long,
    ): SeekPositionMapper =
        object : SeekPositionMapper {
            override val isSeekable: Boolean = true
            override val durationUs: Long = durationUs

            override fun bytePositionAt(timeUs: Long): Long {
                val clamped = timeUs.coerceIn(0L, durationUs)
                return ((totalBytes.toDouble() * clamped.toDouble()) / durationUs.toDouble()).toLong()
            }
        }
}
