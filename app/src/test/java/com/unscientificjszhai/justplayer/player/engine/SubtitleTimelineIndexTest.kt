package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证 [TimelineBucketIndex] 的两级时间分桶查询、长跨度事件召回与高密度弹性滞回窗口收缩。 */
class SubtitleTimelineIndexTest {
    /**
     * 构造混合短事件、跨 2~4 桶事件、全片常驻长跨度事件与无效零时长事件的时间线，
     * 调用 `queryAt` 检查起止半开边界，验证按原始 `ReadOrder` 升序无重返回。
     */
    @Test
    fun queryAt_handlesShortCrossBucketAndLongSpanEventsInReadOrder() {
        val starts = intArrayOf(0, 1_000, 4_000, 12_000, 2_000)
        val ends = intArrayOf(120_000, 2_500, 14_000, 12_000, 3_000)
        val index = TimelineBucketIndex(starts, ends, starts.size)

        assertTrue(index.isLongSpan(0))
        assertFalse(index.isLongSpan(1))
        assertFalse(index.isLongSpan(2))
        assertEquals(1, index.longSpanCount)
        assertEquals(120_000, index.maxEndMs)

        assertArrayEquals(intArrayOf(0), index.queryAt(0))
        assertArrayEquals(intArrayOf(0, 1), index.queryAt(1_000))
        assertArrayEquals(intArrayOf(0, 1, 4), index.queryAt(2_499))
        assertArrayEquals(intArrayOf(0, 4), index.queryAt(2_500))
        assertArrayEquals(intArrayOf(0, 2), index.queryAt(12_000))
        assertArrayEquals(intArrayOf(0), index.queryAt(14_000))
        assertArrayEquals(intArrayOf(0), index.queryAt(119_999))
        assertArrayEquals(intArrayOf(), index.queryAt(120_000))
        assertArrayEquals(intArrayOf(), index.queryAt(-1))
    }

    /**
     * 对包含全片常驻特效与跨桶事件的索引执行 `queryRange`，分别传入默认 `Int.MIN_VALUE` 与增量 `minStartMs`，
     * 验证全量窗口查询 100% 召回跨窗常驻事件且无重复，增量查询仅返回新进入窗口的事件。
     */
    @Test
    fun queryRange_preservesLongSpanAndComputesIncrementalDelta() {
        val starts = intArrayOf(0, 3_000, 8_000, 16_000, 22_000, 5_000)
        val ends = intArrayOf(90_000, 12_000, 19_000, 24_000, 28_000, 75_000)
        val index = TimelineBucketIndex(starts, ends, starts.size)

        assertArrayEquals(intArrayOf(0, 1, 2, 5), index.queryRange(0, 15_000))
        assertArrayEquals(intArrayOf(0, 2, 3, 4, 5), index.queryRange(15_000, 25_000))
        assertArrayEquals(intArrayOf(3, 4), index.queryRange(15_000, 25_000, minStartMs = 15_000))
        assertArrayEquals(intArrayOf(0, 5), index.queryRange(40_000, 60_000))
    }

    /**
     * 在前 30 秒低密度与 40~60 秒 3,200 条/秒超高密度粒子段上分别调用 `planElasticWindow`，
     * 验证低密度段使用完整 `[-5s, +15s)` 窗口，高密度段自动按约 1:3 收缩窗口使活跃事件数受控在目标值附近。
     */
    @Test
    fun planElasticWindow_shrinksWindowProportionallyUnderHighEventDensity() {
        val totalEvents = 1 + 6 + 64_000
        val starts = IntArray(totalEvents)
        val ends = IntArray(totalEvents)
        var cursor = 0
        // 全片常驻事件
        starts[cursor] = 0
        ends[cursor++] = 80_000
        // 0..30s 低密度事件
        for (i in 0 until 6) {
            starts[cursor] = i * 5_000
            ends[cursor++] = i * 5_000 + 2_000
        }
        // 40..60s 每秒 3,200 条粒子事件
        for (i in 0 until 64_000) {
            val s = 40_000 + (i * 20_000L / 64_000L).toInt()
            starts[cursor] = s
            ends[cursor++] = s + 200
        }
        val index = TimelineBucketIndex(starts, ends, cursor)

        val sparseWindow = index.planElasticWindow(anchorTimeMs = 10_000)
        assertEquals(5_000, sparseWindow.first)
        assertEquals(25_000, sparseWindow.last + 1)

        val denseWindow = index.planElasticWindow(anchorTimeMs = 50_000)
        val denseStart = denseWindow.first
        val denseEnd = denseWindow.last + 1
        val lookbehind = 50_000 - denseStart
        val lookahead = denseEnd - 50_000
        assertTrue("高密度窗口应显著小于默认 20s 跨度，实际=${denseEnd - denseStart}", (denseEnd - denseStart) < 6_000)
        assertTrue("高密度窗口应保留回看安全垫，实际=$lookbehind", lookbehind >= 200)
        assertTrue("高密度窗口前瞻应大于回看，lookbehind=$lookbehind, lookahead=$lookahead", lookahead > lookbehind)
        val sampledIds = index.queryRange(denseStart, denseEnd)
        assertTrue("高密度收缩后窗口事件数应控制在合理范围，实际=${sampledIds.size}", sampledIds.size in 8_000..16_000)
        assertEquals("全片常驻事件 0 必须包含在高密度窗口内", 0, sampledIds[0])
    }
}
