package com.unscientificjszhai.justplayer.player.plugin

import android.os.SharedMemory
import android.system.OsConstants
import com.unscientificjszhai.justplayer.plugin.protocol.BufferDescriptorValidator
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 描述单个共享内存缓冲槽位的生命周期状态。
 */
internal enum class BufferSlotLifecycle {
    /** 空闲，可被分配写入或等待远端产出。 */
    FREE,

    /** 正在由生产方写入数据。 */
    WRITING,

    /** 写入完毕，已就绪待消费方读取。 */
    READY,

    /** 正在由消费方读取（音频送入 AudioSink 或视频 GL 上传）。 */
    READING,
}

/**
 * 唯一标识一次共享内存槽位租约的不可变五元组。
 *
 * @property sessionToken 所属解码会话随机令牌。
 * @property poolId 所属共享内存池标识。
 * @property slotIndex 槽位下标。
 * @property generation 所属 Seek/Flush 代次编号。
 * @property leaseSeq 单调递增的租约序号。
 */
internal data class BufferSlotLease(
    val sessionToken: String,
    val poolId: Int,
    val slotIndex: Int,
    val generation: Long,
    val leaseSeq: Long,
)

/**
 * 区分宿主全局插件共享内存预算的用途分类，以便选路与替换解码器时仅计入可被同轨替换或释放的活跃播放池额度。
 */
internal enum class PluginMemoryPoolCategory {
    /** 连续音频播放会话使用的双向共享内存池。 */
    AUDIO_PLAYBACK,

    /** 连续视频播放会话使用的双向共享内存池。 */
    VIDEO_PLAYBACK,

    /** 暂停逐帧会话或其他可与连续播放池并存的非播放池用途。 */
    OTHER,
}

/**
 * 宿主全局插件共享内存预算守卫，强制所有并发插件会话的共享内存总占用不超过硬上限。
 *
 * 严格遵循阶段 0 冻结预算：常规设备上限 128 MiB，低内存设备上限 32 MiB；
 * 同时按用途分类记账活跃音频/视频连续播放池占用，供切换解码器与同轨重选时计算可回收预算。
 *
 * @param maxTotalBytes 宿主全局允许的插件共享内存总字节上限。
 */
internal class PluginMemoryBudgetGuard(
    private val maxTotalBytes: Long = STANDARD_HOST_BUDGET_BYTES,
) {
    private val lock = Any()
    private var reservedBytes: Long = 0L
    private var reservedAudioPlayback: Long = 0L
    private var reservedVideoPlayback: Long = 0L

    /** 当前已预留的总字节数。 */
    val currentReservedBytes: Long
        get() = synchronized(lock) { reservedBytes }

    /** 当前活跃音频连续播放共享池已预留的总字节数。 */
    val reservedAudioPlaybackBytes: Long
        get() = synchronized(lock) { reservedAudioPlayback }

    /** 当前活跃视频连续播放共享池已预留的总字节数。 */
    val reservedVideoPlaybackBytes: Long
        get() = synchronized(lock) { reservedVideoPlayback }

    /**
     * 检查当前剩余全局预算（加上可随同轨替换或复用而回收的 [reclaimableBytes]）是否足够容纳 [bytes] 字节
     * （不实际扣减，仅供零 IPC 选路与选项列表判定）。
     *
     * @param bytes 待预估的字节数，必须为正数。
     * @param reclaimableBytes 切换解码器或同轨重选时可安全释放或复用的已预留字节数（夹紧在 `0L..currentReservedBytes` 之间），默认为 `0L`。
     * @return 有效可用预算充足时返回真；超限或 [bytes] 非正数返回假。
     */
    fun canReserve(
        bytes: Long,
        reclaimableBytes: Long = 0L,
    ): Boolean {
        if (bytes <= 0L) return false
        return synchronized(lock) {
            val effectiveReclaimable = reclaimableBytes.coerceIn(0L, reservedBytes)
            val effectiveReserved = reservedBytes - effectiveReclaimable
            bytes <= maxTotalBytes - effectiveReserved
        }
    }

    /**
     * 尝试按 64 位无溢出检查预留 [bytes] 字节预算，并按 [category] 记入对应用途的活跃预留账目。
     *
     * @param bytes 申请字节数，必须为正数。
     * @param category 该次预留所属的共享内存池用途分类，默认 [PluginMemoryPoolCategory.OTHER]。
     * @return 预算充足并成功扣减时返回真；超限或非正数返回假。
     */
    fun tryReserve(
        bytes: Long,
        category: PluginMemoryPoolCategory = PluginMemoryPoolCategory.OTHER,
    ): Boolean {
        if (bytes <= 0L) return false
        return synchronized(lock) {
            if (bytes > maxTotalBytes - reservedBytes) {
                false
            } else {
                reservedBytes += bytes
                when (category) {
                    PluginMemoryPoolCategory.AUDIO_PLAYBACK -> reservedAudioPlayback += bytes
                    PluginMemoryPoolCategory.VIDEO_PLAYBACK -> reservedVideoPlayback += bytes
                    PluginMemoryPoolCategory.OTHER -> Unit
                }
                true
            }
        }
    }

    /**
     * 归还已释放缓冲池占用的 [bytes] 字节预算，并同步扣减 [category] 对应的活跃预留账目。
     *
     * @param bytes 归还字节数。
     * @param category 该次归还所属的共享内存池用途分类，默认 [PluginMemoryPoolCategory.OTHER]。
     */
    fun release(
        bytes: Long,
        category: PluginMemoryPoolCategory = PluginMemoryPoolCategory.OTHER,
    ) {
        if (bytes <= 0L) return
        synchronized(lock) {
            reservedBytes = (reservedBytes - bytes).coerceAtLeast(0L)
            when (category) {
                PluginMemoryPoolCategory.AUDIO_PLAYBACK ->
                    reservedAudioPlayback = (reservedAudioPlayback - bytes).coerceAtLeast(0L)

                PluginMemoryPoolCategory.VIDEO_PLAYBACK ->
                    reservedVideoPlayback = (reservedVideoPlayback - bytes).coerceAtLeast(0L)

                PluginMemoryPoolCategory.OTHER -> Unit
            }
        }
    }

    /** 声明常规设备与低内存设备的宿主全局共享内存预算硬上限常量。 */
    internal companion object {
        /** 常规设备宿主全局插件共享内存上限（128 MiB）。 */
        internal const val STANDARD_HOST_BUDGET_BYTES = 128L * 1024L * 1024L

        /** 低内存设备宿主全局插件共享内存上限（32 MiB）。 */
        internal const val LOW_RAM_HOST_BUDGET_BYTES = 32L * 1024L * 1024L
    }
}

