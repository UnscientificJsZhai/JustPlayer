package com.unscientificjszhai.justplayer.data.lan.bridge

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.util.TreeSet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val STAT_BLOCK_BYTES = 512L
private const val STOP_JOIN_TIMEOUT_MS = 250L
private const val MAX_PENDING_DISK_WRITES = 64

/**
 * 管理二级匿名临时磁盘槽位池、后台异步写盘线程、`O(log N)` 有序窗口淘汰与真实磁盘占用峰值采集。
 *
 * 匿名临时文件打开后立即 `delete()`，进程异常退出零残留；所有元数据变更与调用方共享同一把 [stateLock]，
 * 前台磁盘读取仅执行纯 `FileChannel.read`，绝不在前台线程触发同步写盘。
 *
 * @param stateLock 与 [SegmentedRemoteStreamCache] 共享的状态锁。
 * @param cacheDirectory 存放匿名临时缓存文件的目录；为空或槽位预算为零时自动禁用磁盘层。
 * @param blockBytes 单个缓存块字节数。
 * @param maxDiskSlots 允许分配的最大固定磁盘槽位数。
 */
internal class AnonymousDiskBlockStore(
    private val stateLock: ReentrantLock,
    private val cacheDirectory: File?,
    private val blockBytes: Int,
    val maxDiskSlots: Int,
) {
    /**
     * 记录二级匿名磁盘槽位池中已缓存块的位置、访问序及并发读引用计数。
     *
     * @property slotIndex 分配给该块的固定磁盘槽位下标。
     * @property length 该块实际有效字节数（尾块可能小于标准块大小）。
     * @property lastAccessSeq 最近一次访问或写入时的单调访问序号。
     * @property readingCount 当前正在从该槽位并发读取或写入磁盘的引用计数，大于零时禁止淘汰复用。
     * @property writing 标记该槽位是否正在后台异步落盘中，写入完成前读取方直接命中待写内存区。
     */
    class DiskEntry(
        val slotIndex: Int,
        val length: Int,
        var lastAccessSeq: Long,
        var readingCount: Int = 0,
        var writing: Boolean = false,
    )

    /**
     * 描述投递给后台写盘线程的单个异步落盘任务。
     *
     * @property blockIndex 缓存块号。
     * @property bytes 待写入槽位的完整块字节。
     * @property entry 对应的磁盘槽位元数据记录。
     */
    private data class DiskWriteTask(
        val blockIndex: Int,
        val bytes: ByteArray,
        val entry: DiskEntry,
    )

    private val writeCondition = stateLock.newCondition()
    private val pendingWrites = HashMap<Int, ByteArray>()
    private val writeQueue = ArrayDeque<DiskWriteTask>()
    private val entries = HashMap<Int, DiskEntry>()
    private val evictableBlocks = TreeSet<Int>()
    private val freeSlots = ArrayDeque<Int>(maxDiskSlots).apply { repeat(maxDiskSlots) { addLast(it) } }

    private var diskFile: RandomAccessFile? = null
    private var diskChannel: FileChannel? = null
    private var disabled: Boolean = cacheDirectory == null || maxDiskSlots <= 0
    private var accessSeq: Long = 0L

    /** 正在锁外读写匿名文件的操作数（须在 [stateLock] 内访问），大于零时推迟关闭文件。 */
    private var activeIoCount: Int = 0

    /** 磁盘层已熔断、但仍有读写在进行时暂存的待关闭文件，由最后一个结束的读写操作关闭。 */
    private var deferredCloseFile: RandomAccessFile? = null

    @Volatile
    private var posixIoAvailable: Boolean = true

    @Volatile
    private var closed: Boolean = false

    /** 曾达到的最大已用磁盘槽位数（须在 [stateLock] 内读取）。 */
    var peakUsedSlots: Int = 0
        private set

    /** 通过 `fstat` 采样的匿名文件真实磁盘块占用峰值，单位字节（须在 [stateLock] 内读取）。 */
    var peakActualDiskBytes: Long = 0L
        private set

    /** 当前已占用的磁盘槽位数（须在 [stateLock] 内读取）。 */
    val activeSlotCount: Int
        get() = entries.size

    /** 当前待落盘暂存内存中的块数（须在 [stateLock] 内读取）。 */
    val pendingWriteCount: Int
        get() = pendingWrites.size

    private val writerThread: Thread? =
        if (!disabled) {
            Thread(::writerLoop, "JustPlayer-StreamDiskWriter").apply {
                isDaemon = true
                start()
            }
        } else {
            null
        }

    /** 在 [stateLock] 内查询待落盘内存暂存区。 */
    fun lookupPendingLocked(blockIndex: Int): ByteArray? = pendingWrites[blockIndex]

    /** 在 [stateLock] 内判断块是否位于待落盘区或磁盘槽位中（含正在写盘）。 */
    fun containsLocked(blockIndex: Int): Boolean = blockIndex in pendingWrites || blockIndex in entries

    /** 在 [stateLock] 内判断块是否已实际驻留本地（待落盘内存或已落盘完成的槽位）。 */
    fun isLocallyCachedLocked(blockIndex: Int): Boolean =
        blockIndex in pendingWrites || entries[blockIndex]?.let { !it.writing } == true

    /**
     * 在 [stateLock] 内锁定一个已落盘槽位供前台纯读，同时将其移出可淘汰集合防止读取期间被覆盖。
     *
     * @param blockIndex 目标缓存块号。
     * @return 可读取的槽位记录；未命中、正在写盘或磁盘层已熔断时返回 `null`。
     */
    fun acquireReadEntryLocked(blockIndex: Int): DiskEntry? {
        if (disabled || diskChannel == null) return null
        val entry = entries[blockIndex] ?: return null
        if (entry.writing) return null
        entry.readingCount++
        entry.lastAccessSeq = ++accessSeq
        evictableBlocks.remove(blockIndex)
        return entry
    }

    /**
     * 在 [stateLock] 内将从一级热内存淘汰的块异步入队落盘，不执行任何阻塞磁盘 I/O。
     *
     * @param blockIndex 被淘汰的缓存块号。
     * @param bytes 块数据字节数组。
     * @param anchorBlock 当前权威播放锚点块号。
     * @param windowBackwardStart 后向保留窗口起始块号。
     * @param windowForwardEnd 前向预读窗口结束块号。
     */
    fun enqueueSpillLocked(
        blockIndex: Int,
        bytes: ByteArray,
        anchorBlock: Int,
        windowBackwardStart: Int,
        windowForwardEnd: Int,
    ) {
        if (disabled || closed) return
        val existing = entries[blockIndex]
        if (existing != null) {
            existing.lastAccessSeq = ++accessSeq
            return
        }
        if (blockIndex in pendingWrites || pendingWrites.size >= MAX_PENDING_DISK_WRITES) return
        val slot = allocateSlotLocked(anchorBlock, windowBackwardStart, windowForwardEnd) ?: return
        val entry =
            DiskEntry(
                slotIndex = slot,
                length = bytes.size,
                lastAccessSeq = ++accessSeq,
                readingCount = 1,
                writing = true,
            )
        entries[blockIndex] = entry
        if (entries.size > peakUsedSlots) {
            peakUsedSlots = entries.size
        }
        pendingWrites[blockIndex] = bytes
        writeQueue.addLast(DiskWriteTask(blockIndex, bytes, entry))
        writeCondition.signal()
    }

    /**
     * 在锁外从匿名磁盘槽位纯读块字节，并在完成后释放读引用计数重新允许淘汰。
     *
     * Android 运行时优先使用 POSIX `Os.pread` 原子位置读，彻底规避 ExoPlayer 取消高频横滑加载线程时
     * `Thread.interrupt()` 触发 Java NIO `FileChannel` 通道自毁（`ClosedByInterruptException`）导致整个磁盘层误熔断。
     *
     * @param blockIndex 目标缓存块号。
     * @param entry 已通过 [acquireReadEntryLocked] 锁定的槽位记录。
     * @return 读取到的完整块字节；磁盘读取异常熔断时返回 `null`。
     */
    fun readFromSlot(
        blockIndex: Int,
        entry: DiskEntry,
    ): ByteArray? {
        val file = stateLock.withLock { beginIoLocked() }
        try {
            if (file == null) return null
            val result = ByteArray(entry.length)
            val fileOffset = entry.slotIndex.toLong() * blockBytes.toLong()
            if (!readWithPosix(file.fd, result, fileOffset)) {
                readWithChannel(file.channel, result, fileOffset)
            }
            return result
        } catch (_: ClosedByInterruptException) {
            // JVM 回退路径下若被外部中断，不熔断磁盘层。
            return null
        } catch (_: IOException) {
            disableDiskTier()
            return null
        } finally {
            if (file != null) endIo()
            stateLock.withLock {
                entry.readingCount = (entry.readingCount - 1).coerceAtLeast(0)
                if (!disabled && entries[blockIndex] === entry && !entry.writing && entry.readingCount == 0) {
                    evictableBlocks.add(blockIndex)
                }
            }
        }
    }

    /** 采样当前匿名临时文件占用的真实磁盘字节数（优先使用 `Os.fstat`）。 */
    fun sampleActualDiskBytes(): Long {
        val currentFile = stateLock.withLock { beginIoLocked() }
        val queried =
            try {
                currentFile?.let(::queryActualAllocatedBytes) ?: 0L
            } finally {
                if (currentFile != null) endIo()
            }
        return stateLock.withLock {
            if (queried > peakActualDiskBytes) {
                peakActualDiskBytes = queried
            }
            peakActualDiskBytes
        }
    }

    /** 通知后台写盘线程尽快退出（配合取消读取使用）。 */
    fun signalStopLocked() {
        writeCondition.signalAll()
    }

    /** 中断后台写盘线程（在锁外调用）。 */
    fun interruptWriter() {
        writerThread?.interrupt()
    }

    /** 停止后台写盘线程、清空元数据并关闭匿名临时文件句柄。 */
    fun close() {
        closed = true
        stateLock.withLock { writeCondition.signalAll() }
        writerThread?.let { writer ->
            writer.interrupt()
            if (Thread.currentThread() !== writer) {
                runCatching { writer.join(STOP_JOIN_TIMEOUT_MS) }
            }
        }
        disableDiskTier()
    }

    private fun allocateSlotLocked(
        anchorBlock: Int,
        windowBackwardStart: Int,
        windowForwardEnd: Int,
    ): Int? {
        if (freeSlots.isNotEmpty()) {
            return freeSlots.removeFirst()
        }
        if (evictableBlocks.isEmpty()) return null

        val firstBlock = evictableBlocks.first()
        val lastBlock = evictableBlocks.last()
        val victimKey =
            when {
                firstBlock < windowBackwardStart && lastBlock > windowForwardEnd -> {
                    val distFirst = anchorBlock - firstBlock
                    val distLast = lastBlock - anchorBlock
                    if (distFirst >= distLast) firstBlock else lastBlock
                }
                firstBlock < windowBackwardStart -> firstBlock
                lastBlock > windowForwardEnd -> lastBlock
                firstBlock < anchorBlock -> firstBlock
                else -> lastBlock
            }

        evictableBlocks.remove(victimKey)
        return entries.remove(victimKey)?.slotIndex
    }

    private fun writerLoop() {
        while (true) {
            val task =
                stateLock.withLock {
                    while (!closed && !disabled && writeQueue.isEmpty()) {
                        try {
                            writeCondition.await()
                        } catch (_: InterruptedException) {
                            if (closed) return
                        }
                    }
                    if (closed || disabled) return
                    writeQueue.removeFirst()
                }
            writeToSlot(task.blockIndex, task.bytes, task.entry)
        }
    }

    private fun ensureChannel(): FileChannel? {
        val existing = stateLock.withLock {
            if (disabled || closed) return null
            diskChannel
        }
        if (existing != null) return existing
        val created = createDiskFile() ?: return null
        return stateLock.withLock {
            if (closed || disabled || diskChannel != null) {
                runCatching { created.close() }
                if (closed || disabled) null else diskChannel
            } else {
                diskFile = created
                created.channel.also { diskChannel = it }
            }
        }
    }

    private fun createDiskFile(): RandomAccessFile? {
        val dir = cacheDirectory ?: return null
        return try {
            val temp = File.createTempFile("lan-stream-cache-", ".bin", dir)
            try {
                RandomAccessFile(temp, "rw")
            } finally {
                temp.delete()
            }
        } catch (_: IOException) {
            disableDiskTier()
            null
        }
    }

    private fun writeToSlot(
        blockIndex: Int,
        bytes: ByteArray,
        entry: DiskEntry,
    ) {
        val file = if (ensureChannel() != null) stateLock.withLock { beginIoLocked() } else null
        if (file == null) {
            stateLock.withLock {
                pendingWrites.remove(blockIndex)
                if (entries[blockIndex] === entry) {
                    entries.remove(blockIndex)
                    evictableBlocks.remove(blockIndex)
                    freeSlots.addLast(entry.slotIndex)
                }
            }
            return
        }
        try {
            val fileOffset = entry.slotIndex.toLong() * blockBytes.toLong()
            if (!writeWithPosix(file.fd, bytes, fileOffset)) {
                writeWithChannel(file.channel, bytes, fileOffset)
            }
            val currentActual = queryActualAllocatedBytes(file)
            stateLock.withLock {
                pendingWrites.remove(blockIndex)
                entry.writing = false
                entry.readingCount = (entry.readingCount - 1).coerceAtLeast(0)
                if (entries[blockIndex] === entry && entry.readingCount == 0 && !disabled) {
                    evictableBlocks.add(blockIndex)
                }
                if (currentActual > peakActualDiskBytes) {
                    peakActualDiskBytes = currentActual
                }
            }
        } catch (_: IOException) {
            disableDiskTier()
        } finally {
            endIo()
        }
    }

    /**
     * 在 [stateLock] 内登记一次锁外文件读写，返回本次操作可使用的文件。
     *
     * 登记期间即使磁盘层熔断，文件也要等到 [endIo] 归零后才关闭，避免 fd 编号被复用后误读或误写其他文件。
     *
     * @return 可用的匿名文件；磁盘层已禁用、已关闭或尚未创建文件时返回 `null`，此时不得调用 [endIo]。
     */
    private fun beginIoLocked(): RandomAccessFile? {
        if (disabled || closed) return null
        val file = diskFile ?: return null
        activeIoCount++
        return file
    }

    /** 结束一次由 [beginIoLocked] 登记的读写；最后一个操作结束时关闭推迟关闭的文件。 */
    private fun endIo() {
        val toClose =
            stateLock.withLock {
                activeIoCount = (activeIoCount - 1).coerceAtLeast(0)
                if (activeIoCount == 0) deferredCloseFile.also { deferredCloseFile = null } else null
            }
        runCatching { toClose?.close() }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun readWithPosix(
        fd: FileDescriptor,
        dest: ByteArray,
        startOffset: Long,
    ): Boolean {
        if (!posixIoAvailable) return false
        var offset = 0
        while (offset < dest.size) {
            val n =
                try {
                    Os.pread(fd, dest, offset, dest.size - offset, startOffset + offset)
                } catch (errno: ErrnoException) {
                    if (errno.errno == OsConstants.EINTR) continue
                    throw IOException("pread 读取匿名缓存槽位失败", errno)
                } catch (_: Throwable) {
                    posixIoAvailable = false
                    return false
                }
            if (n <= 0) throw IOException("匿名缓存槽位读取提前结束")
            offset += n
        }
        return true
    }

    @Suppress("TooGenericExceptionCaught")
    private fun writeWithPosix(
        fd: FileDescriptor,
        src: ByteArray,
        startOffset: Long,
    ): Boolean {
        if (!posixIoAvailable) return false
        var offset = 0
        while (offset < src.size) {
            val n =
                try {
                    Os.pwrite(fd, src, offset, src.size - offset, startOffset + offset)
                } catch (errno: ErrnoException) {
                    if (errno.errno == OsConstants.EINTR) continue
                    throw IOException("pwrite 写入匿名缓存槽位失败", errno)
                } catch (_: Throwable) {
                    posixIoAvailable = false
                    return false
                }
            if (n <= 0) throw IOException("匿名缓存文件写入停滞")
            offset += n
        }
        return true
    }

    private fun readWithChannel(
        channel: FileChannel,
        dest: ByteArray,
        startOffset: Long,
    ) {
        val buffer = ByteBuffer.wrap(dest)
        var fileOffset = startOffset
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, fileOffset)
            if (read < 0) throw IOException("匿名缓存槽位读取提前结束")
            fileOffset += read
        }
    }

    private fun writeWithChannel(
        channel: FileChannel,
        src: ByteArray,
        startOffset: Long,
    ) {
        val buffer = ByteBuffer.wrap(src)
        var fileOffset = startOffset
        while (buffer.hasRemaining()) {
            val written = channel.write(buffer, fileOffset)
            if (written <= 0) throw IOException("匿名缓存文件写入停滞")
            fileOffset += written
        }
    }

    private fun disableDiskTier() {
        var toClose: RandomAccessFile?
        stateLock.withLock {
            disabled = true
            pendingWrites.clear()
            writeQueue.clear()
            entries.clear()
            evictableBlocks.clear()
            freeSlots.clear()
            diskChannel = null
            toClose = diskFile
            diskFile = null
            if (activeIoCount > 0 && toClose != null) {
                // 仍有锁外读写在使用该 fd，交给最后一个结束的操作关闭。
                deferredCloseFile = toClose
                toClose = null
            }
            writeCondition.signalAll()
        }
        runCatching { toClose?.close() }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun queryActualAllocatedBytes(file: RandomAccessFile): Long =
        try {
            Os.fstat(file.fd).st_blocks * STAT_BLOCK_BYTES
        } catch (_: Throwable) {
            0L
        }
}
