package com.unscientificjszhai.justplayer.player.plugin

import android.content.Intent
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 验证阶段 1.1 插件静态合规检查、防备份信任存储、包生命周期对账（同签名更新、异签名重装、卸载、撤销）、
 * 绑定前防 TOCTOU 重验与连续故障隔离冷却逻辑。
 */
class PluginRegistryAndTrustTest {
    /** 每个测试独立的临时目录，确保测试间零状态共享。 */
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 测试场景：评估正常合规插件与缺少隔离、未导出、禁用、挂载权限、主版本冲突、缺失 ABI、16 KB 未对齐的各类负例。
     * 触发操作：调用 [AndroidPluginDiscoveryScanner.evaluateComplianceIssues]。
     * 预期结果：合规插件返回空问题集，各类不合规项均被精确分类标记且无法绕过。
     */
    @Test
    fun evaluateComplianceIssues_classifiesEverySecurityAndCompatibilityViolation() {
        val valid =
            AndroidPluginDiscoveryScanner.evaluateComplianceIssues(
                enabled = true,
                exported = true,
                isolatedProcess = true,
                requiredPermission = null,
                signingCertSha256s = setOf("aabbcc"),
                minProtocolMajor = 1,
                maxProtocolMajor = 1,
                hostProtocolMajor = 1,
                nativeIssues = emptySet(),
            )
        assertTrue(valid.isEmpty())

        val violations =
            AndroidPluginDiscoveryScanner.evaluateComplianceIssues(
                enabled = false,
                exported = false,
                isolatedProcess = false,
                requiredPermission = "com.example.SIGNATURE_PERM",
                signingCertSha256s = emptySet(),
                minProtocolMajor = 2,
                maxProtocolMajor = 2,
                hostProtocolMajor = 1,
                nativeIssues = setOf(PluginComplianceIssue.MISSING_ABI, PluginComplianceIssue.UNALIGNED_16KB_NATIVE_LIB),
            )
        assertEquals(
            setOf(
                PluginComplianceIssue.DISABLED,
                PluginComplianceIssue.NOT_EXPORTED,
                PluginComplianceIssue.NOT_ISOLATED_PROCESS,
                PluginComplianceIssue.BLOCKING_PERMISSION,
                PluginComplianceIssue.SIGNATURE_UNAVAILABLE,
                PluginComplianceIssue.PROTOCOL_MAJOR_INCOMPATIBLE,
                PluginComplianceIssue.MISSING_ABI,
                PluginComplianceIssue.UNALIGNED_16KB_NATIVE_LIB,
            ),
            violations,
        )
    }

    /**
     * 测试场景：对已授权插件依次触发同签名更新、异签名重装、撤销授权以及包彻底卸载。
     * 触发操作：在可控假发现源与临时 [NoBackupPluginTrustStore] 上驱动 [PluginRegistryManager]。
     * 预期结果：同签名更新保留信任但立即清空旧能力快照并通知失效；异签名重装、撤销与卸载均立即删除信任并触发失效通知，不再进入选路资格列表。
     */
    @Test
    fun registryReconciliation_invalidatesSnapshotOnSameSigUpdateAndRevokesOnSigChangeOrUninstall() {
        val storeFile = File(tempFolder.root, "no_backup/decoder-plugins/trust-store.json")
        val trustStore = NoBackupPluginTrustStore(storeFile)
        val comp = PluginComponentId("com.example.plugin", "com.example.plugin.RefService")
        var currentDescriptor: DiscoveredPluginDescriptor? =
            compliantDescriptor(comp, versionCode = 1L, cert = "cert_a")
        val fakeDiscovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOfNotNull(currentDescriptor)

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    currentDescriptor?.takeIf { it.component == component }
            }
        var nowMs = 10_000L
        val invalidations = mutableListOf<Pair<PluginComponentId, String>>()
        val registry = PluginRegistryManager(fakeDiscovery, trustStore) { nowMs }
        registry.addInvalidationListener { c, reason -> invalidations += c to reason }

        // 未授权插件不得进入选路资格且绑定前重验必拒
        registry.reconcileInstalledPlugins()
        assertTrue(registry.getEligiblePlugins().isEmpty())
        assertEquals(
            PluginRegistryManager.PreBindVerificationResult.Rejected(PluginBindFailureReason.UNTRUSTED_OR_DISABLED),
            registry.verifyBeforeBind(comp),
        )

        // 授权并写入自检能力快照后进入选路资格列表
        val trusted = checkNotNull(registry.authorizePlugin(comp, priority = 10))
        val snapshot = sampleSnapshot(versionCode = 1L)
        assertTrue(registry.recordVerifiedCapabilities(trusted.trustKey, snapshot))
        assertEquals(1, registry.getEligiblePlugins().size)

