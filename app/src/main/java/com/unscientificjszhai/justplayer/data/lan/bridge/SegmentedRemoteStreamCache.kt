package com.unscientificjszhai.justplayer.data.lan.bridge

import com.unscientificjszhai.justplayer.domain.model.AuthenticationRequired
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.min

private const val STOP_JOIN_TIMEOUT_MS = 250L
private const val TAIL_PROBE_HEADROOM_BLOCKS = 4
private const val SEEK_CURSOR_GRACE_NS = 2_000_000_000L
private const val CACHED_RANGE_DETAIL_HORIZON_MS = 10L * 60L * 1000L
private const val CACHED_RANGE_DETAIL_STEP_MS = 1_000L

/**
 * 在独立守护线程上关闭被打断的远端输入流。
 *
 * SMB 流的 `close()` 要等待正在进行的网络读取释放句柄锁，FTP 流的 `close()` 还会读取控制连接响应，
 * 均不能在主线程或前台加载线程上同步执行。
 */
private val streamCloser: Executor =
    Executors.newCachedThreadPool { task ->
        Thread(task, "JustPlayer-StreamCloser").apply { isDaemon = true }
    }

/**
 * 异步关闭输入流，调用方立即返回。
 *
 * @param stream 待关闭的输入流，为空时不做任何事。
 */
private fun closeStreamAsync(stream: InputStream?) {
    if (stream == null) return
    streamCloser.execute { runCatching { stream.close() } }
}

/**
 * 记录分块缓存的前台读取命中分类统计与匿名临时磁盘高水位。
 *
 * 仅当一次读取操作的全部所需块均来自 [ramHits] 或 [diskHits] 时，才视为本地缓存命中；
 * 等待后台预读或并发拉取返回结果的 [inFlightWaits] 与新建回源 [remoteMisses] 均单列统计。
 *
 * @property ramHits 前台读取直接命中内存（含首尾常驻区、热内存与待落盘暂存区）的块次数。
 * @property diskHits 前台读取命中二级匿名磁盘槽位的块次数。
 * @property inFlightWaits 前台读取等待在途请求返回的块次数，不计入本地命中。
 * @property remoteMisses 前台读取触发新建远端回源拉取的块次数。
 * @property peakUsedDiskSlots 二级匿名磁盘槽位池曾达到的最大已用槽位数。
 * @property peakLogicalDiskBytes 按槽位高水位折算的逻辑磁盘占用峰值，单位字节。
 * @property actualDiskAllocatedBytes 通过 `fstat` 采样的匿名文件真实磁盘块占用峰值，单位字节。
 * @property activeDiskSlots 当前已占用的磁盘槽位数。
 * @property cachedRamBlocks 当前常驻与热内存中的块数。
 */
data class CacheStats(
    val ramHits: Long,
    val diskHits: Long,
    val inFlightWaits: Long,
    val remoteMisses: Long,
    val peakUsedDiskSlots: Int,
    val peakLogicalDiskBytes: Long,
    val actualDiskAllocatedBytes: Long,
    val activeDiskSlots: Int,
    val cachedRamBlocks: Int,
)

/**
 * 为支持精确随机定位的远端媒体流提供双层分块缓存、后台异步落盘与可中断流式前向预读。
 *
 * 缓存由三部分构成：
 * 1. 首尾索引常驻内存区（Pinned RAM）：保留文件头部、尾部及起播探测阶段访问的大体积容器索引（上限 16 MiB）；
 * 2. 一级热内存 LRU 缓存：前台读取直接命中内存，淘汰脏块仅异步入队 [AnonymousDiskBlockStore] 写盘，确保前台读取纯读无写；
 * 3. 二级匿名磁盘槽位池（上限 2 GiB / 8192 槽）：按「双侧窗口外 → 后向最远端 → 前向最远端」顺序 `O(log N)` 原位复用。
 *
 * @param upstream 底层支持精确随机读取且已知长度的远端媒体流。
 * @param cacheDirectory 存放二级匿名临时缓存文件的目录；为空或磁盘预算不足时自动退化为纯内存缓存。
 * @param maxMemoryBytes 一级热内存缓存上限，单位为字节。
 * @param maxDiskBytes 二级匿名磁盘槽位池上限，单位为字节，默认 2 GiB。
 * @param prefetchAheadBytes 未绑定容器时间索引时的默认超前预读窗口，单位为字节。
 * @param deferInitialZeroPrefetch 为真时在续播打开阶段暂不对文件起始位置触发全速顺序预读，待定位或顺序推进后再启动。
 * @param nanoTime 提供单调纳秒时间戳的时钟源，默认使用系统单调时钟。
 */
