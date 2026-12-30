package com.unscientificjszhai.justplayer.player.plugin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build

/**
 * 插件注册表在信任撤销、签名变更、卸载或版本刷新时触发的活跃会话失效监听器。
 */
internal fun interface PluginInvalidationListener {
    /**
     * 通知调用方指定插件的信任状态已作废或发生破坏性变更，应立即终止其全部活跃会话并废弃缓冲池。
     *
     * @param component 受影响的插件服务组件标识。
     * @param reason 触发失效的原因说明。
     */
    fun onPluginInvalidated(
        component: PluginComponentId,
        reason: String,
    )
}

/**
 * 宿主侧解码器插件注册表、授权与包生命周期复核中心（工作包 1.1）。
 *
 * 职责与不变式：
 * - 未授权插件绝不发起绑定或自检；
 * - 同签名更新使旧能力快照失效（需重新握手自检），但保留用户信任开关；
 * - 卸载、用户撤销或未认可的签名证书变化立即移除信任、终止活跃会话并清理引用；
 * - 区分 `ACTION_PACKAGE_REPLACED` 与真正卸载（`EXTRA_REPLACING=false`），同时支持启动/回到前台全量复核。
 *
 * @param discoverySource 静态插件发现与组件重验源。
 * @param trustStore 物理隔离在 `noBackupFilesDir` 的防备份信任存储。
 * @param clockMs 可注入的单调/墙钟毫秒时钟，便于 JVM 单测确定性验证隔离冷却。
 */
