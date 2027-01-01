package com.unscientificjszhai.justplayer.player.plugin

import com.unscientificjszhai.justplayer.plugin.protocol.BufferDescriptorValidator
import com.unscientificjszhai.justplayer.plugin.protocol.DecodedFormatInfo
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderSessionConfig
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderCallback
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderSession
import com.unscientificjszhai.justplayer.plugin.protocol.InitDataSegmentCodec
import com.unscientificjszhai.justplayer.plugin.protocol.InputBufferDescriptor
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import java.io.Closeable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 阶段 1.3 定义的解码器插件会话生命周期状态。
 */
internal enum class PluginSessionState {
    /** 新建尚未配置。 */
    NEW,

    /** 已完成缓冲池与配置准备，准备进入运行态。 */
    CONFIGURED,

    /** 正常运行中，接受输入提交与异步输出消费。 */
    RUNNING,

    /** 已发送排空指令，等待延迟帧全部产出及单次 EOS。 */
    DRAINING,

    /** 已收到当前代次 EOS，可通过 Flush 回到 RUNNING 或关闭。 */
    ENDED,

    /** 已不可逆终止关闭，拒绝一切后续操作。 */
    CLOSED,
}

/**
 * 区分当前会话的阻塞与进展分类（工作包 1.3 要求区分无输入、暂停、主动背压与真实无进展）。
 */
internal enum class PluginProgressDiagnosis {
    /** 正常推进中。 */
    ACTIVE,

    /** 暂无在途输入包等待输出。 */
    NO_PENDING_INPUT,

    /** 宿主当前处于暂停状态，暂停推进无进展计时。 */
    PAUSED,

    /** 输出槽位已被宿主消费端全部占满，处于主动背压状态。 */
    CONSUMER_BACKPRESSURE,

    /** 存在在途输入且输出槽位有空余，但超过无进展超时阈值仍无任何产出。 */
    STALLED_TIMEOUT,
}

/**
 * 宿主提交输入压缩包的结果状态。
 */
internal enum class PluginSubmitOutcome {
    /** 输入已成功写入共享内存并异步提交至插件。 */
    SUBMITTED,

    /** 输入槽位全满或正在等待 Flush 确认，调用方应稍后重试。 */
    TRY_AGAIN_LATER,

    /** 单包超过协商最大字节上限（禁止截断，明确报错）。 */
    PACKET_TOO_LARGE,

    /** 会话处于非法状态或已关闭。 */
    INVALID_STATE,
}

/**
 * 宿主从异步串行队列取出的已通过边界、代次与租约校验的解码产出事件。
 */
internal sealed interface PluginSessionEvent {
    /**
     * 解码输出格式确认或变化通知。
     *
     * @property generation 所属代次。
     * @property formatInfo 不可变格式元数据。
     */
    data class FormatChanged(
        val generation: Long,
        val formatInfo: DecodedFormatInfo,
    ) : PluginSessionEvent

    /**
     * 解码输出帧/音频块已就绪，宿主消费完毕后必须归还 [lease]。
     *
     * @property descriptor 已通过 64 位池边界校验的输出描述符副本。
     * @property lease 对应的唯一输出槽位租约。
     */
    data class OutputAvailable(
        val descriptor: OutputBufferDescriptor,
        val lease: BufferSlotLease,
    ) : PluginSessionEvent

    /**
     * 对应代次的 Flush 已被插件确认完成。
     *
     * @property generation 已完成 Flush 的代次编号。
     */
    data class FlushCompleted(
        val generation: Long,
    ) : PluginSessionEvent

    /**
     * 对应代次流尾排空完成（单代次最多通知一次）。
     *
     * @property generation 完成排空的代次编号。
     * @property totalFrames 插件上报累计产出帧数。
     */
    data class EndOfStream(
        val generation: Long,
        val totalFrames: Long,
    ) : PluginSessionEvent

    /**
     * 发生可分类插件错误或远端死亡终止事件。
     *
     * @property generation 发生错误时的代次编号。
     * @property errorCode 错误码。
     * @property message 脱敏错误说明。
     */
    data class Error(
        val generation: Long,
        val errorCode: Int,
        val message: String,
    ) : PluginSessionEvent
}

/**
 * 记录会话首次进入 `CLOSED` 态时原子锁定的不可变终止快照（First-Termination Wins）。
 *
 * @property generation 首次终止发生时的活跃代次编号。
 * @property errorCode 首次终止关联的协议错误码（宿主主动断开或关闭会话时为 `ERROR_UNAUTHORIZED_CALLER`）。
 * @property reason 首次终止的受控脱敏原因标识。
 */
internal data class PluginSessionTermination(
    val generation: Long,
    val errorCode: Int,
    val reason: String,
) {
    /**
     * 将协议错误码映射为宿主插件故障统计分类。
     *
     * @return 对应的 [PluginFailureCategory]（格式不支持、宿主主动停止/卸载良性关闭，或崩溃超时）。
     */
    fun toFailureCategory(): PluginFailureCategory =
        when (errorCode) {
            DecoderPluginContract.ERROR_UNSUPPORTED_FORMAT -> PluginFailureCategory.UNSUPPORTED_FORMAT
            DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER -> PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL
            else -> PluginFailureCategory.CRASH_OR_TIMEOUT
        }
}

/**
 * 纯状态与安全门控核心，封装阶段 1.3 的会话状态迁移、代次隔离、防重复 EOS、
 * 槽位租约跟踪、无进展诊断与幂等单次终止逻辑。
 *
 * @property sessionToken 本会话随机归属校验令牌。
 * @property inputTracker 输入共享池租约状态机。
 * @property outputTracker 输出共享池租约状态机。
 * @property stallTimeoutMs 真实无进展超时阈值（毫秒，阶段 0 冻结值 2,000 ms）。
 * @param clockMs 可注入单调毫秒时钟，便于 JVM 单测确定性验证超时。
 * @param onTerminated 会话首次进入 `CLOSED` 时精确触发一次的终止回调。
 */
