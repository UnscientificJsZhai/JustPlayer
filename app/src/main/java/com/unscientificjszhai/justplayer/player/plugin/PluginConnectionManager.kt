package com.unscientificjszhai.justplayer.player.plugin

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderPlugin
import com.unscientificjszhai.justplayer.plugin.protocol.PluginCapabilities
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeRequest
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeResult
import java.io.Closeable
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 隔离服务底层绑定结果，用于在正式 `bindIsolatedService` 与进程内 Fake `IBinder` 测试替身间解耦。
 */
internal sealed interface IsolatedBindTransportResult {
    /**
     * 绑定成功并拿到远端 `IBinder` 代理与幂等解绑句柄。
     *
     * @property binder 远端服务 Binder 句柄。
     * @property unbind 幂等解除本次服务绑定的回调。
     */
    data class Connected(
        val binder: IBinder,
        val unbind: () -> Unit,
    ) : IsolatedBindTransportResult

    /**
     * 绑定失败（如关联启动被拦截、等待绑定超时或参数非法）。
     *
     * @property reason 分类失败原因。
     */
    data class Failed(
        val reason: PluginBindFailureReason,
    ) : IsolatedBindTransportResult
}

/**
 * 负责建立单个隔离进程服务连接的底层传输抽象，便于单组件插桩测试注入进程内 Fake `IBinder`。
 */
internal fun interface IsolatedPluginBinderConnector {
    /**
     * 按显式组件与每会话唯一实例名发起隔离服务绑定并在限定时间内等待连接建立。
     *
     * @param component 目标插件服务组件标识。
     * @param instanceName 仅含 `[A-Za-z0-9_.]` 的每会话唯一隔离实例名。
     * @param timeoutMs 等待 `onServiceConnected` 的超时时间，单位毫秒。
     * @param onDisconnected 连接断开或进程终止时的异步通知回调。
     * @return 连接结果 [IsolatedBindTransportResult]。
     */
    fun bindIsolated(
        component: PluginComponentId,
        instanceName: String,
        timeoutMs: Long,
        onDisconnected: () -> Unit,
    ): IsolatedBindTransportResult
}

/**
 * 基于 `ApplicationContext.bindIsolatedService(..., BIND_AUTO_CREATE or BIND_IMPORTANT, ...)`
 * 的正式 Android 隔离服务连接器实现。
 *
 * @param appContext 宿主 `ApplicationContext`。
 * @param callbackExecutor 处理 `ServiceConnection` 回调的独立线程池。
 */
internal class AndroidIsolatedPluginBinderConnector(
    private val appContext: Context,
    private val callbackExecutor: ExecutorService,
) : IsolatedPluginBinderConnector {
    private val applicationContext: Context = appContext.applicationContext

    @Suppress("ReturnCount") // 依次校验实例名、系统绑定结果、安全异常与超时，早返回更易确保失败路径立即解绑。
    override fun bindIsolated(
        component: PluginComponentId,
        instanceName: String,
        timeoutMs: Long,
        onDisconnected: () -> Unit,
    ): IsolatedBindTransportResult {
        if (!DecoderPluginContract.isValidInstanceName(instanceName)) {
            return IsolatedBindTransportResult.Failed(PluginBindFailureReason.INVALID_ARGUMENT)
        }
        val latch = CountDownLatch(1)
        val unbound = AtomicBoolean(false)
        var connectedBinder: IBinder? = null
        val connection =
            object : ServiceConnection {
                override fun onServiceConnected(
                    name: ComponentName?,
                    service: IBinder?,
                ) {
                    connectedBinder = service
                    latch.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    onDisconnected()
                }

                override fun onBindingDied(name: ComponentName?) {
                    onDisconnected()
                }

                override fun onNullBinding(name: ComponentName?) {
                    latch.countDown()
                }
            }
        val safeUnbind = {
            if (unbound.compareAndSet(false, true)) {
                runCatching { applicationContext.unbindService(connection) }
            }
        }
        val intent =
            Intent(DecoderPluginContract.ACTION_DECODER_PLUGIN)
                .setComponent(ComponentName(component.packageName, component.className))
        val accepted =
            try {
                applicationContext.bindIsolatedService(
                    intent,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                    instanceName,
                    callbackExecutor,
                    connection,
                )
            } catch (_: SecurityException) {
                return IsolatedBindTransportResult.Failed(PluginBindFailureReason.COMPONENT_CHANGED_BEFORE_BIND)
            } catch (_: IllegalArgumentException) {
                return IsolatedBindTransportResult.Failed(PluginBindFailureReason.INVALID_ARGUMENT)
            }
        if (!accepted) {
            safeUnbind()
            return IsolatedBindTransportResult.Failed(PluginBindFailureReason.ASSOCIATED_START_BLOCKED)
        }
        val arrived =
            try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        val binder = connectedBinder
        if (!arrived || binder == null) {
            safeUnbind()
            return IsolatedBindTransportResult.Failed(PluginBindFailureReason.HANDSHAKE_TIMEOUT)
        }
        return IsolatedBindTransportResult.Connected(binder = binder, unbind = safeUnbind)
    }
}