@Suppress("TooManyFunctions") // 单一职责集中管理插件静态发现对账、信任授权、包事件监听与 TOCTOU 重验。
internal class PluginRegistryManager(
    private val discoverySource: PluginDiscoverySource,
    private val trustStore: PluginTrustStore,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val discoveredByComponent = linkedMapOf<PluginComponentId, DiscoveredPluginDescriptor>()
    private val trustedByComponent = linkedMapOf<PluginComponentId, TrustedPluginRecord>()
    private val signatureChangedComponents = linkedSetOf<PluginComponentId>()
    private val invalidationListeners = linkedSetOf<PluginInvalidationListener>()
    private val stateChangeListeners = linkedSetOf<() -> Unit>()
    private val recordedCrashSessionIds = linkedSetOf<String>()
    private val activeSessionTrustEpochs = linkedMapOf<String, Long>()
    private val retiredSessionTrustEpochs = linkedMapOf<String, Long>()
    private val trustEpochByComponent = linkedMapOf<PluginComponentId, Long>()
    private var nextTrustEpoch = 0L
    private var syntheticFailureSeq = 0L
    private var initialReconcileCompleted = false

    init {
        synchronized(lock) {
            trustedByComponent.putAll(trustStore.loadAll())
            trustedByComponent.keys.forEach { comp ->
                trustEpochByComponent[comp] = ++nextTrustEpoch
            }
        }
    }

    /**
     * 注册插件失效监听器。
     *
     * @param listener 收到撤销、卸载或签名不匹配通知的回调。
     */
    fun addInvalidationListener(listener: PluginInvalidationListener) {
        synchronized(lock) { invalidationListeners += listener }
    }

    /**
     * 注销已注册的插件失效监听器。
     *
     * @param listener 目标监听器。
     */
    fun removeInvalidationListener(listener: PluginInvalidationListener) {
        synchronized(lock) { invalidationListeners -= listener }
    }

    /**
     * 注册插件发现、授权、健康状态变更观察回调，供设置页与运行时协调器同步刷新快照。
     *
     * @param listener 状态变更通知回调。
     */
    fun addStateChangeListener(listener: () -> Unit) {
        synchronized(lock) { stateChangeListeners += listener }
    }

    /**
     * 执行静态扫描并与防备份信任存储对账（适用于应用启动、回到前台或包变更后复核）。
     *
     * - 已卸载或组件消失的信任记录立即清除并通知失效；
     * - 签名证书集合发生变化的组件立即清除信任并通知失效；
     * - 同签名版本号变化时保留信任但清空旧 [PluginCapabilitiesSnapshot] 强制重新自检；
     * - 静态合规性破坏时通知失效。
     *
     * @return 当前扫描到的全部第三方插件描述列表。
     */
    fun reconcileInstalledPlugins(): List<DiscoveredPluginDescriptor> {
        val scanned = discoverySource.discoverInstalledPlugins()
        val scannedMap = scanned.associateBy { it.component }
        val toInvalidate = mutableListOf<Pair<PluginComponentId, String>>()

        synchronized(lock) {
            discoveredByComponent.clear()
            discoveredByComponent.putAll(scannedMap)

            val existingTrusted = trustStore.loadAll()
            trustedByComponent.clear()
            trustedByComponent.putAll(existingTrusted)
            existingTrusted.keys.forEach { comp ->
                if (comp !in trustEpochByComponent) {
                    trustEpochByComponent[comp] = ++nextTrustEpoch
                }
            }

            val iterator = trustedByComponent.entries.iterator()
            while (iterator.hasNext()) {
                val (component, record) = iterator.next()
                val current = scannedMap[component]
                when {
                    current == null -> {
                        iterator.remove()
                        trustStore.remove(component)
                        signatureChangedComponents.remove(component)
                        bumpTrustEpochLocked(component)
                        toInvalidate += component to "package_or_service_removed"
                    }

                    current.signingCertSha256s != record.trustKey.signingCertSha256s -> {
                        iterator.remove()
                        trustStore.remove(component)
                        signatureChangedComponents.add(component)
                        bumpTrustEpochLocked(component)
                        toInvalidate += component to "signature_changed"
                    }

                    isInstallationInstanceChanged(record, current) -> {
                        // 宿主停运期间卸载后重新安装（应用 UID 或首次安装时间变化）：视为全新安装实例，严禁沿用旧授权
                        iterator.remove()
                        trustStore.remove(component)
                        signatureChangedComponents.remove(component)
                        bumpTrustEpochLocked(component)
                        toInvalidate += component to REASON_REINSTALLED_NEW_INSTANCE
                    }

                    !current.isCompliant -> {
                        val updated = record.copy(capabilitySnapshot = null)
                        trustedByComponent[component] = updated
                        trustStore.upsert(updated)
                        bumpTrustEpochLocked(component)
                        toInvalidate += component to "compliance_lost:${current.complianceIssues.joinToString(",")}"
                    }

                    current.versionCode != record.installedVersionCode -> {
                        // 同签名原地覆盖升级（UID 与首次安装时间未变）：保留信任但使旧能力快照立即失效，要求重新握手自检
                        val updated =
                            record.copy(
                                installedVersionCode = current.versionCode,
                                capabilitySnapshot = null,
                                consecutiveFailureCount = 0,
                                quarantinedUntilEpochMs = 0L,
                                lastFailureReason = null,
                            )
                        trustedByComponent[component] = updated
                        trustStore.upsert(updated)
                        bumpTrustEpochLocked(component)
                        toInvalidate += component to "same_signature_updated_snapshot_invalidated"
                    }
                }
            }
            initialReconcileCompleted = true
        }

        toInvalidate.forEach { (component, reason) -> notifyInvalidated(component, reason) }
        notifyStateChanged()
        return scanned
    }

    /**
     * 处理系统包变更事件，精确区分同包替换与彻底卸载。
     *
     * @param action Android 包广播 Action（`ACTION_PACKAGE_ADDED` / `REPLACED` / `REMOVED` / `CHANGED`）。
     * @param packageName 发生变更的应用包名。
     * @param isReplacing 广播携带的 `Intent.EXTRA_REPLACING` 标志。
     */
    fun onPackageEvent(
        action: String,
        packageName: String,
        isReplacing: Boolean,
    ) {
        if (packageName.isBlank()) return
        if (action == Intent.ACTION_PACKAGE_REMOVED && !isReplacing) {
            val removedComponents =
                synchronized(lock) {
                    val removed = trustStore.removeByPackage(packageName)
                    removed.forEach { comp ->
                        trustedByComponent.remove(comp)
                        bumpTrustEpochLocked(comp)
                    }
                    discoveredByComponent.keys.removeAll { it.packageName == packageName }
                    signatureChangedComponents.removeAll { it.packageName == packageName }
                    removed
                }
            removedComponents.forEach { component ->
                notifyInvalidated(component, "package_uninstalled")
            }
            notifyStateChanged()
            return
        }
        reconcileInstalledPlugins()
    }

    /**
     * 授予指定已发现且静态合规的插件信任并持久化至 `noBackupFilesDir`。
     *
     * @param component 目标插件服务组件标识。
     * @param priority 初始选路优先级（数值越小越优先）。
     * @return 写入成功时返回对应的 [TrustedPluginRecord]；未发现或不合规时返回空。
     */
    fun authorizePlugin(
        component: PluginComponentId,
        priority: Int = 100,
    ): TrustedPluginRecord? {
        val latest = discoverySource.queryPluginComponent(component) ?: return null
        if (!latest.isCompliant) return null
        val record =
            TrustedPluginRecord(
                trustKey = latest.toTrustKey(),
                enabled = true,
                priority = priority,
                installedVersionCode = latest.versionCode,
                capabilitySnapshot = null,
                installedAppUid = latest.installedAppUid,
                firstInstallTimeEpochMs = latest.firstInstallTimeEpochMs,
            )
        synchronized(lock) {
            discoveredByComponent[component] = latest
            trustedByComponent[component] = record
            signatureChangedComponents.remove(component)
            bumpTrustEpochLocked(component)
            trustStore.upsert(record)
        }
        notifyStateChanged()
        return record
    }

    /**
     * 撤销指定插件的信任授权、清除防备份存储记录并立即通知终止其活跃会话。
     *
     * @param component 目标插件服务组件标识。
     * @return 若原本存在信任记录并已撤销则返回真。
     */
    fun revokePlugin(component: PluginComponentId): Boolean {
        val removed =
            synchronized(lock) {
                trustedByComponent.remove(component)
                bumpTrustEpochLocked(component)
                trustStore.remove(component)
            }
        notifyInvalidated(component, "user_revoked")
        notifyStateChanged()
        return removed
    }

    /**
     * 启用或禁用已授权插件；禁用时立即触发活跃会话失效。
     *
     * @param component 目标插件服务组件标识。
     * @param enabled 是否允许参与选路。
     * @return 更新后的信任记录；插件未授权时返回空。
     */
    fun setPluginEnabled(
        component: PluginComponentId,
        enabled: Boolean,
    ): TrustedPluginRecord? {
        val updated =
            synchronized(lock) {
                val existing = trustedByComponent[component] ?: return null
                val next = existing.copy(enabled = enabled)
                trustedByComponent[component] = next
                if (!enabled || existing.enabled != enabled) {
                    bumpTrustEpochLocked(component)
                }
                trustStore.upsert(next)
                next
            }
        if (!enabled) {
            notifyInvalidated(component, "user_disabled")
        }
        notifyStateChanged()
        return updated
    }

    /**
     * 在隔离自检通过后保存与当前组件、签名和版本号绑定的不可变能力快照。
     *
     * 默认在同版本常规播放握手时保留滚动 10 分钟崩溃统计，仅在插件版本变化或用户显式请求
     * [resetFailureHistory]（如设置页“重新自检 / 解除隔离”）时才清零故障计数与隔离期限。
     *
     * @param trustKey 本次自检确认的信任键。
     * @param snapshot 不可变能力快照。
     * @param resetFailureHistory 是否由用户手动自检显式清零故障统计与隔离状态，默认 `false`。
     * @param expectedTrustEpoch 可选的绑定前信任纪元，非空时必须在锁内严格匹配防止绑定中途禁用/撤销竞态。
     * @param requireEnabled 为真时仅当插件当前仍处于启用状态才允许保存快照。
     * @return 保存成功返回真；若信任已被撤销、已禁用、纪元变更或签名不匹配则返回假。
     */
    fun recordVerifiedCapabilities(
        trustKey: PluginTrustKey,
        snapshot: PluginCapabilitiesSnapshot,
        resetFailureHistory: Boolean = false,
        expectedTrustEpoch: Long? = null,
        requireEnabled: Boolean = false,
    ): Boolean =
        synchronized(lock) {
            val existing = trustedByComponent[trustKey.component] ?: return false
            if (existing.trustKey != trustKey) return false
            if (requireEnabled && !existing.enabled) return false
            if (expectedTrustEpoch != null && trustEpochByComponent[trustKey.component] != expectedTrustEpoch) {
                return false
            }
            if (!resetFailureHistory && existing.isQuarantined(clockMs())) return false
            val shouldClearHistory = resetFailureHistory || existing.crashTrackedVersionCode != snapshot.versionCode
            val updated =
                if (shouldClearHistory) {
                    existing.copy(
                        installedVersionCode = snapshot.versionCode,
                        capabilitySnapshot = snapshot,
                        consecutiveFailureCount = 0,
                        crashTimestampsMs = emptyList(),
                        crashTrackedVersionCode = snapshot.versionCode,
                        quarantinedUntilEpochMs = 0L,
                        lastFailureReason = null,
                    )
                } else {
                    existing.copy(
                        installedVersionCode = snapshot.versionCode,
                        capabilitySnapshot = snapshot,
                    )
                }
            trustedByComponent[trustKey.component] = updated
            trustStore.upsert(updated)
            true
        }.also { saved ->
            if (saved) notifyStateChanged()
        }

    /**
     * 检查指定组件当前的信任/启用状态是否仍匹配绑定前记录的 [expectedTrustEpoch] 且仍处于启用态。
     *
     * @param component 目标插件组件标识。
     * @param expectedTrustEpoch 绑定前快照的信任纪元。
     * @return 仍已授权、已启用且纪元完全一致时返回真。
     */
    fun isTrustEpochStillEnabled(
        component: PluginComponentId,
        expectedTrustEpoch: Long,
    ): Boolean =
        synchronized(lock) {
            val record = trustedByComponent[component] ?: return false
            record.enabled && trustEpochByComponent[component] == expectedTrustEpoch
        }

    /**
     * 将具体解码会话标识登记为活跃会话并绑定其通过绑定前安全重验时的信任/启用纪元。
     *
     * 活跃会话在连接释放调用 [retireSessionTrustEpoch] 前常驻不参与退役队列淘汰，
     * 避免被期间大量其他短命连接挤出而漏检迟到崩溃。
     *
     * @param component 目标插件服务组件标识。
     * @param sessionId 本次解码会话唯一标识。
     * @param trustEpoch 绑定建立时锁定的信任纪元编号。
     */
    fun bindSessionTrustEpoch(
        component: PluginComponentId,
        sessionId: String,
        trustEpoch: Long,
    ) {
        if (sessionId.isBlank()) return
        val key = sessionEpochKey(component, sessionId)
        synchronized(lock) {
            retiredSessionTrustEpochs.remove(key)
            activeSessionTrustEpochs[key] = trustEpoch
            while (activeSessionTrustEpochs.size > MAX_ACTIVE_SESSION_EPOCHS_GUARD) {
                val eldest = activeSessionTrustEpochs.keys.iterator().next()
                activeSessionTrustEpochs.remove(eldest)
            }
        }
    }

    /**
     * 在绑定失败退出或活跃连接释放关闭时，将对应会话的信任纪元记录从活跃表迁入有界退役缓存，
     * 以继续拦截该已关闭会话的迟到崩溃上报同时保证全局内存有界。
     *
     * @param component 目标插件服务组件标识。
     * @param sessionId 已关闭或结束绑定的解码会话唯一标识。
     */
    fun retireSessionTrustEpoch(
        component: PluginComponentId,
        sessionId: String,
    ) {
        if (sessionId.isBlank()) return
        val key = sessionEpochKey(component, sessionId)
        synchronized(lock) {
            val epoch = activeSessionTrustEpochs.remove(key) ?: return
            retiredSessionTrustEpochs.remove(key)
            retiredSessionTrustEpochs[key] = epoch
            while (retiredSessionTrustEpochs.size > MAX_RETIRED_SESSION_EPOCHS) {
                val eldest = retiredSessionTrustEpochs.keys.iterator().next()
                retiredSessionTrustEpochs.remove(eldest)
            }
        }
    }

    /**
     * 记录一次绑定或运行时故障（便捷重载，自动生成独立会话键并按 [PluginFailureCategory.CRASH_OR_TIMEOUT] 计入滚动窗口）。
     *
     * @param component 目标插件服务组件标识。
     * @param reason 故障原因标识。
     * @param expectedTrustEpoch 可选的绑定前信任纪元；非空且与当前纪元不一致时拒绝计入新纪元崩溃统计。
     * @return 更新后的信任记录；未信任时返回空。
     */
    fun recordFailure(
        component: PluginComponentId,
        reason: String,
        expectedTrustEpoch: Long? = null,
    ): TrustedPluginRecord? {
        val (versionCode, sid) =
            synchronized(lock) {
                val ver = trustedByComponent[component]?.installedVersionCode ?: 0L
                ver to "bind_${++syntheticFailureSeq}"
            }
        return recordSessionFailure(
            component = component,
            pluginVersionCode = versionCode,
            sessionId = sid,
            category = PluginFailureCategory.CRASH_OR_TIMEOUT,
            reason = reason,
            expectedTrustEpoch = expectedTrustEpoch,
        )
    }

    /**
     * 按故障分类、会话键与信任纪元记录一次插件故障：
     * - [PluginFailureCategory.UNSUPPORTED_FORMAT] 与 [PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL] 不计入崩溃统计；
     * - [PluginFailureCategory.INVALID_SHARED_DESCRIPTOR] 即使跨越禁用或信任纪元仍立即隔离并通知终止活跃会话；
     * - [PluginFailureCategory.CRASH_OR_TIMEOUT] 仅在插件当前启用且归属当前活跃信任纪元时按 `sessionId` 去重计数
     *   （拒绝快速禁用再启用后旧纪元会话的迟到崩溃污染），仅统计同一插件版本在滚动 10 分钟（[QUARANTINE_WINDOW_MS]）
     *   内的独立崩溃，第 2 次仍允许新媒体使用，第 3 次达到阈值后阻止自动选路（版本变化自动清零旧统计）。
     *
     * @param component 目标插件服务组件标识。
     * @param pluginVersionCode 发生故障时的插件版本号。
     * @param sessionId 本次独立解码会话标识，用于重复死亡/超时通知去重及归属纪元查询。
     * @param category 故障语义分类。
     * @param reason 脱敏故障原因说明。
     * @param expectedTrustEpoch 可选的显式会话所属信任纪元；为空时自动回查 [bindSessionTrustEpoch] 记录的纪元。
     * @return 更新后的信任记录；插件未授权或该分类不记录崩溃时返回当前记录或空。
     */
    @Suppress("ReturnCount") // 按故障语义分类、纪元有效性、去重与窗口修剪分段早返回。
    fun recordSessionFailure(
        component: PluginComponentId,
        pluginVersionCode: Long,
        sessionId: String,
        category: PluginFailureCategory,
        reason: String,
        expectedTrustEpoch: Long? = null,
    ): TrustedPluginRecord? {
        if (category == PluginFailureCategory.UNSUPPORTED_FORMAT ||
            category == PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL
        ) {
            return synchronized(lock) { trustedByComponent[component] }
        }
        val now = clockMs()
        val dedupKey = "${component.flattenedKey}#$pluginVersionCode#$sessionId"
        var shouldInvalidate = false
        val updated =
            synchronized(lock) {
                val existing = trustedByComponent[component] ?: return null
                val sessionKey = sessionEpochKey(component, sessionId)
                val effectiveEpoch =
                    expectedTrustEpoch ?: activeSessionTrustEpochs[sessionKey] ?: retiredSessionTrustEpochs[sessionKey]
                val isStaleEpoch = effectiveEpoch != null && trustEpochByComponent[component] != effectiveEpoch
                val isSupersededVersion =
                    existing.installedVersionCode > 0L && pluginVersionCode in 1L until existing.installedVersionCode
                val staleOrDisabledSession = !existing.enabled || isStaleEpoch || isSupersededVersion
                // 禁用、快速启停或同签名升级会淘汰旧纪元/旧版本会话，其迟到普通崩溃不得污染新纪元或重置新版窗口；非法描述符仍须无条件隔离。
                if (category == PluginFailureCategory.CRASH_OR_TIMEOUT &&
                    (staleOrDisabledSession || !recordedCrashSessionIds.add(dedupKey))
                ) {
                    return existing
                }
                if (recordedCrashSessionIds.size > MAX_DEDUP_SESSION_KEYS) {
                    val first = recordedCrashSessionIds.iterator().next()
                    recordedCrashSessionIds.remove(first)
                }
                val sameVersion = existing.crashTrackedVersionCode == pluginVersionCode
                val windowStart = now - QUARANTINE_WINDOW_MS
                val recentCrashes =
                    if (sameVersion) {
                        existing.crashTimestampsMs.filter { ts -> ts in windowStart..now }
                    } else {
                        emptyList()
                    }
                val nextCrashes = recentCrashes + now
                val shouldQuarantine =
                    category == PluginFailureCategory.INVALID_SHARED_DESCRIPTOR ||
                        nextCrashes.size >= QUARANTINE_FAILURE_THRESHOLD
                val nextQuarantineUntil =
                    if (shouldQuarantine) {
                        maxOf(existing.quarantinedUntilEpochMs, now + QUARANTINE_DURATION_MS)
                    } else {
                        if (sameVersion) existing.quarantinedUntilEpochMs else 0L
                    }
                shouldInvalidate = category == PluginFailureCategory.INVALID_SHARED_DESCRIPTOR
                if (shouldQuarantine) {
                    bumpTrustEpochLocked(component)
                }
                existing
                    .copy(
                        consecutiveFailureCount = nextCrashes.size,
                        crashTimestampsMs = nextCrashes,
                        crashTrackedVersionCode = pluginVersionCode,
                        quarantinedUntilEpochMs = nextQuarantineUntil,
                        lastFailureReason = reason,
                    ).also { next ->
                        trustedByComponent[component] = next
                        trustStore.upsert(next)
                    }
            }
        if (shouldInvalidate) {
            notifyInvalidated(component, "invalid_shared_descriptor_quarantined")
        }
        notifyStateChanged()
        return updated
    }

    /**
     * 在真正发起跨包绑定前执行防 TOCTOU 重验：检查已授权、已启用、未隔离（手动自检解封时允许跳过隔离限制），
     * 并重新从系统查询组件状态、合规性、安装实例标识与签名证书 SHA-256 是否与信任记录完全一致。
     *
     * @param component 目标插件服务组件标识。
     * @param allowQuarantined 是否允许对已隔离插件发起用户触发的手动重新自检（自检通过后才解除隔离）。
     * @return 校验通过返回 [PreBindVerificationResult.Verified]，否则返回明确失败分类。
     */
    fun verifyBeforeBind(
        component: PluginComponentId,
        allowQuarantined: Boolean = false,
    ): PreBindVerificationResult {
        val now = clockMs()
        val (record, epoch) =
            synchronized(lock) {
                trustedByComponent[component] to (trustEpochByComponent[component] ?: 0L)
            }
        val quarantineBlocked = record != null && record.isQuarantined(now) && !allowQuarantined
        val live =
            if (record != null && record.enabled && !quarantineBlocked) {
                discoverySource.queryPluginComponent(component)
            } else {
                null
            }
        return when {
            record == null || !record.enabled || quarantineBlocked ->
                PreBindVerificationResult.Rejected(PluginBindFailureReason.UNTRUSTED_OR_DISABLED)

            live == null -> {
                revokeStaleRecord(component, "missing_before_bind")
                PreBindVerificationResult.Rejected(PluginBindFailureReason.COMPONENT_CHANGED_BEFORE_BIND)
            }

            live.signingCertSha256s != record.trustKey.signingCertSha256s -> {
                synchronized(lock) { signatureChangedComponents.add(component) }
                revokeStaleRecord(component, "signature_mismatch_before_bind")
                PreBindVerificationResult.Rejected(PluginBindFailureReason.SIGNATURE_MISMATCH)
            }

            isInstallationInstanceChanged(record, live) -> {
                revokeStaleRecord(component, REASON_REINSTALLED_NEW_INSTANCE)
                PreBindVerificationResult.Rejected(PluginBindFailureReason.UNTRUSTED_OR_DISABLED)
            }

            !live.isCompliant -> PreBindVerificationResult.Rejected(classifyComplianceFailure(live.complianceIssues))
            else -> PreBindVerificationResult.Verified(record = record, liveDescriptor = live, trustEpoch = epoch)
        }
    }

    private fun classifyComplianceFailure(issues: Set<PluginComplianceIssue>): PluginBindFailureReason =
        when {
            PluginComplianceIssue.MISSING_ABI in issues ||
                PluginComplianceIssue.UNALIGNED_16KB_NATIVE_LIB in issues ->
                PluginBindFailureReason.ABI_OR_PAGE_ALIGNMENT_ERROR

            PluginComplianceIssue.PROTOCOL_MAJOR_INCOMPATIBLE in issues ->
                PluginBindFailureReason.PROTOCOL_INCOMPATIBLE

            else -> PluginBindFailureReason.COMPONENT_CHANGED_BEFORE_BIND
        }

    /**
     * 返回所有具备选路资格的插件列表（已启用、签名匹配、通过当前版本自检且未隔离），按优先级升序排列。
     *
     * 无已授权插件时直接 `O(1)` 返回空列表（零系统包查询开销）；若本机已存在授权插件且异步首次对账
     * 尚未完成（例如外部 Intent 冷启动直达播放），则按需先完成一次对账，避免首播漏选已授权插件。
     *
     * @return 可纳入下一次选路的不可变记录列表。
     */
    fun getEligiblePlugins(): List<TrustedPluginRecord> {
        val needsLazyReconcile =
            synchronized(lock) {
                if (trustedByComponent.isEmpty()) {
                    return emptyList()
                }
                !initialReconcileCompleted
            }
        if (needsLazyReconcile) {
            reconcileInstalledPlugins()
        }
        val now = clockMs()
        return synchronized(lock) {
            trustedByComponent.values
                .filter { record ->
                    val live = discoveredByComponent[record.trustKey.component]
                    live != null &&
                        live.isCompliant &&
                        live.signingCertSha256s == record.trustKey.signingCertSha256s &&
                        !isInstallationInstanceChanged(record, live) &&
                        record.isEligibleForRouting(live.versionCode, now)
                }.sortedBy { it.priority }
        }
    }

    /**
     * 查询指定插件当前的信任记录快照。
     *
     * @param component 目标组件标识。
     * @return 信任记录；未授权时返回空。
     */
    fun getTrustedRecord(component: PluginComponentId): TrustedPluginRecord? =
        synchronized(lock) { trustedByComponent[component] }

    /**
     * 返回最近一次静态扫描发现的全部第三方插件列表快照。
     *
     * @return 按组件键有序排列的静态插件描述列表。
     */
    fun getDiscoveredPlugins(): List<DiscoveredPluginDescriptor> =
        synchronized(lock) { discoveredByComponent.values.sortedBy { it.component.flattenedKey } }

    /**
     * 返回当前本机防备份信任存储中的全部已授权插件记录快照。
     *
     * @return 组件标识到信任记录的不可变映射。
     */
    fun getAllTrustedRecords(): Map<PluginComponentId, TrustedPluginRecord> =
        synchronized(lock) { trustedByComponent.toMap() }

    /**
     * 返回因签名指纹发生变化而被自动撤销旧信任的组件集合快照。
     *
     * @return 签名变更待重新确认的组件集合。
     */
    fun getSignatureChangedComponents(): Set<PluginComponentId> =
        synchronized(lock) { signatureChangedComponents.toSet() }

    /**
     * 读取当前时钟时间戳（毫秒），与注册表隔离期判定保持同源。
     *
     * @return 当前毫秒时间戳。
     */
    fun currentTimeMs(): Long = clockMs()

    /**
     * 向系统注册动态包安装/替换/卸载/变更广播接收器。
     *
     * @param context 应用上下文。
     * @return 已注册的 [BroadcastReceiver] 句柄，供调用方在需要时注销。
     */
    fun registerPackageChangeReceiver(context: Context): BroadcastReceiver {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    ctx: Context?,
                    intent: Intent?,
                ) {
                    val action = intent?.action ?: return
                    val pkg = intent.data?.schemeSpecificPart ?: return
                    val replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                    onPackageEvent(action, pkg, replacing)
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_REPLACED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.applicationContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.applicationContext.registerReceiver(receiver, filter)
        }
        return receiver
    }

    private fun sessionEpochKey(
        component: PluginComponentId,
        sessionId: String,
    ): String = "${component.flattenedKey}#$sessionId"

    private fun bumpTrustEpochLocked(component: PluginComponentId) {
        trustEpochByComponent[component] = ++nextTrustEpoch
    }

    private fun revokeStaleRecord(
        component: PluginComponentId,
        reason: String,
    ) {
        synchronized(lock) {
            trustedByComponent.remove(component)
            bumpTrustEpochLocked(component)
            trustStore.remove(component)
        }
        notifyInvalidated(component, reason)
        notifyStateChanged()
    }

    private fun notifyInvalidated(
        component: PluginComponentId,
        reason: String,
    ) {
        val listeners = synchronized(lock) { invalidationListeners.toList() }
        listeners.forEach { listener -> listener.onPluginInvalidated(component, reason) }
    }

    private fun notifyStateChanged() {
        val listeners = synchronized(lock) { stateChangeListeners.toList() }
        listeners.forEach { listener -> runCatching { listener() } }
    }

    /** 绑定前防 TOCTOU 重验结果。 */
    internal sealed interface PreBindVerificationResult {
        /**
         * 重验通过，可发起隔离进程绑定。
         *
         * @property record 已保存的信任记录。
         * @property liveDescriptor 绑定前实时查询到的组件描述。
         * @property trustEpoch 绑定前锁定的单调信任纪元，用于在握手完成与发布连接前拦截并发禁用或撤销。
         */
        data class Verified(
            val record: TrustedPluginRecord,
            val liveDescriptor: DiscoveredPluginDescriptor,
            val trustEpoch: Long = 0L,
        ) : PreBindVerificationResult

        /**
         * 重验未通过，拒绝绑定并返回明确失败分类。
         *
         * @property reason 分类拒绝原因。
         */
        data class Rejected(
            val reason: PluginBindFailureReason,
        ) : PreBindVerificationResult
    }

    /** 声明滚动时间窗崩溃隔离次数阈值、窗口长度、冷却时长及安装实例变更判定工具。 */
    internal companion object {
        internal const val QUARANTINE_FAILURE_THRESHOLD = 3
        internal const val QUARANTINE_WINDOW_MS = 10L * 60L * 1_000L
        internal const val QUARANTINE_DURATION_MS = 10L * 60L * 1_000L
        internal const val REASON_REINSTALLED_NEW_INSTANCE = "reinstalled_new_instance"
        private const val MAX_DEDUP_SESSION_KEYS = 256
        private const val MAX_RETIRED_SESSION_EPOCHS = 1024
        private const val MAX_ACTIVE_SESSION_EPOCHS_GUARD = 16_384

        /**
         * 判断已保存信任记录与当前系统发现的插件是否属于不同安装实例（例如宿主停运期间被卸载并重装）。
         *
         * 同签名原地覆盖升级（`install -r`）时系统保留原应用 UID 与 `firstInstallTime`；
         * 彻底卸载后再安装（即使包名、签名与版本号均相同）会产生新的应用 UID 与首次安装时间。
         *
         * @param record 已持久化保存的信任记录。
         * @param live 当前实时扫描到的插件描述快照。
         * @return 任一有效安装实例标识发生变化时返回真。
         */
        internal fun isInstallationInstanceChanged(
            record: TrustedPluginRecord,
            live: DiscoveredPluginDescriptor,
        ): Boolean {
            val uidChanged =
                (live.installedAppUid > 0 || record.installedAppUid > 0) &&
                    record.installedAppUid != live.installedAppUid
            val firstInstallChanged =
                (live.firstInstallTimeEpochMs > 0L || record.firstInstallTimeEpochMs > 0L) &&
                    record.firstInstallTimeEpochMs != live.firstInstallTimeEpochMs
            return uidChanged || firstInstallChanged
        }

        /**
         * 判断指定失效原因是否需要同步清理 `AppSettings` 中残留的插件排序与格式首选引用。
         *
         * @param reason 注册表失效通知原因字符串。
         * @return 卸载、卸载重装、签名变更或主动撤销信任时返回真；仅禁用或同签名升级保留用户偏好返回假。
         */
        internal fun shouldPurgeRoutingReferencesForReason(reason: String): Boolean =
            reason == REASON_REINSTALLED_NEW_INSTANCE ||
                reason == "package_uninstalled" ||
                reason == "package_or_service_removed" ||
                reason == "signature_changed" ||
                reason == "signature_mismatch_before_bind" ||
                reason == "user_revoked"
    }
}