@Suppress("TooManyFunctions") // 单一职责收敛会话 6 态流转、Flush/Drain/EOS 与无进展诊断，保持状态锁内聚。
internal class PluginSessionStateMachine(
    val sessionToken: String,
    val inputTracker: SlotLeasePoolTracker,
    outputTracker: SlotLeasePoolTracker,
    val stallTimeoutMs: Long = DEFAULT_STALL_TIMEOUT_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val onTerminated: (String) -> Unit = {},
) {
    private val lock = Any()

    /** 当前活跃的输出共享池租约状态机（支持同会话输出池热替换）。 */
    @Volatile
    var outputTracker: SlotLeasePoolTracker = outputTracker
        private set

    /**
     * 在同会话输出共享池扩容热替换期间原子切换到新的输出租约状态机，强制同步当前会话代次并更新最近进展时间。
     *
     * @param newOutputTracker 已分配并完成远端绑定的新输出槽位状态机。
     */
    fun replaceOutputTracker(newOutputTracker: SlotLeasePoolTracker) {
        synchronized(lock) {
            if (state == PluginSessionState.CLOSED) return
            newOutputTracker.alignGeneration(currentGeneration)
            outputTracker = newOutputTracker
            lastProgressMs = clockMs()
        }
    }
    private val terminationFired = AtomicBoolean(false)
    private var state: PluginSessionState = PluginSessionState.NEW
    private var termination: PluginSessionTermination? = null
    private var currentGeneration: Long = 1L
    private var paused: Boolean = false
    private var pendingInputsInFlight: Int = 0
    private var awaitingFlushGeneration: Long? = null
    private var flushStartedAtMs: Long = 0L
    private var lastProgressMs: Long = clockMs()
    private var eosReceivedGeneration: Long = -1L
    private var staleDroppedCount: Long = 0L
    private var invalidDescriptorRejectedCount: Long = 0L

    /** 当前会话生命周期状态。 */
    val currentState: PluginSessionState
        get() = synchronized(lock) { state }

    /** 会话首次进入 `CLOSED` 时原子锁定的终止快照；尚未关闭时为空。 */
    val terminationInfo: PluginSessionTermination?
        get() = synchronized(lock) { termination }

    /** 当前活跃 Seek/Flush 代次编号。 */
    val activeGeneration: Long
        get() = synchronized(lock) { currentGeneration }

    /** 累计被拦截丢弃的旧代次/异令牌迟到回调次数。 */
    val staleCallbacksDropped: Long
        get() = synchronized(lock) { staleDroppedCount }

    /** 累计被拒绝的非法描述符次数（越界、溢出、伪造序号等）。 */
    val invalidDescriptorsRejected: Long
        get() = synchronized(lock) { invalidDescriptorRejectedCount }

    /**
     * 将状态由 `NEW` 推进到 `CONFIGURED`。
     *
     * @return 当前处于 `NEW` 并成功迁移时返回真，否则返回假。
     */
    fun markConfigured(): Boolean =
        synchronized(lock) {
            if (state != PluginSessionState.NEW) return false
            state = PluginSessionState.CONFIGURED
            true
        }

    /**
     * 将状态由 `CONFIGURED` 推进到 `RUNNING`。
     *
     * @return 当前处于 `CONFIGURED` 并成功迁移时返回真，否则返回假。
     */
    fun markRunning(): Boolean =
        synchronized(lock) {
            if (state != PluginSessionState.CONFIGURED) return false
            state = PluginSessionState.RUNNING
            lastProgressMs = clockMs()
            true
        }

    /**
     * 设置宿主当前是否处于暂停状态（暂停期间不触发无进展超时）。
     *
     * @param isPaused 为真表示暂停。
     */
    fun setPaused(isPaused: Boolean) {
        synchronized(lock) {
            paused = isPaused
            if (!isPaused) lastProgressMs = clockMs()
        }
    }

    /**
     * 尝试申请一个输入槽位租约，进入发送准备态。
     *
     * @return 成功时返回租约；状态非 `RUNNING`、正在 Flush 或输入槽满时返回空。
     */
    fun tryAcquireInputLease(): BufferSlotLease? =
        synchronized(lock) {
            if (state != PluginSessionState.RUNNING) return null
            inputTracker.acquireForWrite(currentGeneration)
        }

    /**
     * 标记已写入共享内存的输入槽位提交成功并增加在途输入计数。
     *
     * @param lease 对应的输入槽位租约。
     * @return 状态合法并登记成功时返回真。
     */
    fun markInputSubmitted(lease: BufferSlotLease): Boolean =
        synchronized(lock) {
            if (state != PluginSessionState.RUNNING || !inputTracker.markReady(lease)) return false
            pendingInputsInFlight++
            if (pendingInputsInFlight == 1) {
                lastProgressMs = clockMs()
            }
            true
        }

    /**
     * 处理插件回报的输入已消费通知并回收输入槽位租约。
     *
     * @param callbackToken 回调携带的会话令牌。
     * @param poolId 输入池标识。
     * @param slotIndex 输入槽位索引。
     * @param generation 回调携带代次。
     * @param leaseSeq 回调携带租约序号。
     * @return 归属且租约匹配成功回收返回真；旧代或非法返回假。
     */
    fun handleInputConsumed(
        callbackToken: String,
        poolId: Int,
        slotIndex: Int,
        generation: Long,
        leaseSeq: Long,
    ): Boolean =
        synchronized(lock) {
            if (state == PluginSessionState.CLOSED || callbackToken != sessionToken || generation != currentGeneration) {
                staleDroppedCount++
                return false
            }
            val lease = BufferSlotLease(sessionToken, poolId, slotIndex, generation, leaseSeq)
            val released = inputTracker.release(lease)
            if (released) {
                pendingInputsInFlight = (pendingInputsInFlight - 1).coerceAtLeast(0)
                lastProgressMs = clockMs()
            } else {
                invalidDescriptorRejectedCount++
            }
            released
        }

    /**
     * 校验并登记插件回传的输出描述符，生成可供宿主安全消费的 [PluginSessionEvent.OutputAvailable]。
     *
     * @param callbackToken 回调携带的会话令牌。
     * @param descriptor 远端传回的输出描述符。
     * @return 校验全部通过时返回就绪事件；任何越界、溢出、旧代或非法槽位均返回空并记数。
     */
    fun handleOutputReady(
        callbackToken: String,
        descriptor: OutputBufferDescriptor,
    ): PluginSessionEvent.OutputAvailable? =
        synchronized(lock) {
            val active = state == PluginSessionState.RUNNING || state == PluginSessionState.DRAINING
            if (!active || callbackToken != sessionToken || descriptor.generation != currentGeneration) {
                staleDroppedCount++
                return null
            }
            val validBounds =
                descriptor.poolId == outputTracker.poolId &&
                    BufferDescriptorValidator.isValidSlotRegion(
                        slotIndex = descriptor.slotIndex,
                        slotCount = outputTracker.slotCount,
                        slotSizeBytes = outputTracker.slotSizeBytes,
                        poolCapacityBytes = outputTracker.totalCapacityBytes.toInt(),
                        offsetInPoolBytes = descriptor.offsetBytes,
                        lengthBytes = descriptor.lengthBytes,
                    )
            if (!validBounds) {
                invalidDescriptorRejectedCount++
                return null
            }
            val lease =
                outputTracker.registerRemoteReadyForRead(
                    slotIndex = descriptor.slotIndex,
                    generation = descriptor.generation,
                    leaseSeq = descriptor.leaseSeq,
                )
            if (lease == null) {
                invalidDescriptorRejectedCount++
                return null
            }
            lastProgressMs = clockMs()
            PluginSessionEvent.OutputAvailable(descriptor = descriptor.copy(), lease = lease)
        }

    /**
     * 宿主消费完输出槽后归还本地租约（验证五元组防止活跃态重复释放或错代释放）。
     *
     * 若会话已进入 `CLOSED` 或输出池已废弃（如用户主动禁用插件、卸载或远端断连触发的并发终止），
     * 此时播放线程对已持有历史合法租约的延迟释放属于本地生命周期清理，静默返回假且**绝不**累加
     * [invalidDescriptorsRejected]；仅活跃会话中的重复释放、错池或错代归还才计为非法描述符。
     *
     * @param lease 先前收到的输出槽位租约。
     * @return 活跃态下校验通过并归还返回真；已终止清理或活跃态重复/错代返回假。
     */
    fun releaseOutputLease(lease: BufferSlotLease): Boolean =
        synchronized(lock) {
            if (state == PluginSessionState.CLOSED || outputTracker.isDiscarded) {
                return false
            }
            val ok = outputTracker.release(lease)
            if (ok) {
                lastProgressMs = clockMs()
            } else {
                invalidDescriptorRejectedCount++
            }
            ok
        }

    /**
     * 触发 Flush 并单调递增代次（允许在 `RUNNING`、`DRAINING`、`ENDED` 下调用），同时启动待确认控制请求超时计时。
     *
     * @return 推进后的新代次编号；已关闭或未运行时返回 `-1L`。
     */
    fun beginFlush(): Long =
        synchronized(lock) {
            val allowed =
                state == PluginSessionState.RUNNING ||
                    state == PluginSessionState.DRAINING ||
                    state == PluginSessionState.ENDED
            if (!allowed) return -1L
            currentGeneration++
            state = PluginSessionState.RUNNING
            pendingInputsInFlight = 0
            eosReceivedGeneration = -1L
            awaitingFlushGeneration = currentGeneration
            val now = clockMs()
            flushStartedAtMs = now
            inputTracker.beginFlush(currentGeneration)
            outputTracker.beginFlush(currentGeneration)
            lastProgressMs = now
            currentGeneration
        }

    /**
     * 处理插件回传的 `onFlushCompleted` 确认，同一代仅接受首次确认并仅回收严格早于新代次的旧输入槽位，
     * 重复同代确认或旧代确认直接忽略并计入过期丢弃，绝不提前释放新代已提交未消费的输入槽。
     *
     * @param callbackToken 回调携带的会话令牌。
     * @param generation 确认完成 Flush 的代次。
     * @return 首次匹配待确认代次时返回 [PluginSessionEvent.FlushCompleted]，否则丢弃返回空。
     */
    fun handleFlushCompleted(
        callbackToken: String,
        generation: Long,
    ): PluginSessionEvent.FlushCompleted? =
        synchronized(lock) {
            if (state == PluginSessionState.CLOSED ||
                callbackToken != sessionToken ||
                generation != currentGeneration ||
                awaitingFlushGeneration != generation
            ) {
                staleDroppedCount++
                return null
            }
            awaitingFlushGeneration = null
            flushStartedAtMs = 0L
            inputTracker.completeFlush(generation)
            outputTracker.completeFlush(generation)
            lastProgressMs = clockMs()
            PluginSessionEvent.FlushCompleted(generation)
        }

    /**
     * 请求进入排空态 `DRAINING`。
     *
     * @return 成功进入排空态时返回当前代次编号；状态不允许时返回 `-1L`。
     */
    fun beginDrain(): Long =
        synchronized(lock) {
            if (state != PluginSessionState.RUNNING) return -1L
            state = PluginSessionState.DRAINING
            lastProgressMs = clockMs()
            currentGeneration
        }

    /**
     * 校验并接纳插件回传的格式变更通知（关闭态、旧代次或异令牌回调一律丢弃并计入 [staleCallbacksDropped]）。
     *
     * @param callbackToken 回调携带的会话令牌。
     * @param generation 回调携带的代次编号。
     * @param formatInfo 不可变格式元数据。
     * @return 校验通过返回 [PluginSessionEvent.FormatChanged]；过期或已关闭返回空。
     */
    fun handleFormatChanged(
        callbackToken: String,
        generation: Long,
        formatInfo: DecodedFormatInfo?,
    ): PluginSessionEvent.FormatChanged? =
        synchronized(lock) {
            if (state == PluginSessionState.CLOSED ||
                callbackToken != sessionToken ||
                generation != currentGeneration ||
                formatInfo == null
            ) {
                staleDroppedCount++
                return null
            }
            lastProgressMs = clockMs()
            PluginSessionEvent.FormatChanged(generation, formatInfo)
        }

    /**
     * 校验并接纳插件回传的可分类错误通知（关闭态、旧代次或异令牌回调一律丢弃并计入 [staleCallbacksDropped]）。
     *
     * @param callbackToken 回调携带的会话令牌。
     * @param generation 回调携带的代次编号。
     * @param errorCode 插件上报错误码。
     * @param message 脱敏错误说明。
     * @return 校验通过返回 [PluginSessionEvent.Error]；过期或已关闭返回空。
     */
    fun handleRemoteError(
        callbackToken: String,
        generation: Long,
        errorCode: Int,
        message: String,
    ): PluginSessionEvent.Error? =
        synchronized(lock) {
            if (state == PluginSessionState.CLOSED ||
                callbackToken != sessionToken ||
                generation != currentGeneration
            ) {
                staleDroppedCount++
                return null
            }
            PluginSessionEvent.Error(generation, errorCode, message)
        }

    /**
     * 处理插件回传的 `onEndOfStream` 通知（保证单代次最多通知一次）。
     *
     * @param callbackToken 回调携带的会话令牌。
     * @param generation 回调携带代次。
     * @param totalFrames 累计产出帧数。
     * @return 首次合法 EOS 返回 [PluginSessionEvent.EndOfStream]，重复或过期返回空。
     */
    fun handleEndOfStream(
        callbackToken: String,
        generation: Long,
        totalFrames: Long,
    ): PluginSessionEvent.EndOfStream? =
        synchronized(lock) {
            val validState = state == PluginSessionState.RUNNING || state == PluginSessionState.DRAINING
            if (!validState || callbackToken != sessionToken || generation != currentGeneration) {
                staleDroppedCount++
                return null
            }
            if (eosReceivedGeneration == generation) {
                staleDroppedCount++
                return null
            }
            eosReceivedGeneration = generation
            state = PluginSessionState.ENDED
            pendingInputsInFlight = 0
            lastProgressMs = clockMs()
            PluginSessionEvent.EndOfStream(generation, totalFrames.coerceAtLeast(0L))
        }

    /**
     * 诊断当前会话的推进状态，精确区分无输入、暂停、消费端满槽背压、待确认 Flush 控制超时与真实解码无进展超时。
     *
     * @return 当前 [PluginProgressDiagnosis] 诊断结果。
     */
    @Suppress("ReturnCount") // 按状态优先级依次判定待确认 Flush 超时、暂停、消费背压与在途解码超时。
    fun diagnoseProgress(): PluginProgressDiagnosis =
        synchronized(lock) {
            if (state != PluginSessionState.RUNNING && state != PluginSessionState.DRAINING) {
                return PluginProgressDiagnosis.NO_PENDING_INPUT
            }
            if (awaitingFlushGeneration != null) {
                val flushElapsed = clockMs() - flushStartedAtMs
                return if (flushElapsed >= stallTimeoutMs) {
                    PluginProgressDiagnosis.STALLED_TIMEOUT
                } else {
                    PluginProgressDiagnosis.ACTIVE
                }
            }
            if (paused) return PluginProgressDiagnosis.PAUSED
            if (outputTracker.occupiedSlotCount() >= outputTracker.slotCount) {
                return PluginProgressDiagnosis.CONSUMER_BACKPRESSURE
            }
            val waitingForPlugin = pendingInputsInFlight > 0 || state == PluginSessionState.DRAINING
            if (!waitingForPlugin) return PluginProgressDiagnosis.NO_PENDING_INPUT
            val elapsed = clockMs() - lastProgressMs
            if (elapsed >= stallTimeoutMs) {
                PluginProgressDiagnosis.STALLED_TIMEOUT
            } else {
                PluginProgressDiagnosis.ACTIVE
            }
        }

    /**
     * 幂等终止会话、原子锁定首次终止原因、废弃输入/输出租约池并确保 [onTerminated] 仅触发一次。
     *
     * @param reason 终止原因说明。
     * @param errorCode 关联协议错误码（宿主主动关闭原因默认映射为 `ERROR_UNAUTHORIZED_CALLER`，其余为 `ERROR_DECODER_INTERNAL`）。
     * @return 本次调用完成了首次终止则返回真；已处于 `CLOSED` 则返回假。
     */
    fun terminateOnce(
        reason: String,
        errorCode: Int = defaultTerminationErrorCode(reason),
    ): Boolean {
        val isFirst =
            synchronized(lock) {
                val first = termination == null
                if (first) {
                    termination =
                        PluginSessionTermination(
                            generation = currentGeneration,
                            errorCode = errorCode,
                            reason = reason,
                        )
                }
                state = PluginSessionState.CLOSED
                pendingInputsInFlight = 0
                awaitingFlushGeneration = null
                flushStartedAtMs = 0L
                inputTracker.discard()
                outputTracker.discard()
                first
            }
        if (isFirst && terminationFired.compareAndSet(false, true)) {
            onTerminated(reason)
            return true
        }
        return false
    }

    /** 声明阶段 0 冻结的无进展超时阈值常量（2,000 ms）与默认终止错误码映射。 */
    internal companion object {
        internal const val DEFAULT_STALL_TIMEOUT_MS = 2_000L

        private val HOST_INITIATED_CLOSE_REASONS =
            setOf(
                "plugin_connection_closed",
                "plugin_pause_connection_closed",
                "closed_by_host",
                "closed",
                "normal_close",
            )

        /**
         * 为未显式传入错误码的终止原因推断默认协议错误码。
         *
         * @param reason 终止原因标识。
         * @return 宿主侧主动关闭原因返回 `ERROR_UNAUTHORIZED_CALLER`，其余返回 `ERROR_DECODER_INTERNAL`。
         */
        internal fun defaultTerminationErrorCode(reason: String): Int =
            if (reason in HOST_INITIATED_CLOSE_REASONS) {
                DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER
            } else {
                DecoderPluginContract.ERROR_DECODER_INTERNAL
            }
    }
}

