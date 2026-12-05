package com.unscientificjszhai.justplayer.data.lan.bridge

import com.unscientificjszhai.justplayer.domain.model.AuthenticationRequired
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.min

/**
 * 为支持精确随机定位的远端媒体流提供双层分块缓存与异步超前预读，显著降低网络快进快退与逐帧查看的等待延迟。
 *
 * 缓存由三部分构成：
 * 1. 首尾常驻内存区（Pinned RAM）：保留文件头部与尾部容器索引块（如 MP4 `moov`、MKV `SeekHead`/`Cues`），会话期内永不淘汰；
 * 2. 一级热内存 LRU 缓存：前台读取与后台预读直接写入内存并零磁盘阻塞地交付调用方；
 * 3. 二级匿名磁盘槽位池：打开临时文件后立即 `delete()`，通过固定槽位原位复用严格约束磁盘上限，进程异常退出零残留。
 *
 * @param upstream 底层支持精确随机读取且已知长度的远端媒体流。
 * @param cacheDirectory 存放二级匿名临时缓存文件的目录；为空或磁盘预算不足时自动退化为纯内存缓存。
 * @param maxMemoryBytes 一级热内存缓存上限，单位为字节。
 * @param maxDiskBytes 二级匿名磁盘槽位池上限，单位为字节。
 * @param prefetchAheadBytes 相对当前播放锚点的超前预读窗口，单位为字节。
 * @param deferInitialZeroPrefetch 为真时在续播打开阶段暂不对文件起始位置触发全速顺序预读，待定位或顺序推进后再启动。
 */
