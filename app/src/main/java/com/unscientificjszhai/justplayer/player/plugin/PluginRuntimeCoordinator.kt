package com.unscientificjszhai.justplayer.player.plugin

import android.content.BroadcastReceiver
import android.os.Build
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 汇总单个第三方插件面向管理列表与详情页展示的不可变视图快照。
 *
 * @property component 服务组件标识。
 * @property displayName 经 [PluginLabelSanitizer] 净化与限长后的安全展示名。
 * @property versionName 插件版本名。
 * @property versionCode 插件长整型版本号。
 * @property signingFingerprints 格式化后的大写冒号分隔 SHA-256 指纹列表。
 * @property minProtocolMajor 清单声明最低协议主版本。
 * @property maxProtocolMajor 清单声明最高协议主版本。
 * @property protocolMinor 清单声明协议次版本。
 * @property status 规范 8 态运行状态（未启用/检查中/可用/使用中/不兼容/不受信任/异常/已隔离）。
 * @property diagnosticCode 当前最优先的脱敏可读诊断分类。
 * @property isAuthorized 是否已在本机 `noBackupFilesDir` 获得信任授权。
 * @property isEnabled 已授权插件当前是否启用。
 * @property isVerified 当前版本是否已通过自检并持有有效能力快照。
 * @property isSignatureChanged 是否因签名变更被撤销旧信任。
 * @property isQuarantined 当前是否处于故障隔离冷却期。
 * @property isInUse 当前是否正被活跃播放会话使用。
 * @property requestedPermissions 插件 APK 静态声明的额外系统权限列表。
 * @property licenseSummary 经净化的静态许可证摘要，未声明时为空。
 * @property nativeAbis 静态扫描到的原生库 ABI 集合。
 * @property devicePrimaryAbi 当前宿主设备主 ABI。
 * @property declaredAudioMimes 未自检前清单声明的音频 MIME 列表（明确标示尚未验证）。
 * @property declaredVideoMimes 未自检前清单声明的视频 MIME 列表（明确标示尚未验证）。
 * @property verifiedSnapshot 已验证通过的不可变能力快照，未验证或已失效时为空。
 * @property crashCountInWindow 当前滚动 10 分钟窗口内累计崩溃次数。
 * @property selfCheckPassed 最近一次手动/首次自检是否通过（未执行过为空）。
 */
data class ManagedPluginSnapshot(
    val component: PluginComponentId,
    val displayName: String,
    val versionName: String,
    val versionCode: Long,
    val signingFingerprints: List<String>,
    val minProtocolMajor: Int,
    val maxProtocolMajor: Int,
    val protocolMinor: Int,
    val status: PluginDisplayStatus,
    val diagnosticCode: PluginDiagnosticCode,
    val isAuthorized: Boolean,
    val isEnabled: Boolean,
    val isVerified: Boolean,
    val isSignatureChanged: Boolean,
    val isQuarantined: Boolean,
    val isInUse: Boolean,
    val requestedPermissions: List<String>,
    val licenseSummary: String,
    val nativeAbis: Set<String>,
    val devicePrimaryAbi: String,
    val declaredAudioMimes: List<String>,
    val declaredVideoMimes: List<String>,
    val verifiedSnapshot: PluginCapabilitiesSnapshot?,
    val crashCountInWindow: Int,
    val selfCheckPassed: Boolean?,
)

/**
 * 宿主全局插件运行态快照，供高级设置入口、插件管理页与播放器动态同步消费。
 *
 * @property plugins 已发现的全部第三方插件 8 态快照列表。
 * @property authorizedComponents 本机 `noBackupFilesDir` 已授权的组件集合（用于换机备份恢复降级检测）。
 * @property enabledCount 当前处于“可用”或“使用中”状态的插件数量。
 * @property activePluginComponents 当前正被播放会话占用的插件组件集合。
 */
data class PluginRuntimeSnapshot(
    val plugins: List<ManagedPluginSnapshot> = emptyList(),
    val authorizedComponents: Set<PluginComponentId> = emptySet(),
    val enabledCount: Int = 0,
    val activePluginComponents: Set<PluginComponentId> = emptySet(),
)

