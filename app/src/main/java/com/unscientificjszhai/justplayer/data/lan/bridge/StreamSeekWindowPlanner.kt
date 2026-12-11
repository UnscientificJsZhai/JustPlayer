package com.unscientificjszhai.justplayer.data.lan.bridge

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * 抽象容器的时间到字节偏移映射能力，供双侧缓存窗口规划器在不直接依赖 Media3 的情况下计算字节区间。
 */
interface SeekPositionMapper {
    /** 当前容器索引是否支持按时间随机定位。 */
    val isSeekable: Boolean

    /** 媒体总时长，单位微秒；未知时小于等于零。 */
    val durationUs: Long

    /**
     * 查询指定播放时间对应的容器字节偏移。
     *
     * @param timeUs 目标播放时间，单位微秒。
     * @return 对应关键帧或样本在文件中的绝对字节偏移，无效时可返回负数。
     */
    fun bytePositionAt(timeUs: Long): Long
}

/**
 * 描述以当前播放锚点为中心的双侧缓存块号区间。
 *
 * @property anchorBlock 当前权威播放锚点所在块号。
 * @property backwardStartBlock 后向保留窗口的起始块号（含），绝不大于 [anchorBlock]。
 * @property forwardEndBlock 前向预读窗口的结束块号（含），绝不小于 [anchorBlock]。
 * @property usedSeekIndex 本次规划是否基于通过可靠性校验的容器原生定位索引。
 */
data class BlockWindow(
    val anchorBlock: Int,
    val backwardStartBlock: Int,
    val forwardEndBlock: Int,
    val usedSeekIndex: Boolean,
) {
    /** 当前双侧窗口覆盖的总块数（包含锚点块自身）。 */
    val totalBlocks: Int
        get() = forwardEndBlock - backwardStartBlock + 1

    /** 锚点之前（不含锚点）受保护的历史块数。 */
    val backwardBlocks: Int
        get() = anchorBlock - backwardStartBlock

    /** 锚点之后（不含锚点）计划预读的前向块数。 */
    val forwardBlocks: Int
        get() = forwardEndBlock - anchorBlock
}

/**
 * 依据容器原生定位索引或动态码率估算，规划以当前播放位置为中心的双侧缓存块窗口。
 *
 * 当文件码率过高或磁盘可用预算受限时，按前向优先原则动态收缩双侧窗口，
 * 确保 `backwardBlocks + forwardBlocks + 1 <= totalCapacityBlocks`，防止前向预读与历史保护互相淘汰。
 * 全链路使用 64 位 [Long] 处理字节偏移，支持超过 2 GiB 的大文件。
 *
 * @param totalLengthBytes 媒体文件总长度，单位字节，必须大于零。
 * @param totalCapacityBlocks 缓存总可用块数（一级内存块数 + 二级磁盘槽位数），必须至少为 1。
 * @param blockBytes 单个缓存块字节数，默认与 [SegmentedRemoteStreamCache.BLOCK_BYTES] 一致。
 * @param backwardTargetMs 后向保留目标时长，单位毫秒，默认 5 分钟。
 * @param forwardTargetMs 前向预读目标时长，单位毫秒，默认 5 分钟。
 * @param minForwardBudgetShare 预算受限时前向预读窗口保底占比，默认 `0.5`（50%）。
 */
