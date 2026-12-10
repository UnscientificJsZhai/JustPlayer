package com.unscientificjszhai.justplayer.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证播放进度条已缓存高亮区间的来源过滤与前向裁剪逻辑。 */
class PlayerProgressCachedRangeTest {
    /** 本地视频即使携带缓冲时间区间也不应在进度条上区分已缓存颜色。 */
    @Test fun localVideo_returnsEmptyCachedFractions() {
        val result =
            resolveForwardCachedFractions(
                isNetworkVideo = false,
                positionMs = 60_000L,
                durationMs = 600_000L,
                bufferedRangesMs = listOf(60_000L..360_000L),
            )
        assertTrue(result.isEmpty())
    }

    /** 网络视频应丢弃完全早于当前进度的区间、裁切跨当前进度的区间，并保留之后的全部已缓存区间。 */
    @Test fun networkVideo_clipsRangesBeforeCurrentPositionAndNormalizesForwardSegments() {
        val result =
            resolveForwardCachedFractions(
                isNetworkVideo = true,
                positionMs = 200_000L,
                durationMs = 1_000_000L,
                bufferedRangesMs =
                    listOf(
                        10_000L..120_000L, // 完全在当前播放进度之前，应忽略
                        150_000L..450_000L, // 跨越当前播放进度，应裁剪为 200_000..450_000
                        600_000L..800_000L, // 完全在当前播放进度之后，应完整保留
                    ),
            )
        assertEquals(2, result.size)
        assertEquals(0.2f, result[0].start, 1e-4f)
        assertEquals(0.45f, result[0].endInclusive, 1e-4f)
        assertEquals(0.6f, result[1].start, 1e-4f)
        assertEquals(0.8f, result[1].endInclusive, 1e-4f)
    }

    /** 时长未知或已播放到末尾时应安全返回空列表而不发生除零或越界。 */
    @Test fun invalidDurationOrAtEnd_returnsEmptyList() {
        assertTrue(
            resolveForwardCachedFractions(
                isNetworkVideo = true,
                positionMs = 10_000L,
                durationMs = 0L,
                bufferedRangesMs = listOf(0L..10_000L),
            ).isEmpty(),
        )
        assertTrue(
            resolveForwardCachedFractions(
                isNetworkVideo = true,
                positionMs = 100_000L,
                durationMs = 100_000L,
                bufferedRangesMs = listOf(0L..100_000L),
            ).isEmpty(),
        )
    }
}