@Suppress("LargeClass", "TooManyFunctions") // 已拆分磁盘槽位池与窗口规划器，此处集中协调单锁内存状态机、单飞合并与流式预读。
class SegmentedRemoteStreamCache(
    private val upstream: RandomAccessRemoteStream,
    cacheDirectory: File? = null,
    maxMemoryBytes: Long = DEFAULT_MEMORY_CACHE_BYTES,
    maxDiskBytes: Long = DEFAULT_DISK_CACHE_BYTES,
    prefetchAheadBytes: Long = DEFAULT_PREFETCH_AHEAD_BYTES,
    private val deferInitialZeroPrefetch: Boolean = false,
    private val nanoTime: () -> Long = System::nanoTime,
) : RandomAccessRemoteStream {
    /**
     * 描述单次可中断流式预读的起点与代次号。
     *
     * @property startBlock 连续缺失区间的起始块号。
     * @property generation 启动本次流式预读时的锚点代次号，用于检测远跳并立即中断。
     */
    private data class PrefetchStart(
        val startBlock: Int,
        val generation: Long,
    )

    /**
     * 描述进度条已缓存区间采样中的一段时间范围。
     *
     * @property startMs 采样段起点，单位毫秒。
     * @property endMs 采样段终点，单位毫秒。
     * @property buckets 将该段均分后的采样桶数，至少为 1。
     */
    private data class SampleSegment(
        val startMs: Long,
        val endMs: Long,
        val buckets: Int,
    )

    init {
        require(upstream.isExactSeekSupported && upstream.totalLengthBytes > 0L) {
            "分块缓存仅支持可精确定位且长度已知的远端流"
        }
    }

    override val totalLengthBytes: Long = upstream.totalLengthBytes
    override val isExactSeekSupported: Boolean = true

    private val totalBlocks: Int = ((totalLengthBytes + BLOCK_BYTES.toLong() - 1L) / BLOCK_BYTES.toLong()).toInt()
    private val maxMemoryBlocks: Int = (maxMemoryBytes / BLOCK_BYTES).toInt().coerceAtLeast(MIN_MEMORY_BLOCKS)
    private val maxDiskSlots: Int =
        if (cacheDirectory != null && maxDiskBytes >= BLOCK_BYTES) {
            minOf((maxDiskBytes / BLOCK_BYTES).toInt(), totalBlocks)
        } else {
            0
        }
    private val totalCapacityBlocks: Int = maxMemoryBlocks + maxDiskSlots
    private val fallbackPrefetchBlocks: Int =
        if (prefetchAheadBytes <= 0L) {
            0
        } else {
            val desired = (prefetchAheadBytes / BLOCK_BYTES).toInt().coerceAtLeast(1)
            val safeCap = ((totalCapacityBlocks.toLong() * 3L) / 4L).toInt().coerceAtLeast(1)
            minOf(desired, safeCap, totalBlocks)
        }
    private val prefetchCapable: Boolean = prefetchAheadBytes > 0L
    private val windowPlanner =
        StreamSeekWindowPlanner(
            totalLengthBytes = totalLengthBytes,
            totalCapacityBlocks = totalCapacityBlocks,
            blockBytes = BLOCK_BYTES,
        )

    private val stateLock = ReentrantLock()
    private val prefetchCondition = stateLock.newCondition()
    private val foregroundSemaphore = Semaphore(MAX_CONCURRENT_FOREGROUND_FETCHES)
    private val diskStore =
        AnonymousDiskBlockStore(
            stateLock = stateLock,
            cacheDirectory = cacheDirectory,
            blockBytes = BLOCK_BYTES,
            maxDiskSlots = maxDiskSlots,
        )

    private val pinnedBlocks = HashMap<Int, ByteArray>()
    private val dynamicPinnedBlockIndices = HashSet<Int>()
    private val ramBlocks = LinkedHashMap<Int, ByteArray>(maxMemoryBlocks + 16, 0.75f, true)
    private val inFlight = HashMap<Int, CompletableFuture<ByteArray>>()

    private var anchorBlock: Int = 0
    private var windowBackwardStart: Int = 0
    private var windowForwardEnd: Int = (fallbackPrefetchBlocks - 1).coerceIn(0, totalBlocks - 1)
    private var authorityAnchorActive: Boolean = false
    private var prefetchEnabled: Boolean = false
    private var prefetchGeneration: Long = 0L
    private var activeForegroundMisses: Int = 0
    private var prefetchBackoffUntilNs: Long = 0L

    private var ramHitCount: Long = 0L
    private var diskHitCount: Long = 0L
    private var inFlightWaitCount: Long = 0L
    private var remoteMissCount: Long = 0L

    @Volatile
    private var activePrefetchStream: InputStream? = null

    /** 主播放器数据源最近一次上报的读取偏移，未上报时为 `-1`。 */
    @Volatile
    private var primaryReadOffset: Long = -1L

    /** 显式定位或横滑后、主播放器重新打开数据源前，旧读取游标是否失效。 */
    @Volatile
    private var seekCursorStale: Boolean = false

    /** 最近一次显式定位或横滑的时刻（`System.nanoTime`），失效状态最多持续 [SEEK_CURSOR_GRACE_NS]。 */
    @Volatile
    private var seekCursorStaleAtNs: Long = 0L

    @Volatile
    private var stopped: Boolean = false

    @Volatile
    private var closed: Boolean = false

    private val prefetchThread: Thread? =
        if (prefetchCapable) {
            Thread(::prefetchLoop, "JustPlayer-StreamPrefetch").apply {
                isDaemon = true
                start()
            }
        } else {
            null
        }

    /**
     * 绑定容器原生定位索引；通过可靠性校验后用于精确映射前后各 5 分钟字节窗口。
     *
     * @param mapper 容器提取器上报的时间到字节偏移映射；传空时回退至动态码率估算。
     * @return 索引校验通过并启用时返回 `true`。
     */
    fun updateSeekIndex(mapper: SeekPositionMapper?): Boolean {
        val accepted = windowPlanner.updateSeekIndex(mapper)
        stateLock.withLock {
            if (!stopped && !closed && authorityAnchorActive) {
                prefetchCondition.signalAll()
            }
        }
        return accepted
    }

    /**
     * 补充媒体总时长，供无可靠容器索引的流计算全局平均码率。
     *
     * @param durationMs 媒体总时长，单位毫秒。
     */
    fun updateDurationMs(durationMs: Long) {
        windowPlanner.updateDurationMs(durationMs)
    }

    /**
     * 记录主播放器数据源的读取位置，供缺少可靠容器索引时确定缓存锚点和估算局部码率。
     *
     * 只应由主播放器的数据源调用；逐帧探针、字体提取等旁路读取不得上报，以免锚点被拉到无关位置。
     * 从远处跳到文件尾部常驻区的读取视为容器索引探测，不更新游标。
     *
     * @param byteOffset 当前读取位置相对文件起点的字节偏移。
     * @param opened 是否为数据源刚刚在该偏移重新打开，重新打开时结束定位后的游标失效期。
     */
    fun reportPrimaryRead(
        byteOffset: Long,
        opened: Boolean,
    ) {
        if (byteOffset !in 0L..totalLengthBytes) return
        val block = (byteOffset / BLOCK_BYTES.toLong()).toInt().coerceAtMost(totalBlocks - 1)
        val previous = primaryReadOffset
        val previousBlock = if (previous >= 0L) (previous / BLOCK_BYTES.toLong()).toInt() else -1
        val tailProbe =
            totalBlocks > PINNED_HEAD_BLOCKS + PINNED_TAIL_BLOCKS &&
                isPinnedTail(block) &&
                previousBlock < totalBlocks - PINNED_TAIL_BLOCKS - TAIL_PROBE_HEADROOM_BLOCKS
        if (tailProbe) return
        primaryReadOffset = byteOffset
        if (opened) seekCursorStale = false
    }

    /**
     * 由播放引擎根据当前权威播放时间（或横滑预览目标时间）更新主锚点与双侧缓存窗口。
     *
     * 启用权威锚点后，后台预读只从新锚点向前推进，绝不回补新位置之前的未读历史；
     * 若新锚点相对旧位置发生远跳，立即中断当前在途预读流并转向新目标。
     * 显式定位与横滑会让旧读取游标暂时失效，此时缺少可靠索引的流按时间估算锚点。
     *
     * @param positionMs 当前播放或拖动预览的目标时间，单位毫秒。
     * @param isScrubbing 是否处于手指横滑预览态。
     * @param isSeekTarget 是否为用户显式定位的目标时间，而非顺序播放中的周期性进度。
     */
    fun updatePlaybackPosition(
        positionMs: Long,
        isScrubbing: Boolean = false,
        isSeekTarget: Boolean = false,
    ) {
        if (stopped || closed) return
        val now = nanoTime()
        val explicitTarget = isScrubbing || isSeekTarget
        if (explicitTarget) {
            seekCursorStaleAtNs = now
            seekCursorStale = true
            windowPlanner.resetObservation()
        }
        val cursorStale = seekCursorStale && now - seekCursorStaleAtNs < SEEK_CURSOR_GRACE_NS
        val cursorSnapshot = if (cursorStale) -1L else primaryReadOffset
        if (!explicitTarget && cursorSnapshot >= 0L) {
            windowPlanner.recordObservedRead(positionMs, cursorSnapshot)
        }
        val planned = windowPlanner.planWindow(positionMs, fallbackCursorByte = cursorSnapshot)
        var streamToInterrupt: InputStream? = null
        stateLock.withLock {
            if (stopped || closed) return
            val previousAnchor = anchorBlock
            val previousForwardEnd = windowForwardEnd
            authorityAnchorActive = true
            anchorBlock = planned.anchorBlock
            windowBackwardStart = planned.backwardStartBlock
            windowForwardEnd = planned.forwardEndBlock
            if (prefetchCapable) {
                prefetchEnabled = true
                prefetchBackoffUntilNs = 0L
            }
            val jumpedFar =
                abs(planned.anchorBlock - previousAnchor) > FAR_JUMP_THRESHOLD_BLOCKS ||
                    planned.forwardEndBlock < previousAnchor ||
                    planned.anchorBlock > previousForwardEnd
            if (jumpedFar) {
                prefetchGeneration++
                streamToInterrupt = activePrefetchStream
            }
            prefetchCondition.signalAll()
        }
        closeStreamAsync(streamToInterrupt)
    }

    /**
     * 返回当前缓存的四分类命中统计与磁盘占用高水位快照。
     *
     * @return 不可变统计快照。
     */
    fun snapshotStats(): CacheStats {
        val sampledActual = diskStore.sampleActualDiskBytes()
        return stateLock.withLock {
            val peakLogical = diskStore.peakUsedSlots.toLong() * BLOCK_BYTES.toLong()
            val effectiveActual = if (sampledActual > 0L) sampledActual else peakLogical
            CacheStats(
                ramHits = ramHitCount,
                diskHits = diskHitCount,
                inFlightWaits = inFlightWaitCount,
                remoteMisses = remoteMissCount,
                peakUsedDiskSlots = diskStore.peakUsedSlots,
                peakLogicalDiskBytes = peakLogical,
                actualDiskAllocatedBytes = effectiveActual,
                activeDiskSlots = diskStore.activeSlotCount,
                cachedRamBlocks = pinnedBlocks.size + ramBlocks.size + diskStore.pendingWriteCount,
            )
        }
    }

    /**
     * 判断指定块号是否已实际驻留在本地内存或已落盘磁盘槽位中（明确排除仍在网络传输中的 `inFlight` 块）。
     *
     * @param blockIndex 目标缓存块号。
     * @return 已驻留本地且可直接零网络命中时返回 `true`。
     */
    fun isBlockLocallyCached(blockIndex: Int): Boolean {
        if (blockIndex !in 0 until totalBlocks) return false
        return stateLock.withLock {
            blockIndex in pinnedBlocks ||
                blockIndex in ramBlocks ||
                diskStore.isLocallyCachedLocked(blockIndex)
        }
    }

    /**
     * 返回当前生效的双侧缓存块区间快照，便于验收工具校验覆盖率与动态收缩结果。
     *
     * @return 当前双侧缓存块区间。
     */
    fun currentWindowSnapshot(): BlockWindow =
        stateLock.withLock {
            BlockWindow(
                anchorBlock = anchorBlock,
                backwardStartBlock = windowBackwardStart,
                forwardEndBlock = windowForwardEnd,
                usedSeekIndex = windowPlanner.hasReliableSeekIndex,
            )
        }

    /**
     * 计算当前播放时间之后已经驻留在本地缓存中的有序时间区间列表（不包含小于 [positionMs] 的历史区间与在途块）。
     *
     * 当前位置之后 10 分钟内按 1 秒精度采样，更远的部分均分为 200 段粗略采样。
     *
     * @param positionMs 当前播放位置，单位毫秒。
     * @param durationMs 媒体总时长，单位毫秒。
     * @param exoBufferedPositionMs 播放器解码队列已缓冲到的最远时间，单位毫秒，会与分块缓存区间合并。
     * @return 位于 `(positionMs, durationMs]` 内的有序非重叠已缓存时间区间列表。
     */
    fun cachedTimeRangesAfter(
        positionMs: Long,
        durationMs: Long,
        exoBufferedPositionMs: Long = 0L,
    ): List<LongRange> {
        if (durationMs <= 0L) return emptyList()
        val startMs = positionMs.coerceIn(0L, durationMs)
        if (startMs >= durationMs) return emptyList()

        val rawRanges = mutableListOf<LongRange>()
        val exoEnd = exoBufferedPositionMs.coerceIn(0L, durationMs)
        if (exoEnd > startMs) {
            rawRanges += startMs..exoEnd
        }

        val detailEndMs = min(durationMs, startMs + CACHED_RANGE_DETAIL_HORIZON_MS)
        val segments =
            buildList {
                val detailSpan = detailEndMs - startMs
                val detailBuckets = ((detailSpan + CACHED_RANGE_DETAIL_STEP_MS - 1L) / CACHED_RANGE_DETAIL_STEP_MS).coerceIn(1L, detailSpan)
                add(SampleSegment(startMs, detailEndMs, detailBuckets.toInt()))
                val coarseSpan = durationMs - detailEndMs
                if (coarseSpan > 0L) {
                    add(SampleSegment(detailEndMs, durationMs, min(CACHED_RANGE_SAMPLE_BUCKETS.toLong(), coarseSpan).toInt()))
                }
            }
        val sampledBlocks = segments.map { segment -> sampleSegmentBlocks(segment, durationMs) }
        if (sampledBlocks.any { blocks -> blocks.any { it >= 0 } }) {
            val cachedFlags =
                stateLock.withLock {
                    sampledBlocks.map { blocks ->
                        BooleanArray(blocks.size) { i ->
                            val block = blocks[i]
                            block in 0 until totalBlocks &&
                                (block in pinnedBlocks || block in ramBlocks || diskStore.isLocallyCachedLocked(block))
                        }
                    }
                }
            segments.forEachIndexed { index, segment -> appendCachedRuns(segment, cachedFlags[index], rawRanges) }
        }
        return mergeTimeRanges(rawRanges)
    }

    private fun sampleSegmentBlocks(
        segment: SampleSegment,
        durationMs: Long,
    ): IntArray {
        val span = segment.endMs - segment.startMs
        return IntArray(segment.buckets) { i ->
            val midMs = segment.startMs + ((span * (2L * i + 1L)) / (2L * segment.buckets))
            windowPlanner.estimateBlockAtTimeMs(midMs, fallbackDurationMs = durationMs) ?: -1
        }
    }

    private fun appendCachedRuns(
        segment: SampleSegment,
        cachedFlags: BooleanArray,
        output: MutableList<LongRange>,
    ) {
        val span = segment.endMs - segment.startMs
        val bucketCount = segment.buckets
        var runStart = -1
        for (i in 0..bucketCount) {
            val cached = i < bucketCount && cachedFlags[i]
            if (cached && runStart < 0) {
                runStart = i
            } else if (!cached && runStart >= 0) {
                val rangeStart = segment.startMs + (span * runStart) / bucketCount
                val rangeEnd = segment.startMs + (span * i) / bucketCount
                if (rangeEnd > rangeStart) {
                    output += rangeStart..rangeEnd
                }
                runStart = -1
            }
        }
    }

    private fun mergeTimeRanges(ranges: List<LongRange>): List<LongRange> {
        if (ranges.size <= 1) return ranges
        val sorted = ranges.sortedBy { it.first }
        val merged = ArrayList<LongRange>(sorted.size)
        var current = sorted[0]
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next.first <= current.last) {
                current = current.first..maxOf(current.last, next.last)
            } else {
                merged += current
                current = next
            }
        }
        merged += current
        return merged
    }

    /**
     * 打开从指定字节偏移开始的无状态游标输入流，读取间隙不持有远端协议句柄或内部锁。
     *
     * @param byteOffset 相对文件起点的字节偏移，范围为 `0..totalLengthBytes`。
     * @return 按块从缓存或远端交付连续字节的输入流。
     */
    override fun openAt(byteOffset: Long): InputStream {
        require(byteOffset in 0L..totalLengthBytes) { "无效的读取偏移：$byteOffset" }
        if (byteOffset < totalLengthBytes) {
            val startBlock = (byteOffset / BLOCK_BYTES.toLong()).toInt()
            onForegroundCursor(
                blockIndex = startBlock,
                allowStartPrefetch = !deferInitialZeroPrefetch || startBlock > 0,
            )
        }
        return object : InputStream() {
            private var position = byteOffset
            private val single = ByteArray(1)

            override fun read(): Int = if (read(single, 0, 1) == 1) single[0].toUByte().toInt() else -1

            override fun read(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ): Int {
                if (offset < 0 || length < 0 || offset + length > buffer.size) {
                    throw IndexOutOfBoundsException("无效的读取缓冲区间")
                }
                if (length == 0) return 0
                if (stopped) throw IOException("流缓存已关闭")
                if (position >= totalLengthBytes) return -1
                val blockIndex = (position / BLOCK_BYTES.toLong()).toInt()
                val inBlockOffset = (position % BLOCK_BYTES.toLong()).toInt()
                val data = readBlock(blockIndex, updateAnchor = true)
                val available = data.size - inBlockOffset
                if (available <= 0) return -1
                val count = minOf(length, available)
                data.copyInto(buffer, offset, inBlockOffset, inBlockOffset + count)
                position += count
                if (position < totalLengthBytes) {
                    val nextBlock = (position / BLOCK_BYTES.toLong()).toInt()
                    if (nextBlock != blockIndex) {
                        onForegroundCursor(nextBlock, allowStartPrefetch = true)
                    }
                }
                return count
            }
        }
    }

    /**
     * 优先从缓存拼接指定字节区间，未命中块通过单飞合并从远端拉取后缓存复用。
     *
     * @param byteOffset 首字节的绝对偏移。
     * @param count 必须完整返回的字节数。
     * @return 精确区间内的字节数组。
     */
    override fun readRange(
        byteOffset: Long,
        count: Int,
    ): ByteArray {
        require(count >= 0 && byteOffset >= 0L && byteOffset + count <= totalLengthBytes) {
            "无效的区间读取范围：$byteOffset + $count / $totalLengthBytes"
        }
        if (count == 0) return ByteArray(0)
        checkRunning()
        val result = ByteArray(count)
        var written = 0
        var cursor = byteOffset
        while (written < count) {
            checkRunning()
            val blockIndex = (cursor / BLOCK_BYTES.toLong()).toInt()
            val inBlockOffset = (cursor % BLOCK_BYTES.toLong()).toInt()
            val data = readBlock(blockIndex, updateAnchor = false)
            val copyCount = minOf(count - written, data.size - inBlockOffset)
            if (copyCount <= 0) throw IOException("缓存块读取提前结束")
            data.copyInto(result, written, inBlockOffset, inBlockOffset + copyCount)
            written += copyCount
            cursor += copyCount
        }
        return result
    }

    /** 立即中止所有挂起和在途的缓存等待，打断后台流式预读，供播放器退出或切集时零阻塞返回。 */
    fun cancelActiveReads() {
        stopped = true
        val pending: List<CompletableFuture<ByteArray>>
        val streamToClose: InputStream?
        stateLock.withLock {
            pending = inFlight.values.toList()
            inFlight.clear()
            streamToClose = activePrefetchStream
            prefetchCondition.signalAll()
            diskStore.signalStopLocked()
        }
        closeStreamAsync(streamToClose)
        val failure = IOException("流缓存已关闭")
        pending.forEach { it.completeExceptionally(failure) }
        prefetchThread?.interrupt()
        diskStore.interruptWriter()
    }

    /** 中止在途读取、停止后台预读与写盘线程、关闭匿名临时缓存文件并释放底层远端流。 */
    override fun close() {
        if (closed) return
        closed = true
        cancelActiveReads()
        prefetchThread?.let { worker ->
            if (Thread.currentThread() !== worker) {
                runCatching { worker.join(STOP_JOIN_TIMEOUT_MS) }
            }
        }
        diskStore.close()
        stateLock.withLock {
            pinnedBlocks.clear()
            dynamicPinnedBlockIndices.clear()
            ramBlocks.clear()
        }
        runCatching { upstream.close() }
    }

    private fun isPinnedHead(blockIndex: Int): Boolean = blockIndex < PINNED_HEAD_BLOCKS

    private fun isPinnedTail(blockIndex: Int): Boolean = blockIndex >= (totalBlocks - PINNED_TAIL_BLOCKS).coerceAtLeast(0)

    private fun isPinnedBlockLocked(blockIndex: Int): Boolean =
        isPinnedHead(blockIndex) || isPinnedTail(blockIndex) || blockIndex in dynamicPinnedBlockIndices

    private fun maybePinLargeMetadataBlockLocked(
        blockIndex: Int,
        isMetadataProbe: Boolean,
    ) {
        if (!isMetadataProbe || isPinnedHead(blockIndex) || isPinnedTail(blockIndex)) return
        if (totalBlocks <= PINNED_HEAD_BLOCKS + PINNED_TAIL_BLOCKS + maxMemoryBlocks * 2) return
        if (blockIndex in dynamicPinnedBlockIndices || dynamicPinnedBlockIndices.size >= MAX_DYNAMIC_PINNED_BLOCKS) return
        val nearHead = blockIndex < LARGE_INDEX_HEAD_BLOCKS && !authorityAnchorActive
        val nearTail =
            blockIndex >= (totalBlocks - LARGE_INDEX_TAIL_BLOCKS).coerceAtLeast(0) &&
                anchorBlock < totalBlocks - LARGE_INDEX_TAIL_BLOCKS - TAIL_PROBE_HEADROOM_BLOCKS
        if (nearHead || nearTail) {
            dynamicPinnedBlockIndices += blockIndex
        }
    }

    private fun isTailMetadataProbeLocked(blockIndex: Int): Boolean =
        totalBlocks > PINNED_HEAD_BLOCKS + PINNED_TAIL_BLOCKS &&
            isPinnedTail(blockIndex) &&
            anchorBlock < totalBlocks - PINNED_TAIL_BLOCKS - TAIL_PROBE_HEADROOM_BLOCKS

    private fun expectedBlockLength(blockIndex: Int): Int {
        val blockStart = blockIndex.toLong() * BLOCK_BYTES.toLong()
        return min(BLOCK_BYTES.toLong(), totalLengthBytes - blockStart).toInt()
    }

    private fun onForegroundCursor(
        blockIndex: Int,
        allowStartPrefetch: Boolean,
    ) {
        if (stopped) return
        var streamToInterrupt: InputStream? = null
        stateLock.withLock {
            if (stopped) return
            val tailProbe = isTailMetadataProbeLocked(blockIndex)
            if (!prefetchCapable || authorityAnchorActive || tailProbe) return
            if (!deferInitialZeroPrefetch || allowStartPrefetch || blockIndex > 0) {
                val previousAnchor = anchorBlock
                val previousForwardEnd = windowForwardEnd
                anchorBlock = blockIndex
                val fallbackBack = min(fallbackPrefetchBlocks, (totalCapacityBlocks - fallbackPrefetchBlocks).coerceAtLeast(0))
                windowBackwardStart = (blockIndex - fallbackBack).coerceAtLeast(0)
                windowForwardEnd = min(totalBlocks - 1, blockIndex + fallbackPrefetchBlocks - 1)
                prefetchEnabled = true
                prefetchBackoffUntilNs = 0L
                val jumpedFar =
                    abs(blockIndex - previousAnchor) > FAR_JUMP_THRESHOLD_BLOCKS ||
                        blockIndex > previousForwardEnd
                if (jumpedFar) {
                    prefetchGeneration++
                    streamToInterrupt = activePrefetchStream
                }
                prefetchCondition.signalAll()
            }
        }
        closeStreamAsync(streamToInterrupt)
    }

    private fun readBlock(
        blockIndex: Int,
        updateAnchor: Boolean,
    ): ByteArray {
        if (stopped) throw IOException("流缓存已关闭")
        if (updateAnchor) {
            onForegroundCursor(
                blockIndex = blockIndex,
                allowStartPrefetch = !deferInitialZeroPrefetch || blockIndex > 0,
            )
        }
        while (true) {
            if (stopped) throw IOException("流缓存已关闭")
            var existingFuture: CompletableFuture<ByteArray>? = null
            var diskReadEntry: AnonymousDiskBlockStore.DiskEntry? = null
            var batchFutures: Map<Int, CompletableFuture<ByteArray>>? = null
            var streamToInterrupt: InputStream? = null

            stateLock.withLock {
                checkRunning()
                maybePinLargeMetadataBlockLocked(blockIndex, isMetadataProbe = !authorityAnchorActive || !updateAnchor)

                lookupMemoryLocked(blockIndex)?.let { cached ->
                    ramHitCount++
                    return cached
                }

                inFlight[blockIndex]?.let { inProgress ->
                    inFlightWaitCount++
                    existingFuture = inProgress
                    return@withLock
                }

                diskStore.acquireReadEntryLocked(blockIndex)?.let { entry ->
                    diskHitCount++
                    diskReadEntry = entry
                    return@withLock
                }

                remoteMissCount++
                activeForegroundMisses++
                streamToInterrupt = activePrefetchStream
                batchFutures = registerForegroundBatchLocked(blockIndex)
            }

            existingFuture?.let { return awaitFuture(it) }
            diskReadEntry?.let { entry ->
                val loaded = diskStore.readFromSlot(blockIndex, entry)
                if (loaded != null) {
                    storeBlock(blockIndex, loaded)
                    return loaded
                }
                continue
            }

            closeStreamAsync(streamToInterrupt)
            return fetchForegroundBatch(blockIndex, checkNotNull(batchFutures))
        }
    }

    private fun registerForegroundBatchLocked(blockIndex: Int): Map<Int, CompletableFuture<ByteArray>> {
        val batch = LinkedHashMap<Int, CompletableFuture<ByteArray>>(FOREGROUND_BATCH_BLOCKS)
        var b = blockIndex
        while (b < totalBlocks && batch.size < FOREGROUND_BATCH_BLOCKS) {
            if (b != blockIndex && (isCachedOrInFlightLocked(b) || isPinnedTail(b) != isPinnedTail(blockIndex))) {
                break
            }
            val future = CompletableFuture<ByteArray>()
            inFlight[b] = future
            batch[b] = future
            b++
        }
        return batch
    }

    private fun fetchForegroundBatch(
        blockIndex: Int,
        batch: Map<Int, CompletableFuture<ByteArray>>,
    ): ByteArray =
        try {
            foregroundSemaphore.acquire()
            try {
                fetchAndStoreBatch(
                    startBlock = blockIndex,
                    batchFutures = batch,
                    retrySingleOnFailure = true,
                )
            } finally {
                foregroundSemaphore.release()
            }
            awaitFuture(checkNotNull(batch[blockIndex]))
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            failBatch(batch, IOException("读取被中断", interrupted))
            throw IOException("读取被中断", interrupted)
        } finally {
            stateLock.withLock {
                activeForegroundMisses = (activeForegroundMisses - 1).coerceAtLeast(0)
                prefetchCondition.signalAll()
            }
        }

    private fun checkRunning() {
        if (stopped) throw IOException("流缓存已关闭")
    }

    private fun lookupMemoryLocked(blockIndex: Int): ByteArray? =
        pinnedBlocks[blockIndex] ?: ramBlocks[blockIndex] ?: diskStore.lookupPendingLocked(blockIndex)

    private fun isCachedOrInFlightLocked(blockIndex: Int): Boolean =
        blockIndex in pinnedBlocks ||
            blockIndex in ramBlocks ||
            diskStore.containsLocked(blockIndex) ||
            blockIndex in inFlight

    private fun awaitFuture(future: CompletableFuture<ByteArray>): ByteArray =
        try {
            future.get()
        } catch (execution: ExecutionException) {
            val cause = execution.cause
            throw when (cause) {
                is IOException -> cause
                is RuntimeException -> cause
                else -> IOException("远端缓存块读取失败", cause ?: execution)
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("等待缓存块被中断", interrupted)
        }

    @Suppress("TooGenericExceptionCaught")
    private fun fetchAndStoreBatch(
        startBlock: Int,
        batchFutures: Map<Int, CompletableFuture<ByteArray>>,
        retrySingleOnFailure: Boolean,
    ) {
        if (stopped) {
            failBatch(batchFutures, IOException("流缓存已关闭"))
            return
        }
        val blockCount = batchFutures.size
        val startOffset = startBlock.toLong() * BLOCK_BYTES.toLong()
        val expectedTotalBytes =
            min(blockCount.toLong() * BLOCK_BYTES.toLong(), totalLengthBytes - startOffset).toInt()
        try {
            val raw = upstream.readRange(startOffset, expectedTotalBytes)
            if (raw.size != expectedTotalBytes) {
                throw IOException("远端返回字节长度不足：期望 $expectedTotalBytes，实际 ${raw.size}")
            }
            var offsetInBatch = 0
            for (i in 0 until blockCount) {
                val blockIdx = startBlock + i
                val len = expectedBlockLength(blockIdx)
                val slice =
                    if (blockCount == 1 && offsetInBatch == 0 && raw.size == len) {
                        raw
                    } else {
                        raw.copyOfRange(offsetInBatch, offsetInBatch + len)
                    }
                offsetInBatch += len
                storeBlock(blockIdx, slice)
                val future = batchFutures.getValue(blockIdx)
                stateLock.withLock { inFlight.remove(blockIdx, future) }
                future.complete(slice)
            }
        } catch (failure: AuthenticationRequired) {
            failBatch(batchFutures, failure)
        } catch (failure: SecurityException) {
            failBatch(batchFutures, failure)
        } catch (failure: Exception) {
            if (retrySingleOnFailure && !stopped && blockCount > 1) {
                failBatch(batchFutures - startBlock, failure)
                val singleFuture = mapOf(startBlock to batchFutures.getValue(startBlock))
                fetchAndStoreBatch(startBlock, singleFuture, retrySingleOnFailure = false)
                return
            }
            failBatch(batchFutures, failure)
        }
    }

    private fun failBatch(
        batchFutures: Map<Int, CompletableFuture<ByteArray>>,
        failure: Exception,
    ) {
        stateLock.withLock {
            for ((idx, future) in batchFutures) {
                inFlight.remove(idx, future)
            }
        }
        batchFutures.values.forEach { it.completeExceptionally(failure) }
    }

    private fun storeBlock(
        blockIndex: Int,
        data: ByteArray,
    ) {
        stateLock.withLock {
            if (closed) return
            if (isPinnedBlockLocked(blockIndex)) {
                pinnedBlocks[blockIndex] = data
                return
            }
            ramBlocks[blockIndex] = data
            if (ramBlocks.size > maxMemoryBlocks) {
                val iterator = ramBlocks.entries.iterator()
                if (iterator.hasNext()) {
                    val eldest = iterator.next()
                    iterator.remove()
                    diskStore.enqueueSpillLocked(
                        blockIndex = eldest.key,
                        bytes = eldest.value,
                        anchorBlock = anchorBlock,
                        windowBackwardStart = windowBackwardStart,
                        windowForwardEnd = windowForwardEnd,
                    )
                }
            }
        }
    }

    private fun prefetchLoop() {
        while (!stopped && !closed) {
            val start = stateLock.withLock { awaitPrefetchStartLocked() } ?: return
            if (stopped || closed) return
            val failed = streamPrefetchFrom(start)
            if (failed && !stopped && !closed) {
                stateLock.withLock {
                    if (activeForegroundMisses == 0 && prefetchGeneration == start.generation) {
                        prefetchBackoffUntilNs = nanoTime() + PREFETCH_ERROR_BACKOFF_NS
                    }
                }
            }
        }
    }

    private fun awaitPrefetchStartLocked(): PrefetchStart? {
        try {
            while (!stopped && !closed) {
                val now = nanoTime()
                val canPrefetch = prefetchEnabled && activeForegroundMisses == 0
                if (canPrefetch && prefetchBackoffUntilNs <= now) {
                    nextPrefetchStartLocked()?.let { return it }
                }
                if (canPrefetch && prefetchBackoffUntilNs > now) {
                    prefetchCondition.await(prefetchBackoffUntilNs - now, TimeUnit.NANOSECONDS)
                } else {
                    prefetchCondition.await()
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return null
    }

    private fun nextPrefetchStartLocked(): PrefetchStart? {
        val startSearch = anchorBlock.coerceIn(0, totalBlocks - 1)
        val endSearch = windowForwardEnd.coerceIn(startSearch, totalBlocks - 1)
        val missingStart = (startSearch..endSearch).firstOrNull { !isCachedOrInFlightLocked(it) } ?: return null
        return PrefetchStart(startBlock = missingStart, generation = prefetchGeneration)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun streamPrefetchFrom(start: PrefetchStart): Boolean {
        val startOffset = start.startBlock.toLong() * BLOCK_BYTES.toLong()
        var currentBlock = start.startBlock
        var currentFuture: CompletableFuture<ByteArray>? = null
        var input: InputStream? = null
        try {
            input = upstream.openAt(startOffset)
            activePrefetchStream = input
            while (!stopped && !closed) {
                val future =
                    stateLock.withLock {
                        val shouldYield =
                            stopped ||
                                closed ||
                                activeForegroundMisses > 0 ||
                                prefetchGeneration != start.generation ||
                                currentBlock > windowForwardEnd ||
                                currentBlock >= totalBlocks ||
                                isCachedOrInFlightLocked(currentBlock)
                        if (shouldYield) {
                            null
                        } else {
                            CompletableFuture<ByteArray>().also { inFlight[currentBlock] = it }
                        }
                    } ?: break
                currentFuture = future
                val blockLen = expectedBlockLength(currentBlock)
                val blockData = readFully(input, blockLen)
                storeBlock(currentBlock, blockData)
                stateLock.withLock { inFlight.remove(currentBlock, future) }
                future.complete(blockData)
                currentFuture = null
                currentBlock++
            }
            return false
        } catch (failure: Exception) {
            currentFuture?.let { pending ->
                stateLock.withLock { inFlight.remove(currentBlock, pending) }
                pending.completeExceptionally(failure)
            }
            val yieldedOrStopped =
                stopped ||
                    closed ||
                    stateLock.withLock { activeForegroundMisses > 0 || prefetchGeneration != start.generation }
            return !yieldedOrStopped
        } finally {
            activePrefetchStream = null
            runCatching { input?.close() }
        }
    }

    private fun readFully(
        input: InputStream,
        expectedBytes: Int,
    ): ByteArray {
        val result = ByteArray(expectedBytes)
        var offset = 0
        while (offset < expectedBytes) {
            if (stopped || closed) throw IOException("流缓存已关闭")
            val read = input.read(result, offset, expectedBytes - offset)
            if (read < 0) throw EOFException("远端预读流提前结束：期望 $expectedBytes，实际 $offset")
            offset += read
        }
        return result
    }

    /** 定义块粒度、默认内存/磁盘预算、常驻首尾区与并发调度参数。 */
    companion object {
        const val BLOCK_BYTES = 256 * 1024
        const val DEFAULT_MEMORY_CACHE_BYTES = 32L * 1024 * 1024
        const val DEFAULT_DISK_CACHE_BYTES = 2L * 1024 * 1024 * 1024
        const val DEFAULT_PREFETCH_AHEAD_BYTES = 64L * 1024 * 1024

        private const val MIN_MEMORY_BLOCKS = 16
        private const val PINNED_HEAD_BLOCKS = 8
        private const val PINNED_TAIL_BLOCKS = 8
        private const val LARGE_INDEX_HEAD_BLOCKS = 32
        private const val LARGE_INDEX_TAIL_BLOCKS = 64
        private const val MAX_DYNAMIC_PINNED_BLOCKS = 64
        private const val FOREGROUND_BATCH_BLOCKS = 2
        private const val MAX_CONCURRENT_FOREGROUND_FETCHES = 3
        private const val FAR_JUMP_THRESHOLD_BLOCKS = 32
        private const val PREFETCH_ERROR_BACKOFF_NS = 500_000_000L
        private const val CACHED_RANGE_SAMPLE_BUCKETS = 200
    }
}