        // 1) 同签名更新（versionCode 1 -> 2）：保留信任但旧快照失效，触发重新自检
        currentDescriptor = compliantDescriptor(comp, versionCode = 2L, cert = "cert_a")
        registry.onPackageEvent(Intent.ACTION_PACKAGE_REPLACED, comp.packageName, isReplacing = true)
        val afterUpdate = checkNotNull(registry.getTrustedRecord(comp))
        assertEquals(2L, afterUpdate.installedVersionCode)
        assertNull("同签名更新必须使旧能力快照失效", afterUpdate.capabilitySnapshot)
        assertTrue(registry.getEligiblePlugins().isEmpty())
        assertTrue(invalidations.any { it.second == "same_signature_updated_snapshot_invalidated" })

        // 重新自检通过后恢复资格
        assertTrue(registry.recordVerifiedCapabilities(afterUpdate.trustKey, sampleSnapshot(versionCode = 2L)))
        assertEquals(1, registry.getEligiblePlugins().size)

        // 2) 扫描与绑定之间被异签名包替换（TOCTOU）：verifyBeforeBind 立即拒绝并自动撤销信任
        currentDescriptor = compliantDescriptor(comp, versionCode = 3L, cert = "cert_evil_b")
        val toctou = registry.verifyBeforeBind(comp)
        assertEquals(
            PluginRegistryManager.PreBindVerificationResult.Rejected(PluginBindFailureReason.SIGNATURE_MISMATCH),
            toctou,
        )
        assertNull("异签名替换后信任记录必须立即清除", registry.getTrustedRecord(comp))
        assertTrue(invalidations.any { it.second == "signature_mismatch_before_bind" })

        // 3) 重新授权后模拟彻底卸载（EXTRA_REPLACING=false）
        currentDescriptor = compliantDescriptor(comp, versionCode = 3L, cert = "cert_evil_b")
        assertNotNull(registry.authorizePlugin(comp))
        currentDescriptor = null
        registry.onPackageEvent(Intent.ACTION_PACKAGE_REMOVED, comp.packageName, isReplacing = false)
        assertNull(registry.getTrustedRecord(comp))
        assertTrue(invalidations.any { it.second == "package_uninstalled" })

