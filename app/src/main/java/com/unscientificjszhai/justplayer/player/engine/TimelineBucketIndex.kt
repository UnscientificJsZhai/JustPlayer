package com.unscientificjszhai.justplayer.player.engine

import java.util.Arrays

private const val DEFAULT_LOOKBEHIND_MS = 5_000
private const val DEFAULT_LOOKAHEAD_MS = 15_000
private const val DEFAULT_TARGET_EVENTS = 12_000
private const val DEFAULT_MIN_FORWARD_MS = 400
private const val MIN_LOOKBEHIND_MS = 200
private const val MIN_EVENT_BUDGET = 1_000
private const val INITIAL_QUERY_BUFFER = 64
private const val WINDOW_LOOKBEHIND_DIVISOR = 4

/**
 * 面向百万级字幕事件的零装箱两级时间分桶索引，供磁盘窗口化 [IndexedAssTrack] 与内存 [SubtitleDocument] 复用。
 *
 * 将跨度不超过 20 秒的短中期事件按 5 秒时间桶压缩为 CSR 稀疏数组，将跨度超过 20 秒的长跨度常驻事件
 * 单独按起点升序存储，实现 O(1) 桶定位与 O(log N + K) 区间查询，并严格输出按原始 `eventId`（即 `ReadOrder`）
 * 升序排列的无重结果。
 *
 * @param startMsArray 各事件生效起点毫秒数组，下标即事件 ID。
 * @param endMsArray 各事件生效终点毫秒数组（排他），与 [startMsArray] 等长。
 * @property eventCount 索引覆盖的有效事件总数。
 */