/**
 * 纯状态机形式的共享槽位租约管理器，与底层 `SharedMemory` 解耦以便 JVM 单元测试全覆盖。
 *
 * 保证每个槽位严格按 `FREE -> WRITING -> READY -> READING -> FREE` 流转，
 * 仅接受精确匹配当前五元组 [BufferSlotLease] 的释放请求；Flush 时标记旧代次租约废弃，
 * 仅在收到 `Flush` 确认且本地消费者归还全部旧租约后才允许槽位重新复用。
 *
 * @property sessionToken 所属会话令牌。
 * @property poolId 缓冲池标识。
 * @property slotCount 槽位总数。
 * @property slotSizeBytes 单槽字节容量。
 * @param initialGeneration 初始活跃代次编号（同会话热替换输出池时继承当前会话代次）。
 */
internal class SlotLeasePoolTracker(
    val sessionToken: String,
    val poolId: Int,
    val slotCount: Int,
    val slotSizeBytes: Int,
    initialGeneration: Long = 1L,
) {
    private val lock = Any()
    private val states = Array(slotCount) { BufferSlotLifecycle.FREE }
    private val activeLeases = arrayOfNulls<BufferSlotLease>(slotCount)
    private val pendingFlushReturn = BooleanArray(slotCount)
    private val leaseCounter = AtomicLong(0L)
    private var activeGeneration: Long = initialGeneration.coerceAtLeast(1L)
    private var flushPending: Boolean = false
    private var discarded: Boolean = false
    private var cursor: Int = 0

    /** 总容量字节数（64 位安全计算）。 */
    val totalCapacityBytes: Long = slotCount.toLong() * slotSizeBytes.toLong()

    /** 当前是否已被整池废弃。 */
    val isDiscarded: Boolean
        get() = synchronized(lock) { discarded }

    /**
     * 统计当前被占用（含等待旧租约归还）的槽位数。
     *
     * @return 非 `FREE` 状态的槽位数量。
     */
    fun occupiedSlotCount(): Int = synchronized(lock) { states.count { it != BufferSlotLifecycle.FREE } }

    /**
     * 申请一个空闲槽位进入 `WRITING` 状态（用于宿主写入压缩包到输入池）。
     *
     * @param generation 当前活跃代次。
     * @return 成功时返回唯一 [BufferSlotLease]；池满、正在 Flush 或已废弃时返回空。
     */
    fun acquireForWrite(generation: Long): BufferSlotLease? =
        synchronized(lock) {
            if (discarded || flushPending || generation != activeGeneration) return null
            for (i in 0 until slotCount) {
                val idx = (cursor + i) % slotCount
                if (states[idx] == BufferSlotLifecycle.FREE && !pendingFlushReturn[idx]) {
                    val lease =
                        BufferSlotLease(
                            sessionToken = sessionToken,
                            poolId = poolId,
                            slotIndex = idx,
                            generation = generation,
                            leaseSeq = leaseCounter.incrementAndGet(),
                        )
                    states[idx] = BufferSlotLifecycle.WRITING
                    activeLeases[idx] = lease
                    cursor = (idx + 1) % slotCount
                    return lease
                }
            }
            null
        }

    /**
     * 将已写完数据的槽位从 `WRITING` 转为 `READY`（已投递给插件或等待消费）。
     *
     * @param lease 先前获取的写入租约。
     * @return 租约有效且状态转换成功时返回真。
     */
    fun markReady(lease: BufferSlotLease): Boolean =
        synchronized(lock) {
            if (discarded || !matchesActiveLeaseLocked(lease)) return false
            if (states[lease.slotIndex] != BufferSlotLifecycle.WRITING) return false
            states[lease.slotIndex] = BufferSlotLifecycle.READY
            true
        }

    /**
     * 宿主收到插件输出描述符后，为输出池登记一个由远端写入完成的 `READY -> READING` 租约。
     *
     * @param slotIndex 远端声明的槽位索引。
     * @param generation 远端声明的代次。
     * @param leaseSeq 远端声明的单调租约序号。
     * @return 校验通过且槽位可用时返回对应 [BufferSlotLease]；过期代次、重复占槽或越界时返回空。
     */
    fun registerRemoteReadyForRead(
        slotIndex: Int,
        generation: Long,
        leaseSeq: Long,
    ): BufferSlotLease? =
        synchronized(lock) {
            if (discarded || flushPending || generation != activeGeneration) return null
            if (slotIndex !in 0 until slotCount || leaseSeq <= 0L) return null
            if (states[slotIndex] != BufferSlotLifecycle.FREE || pendingFlushReturn[slotIndex]) return null
            val lease =
                BufferSlotLease(
                    sessionToken = sessionToken,
                    poolId = poolId,
                    slotIndex = slotIndex,
                    generation = generation,
                    leaseSeq = leaseSeq,
                )
            states[slotIndex] = BufferSlotLifecycle.READING
            activeLeases[slotIndex] = lease
            lease
        }

    /**
     * 按严格五元组校验归还租约并将槽位释放回 `FREE`。
     *
     * @param lease 待归还的槽位租约。
     * @return 精确匹配当前在途租约并成功释放时返回真；重复释放、伪造序号或错代归还返回假。
     */
    fun release(lease: BufferSlotLease): Boolean =
        synchronized(lock) {
            if (!matchesActiveLeaseLocked(lease)) return false
            val idx = lease.slotIndex
            states[idx] = BufferSlotLifecycle.FREE
            activeLeases[idx] = null
            pendingFlushReturn[idx] = false
            true
        }

    /**
     * 推进代次并进入 Flush 等待态：正在本地 `READING` 的旧槽位标记待归还（不得立即复用），
     * 已投递给插件的输入槽位等待 `onFlushCompleted` 确认后才解除锁定。
     *
     * @param newGeneration 必须严格大于当前活跃代次的新代次编号。
     */
    fun beginFlush(newGeneration: Long) {
        synchronized(lock) {
            if (newGeneration <= activeGeneration) return
            activeGeneration = newGeneration
            flushPending = true
            for (i in 0 until slotCount) {
                if (states[i] != BufferSlotLifecycle.FREE) {
                    pendingFlushReturn[i] = true
                }
            }
        }
    }

    /**
     * 收到插件侧首次 `onFlushCompleted(generation)` 确认后，仅回收严格早于 [confirmedGeneration]
     * 且不再由本地消费的旧代槽位并解除 Flush 阻塞；重复同代确认或非待确认态一律拒绝，绝不提前释放新代已提交槽位。
     *
     * @param confirmedGeneration 插件确认完成 Flush 的代次。
     * @return 处于待确认态且代次精确匹配时返回真；重复确认或旧代返回假。
     */
    fun completeFlush(confirmedGeneration: Long): Boolean =
        synchronized(lock) {
            if (discarded || !flushPending || confirmedGeneration != activeGeneration) return false
            flushPending = false
            for (i in 0 until slotCount) {
                val leaseGen = activeLeases[i]?.generation
                val isStaleSlot = leaseGen == null || leaseGen < confirmedGeneration
                if (isStaleSlot && states[i] != BufferSlotLifecycle.READING) {
                    states[i] = BufferSlotLifecycle.FREE
                    activeLeases[i] = null
                    pendingFlushReturn[i] = false
                }
            }
            true
        }

    /**
     * 在同会话热替换新输出跟踪器时同步会话当前代次（仅允许向前推进，绝不倒退）。
     *
     * @param generation 会话当前活跃代次编号。
     */
    fun alignGeneration(generation: Long) {
        synchronized(lock) {
            if (generation > activeGeneration) {
                activeGeneration = generation
            }
        }
    }

    /** 废弃整个缓冲池（用于超时、信任变更或隔离进程死亡），之后拒绝一切新租约。 */
    fun discard() {
        synchronized(lock) {
            discarded = true
            flushPending = false
            states.fill(BufferSlotLifecycle.FREE)
            activeLeases.fill(null)
            pendingFlushReturn.fill(false)
        }
    }

    private fun matchesActiveLeaseLocked(lease: BufferSlotLease): Boolean {
        if (lease.sessionToken != sessionToken || lease.poolId != poolId) return false
        if (lease.slotIndex !in 0 until slotCount) return false
        return activeLeases[lease.slotIndex] == lease
    }
}