/**
 * 代表一次已完成防 TOCTOU 重验、协议握手与 `linkToDeath` 注册的活跃隔离插件连接。
 *
 * @property component 目标插件组件标识。
 * @property trustKey 本次连接确认的不可变信任键。
 * @property instanceName 本次绑定分配的唯一隔离实例名。
 * @property plugin 顶层 [IDecoderPlugin] Binder 代理。
 * @property handshakeResult 握手返回的协商结果与隔离 PID/UID。
 * @property capabilitiesSnapshot 本次连接验证过的不可变能力快照。
 * @property trustEpoch 本次连接通过绑定前重验时锁定的单调信任纪元。
 */
internal class ActivePluginConnection(
    val component: PluginComponentId,
    val trustKey: PluginTrustKey,
    val instanceName: String,
    val plugin: IDecoderPlugin,
    val handshakeResult: PluginHandshakeResult,
    val capabilitiesSnapshot: PluginCapabilitiesSnapshot,
    val trustEpoch: Long = 0L,
    private val onRelease: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val closeListenersLock = Any()
    private val closeListeners = mutableListOf<() -> Unit>()

    /** 返回当前连接是否已关闭或解绑。 */
    val isClosed: Boolean
        get() = closed.get()

    /**
     * 注册连接关闭或被宿主强制失效时同步触发的会话中止回调。
     *
     * 若注册时连接已经关闭，则立即在调用线程同步执行 [listener]，彻底消除创建期竞态。
     *
     * @param listener 连接关闭时执行的清理回调。
     */
    fun addCloseListener(listener: () -> Unit) {
        val invokeImmediately =
            synchronized(closeListenersLock) {
                if (closed.get()) {
                    true
                } else {
                    closeListeners += listener
                    false
                }
            }
        if (invokeImmediately) {
            runCatching { listener() }
        }
    }

    /** 幂等通知已绑定的解码会话同步中止、解除 `linkToDeath` 监听并解绑远端隔离服务。 */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val listeners =
            synchronized(closeListenersLock) {
                closeListeners.toList().also { closeListeners.clear() }
            }
        listeners.forEach { runCatching { it() } }
        onRelease()
    }
}

/**
 * 隔离插件连接建立与自检结果。
 */
internal sealed interface PluginConnectOutcome {
    /**
     * 连接与握手自检全部成功。
     *
     * @property connection 可用于创建解码会话的活跃连接句柄。
     */
    data class Success(
        val connection: ActivePluginConnection,
    ) : PluginConnectOutcome

