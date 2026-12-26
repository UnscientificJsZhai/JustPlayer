package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.SubtitleTooLarge
import java.util.Arrays

private const val DEFAULT_LOOKBEHIND_MS = 5_000
private const val DEFAULT_LOOKAHEAD_MS = 15_000
private const val DEFAULT_TARGET_EVENTS = 12_000
private const val DEFAULT_TARGET_WINDOW_BYTES = 8L * 1024L * 1024L
private const val MIN_WINDOW_BYTE_BUDGET = 256L * 1024L
private const val DEFAULT_MIN_FORWARD_MS = 400
private const val MIN_LOOKBEHIND_MS = 200
private const val MIN_EVENT_BUDGET = 1_000
private const val INITIAL_QUERY_BUFFER = 64
private const val WINDOW_LOOKBEHIND_DIVISOR = 4
private const val MIN_HEAP_BYTES = 1L * 1024L * 1024L
private const val MIN_INDEX_BUDGET_BYTES = 512L * 1024L
private const val MAX_INDEX_BUDGET_BYTES = 256L * 1024L * 1024L
private const val HEAP_BUDGET_NUMERATOR = 7L
private const val HEAP_BUDGET_DENOMINATOR = 20L
private const val PER_EVENT_TABLE_BYTES = 16L
private const val OLD_PACKED_RANGES_BYTES = 8L
private const val PER_EVENT_COMPACT_BASE_BYTES = 24L
private const val DEFAULT_GROWTH_SWITCH_THRESHOLD = 65_536
private const val MAX_INDEX_ARRAY_CAPACITY = 16_000_000
private const val INT_BYTES = 4L
private const val ASS_LONG_SPAN_RECORD_BYTES = 16L
private const val TEXT_LONG_SPAN_RECORD_BYTES = 12L
private const val ASS_BUCKET_META_BYTES = 20L
private const val TEXT_BUCKET_META_BYTES = 12L

/**
 * 基于当前进程可用 JVM 最大堆计算的磁盘字幕索引动态内存预算防护器。
 *
 * 在流式扫描扩容、收尾紧凑拷贝与 [TimelineBucketIndex] 分桶数组分配三个节点核算瞬时峰值，
 * 防止数百万行超密集字幕文件在受限堆下触发 `OutOfMemoryError`，改为受控抛出 [SubtitleTooLarge]。
 */
internal object SubtitleIndexMemoryBudget {
    /**
     * 按最大堆的 35% 计算单条外挂字幕建索引允许的峰值内存预算（字节）。
     *
     * @param maxHeapBytes JVM 最大可用堆大小，默认读取 `Runtime.getRuntime().maxMemory()`，单测可注入受控值。
     * @return 单轨道建索引允许的峰值内存上限，单位字节。
     */
    fun computeTrackIndexPeakBudgetBytes(maxHeapBytes: Long = Runtime.getRuntime().maxMemory()): Long {
        val safeMaxHeap = MAX_INDEX_BUDGET_BYTES * HEAP_BUDGET_DENOMINATOR
        val clampedHeap = maxHeapBytes.coerceIn(MIN_HEAP_BYTES, safeMaxHeap)
        return ((clampedHeap * HEAP_BUDGET_NUMERATOR) / HEAP_BUDGET_DENOMINATOR)
            .coerceIn(MIN_INDEX_BUDGET_BYTES, MAX_INDEX_BUDGET_BYTES)
    }