/**
 * 受借用引用计数保护的单个 `SharedMemory` 内存映射托管单元。
 *
 * 在本地执行输入拷贝、OpenGL ES 纹理上传或 CPU YUV 转位图期间持有借用计数；
 * 即使并发触发远端断连关闭或输出池热替换，也会先阻断新借用并等待全部活跃本地读/写归零后
 * 才执行 `SharedMemory.unmap`、关闭 FD 与归还预算，彻底根除 Use-After-Unmap 竞态。
 *
 * @property sharedMemory 底层 Android `SharedMemory` 句柄。
 * @property mapping 宿主侧已建立的 `ByteBuffer` 映射。
 * @property reservedBytes 该映射占用的宿主全局预算字节数。
 * @property budgetGuard 宿主全局共享内存预算守卫。
 * @property poolCategory 该映射归属的共享内存池用途分类，销毁归还预算时保持分类一致。
 */
internal class PinnedSharedMemoryMapping(
    val sharedMemory: SharedMemory,
    val mapping: ByteBuffer,
    private val reservedBytes: Long,
    private val budgetGuard: PluginMemoryBudgetGuard,
    private val poolCategory: PluginMemoryPoolCategory = PluginMemoryPoolCategory.OTHER,
) {
    private val lock = Any()
    private var activeBorrows: Int = 0
    private var retired: Boolean = false
    private var destroyed: Boolean = false

    /**
     * 尝试借用当前映射并递增活跃借用计数；若已标记退役或销毁则返回空。
     *
     * @return 成功借用时返回底层映射 [ByteBuffer]，调用方须保证配对调用 [releaseBorrow]。
     */
    fun tryAcquireBorrow(): ByteBuffer? =
        synchronized(lock) {
            if (retired || destroyed) {
                null
            } else {
                activeBorrows++
                mapping
            }
        }

    /** 释放一次本地借用计数；若映射已退役且活跃借用归零，则立即安全解除映射并归还预算。 */
    fun releaseBorrow() {
        val shouldDestroy =
            synchronized(lock) {
                activeBorrows = (activeBorrows - 1).coerceAtLeast(0)
                if (retired && activeBorrows == 0 && !destroyed) {
                    destroyed = true
                    true
                } else {
                    false
                }
            }
        if (shouldDestroy) {
            destroyNow()
        }
    }

    /** 标记映射退役（立即阻断新借用）；若当前无活跃借用则立刻销毁，否则延迟至最后一次借用归还时销毁。 */
    fun retire() {
        val shouldDestroy =
            synchronized(lock) {
                retired = true
                if (activeBorrows == 0 && !destroyed) {
                    destroyed = true
                    true
                } else {
                    false
                }
            }
        if (shouldDestroy) {
            destroyNow()
        }
    }

    private fun destroyNow() {
        runCatching { SharedMemory.unmap(mapping) }
        runCatching { sharedMemory.close() }
        budgetGuard.release(reservedBytes, poolCategory)
    }
}