    /**
     * 连接或握手自检失败，附带明确的可分类原因。
     *
     * @property reason 分类失败原因。
     * @property detail 有界脱敏诊断说明。
     * @property verifiedVersionCode 绑定前实时核验到的插件版本号；在核验通过前即被拒绝时为空。
     * @property trustEpoch 绑定前锁定的单调信任纪元；在核验通过前即被拒绝时为空。
     */
    data class Failure(
        val reason: PluginBindFailureReason,
        val detail: String,
        val verifiedVersionCode: Long? = null,
        val trustEpoch: Long? = null,
    ) : PluginConnectOutcome
}

/**
 * 宿主侧隔离插件连接与自检管理器（工作包 1.1 & 1.2）。
 *
 * 严格遵循以下安全与线程约束：
 * - 每次绑定前调用 [PluginRegistryManager.verifyBeforeBind] 执行防 TOCTOU 重验；
 * - 为每条会话生成仅含 `[A-Za-z0-9_.]` 的唯一实例名，确保独立隔离进程互不共享；
 * - 握手与能力读取均在独立工作线程带超时同步执行，绝不阻塞主线程、播放线程或 GL 线程；
 * - 注册表发出信任撤销/签名变化/卸载事件时立即关闭并解绑该插件的所有活跃连接。
 *
 * @param registryManager 插件注册表与信任管理器。
 * @param binderConnector 底层隔离服务绑定传输器。
 * @param handshakeTimeoutMs 绑定与握手总超时时间，默认 1,500 ms（阶段 0 冻结值）。
 * @param hostSupportedFeatures 宿主声明支持的功能位掩码。
 * @param clockMs 可注入毫秒时钟。
 */