/**
 * 宿主侧单条隔离解码会话客户端，组合 [PluginSharedBufferPool]、[PluginSessionStateMachine]
 * 与 [IDecoderSession] 代理，实现 `oneway` 回调串行队列与超 8 KiB 初始化数据共享内存直传。
 *
 * @property sessionToken 会话随机归属令牌。
 * @property pool 本会话独占的双向共享内存池（终止时废弃且绝不跨媒体复用）。
 * @property stateMachine 本会话状态机与租约校验器。
 */
internal class PluginDecoderSessionClient private constructor(
    val pool: PluginSharedBufferPool,
    val stateMachine: PluginSessionStateMachine,
    private val remoteSession: IDecoderSession,
    private val maxInputPacketBytes: Int,
    private val eventQueue: LinkedBlockingQueue<PluginSessionEvent>,
    private val eventQueueLock: Any,
    private val onCloseHook: () -> Unit,
) : Closeable {
    /** 本会话随机归属令牌（与共享缓冲池保持同源）。 */
    val sessionToken: String
        get() = pool.sessionToken

    private val closed = AtomicBoolean(false)

    /** 当前会话客户端是否已进入关闭态。 */
    val isClosed: Boolean
        get() = closed.get()

    /**
     * 同步将单个压缩包写入输入共享池并异步提交给隔离插件。
     *
     * @param packetBytes 压缩包原始字节数组。
     * @param ptsUs 呈现时间戳，单位微秒。
     * @param flags 样本标志位。
     * @return [PluginSubmitOutcome] 提交结果（超限明确返回 `PACKET_TOO_LARGE`，槽满返回 `TRY_AGAIN_LATER`）。
     */
    @Suppress("ReturnCount") // 按状态、尺寸、输入槽租约、共享内存写入与远端异步提交分阶段早返回。
    fun submitInputPacket(
        packetBytes: ByteArray,
        ptsUs: Long,
        flags: Int = 0,
    ): PluginSubmitOutcome {
        if (closed.get() || stateMachine.currentState != PluginSessionState.RUNNING) {
            return PluginSubmitOutcome.INVALID_STATE
        }
        if (packetBytes.size > maxInputPacketBytes || packetBytes.size > pool.inputTracker.slotSizeBytes) {
            return PluginSubmitOutcome.PACKET_TOO_LARGE
        }
        val lease = stateMachine.tryAcquireInputLease()
        if (lease == null) {
            return if (
                closed.get() ||
                stateMachine.currentState != PluginSessionState.RUNNING ||
                pool.inputTracker.isDiscarded
            ) {
                PluginSubmitOutcome.INVALID_STATE
            } else {
                PluginSubmitOutcome.TRY_AGAIN_LATER
            }
        }
        val absOffset = pool.writeInputSlot(lease, packetBytes)
        if (absOffset < 0) {
            pool.inputTracker.release(lease)
            return if (
                absOffset == PluginSharedBufferPool.WRITE_RESULT_POOL_CLOSED ||
                closed.get() ||
                stateMachine.currentState != PluginSessionState.RUNNING
            ) {
                PluginSubmitOutcome.INVALID_STATE
            } else {
                PluginSubmitOutcome.PACKET_TOO_LARGE
            }
        }
        if (closed.get() || !stateMachine.markInputSubmitted(lease)) {
            pool.inputTracker.release(lease)
            return PluginSubmitOutcome.INVALID_STATE
        }
        val descriptor =
            InputBufferDescriptor(
                poolId = lease.poolId,
                slotIndex = lease.slotIndex,
                offsetBytes = absOffset,
                lengthBytes = packetBytes.size,
                ptsUs = ptsUs,
                flags = flags,
                generation = lease.generation,
                leaseSeq = lease.leaseSeq,
            )
        val sent = !closed.get() && runCatching { remoteSession.submitInput(descriptor) }.isSuccess
        if (!sent) {
            terminateWithError("remote_submit_failed", DecoderPluginContract.ERROR_DECODER_INTERNAL)
            return PluginSubmitOutcome.INVALID_STATE
        }
        return PluginSubmitOutcome.SUBMITTED
    }

    /**
     * 消费并归还指定输出槽位租约，通知插件侧释放该槽位。
     *
     * @param lease 先前从 [PluginSessionEvent.OutputAvailable] 获取的租约。
     * @return 租约校验通过并归还时返回真。
     */
    fun releaseOutput(lease: BufferSlotLease): Boolean {
        if (!stateMachine.releaseOutputLease(lease)) return false
        if (!closed.get()) {
            runCatching {
                remoteSession.releaseOutput(lease.poolId, lease.slotIndex, lease.generation, lease.leaseSeq)
            }
        }
        return true
    }

    /**
     * 同会话热替换视频输出共享内存池（用于运行期分辨率增大或非紧密步长超限时保留底层解码上下文与暂存关键帧）。
     *
     * 先在 [eventQueueLock] 内排空归还队列中所有旧输出池的未消费租约，再分配新输出池并通过同步 IPC
     * 通知隔离插件切换映射；切换成功后旧池映射即刻销毁且后续任何旧 `outputPoolId` 回调自动丢弃。
     *
     * @param width 新视频宽度像素。
     * @param height 新视频高度像素。
     * @param bitDepth 视频像素位深（阶段 4 为 `8`）。
     * @param requiredSlotBytes 插件上报的最小所需单槽字节数（含非紧密步长），`0` 表示按默认含余量公式计算。
     * @return 同会话热替换成功返回真；插件不支持、预算不足或已关闭返回假。
     */
    fun reconfigureOutputPool(
        width: Int,
        height: Int,
        bitDepth: Int,
        requiredSlotBytes: Int = 0,
    ): Boolean {
        if (closed.get()) return false
        val defaultSlotBytes = PluginSharedBufferPool.computeDefaultVideoOutputSlotBytes(width, height, bitDepth) ?: return false
        val targetSlotBytes = maxOf(defaultSlotBytes, requiredSlotBytes)
        val targetSlotCount = DecoderPluginContract.DEFAULT_VIDEO_OUTPUT_SLOT_COUNT
        val oldPoolId = pool.outputTracker.poolId
        // 先在队列锁内排空并本地释放旧输出池的所有挂起租约，随后在锁外向远端补发 releaseOutput 避免旧池满槽背压卡死重配
        val releasedOldLeases = mutableListOf<BufferSlotLease>()
        synchronized(eventQueueLock) {
            val retained = mutableListOf<PluginSessionEvent>()
            val drained = mutableListOf<PluginSessionEvent>()
            eventQueue.drainTo(drained)
            for (event in drained) {
                if (event is PluginSessionEvent.OutputAvailable && event.lease.poolId == oldPoolId) {
                    if (stateMachine.releaseOutputLease(event.lease)) {
                        releasedOldLeases += event.lease
                    }
                } else {
                    retained += event
                }
            }
            retained.forEach(eventQueue::offer)
        }
        releasedOldLeases.forEach {
            runCatching {
                remoteSession.releaseOutput(it.poolId, it.slotIndex, it.generation, it.leaseSeq)
            }
        }
        val currentGen = stateMachine.activeGeneration
        val replaced =
            pool.reconfigureOutputPool(
                newSlotCount = targetSlotCount,
                newSlotSizeBytes = targetSlotBytes,
                currentGeneration = currentGen,
            ) { newPoolId, slotCount, slotSizeBytes, newOutMem, newTracker ->
                // 先在 eventQueueLock 内将状态机切换到继承当前代次的新 outputTracker，确保远端切换后立刻吐出的新池回调立即被接收
                val previousTracker = stateMachine.outputTracker
                synchronized(eventQueueLock) {
                    stateMachine.replaceOutputTracker(newTracker)
                }
                val rc =
                    executeSyncBinderWithTimeout(SYNC_BINDER_TIMEOUT_MS) {
                        remoteSession.reconfigureOutputPool(newPoolId, slotCount, slotSizeBytes, newOutMem)
                    }
                if (rc == DecoderPluginContract.ERROR_NONE && !closed.get()) {
                    true
                } else {
                    synchronized(eventQueueLock) {
                        stateMachine.replaceOutputTracker(previousTracker)
                    }
                    if (rc == null) {
                        terminateWithError("reconfigure_output_pool_timeout", DecoderPluginContract.ERROR_DECODER_INTERNAL)
                    }
                    false
                }
            }
        return replaced != null
    }

    /**
     * 触发会话 Flush、清空本地旧事件队列并向插件异步下发新代次。
     *
     * @return 推进后的新代次编号；已关闭时返回 `-1L`。
     */
    fun flush(): Long {
        if (closed.get()) return -1L
        val nextGen =
            synchronized(eventQueueLock) {
                val gen = stateMachine.beginFlush()
                if (gen < 0L) return -1L
                // 丢弃旧代次未消费的就绪输出前必须释放其 READING 租约，避免跨代 Flush 后误判重复占槽。
                val drained = mutableListOf<PluginSessionEvent>()
                eventQueue.drainTo(drained)
                for (event in drained) {
                    if (event is PluginSessionEvent.OutputAvailable) {
                        stateMachine.releaseOutputLease(event.lease)
                    }
                }
                gen
            }
        val sent = runCatching { remoteSession.flush(nextGen) }.isSuccess
        if (!sent) {
            terminateWithError("remote_flush_failed", DecoderPluginContract.ERROR_DECODER_INTERNAL)
            return -1L
        }
        return nextGen
    }

    /**
     * 请求插件排空全部延迟帧并等待单次 EOS。
     *
     * @return 进入排空态的代次编号；非法态返回 `-1L`。
     */
    fun drain(): Long {
        if (closed.get()) return -1L
        val gen = stateMachine.beginDrain()
        if (gen < 0L) return -1L
        val sent = runCatching { remoteSession.drain(gen) }.isSuccess
        if (!sent) {
            terminateWithError("remote_drain_failed", DecoderPluginContract.ERROR_DECODER_INTERNAL)
            return -1L
        }
        return gen
    }

    /**
     * 从串行事件队列阻塞拉取下一条已校验的异步插件事件。
     *
     * @param timeoutMs 最大等待时间，单位毫秒。
     * @return 到达的事件；超时返回空。
     */
    fun pollEvent(timeoutMs: Long): PluginSessionEvent? = eventQueue.poll(timeoutMs, TimeUnit.MILLISECONDS)

    /**
     * 在远端死亡、连接失效或不可恢复错误发生时严格单次终止会话（First-Termination Wins）：
     * 仅首次终止会排空旧事件、推送唯一终止错误事件并关闭远端会话与共享内存池；
     * 任何由关闭钩子反向触发的重入调用直接返回，绝不清空首次入队的唯一错误事件。
     *
     * @param reason 终止原因。
     * @param errorCode 错误码。
     */
    fun terminateWithError(
        reason: String,
        errorCode: Int,
    ) {
        val didTerminate =
            synchronized(eventQueueLock) {
                val first = stateMachine.terminateOnce(reason = reason, errorCode = errorCode)
                if (first) {
                    val term = checkNotNull(stateMachine.terminationInfo)
                    drainPendingEventsLocked()
                    eventQueue.offer(PluginSessionEvent.Error(term.generation, term.errorCode, term.reason))
                }
                first
            }
        if (!didTerminate) return
        closeInternal(clearQueue = false)
    }

    /** 幂等关闭远端会话、排空归还队列中旧代输出租约、废弃共享内存池并触发清理钩子。 */
    override fun close() {
        closeInternal(clearQueue = true)
    }

    private fun closeInternal(clearQueue: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        synchronized(eventQueueLock) {
            stateMachine.terminateOnce(
                reason = "closed_by_host",
                errorCode = DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER,
            )
            if (clearQueue) {
                drainPendingEventsLocked()
            }
        }
        // 带有限超时关闭远端同步会话，避免卡死的插件进程阻塞播放线程退出
        executeSyncBinderWithTimeout(SYNC_CLOSE_TIMEOUT_MS) {
            remoteSession.closeSession()
        }
        pool.close()
        onCloseHook()
    }

    private fun drainPendingEventsLocked() {
        // 调用前 stateMachine.terminateOnce 已原子废弃整个输入/输出租约池，
        // 此处仅丢弃残留队列事件，不得再对已废弃池执行活跃租约归还而误增非法描述符计数。
        eventQueue.clear()
    }

    /** 提供基于活跃连接或进程内 Fake [com.unscientificjszhai.justplayer.plugin.protocol.IDecoderPlugin] 创建会话的工厂。 */
    internal companion object {
        private const val SYNC_BINDER_TIMEOUT_MS = 2_000L
        private const val SYNC_CLOSE_TIMEOUT_MS = 300L
        private val tokenCounter = AtomicLong(0L)
        private val syncBinderExecutor: ExecutorService =
            Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "justplayer-plugin-sync-ipc").apply { isDaemon = true }
            }

        private fun <T> executeSyncBinderWithTimeout(
            timeoutMs: Long,
            onLateResult: ((T) -> Unit)? = null,
            block: () -> T,
        ): T? {
            val timedOut = AtomicBoolean(false)
            val future =
                syncBinderExecutor.submit<T?> {
                    val value = runCatching(block).getOrNull()
                    if (timedOut.get() && value != null && onLateResult != null) {
                        runCatching { onLateResult(value) }
                        null
                    } else {
                        value
                    }
                }
            return try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                timedOut.set(true)
                future.cancel(true)
                null
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                timedOut.set(true)
                future.cancel(true)
                null
            } catch (_: Exception) {
                timedOut.set(true)
                future.cancel(true)
                null
            }
        }

        /**
         * 基于预分配 [PluginSharedBufferPool] 与 [com.unscientificjszhai.justplayer.plugin.protocol.IDecoderPlugin] 创建解码会话。
         *
         * 若 [initDataSegments] 总字节数超过 8 KiB，自动经输入共享内存槽传递并附带
         * [DecoderPluginContract.BUFFER_FLAG_INIT_DATA_IN_SHARED_MEMORY] 标志。
         *
         * @param plugin 顶层插件 Binder 代理（可为真实跨包代理或进程内 Fake `IBinder`）。
         * @param mediaType 媒体类型（音频或视频）。
         * @param mimeType 规范化小写 MIME 字符串。
         * @param packetFormat 宿主规范化后的封包形态。
         * @param pool 本会话独占的双向共享内存池。
         * @param maxInputPacketBytes 协商生效的单包最大输入字节数。
         * @param initDataSegments 分段初始化数据列表。
         * @param sampleRateHz 音频采样率（视频传 0）。
         * @param channelCount 音频源声道数（视频传 0）。
         * @param preferredPcmEncoding 期望输出的交错 PCM 编码常量（默认 `PCM_ENCODING_S16LE`）。
         * @param width 视频宽度像素（音频传 0）。
         * @param height 视频高度像素（音频传 0）。
         * @param bitDepth 视频位深（音频传 0）。
         * @param codecsString 可选 RFC 6381 `codecs` 字符串。
         * @param colorSpace 视频色彩空间常量。
         * @param colorRange 视频色彩范围常量。
         * @param colorTransfer 视频光电传递特性常量。
         * @param hdrStaticInfo 可选的 25 字节静态 HDR 元数据。
         * @param onCloseHook 会话关闭时触发的可选清理回调。
         * @return 创建并就绪的 [PluginDecoderSessionClient]；失败时立即释放池并返回空。
         */
        @Suppress("LongParameterList", "ReturnCount") // 聚合单次会话创建所需的协议、媒体、缓冲池参数与多阶段错误回滚。
        fun open(
            plugin: com.unscientificjszhai.justplayer.plugin.protocol.IDecoderPlugin,
            mediaType: Int,
            mimeType: String,
            packetFormat: Int,
            pool: PluginSharedBufferPool,
            maxInputPacketBytes: Int,
            initDataSegments: List<ByteArray> = emptyList(),
            sampleRateHz: Int = 0,
            channelCount: Int = 0,
            preferredPcmEncoding: Int = DecoderPluginContract.PCM_ENCODING_S16LE,
            width: Int = 0,
            height: Int = 0,
            bitDepth: Int = 0,
            codecsString: String = "",
            colorSpace: Int = DecoderPluginContract.COLOR_SPACE_UNSPECIFIED,
            colorRange: Int = DecoderPluginContract.COLOR_RANGE_UNSPECIFIED,
            colorTransfer: Int = DecoderPluginContract.COLOR_TRANSFER_UNSPECIFIED,
            hdrStaticInfo: ByteArray? = null,
            onCloseHook: () -> Unit = {},
        ): PluginDecoderSessionClient? {
            val totalInitBytes = initDataSegments.sumOf { it.size.toLong() }
            val sendInitViaSharedMem = totalInitBytes > DecoderPluginContract.MAX_INLINE_INIT_DATA_BYTES.toLong()
            val encodedSharedInit =
                if (sendInitViaSharedMem) {
                    runCatching { InitDataSegmentCodec.encode(initDataSegments) }.getOrNull()
                } else {
                    null
                }
            if (sendInitViaSharedMem &&
                (
                    encodedSharedInit == null ||
                        encodedSharedInit.size > maxInputPacketBytes ||
                        encodedSharedInit.size > pool.inputTracker.slotSizeBytes
                )
            ) {
                pool.close()
                return null
            }
            val config =
                DecoderSessionConfig(
                    sessionToken = pool.sessionToken,
                    mediaType = mediaType,
                    mimeType = mimeType,
                    codecsString = codecsString,
                    packetFormat = packetFormat,
                    inputPoolId = pool.inputTracker.poolId,
                    inputSlotCount = pool.inputTracker.slotCount,
                    inputSlotSizeBytes = pool.inputTracker.slotSizeBytes,
                    outputPoolId = pool.outputTracker.poolId,
                    outputSlotCount = pool.outputTracker.slotCount,
                    outputSlotSizeBytes = pool.outputTracker.slotSizeBytes,
                    sampleRateHz = sampleRateHz,
                    channelCount = channelCount,
                    preferredPcmEncoding = preferredPcmEncoding,
                    width = width,
                    height = height,
                    bitDepth = bitDepth,
                    colorSpace = colorSpace,
                    colorRange = colorRange,
                    colorTransfer = colorTransfer,
                    hdrStaticInfo = hdrStaticInfo?.copyOf(),
                    inlineInitData = if (sendInitViaSharedMem) emptyList() else initDataSegments,
                    sharedInitDataTotalBytes = encodedSharedInit?.size ?: 0,
                )
            if (!config.isValid()) {
                pool.close()
                return null
            }
            val queue = LinkedBlockingQueue<PluginSessionEvent>()
            val queueLock = Any()
            val stateMachine =
                PluginSessionStateMachine(
                    sessionToken = pool.sessionToken,
                    inputTracker = pool.inputTracker,
                    outputTracker = pool.outputTracker,
                )
            stateMachine.markConfigured()

            val callback =
                object : IDecoderCallback.Stub() {
                    override fun onInputConsumed(
                        sessionToken: String?,
                        poolId: Int,
                        slotIndex: Int,
                        generation: Long,
                        leaseSeq: Long,
                        statusCode: Int,
                    ) {
                        stateMachine.handleInputConsumed(
                            callbackToken = sessionToken.orEmpty(),
                            poolId = poolId,
                            slotIndex = slotIndex,
                            generation = generation,
                            leaseSeq = leaseSeq,
                        )
                    }

                    override fun onOutputFormatChanged(
                        sessionToken: String?,
                        generation: Long,
                        formatInfo: DecodedFormatInfo?,
                    ) {
                        stateMachine
                            .handleFormatChanged(sessionToken.orEmpty(), generation, formatInfo)
                            ?.let(queue::offer)
                    }

                    override fun onOutputReady(
                        sessionToken: String?,
                        descriptor: OutputBufferDescriptor?,
                    ) {
                        if (descriptor == null) return
                        synchronized(queueLock) {
                            stateMachine.handleOutputReady(sessionToken.orEmpty(), descriptor)?.let { event ->
                                queue.offer(event)
                            }
                        }
                    }

                    override fun onFlushCompleted(
                        sessionToken: String?,
                        generation: Long,
                    ) {
                        stateMachine.handleFlushCompleted(sessionToken.orEmpty(), generation)?.let { event ->
                            queue.offer(event)
                        }
                    }

                    override fun onEndOfStream(
                        sessionToken: String?,
                        generation: Long,
                        totalFrames: Long,
                    ) {
                        stateMachine.handleEndOfStream(sessionToken.orEmpty(), generation, totalFrames)?.let { event ->
                            queue.offer(event)
                        }
                    }

                    override fun onError(
                        sessionToken: String?,
                        generation: Long,
                        errorCode: Int,
                        message: String?,
                    ) {
                        stateMachine
                            .handleRemoteError(sessionToken.orEmpty(), generation, errorCode, message.orEmpty())
                            ?.let(queue::offer)
                    }
                }

            val remote =
                executeSyncBinderWithTimeout(
                    timeoutMs = SYNC_BINDER_TIMEOUT_MS,
                    onLateResult = { lateSession ->
                        runCatching { lateSession.closeSession() }
                    },
                ) {
                    plugin.createSession(config, pool.inputSharedMemory, pool.outputSharedMemory, callback)
                }
            if (remote == null) {
                pool.close()
                return null
            }
            stateMachine.markRunning()
            val client =
                PluginDecoderSessionClient(
                    pool = pool,
                    stateMachine = stateMachine,
                    remoteSession = remote,
                    maxInputPacketBytes = maxInputPacketBytes,
                    eventQueue = queue,
                    eventQueueLock = queueLock,
                    onCloseHook = onCloseHook,
                )
            if (encodedSharedInit != null) {
                val initOutcome =
                    client.submitInputPacket(
                        packetBytes = encodedSharedInit,
                        ptsUs = DecoderPluginContract.TIME_UNSET,
                        flags = DecoderPluginContract.BUFFER_FLAG_INIT_DATA_IN_SHARED_MEMORY,
                    )
                if (initOutcome != PluginSubmitOutcome.SUBMITTED) {
                    client.close()
                    return null
                }
            }
            return client
        }

        /**
         * 生成单调递增且不含敏感信息的会话归属令牌。
         *
         * @return 会话令牌字符串。
         */
        fun nextSessionToken(): String = "s1_${tokenCounter.incrementAndGet()}_${System.nanoTime()}"
    }
}
