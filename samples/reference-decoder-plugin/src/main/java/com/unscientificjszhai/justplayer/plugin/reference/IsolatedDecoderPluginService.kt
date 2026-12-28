package com.unscientificjszhai.justplayer.plugin.reference

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.SharedMemory
import android.system.ErrnoException
import com.unscientificjszhai.justplayer.plugin.protocol.BufferDescriptorValidator
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderSessionConfig
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderCallback
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderPlugin
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderSession
import com.unscientificjszhai.justplayer.plugin.protocol.InputBufferDescriptor
import com.unscientificjszhai.justplayer.plugin.protocol.PluginCapabilities
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeRequest
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeResult
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 参考插件的隔离解码 [Service] 基类。
 *
 * 严格遵循单向归属与最小权限安全模型：
 * - 不调用任何 `PackageManager` API（避免 `isolated_app` SELinux 域权限冲突）；
 * - 首次 [IDecoderPlugin.handshake] 原子锁定首个 `Binder.getCallingUid()`，后续任何异构 UID 请求立即抛出 [SecurityException]；
 * - 统一校验 `inputPool` 已被宿主剥夺写权限（`PROT_READ`），并限制单实例最大并发会话数；
 * - 在 `onUnbind` 与 `onDestroy` 时幂等释放全部活跃解码会话。
 */
abstract class IsolatedDecoderPluginService : Service() {
    private val boundCallerUid = AtomicInteger(UNBOUND_UID)

    // 仅成功的握手会开放会话名额。锁定调用方 UID 本身不代表握手通过。
    private val negotiatedMaxSessions = AtomicInteger(0)
    private val activeSessions = mutableListOf<ManagedPluginSession>()

    /** 插件声明支持的最低协议主版本，默认 1。 */
    protected open val minSupportedProtocolMajor: Int = DecoderPluginContract.PROTOCOL_MAJOR_VERSION

    /** 插件声明支持的最高协议主版本，默认 1。 */
    protected open val maxSupportedProtocolMajor: Int = DecoderPluginContract.PROTOCOL_MAJOR_VERSION

    /** 插件当前协议次版本，默认 0。 */
    protected open val supportedProtocolMinor: Int = DecoderPluginContract.PROTOCOL_MINOR_VERSION

    /** 插件支持的功能位掩码。 */
    protected abstract val supportedFeatures: Long

    /** 插件人类可读版本名。 */
    protected abstract val pluginVersionName: String

    /** 插件单调递增整数版本号。 */
    protected abstract val pluginVersionCode: Long

    /** 插件单包允许的最大输入字节数。 */
    protected open val maxInputPacketBytes: Int = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES

    /** 插件单隔离进程实例允许的最大并发会话数。 */
    protected open val maxConcurrentSessions: Int = 1

    /**
     * 返回原生自检摘要（例如免版税解码库版本与 ABI，不得包含敏感路径或凭据）。
     *
     * @return 有界自检文本，原生库加载失败时返回空或失败标识并在 [isNativeRuntimeReady] 返回假。
     */
    protected abstract fun buildSelfCheckSummary(): String

    /**
     * 判断插件自身的原生运行环境（含所需免版税 `.so`）是否已就绪。
     *
     * @return 就绪返回真；返回假时握手返回 [DecoderPluginContract.ERROR_DECODER_INTERNAL]。
     */
    protected open fun isNativeRuntimeReady(): Boolean = true

    /**
     * 构造插件支持的不可变编解码能力清单。
     *
     * @return 不可变能力对象 [PluginCapabilities]。
     */
    protected abstract fun provideCapabilities(): PluginCapabilities

    /**
     * 创建一条具体解码会话处理器实例。
     *
     * @param config 已通过合法性检查的会话配置。
     * @param inputReadOnly 宿主共享输入池的只读直接映射缓冲区。
     * @param outputReadWrite 插件输出共享池的读写直接映射缓冲区。
     * @param callback 宿主回调代理。
     * @return 具体解码会话处理器，格式不受支持或初始化失败时返回空。
     */
    protected abstract fun createDecoderSessionHandler(
        config: DecoderSessionConfig,
        inputReadOnly: ByteBuffer,
        outputReadWrite: ByteBuffer,
        callback: IDecoderCallback,
    ): PluginDecoderSessionHandler?