internal class TimelineBucketIndex(
    private val startMsArray: IntArray,
    private val endMsArray: IntArray,
    val eventCount: Int,
) {
    /** 全部有效事件的最大结束时间（毫秒），无有效事件时为 `0`。 */
    val maxEndMs: Int

    /** 5 秒时间桶总数，无有效事件时为 `0`。 */
    val bucketCount: Int

    private val bucketOffsets: IntArray
    private val bucketEventIds: IntArray
    private val longSpanIds: IntArray
    private val longSpanStartMs: IntArray
    private val longSpanEndMs: IntArray

    /** 跨度超过 4 个时间桶（> 20 秒）的长跨度常驻事件数量。 */
    val longSpanCount: Int
        get() = longSpanIds.size

    init {
        var computedMaxEnd = 0
        for (i in 0 until eventCount) {
            val s = startMsArray[i]
            val e = endMsArray[i]
            if (e > s && e > computedMaxEnd) {
                computedMaxEnd = e
            }
        }
        maxEndMs = computedMaxEnd
        if (eventCount <= 0 || computedMaxEnd <= 0) {
            bucketCount = 0
            bucketOffsets = IntArray(1)
            bucketEventIds = IntArray(0)
            longSpanIds = IntArray(0)
            longSpanStartMs = IntArray(0)
            longSpanEndMs = IntArray(0)
        } else {
            val totalBuckets = ((computedMaxEnd - 1) / BUCKET_MS) + 1
            bucketCount = totalBuckets
            val counts = IntArray(totalBuckets)
            var longCount = 0
            for (i in 0 until eventCount) {
                val s = startMsArray[i].coerceAtLeast(0)
                val e = endMsArray[i]
                if (e <= s) continue
                val firstB = s / BUCKET_MS
                val lastB = (e - 1) / BUCKET_MS
                if (lastB - firstB + 1 <= MAX_DIRECT_BUCKET_SPAN) {
                    for (b in firstB..lastB) {
                        counts[b]++
                    }
                } else {
                    longCount++
                }
            }
            val offsets = IntArray(totalBuckets + 1)
            var totalEntries = 0
            for (b in 0 until totalBuckets) {
                offsets[b] = totalEntries
                totalEntries += counts[b]
            }
            offsets[totalBuckets] = totalEntries
            val flatIds = IntArray(totalEntries)
            val cursors = offsets.copyOf(totalBuckets)
            val lIds = IntArray(longCount)
            val lStarts = IntArray(longCount)
            val lEnds = IntArray(longCount)
            var lIdx = 0
            for (i in 0 until eventCount) {
                val s = startMsArray[i].coerceAtLeast(0)
                val e = endMsArray[i]
                if (e <= s) continue
                val firstB = s / BUCKET_MS
                val lastB = (e - 1) / BUCKET_MS
                if (lastB - firstB + 1 <= MAX_DIRECT_BUCKET_SPAN) {
                    for (b in firstB..lastB) {
                        flatIds[cursors[b]++] = i
                    }
                } else {
                    lIds[lIdx] = i
                    lStarts[lIdx] = s
                    lEnds[lIdx] = e
                    lIdx++
                }
            }
            sortLongSpansByStartMs(lIds, lStarts, lEnds)
            bucketOffsets = offsets
            bucketEventIds = flatIds
            longSpanIds = lIds
            longSpanStartMs = lStarts
            longSpanEndMs = lEnds
        }
    }

    /**
     * 判断指定事件是否归入长跨度常驻事件表（跨度 > 4 个时间桶）。
     *
     * @param eventId 0 基事件下标。
     * @return 为长跨度常驻事件时返回真。
     */
    fun isLongSpan(eventId: Int): Boolean {
        if (eventId !in 0 until eventCount) return false
        val s = startMsArray[eventId].coerceAtLeast(0)
        val e = endMsArray[eventId]
        if (e <= s) return false
        val firstB = s / BUCKET_MS
        val lastB = (e - 1) / BUCKET_MS
        return (lastB - firstB + 1) > MAX_DIRECT_BUCKET_SPAN
    }

    /**
     * 查询在 [timeMs] 时刻生效（满足 `startMs <= timeMs < endMs`）的全部事件 ID，按 ID 升序无重返回。
     *
     * @param timeMs 查询时刻，单位毫秒。
     * @return 按原始 `ReadOrder` 升序排列的生效事件 ID 数组。
     */
    fun queryAt(timeMs: Int): IntArray {
        if (eventCount <= 0 || bucketCount <= 0) return IntArray(0)
        if (timeMs < 0 || timeMs >= maxEndMs) return IntArray(0)
        val collector = IntListBuilder(INITIAL_QUERY_BUFFER)
        val bucket = timeMs / BUCKET_MS
        if (bucket in 0 until bucketCount) {
            val from = bucketOffsets[bucket]
            val to = bucketOffsets[bucket + 1]
            for (idx in from until to) {
                val id = bucketEventIds[idx]
                if (timeMs >= startMsArray[id] && timeMs < endMsArray[id]) {
                    collector.add(id)
                }
            }
        }
        val upper = upperBound(longSpanStartMs, timeMs)
        for (k in 0 until upper) {
            if (timeMs < longSpanEndMs[k]) {
                collector.add(longSpanIds[k])
            }
        }
        return collector.toSortedArray()
    }

    /**
     * 查询与半开区间 `[rangeStartMs, rangeEndMs)` 相交且 `startMs >= minStartMs` 的全部事件 ID。
     *
     * 全量窗口装填传 `minStartMs = Int.MIN_VALUE`，确保 100% 召回横跨当前窗口的长跨度常驻事件；
     * 正向滑窗增量装填传 `minStartMs = oldWindowEndMs`，仅提取新进入窗口的增量事件。
     *
     * @param rangeStartMs 窗口起点（含），单位毫秒。
     * @param rangeEndMs 窗口终点（不含），单位毫秒。
     * @param minStartMs 事件起点过滤下界（含），默认不限制。
     * @return 严格按原始 `ReadOrder` 升序排列且无重复的事件 ID 数组。
     */
    fun queryRange(
        rangeStartMs: Int,
        rangeEndMs: Int,
        minStartMs: Int = Int.MIN_VALUE,
    ): IntArray {
        if (eventCount <= 0 || bucketCount <= 0) return IntArray(0)
        if (rangeEndMs <= rangeStartMs || rangeEndMs <= 0 || rangeStartMs >= maxEndMs) return IntArray(0)
        val collector = IntListBuilder(INITIAL_QUERY_BUFFER)
        val firstB = (rangeStartMs.coerceAtLeast(0) / BUCKET_MS).coerceIn(0, bucketCount - 1)
        val lastB = ((rangeEndMs - 1).coerceAtLeast(0) / BUCKET_MS).coerceIn(0, bucketCount - 1)
        for (b in firstB..lastB) {
            val from = bucketOffsets[b]
            val to = bucketOffsets[b + 1]
            for (idx in from until to) {
                val id = bucketEventIds[idx]
                val s = startMsArray[id]
                val e = endMsArray[id]
                if (s < rangeEndMs && e > rangeStartMs && s >= minStartMs) {
                    collector.add(id)
                }
            }
        }
        val upper = upperBound(longSpanStartMs, rangeEndMs - 1)
        val lower = if (minStartMs > Int.MIN_VALUE) lowerBound(longSpanStartMs, minStartMs) else 0
        for (k in lower until upper) {
            if (longSpanEndMs[k] > rangeStartMs) {
                collector.add(longSpanIds[k])
            }
        }
        return collector.toSortedDistinctArray()
    }

    /**
     * 基于锚点附近的局部事件密度规划弹性滞回时间窗口 `[range.first, range.last + 1)`。
     *
     * 低密度字幕使用完整的 `[-maxLookbehindMs, +maxLookaheadMs)` 滞回窗口；
     * 高密度特效段按 `1:3` 比例自适应收缩前后跨度，使单窗口活跃事件数稳定在 [targetEvents] 左右，
     * 避免 `libass` 每帧遍历数万事件导致掉帧，同时保留前后双向滞回安全垫。
     *
     * @param anchorTimeMs 当前播放或定位锚点时间，单位毫秒。
     * @param maxLookbehindMs 最大回看安全垫时长，单位毫秒，默认 5,000 ms。
     * @param maxLookaheadMs 最大前瞻预读时长，单位毫秒，默认 15,000 ms。
     * @param targetEvents 单窗口期望控制的事件数目标，默认 12,000 条。
     * @param minForwardMs 极端高密度下保证的最小前瞻时长，单位毫秒，默认 400 ms。
     * @return 非空的闭区间 `startMs until endMs`，调用方以 `first` 为起点（含）、`last + 1` 为终点（不含）。
     */
    fun planElasticWindow(
        anchorTimeMs: Int,
        maxLookbehindMs: Int = DEFAULT_LOOKBEHIND_MS,
        maxLookaheadMs: Int = DEFAULT_LOOKAHEAD_MS,
        targetEvents: Int = DEFAULT_TARGET_EVENTS,
        minForwardMs: Int = DEFAULT_MIN_FORWARD_MS,
    ): IntRange {
        val anchor = anchorTimeMs.coerceIn(0, Int.MAX_VALUE - 1)
        if (eventCount <= 0 || bucketCount <= 0 || maxEndMs <= 0) {
            val start = (anchor - maxLookbehindMs).coerceAtLeast(0)
            val end = (anchor.toLong() + maxLookaheadMs.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return start until end.coerceAtLeast(start + 1)
        }
        val b0 = (anchor / BUCKET_MS).coerceIn(0, bucketCount - 1)
        val b1 = (b0 + 1).coerceAtMost(bucketCount - 1)
        val peakBucketCount = maxOf(bucketSize(b0), bucketSize(b1))
        val activeLongCount = countActiveLongSpansAt(anchor)
        val budget = (targetEvents - activeLongCount).coerceAtLeast(MIN_EVENT_BUDGET)
        val maxTotalMs = maxLookbehindMs + maxLookaheadMs
        val ratePerMs = peakBucketCount.toDouble() / BUCKET_MS.toDouble()
        val lookbehind: Int
        val lookahead: Int
        if (ratePerMs <= 0.0 || ratePerMs * maxTotalMs <= budget.toDouble()) {
            lookbehind = maxLookbehindMs
            lookahead = maxLookaheadMs
        } else {
            val scaledTotal = (budget.toDouble() / ratePerMs).toInt()
            val minBehind = MIN_LOOKBEHIND_MS.coerceAtMost(maxLookbehindMs)
            val minAhead = minForwardMs.coerceAtMost(maxLookaheadMs)
            lookbehind = (scaledTotal / WINDOW_LOOKBEHIND_DIVISOR).coerceIn(minBehind, maxLookbehindMs)
            lookahead = (scaledTotal - lookbehind).coerceIn(minAhead, maxLookaheadMs)
        }
        val startMs = (anchor - lookbehind).coerceAtLeast(0)
        val endMs =
            (anchor.toLong() + lookahead.toLong())
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
                .coerceAtLeast(startMs + 1)
        return startMs until endMs
    }

    private fun bucketSize(bucket: Int): Int = bucketOffsets[bucket + 1] - bucketOffsets[bucket]

    private fun countActiveLongSpansAt(timeMs: Int): Int {
        val upper = upperBound(longSpanStartMs, timeMs)
        var count = 0
        for (k in 0 until upper) {
            if (timeMs < longSpanEndMs[k]) {
                count++
            }
        }
        return count
    }

    private fun lowerBound(
        array: IntArray,
        target: Int,
    ): Int {
        var lo = 0
        var hi = array.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (array[mid] < target) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        return lo
    }

    private fun upperBound(
        array: IntArray,
        target: Int,
    ): Int {
        var lo = 0
        var hi = array.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (array[mid] <= target) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        return lo
    }

    private fun sortLongSpansByStartMs(
        ids: IntArray,
        starts: IntArray,
        ends: IntArray,
    ) {
        val n = ids.size
        if (n <= 1) return
        for (i in (n / 2) - 1 downTo 0) {
            siftDown(ids, starts, ends, i, n)
        }
        for (end in n - 1 downTo 1) {
            swapTriplet(ids, starts, ends, 0, end)
            siftDown(ids, starts, ends, 0, end)
        }
    }

    private fun siftDown(
        ids: IntArray,
        starts: IntArray,
        ends: IntArray,
        startIdx: Int,
        heapSize: Int,
    ) {
        var root = startIdx
        while (true) {
            val left = (root shl 1) + 1
            if (left >= heapSize) break
            var largest = root
            if (isLongSpanGreater(starts, ids, left, largest)) {
                largest = left
            }
            val right = left + 1
            if (right < heapSize && isLongSpanGreater(starts, ids, right, largest)) {
                largest = right
            }
            if (largest == root) break
            swapTriplet(ids, starts, ends, root, largest)
            root = largest
        }
    }

    private fun isLongSpanGreater(
        starts: IntArray,
        ids: IntArray,
        a: Int,
        b: Int,
    ): Boolean = starts[a] > starts[b] || (starts[a] == starts[b] && ids[a] > ids[b])

    private fun swapTriplet(
        ids: IntArray,
        starts: IntArray,
        ends: IntArray,
        a: Int,
        b: Int,
    ) {
        val tmpId = ids[a]
        ids[a] = ids[b]
        ids[b] = tmpId
        val tmpS = starts[a]
        starts[a] = starts[b]
        starts[b] = tmpS
        val tmpE = ends[a]
        ends[a] = ends[b]
        ends[b] = tmpE
    }

    /** 零装箱动态整型列表构造器，支持快速排序与原地去重。 */
    private class IntListBuilder(
        initialCapacity: Int,
    ) {
        private var data = IntArray(initialCapacity)
        private var size = 0

        fun add(value: Int) {
            if (size == data.size) {
                data = data.copyOf(data.size shl 1)
            }
            data[size++] = value
        }

        fun toSortedArray(): IntArray {
            if (size == 0) return IntArray(0)
            val result = data.copyOf(size)
            Arrays.sort(result)
            return result
        }

        fun toSortedDistinctArray(): IntArray {
            if (size == 0) return IntArray(0)
            Arrays.sort(data, 0, size)
            var write = 1
            for (read in 1 until size) {
                if (data[read] != data[write - 1]) {
                    data[write++] = data[read]
                }
            }
            return data.copyOf(write)
        }
    }

    /** 定义时间分桶粒度与直投桶跨度上限常量。 */
    internal companion object {
        /** 单个时间桶覆盖的时长（5 秒）。 */
        const val BUCKET_MS = 5_000

        /** 最多直投的连续桶数量（超过 20 秒归入长跨度常驻表）。 */
        const val MAX_DIRECT_BUCKET_SPAN = 4
    }
}