    /**
     * 计算主表原始数组在动态堆预算内可安全扩容到的下一个容量。
     *
     * 同时约束扩容瞬间 `startMs`/`endMs`/`packedRanges` 拷贝峰值（`16 * nextCap + 8 * currentCap`）
     * 与后续收尾驻留基底（`24 * nextCap`），超限时直接抛出 [SubtitleTooLarge]。
     *
     * @param currentCap 当前数组容量。
     * @param count 当前已写入事件数量。
     * @param budgetBytes 单轨道建索引峰值预算（字节）。
     * @param extraBytes 当前已占用的额外头信息或辅助映射估算字节。
     * @param growthSwitchThreshold 从 2x 切换为 1.5x 扩容的容量阈值。
     * @param maxEventsCap 硬性事件条数上限。
     * @return 允许扩容到的安全新容量（严格大于 [currentCap]）。
     */
    @Suppress("LongParameterList") // 集中核算动态扩容策略所需的当前容量、已存条数、预算与硬上限参数。
    fun resolveSafeNextCapacity(
        currentCap: Int,
        count: Int,
        budgetBytes: Long,
        extraBytes: Long = 0L,
        growthSwitchThreshold: Int = DEFAULT_GROWTH_SWITCH_THRESHOLD,
        maxEventsCap: Int = MAX_INDEX_ARRAY_CAPACITY,
    ): Int {
        val availableForExpand = budgetBytes - OLD_PACKED_RANGES_BYTES * currentCap.toLong() - extraBytes
        val availableForBase = budgetBytes - extraBytes
        if (availableForExpand <= 0L || availableForBase <= 0L) throw SubtitleTooLarge()
        val maxByExpand = availableForExpand / PER_EVENT_TABLE_BYTES
        val maxByBase = availableForBase / PER_EVENT_COMPACT_BASE_BYTES
        val maxAllowed = minOf(maxByExpand, maxByBase, maxEventsCap.toLong()).toInt()
        if (count >= maxAllowed || maxAllowed <= currentCap) throw SubtitleTooLarge()
        val grown =
            if (currentCap >= growthSwitchThreshold) {
                currentCap + (currentCap ushr 1)
            } else {
                currentCap shl 1
            }
        return grown.coerceIn(currentCap + 1, maxAllowed)
    }

    /**
     * 在扫描结束执行主表紧凑 `copyOf(count)` 前核验瞬时双份数组峰值与驻留基底是否仍在预算内。
     *
     * @param currentCap 当前数组容量。
     * @param count 最终有效事件条数。
     * @param budgetBytes 单轨道建索引峰值预算（字节）。
     * @param extraBytes 额外辅助结构估算字节。
     */
    fun ensureCompactCopyWithinBudget(
        currentCap: Int,
        count: Int,
        budgetBytes: Long,
        extraBytes: Long = 0L,
    ) {
        val copyPeak = PER_EVENT_TABLE_BYTES * count.toLong() + OLD_PACKED_RANGES_BYTES * currentCap.toLong()
        val compactBase = PER_EVENT_COMPACT_BASE_BYTES * count.toLong()
        if (maxOf(copyPeak, compactBase) + extraBytes > budgetBytes) {
            throw SubtitleTooLarge()
        }
    }
}

/**
 * 面向百万级字幕事件的零装箱两级时间分桶索引，供磁盘窗口化 [IndexedAssTrack]、[IndexedTextTrack] 与内存 [SubtitleDocument] 复用。
 *
 * 将跨度不超过 20 秒的短中期事件按 5 秒时间桶压缩为 CSR 稀疏数组，将跨度超过 20 秒的长跨度常驻事件
 * 单独按起点升序存储，实现 O(1) 桶定位与 O(log N + K) 区间查询，并严格输出按原始 `eventId`（即 `ReadOrder`）
 * 升序排列的无重结果。传入可选 [byteLengths] 时同步维护每桶与长跨度事件的字节统计，供双预算弹性窗口规划使用。
 *
 * @param startMsArray 各事件生效起点毫秒数组，下标即事件 ID。
 * @param endMsArray 各事件生效终点毫秒数组（排他），与 [startMsArray] 等长。
 * @property eventCount 索引覆盖的有效事件总数。
 * @param byteLengths 可选的各事件磁盘字节长度数组；普通文本索引可传 `null` 以节省内存。
 * @param peakBudgetBytes 允许的分桶构建总峰值内存预算（字节），超限时在分配大数组前抛出 [SubtitleTooLarge]。
 * @param baseTableBytes 调用方主表已占用的基底内存估算（字节），计入分桶峰值预算核算。
 */