internal class PluginConnectionManager(
    private val registryManager: PluginRegistryManager,
    private val binderConnector: IsolatedPluginBinderConnector,
    private val handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val hostSupportedFeatures: Long = DEFAULT_HOST_FEATURES,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : Closeable {
    private val workerExecutor: ExecutorService = Executors.newCachedThreadPool()
    private val instanceCounter = AtomicLong(0L)
    private val bindFailureCounter = AtomicLong(0L)
    private val random = SecureRandom()
    private val activeConnectionsLock = Any()
    private val activeConnections = linkedMapOf<String, ActivePluginConnection>()
    private val inFlightBinds = linkedMapOf<String, InFlightBindEntry>()
    private val inFlightReservations = linkedMapOf<PluginComponentId, Int>()
    private val closed = AtomicBoolean(false)

    /**
     * 追踪正在执行跨包绑定与握手的在途连接，确保绑定中途被禁用、撤销或关闭时原子拦截发布。
     *
     * @property component 目标插件组件标识。
     * @property invalidated 绑定期间是否收到针对该组件或管理器的终止指令。
     */
    private data class InFlightBindEntry(
        val component: PluginComponentId,
        var invalidated: Boolean = false,
    )

    private val invalidationListener =
        PluginInvalidationListener { component, _ ->
            closeConnectionsFor(component)
        }

    init {
        registryManager.addInvalidationListener(invalidationListener)
    }

    /**
     * 对已授权插件执行完整防 TOCTOU 重验、隔离绑定、协议握手与能力快照自检，
     * 成功后写入不可变能力快照并返回活跃连接（若仅需自检，调用方可直接关闭返回连接）。
     *
     * @param component 目标插件服务组件标识。
     * @param allowQuarantined 是否允许对已隔离插件执行用户显式触发的手动自检。
     * @param resetFailureHistoryOnSuccess 自检成功后是否清零滚动崩溃计数并解除故障隔离。
     * @param enforceConcurrencyLimit 为真时在绑定前按插件协商并发上限执行原子预占，满额优雅返回 [PluginBindFailureReason.RESOURCE_EXHAUSTED] 而不计入崩溃。
     * @param sessionId 可选的本次解码会话标识；传入时用于绑定信任纪元并在打开失败链路上按会话去重。
     * @param onUnexpectedDisconnect 远端进程死亡或 Binder 断连时的回调（每次连接最多触发一次）。
     * @return 成功或明确分类失败的 [PluginConnectOutcome]。
     */
    @Suppress("ReturnCount") // 按关闭态、预验、并发配额预占与底层隔离绑定分段早返回并保证配额释放。
    fun connectAndVerify(
        component: PluginComponentId,
        allowQuarantined: Boolean = false,
        resetFailureHistoryOnSuccess: Boolean = false,
        enforceConcurrencyLimit: Boolean = false,
        sessionId: String? = null,
        onUnexpectedDisconnect: () -> Unit = {},
    ): PluginConnectOutcome {
        if (closed.get()) {
            return PluginConnectOutcome.Failure(PluginBindFailureReason.UNTRUSTED_OR_DISABLED, "连接管理器已关闭")
        }
        val verification = registryManager.verifyBeforeBind(component, allowQuarantined = allowQuarantined)
        if (verification is PluginRegistryManager.PreBindVerificationResult.Rejected) {
            return PluginConnectOutcome.Failure(verification.reason, "绑定前安全重验未通过")
        }
        val verified = verification as PluginRegistryManager.PreBindVerificationResult.Verified
        val verifiedVersion = verified.liveDescriptor.versionCode
        val verifiedEpoch = verified.trustEpoch
        val trackingSessionId =
            sessionId?.takeIf(String::isNotBlank) ?: "bind_${bindFailureCounter.incrementAndGet()}"
        registryManager.bindSessionTrustEpoch(component, trackingSessionId, verifiedEpoch)
        var connectionPublished = false
        val reservedConcurrency =
            if (enforceConcurrencyLimit) {
                val maxAllowed =
                    verified.record.capabilitySnapshot?.effectiveMaxConcurrentSessions?.coerceAtLeast(1) ?: 1
                if (!tryReserveConcurrencySlot(component, maxAllowed)) {
                    registryManager.retireSessionTrustEpoch(component, trackingSessionId)
                    return PluginConnectOutcome.Failure(
                        reason = PluginBindFailureReason.RESOURCE_EXHAUSTED,
                        detail = "插件并发会话数已达上限（max=$maxAllowed）",
                        verifiedVersionCode = verifiedVersion,
                        trustEpoch = verifiedEpoch,
                    )
                }
                true
            } else {
                false
            }
        val instanceName = nextUniqueInstanceName()
        synchronized(activeConnectionsLock) {
            if (closed.get() || !registryManager.isTrustEpochStillEnabled(component, verifiedEpoch)) {
                if (reservedConcurrency) releaseConcurrencySlotLocked(component)
                registryManager.retireSessionTrustEpoch(component, trackingSessionId)
                return PluginConnectOutcome.Failure(
                    reason = PluginBindFailureReason.UNTRUSTED_OR_DISABLED,
                    detail = "绑定发起前插件信任状态已变更",
                    verifiedVersionCode = verifiedVersion,
                    trustEpoch = verifiedEpoch,
                )
            }
            inFlightBinds[instanceName] = InFlightBindEntry(component)
        }
        val disconnectedOnce = AtomicBoolean(false)
        val notifyDeath = {
            if (disconnectedOnce.compareAndSet(false, true)) {
                onUnexpectedDisconnect()
            }
        }
        return try {
            val bindResult =
                binderConnector.bindIsolated(
                    component = component,
                    instanceName = instanceName,
                    timeoutMs = handshakeTimeoutMs,
                    onDisconnected = notifyDeath,
                )
            if (bindResult is IsolatedBindTransportResult.Failed) {
                recordBindFailureIfActiveEpoch(verified, trackingSessionId, bindResult.reason)
                PluginConnectOutcome.Failure(
                    reason = bindResult.reason,
                    detail = "隔离绑定失败：${bindResult.reason}",
                    verifiedVersionCode = verifiedVersion,
                    trustEpoch = verifiedEpoch,
                )
            } else {
                val connected = bindResult as IsolatedBindTransportResult.Connected
                completeHandshakeAndCapabilities(
                    verified = verified,
                    instanceName = instanceName,
                    trackingSessionId = trackingSessionId,
                    connected = connected,
                    resetFailureHistoryOnSuccess = resetFailureHistoryOnSuccess,
                    notifyDeath = notifyDeath,
                ).also { outcome ->
                    if (outcome is PluginConnectOutcome.Success) {
                        connectionPublished = true
                    }
                }
            }
        } finally {
            synchronized(activeConnectionsLock) {
                inFlightBinds.remove(instanceName)
                if (reservedConcurrency) {
                    releaseConcurrencySlotLocked(component)
                }
            }
            if (!connectionPublished) {
                registryManager.retireSessionTrustEpoch(component, trackingSessionId)
            }
        }
    }

    /**
     * 查询指定插件组件当前已建立的活跃隔离连接数（用于跨轨并发上限协同）。
     *
     * @param component 目标插件服务组件标识。
     * @return 当前活跃连接数量。
     */
    fun activeConnectionCountFor(component: PluginComponentId): Int =
        synchronized(activeConnectionsLock) {
            activeConnections.values.count { it.component == component } + (inFlightReservations[component] ?: 0)
        }

    private fun tryReserveConcurrencySlot(
        component: PluginComponentId,
        maxAllowed: Int,
    ): Boolean =
        synchronized(activeConnectionsLock) {
            val active = activeConnections.values.count { it.component == component }
            val pending = inFlightReservations[component] ?: 0
            if (active + pending >= maxAllowed) {
                false
            } else {
                inFlightReservations[component] = pending + 1
                true
            }
        }

    private fun releaseConcurrencySlotLocked(component: PluginComponentId) {
        val pending = (inFlightReservations[component] ?: 0) - 1
        if (pending <= 0) {
            inFlightReservations.remove(component)
        } else {
            inFlightReservations[component] = pending
        }
    }

    /**
     * 立即关闭并解绑指定插件组件下的全部活跃连接，并标记全部在途绑定为已失效（用于禁用、撤销信任、卸载或签名变化）。
     *
     * @param component 目标插件服务组件标识。
     */
    fun closeConnectionsFor(component: PluginComponentId) {
        val matching =
            synchronized(activeConnectionsLock) {
                inFlightBinds.values
                    .filter { it.component == component }
                    .forEach { it.invalidated = true }
                activeConnections.values.filter { it.component == component }.toList()
            }
        matching.forEach { runCatching { it.close() } }
    }

    /**
     * 查询当前连接管理器持有的活跃隔离连接数。
     *
     * @return 活跃连接数量。
     */
    fun activeConnectionCount(): Int = synchronized(activeConnectionsLock) { activeConnections.size }

    /** 关闭所有活跃连接、失效在途绑定并回收工作线程池。 */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        registryManager.removeInvalidationListener(invalidationListener)
        val all =
            synchronized(activeConnectionsLock) {
                inFlightBinds.values.forEach { it.invalidated = true }
                activeConnections.values.toList().also { activeConnections.clear() }
            }
        all.forEach { runCatching { it.close() } }
        workerExecutor.shutdownNow()
    }

    private fun recordBindFailureIfActiveEpoch(
        verified: PluginRegistryManager.PreBindVerificationResult.Verified,
        trackingSessionId: String,
        reason: PluginBindFailureReason,
    ) {
        registryManager.recordSessionFailure(
            component = verified.liveDescriptor.component,
            pluginVersionCode = verified.liveDescriptor.versionCode,
            sessionId = trackingSessionId,
            category = PluginFailureCategory.CRASH_OR_TIMEOUT,
            reason = reason.name,
            expectedTrustEpoch = verified.trustEpoch,
        )
    }

    private fun completeHandshakeAndCapabilities(
        verified: PluginRegistryManager.PreBindVerificationResult.Verified,
        instanceName: String,
        trackingSessionId: String,
        connected: IsolatedBindTransportResult.Connected,
        resetFailureHistoryOnSuccess: Boolean,
        notifyDeath: () -> Unit,
    ): PluginConnectOutcome {
        val deathRecipient = IBinder.DeathRecipient { notifyDeath() }
        val linked =
            runCatching { connected.binder.linkToDeath(deathRecipient, 0) }.isSuccess
        if (!linked) {
            connected.unbind()
            recordBindFailureIfActiveEpoch(
                verified = verified,
                trackingSessionId = trackingSessionId,
                reason = PluginBindFailureReason.NATIVE_SELF_CHECK_OR_PROCESS_DIED,
            )
            return PluginConnectOutcome.Failure(
                reason = PluginBindFailureReason.NATIVE_SELF_CHECK_OR_PROCESS_DIED,
                detail = "隔离进程在注册死亡通知前已退出",
                verifiedVersionCode = verified.liveDescriptor.versionCode,
                trustEpoch = verified.trustEpoch,
            )
        }
        val plugin = IDecoderPlugin.Stub.asInterface(connected.binder)
        val nonce = generateRandomToken(NONCE_HEX_BYTES)
        val request =
            PluginHandshakeRequest(
                minProtocolMajor = DecoderPluginContract.PROTOCOL_MAJOR_VERSION,
                maxProtocolMajor = DecoderPluginContract.PROTOCOL_MAJOR_VERSION,
                protocolMinor = DecoderPluginContract.PROTOCOL_MINOR_VERSION,
                supportedFeatures = hostSupportedFeatures,
                maxInputPacketBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                maxConcurrentSessions = DEFAULT_HOST_MAX_CONCURRENT_SESSIONS,
                handshakeNonce = nonce,
            )

        val handshakeAndCaps =
            executeWithTimeout(handshakeTimeoutMs) {
                val hs = plugin.handshake(request)
                if (!hs.isCompatible || hs.echoedNonce != nonce) {
                    hs to null
                } else {
                    hs to plugin.capabilities
                }
            }
        if (handshakeAndCaps == null) {
            cleanupFailedBind(connected.binder, deathRecipient, connected.unbind)
            recordBindFailureIfActiveEpoch(
                verified = verified,
                trackingSessionId = trackingSessionId,
                reason = PluginBindFailureReason.HANDSHAKE_TIMEOUT,
            )
            return PluginConnectOutcome.Failure(
                reason = PluginBindFailureReason.HANDSHAKE_TIMEOUT,
                detail = "协议握手或能力查询超时",
                verifiedVersionCode = verified.liveDescriptor.versionCode,
                trustEpoch = verified.trustEpoch,
            )
        }
        val (hs, caps) = handshakeAndCaps
        val outcome =
            validateHandshakeOutput(
                verified = verified,
                instanceName = instanceName,
                trackingSessionId = trackingSessionId,
                connected = connected,
                deathRecipient = deathRecipient,
                plugin = plugin,
                hs = hs,
                caps = caps,
                resetFailureHistoryOnSuccess = resetFailureHistoryOnSuccess,
            )
        if (outcome is PluginConnectOutcome.Failure) {
            cleanupFailedBind(connected.binder, deathRecipient, connected.unbind)
            if (outcome.reason != PluginBindFailureReason.UNTRUSTED_OR_DISABLED) {
                recordBindFailureIfActiveEpoch(
                    verified = verified,
                    trackingSessionId = trackingSessionId,
                    reason = outcome.reason,
                )
            }
        }
        return outcome
    }

    private fun verifiedFailure(
        verified: PluginRegistryManager.PreBindVerificationResult.Verified,
        reason: PluginBindFailureReason,
        detail: String,
    ): PluginConnectOutcome.Failure =
        PluginConnectOutcome.Failure(
            reason = reason,
            detail = detail,
            verifiedVersionCode = verified.liveDescriptor.versionCode,
            trustEpoch = verified.trustEpoch,
        )

    private fun buildCapabilitiesSnapshot(
        verifiedVersion: Long,
        hs: PluginHandshakeResult,
        caps: PluginCapabilities,
    ): PluginCapabilitiesSnapshot? {
        val validCodecs =
            caps.codecs
                .filter { it.isValid() }
                .map { codec ->
                    PluginCodecSnapshot(
                        mediaType = codec.mediaType,
                        mimeType = codec.mimeType,
                        codecDisplayName = codec.codecDisplayName,
                        supportedPacketFormats = codec.supportedPacketFormats,
                        maxInputBytes = codec.maxInputBytes,
                        maxConcurrentSessions = codec.maxConcurrentSessions,
                        maxAudioChannels = codec.maxAudioChannels,
                        supportedPcmEncodings = codec.supportedPcmEncodings,
                        maxVideoWidth = codec.maxVideoWidth,
                        maxVideoHeight = codec.maxVideoHeight,
                        supportedBitDepths = codec.supportedBitDepths,
                        supportedPixelFormats = codec.supportedPixelFormats,
                        supportsHdrMetadata = codec.supportsHdrMetadata,
                        supportsFrameStep = codec.supportsFrameStep,
                        maxVideoProfile = codec.maxVideoProfile,
                        maxVideoLevel = codec.maxVideoLevel,
                    )
                }
        if (validCodecs.isEmpty()) return null
        return PluginCapabilitiesSnapshot(
            versionCode = verifiedVersion,
            negotiatedMajor = hs.negotiatedMajor,
            negotiatedMinor = hs.negotiatedMinor,
            negotiatedFeatures = hs.negotiatedFeatures,
            effectiveMaxInputBytes = hs.effectiveMaxInputBytes,
            effectiveMaxConcurrentSessions = hs.effectiveMaxConcurrentSessions,
            nativeLibraryAbi = caps.nativeLibraryAbi,
            engineSummary = caps.engineSummary,
            codecs = validCodecs,
            verifiedAtEpochMs = clockMs(),
        )
    }

    @Suppress("LongParameterList", "ReturnCount") // 集中完成握手结果、能力快照与连接注册校验。
    private fun validateHandshakeOutput(
        verified: PluginRegistryManager.PreBindVerificationResult.Verified,
        instanceName: String,
        trackingSessionId: String,
        connected: IsolatedBindTransportResult.Connected,
        deathRecipient: IBinder.DeathRecipient,
        plugin: IDecoderPlugin,
        hs: PluginHandshakeResult,
        caps: PluginCapabilities?,
        resetFailureHistoryOnSuccess: Boolean,
    ): PluginConnectOutcome {
        if (hs.errorCode == DecoderPluginContract.ERROR_PROTOCOL_INCOMPATIBLE) {
            return verifiedFailure(verified, PluginBindFailureReason.PROTOCOL_INCOMPATIBLE, "主协议版本不兼容")
        }
        if (!hs.isCompatible || caps == null) {
            return verifiedFailure(
                verified,
                PluginBindFailureReason.NATIVE_SELF_CHECK_OR_PROCESS_DIED,
                "握手或原生自检失败（errorCode=${hs.errorCode}）",
            )
        }
        val snapshot =
            buildCapabilitiesSnapshot(verified.liveDescriptor.versionCode, hs, caps)
                ?: return verifiedFailure(verified, PluginBindFailureReason.PROTOCOL_INCOMPATIBLE, "插件未声明任何合法解码能力")
        val saved =
            registryManager.recordVerifiedCapabilities(
                trustKey = verified.record.trustKey,
                snapshot = snapshot,
                resetFailureHistory = resetFailureHistoryOnSuccess,
                expectedTrustEpoch = verified.trustEpoch,
                requireEnabled = true,
            )
        if (!saved) {
            return verifiedFailure(verified, PluginBindFailureReason.UNTRUSTED_OR_DISABLED, "握手期间插件已被禁用或撤销信任")
        }
        val activeConnection =
            ActivePluginConnection(
                component = verified.liveDescriptor.component,
                trustKey = verified.record.trustKey,
                instanceName = instanceName,
                plugin = plugin,
                handshakeResult = hs,
                capabilitiesSnapshot = snapshot,
                trustEpoch = verified.trustEpoch,
                onRelease = {
                    synchronized(activeConnectionsLock) { activeConnections.remove(instanceName) }
                    registryManager.retireSessionTrustEpoch(verified.liveDescriptor.component, trackingSessionId)
                    cleanupFailedBind(connected.binder, deathRecipient, connected.unbind)
                },
            )
        val published =
            synchronized(activeConnectionsLock) {
                val entry = inFlightBinds[instanceName]
                val stillValid =
                    !closed.get() &&
                        entry != null &&
                        !entry.invalidated &&
                        registryManager.isTrustEpochStillEnabled(verified.liveDescriptor.component, verified.trustEpoch)
                if (stillValid) {
                    activeConnections[instanceName] = activeConnection
                    inFlightBinds.remove(instanceName)
                    true
                } else {
                    false
                }
            }
        if (!published) {
            return verifiedFailure(verified, PluginBindFailureReason.UNTRUSTED_OR_DISABLED, "连接发布前插件已被禁用或失效")
        }
        return PluginConnectOutcome.Success(activeConnection)
    }

    private fun <T> executeWithTimeout(
        timeoutMs: Long,
        block: () -> T,
    ): T? {
        val future =
            workerExecutor.submit<T?> {
                try {
                    block()
                } catch (_: RemoteException) {
                    null
                } catch (_: RuntimeException) {
                    null
                }
            }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            future.cancel(true)
            null
        } catch (_: Exception) {
            future.cancel(true)
            null
        }
    }

    private fun cleanupFailedBind(
        binder: IBinder,
        deathRecipient: IBinder.DeathRecipient,
        unbind: () -> Unit,
    ) {
        runCatching { binder.unlinkToDeath(deathRecipient, 0) }
        unbind()
    }

    /**
     * 生成全局唯一且严格符合 `[A-Za-z0-9_.]` 约束的隔离服务实例名。
     *
     * @return 合法实例名字符串。
     */
    internal fun nextUniqueInstanceName(): String {
        val seq = instanceCounter.incrementAndGet()
        val suffix = generateRandomToken(INSTANCE_TOKEN_BYTES)
        return "jp.p1.$seq.$suffix"
    }

    private fun generateRandomToken(byteLength: Int): String {
        val bytes = ByteArray(byteLength)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 声明连接管理器默认超时、功能位与令牌长度常量。 */
    internal companion object {
        /** 阶段 0 冻结的冷绑定与首次握手超时阈值（1,500 ms）。 */
        internal const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 1_500L

        /** 宿主默认声明支持的功能位集合（覆盖音频、8/10 位视频、精确逐帧与共享初始化数据）。 */
        internal const val DEFAULT_HOST_FEATURES =
            DecoderPluginContract.FEATURE_AUDIO_DECODE or
                DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE or
                DecoderPluginContract.FEATURE_VIDEO_10BIT_DECODE or
                DecoderPluginContract.FEATURE_FRAME_STEP or
                DecoderPluginContract.FEATURE_SHARED_MEMORY_INIT_DATA

        /** 宿主单插件允许协商的最大并发会话数（支持同一插件同时承载音频与视频双轨）。 */
        internal const val DEFAULT_HOST_MAX_CONCURRENT_SESSIONS = 4

        private const val NONCE_HEX_BYTES = 8
        private const val INSTANCE_TOKEN_BYTES = 4
    }
}