/**
 * 单次授权自检或手动重检的结构化结果。
 *
 * @property succeeded 自检是否成功。
 * @property diagnosticCode 失败时的脱敏可读诊断分类，成功为 [PluginDiagnosticCode.NONE]。
 */
data class PluginSelfCheckResult(
    val succeeded: Boolean,
    val diagnosticCode: PluginDiagnosticCode = PluginDiagnosticCode.NONE,
)

/**
 * 应用级第三方解码器插件运行时协调器（`@Singleton`）。
 *
 * 统一托管 [PluginRegistryManager]、[PluginConnectionManager]、[PluginMemoryBudgetGuard]、
 * 系统包变更广播监听、活跃播放会话追踪以及严格防重入的授权/自检任务队列，
 * 确保重复点击或页面旋转期间对同一组件最多只发起一次隔离绑定与自检，且取消/超时绝不产生隐式授权。
 *
 * @param registryManager 插件发现与防备份信任注册表。
 * @param connectionManager 隔离插件连接与握手管理器。
 * @param budgetGuard 共享内存全局预算守卫。
 * @param appScope 应用级协程作用域，保证旋转或离开页面期间进行中的自检有序完成。
 * @param ioDispatcher 执行跨包绑定、扫描与自检的后台调度器。
 * @param devicePrimaryAbi 当前设备主 ABI 标识。
 * @param registerPackageReceiver 可选的系统包变更广播注册器（JVM 单测可传空）。
 */