    private val binder =
        object : IDecoderPlugin.Stub() {
            override fun handshake(request: PluginHandshakeRequest?): PluginHandshakeResult {
                val safeRequest =
                    request ?: return incompatibleResult(
                        errorCode = DecoderPluginContract.ERROR_INVALID_ARGUMENT,
                        nonce = "",
                    )
                val callerUid = Binder.getCallingUid()
                if (!boundCallerUid.compareAndSet(UNBOUND_UID, callerUid) && boundCallerUid.get() != callerUid) {
                    throw SecurityException("隔离实例已锁定调用方 UID=${boundCallerUid.get()}，拒绝 UID=$callerUid")
                }
                if (!isNativeRuntimeReady()) {
                    return incompatibleResult(
                        errorCode = DecoderPluginContract.ERROR_DECODER_INTERNAL,
                        nonce = safeRequest.handshakeNonce,
                    )
                }
                val outcome =
                    ProtocolNegotiator.negotiate(
                        hostMinMajor = safeRequest.minProtocolMajor,
                        hostMaxMajor = safeRequest.maxProtocolMajor,
                        hostMinor = safeRequest.protocolMinor,
                        hostFeatures = safeRequest.supportedFeatures,
                        hostMaxInputBytes = safeRequest.maxInputPacketBytes,
                        hostMaxSessions = safeRequest.maxConcurrentSessions,
                        pluginMinMajor = minSupportedProtocolMajor,
                        pluginMaxMajor = maxSupportedProtocolMajor,
                        pluginMinor = supportedProtocolMinor,
                        pluginFeatures = supportedFeatures,
                        pluginMaxInputBytes = maxInputPacketBytes,
                        pluginMaxSessions = maxConcurrentSessions,
                    )
                if (!outcome.compatible) {
                    return incompatibleResult(
                        errorCode = outcome.errorCode,
                        nonce = safeRequest.handshakeNonce,
                    )
                }
                negotiatedMaxSessions.set(outcome.effectiveMaxConcurrentSessions)
                return PluginHandshakeResult(
                    errorCode = DecoderPluginContract.ERROR_NONE,
                    negotiatedMajor = outcome.negotiatedMajor,
                    negotiatedMinor = outcome.negotiatedMinor,
                    negotiatedFeatures = outcome.negotiatedFeatures,
                    pluginVersionName = pluginVersionName,
                    pluginVersionCode = pluginVersionCode,
                    effectiveMaxInputBytes = outcome.effectiveMaxInputBytes,
                    effectiveMaxConcurrentSessions = outcome.effectiveMaxConcurrentSessions,
                    isolatedPid = Process.myPid(),
                    isolatedUid = Process.myUid(),
                    selfCheckSummary = buildSelfCheckSummary().take(DecoderPluginContract.MAX_BOUNDED_STRING_LENGTH),
                    echoedNonce = safeRequest.handshakeNonce,
                )
            }

            override fun getCapabilities(): PluginCapabilities {
                enforceBoundCaller()
                return provideCapabilities()
            }