        // 4) 损坏的信任存储文件不得抛异常或授予未验证信任
        storeFile.writeText("{BROKEN_JSON_DATA")
        assertTrue(trustStore.loadAll().isEmpty())
    }

    /**
     * 测试场景：已授权插件连续触发 3 次崩溃/超时故障并在冷却期内与冷却期后查询选路资格。
     * 触发操作：连续调用 [PluginRegistryManager.recordFailure] 3 次并推进可控时钟。
     * 预期结果：达到 3 次阈值后进入隔离冷却，绑定前重验与选路列表均拒绝该插件；冷却期结束后恢复可绑定状态。
     */
    @Test
    fun consecutiveFailures_quarantinePluginUntilCooldownExpires() {
        val trustStore = NoBackupPluginTrustStore(File(tempFolder.root, "trust-quarantine.json"))
        val comp = PluginComponentId("com.example.flaky", "com.example.flaky.Service")
        val descriptor = compliantDescriptor(comp, versionCode = 1L, cert = "cert_flaky")
        val fakeDiscovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(descriptor)

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    descriptor.takeIf { it.component == component }
            }
        var nowMs = 1_000L
        val registry = PluginRegistryManager(fakeDiscovery, trustStore) { nowMs }
        registry.reconcileInstalledPlugins()
        val record = checkNotNull(registry.authorizePlugin(comp))
        registry.recordVerifiedCapabilities(record.trustKey, sampleSnapshot(versionCode = 1L))

        registry.recordFailure(comp, "timeout_1")
        registry.recordFailure(comp, "timeout_2")
        assertEquals(1, registry.getEligiblePlugins().size)

        registry.recordFailure(comp, "crash_3")
        assertTrue("达到连续故障阈值后必须被隔离出选路列表", registry.getEligiblePlugins().isEmpty())
        assertEquals(
            PluginRegistryManager.PreBindVerificationResult.Rejected(PluginBindFailureReason.UNTRUSTED_OR_DISABLED),
            registry.verifyBeforeBind(comp),
        )

        nowMs += PluginRegistryManager.QUARANTINE_DURATION_MS + 1L
        assertEquals(1, registry.getEligiblePlugins().size)
        assertTrue(registry.verifyBeforeBind(comp) is PluginRegistryManager.PreBindVerificationResult.Verified)
    }

    /**
     * 测试场景：区分宿主停运期间“卸载后重新安装（同包名/同签名/同版本，但系统分配新 UID 与新首次安装时间）”
     * 与“同签名原地覆盖升级（UID 与首次安装时间不变，仅 versionCode 升级）”。
     * 触发操作：先后模拟原地升级与宿主停运重启后的卸载重装，并分别执行启动对账与 `verifyBeforeBind`。
     * 预期结果：原地升级保留信任记录仅清能力快照；卸载重装无论经由启动对账或直接 `verifyBeforeBind`
     * 均立即撤销旧信任记录并通知 `reinstalled_new_instance`，绝不沿用旧授权拉起插件。
     */
    @Test
    fun offlineUninstallAndReinstall_revokesOldTrustWhileInPlaceUpgradePreservesTrust() {
        val trustFile = File(tempFolder.newFolder(), "reinstall-trust.json")
        val comp = PluginComponentId("com.example.ref", "com.example.ref.Svc")
        val cert = "aa".repeat(32)
        var live =
            compliantDescriptor(comp, versionCode = 1L, cert = cert).copy(
                installedAppUid = 10342,
                firstInstallTimeEpochMs = 1_700_000_000_000L,
            )
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(live)

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    live.takeIf { it.component == component }
            }

        // 1) 初始安装授权并自检
        val registry1 = PluginRegistryManager(discovery, NoBackupPluginTrustStore(trustFile))
        registry1.reconcileInstalledPlugins()
        val authRecord = checkNotNull(registry1.authorizePlugin(comp))
        assertEquals(10342, authRecord.installedAppUid)
        assertEquals(1_700_000_000_000L, authRecord.firstInstallTimeEpochMs)
        assertTrue(registry1.recordVerifiedCapabilities(authRecord.trustKey, sampleSnapshot(versionCode = 1L)))
        assertEquals(1, registry1.getEligiblePlugins().size)

        // 2) 同签名原地覆盖升级（install -r）：UID 与 firstInstallTime 不变，仅 versionCode 变为 2
        live = live.copy(versionCode = 2L)
        registry1.reconcileInstalledPlugins()
        val afterUpgrade = checkNotNull(registry1.getTrustedRecord(comp))
        assertEquals(2L, afterUpgrade.installedVersionCode)
        assertNull("同签名升级后旧能力快照应失效等待重新自检", afterUpgrade.capabilitySnapshot)
        assertTrue(registry1.recordVerifiedCapabilities(afterUpgrade.trustKey, sampleSnapshot(versionCode = 2L)))

        // 3) 模拟宿主 am force-stop 停运期间彻底卸载并重装相同包名/签名/版本（新 UID=10343，新首次安装时间）
        live = live.copy(installedAppUid = 10343, firstInstallTimeEpochMs = 1_700_000_060_000L)
        val invalidatedReasons = mutableListOf<String>()
        val restartedRegistry = PluginRegistryManager(discovery, NoBackupPluginTrustStore(trustFile))
        restartedRegistry.addInvalidationListener { _, reason -> invalidatedReasons += reason }

        // 即使跳过管理页直接进入播放选路（触发按需对账）也必须立即撤销旧信任，零可用插件
        assertTrue("停运期间卸载重装后绝不得返回已授权插件", restartedRegistry.getEligiblePlugins().isEmpty())
        assertNull("旧信任记录必须已被彻底撤销", restartedRegistry.getTrustedRecord(comp))
        assertTrue(PluginRegistryManager.REASON_REINSTALLED_NEW_INSTANCE in invalidatedReasons)
        assertTrue(PluginRegistryManager.shouldPurgeRoutingReferencesForReason(PluginRegistryManager.REASON_REINSTALLED_NEW_INSTANCE))
        assertEquals(
            PluginRegistryManager.PreBindVerificationResult.Rejected(PluginBindFailureReason.UNTRUSTED_OR_DISABLED),
            restartedRegistry.verifyBeforeBind(comp),
        )
    }

    private fun compliantDescriptor(
        component: PluginComponentId,
        versionCode: Long,
        cert: String,
    ): DiscoveredPluginDescriptor =
        DiscoveredPluginDescriptor(
            component = component,
            displayName = "Test Plugin",
            versionName = "1.0.$versionCode",
            versionCode = versionCode,
            signingCertSha256s = setOf(cert),
            minProtocolMajor = 1,
            maxProtocolMajor = 1,
            protocolMinor = 0,
            complianceIssues = emptySet(),
            sourceApkPath = "",
        )

    private fun sampleSnapshot(versionCode: Long): PluginCapabilitiesSnapshot =
        PluginCapabilitiesSnapshot(
            versionCode = versionCode,
            negotiatedMajor = 1,
            negotiatedMinor = 0,
            negotiatedFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
            effectiveMaxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
            effectiveMaxConcurrentSessions = 2,
            nativeLibraryAbi = "arm64-v8a",
            engineSummary = "Test Engine",
            codecs =
                listOf(
                    PluginCodecSnapshot(
                        mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                        mimeType = "audio/flac",
                        codecDisplayName = "Ref FLAC",
                        supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                        maxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                        maxConcurrentSessions = 2,
                        maxAudioChannels = 8,
                        supportedPcmEncodings = 1 shl DecoderPluginContract.PCM_ENCODING_S16LE,
                        maxVideoWidth = 0,
                        maxVideoHeight = 0,
                        supportedBitDepths = 0,
                        supportedPixelFormats = 0,
                        supportsHdrMetadata = false,
                        supportsFrameStep = false,
                    ),
                ),
            verifiedAtEpochMs = 1_000L,
        )
}