@Suppress("TooManyFunctions") // 单一协调中心统一聚合包生命周期、防重入自检、活跃会话追踪与快照投影。
class PluginRuntimeCoordinator internal constructor(
    internal val registryManager: PluginRegistryManager,
    internal val connectionManager: PluginConnectionManager,
    internal val budgetGuard: PluginMemoryBudgetGuard,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val devicePrimaryAbi: String = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
    private val registerPackageReceiver: (() -> BroadcastReceiver?)? = null,
) {
    private val started = AtomicBoolean(false)
    private val refreshInFlight = AtomicBoolean(false)
    private val refreshPending = AtomicBoolean(false)
    private var packageReceiver: BroadcastReceiver? = null
    private val activeComponents = ConcurrentHashMap.newKeySet<PluginComponentId>()
    private val inFlightChecks = ConcurrentHashMap<PluginComponentId, Deferred<PluginSelfCheckResult>>()
    private val transientCheckFailure = ConcurrentHashMap<PluginComponentId, PluginDiagnosticCode>()
    private val lastSelfCheckResult = ConcurrentHashMap<PluginComponentId, Boolean>()
    private val snapshotFlow = MutableStateFlow(PluginRuntimeSnapshot())

    /** 实时反映已发现插件 8 态、本机授权集合与活跃使用状态的不可变流。 */
    val snapshot: StateFlow<PluginRuntimeSnapshot> = snapshotFlow.asStateFlow()

    init {
        registryManager.addStateChangeListener { refreshSnapshot() }
        registryManager.addInvalidationListener { component, _ ->
            activeComponents.remove(component)
            refreshSnapshot()
        }
    }

    /**
     * 启动协调器：幂等注册系统包变更广播并执行首次静态扫描对账（零绑定）。
     */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        packageReceiver = runCatching { registerPackageReceiver?.invoke() }.getOrNull()
        refreshInstalledPlugins()
    }

    /**
     * 在后台调度器异步启动协调器：幂等注册系统包变更广播并执行首次静态扫描对账（零绑定），
     * 避免在应用冷启动主线程阻塞执行系统包管理跨进程查询。
     */
    fun startAsync() {
        if (!started.compareAndSet(false, true)) return
        appScope.launch(ioDispatcher) {
            packageReceiver = runCatching { registerPackageReceiver?.invoke() }.getOrNull()
            refreshPending.set(true)
            if (refreshInFlight.compareAndSet(false, true)) {
                drainPendingRefreshesOnCurrentWorker()
            }
        }
    }

    /**
     * 执行一次静态插件扫描与防备份信任库对账（适用于启动、回到前台及设置页手动刷新）。
     */
    fun refreshInstalledPlugins() {
        registryManager.reconcileInstalledPlugins()
        refreshSnapshot()
    }

    /**
     * 在后台调度器异步执行静态插件扫描与防备份信任库对账；若已有在途刷新任务，则置位尾随合并标记，
     * 在当前轮扫描结束后自动补跑一轮（绝不吞掉切回前台时刚安装的新插件，也不因连续触发产生排队堆积）。
     */
    fun refreshInstalledPluginsAsync() {
        refreshPending.set(true)
        if (!refreshInFlight.compareAndSet(false, true)) return
        appScope.launch(ioDispatcher) {
            drainPendingRefreshesOnCurrentWorker()
        }
    }

    private fun drainPendingRefreshesOnCurrentWorker() {
        var keepRunning = true
        while (keepRunning) {
            try {
                while (true) {
                    refreshPending.set(false)
                    refreshInstalledPlugins()
                    if (!refreshPending.get()) {
                        break
                    }
                }
            } finally {
                refreshInFlight.set(false)
            }
            keepRunning = refreshPending.get() && refreshInFlight.compareAndSet(false, true)
        }
    }

    /**
     * 标记某插件已被播放会话激活使用或释放，实时驱动列表“可用 ↔ 使用中”状态切换。
     *
     * @param component 目标插件服务组件标识。
     * @param active 为真表示正在播放使用中，为假表示已停止或切换至其他后端。
     */
    fun setPluginActiveInPlayback(
        component: PluginComponentId,
        active: Boolean,
    ) {
        val changed =
            if (active) {
                activeComponents.add(component)
            } else {
                activeComponents.remove(component)
            }
        if (changed) refreshSnapshot()
    }

    /**
     * 清除所有活跃播放插件标记（在播放引擎停止或释放时兜底调用）。
     */
    fun clearActivePlaybackPlugins() {
        if (activeComponents.isNotEmpty()) {
            activeComponents.clear()
            refreshSnapshot()
        }
    }

    /**
     * 首次确认启用某插件并执行隔离绑定自检（严格防重入）。
     *
     * 重复点击或旋转期间对同一组件共享同一在途 [Deferred]，最多发起一次跨包绑定。
     * 若自检失败或超时，立即撤销刚写入的临时授权，绝不残留隐式授权，并记录脱敏诊断原因。
     *
     * @param component 目标插件服务组件标识。
     * @return 自检通过或失败的脱敏结构化结果。
     */
    suspend fun authorizeAndSelfCheck(component: PluginComponentId): PluginSelfCheckResult =
        runSingleFlightCheck(component) {
            transientCheckFailure.remove(component)
            val existing = registryManager.getTrustedRecord(component)
            val createdTemporaryAuth = existing == null
            if (existing == null) {
                val authorized = registryManager.authorizePlugin(component)
                if (authorized == null) {
                    val live = registryManager.getDiscoveredPlugins().firstOrNull { it.component == component }
                    val diag =
                        live?.let { PluginDiagnosticsMapper.fromComplianceIssues(it.complianceIssues) }
                            ?: PluginDiagnosticCode.SERVICE_MISCONFIGURED
                    transientCheckFailure[component] = diag
                    lastSelfCheckResult[component] = false
                    return@runSingleFlightCheck PluginSelfCheckResult(succeeded = false, diagnosticCode = diag)
                }
            } else if (!existing.enabled) {
                registryManager.setPluginEnabled(component, enabled = true)
            }

            val outcome =
                connectionManager.connectAndVerify(
                    component = component,
                    allowQuarantined = false,
                    resetFailureHistoryOnSuccess = true,
                )
            when (outcome) {
                is PluginConnectOutcome.Success -> {
                    outcome.connection.close()
                    transientCheckFailure.remove(component)
                    lastSelfCheckResult[component] = true
                    PluginSelfCheckResult(succeeded = true, diagnosticCode = PluginDiagnosticCode.NONE)
                }

                is PluginConnectOutcome.Failure -> {
                    // 首次启用自检失败或超时必须回滚临时授权，杜绝隐式授权残留
                    if (createdTemporaryAuth) {
                        registryManager.revokePlugin(component)
                    } else if (!existing.enabled) {
                        registryManager.setPluginEnabled(component, enabled = false)
                    }
                    val diag = mapBindFailureWithStaticContext(component, outcome.reason)
                    transientCheckFailure[component] = diag
                    lastSelfCheckResult[component] = false
                    PluginSelfCheckResult(succeeded = false, diagnosticCode = diag)
                }
            }
        }

    /**
     * 对已授权插件执行手动重新自检或解除故障隔离（严格防重入）。
     *
     * 自检通过时清零崩溃历史并解除隔离；自检失败时保持原有隔离状态不变并更新脱敏诊断原因。
     *
     * @param component 目标插件服务组件标识。
     * @return 自检结果。
     */
    suspend fun recheckAndRecover(component: PluginComponentId): PluginSelfCheckResult =
        runSingleFlightCheck(component) {
            val record = registryManager.getTrustedRecord(component)
            if (record == null) {
                return@runSingleFlightCheck PluginSelfCheckResult(
                    succeeded = false,
                    diagnosticCode = PluginDiagnosticCode.SIGNATURE_CHANGED,
                )
            }
            val wasDisabled = !record.enabled
            if (wasDisabled) {
                registryManager.setPluginEnabled(component, enabled = true)
            }
            val outcome =
                connectionManager.connectAndVerify(
                    component = component,
                    allowQuarantined = true,
                    resetFailureHistoryOnSuccess = true,
                )
            when (outcome) {
                is PluginConnectOutcome.Success -> {
                    outcome.connection.close()
                    if (wasDisabled) {
                        registryManager.setPluginEnabled(component, enabled = false)
                    }
                    transientCheckFailure.remove(component)
                    lastSelfCheckResult[component] = true
                    PluginSelfCheckResult(succeeded = true, diagnosticCode = PluginDiagnosticCode.NONE)
                }

                is PluginConnectOutcome.Failure -> {
                    if (wasDisabled) {
                        registryManager.setPluginEnabled(component, enabled = false)
                    }
                    val diag = mapBindFailureWithStaticContext(component, outcome.reason)
                    transientCheckFailure[component] = diag
                    lastSelfCheckResult[component] = false
                    PluginSelfCheckResult(succeeded = false, diagnosticCode = diag)
                }
            }
        }

    /**
     * 启用或禁用已授权插件（禁用保留身份与偏好，并立即断开活跃会话触发播放恢复）。
     *
     * @param component 目标插件组件标识。
     * @param enabled 为真表示启用，为假表示禁用。
     * @return 操作是否生效；若尝试启用但尚无有效当前版本自检快照则返回假（提示调用方走自检流程）。
     */
    fun setEnabled(
        component: PluginComponentId,
        enabled: Boolean,
    ): Boolean {
        val record = registryManager.getTrustedRecord(component) ?: return false
        if (!enabled) {
            activeComponents.remove(component)
            registryManager.setPluginEnabled(component, enabled = false)
            refreshSnapshot()
            return true
        }
        val live = registryManager.getDiscoveredPlugins().firstOrNull { it.component == component } ?: return false
        val hasValidSnapshot =
            record.capabilitySnapshot != null && record.capabilitySnapshot.versionCode == live.versionCode
        if (!hasValidSnapshot || record.isQuarantined(registryManager.currentTimeMs())) {
            return false
        }
        registryManager.setPluginEnabled(component, enabled = true)
        transientCheckFailure.remove(component)
        refreshSnapshot()
        return true
    }

    /**
     * 撤销指定插件的本机信任授权并立即关闭全部活跃连接。
     *
     * @param component 目标插件组件标识。
     * @return 是否实际移除了信任记录。
     */
    fun revokeTrust(component: PluginComponentId): Boolean {
        activeComponents.remove(component)
        transientCheckFailure.remove(component)
        lastSelfCheckResult.remove(component)
        val removed = registryManager.revokePlugin(component)
        refreshSnapshot()
        return removed
    }

    /**
     * 为当前活跃的 [PluginConnectionManager] 构造可供 `ExoFfmpegPlayerEngine` 使用的音频会话打开器。
     *
     * @return 基于本协调器单例连接管理器与预算守卫的 [PluginAudioSessionOpener]。
     */
    internal fun createAudioSessionOpener(): PluginAudioSessionOpener =
        DefaultPluginAudioSessionOpener(connectionManager = connectionManager, budgetGuard = budgetGuard)

    /**
     * 为当前活跃的 [PluginConnectionManager] 构造可供 `ExoFfmpegPlayerEngine` 使用的 8 位视频会话打开器。
     *
     * @return 基于本协调器单例连接管理器与预算守卫的 [PluginVideoSessionOpener]。
     */
    internal fun createVideoSessionOpener(): PluginVideoSessionOpener =
        DefaultPluginVideoSessionOpener(connectionManager = connectionManager, budgetGuard = budgetGuard)

    /**
     * 立即重新投影全部已发现插件的 8 态快照并推送到 [snapshot]。
     */
    fun refreshSnapshot() {
        val discovered = registryManager.getDiscoveredPlugins()
        val trustedMap = registryManager.getAllTrustedRecords()
        val sigChanged = registryManager.getSignatureChangedComponents()
        val nowMs = registryManager.currentTimeMs()
        val checkingSet = inFlightChecks.keys.toSet()
        val activeSet = activeComponents.toSet()

        val items =
            discovered.map { desc ->
                projectManagedSnapshot(
                    desc = desc,
                    record = trustedMap[desc.component],
                    isSignatureChanged = desc.component in sigChanged,
                    isChecking = desc.component in checkingSet,
                    isInUse = desc.component in activeSet,
                    nowMs = nowMs,
                )
            }
        val enabledCount =
            items.count { it.status == PluginDisplayStatus.AVAILABLE || it.status == PluginDisplayStatus.IN_USE }
        snapshotFlow.value =
            PluginRuntimeSnapshot(
                plugins = items,
                authorizedComponents = trustedMap.keys,
                enabledCount = enabledCount,
                activePluginComponents = activeSet,
            )
    }

    private suspend fun runSingleFlightCheck(
        component: PluginComponentId,
        block: suspend () -> PluginSelfCheckResult,
    ): PluginSelfCheckResult {
        var createdDeferred: Deferred<PluginSelfCheckResult>? = null
        val deferred =
            inFlightChecks.computeIfAbsent(component) {
                appScope
                    .async(ioDispatcher) {
                        try {
                            block()
                        } finally {
                            inFlightChecks.remove(component)
                            refreshSnapshot()
                        }
                    }.also { createdDeferred = it }
            }
        if (createdDeferred != null) {
            refreshSnapshot()
        }
        return deferred.await()
    }

    private fun mapBindFailureWithStaticContext(
        component: PluginComponentId,
        reason: PluginBindFailureReason,
    ): PluginDiagnosticCode {
        if (reason == PluginBindFailureReason.ABI_OR_PAGE_ALIGNMENT_ERROR) {
            val live = registryManager.getDiscoveredPlugins().firstOrNull { it.component == component }
            if (live != null && PluginComplianceIssue.MISSING_ABI in live.complianceIssues) {
                return PluginDiagnosticCode.MISSING_ABI
            }
        }
        return PluginDiagnosticsMapper.fromBindFailure(reason)
    }

    @Suppress("CyclomaticComplexMethod") // 严格按 8 态互斥优先级（检查中 > 不兼容 > 已隔离 > 异常 > 不受信任 > 未启用 > 使用中 > 可用）投影。
    private fun projectManagedSnapshot(
        desc: DiscoveredPluginDescriptor,
        record: TrustedPluginRecord?,
        isSignatureChanged: Boolean,
        isChecking: Boolean,
        isInUse: Boolean,
        nowMs: Long,
    ): ManagedPluginSnapshot {
        val isAuthorized = record != null && record.trustKey.signingCertSha256s == desc.signingCertSha256s
        val isQuarantined = isAuthorized && record.isQuarantined(nowMs)
        val verifiedSnapshot = record?.capabilitySnapshot?.takeIf { isAuthorized && it.versionCode == desc.versionCode }
        val transientFailure = transientCheckFailure[desc.component]
        val storedFailure =
            record?.let {
                PluginDiagnosticsMapper.fromStoredFailureReason(it.lastFailureReason, isQuarantined)
            } ?: PluginDiagnosticCode.NONE

        val status: PluginDisplayStatus
        val diagnostic: PluginDiagnosticCode
        when {
            isChecking -> {
                status = PluginDisplayStatus.CHECKING
                diagnostic = PluginDiagnosticCode.NONE
            }

            !desc.isCompliant -> {
                status = PluginDisplayStatus.INCOMPATIBLE
                diagnostic = PluginDiagnosticsMapper.fromComplianceIssues(desc.complianceIssues)
            }

            isQuarantined -> {
                status = PluginDisplayStatus.QUARANTINED
                diagnostic =
                    if (storedFailure != PluginDiagnosticCode.NONE) {
                        storedFailure
                    } else {
                        PluginDiagnosticCode.CRASH_QUARANTINED
                    }
            }

            transientFailure != null && transientFailure != PluginDiagnosticCode.NONE -> {
                status = PluginDisplayStatus.ERROR
                diagnostic = transientFailure
            }

            !isAuthorized -> {
                status = PluginDisplayStatus.UNTRUSTED
                diagnostic = if (isSignatureChanged) PluginDiagnosticCode.SIGNATURE_CHANGED else PluginDiagnosticCode.NONE
            }

            !record.enabled -> {
                status = PluginDisplayStatus.DISABLED
                diagnostic = storedFailure
            }

            verifiedSnapshot == null -> {
                status = PluginDisplayStatus.ERROR
                diagnostic =
                    if (storedFailure != PluginDiagnosticCode.NONE) {
                        storedFailure
                    } else {
                        PluginDiagnosticCode.VERSION_UPDATED_RECHECK_REQUIRED
                    }
            }

            isInUse -> {
                status = PluginDisplayStatus.IN_USE
                diagnostic = PluginDiagnosticCode.NONE
            }

            else -> {
                status = PluginDisplayStatus.AVAILABLE
                diagnostic = PluginDiagnosticCode.NONE
            }
        }

        return ManagedPluginSnapshot(
            component = desc.component,
            displayName = PluginLabelSanitizer.sanitizeDisplayName(desc.displayName, desc.component.packageName),
            versionName = desc.versionName.ifBlank { desc.versionCode.toString() },
            versionCode = desc.versionCode,
            signingFingerprints = desc.signingCertSha256s.sorted().map(PluginLabelSanitizer::formatFingerprint),
            minProtocolMajor = desc.minProtocolMajor,
            maxProtocolMajor = desc.maxProtocolMajor,
            protocolMinor = desc.protocolMinor,
            status = status,
            diagnosticCode = diagnostic,
            isAuthorized = isAuthorized,
            isEnabled = record?.enabled == true,
            isVerified = verifiedSnapshot != null,
            isSignatureChanged = isSignatureChanged,
            isQuarantined = isQuarantined,
            isInUse = isInUse,
            requestedPermissions = desc.requestedPermissions,
            licenseSummary = PluginLabelSanitizer.sanitizeMetadataText(desc.licenseSummary),
            nativeAbis = desc.nativeAbis,
            devicePrimaryAbi = devicePrimaryAbi,
            declaredAudioMimes = desc.declaredAudioMimes,
            declaredVideoMimes = desc.declaredVideoMimes,
            verifiedSnapshot = verifiedSnapshot,
            crashCountInWindow = if (isAuthorized) record.consecutiveFailureCount else 0,
            selfCheckPassed = lastSelfCheckResult[desc.component],
        )
    }
}