            override fun createSession(
                config: DecoderSessionConfig?,
                inputPool: SharedMemory?,
                outputPool: SharedMemory?,
                callback: IDecoderCallback?,
            ): IDecoderSession {
                var inputBuffer: ByteBuffer? = null
                var outputBuffer: ByteBuffer? = null
                var ownershipTransferred = false
                try {
                    enforceBoundCaller()
                    val safeConfig = requireNotNull(config) { "DecoderSessionConfig 不能为空" }
                    require(safeConfig.isValid()) { "DecoderSessionConfig 校验未通过" }
                    val safeInput = requireNotNull(inputPool) { "inputPool 不能为空" }
                    val safeOutput = requireNotNull(outputPool) { "outputPool 不能为空" }
                    val safeCallback = requireNotNull(callback) { "callback 不能为空" }
                    require(safeConfig.inputSlotCount.toLong() * safeConfig.inputSlotSizeBytes <= safeInput.size) {
                        "输入槽位总容量超过共享内存"
                    }
                    require(safeConfig.outputSlotCount.toLong() * safeConfig.outputSlotSizeBytes <= safeOutput.size) {
                        "输出槽位总容量超过共享内存"
                    }

                    synchronized(activeSessions) {
                        if (activeSessions.size >= negotiatedMaxSessions.get()) {
                            error("单实例并发会话数已达上限：${negotiatedMaxSessions.get()}")
                        }
                    }

                    // 强制验证输入共享内存已被宿主剥夺写权限（PROT_READ）
                    val writeRejected =
                        try {
                            val illegal = safeInput.mapReadWrite()
                            SharedMemory.unmap(illegal)
                            false
                        } catch (_: ErrnoException) {
                            true
                        }
                    if (!writeRejected) {
                        throw SecurityException("输入共享内存未降权为 PROT_READ，拒绝创建会话")
                    }

                    inputBuffer = safeInput.mapReadOnly()
                    outputBuffer = safeOutput.mapReadWrite()
                    val handler =
                        createDecoderSessionHandler(safeConfig, inputBuffer, outputBuffer, safeCallback)
                            ?: throw IllegalArgumentException("不支持的解码会话配置：${safeConfig.mimeType}")
                    val session =
                        ManagedPluginSession(
                            callerUidProvider = boundCallerUid::get,
                            config = safeConfig,
                            inputMemory = safeInput,
                            outputMemory = safeOutput,
                            inputReadOnly = inputBuffer,
                            outputReadWrite = outputBuffer,
                            handler = handler,
                            onClosed = { closedSession ->
                                synchronized(activeSessions) { activeSessions.remove(closedSession) }
                            },
                        )
                    synchronized(activeSessions) { activeSessions += session }
                    ownershipTransferred = true
                    return session
                } finally {
                    if (!ownershipTransferred) {
                        inputBuffer?.let { runCatching { SharedMemory.unmap(it) } }
                        outputBuffer?.let { runCatching { SharedMemory.unmap(it) } }
                        runCatching { inputPool?.close() }
                        runCatching { outputPool?.close() }
                    }
                }
            }
        }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        closeAllSessions()
        return false
    }

    override fun onDestroy() {
        closeAllSessions()
        super.onDestroy()
    }

    private fun enforceBoundCaller() {
        val expected = boundCallerUid.get()
        val actual = Binder.getCallingUid()
        if (expected == UNBOUND_UID || expected != actual || negotiatedMaxSessions.get() == 0) {
            throw SecurityException("拒绝未握手或异构调用方 UID=$actual（已锁定 UID=$expected）")
        }
    }

    private fun closeAllSessions() {
        val snapshot = synchronized(activeSessions) { activeSessions.toList().also { activeSessions.clear() } }
        snapshot.forEach { runCatching { it.releaseResources() } }
    }

    private fun incompatibleResult(
        errorCode: Int,
        nonce: String,
    ): PluginHandshakeResult =
        PluginHandshakeResult(
            errorCode = errorCode,
            negotiatedMajor = 0,
            negotiatedMinor = 0,
            negotiatedFeatures = 0L,
            pluginVersionName = pluginVersionName,
            pluginVersionCode = pluginVersionCode,
            effectiveMaxInputBytes = 0,
            effectiveMaxConcurrentSessions = 0,
            isolatedPid = Process.myPid(),
            isolatedUid = Process.myUid(),
            selfCheckSummary = "",
            echoedNonce = nonce,
        )

    /** 声明未锁定调用方 UID 的哨兵常量。 */
    private companion object {
        const val UNBOUND_UID = -1
    }
}

/**
 * 隔离插件具体编解码器实现的单会话回调接口。
 */
interface PluginDecoderSessionHandler {
    /**
     * 处理宿主异步提交的输入压缩包描述符（基类已完成调用方 UID 与 64 位池边界校验）。
     *
     * @param descriptor 已通过边界校验的输入描述符。
     */
    fun onSubmitInput(descriptor: InputBufferDescriptor)