class StreamSeekWindowPlanner(
    val totalLengthBytes: Long,
    totalCapacityBlocks: Int,
    val blockBytes: Int = SegmentedRemoteStreamCache.BLOCK_BYTES,
    private val backwardTargetMs: Long = DEFAULT_WINDOW_TARGET_MS,
    private val forwardTargetMs: Long = DEFAULT_WINDOW_TARGET_MS,
    private val minForwardBudgetShare: Double = DEFAULT_MIN_FORWARD_SHARE,
) {
    init {
        require(totalLengthBytes > 0L) { "媒体文件总长度必须大于零：$totalLengthBytes" }
        require(blockBytes > 0) { "缓存块大小必须大于零：$blockBytes" }
        require(totalCapacityBlocks >= 1) { "缓存总容量块数必须至少为 1：$totalCapacityBlocks" }
        require(backwardTargetMs >= 0L && forwardTargetMs >= 0L) { "双侧目标时长不能为负" }
        require(minForwardBudgetShare in 0.0..1.0) { "前向保底占比必须在 0..1 之间：$minForwardBudgetShare" }
    }

    /** 文件按 [blockBytes] 向上取整后的总块数。 */
    val totalBlocks: Int = ((totalLengthBytes + blockBytes.toLong() - 1L) / blockBytes.toLong()).toInt()

    /** 生效的总容量块数，不超过文件总块数。 */
    val effectiveCapacityBlocks: Int = min(totalCapacityBlocks, totalBlocks)

    private val lock = Any()
    private var reliableMapper: SeekPositionMapper? = null
    private var knownDurationMs: Long = 0L
    private var lastObservedPositionMs: Long = -1L
    private var lastObservedByteOffset: Long = -1L
    private var localBytesPerMs: Double? = null

    /** 当前是否已绑定通过单调性与有效性校验的容器定位索引。 */
    val hasReliableSeekIndex: Boolean
        get() = synchronized(lock) { reliableMapper != null }

    /**
     * 更新容器原生定位索引；仅在通过单调性与非零偏移校验后启用，否则保留回退估算模式。
     *
     * @param mapper 容器提取器上报的时间到字节映射；传入空值时清除既有索引。
     * @return 索引校验通过并成功启用时返回 `true`。
     */
    fun updateSeekIndex(mapper: SeekPositionMapper?): Boolean {
        synchronized(lock) {
            if (mapper == null) {
                reliableMapper = null
                return false
            }
            if (mapper.durationUs > 0L) {
                knownDurationMs = mapper.durationUs / MICROS_PER_MILLISECOND
            }
            val valid = isReliableMapper(mapper)
            reliableMapper = if (valid) mapper else null
            return valid
        }
    }

    /**
     * 在缺失原生索引时补充媒体总时长，用于计算全局平均码率。
     *
     * @param durationMs 媒体总时长，单位毫秒。
     */
    fun updateDurationMs(durationMs: Long) {
        if (durationMs <= 0L) return
        synchronized(lock) {
            knownDurationMs = durationMs
        }
    }

    /**
     * 记录顺序播放期间观测到的播放时间与主读取字节位置，用于无索引流估算局部码率。
     *
     * 调用方可以高频上报；距上一个采样基准不足最小间隔时只忽略本次观测、保留基准，
     * 时间或字节回退、间隔过长时以本次观测重新建立基准。
     *
     * @param positionMs 当前播放时间，单位毫秒。
     * @param byteOffset 当前主读取流的绝对字节偏移。
     */
    fun recordObservedRead(
        positionMs: Long,
        byteOffset: Long,
    ) {
        if (positionMs < 0L || byteOffset !in 0L..totalLengthBytes) return
        synchronized(lock) {
            val prevPos = lastObservedPositionMs
            val prevByte = lastObservedByteOffset
            val deltaMs = positionMs - prevPos
            if (prevPos >= 0L && prevByte >= 0L && deltaMs in 0L until MIN_SAMPLE_DELTA_MS) return
            lastObservedPositionMs = positionMs
            lastObservedByteOffset = byteOffset
            if (prevPos < 0L || prevByte < 0L) return
            val deltaBytes = byteOffset - prevByte
            if (deltaMs in MIN_SAMPLE_DELTA_MS..MAX_SAMPLE_DELTA_MS && deltaBytes > 0L) {
                val sampleRate = deltaBytes.toDouble() / deltaMs.toDouble()
                val previous = localBytesPerMs
                localBytesPerMs =
                    if (previous == null) {
                        sampleRate
                    } else {
                        previous * (1.0 - LOCAL_BITRATE_EMA_ALPHA) + sampleRate * LOCAL_BITRATE_EMA_ALPHA
                    }
            }
        }
    }

    /** 定位或横滑后丢弃码率采样基准，避免把跳转前后的位置差当作顺序播放的码率。 */
    fun resetObservation() {
        synchronized(lock) {
            lastObservedPositionMs = -1L
            lastObservedByteOffset = -1L
        }
    }

    /**
     * 计算指定播放时间对应的双侧缓存块区间。
     *
     * @param positionMs 当前权威播放时间（或横滑预览目标时间），单位毫秒。
     * @param fallbackCursorByte 无可靠索引时当前主顺序流的绝对字节偏移；未知时传 `-1L`。
     * @return 经过预算校验与动态收缩后的双侧缓存块区间。
     */
    fun planWindow(
        positionMs: Long,
        fallbackCursorByte: Long = -1L,
    ): BlockWindow {
        val mapperSnapshot: SeekPositionMapper?
        val durationSnapshot: Long
        val localRateSnapshot: Double?
        synchronized(lock) {
            mapperSnapshot = reliableMapper
            durationSnapshot = knownDurationMs
            localRateSnapshot = localBytesPerMs
        }
        return if (mapperSnapshot != null) {
            planWithSeekIndex(mapperSnapshot, positionMs)
        } else {
            planWithBitrateEstimate(positionMs, fallbackCursorByte, durationSnapshot, localRateSnapshot)
        }
    }

    /**
     * 仅将给定播放时间映射为权威锚点块号。
     *
     * @param positionMs 目标播放时间，单位毫秒。
     * @param fallbackCursorByte 无可靠索引时可用的字节游标；未知时传 `-1L`。
     * @return 锚点所在块号，范围为 `0 until totalBlocks`。
     */
    fun resolveAnchorBlock(
        positionMs: Long,
        fallbackCursorByte: Long = -1L,
    ): Int = planWindow(positionMs, fallbackCursorByte).anchorBlock

    /**
     * 将目标播放时间映射为对应的缓存块号，供进度条查询各时间点是否已驻留本地缓存。
     *
     * 优先使用通过校验的容器原生定位索引；缺失可靠索引但总时长已知时按总长度线性估算。
     *
     * @param positionMs 目标播放时间，单位毫秒。
     * @param fallbackDurationMs 外部提供的媒体总时长（毫秒），用于索引未上报时长时的线性估算。
     * @return 对应缓存块号；时长未知且无索引时返回 `null`。
     */
    fun estimateBlockAtTimeMs(
        positionMs: Long,
        fallbackDurationMs: Long = 0L,
    ): Int? {
        val mapperSnapshot: SeekPositionMapper?
        val durationSnapshot: Long
        synchronized(lock) {
            mapperSnapshot = reliableMapper
            durationSnapshot = if (knownDurationMs > 0L) knownDurationMs else fallbackDurationMs
        }
        val lastByte = totalLengthBytes - 1L
        if (mapperSnapshot != null) {
            val durationMs = (mapperSnapshot.durationUs / MICROS_PER_MILLISECOND).coerceAtLeast(1L)
            val clampedMs = positionMs.coerceIn(0L, durationMs)
            val offset = mapperSnapshot.bytePositionAt(clampedMs * MICROS_PER_MILLISECOND).coerceIn(0L, lastByte)
            return byteToBlock(offset)
        }
        if (durationSnapshot <= 0L) return null
        val clampedMs = positionMs.coerceIn(0L, durationSnapshot)
        val estimatedByte =
            ((totalLengthBytes.toDouble() * clampedMs.toDouble()) / durationSnapshot.toDouble())
                .toLong()
                .coerceIn(0L, lastByte)
        return byteToBlock(estimatedByte)
    }

    private fun planWithSeekIndex(
        mapper: SeekPositionMapper,
        positionMs: Long,
    ): BlockWindow {
        val durationUs = mapper.durationUs
        val durationMs = (durationUs / MICROS_PER_MILLISECOND).coerceAtLeast(1L)
        val clampedPosMs = positionMs.coerceIn(0L, durationMs)
        val lastByte = totalLengthBytes - 1L

        val anchorByte = mapper.bytePositionAt(clampedPosMs * MICROS_PER_MILLISECOND).coerceIn(0L, lastByte)
        val rawBackMs = (clampedPosMs - backwardTargetMs).coerceAtLeast(0L)
        val rawFwdMs = (clampedPosMs + forwardTargetMs).coerceAtMost(durationMs)

        val rawBackByte =
            if (rawBackMs == 0L) {
                0L
            } else {
                mapper.bytePositionAt(rawBackMs * MICROS_PER_MILLISECOND).coerceIn(0L, anchorByte)
            }
        val rawFwdByte =
            if (rawFwdMs >= durationMs) {
                lastByte
            } else {
                mapper.bytePositionAt(rawFwdMs * MICROS_PER_MILLISECOND).coerceIn(anchorByte, lastByte)
            }

        val anchorBlock = byteToBlock(anchorByte)
        val rawBackBlock = byteToBlock(rawBackByte)
        val rawFwdBlock = byteToBlock(rawFwdByte)
        return shrinkToBudget(
            anchorBlock = anchorBlock,
            rawBackwardStart = rawBackBlock,
            rawForwardEnd = rawFwdBlock,
            usedSeekIndex = true,
        )
    }

    private fun planWithBitrateEstimate(
        positionMs: Long,
        fallbackCursorByte: Long,
        durationMs: Long,
        localRate: Double?,
    ): BlockWindow {
        val lastByte = totalLengthBytes - 1L
        val clampedPosMs = if (durationMs > 0L) positionMs.coerceIn(0L, durationMs) else positionMs.coerceAtLeast(0L)
        val anchorByte =
            when {
                fallbackCursorByte >= 0L -> fallbackCursorByte.coerceIn(0L, lastByte)
                durationMs > 0L ->
                    ((totalLengthBytes.toDouble() * clampedPosMs.toDouble()) / durationMs.toDouble())
                        .toLong()
                        .coerceIn(0L, lastByte)
                else -> 0L
            }
        val bytesPerMs = resolveEstimatedBytesPerMs(durationMs, localRate)
        val backwardSpanBytes = (backwardTargetMs.toDouble() * bytesPerMs).toLong().coerceAtLeast(0L)
        val forwardSpanBytes = (forwardTargetMs.toDouble() * bytesPerMs).toLong().coerceAtLeast(0L)

        val rawBackByte = (anchorByte - backwardSpanBytes).coerceAtLeast(0L)
        val rawFwdByte = (anchorByte + forwardSpanBytes).coerceAtMost(lastByte)

        return shrinkToBudget(
            anchorBlock = byteToBlock(anchorByte),
            rawBackwardStart = byteToBlock(rawBackByte),
            rawForwardEnd = byteToBlock(rawFwdByte),
            usedSeekIndex = false,
        )
    }

    private fun resolveEstimatedBytesPerMs(
        durationMs: Long,
        localRate: Double?,
    ): Double {
        val avgRate =
            if (durationMs > 0L) {
                (totalLengthBytes.toDouble() / durationMs.toDouble()).coerceAtLeast(MIN_ESTIMATED_BYTES_PER_MS)
            } else {
                null
            }
        return when {
            avgRate != null && localRate != null -> {
                val clampedLocal = localRate.coerceIn(avgRate * LOCAL_RATE_MIN_FACTOR, avgRate * LOCAL_RATE_MAX_FACTOR)
                avgRate * GLOBAL_RATE_BLEND_WEIGHT + clampedLocal * LOCAL_RATE_BLEND_WEIGHT
            }
            avgRate != null -> avgRate
            localRate != null -> localRate.coerceAtLeast(MIN_ESTIMATED_BYTES_PER_MS)
            else -> DEFAULT_FALLBACK_BYTES_PER_MS
        }
    }

    private fun shrinkToBudget(
        anchorBlock: Int,
        rawBackwardStart: Int,
        rawForwardEnd: Int,
        usedSeekIndex: Boolean,
    ): BlockWindow {
        val safeBack = rawBackwardStart.coerceIn(0, anchorBlock)
        val safeFwd = rawForwardEnd.coerceIn(anchorBlock, totalBlocks - 1)
        val desiredBack = anchorBlock - safeBack
        val desiredFwd = safeFwd - anchorBlock
        val extraBudget = (effectiveCapacityBlocks - 1).coerceAtLeast(0)

        if (desiredBack + desiredFwd <= extraBudget) {
            return BlockWindow(
                anchorBlock = anchorBlock,
                backwardStartBlock = safeBack,
                forwardEndBlock = safeFwd,
                usedSeekIndex = usedSeekIndex,
            )
        }

        // 预算不足时优先保障当前播放与前方近处窗口：前向至少获得保底比例，剩余空间再分配给后向。
        val guaranteedForward = min(desiredFwd, ceil(extraBudget * minForwardBudgetShare).toInt())
        val remainingAfterGuaranteedFwd = extraBudget - guaranteedForward
        val allocatedBack = min(desiredBack, remainingAfterGuaranteedFwd)
        val leftoverForFwd = extraBudget - allocatedBack
        val allocatedFwd = min(desiredFwd, max(guaranteedForward, leftoverForFwd))

        return BlockWindow(
            anchorBlock = anchorBlock,
            backwardStartBlock = (anchorBlock - allocatedBack).coerceAtLeast(0),
            forwardEndBlock = (anchorBlock + allocatedFwd).coerceAtMost(totalBlocks - 1),
            usedSeekIndex = usedSeekIndex,
        )
    }

    private fun isReliableMapper(mapper: SeekPositionMapper): Boolean {
        if (!mapper.isSeekable || mapper.durationUs <= 0L) return false
        val durationUs = mapper.durationUs
        var previousOffset = -1L
        var minOffset = Long.MAX_VALUE
        var maxOffset = Long.MIN_VALUE
        var strictIncreases = 0

        for (step in 0..INDEX_PROBE_SEGMENTS) {
            val sampleTimeUs =
                if (step == INDEX_PROBE_SEGMENTS) {
                    durationUs
                } else {
                    ((durationUs.toDouble() * step.toDouble()) / INDEX_PROBE_SEGMENTS.toDouble()).toLong()
                }
            val offset = mapper.bytePositionAt(sampleTimeUs)
            if (offset < 0L || offset > totalLengthBytes) return false
            if (previousOffset >= 0L) {
                if (offset < previousOffset) return false
                if (offset > previousOffset) strictIncreases++
            }
            previousOffset = offset
            if (offset < minOffset) minOffset = offset
            if (offset > maxOffset) maxOffset = offset
        }
        return maxOffset > 0L && maxOffset > minOffset && strictIncreases >= 1
    }

    private fun byteToBlock(byteOffset: Long): Int =
        (byteOffset.coerceIn(0L, totalLengthBytes - 1L) / blockBytes.toLong())
            .toInt()
            .coerceIn(0, totalBlocks - 1)

    /** 定义默认双侧窗口时长、索引校验采样段数与无索引码率估算参数。 */
    companion object {
        /** 默认单侧窗口目标时长：5 分钟。 */
        const val DEFAULT_WINDOW_TARGET_MS = 5L * 60L * 1000L

        /** 默认预算受限时前向预读的保底容量占比。 */
        const val DEFAULT_MIN_FORWARD_SHARE = 0.5

        private const val MICROS_PER_MILLISECOND = 1_000L
        private const val INDEX_PROBE_SEGMENTS = 4
        private const val MIN_SAMPLE_DELTA_MS = 500L
        private const val MAX_SAMPLE_DELTA_MS = 15_000L
        private const val LOCAL_BITRATE_EMA_ALPHA = 0.35
        private const val GLOBAL_RATE_BLEND_WEIGHT = 0.6
        private const val LOCAL_RATE_BLEND_WEIGHT = 0.4
        private const val LOCAL_RATE_MIN_FACTOR = 0.25
        private const val LOCAL_RATE_MAX_FACTOR = 4.0
        private const val MIN_ESTIMATED_BYTES_PER_MS = 16.0
        private const val DEFAULT_FALLBACK_BYTES_PER_MS = 1_536.0
    }
}