internal class TimelineBucketIndex(
    private val startMsArray: IntArray,
    private val endMsArray: IntArray,
    val eventCount: Int,
    byteLengths: IntArray? = null,
    peakBudgetBytes: Long = Long.MAX_VALUE,
    baseTableBytes: Long = 0L,
) {
    private val built =
        buildIndexData(
            startMsArray = startMsArray,
            endMsArray = endMsArray,
            eventCount = eventCount,
            byteLengths = byteLengths,
            peakBudgetBytes = peakBudgetBytes,
            baseTableBytes = baseTableBytes,
        )

    /** 全部有效事件的最大结束时间（毫秒），无有效事件时为 `0`。 */
    val maxEndMs: Int = built.maxEndMs

    /** 5 秒时间桶总数，无有效事件时为 `0`。 */
    val bucketCount: Int = built.bucketCount

    private val bucketOffsets: IntArray = built.bucketOffsets
    private val bucketEventIds: IntArray = built.bucketEventIds
    private val bucketBytes: LongArray = built.bucketBytes
    private val longSpanIds: IntArray = built.longSpanIds
    private val longSpanStartMs: IntArray = built.longSpanStartMs
    private val longSpanEndMs: IntArray = built.longSpanEndMs
    private val longSpanBytes: IntArray = built.longSpanBytes

    /** 跨度超过 4 个时间桶（> 20 秒）的长跨度常驻事件数量。 */
    val longSpanCount: Int
        get() = longSpanIds.size

    /**
     * 判断指定事件是否归入长跨度常驻事件表（跨度 > 4 个时间桶）。
     *
     * @param eventId 0 基事件下标。
     * @return 为长跨度常驻事件时返回真。
     */
    fun isLongSpan(eventId: Int): Boolean {
        if (eventId !in 0..<eventCount) return false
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
        if (timeMs !in 0..<maxEndMs) return IntArray(0)
        val collector = IntListBuilder(INITIAL_QUERY_BUFFER)
        val bucket = timeMs / BUCKET_MS
        if (bucket in 0..<bucketCount) {
            val from = bucketOffsets[bucket]
            val to = bucketOffsets[bucket + 1]
            for (idx in from..<to) {
                val id = bucketEventIds[idx]
                if (timeMs in startMsArray[id]..<endMsArray[id]) {
                    collector.add(id)
                }
            }
        }
        val upper = upperBound(longSpanStartMs, timeMs)
        for (k in 0..<upper) {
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
            for (idx in from..<to) {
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
        for (k in lower..<upper) {
            if (longSpanEndMs[k] > rangeStartMs) {
                collector.add(longSpanIds[k])
            }
        }
        return collector.toSortedDistinctArray()
    }

    /**
     * 基于锚点附近的局部「事件条数 + 字节数」双速率规划弹性滞回时间窗口 `[range.first, range.last + 1)`。
     *
     * 低密度字幕使用完整的 `[-maxLookbehindMs, +maxLookaheadMs)` 滞回窗口；
     * 高密度事件或重型 `\p1` 矢量绘图段按条数预算与字节预算中更紧者以 `1:3` 比例对称收缩前后跨度，
     * 使单窗口活跃事件数与总字节数同时受控，并保留前后双向滞回安全垫。
     *
     * @param anchorTimeMs 当前播放或定位锚点时间，单位毫秒。
     * @param maxLookbehindMs 最大回看安全垫时长，单位毫秒，默认 5,000 ms。
     * @param maxLookaheadMs 最大前瞻预读时长，单位毫秒，默认 15,000 ms。
     * @param targetEvents 单窗口期望控制的事件数目标，默认 12,000 条。
     * @param minForwardMs 极端高密度下保证的最小前瞻时长，单位毫秒，默认 400 ms。
     * @param targetBytes 单窗口期望控制的原始字节目标，默认 8 MiB；无字节统计时忽略。
     * @return 非空的闭区间 `startMs..<endMs`，调用方以 `first` 为起点（含）、`last + 1` 为终点（不含）。
     */
    fun planElasticWindow(
        anchorTimeMs: Int,
        maxLookbehindMs: Int = DEFAULT_LOOKBEHIND_MS,
        maxLookaheadMs: Int = DEFAULT_LOOKAHEAD_MS,
        targetEvents: Int = DEFAULT_TARGET_EVENTS,
        minForwardMs: Int = DEFAULT_MIN_FORWARD_MS,
        targetBytes: Long = DEFAULT_TARGET_WINDOW_BYTES,
    ): IntRange {
        val anchor = anchorTimeMs.coerceIn(0, Int.MAX_VALUE - 1)
        if (eventCount <= 0 || bucketCount <= 0 || maxEndMs <= 0) {
            val start = (anchor - maxLookbehindMs).coerceAtLeast(0)
            val end = (anchor.toLong() + maxLookaheadMs.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return start..<end.coerceAtLeast(start + 1)
        }
        val b0 = (anchor / BUCKET_MS).coerceIn(0, bucketCount - 1)
        val b1 = (b0 + 1).coerceAtMost(bucketCount - 1)
        val maxTotalMs = maxLookbehindMs + maxLookaheadMs
        val activeLongStats = measureActiveLongSpansAt(anchor)
        val countSpanMs = computeCountLimitedSpanMs(b0, b1, activeLongStats.first, targetEvents, maxTotalMs)
        val byteSpanMs = computeByteLimitedSpanMs(b0, b1, activeLongStats.second, targetBytes, maxTotalMs)
        val effectiveTotalMs = minOf(countSpanMs, byteSpanMs)
        val lookbehind: Int
        val lookahead: Int
        if (effectiveTotalMs >= maxTotalMs) {
            lookbehind = maxLookbehindMs
            lookahead = maxLookaheadMs
        } else {
            val minBehind = MIN_LOOKBEHIND_MS.coerceAtMost(maxLookbehindMs)
            val minAhead = minForwardMs.coerceAtMost(maxLookaheadMs)
            lookbehind = (effectiveTotalMs / WINDOW_LOOKBEHIND_DIVISOR).coerceIn(minBehind, maxLookbehindMs)
            lookahead = (effectiveTotalMs - lookbehind).coerceIn(minAhead, maxLookaheadMs)
        }
        val startMs = (anchor - lookbehind).coerceAtLeast(0)
        val endMs =
            (anchor.toLong() + lookahead.toLong())
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
                .coerceAtLeast(startMs + 1)
        return startMs..<endMs
    }

    private fun computeCountLimitedSpanMs(
        b0: Int,
        b1: Int,
        activeLongCount: Int,
        targetEvents: Int,
        maxTotalMs: Int,
    ): Int {
        val peakBucketCount = maxOf(bucketSize(b0), bucketSize(b1))
        val ratePerMs = peakBucketCount.toDouble() / BUCKET_MS.toDouble()
        val budget = (targetEvents - activeLongCount).coerceAtLeast(MIN_EVENT_BUDGET)
        return if (ratePerMs <= 0.0 || ratePerMs * maxTotalMs <= budget.toDouble()) {
            maxTotalMs
        } else {
            (budget.toDouble() / ratePerMs).toInt().coerceAtLeast(0)
        }
    }

    private fun computeByteLimitedSpanMs(
        b0: Int,
        b1: Int,
        activeLongBytes: Long,
        targetBytes: Long,
        maxTotalMs: Int,
    ): Int {
        if (bucketBytes.isEmpty() || targetBytes <= 0L) return maxTotalMs
        val peakBytes = maxOf(bucketBytes[b0], bucketBytes[b1])
        val ratePerMs = peakBytes.toDouble() / BUCKET_MS.toDouble()
        val floorBudget = MIN_WINDOW_BYTE_BUDGET.coerceAtMost(targetBytes)
        val budget = (targetBytes - activeLongBytes).coerceAtLeast(floorBudget)
        return if (ratePerMs <= 0.0 || ratePerMs * maxTotalMs <= budget.toDouble()) {
            maxTotalMs
        } else {
            (budget.toDouble() / ratePerMs).toInt().coerceAtLeast(0)
        }
    }

    private fun bucketSize(bucket: Int): Int = bucketOffsets[bucket + 1] - bucketOffsets[bucket]

    private fun measureActiveLongSpansAt(timeMs: Int): Pair<Int, Long> {
        val upper = upperBound(longSpanStartMs, timeMs)
        val hasBytes = longSpanBytes.isNotEmpty()
        var count = 0
        var bytes = 0L
        for (k in 0..<upper) {
            if (timeMs < longSpanEndMs[k]) {
                count++
                if (hasBytes) bytes += longSpanBytes[k].toLong()
            }
        }
        return count to bytes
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

    /**
     * 封装两级分桶索引构造完成后的不可变底层数组集合。
     *
     * @property maxEndMs 全部有效事件的最大结束时间（毫秒）。
     * @property bucketCount 5 秒时间桶总数。
     * @property bucketOffsets CSR 桶偏移前缀和数组。
     * @property bucketEventIds CSR 紧凑事件 ID 数组。
     * @property bucketBytes 每个 5 秒时间桶内事件字节总和数组，未启用字节统计时为空数组。
     * @property longSpanIds 按起点升序排列的长跨度事件 ID 数组。
     * @property longSpanStartMs 与 [longSpanIds] 对齐的起点毫秒数组。
     * @property longSpanEndMs 与 [longSpanIds] 对齐的终点毫秒数组。
     * @property longSpanBytes 与 [longSpanIds] 对齐的字节长度数组，未启用字节统计时为空数组。
     */
    @Suppress("LongParameterList") // 打包不可变索引底层平行原始数组，避免分散构造状态。
    private class BuiltIndexData(
        val maxEndMs: Int,
        val bucketCount: Int,
        val bucketOffsets: IntArray,
        val bucketEventIds: IntArray,
        val bucketBytes: LongArray,
        val longSpanIds: IntArray,
        val longSpanStartMs: IntArray,
        val longSpanEndMs: IntArray,
        val longSpanBytes: IntArray,
    )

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
            for (read in 1..<size) {
                if (data[read] != data[write - 1]) {
                    data[write++] = data[read]
                }
            }
            return data.copyOf(write)
        }
    }

    /** 定义时间分桶粒度、直投桶跨度上限常量及不可变索引构建辅助函数。 */
    internal companion object {
        /** 单个时间桶覆盖的时长（5 秒）。 */
        const val BUCKET_MS = 5_000

        /** 最多直投的连续桶数量（超过 20 秒归入长跨度常驻表）。 */
        const val MAX_DIRECT_BUCKET_SPAN = 4

        @Suppress("LongParameterList") // 单遍零装箱构建时间桶与长跨度数组并校验峰值内存预算。
        private fun buildIndexData(
            startMsArray: IntArray,
            endMsArray: IntArray,
            eventCount: Int,
            byteLengths: IntArray?,
            peakBudgetBytes: Long,
            baseTableBytes: Long,
        ): BuiltIndexData {
            val maxEnd = computeMaxEndMs(startMsArray, endMsArray, eventCount)
            if (eventCount <= 0 || maxEnd <= 0) {
                return BuiltIndexData(
                    maxEndMs = maxEnd,
                    bucketCount = 0,
                    bucketOffsets = IntArray(1),
                    bucketEventIds = IntArray(0),
                    bucketBytes = LongArray(0),
                    longSpanIds = IntArray(0),
                    longSpanStartMs = IntArray(0),
                    longSpanEndMs = IntArray(0),
                    longSpanBytes = IntArray(0),
                )
            }
            val totalBuckets = ((maxEnd - 1) / BUCKET_MS) + 1
            val hasByteLengths = byteLengths != null
            val bucketMetaBytes = (if (hasByteLengths) ASS_BUCKET_META_BYTES else TEXT_BUCKET_META_BYTES) * totalBuckets.toLong()
            if (baseTableBytes + bucketMetaBytes > peakBudgetBytes) {
                throw SubtitleTooLarge()
            }
            val bucketCounts = IntArray(totalBuckets)
            val bucketBytes = if (hasByteLengths) LongArray(totalBuckets) else LongArray(0)
            val longCount = countBucketEntriesAndLongSpans(startMsArray, endMsArray, eventCount, byteLengths, bucketCounts, bucketBytes)
            val offsets = buildPrefixOffsets(bucketCounts)
            val totalBucketEntries = offsets[totalBuckets]
            val longSpanBytesEst = (if (hasByteLengths) ASS_LONG_SPAN_RECORD_BYTES else TEXT_LONG_SPAN_RECORD_BYTES) * longCount.toLong()
            val estimatedPeak = baseTableBytes + INT_BYTES * totalBucketEntries.toLong() + longSpanBytesEst + bucketMetaBytes
            if (estimatedPeak > peakBudgetBytes) {
                throw SubtitleTooLarge()
            }
            val flatIds = IntArray(totalBucketEntries)
            val lIds = IntArray(longCount)
            val lStarts = IntArray(longCount)
            val lEnds = IntArray(longCount)
            val lBytes = if (hasByteLengths) IntArray(longCount) else IntArray(0)
            populateBucketsAndLongSpans(
                startMsArray = startMsArray,
                endMsArray = endMsArray,
                eventCount = eventCount,
                byteLengths = byteLengths,
                cursors = offsets.copyOf(totalBuckets),
                flatIds = flatIds,
                lIds = lIds,
                lStarts = lStarts,
                lEnds = lEnds,
                lBytes = lBytes,
            )
            sortLongSpansByStartMs(lIds, lStarts, lEnds, lBytes)
            return BuiltIndexData(
                maxEndMs = maxEnd,
                bucketCount = totalBuckets,
                bucketOffsets = offsets,
                bucketEventIds = flatIds,
                bucketBytes = bucketBytes,
                longSpanIds = lIds,
                longSpanStartMs = lStarts,
                longSpanEndMs = lEnds,
                longSpanBytes = lBytes,
            )
        }

        private fun computeMaxEndMs(
            startMsArray: IntArray,
            endMsArray: IntArray,
            eventCount: Int,
        ): Int {
            var maxEnd = 0
            for (i in 0..<eventCount) {
                val end = endMsArray[i]
                if (end > startMsArray[i] && end > maxEnd) {
                    maxEnd = end
                }
            }
            return maxEnd
        }

        @Suppress("LongParameterList") // 单遍零装箱统计各桶条数、字节总量与长跨度事件数量。
        private fun countBucketEntriesAndLongSpans(
            startMsArray: IntArray,
            endMsArray: IntArray,
            eventCount: Int,
            byteLengths: IntArray?,
            bucketCounts: IntArray,
            bucketBytes: LongArray,
        ): Int {
            var longCount = 0
            for (i in 0..<eventCount) {
                val s = startMsArray[i].coerceAtLeast(0)
                val e = endMsArray[i]
                if (e <= s) continue
                val firstB = s / BUCKET_MS
                val lastB = (e - 1) / BUCKET_MS
                if (lastB - firstB + 1 <= MAX_DIRECT_BUCKET_SPAN) {
                    val eventBytes = if (byteLengths != null) byteLengths[i].toLong().coerceAtLeast(0L) else 0L
                    for (b in firstB..lastB) {
                        bucketCounts[b]++
                        if (bucketBytes.isNotEmpty()) bucketBytes[b] += eventBytes
                    }
                } else {
                    longCount++
                }
            }
            return longCount
        }

        private fun buildPrefixOffsets(bucketCounts: IntArray): IntArray {
            val offsets = IntArray(bucketCounts.size + 1)
            for (b in bucketCounts.indices) {
                offsets[b + 1] = offsets[b] + bucketCounts[b]
            }
            return offsets
        }

        @Suppress("LongParameterList") // 单遍零装箱填充 CSR 时间桶与长跨度平行数组。
        private fun populateBucketsAndLongSpans(
            startMsArray: IntArray,
            endMsArray: IntArray,
            eventCount: Int,
            byteLengths: IntArray?,
            cursors: IntArray,
            flatIds: IntArray,
            lIds: IntArray,
            lStarts: IntArray,
            lEnds: IntArray,
            lBytes: IntArray,
        ) {
            var lIdx = 0
            for (i in 0..<eventCount) {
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
                    if (lBytes.isNotEmpty() && byteLengths != null) {
                        lBytes[lIdx] = byteLengths[i].coerceAtLeast(0)
                    }
                    lIdx++
                }
            }
        }

        private fun sortLongSpansByStartMs(
            ids: IntArray,
            starts: IntArray,
            ends: IntArray,
            bytes: IntArray,
        ) {
            val n = ids.size
            if (n <= 1) return
            for (i in (n / 2) - 1 downTo 0) {
                siftDown(ids, starts, ends, bytes, i, n)
            }
            for (end in n - 1 downTo 1) {
                swapLongSpan(ids, starts, ends, bytes, 0, end)
                siftDown(ids, starts, ends, bytes, 0, end)
            }
        }

        private fun siftDown(
            ids: IntArray,
            starts: IntArray,
            ends: IntArray,
            bytes: IntArray,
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
                swapLongSpan(ids, starts, ends, bytes, root, largest)
                root = largest
            }
        }

        private fun isLongSpanGreater(
            starts: IntArray,
            ids: IntArray,
            a: Int,
            b: Int,
        ): Boolean = starts[a] > starts[b] || (starts[a] == starts[b] && ids[a] > ids[b])

        private fun swapLongSpan(
            ids: IntArray,
            starts: IntArray,
            ends: IntArray,
            bytes: IntArray,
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
            if (bytes.isNotEmpty()) {
                val tmpB = bytes[a]
                bytes[a] = bytes[b]
                bytes[b] = tmpB
            }
        }
    }
}