    /**
     * 接收宿主对指定输出槽位租约的归还。
     *
     * @param poolId 输出池标识。
     * @param slotIndex 输出槽位索引。
     * @param generation 所属代次编号。
     * @param leaseSeq 槽位租约序号。
     */
    fun onReleaseOutput(
        poolId: Int,
        slotIndex: Int,
        generation: Long,
        leaseSeq: Long,
    )

    /**
     * 刷新内部解码队列并将代次推进至 [newGeneration]，随后向宿主发出 `onFlushCompleted`。
     *
     * @param newGeneration 新的单调递增代次编号。
     */
    fun onFlush(newGeneration: Long)

    /**
     * 排空所有延迟帧并在完成后仅发送一次 `onEndOfStream`。
     *
     * @param generation 当前活跃代次编号。
     */
    fun onDrain(generation: Long)

    /**
     * 同会话热替换输出共享内存池（保留底层原生解码上下文与暂存帧，不得再向旧池写入任何数据）。
     *
     * @param newOutputPoolId 新输出池标识。
     * @param newOutputSlotCount 新输出池槽位总数。
     * @param newOutputSlotSizeBytes 新输出池单槽字节容量。
     * @param newOutputReadWrite 映射完成的新输出共享内存读写缓冲区。
     * @return 切换成功返回 [DecoderPluginContract.ERROR_NONE]，不支持或失败返回对应错误码。
     */
    fun onReconfigureOutputPool(
        newOutputPoolId: Int,
        newOutputSlotCount: Int,
        newOutputSlotSizeBytes: Int,
        newOutputReadWrite: ByteBuffer,
    ): Int = DecoderPluginContract.ERROR_UNSUPPORTED_FORMAT

    /** 幂等释放底层原生解码器状态。 */
    fun onClose()
}

/**
 * 受基类统一托管调用方鉴权、边界防护与共享内存生命周期的 [IDecoderSession] 实现。
 */