/**
 * 面向单次解码会话的双向 Android `SharedMemory` 池封装（绝不跨媒体复用）。
 *
 * 严格遵循安全权限降级顺序与借用引用计数生命周期：
 * - **输入池**：宿主先调用 `mapReadWrite()` 持有本地写映射，随后立即 `setProtect(OsConstants.PROT_READ)` 去掉写与执行权限，
 *   再将 [inputSharedMemory] 通过 Binder 交给隔离插件；
 * - **输出池**：宿主去掉执行权限（`PROT_READ or PROT_WRITE`）供插件写入，宿主仅保留 `mapReadOnly()` 只读映射；
 * - **借用保护**：所有输入写入、输出拷贝、GL 上传与位图转换均受 [PinnedSharedMemoryMapping] 引用计数保护，
 *   确保断连关闭或热替换绝不会在本地读写期间提前 `SharedMemory.unmap`。
 *
 * @property sessionToken 本会话随机归属令牌。
 * @property inputTracker 输入槽位租约状态机。
 * @property outputTracker 输出槽位租约状态机。
 * @property inputSharedMemory 已降权为 `PROT_READ` 的输入共享内存句柄（供传递给插件）。
 * @property outputSharedMemory 供插件写入、宿主只读的输出共享内存句柄。
 */