class SegmentedRemoteStreamCache(
    private val upstream: RandomAccessRemoteStream,
    private val cacheDirectory: File? = null,
    maxMemoryBytes: Long = DEFAULT_MEMORY_CACHE_BYTES,
    maxDiskBytes: Long = DEFAULT_DISK_CACHE_BYTES,
    prefetchAheadBytes: Long = DEFAULT_PREFETCH_AHEAD_BYTES,
    private val deferInitialZeroPrefetch: Boolean = false,
) : RandomAccessRemoteStream {
    /**
     * 记录二级匿名磁盘槽位池中已缓存块的位置、访问序及并发读引用计数。
     *
     * @property slotIndex 分配给该块的固定磁盘槽位下标。
     * @property length 该块实际有效字节数（尾块可能小于标准块大小）。
     * @property lastAccessSeq 最近一次访问或写入时的单调访问序号。
     * @property readingCount 当前正在从该槽位并发读取或写入磁盘的引用计数，大于零时禁止淘汰复用。
     * @property writing 标记该槽位是否正在落盘写入中，写入完成前读取方优先从暂存内存获取。
     */
    private class DiskEntry(
        val slotIndex: Int,
        val length: Int,
        var lastAccessSeq: Long,
        var readingCount: Int = 0,
        var writing: Boolean = false,
    )

    init {
        require(upstream.isExactSeekSupported && upstream.totalLengthBytes > 0L) {
            "分块缓存仅支持可精确定位且长度已知的远端流"
        }
    }

    override val totalLengthBytes: Long = upstream.totalLengthBytes
    override val isExactSeekSupported: Boolean = true

    private val totalBlocks: Int = ((totalLengthBytes + BLOCK_BYTES - 1L) / BLOCK_BYTES).toInt()
    private val maxMemoryBlocks: Int = (maxMemoryBytes / BLOCK_BYTES).toInt().coerceAtLeast(MIN_MEMORY_BLOCKS)
    private val maxDiskSlots: Int =
        if (cacheDirectory != null && maxDiskBytes >= BLOCK_BYTES) {
            minOf((maxDiskBytes / BLOCK_BYTES).toInt(), totalBlocks)
        } else {
            0
        }
    private val totalCapacityBlocks: Int = maxMemoryBlocks + maxDiskSlots
    private val effectivePrefetchBlocks: Int =
        if (prefetchAheadBytes <= 0L) {
            0
        } else {
            val desired = (prefetchAheadBytes / BLOCK_BYTES).toInt().coerceAtLeast(1)
            val safeCap = ((totalCapacityBlocks.toLong() * 3L) / 4L).toInt().coerceAtLeast(1)
            minOf(desired, safeCap, totalBlocks)
        }

    private val stateLock = ReentrantLock()
    private val stateCondition = stateLock.newCondition()
    private val foregroundSemaphore = Semaphore(MAX_CONCURRENT_FOREGROUND_FETCHES)

    private val pinnedBlocks = HashMap<Int, ByteArray>()
    private val ramBlocks = LinkedHashMap<Int, ByteArray>(maxMemoryBlocks + 16, 0.75f, true)
    private val pendingDiskWrites = HashMap<Int, ByteArray>()
    private val diskEntries = HashMap<Int, DiskEntry>()
    private val freeDiskSlots = ArrayDeque<Int>(maxDiskSlots).apply { repeat(maxDiskSlots) { addLast(it) } }
    private val inFlight = HashMap<Int, CompletableFuture<ByteArray>>()

    private var diskFile: RandomAccessFile? = null
    private var diskChannel: FileChannel? = null
    private var diskDisabled: Boolean = maxDiskSlots <= 0
    private var accessSeq: Long = 0L
    private var anchorBlock: Int = 0
    private var prefetchEnabled: Boolean = false
    private var activeForegroundMisses: Int = 0
    private var prefetchBackoffUntilNs: Long = 0L

    @Volatile
    private var stopped: Boolean = false

    @Volatile
    private var closed: Boolean = false

    private val prefetchThread: Thread? =
        if (effectivePrefetchBlocks > 0) {
            Thread(::prefetchLoop, "JustPlayer-StreamPrefetch").apply {
                isDaemon = true
                start()
            }
        } else {
            null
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
            val startBlock = (byteOffset / BLOCK_BYTES).toInt()
            onForegroundCursor(startBlock, allowStartPrefetch = !deferInitialZeroPrefetch || startBlock > 0)
        }
        return object : InputStream() {
            private var position = byteOffset
            private val single = ByteArray(1)

            override fun read(): Int = if (read(single, 0, 1) == 1) single[0].toInt() and 0xff else -1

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
                val blockIndex = (position / BLOCK_BYTES).toInt()
                val inBlockOffset = (position % BLOCK_BYTES).toInt()
                val data = readBlock(blockIndex, updateAnchor = true)
                val available = data.size - inBlockOffset
                if (available <= 0) return -1
                val count = minOf(length, available)
                data.copyInto(buffer, offset, inBlockOffset, inBlockOffset + count)
                position += count
                if (position < totalLengthBytes) {
                    val nextBlock = (position / BLOCK_BYTES).toInt()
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
        if (stopped) throw IOException("流缓存已关闭")
        val result = ByteArray(count)
        var written = 0
        var cursor = byteOffset
        while (written < count) {
            if (stopped) throw IOException("流缓存已关闭")
            val blockIndex = (cursor / BLOCK_BYTES).toInt()
            val inBlockOffset = (cursor % BLOCK_BYTES).toInt()
            val data = readBlock(blockIndex, updateAnchor = false)
            val copyCount = minOf(count - written, data.size - inBlockOffset)
            if (copyCount <= 0) throw IOException("缓存块读取提前结束")
            data.copyInto(result, written, inBlockOffset, inBlockOffset + copyCount)
            written += copyCount
            cursor += copyCount
        }
        return result
    }

    /** 立即中止所有挂起和在途的缓存等待，供播放器退出或切集时零阻塞唤醒回环读取线程。 */
    fun cancelActiveReads() {
        stopped = true
        val pending: List<CompletableFuture<ByteArray>>
        stateLock.withLock {
            pending = inFlight.values.toList()
            inFlight.clear()
            stateCondition.signalAll()
        }
        val failure = IOException("流缓存已关闭")
        pending.forEach { it.completeExceptionally(failure) }
        prefetchThread?.interrupt()
    }

    /** 中止在途读取、停止后台预读线程、关闭匿名临时缓存文件并释放底层远端流。 */
    override fun close() {
        if (closed) return
        closed = true
        cancelActiveReads()
        prefetchThread?.let { worker ->
            if (Thread.currentThread() !== worker) {
                runCatching { worker.join(250L) }
            }
        }
        val fileToClose: RandomAccessFile?
        stateLock.withLock {
            pinnedBlocks.clear()
            ramBlocks.clear()
            pendingDiskWrites.clear()
            diskEntries.clear()
            freeDiskSlots.clear()
            diskDisabled = true
            diskChannel = null
            fileToClose = diskFile
            diskFile = null
        }
        runCatching { fileToClose?.close() }
        runCatching { upstream.close() }
    }

    private fun isPinnedHead(blockIndex: Int): Boolean = blockIndex < PINNED_HEAD_BLOCKS

    private fun isPinnedTail(blockIndex: Int): Boolean = blockIndex >= (totalBlocks - PINNED_TAIL_BLOCKS).coerceAtLeast(0)

    private fun isPinnedBlock(blockIndex: Int): Boolean = isPinnedHead(blockIndex) || isPinnedTail(blockIndex)

    private fun isTailMetadataProbe(blockIndex: Int): Boolean =
        totalBlocks > PINNED_HEAD_BLOCKS + PINNED_TAIL_BLOCKS &&
            isPinnedTail(blockIndex) &&
            anchorBlock < totalBlocks - PINNED_TAIL_BLOCKS - 4

    private fun expectedBlockLength(blockIndex: Int): Int {
        val blockStart = blockIndex.toLong() * BLOCK_BYTES
        return min(BLOCK_BYTES.toLong(), totalLengthBytes - blockStart).toInt()
    }

    private fun onForegroundCursor(
        blockIndex: Int,
        allowStartPrefetch: Boolean,
    ) {
        if (stopped || effectivePrefetchBlocks <= 0) return
        stateLock.withLock {
            if (stopped) return
            val tailProbe = isTailMetadataProbe(blockIndex)
            if (!tailProbe) {
                if (!deferInitialZeroPrefetch || allowStartPrefetch || blockIndex > 0) {
                    anchorBlock = blockIndex
                    prefetchEnabled = true
                    prefetchBackoffUntilNs = 0L
                    stateCondition.signalAll()
                }
            }
        }
    }

    private fun readBlock(
        blockIndex: Int,
        updateAnchor: Boolean,
    ): ByteArray {
        if (stopped) throw IOException("流缓存已关闭")
        if (updateAnchor) {
            onForegroundCursor(blockIndex, allowStartPrefetch = !deferInitialZeroPrefetch || blockIndex > 0)
        }
        while (true) {
            if (stopped) throw IOException("流缓存已关闭")
            var existingFuture: CompletableFuture<ByteArray>? = null
            var diskReadEntry: DiskEntry? = null
            var batchFutures: Map<Int, CompletableFuture<ByteArray>>? = null

            stateLock.withLock {
                if (stopped) throw IOException("流缓存已关闭")
                lookupMemoryLocked(blockIndex)?.let { return it }

                inFlight[blockIndex]?.let { inProgress ->
                    existingFuture = inProgress
                    return@withLock
                }

                val diskEntry = diskEntries[blockIndex]
                if (diskEntry != null && !diskEntry.writing && !diskDisabled && diskChannel != null) {
                    diskEntry.readingCount++
                    diskEntry.lastAccessSeq = ++accessSeq
                    diskReadEntry = diskEntry
                    return@withLock
                }

                // 前台缓存未命中：合并目标块及紧邻缺失块，并通知后台预读暂时让路。
                activeForegroundMisses++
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
                batchFutures = batch
            }

            existingFuture?.let { future ->
                return awaitFuture(future)
            }

            diskReadEntry?.let { entry ->
                val loaded = readFromDiskSlot(blockIndex, entry)
                if (loaded != null) {
                    storeBlock(blockIndex, loaded)
                    return loaded
                }
                // 磁盘层异常关闭后自动回退到网络拉取，不中断当前读取。
                continue
            }

            val batch = checkNotNull(batchFutures)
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
                return awaitFuture(checkNotNull(batch[blockIndex]))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                failBatch(batch, IOException("读取被中断", interrupted))
                throw IOException("读取被中断", interrupted)
            } finally {
                stateLock.withLock {
                    activeForegroundMisses = (activeForegroundMisses - 1).coerceAtLeast(0)
                    stateCondition.signalAll()
                }
            }
        }
    }

    private fun lookupMemoryLocked(blockIndex: Int): ByteArray? {
        pinnedBlocks[blockIndex]?.let { return it }
        ramBlocks[blockIndex]?.let { return it }
        pendingDiskWrites[blockIndex]?.let { return it }
        return null
    }

    private fun isCachedOrInFlightLocked(blockIndex: Int): Boolean =
        blockIndex in pinnedBlocks ||
            blockIndex in ramBlocks ||
            blockIndex in pendingDiskWrites ||
            blockIndex in diskEntries ||
            blockIndex in inFlight

    private fun awaitFuture(future: CompletableFuture<ByteArray>): ByteArray =
        try {
            future.get()
        } catch (execution: ExecutionException) {
            val cause = execution.cause
            when (cause) {
                is AuthenticationRequired -> throw cause
                is SecurityException -> throw cause
                is IOException -> throw cause
                is RuntimeException -> throw cause
                else -> throw IOException("远端缓存块读取失败", cause)
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("等待缓存块被中断", interrupted)
        }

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
        val startOffset = startBlock.toLong() * BLOCK_BYTES
        val expectedTotalBytes =
            min(blockCount.toLong() * BLOCK_BYTES, totalLengthBytes - startOffset).toInt()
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
        } catch (failure: Exception) {
            val nonRetryable =
                stopped ||
                    failure is AuthenticationRequired ||
                    failure is SecurityException
            if (retrySingleOnFailure && !nonRetryable && blockCount > 1) {
                // 多块合并拉取偶发短读时，先释放附加块，再对当前目标单块做一次精准重试。
                val extraFutures = LinkedHashMap<Int, CompletableFuture<ByteArray>>()
                for ((idx, future) in batchFutures) {
                    if (idx != startBlock) extraFutures[idx] = future
                }
                failBatch(extraFutures, failure)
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
        var evictedBlock: Int? = null
        var evictedBytes: ByteArray? = null
        var spillEntry: DiskEntry? = null

        stateLock.withLock {
            if (closed) return
            if (isPinnedBlock(blockIndex)) {
                pinnedBlocks[blockIndex] = data
                return
            }
            ramBlocks[blockIndex] = data
            if (ramBlocks.size > maxMemoryBlocks) {
                val iterator = ramBlocks.entries.iterator()
                if (iterator.hasNext()) {
                    val eldest = iterator.next()
                    iterator.remove()
                    val candidateBlock = eldest.key
                    val candidateBytes = eldest.value
                    if (!diskDisabled && maxDiskSlots > 0) {
                        val existingDisk = diskEntries[candidateBlock]
                        if (existingDisk != null) {
                            existingDisk.lastAccessSeq = ++accessSeq
                        } else if (candidateBlock !in pendingDiskWrites) {
                            val slot = allocateDiskSlotLocked()
                            if (slot != null) {
                                val entry =
                                    DiskEntry(
                                        slotIndex = slot,
                                        length = candidateBytes.size,
                                        lastAccessSeq = ++accessSeq,
                                        readingCount = 1,
                                        writing = true,
                                    )
                                diskEntries[candidateBlock] = entry
                                pendingDiskWrites[candidateBlock] = candidateBytes
                                evictedBlock = candidateBlock
                                evictedBytes = candidateBytes
                                spillEntry = entry
                            }
                        }
                    }
                }
            }
        }

        val blockToSpill = evictedBlock
        val bytesToSpill = evictedBytes
        val entryToSpill = spillEntry
        if (blockToSpill != null && bytesToSpill != null && entryToSpill != null) {
            writeToDiskSlot(blockToSpill, bytesToSpill, entryToSpill)
        }
    }

    private fun allocateDiskSlotLocked(): Int? {
        if (freeDiskSlots.isNotEmpty()) {
            return freeDiskSlots.removeFirst()
        }
        val protectMin = anchorBlock - WINDOW_PROTECT_BLOCKS
        val protectMax = anchorBlock + WINDOW_PROTECT_BLOCKS
        var outsideVictimKey: Int? = null
        var outsideVictimSeq = Long.MAX_VALUE
        var insideVictimKey: Int? = null
        var insideVictimSeq = Long.MAX_VALUE

        for ((blockIdx, entry) in diskEntries) {
            if (entry.readingCount > 0 || entry.writing) continue
            val outsideWindow = blockIdx < protectMin || blockIdx > protectMax
            if (outsideWindow) {
                if (entry.lastAccessSeq < outsideVictimSeq) {
                    outsideVictimSeq = entry.lastAccessSeq
                    outsideVictimKey = blockIdx
                }
            } else if (entry.lastAccessSeq < insideVictimSeq) {
                insideVictimSeq = entry.lastAccessSeq
                insideVictimKey = blockIdx
            }
        }
        val victimKey = outsideVictimKey ?: insideVictimKey ?: return null
        val removed = diskEntries.remove(victimKey) ?: return null
        return removed.slotIndex
    }

    private fun ensureDiskChannel(): FileChannel? {
        stateLock.withLock {
            if (diskDisabled || closed) return null
            diskChannel?.let { return it }
        }
        val dir = cacheDirectory ?: return null
        val created =
            try {
                val temp = File.createTempFile("lan-stream-cache-", ".bin", dir)
                try {
                    RandomAccessFile(temp, "rw")
                } finally {
                    temp.delete()
                }
            } catch (_: IOException) {
                disableDiskTier()
                return null
            }
        stateLock.withLock {
            if (closed || diskDisabled) {
                runCatching { created.close() }
                return null
            }
            if (diskChannel != null) {
                runCatching { created.close() }
                return diskChannel
            }
            diskFile = created
            diskChannel = created.channel
            return diskChannel
        }
    }

    private fun writeToDiskSlot(
        blockIndex: Int,
        bytes: ByteArray,
        entry: DiskEntry,
    ) {
        val channel = ensureDiskChannel()
        if (channel == null) {
            stateLock.withLock {
                pendingDiskWrites.remove(blockIndex)
                if (diskEntries[blockIndex] === entry) {
                    diskEntries.remove(blockIndex)
                    freeDiskSlots.addLast(entry.slotIndex)
                }
            }
            return
        }
        try {
            val buffer = ByteBuffer.wrap(bytes)
            var fileOffset = entry.slotIndex.toLong() * BLOCK_BYTES
            while (buffer.hasRemaining()) {
                val written = channel.write(buffer, fileOffset)
                if (written <= 0) throw IOException("匿名缓存文件写入停滞")
                fileOffset += written
            }
            stateLock.withLock {
                pendingDiskWrites.remove(blockIndex)
                entry.writing = false
                entry.readingCount = (entry.readingCount - 1).coerceAtLeast(0)
            }
        } catch (_: IOException) {
            // 磁盘空间不足或写入失败时优雅熔断磁盘层，继续使用纯内存缓存保障播放不中断。
            disableDiskTier()
        }
    }

    private fun readFromDiskSlot(
        blockIndex: Int,
        entry: DiskEntry,
    ): ByteArray? =
        try {
            val channel = stateLock.withLock { diskChannel } ?: return null
            val result = ByteArray(entry.length)
            val buffer = ByteBuffer.wrap(result)
            var fileOffset = entry.slotIndex.toLong() * BLOCK_BYTES
            while (buffer.hasRemaining()) {
                val read = channel.read(buffer, fileOffset)
                if (read < 0) throw IOException("匿名缓存槽位读取提前结束")
                fileOffset += read
            }
            result
        } catch (_: IOException) {
            disableDiskTier()
            null
        } finally {
            stateLock.withLock {
                entry.readingCount = (entry.readingCount - 1).coerceAtLeast(0)
            }
        }

    private fun disableDiskTier() {
        val toClose: RandomAccessFile?
        stateLock.withLock {
            diskDisabled = true
            pendingDiskWrites.clear()
            diskEntries.clear()
            freeDiskSlots.clear()
            diskChannel = null
            toClose = diskFile
            diskFile = null
        }
        runCatching { toClose?.close() }
    }

    private fun prefetchLoop() {
        while (!stopped && !closed) {
            var nextStartBlock = -1
            var batchFutures: LinkedHashMap<Int, CompletableFuture<ByteArray>>? = null

            stateLock.withLock {
                while (!stopped && !closed) {
                    if (!prefetchEnabled || activeForegroundMisses > 0) {
                        try {
                            stateCondition.await()
                        } catch (_: InterruptedException) {
                            return
                        }
                        continue
                    }
                    val now = System.nanoTime()
                    if (prefetchBackoffUntilNs > now) {
                        try {
                            stateCondition.await(prefetchBackoffUntilNs - now, TimeUnit.NANOSECONDS)
                        } catch (_: InterruptedException) {
                            return
                        }
                        continue
                    }
                    val windowEnd = min(totalBlocks - 1, anchorBlock + effectivePrefetchBlocks - 1)
                    var missingStart = -1
                    for (b in anchorBlock..windowEnd) {
                        if (!isCachedOrInFlightLocked(b)) {
                            missingStart = b
                            break
                        }
                    }
                    if (missingStart < 0) {
                        try {
                            stateCondition.await()
                        } catch (_: InterruptedException) {
                            return
                        }
                        continue
                    }
                    val batch = LinkedHashMap<Int, CompletableFuture<ByteArray>>(PREFETCH_BATCH_BLOCKS)
                    var b = missingStart
                    while (b <= windowEnd && batch.size < PREFETCH_BATCH_BLOCKS && !isCachedOrInFlightLocked(b)) {
                        val future = CompletableFuture<ByteArray>()
                        inFlight[b] = future
                        batch[b] = future
                        b++
                    }
                    nextStartBlock = missingStart
                    batchFutures = batch
                    break
                }
            }

            if (stopped || closed || nextStartBlock < 0) return
            val batch = checkNotNull(batchFutures)
            fetchAndStoreBatch(
                startBlock = nextStartBlock,
                batchFutures = batch,
                retrySingleOnFailure = false,
            )
            // 后台投机预读遇错时不主动触发致命错误，短暂退避等待前台状态或网络恢复。
            if (batch.values.any { it.isCompletedExceptionally }) {
                stateLock.withLock {
                    prefetchBackoffUntilNs = System.nanoTime() + PREFETCH_ERROR_BACKOFF_NS
                }
            }
        }
    }

    /** 定义块粒度、默认内存/磁盘预算、常驻首尾区与并发调度参数。 */
    companion object {
        const val BLOCK_BYTES = 256 * 1024
        const val DEFAULT_MEMORY_CACHE_BYTES = 32L * 1024 * 1024
        const val DEFAULT_DISK_CACHE_BYTES = 512L * 1024 * 1024
        const val DEFAULT_PREFETCH_AHEAD_BYTES = 64L * 1024 * 1024

        private const val MIN_MEMORY_BLOCKS = 16
        private const val PINNED_HEAD_BLOCKS = 8
        private const val PINNED_TAIL_BLOCKS = 8
        private const val FOREGROUND_BATCH_BLOCKS = 2
        private const val PREFETCH_BATCH_BLOCKS = 4
        private const val WINDOW_PROTECT_BLOCKS = 256
        private const val MAX_CONCURRENT_FOREGROUND_FETCHES = 3
        private const val PREFETCH_ERROR_BACKOFF_NS = 500_000_000L
    }
}