@Suppress("LongParameterList") // 聚合单会话共享内存句柄、直接映射与关闭回调。
private class ManagedPluginSession(
    private val callerUidProvider: () -> Int,
    private val config: DecoderSessionConfig,
    private val inputMemory: SharedMemory,
    private var outputMemory: SharedMemory,
    private var inputReadOnly: ByteBuffer?,
    private var outputReadWrite: ByteBuffer?,
    private val handler: PluginDecoderSessionHandler,
    private val onClosed: (ManagedPluginSession) -> Unit,
) : IDecoderSession.Stub() {
    private val closed = AtomicBoolean(false)
    private val lock = Any()
    private val reconfigureLock = Any()
    private var activeOutputPoolId: Int = config.outputPoolId
    private var activeOutputSlotCount: Int = config.outputSlotCount

    override fun submitInput(descriptor: InputBufferDescriptor?) {
        enforceCaller()
        if (closed.get() || descriptor == null) return
        val inBuf = inputReadOnly ?: return
        val valid =
            descriptor.poolId == config.inputPoolId &&
                BufferDescriptorValidator.isValidSlotRegion(
                    slotIndex = descriptor.slotIndex,
                    slotCount = config.inputSlotCount,
                    slotSizeBytes = config.inputSlotSizeBytes,
                    poolCapacityBytes = inBuf.capacity(),
                    offsetInPoolBytes = descriptor.offsetBytes,
                    lengthBytes = descriptor.lengthBytes,
                )
        if (!valid) return
        synchronized(lock) {
            if (!closed.get()) handler.onSubmitInput(descriptor)
        }
    }

    override fun releaseOutput(
        poolId: Int,
        slotIndex: Int,
        generation: Long,
        leaseSeq: Long,
    ) {
        enforceCaller()
        if (closed.get()) return
        synchronized(lock) {
            if (!closed.get() && poolId == activeOutputPoolId && slotIndex in 0 until activeOutputSlotCount) {
                handler.onReleaseOutput(poolId, slotIndex, generation, leaseSeq)
            }
        }
    }

    override fun flush(newGeneration: Long) {
        enforceCaller()
        if (closed.get()) return
        synchronized(lock) {
            if (!closed.get()) handler.onFlush(newGeneration)
        }
    }

    override fun drain(generation: Long) {
        enforceCaller()
        if (closed.get()) return
        synchronized(lock) {
            if (!closed.get()) handler.onDrain(generation)
        }
    }

    @Suppress("ReturnCount") // 依次校验调用方、新池参数/容量、映射与处理器热替换，失败时安全回滚新映射。
    override fun reconfigureOutputPool(
        newOutputPoolId: Int,
        newOutputSlotCount: Int,
        newOutputSlotSizeBytes: Int,
        newOutputPool: SharedMemory?,
    ): Int {
        enforceCaller()
        if (closed.get() || newOutputPool == null) {
            runCatching { newOutputPool?.close() }
            return DecoderPluginContract.ERROR_INVALID_ARGUMENT
        }
        val validPool =
            newOutputPoolId > 0 &&
                newOutputSlotCount > 0 &&
                newOutputSlotSizeBytes > 0 &&
                newOutputSlotCount.toLong() * newOutputSlotSizeBytes.toLong() <= newOutputPool.size.toLong()
        if (!validPool) {
            runCatching { newOutputPool.close() }
            return DecoderPluginContract.ERROR_INVALID_ARGUMENT
        }
        var mappedNew: ByteBuffer? = null
        var swapped = false
        try {
            mappedNew = newOutputPool.mapReadWrite()
            val oldBuf: ByteBuffer?
            val oldMem: SharedMemory?
            val closedAfterSwap: Boolean
            synchronized(reconfigureLock) {
                if (closed.get()) return DecoderPluginContract.ERROR_INVALID_ARGUMENT
                // 不持有 lock 调用 onReconfigureOutputPool，确保 releaseOutput 与 flush 在热替换等待期间畅通无阻
                val rc =
                    handler.onReconfigureOutputPool(
                        newOutputPoolId = newOutputPoolId,
                        newOutputSlotCount = newOutputSlotCount,
                        newOutputSlotSizeBytes = newOutputSlotSizeBytes,
                        newOutputReadWrite = mappedNew,
                    )
                if (rc != DecoderPluginContract.ERROR_NONE) {
                    return rc
                }
                synchronized(lock) {
                    // handler 已接管新映射并停止访问旧映射，无论此时是否并发触发 closeSession 均须交由 closeSession 统一释放新映射
                    oldBuf = outputReadWrite
                    oldMem = outputMemory
                    outputReadWrite = mappedNew
                    outputMemory = newOutputPool
                    activeOutputPoolId = newOutputPoolId
                    activeOutputSlotCount = newOutputSlotCount
                    swapped = true
                    closedAfterSwap = closed.get()
                }
            }
            oldBuf?.let { runCatching { SharedMemory.unmap(it) } }
            runCatching { oldMem?.close() }
            return if (closedAfterSwap) {
                DecoderPluginContract.ERROR_INVALID_ARGUMENT
            } else {
                DecoderPluginContract.ERROR_NONE
            }
        } catch (_: Throwable) {
            return DecoderPluginContract.ERROR_DECODER_INTERNAL
        } finally {
            if (!swapped) {
                mappedNew?.let { runCatching { SharedMemory.unmap(it) } }
                runCatching { newOutputPool.close() }
            }
        }
    }

    override fun closeSession() {
        enforceCaller()
        releaseResources()
    }

    /** 释放解码会话。服务解绑时由本地进程直接清理，不依赖远端调用身份。 */
    fun releaseResources() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(reconfigureLock) {
            synchronized(lock) {
                runCatching { handler.onClose() }
                inputReadOnly?.let {
                    SharedMemory.unmap(it)
                    inputReadOnly = null
                }
                outputReadWrite?.let {
                    SharedMemory.unmap(it)
                    outputReadWrite = null
                }
                runCatching { inputMemory.close() }
                runCatching { outputMemory.close() }
            }
        }
        onClosed(this)
    }

    private fun enforceCaller() {
        val expected = callerUidProvider()
        val actual = Binder.getCallingUid()
        if (expected < 0 || expected != actual) {
            throw SecurityException("会话拒绝非归属调用方 UID=$actual")
        }
    }
}