@Suppress("LongParameterList") // 私有构造器集中持有双向共享内存句柄、租约状态机、受引用计数保护的映射、预算守卫与用途分类。
internal class PluginSharedBufferPool private constructor(
    val sessionToken: String,
    val inputTracker: SlotLeasePoolTracker,
    @Volatile var outputTracker: SlotLeasePoolTracker,
    val inputSharedMemory: SharedMemory,
    @Volatile var outputSharedMemory: SharedMemory,
    private val inputMappingRef: PinnedSharedMemoryMapping,
    @Volatile private var outputMappingRef: PinnedSharedMemoryMapping,
    private val budgetGuard: PluginMemoryBudgetGuard,
    private val poolCategory: PluginMemoryPoolCategory,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val outputSwapLock = Any()

    /**
     * 将输入字节写入指定输入槽位（受借用引用计数与 64 位无溢出边界保护，绝不截断）。
     *
     * @param lease 通过 [SlotLeasePoolTracker.acquireForWrite] 获得的输入槽位租约。
     * @param sourceBytes 待写入压缩包或共享初始化数据字节。
     * @return 成功写入返回该槽位在共享池中的绝对字节偏移；池已关闭或槽位废弃返回 [WRITE_RESULT_POOL_CLOSED]，
     * 单包越界超限返回 [WRITE_RESULT_OUT_OF_BOUNDS]。
     */
    fun writeInputSlot(
        lease: BufferSlotLease,
        sourceBytes: ByteArray,
    ): Int {
        if (closed.get() || inputTracker.isDiscarded) return WRITE_RESULT_POOL_CLOSED
        val mapping = inputMappingRef.tryAcquireBorrow() ?: return WRITE_RESULT_POOL_CLOSED
        return try {
            val slotOffsetLong = lease.slotIndex.toLong() * inputTracker.slotSizeBytes.toLong()
            val valid =
                slotOffsetLong <= Int.MAX_VALUE.toLong() &&
                    BufferDescriptorValidator.isValidSlotRegion(
                        slotIndex = lease.slotIndex,
                        slotCount = inputTracker.slotCount,
                        slotSizeBytes = inputTracker.slotSizeBytes,
                        poolCapacityBytes = mapping.capacity(),
                        offsetInPoolBytes = slotOffsetLong.toInt(),
                        lengthBytes = sourceBytes.size,
                    )
            if (!valid) {
                WRITE_RESULT_OUT_OF_BOUNDS
            } else {
                val offset = slotOffsetLong.toInt()
                val slice = mapping.duplicate()
                slice.position(offset)
                slice.put(sourceBytes)
                offset
            }
        } finally {
            inputMappingRef.releaseBorrow()
        }
    }

    /**
     * 按宿主验证后的有界偏移与长度从只读输出映射中复制解码产出字节（全程持有映射借用计数）。
     *
     * @param slotIndex 输出槽位索引。
     * @param offsetInPoolBytes 相对输出池起点的绝对字节偏移。
     * @param lengthBytes 经宿主校验后的有效字节长度。
     * @return 拷贝出的只读字节数组；越界或已关闭返回空。
     */
    fun copyOutputSlotBytes(
        slotIndex: Int,
        offsetInPoolBytes: Int,
        lengthBytes: Int,
    ): ByteArray? =
        withPinnedOutputMapping { tracker, mapping ->
            val valid =
                BufferDescriptorValidator.isValidSlotRegion(
                    slotIndex = slotIndex,
                    slotCount = tracker.slotCount,
                    slotSizeBytes = tracker.slotSizeBytes,
                    poolCapacityBytes = mapping.capacity(),
                    offsetInPoolBytes = offsetInPoolBytes,
                    lengthBytes = lengthBytes,
                )
            if (!valid) {
                null
            } else {
                val out = ByteArray(lengthBytes)
                val slice = mapping.duplicate()
                slice.position(offsetInPoolBytes)
                slice.get(out, 0, lengthBytes)
                out
            }
        }

    /**
     * 在受借用引用计数保护的临界区内访问当前输出共享内存只读切片（专供 GL 上传与 CPU 位图转换使用）。
     *
     * 在 [block] 执行期间当前输出映射被钉住（`activeBorrows >= 1`），即使发生远端断连或热替换也不会
     * 在读取过程中提前 `SharedMemory.unmap`，待 [block] 返回后自动归还借用计数。
     *
     * @param block 接收按 `(slotIndex, offsetInPoolBytes, lengthBytes)` 安全切片函数的回调体。
     * @return [block] 的返回值；若池已关闭或退役则返回空。
     */
    fun <T> withPinnedOutputSlices(
        block: (sliceProvider: (slotIndex: Int, offsetInPoolBytes: Int, lengthBytes: Int) -> ByteBuffer?) -> T,
    ): T? =
        withPinnedOutputMapping { tracker, mapping ->
            block { slotIndex, offsetInPoolBytes, lengthBytes ->
                val valid =
                    BufferDescriptorValidator.isValidSlotRegion(
                        slotIndex = slotIndex,
                        slotCount = tracker.slotCount,
                        slotSizeBytes = tracker.slotSizeBytes,
                        poolCapacityBytes = mapping.capacity(),
                        offsetInPoolBytes = offsetInPoolBytes,
                        lengthBytes = lengthBytes,
                    )
                if (!valid) {
                    null
                } else {
                    val slice = mapping.duplicate()
                    slice.position(offsetInPoolBytes)
                    slice.limit(offsetInPoolBytes + lengthBytes)
                    slice.slice().asReadOnlyBuffer()
                }
            }
        }

    /**
     * 按宿主 64 位边界校验后的绝对偏移与长度，返回共享内存只读输出映射的无堆拷贝切片视图。
     *
     * 建议优先通过 [withPinnedOutputSlices] 在受借用引用计数保护的作用域内消费切片；本方法仅供已有同步调用兼容。
     *
     * @param slotIndex 输出槽位索引。
     * @param offsetInPoolBytes 相对输出池起点的绝对字节偏移。
     * @param lengthBytes 待切片读取的字节长度。
     * @return 位置为 `0`、限长为 [lengthBytes] 的只读 [ByteBuffer] 切片；越界或已关闭返回空。
     */
    fun sliceOutputRegionReadOnly(
        slotIndex: Int,
        offsetInPoolBytes: Int,
        lengthBytes: Int,
    ): ByteBuffer? =
        withPinnedOutputMapping { tracker, mapping ->
            val valid =
                BufferDescriptorValidator.isValidSlotRegion(
                    slotIndex = slotIndex,
                    slotCount = tracker.slotCount,
                    slotSizeBytes = tracker.slotSizeBytes,
                    poolCapacityBytes = mapping.capacity(),
                    offsetInPoolBytes = offsetInPoolBytes,
                    lengthBytes = lengthBytes,
                )
            if (!valid) {
                null
            } else {
                val slice = mapping.duplicate()
                slice.position(offsetInPoolBytes)
                slice.limit(offsetInPoolBytes + lengthBytes)
                slice.slice().asReadOnlyBuffer()
            }
        }

    private inline fun <T> withPinnedOutputMapping(
        block: (tracker: SlotLeasePoolTracker, mapping: ByteBuffer) -> T?,
    ): T? {
        val pair =
            synchronized(outputSwapLock) {
                val tracker = outputTracker
                val ref = outputMappingRef
                if (closed.get() || tracker.isDiscarded) {
                    null
                } else {
                    val mapping = ref.tryAcquireBorrow() ?: return null
                    Triple(tracker, ref, mapping)
                }
            } ?: return null
        val (tracker, ref, mapping) = pair
        return try {
            block(tracker, mapping)
        } finally {
            ref.releaseBorrow()
        }
    }

    /**
     * 同会话热替换输出共享内存池：先预留新池预算并创建新输出 `SharedMemory` 与继承 [currentGeneration] 的跟踪器，
     * 经 [installRemoteOutputPool] 同步通知隔离插件完成切换后，将旧输出映射标记退役（活跃本地读取归零后安全销毁并归还旧预算）。
     *
     * @param newSlotCount 新输出槽位数量。
     * @param newSlotSizeBytes 新输出单槽字节容量。
     * @param currentGeneration 当前会话活跃代次，新输出跟踪器必须继承该代次避免 Seek 后首帧被拒。
     * @param installRemoteOutputPool 同步向远端插件下发新输出池并在切换成功时返回真的回调。
     * @return 切换成功返回新的 [SlotLeasePoolTracker]；预算不足、远端拒绝或已关闭返回空且保持旧池不变。
     */
    @Suppress("ReturnCount") // 依次校验状态、预算、共享内存创建与远端热替换，任意阶段失败自动回滚新池。
    fun reconfigureOutputPool(
        newSlotCount: Int,
        newSlotSizeBytes: Int,
        currentGeneration: Long = 1L,
        installRemoteOutputPool: (
            newOutputPoolId: Int,
            newSlotCount: Int,
            newSlotSizeBytes: Int,
            newOutputMem: SharedMemory,
            newTracker: SlotLeasePoolTracker,
        ) -> Boolean,
    ): SlotLeasePoolTracker? {
        if (closed.get() || newSlotCount <= 0 || newSlotSizeBytes <= 0) return null
        val newOutBytesLong = newSlotCount.toLong() * newSlotSizeBytes.toLong()
        if (newOutBytesLong > Int.MAX_VALUE.toLong() || !budgetGuard.tryReserve(newOutBytesLong, poolCategory)) {
            return null
        }
        val newPoolId = poolIdGenerator.incrementAndGet().toInt()
        var newMem: SharedMemory? = null
        var newReadMap: ByteBuffer? = null
        var newMappingRef: PinnedSharedMemoryMapping? = null
        var swapped = false
        return try {
            newMem = SharedMemory.create("jp_out_$newPoolId", newOutBytesLong.toInt())
            check(newMem.setProtect(OsConstants.PROT_READ or OsConstants.PROT_WRITE)) {
                "新输出 SharedMemory 去掉执行权限失败"
            }
            newReadMap = newMem.mapReadOnly()
            newMappingRef = PinnedSharedMemoryMapping(newMem, newReadMap, newOutBytesLong, budgetGuard, poolCategory)
            val newTracker =
                SlotLeasePoolTracker(
                    sessionToken = sessionToken,
                    poolId = newPoolId,
                    slotCount = newSlotCount,
                    slotSizeBytes = newSlotSizeBytes,
                    initialGeneration = currentGeneration,
                )
            val installed =
                !closed.get() && installRemoteOutputPool(newPoolId, newSlotCount, newSlotSizeBytes, newMem, newTracker)
            if (!installed) {
                return null
            }
            val oldTracker: SlotLeasePoolTracker
            val oldRef: PinnedSharedMemoryMapping
            synchronized(outputSwapLock) {
                if (closed.get()) return null
                oldTracker = outputTracker
                oldRef = outputMappingRef
                outputTracker = newTracker
                outputSharedMemory = newMem
                outputMappingRef = newMappingRef
                swapped = true
            }
            oldTracker.discard()
            oldRef.retire()
            newTracker
        } catch (_: Throwable) {
            null
        } finally {
            if (!swapped) {
                if (newMappingRef != null) {
                    newMappingRef.retire()
                } else {
                    newReadMap?.let { runCatching { SharedMemory.unmap(it) } }
                    newMem?.let { runCatching { it.close() } }
                    budgetGuard.release(newOutBytesLong, poolCategory)
                }
            }
        }
    }

    /** 废弃缓冲池、退役双向映射（活跃本地读写归零后立即解除映射、关闭 FD 并归还预算，完全幂等）。 */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val outTrackerToClose: SlotLeasePoolTracker
        val outRefToRetire: PinnedSharedMemoryMapping
        synchronized(outputSwapLock) {
            outTrackerToClose = outputTracker
            outRefToRetire = outputMappingRef
        }
        inputTracker.discard()
        outTrackerToClose.discard()
        inputMappingRef.retire()
        outRefToRetire.retire()
    }

    /** 提供按阶段 1.3 冻结初值与全局预算安全分配双向共享内存池的工厂方法及写入状态码常量。 */
    internal companion object {
        /** 输入槽位写入因缓冲池已关闭或槽位跟踪器已废弃而中止的返回码。 */
        internal const val WRITE_RESULT_POOL_CLOSED = -2

        /** 输入槽位写入因长度或槽区间越界超限而被拒绝的返回码。 */
        internal const val WRITE_RESULT_OUT_OF_BOUNDS = -1

        private const val VIDEO_STRIDE_MARGIN_PIXELS = 128
        private val poolIdGenerator = AtomicLong(0L)

        /**
         * 为单次解码会话分配并初始化双向 `SharedMemory` 池，超出宿主预算或非法尺寸时安全返回空。
         *
         * @param sessionToken 会话随机归属令牌。
         * @param inputSlotCount 输入池槽位数。
         * @param inputSlotSizeBytes 输入池单槽字节数。
         * @param outputSlotCount 输出池槽位数。
         * @param outputSlotSizeBytes 输出池单槽字节数。
         * @param budgetGuard 宿主全局内存预算守卫。
         * @param poolCategory 该共享内存池归属的预算用途分类，默认 [PluginMemoryPoolCategory.OTHER]。
         * @return 分配成功返回 [PluginSharedBufferPool]；超预算或参数非法返回空。
         */
        @Suppress("LongParameterList") // 集中完成双池预算预留、创建、映射与输入只读降权原子化分配。
        fun allocate(
            sessionToken: String,
            inputSlotCount: Int,
            inputSlotSizeBytes: Int,
            outputSlotCount: Int,
            outputSlotSizeBytes: Int,
            budgetGuard: PluginMemoryBudgetGuard,
            poolCategory: PluginMemoryPoolCategory = PluginMemoryPoolCategory.OTHER,
        ): PluginSharedBufferPool? {
            if (inputSlotCount <= 0 || inputSlotSizeBytes <= 0 || outputSlotCount <= 0 || outputSlotSizeBytes <= 0) {
                return null
            }
            val inBytesLong = inputSlotCount.toLong() * inputSlotSizeBytes.toLong()
            val outBytesLong = outputSlotCount.toLong() * outputSlotSizeBytes.toLong()
            val totalLong = inBytesLong + outBytesLong
            val exceedsInt = inBytesLong > Int.MAX_VALUE.toLong() || outBytesLong > Int.MAX_VALUE.toLong()
            if (exceedsInt || !budgetGuard.tryReserve(totalLong, poolCategory)) {
                return null
            }
            val inPoolId = poolIdGenerator.incrementAndGet().toInt()
            val outPoolId = poolIdGenerator.incrementAndGet().toInt()
            var inMem: SharedMemory? = null
            var outMem: SharedMemory? = null
            var inWriteMap: ByteBuffer? = null
            var outReadMap: ByteBuffer? = null
            return try {
                inMem = SharedMemory.create("jp_in_$inPoolId", inBytesLong.toInt())
                // 先在宿主侧建立写映射，再立即降权为 PROT_READ（去写与执行权限）防止插件建立可写映射
                inWriteMap = inMem.mapReadWrite()
                check(inMem.setProtect(OsConstants.PROT_READ)) { "输入 SharedMemory 设置 PROT_READ 失败" }

                outMem = SharedMemory.create("jp_out_$outPoolId", outBytesLong.toInt())
                check(outMem.setProtect(OsConstants.PROT_READ or OsConstants.PROT_WRITE)) {
                    "输出 SharedMemory 去掉执行权限失败"
                }
                outReadMap = outMem.mapReadOnly()

                PluginSharedBufferPool(
                    sessionToken = sessionToken,
                    inputTracker = SlotLeasePoolTracker(sessionToken, inPoolId, inputSlotCount, inputSlotSizeBytes),
                    outputTracker = SlotLeasePoolTracker(sessionToken, outPoolId, outputSlotCount, outputSlotSizeBytes),
                    inputSharedMemory = inMem,
                    outputSharedMemory = outMem,
                    inputMappingRef = PinnedSharedMemoryMapping(inMem, inWriteMap, inBytesLong, budgetGuard, poolCategory),
                    outputMappingRef = PinnedSharedMemoryMapping(outMem, outReadMap, outBytesLong, budgetGuard, poolCategory),
                    budgetGuard = budgetGuard,
                    poolCategory = poolCategory,
                )
            } catch (_: Throwable) {
                inWriteMap?.let { runCatching { SharedMemory.unmap(it) } }
                outReadMap?.let { runCatching { SharedMemory.unmap(it) } }
                inMem?.let { runCatching { it.close() } }
                outMem?.let { runCatching { it.close() } }
                budgetGuard.release(totalLong, poolCategory)
                null
            }
        }

        /**
         * 按阶段 1.3 初值分配音频解码会话双向共享池（`8 × 64 KiB` 输入、`8 × 256 KiB` 输出，归入音频连续播放分类）。
         *
         * @param sessionToken 会话随机归属令牌。
         * @param budgetGuard 宿主全局内存预算守卫。
         * @param inputSlotBytes 可选自定义输入单槽字节数（默认 64 KiB，最大 512 KiB）。
         * @return 分配成功返回 [PluginSharedBufferPool]；超限返回空。
         */
        fun allocateAudioDefault(
            sessionToken: String,
            budgetGuard: PluginMemoryBudgetGuard,
            inputSlotBytes: Int = DecoderPluginContract.DEFAULT_AUDIO_INPUT_SLOT_BYTES,
        ): PluginSharedBufferPool? {
            if (inputSlotBytes !in 1..DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES) return null
            return allocate(
                sessionToken = sessionToken,
                inputSlotCount = DecoderPluginContract.DEFAULT_AUDIO_INPUT_SLOT_COUNT,
                inputSlotSizeBytes = inputSlotBytes,
                outputSlotCount = DecoderPluginContract.DEFAULT_AUDIO_OUTPUT_SLOT_COUNT,
                outputSlotSizeBytes = DecoderPluginContract.DEFAULT_AUDIO_OUTPUT_SLOT_BYTES,
                budgetGuard = budgetGuard,
                poolCategory = PluginMemoryPoolCategory.AUDIO_PLAYBACK,
            )
        }

        /**
         * 计算按默认视频槽位布局（含 128 像素 SIMD 行步长余量）单输出槽所需字节数。
         *
         * @param width 视频宽度像素。
         * @param height 视频高度像素。
         * @param bitDepth 视频位深（8 或 10）。
         * @return 合法单槽字节数；尺寸溢出或非法时返回空。
         */
        fun computeDefaultVideoOutputSlotBytes(
            width: Int,
            height: Int,
            bitDepth: Int,
        ): Int? {
            if (width <= 0 || height <= 0 || width > Int.MAX_VALUE - VIDEO_STRIDE_MARGIN_PIXELS) return null
            val paddedWidth = width + VIDEO_STRIDE_MARGIN_PIXELS
            return runCatching { DecoderPluginContract.computeYuv420SlotBytes(paddedWidth, height, bitDepth) }.getOrNull()
        }

        /**
         * 计算与 [allocateVideoDefault] 完全同源的默认视频双向共享内存总占用字节数（供零 IPC 路由预算检查复用）。
         *
         * @param width 视频宽度像素。
         * @param height 视频高度像素。
         * @param bitDepth 视频位深（8 或 10）。
         * @param inputSlotBytes 输入单槽字节数（默认 1 MiB）。
         * @return 双向共享池总字节数；参数非法或溢出时返回空。
         */
        fun computeDefaultVideoPoolBytes(
            width: Int,
            height: Int,
            bitDepth: Int,
            inputSlotBytes: Int = DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES,
        ): Long? {
            if (inputSlotBytes !in 1..DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES) return null
            val outSlotBytes = computeDefaultVideoOutputSlotBytes(width, height, bitDepth) ?: return null
            val inBytes = DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_COUNT.toLong() * inputSlotBytes.toLong()
            val outBytes = DecoderPluginContract.DEFAULT_VIDEO_OUTPUT_SLOT_COUNT.toLong() * outSlotBytes.toLong()
            return inBytes + outBytes
        }

        /**
         * 按阶段 1.3 初值与实际视频尺寸/位深分配视频解码会话双向共享池（默认 `4 × 1 MiB` 输入、`3` 个输出槽，含 128 像素行步长余量）。
         *
         * @param sessionToken 会话随机归属令牌。
         * @param width 视频宽度像素。
         * @param height 视频高度像素。
         * @param bitDepth 视频位深（8 或 10）。
         * @param budgetGuard 宿主全局内存预算守卫。
         * @param inputSlotBytes 可选自定义输入单槽字节数（默认 1 MiB，最大 4 MiB）。
         * @param outputSlotCount 输出槽位数量（默认 3；预算紧张或暂停逐帧会话可降至 2）。
         * @param inputSlotCount 输入槽位数量（默认 4；暂停逐帧会话可降至 2）。
         * @param isPlaybackPool 是否属于连续视频播放池；为真时归入 [PluginMemoryPoolCategory.VIDEO_PLAYBACK]，暂停逐帧等并存会话传假归入 [PluginMemoryPoolCategory.OTHER]。
         * @return 分配成功返回 [PluginSharedBufferPool]；超限返回空。
         */
        @Suppress("LongParameterList") // 聚合视频分辨率、位深、缓冲槽预算配置与用途分类。
        fun allocateVideoDefault(
            sessionToken: String,
            width: Int,
            height: Int,
            bitDepth: Int,
            budgetGuard: PluginMemoryBudgetGuard,
            inputSlotBytes: Int = DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES,
            outputSlotCount: Int = DecoderPluginContract.DEFAULT_VIDEO_OUTPUT_SLOT_COUNT,
            inputSlotCount: Int = DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_COUNT,
            isPlaybackPool: Boolean = true,
        ): PluginSharedBufferPool? {
            if (inputSlotBytes !in 1..DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES) return null
            if (outputSlotCount <= 0 || inputSlotCount <= 0) return null
            val outSlotBytes = computeDefaultVideoOutputSlotBytes(width, height, bitDepth) ?: return null
            val poolCategory =
                if (isPlaybackPool) {
                    PluginMemoryPoolCategory.VIDEO_PLAYBACK
                } else {
                    PluginMemoryPoolCategory.OTHER
                }
            return allocate(
                sessionToken = sessionToken,
                inputSlotCount = inputSlotCount,
                inputSlotSizeBytes = inputSlotBytes,
                outputSlotCount = outputSlotCount,
                outputSlotSizeBytes = outSlotBytes,
                budgetGuard = budgetGuard,
                poolCategory = poolCategory,
            )
        }
    }
}
