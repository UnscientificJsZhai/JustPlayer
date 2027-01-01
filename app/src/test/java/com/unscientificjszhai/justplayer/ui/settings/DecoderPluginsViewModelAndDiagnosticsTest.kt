package com.unscientificjszhai.justplayer.ui.settings

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPolicy
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPreferences
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.player.engine.ActiveDecoderInfo
import com.unscientificjszhai.justplayer.player.engine.HybridDecodePolicy
import com.unscientificjszhai.justplayer.player.plugin.DecoderBackendId
import com.unscientificjszhai.justplayer.player.plugin.DecoderRouter
import com.unscientificjszhai.justplayer.player.plugin.DefaultPluginAudioSessionOpener
import com.unscientificjszhai.justplayer.player.plugin.DiscoveredPluginDescriptor
import com.unscientificjszhai.justplayer.player.plugin.FailedBackendKey
import com.unscientificjszhai.justplayer.player.plugin.IsolatedBindTransportResult
import com.unscientificjszhai.justplayer.player.plugin.IsolatedPluginBinderConnector
import com.unscientificjszhai.justplayer.player.plugin.NoBackupPluginTrustStore
import com.unscientificjszhai.justplayer.player.plugin.PluginBindFailureReason
import com.unscientificjszhai.justplayer.player.plugin.PluginComponentId
import com.unscientificjszhai.justplayer.player.plugin.PluginConnectOutcome
import com.unscientificjszhai.justplayer.player.plugin.PluginConnectionManager
import com.unscientificjszhai.justplayer.player.plugin.PluginDiagnosticCode
import com.unscientificjszhai.justplayer.player.plugin.PluginDiagnosticsMapper
import com.unscientificjszhai.justplayer.player.plugin.PluginDiscoverySource
import com.unscientificjszhai.justplayer.player.plugin.PluginDisplayStatus
import com.unscientificjszhai.justplayer.player.plugin.PluginFailureCategory
import com.unscientificjszhai.justplayer.player.plugin.PluginLabelSanitizer
import com.unscientificjszhai.justplayer.player.plugin.PluginMemoryBudgetGuard
import com.unscientificjszhai.justplayer.player.plugin.PluginPreferenceCodec
import com.unscientificjszhai.justplayer.player.plugin.PluginRegistryManager
import com.unscientificjszhai.justplayer.player.plugin.PluginRuntimeCoordinator
import com.unscientificjszhai.justplayer.plugin.protocol.CodecCapability
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderSessionConfig
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderCallback
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderPlugin
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderSession
import com.unscientificjszhai.justplayer.plugin.protocol.PluginCapabilities
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeRequest
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeResult
import com.unscientificjszhai.justplayer.ui.ViewModelTestRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 阶段 3（管理界面与用户选择）核心 JVM 单元测试：
 * 覆盖名称防冒充净化、换机备份恢复未授权引用降级与清理、首次启用零绑定取消与单飞防重入、
 * 自检失败不残留隐式授权、故障隔离自检恢复门禁、禁用与撤销偏好语义、四档全局策略与媒体信息脱敏。
 */
@OptIn(UnstableApi::class)
class DecoderPluginsViewModelAndDiagnosticsTest {
    private val dispatcher = StandardTestDispatcher()

    @get:Rule
    val models = ViewModelTestRule(dispatcher)

    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 测试场景：第三方插件清单声明超长名称、零宽/双向控制字符及冒充系统验证的诱导词。
     * 触发操作：调用 [PluginLabelSanitizer.sanitizeDisplayName] 与 [PluginLabelSanitizer.formatFingerprint]。
     * 预期结果：诱导词与控制字符被剥离，长度严格不超过 32 字符，指纹输出分组大写冒号格式。
     */
    @Test
    fun labelSanitizer_limitsLengthStripsControlCharsAndBlocksVerificationSpoofing() {
        val spoofed = "\u202E[官方认证] Verified FLAC 超长第三方插件名称一二三四五六七八九十零一二三四五"
        val clean = PluginLabelSanitizer.sanitizeDisplayName(spoofed, "com.example.flac")
        assertTrue("净化后长度不得超过上限: $clean", clean.length <= PluginLabelSanitizer.MAX_DISPLAY_NAME_LENGTH)
        assertFalse("不得保留官方认证诱导词", clean.contains("官方认证"))
        assertFalse("不得保留 Verified 诱导词", clean.contains("Verified", ignoreCase = true))
        assertFalse("不得残留双向覆盖字符", clean.contains('\u202E'))

        val fallback = PluginLabelSanitizer.sanitizeDisplayName("[系统已验证] Trusted", "com.example.myplugin")
        assertEquals("myplugin", fallback)
        assertEquals("AB:CD:EF:01", PluginLabelSanitizer.formatFingerprint("abcdef01"))
    }

    /**
     * 测试场景：模拟云备份或换机恢复带来 `AppSettings` 中的插件排序与格式首选引用，但本机 `noBackupFilesDir` 无授权记录。
     * 触发操作：调用 [PluginPreferenceCodec.findUnauthorizedReferences]、[PluginPreferenceCodec.toAudioRoutingPolicy] 与 [PluginPreferenceCodec.removePluginReferences]。
     * 预期结果：准确识别所有未授权悬空引用；转换为路由策略时绝不隐式激活未授权插件，自动回退下一合法后端；清理后引用归零。
     */
    @Test
    fun preferenceCodec_ignoresUnauthorizedBackupReferencesAndClearsThemCleanly() {
        val unauthorizedComp = PluginComponentId("com.example.restored", "com.example.restored.Svc")
        val authorizedComp = PluginComponentId("com.example.local", "com.example.local.Svc")
        val prefs =
            DecoderPluginPreferences(
                policy = DecoderPluginPolicy.FORMAT_PREFERRED,
                audioPluginOrder = listOf(unauthorizedComp.flattenedKey, authorizedComp.flattenedKey),
                audioFormatPreferred =
                    mapOf(
                        MimeTypes.AUDIO_FLAC to PluginPreferenceCodec.encodePluginBackendKey(unauthorizedComp),
                        MimeTypes.AUDIO_OPUS to PluginPreferenceCodec.encodePluginBackendKey(authorizedComp),
                    ),
            )

        val unauthorized =
            PluginPreferenceCodec.findUnauthorizedReferences(
                preferences = prefs,
                authorizedComponents = setOf(authorizedComp),
            )
        assertEquals(1, unauthorized.size)
        assertEquals(unauthorizedComp.flattenedKey, unauthorized[0].componentKey)
        assertTrue(unauthorized[0].referencedInOrder)
        assertEquals(listOf(MimeTypes.AUDIO_FLAC), unauthorized[0].referencedMimes)

        val routingPolicy =
            PluginPreferenceCodec.toAudioRoutingPolicy(
                preferences = prefs,
                preferSoftwareAudio = false,
                stereoDownmixEnabled = false,
                authorizedComponents = setOf(authorizedComp),
                sessionOverrideKey = PluginPreferenceCodec.encodePluginBackendKey(unauthorizedComp),
            )
        assertEquals(listOf(authorizedComp), routingPolicy.userPluginOrder)
        assertFalse("未授权插件不得进入格式首选生效表", MimeTypes.AUDIO_FLAC in routingPolicy.formatPreferredBackend)
        assertEquals(DecoderBackendId.Plugin(authorizedComp), routingPolicy.formatPreferredBackend[MimeTypes.AUDIO_OPUS])
        assertNull("未授权插件不得作为会话覆盖生效", routingPolicy.sessionMediaOverride)

        val cleaned = PluginPreferenceCodec.removePluginReferences(prefs, setOf(unauthorizedComp.flattenedKey))
        assertEquals(listOf(authorizedComp.flattenedKey), cleaned.audioPluginOrder)
        assertFalse(MimeTypes.AUDIO_FLAC in cleaned.audioFormatPreferred)
        assertTrue(MimeTypes.AUDIO_OPUS in cleaned.audioFormatPreferred)
    }

    /**
     * 测试场景：首次启用未授权插件，先取消弹窗，随后并发重复触发确认自检（模拟连点或旋转重入），并测试自检失败回滚。
     * 触发操作：通过 [PluginRuntimeCoordinator] 与假绑定传输器依次执行未授权扫描、取消、并发自检失败与恢复成功。
     * 预期结果：未授权与取消时绑定次数严格为 0；并发重复请求仅触发 1 次绑定；自检失败/超时自动撤销临时授权不留隐式信任且状态落入 `ERROR`；自检通过后转为 `AVAILABLE`。
     */
    @Test
    fun coordinator_enforcesZeroBindOnCancelSingleFlightRecheckAndNoImplicitTrustOnFailure() =
        runBlocking {
            val comp = PluginComponentId("com.example.ref", "com.example.ref.Svc")
            val desc = compliantDescriptor(comp, versionCode = 1L)
            val bindCount = AtomicInteger(0)
            val shouldFailBind = AtomicBoolean(true)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val (coordinator, registry) =
                    buildTestCoordinator(
                        scope = scope,
                        descriptorsProvider = { listOf(desc) },
                        connector =
                            IsolatedPluginBinderConnector { _, _, _, _ ->
                                bindCount.incrementAndGet()
                                Thread.sleep(120L)
                                if (shouldFailBind.get()) {
                                    IsolatedBindTransportResult.Failed(PluginBindFailureReason.ASSOCIATED_START_BLOCKED)
                                } else {
                                    IsolatedBindTransportResult.Connected(
                                        binder = createJvmFakePluginBinder(),
                                        unbind = {},
                                    )
                                }
                            },
                    )

                // 1) 静态发现与取消授权弹窗：严格 0 次跨包绑定
                coordinator.refreshInstalledPlugins()
                assertEquals(0, bindCount.get())
                assertEquals(PluginDisplayStatus.UNTRUSTED, coordinator.snapshot.value.plugins.single().status)

                // 2) 并发重复触发 3 次首次确认自检且模拟 ROM 拦截关联启动：严格单飞 1 次绑定，且绝不残留隐式授权
                val failedResults =
                    (1..3)
                        .map {
                            async { coordinator.authorizeAndSelfCheck(comp) }
                        }.awaitAll()
                assertEquals("并发重复触发必须严格防重入只绑定 1 次", 1, bindCount.get())
                assertTrue(failedResults.all { !it.succeeded && it.diagnosticCode == PluginDiagnosticCode.ASSOCIATED_START_BLOCKED })
                assertNull("首次自检失败不得残留本机隐式授权", registry.getTrustedRecord(comp))
                val afterFail = coordinator.snapshot.value.plugins.single()
                assertEquals(PluginDisplayStatus.ERROR, afterFail.status)
                assertEquals(PluginDiagnosticCode.ASSOCIATED_START_BLOCKED, afterFail.diagnosticCode)
                assertTrue(PluginDiagnosticsMapper.needsAssociatedStartGuide(afterFail.diagnosticCode))

                // 3) 开启关联启动后重新确认自检：并发 2 次只绑定 1 次，通过后切换为 AVAILABLE
                shouldFailBind.set(false)
                val okResults =
                    (1..2)
                        .map {
                            async { coordinator.authorizeAndSelfCheck(comp) }
                        }.awaitAll()
                assertEquals(2, bindCount.get())
                assertTrue(okResults.all { it.succeeded })
                assertNotNull(registry.getTrustedRecord(comp))
                assertEquals(PluginDisplayStatus.AVAILABLE, coordinator.snapshot.value.plugins.single().status)
            } finally {
                scope.cancel()
            }
        }

    /**
     * 测试场景：已授权插件连续发生 3 次独立会话崩溃进入 `QUARANTINED` 隔离状态。
     * 触发操作：先在插件仍异常时点击“自检并解除隔离”，随后修复插件再次执行自检。
     * 预期结果：自检失败时保持隔离状态不得解除；自检通过后才清零崩溃历史并恢复为 `AVAILABLE`。
     */
    @Test
    fun coordinator_quarantineCannotBeClearedWhenSelfCheckFailsAndRecoversWhenSelfCheckPasses() =
        runBlocking {
            val comp = PluginComponentId("com.example.crashy", "com.example.crashy.Svc")
            val desc = compliantDescriptor(comp, versionCode = 1L)
            val failHandshake = AtomicBoolean(false)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val (coordinator, registry) =
                    buildTestCoordinator(
                        scope = scope,
                        descriptorsProvider = { listOf(desc) },
                        connector =
                            IsolatedPluginBinderConnector { _, _, _, _ ->
                                if (failHandshake.get()) {
                                    IsolatedBindTransportResult.Failed(PluginBindFailureReason.HANDSHAKE_TIMEOUT)
                                } else {
                                    IsolatedBindTransportResult.Connected(createJvmFakePluginBinder(), unbind = {})
                                }
                            },
                    )
                coordinator.refreshInstalledPlugins()
                assertTrue(coordinator.authorizeAndSelfCheck(comp).succeeded)

                // 注入 3 次独立会话崩溃触发自动隔离
                repeat(3) { i ->
                    registry.recordSessionFailure(comp, 1L, "s_$i", PluginFailureCategory.CRASH_OR_TIMEOUT, "died_$i")
                }
                assertEquals(PluginDisplayStatus.QUARANTINED, coordinator.snapshot.value.plugins.single().status)
                assertTrue(registry.getEligiblePlugins().isEmpty())

                // 自检失败：严禁解除隔离
                failHandshake.set(true)
                val failedRecheck = coordinator.recheckAndRecover(comp)
                assertFalse(failedRecheck.succeeded)
                assertEquals(PluginDisplayStatus.QUARANTINED, coordinator.snapshot.value.plugins.single().status)
                assertTrue(registry.getEligiblePlugins().isEmpty())

                // 自检通过：清零崩溃历史并恢复可用
                failHandshake.set(false)
                val okRecheck = coordinator.recheckAndRecover(comp)
                assertTrue(okRecheck.succeeded)
                assertEquals(PluginDisplayStatus.AVAILABLE, coordinator.snapshot.value.plugins.single().status)
                assertEquals(1, registry.getEligiblePlugins().size)
            } finally {
                scope.cancel()
            }
        }

    /**
     * 测试场景：验证禁用保留偏好而撤销同时清除授权与可备份首选引用，以及四档全局策略的路由行为。
     * 触发操作：在内存中驱动 [DecoderPluginsViewModel] 执行禁用、撤销与全局策略切换，并用 [DecoderRouter] 评估选路结果。
     * 预期结果：禁用后保留偏好与身份；撤销后同时清空本机授权和 `AppSettings` 中的排序与格式首选；`DISABLED` 覆盖全部偏好，`PREFER_PLUGIN_SOFTWARE` 软件内插件先于 FFmpeg，`FORMAT_PREFERRED` 仅对显式格式启用插件。
     */
    @Test
    fun viewModelAndRouter_handleDisableRevokeAndAllFourGlobalPolicies() =
        runTest(dispatcher) {
            val comp = PluginComponentId("com.example.audio", "com.example.audio.Svc")
            val desc = compliantDescriptor(comp, versionCode = 1L)
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val settings = SettingsRepository.inMemory()
            try {
                val (coordinator, registry) =
                    buildTestCoordinator(
                        scope = scope,
                        descriptorsProvider = { listOf(desc) },
                        connector =
                            IsolatedPluginBinderConnector { _, _, _, _ ->
                                IsolatedBindTransportResult.Connected(createJvmFakePluginBinder(), unbind = {})
                            },
                    )
                coordinator.refreshInstalledPlugins()
                assertTrue(coordinator.authorizeAndSelfCheck(comp).succeeded)

                val vm = DecoderPluginsViewModel(coordinator, settings, scope).also(models::track)
                vm.dispatch(DecoderPluginsIntent.SetPolicy(DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE))
                vm.dispatch(
                    DecoderPluginsIntent.SetAudioFormatPreferred(
                        MimeTypes.AUDIO_FLAC,
                        PluginPreferenceCodec.encodePluginBackendKey(comp),
                    ),
                )
                testScheduler.runCurrent()

                val flacFmt =
                    Format
                        .Builder()
                        .setId("a1")
                        .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                        .setSampleRate(48_000)
                        .setChannelCount(2)
                        .build()
                val opusFmt =
                    Format
                        .Builder()
                        .setId("a2")
                        .setSampleMimeType(MimeTypes.AUDIO_OPUS)
                        .setSampleRate(48_000)
                        .setChannelCount(2)
                        .build()

                // PREFER_PLUGIN_SOFTWARE + preferSoftwareAudio=true -> 插件先于 FFmpeg
                val preferPluginRouter =
                    DecoderRouter(
                        eligiblePluginsProvider = { registry.getEligiblePlugins() },
                        policyProvider = {
                            PluginPreferenceCodec.toAudioRoutingPolicy(
                                preferences = vm.uiState.value.preferences,
                                preferSoftwareAudio = true,
                                stereoDownmixEnabled = false,
                                authorizedComponents = registry.getAllTrustedRecords().keys,
                            )
                        },
                    )
                assertEquals(
                    DecoderBackendId.Plugin(comp),
                    preferPluginRouter.resolveAudioRoute(opusFmt, systemSupported = true, ffmpegSupported = true).primaryBackend,
                )

                // FORMAT_PREFERRED -> 仅对显式指定的 audio/flac 启用插件，audio/opus 不自动启用插件
                vm.dispatch(DecoderPluginsIntent.SetPolicy(DecoderPluginPolicy.FORMAT_PREFERRED))
                testScheduler.runCurrent()
                assertTrue(preferPluginRouter.resolveAudioPluginCandidates(flacFmt).isNotEmpty())
                assertTrue(preferPluginRouter.resolveAudioPluginCandidates(opusFmt).isEmpty())

                // DISABLED -> 覆盖一切优先级与格式偏好
                vm.dispatch(DecoderPluginsIntent.SetPolicy(DecoderPluginPolicy.DISABLED))
                testScheduler.runCurrent()
                assertTrue(preferPluginRouter.resolveAudioPluginCandidates(flacFmt).isEmpty())
                assertEquals(
                    DecoderBackendId.BuiltinFfmpeg,
                    preferPluginRouter.resolveAudioRoute(flacFmt, systemSupported = true, ffmpegSupported = true).primaryBackend,
                )

                // 禁用插件：保留本机身份与 AppSettings 首选引用
                vm.dispatch(DecoderPluginsIntent.DisablePlugin(comp))
                testScheduler.runCurrent()
                assertNotNull(registry.getTrustedRecord(comp))
                assertTrue(MimeTypes.AUDIO_FLAC in vm.uiState.value.preferences.audioFormatPreferred)

                // 撤销信任：同时清除本机授权与 AppSettings 首选引用
                vm.dispatch(DecoderPluginsIntent.ConfirmRevoke(comp))
                testScheduler.runCurrent()
                assertNull(registry.getTrustedRecord(comp))
                assertFalse(MimeTypes.AUDIO_FLAC in vm.uiState.value.preferences.audioFormatPreferred)
            } finally {
                scope.cancel()
            }
        }

    /**
     * 测试场景：媒体信息格式化处于等待首帧“准备中”态、正常输出态、含插件 10-bit 色彩路径及音频回退原因。
     * 触发操作：调用 [HybridDecodePolicy.formatDecoderPipelineLines] 与 [HybridDecodePolicy.resolveVideoColorOutputPath]。
     * 预期结果：等待首帧时显示“准备中”；有效输出后完整展示源编码、插件版本、PCM 格式、宿主下混状态、色彩输出路径及脱敏回退原因，且绝不透传原始异常路径或凭据。
     */
    @Test
    fun mediaInfoPipelineFormatting_showsPreparingThenDetailsAndRedactedColorFallbackPaths() {
        val preparingInfo =
            ActiveDecoderInfo(
                audioSourceCodec = "audio/flac",
                audioDecoderName = "Plugin (Reference FLAC)",
                audioIsPlugin = true,
                audioPreparing = true,
            )
        val prepLines = HybridDecodePolicy.formatDecoderPipelineLines(preparingInfo)
        assertTrue(prepLines.any { it.contains("音频源编码：audio/flac") })
        assertTrue(prepLines.any { it.contains("准备中") })

        val readyInfo =
            ActiveDecoderInfo(
                videoSourceCodec = "video/av01",
                videoDecoderName = "Plugin (AV1)",
                videoColorOutputPath =
                    HybridDecodePolicy.resolveVideoColorOutputPath(
                        hasActiveVideoDecoder = true,
                        audioOnly = false,
                        videoIsHardware = false,
                        videoIsPlugin = true,
                        hdrContent = true,
                        useOpenGl = true,
                    ),
                audioSourceCodec = "audio/flac",
                audioDecoderName = "Plugin (Reference FLAC)",
                audioIsPlugin = true,
                audioPluginVersion = "1.0.0",
                audioOutputFloat = true,
                audioStereoDownmixed = true,
                audioPreparing = false,
                audioFallbackReason = "插件音频解码异常，已自动切换至下一可用解码器",
            )
        val readyLines = HybridDecodePolicy.formatDecoderPipelineLines(readyInfo)
        assertTrue(readyLines.any { it.contains("插件 10-bit 解码 · 宿主 SDR 色调映射") })
        assertTrue(readyLines.any { it.contains("插件版本 1.0.0") && it.contains("32-bit Float PCM") && it.contains("宿主 ITU 立体声下混") })
        assertTrue(readyLines.any { it.contains("音频回退原因：插件音频解码异常") })

        // 校验脱敏错误分类映射绝不透传包含凭据或文件路径的原始插件文本
        val rawSensitive = "smb://user:secret@192.168.1.9/private/movie.mkv failed"
        assertEquals(
            PluginDiagnosticCode.RUNTIME_DECODE_FAILED,
            PluginDiagnosticsMapper.fromStoredFailureReason(rawSensitive, isQuarantined = false),
        )

        // 校验插件音频解码器名称在进入操作面板与媒体信息前经过限长与诱导词净化
        val spoofedCodecName = "官方认证 Verified\u202E " + "F".repeat(50)
        val safeAudioLabel =
            DefaultPluginAudioSessionOpener.formatPluginAudioDecoderName(
                codecDisplayName = spoofedCodecName,
                fallbackPackageName = "com.example.audio",
            )
        assertTrue(safeAudioLabel.startsWith("Plugin ("))
        assertFalse(safeAudioLabel.contains("官方认证"))
        assertFalse(safeAudioLabel.contains("Verified"))
        assertFalse(safeAudioLabel.contains('\u202E'))
        assertTrue(safeAudioLabel.length <= "Plugin ()".length + PluginLabelSanitizer.MAX_DISPLAY_NAME_LENGTH)
    }

    /**
     * 测试场景：同格式双插件安装下验证 `P3-02` 次序优先级、全局策略切换隔离、会话菜单候选项与首选失败回退第二插件。
     * 触发操作：授权 `compA` 与 `compB`（用户排序 `[compA, compB]`），依次在「当前媒体覆盖选 `compB`」、
     * 「`FORMAT_PREFERRED` 格式首选 `compA` 并模拟 `compA` 失败」及「切回 `AUTO_SUPPLEMENT`」下查询路由候选。
     * 预期结果：选中 `compB` 时 `resolveAudioPluginCandidates` 首项严格为 `compB`；`FORMAT_PREFERRED` 下未预设格式会话菜单仍可见双插件且首选 `compA` 失败后自动回退至 `compB`；切回 `AUTO_SUPPLEMENT` 时历史格式首选不越权抢占系统解码器。
     */
    @Test
    fun dualPlugins_selectionOrderPolicyIsolationAndFailoverFallbackToSecondPlugin() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val compA = PluginComponentId("com.example.plugina", "com.example.plugina.Svc")
                val compB = PluginComponentId("com.example.pluginb", "com.example.pluginb.Svc")
                val descA = compliantDescriptor(compA, versionCode = 1L)
                val descB = compliantDescriptor(compB, versionCode = 1L)
                val (coordinator, registry) =
                    buildTestCoordinator(
                        scope = scope,
                        descriptorsProvider = { listOf(descA, descB) },
                        connector =
                            IsolatedPluginBinderConnector { _, _, _, _ ->
                                IsolatedBindTransportResult.Connected(createJvmFakePluginBinder(), unbind = {})
                            },
                    )
                coordinator.refreshInstalledPlugins()
                assertTrue(coordinator.authorizeAndSelfCheck(compA).succeeded)
                assertTrue(coordinator.authorizeAndSelfCheck(compB).succeeded)

                val flacFmt =
                    Format
                        .Builder()
                        .setId("a1")
                        .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                        .setSampleRate(48_000)
                        .setChannelCount(2)
                        .build()
                val opusFmt =
                    Format
                        .Builder()
                        .setId("a2")
                        .setSampleMimeType(MimeTypes.AUDIO_OPUS)
                        .setSampleRate(48_000)
                        .setChannelCount(2)
                        .build()

                var prefs =
                    DecoderPluginPreferences(
                        policy = DecoderPluginPolicy.FORMAT_PREFERRED,
                        audioPluginOrder = listOf(compA.flattenedKey, compB.flattenedKey),
                        audioFormatPreferred = mapOf(MimeTypes.AUDIO_FLAC to PluginPreferenceCodec.encodePluginBackendKey(compA)),
                    )
                var sessionOverride: String? = null
                val failed = linkedSetOf<FailedBackendKey>()
                val router =
                    DecoderRouter(
                        eligiblePluginsProvider = { registry.getEligiblePlugins() },
                        policyProvider = {
                            PluginPreferenceCodec.toAudioRoutingPolicy(
                                preferences = prefs,
                                preferSoftwareAudio = false,
                                stereoDownmixEnabled = false,
                                authorizedComponents = registry.getAllTrustedRecords().keys,
                                sessionOverrideKey = sessionOverride,
                            )
                        },
                        failedBackendsProvider = { failed.toSet() },
                    )

                // 1) FORMAT_PREFERRED 下未预设格式 opus：选路不自动启用插件，但播放器会话菜单仍列出全部双插件
                assertTrue(router.resolveAudioPluginCandidates(opusFmt).isEmpty())
                assertEquals(
                    listOf(compA, compB),
                    router.resolveAvailableAudioPluginsForSession(opusFmt).map { it.record.trustKey.component },
                )

                // 2) FORMAT_PREFERRED 下对已预设 flac，当前媒体临时覆盖选 compB 时，候选队首必须变为 compB
                sessionOverride = PluginPreferenceCodec.encodePluginBackendKey(compB)
                assertEquals(
                    listOf(compB, compA),
                    router.resolveAudioPluginCandidates(flacFmt).map { it.record.trustKey.component },
                )
                assertEquals(
                    DecoderBackendId.Plugin(compB),
                    router.resolveAudioRoute(flacFmt, systemSupported = true, ffmpegSupported = true).primaryBackend,
                )

                // 3) 清除临时覆盖，仅按格式首选 compA；模拟 compA 失败后同轨后备 compB 自动顶替
                sessionOverride = null
                assertEquals(
                    listOf(compA, compB),
                    router.resolveAudioPluginCandidates(flacFmt).map { it.record.trustKey.component },
                )
                failed += FailedBackendKey("a1", DecoderBackendId.Plugin(compA), 1L)
                assertEquals(
                    listOf(compB),
                    router.resolveAudioPluginCandidates(flacFmt).map { it.record.trustKey.component },
                )
                assertEquals(
                    DecoderBackendId.Plugin(compB),
                    router.resolveAudioRoute(flacFmt, systemSupported = false, ffmpegSupported = false).primaryBackend,
                )

                // 4) 切回 AUTO_SUPPLEMENT 后，历史 audioFormatPreferred 保留在 prefs 中但运行时不越权抢占系统解码器
                failed.clear()
                prefs = prefs.copy(policy = DecoderPluginPolicy.AUTO_SUPPLEMENT)
                assertTrue(MimeTypes.AUDIO_FLAC in prefs.audioFormatPreferred)
                assertEquals(
                    DecoderBackendId.System,
                    router.resolveAudioRoute(flacFmt, systemSupported = true, ffmpegSupported = true).primaryBackend,
                )
            } finally {
                scope.cancel()
            }
        }

    /**
     * 测试场景：播放中主动撤销或禁用插件触发 `closeConnectionsFor` 主动解绑（Android 不会回调 `onServiceDisconnected`）。
     * 触发操作：建立活跃隔离连接、注册会话关闭钩子，随后执行 [PluginConnectionManager.closeConnectionsFor] 与对已关闭连接的二次注册。
     * 预期结果：关闭钩子在解绑前同步触发以立即中止会话，已关闭连接上晚到的注册也立刻触发零竞态。
     */
    @Test
    fun activePluginConnection_closeConnectionsForSynchronouslyInvokesSessionCloseListeners() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val comp = PluginComponentId("com.example.revoke", "com.example.revoke.Svc")
                val desc = compliantDescriptor(comp, versionCode = 1L)
                val discovery =
                    object : PluginDiscoverySource {
                        override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(desc)

                        override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                            desc.takeIf { it.component == component }
                    }
                val trustStore = NoBackupPluginTrustStore(File(tempFolder.newFolder(), "trust.json"))
                val registry = PluginRegistryManager(discovery, trustStore)
                val connMgr =
                    PluginConnectionManager(
                        registryManager = registry,
                        binderConnector =
                            IsolatedPluginBinderConnector { _, _, _, _ ->
                                IsolatedBindTransportResult.Connected(createJvmFakePluginBinder(), unbind = {})
                            },
                    )
                try {
                    registry.reconcileInstalledPlugins()
                    assertNotNull(registry.authorizePlugin(comp))
                    val outcome = connMgr.connectAndVerify(comp)
                    assertTrue(outcome is PluginConnectOutcome.Success)
                    val connection = (outcome as PluginConnectOutcome.Success).connection

                    var closedHookTriggered = 0
                    connection.addCloseListener { closedHookTriggered++ }
                    connMgr.closeConnectionsFor(comp)
                    assertTrue(connection.isClosed)
                    assertEquals(1, closedHookTriggered)

                    var lateHookTriggered = 0
                    connection.addCloseListener { lateHookTriggered++ }
                    assertEquals(1, lateHookTriggered)
                } finally {
                    connMgr.close()
                }
            } finally {
                scope.cancel()
            }
        }

    /**
     * 测试场景：应用冷启动与播放器前台恢复时异步触发插件扫描，并在首轮扫描在途期间安装新插件后触发尾随刷新。
     * 触发操作：调用 [PluginRuntimeCoordinator.startAsync] 阻塞首轮扫描，在途期间动态新增第二个插件并连续
     * 调用两次 [PluginRuntimeCoordinator.refreshInstalledPluginsAsync]，随后放行首轮扫描。
     * 预期结果：`startAsync` 与 `refreshInstalledPluginsAsync` 均不阻塞调用线程；广播接收器仅注册一次；
     * 在途期间的两次连续请求被尾随合并为恰好一轮补跑（总计 2 次扫描），最终快照包含新装插件且零跨包绑定。
     */
    @Test
    fun coordinator_startAsyncAndRefreshAsyncCoalesceTrailingRefreshWithoutDroppingNewPlugins() =
        runBlocking {
            val comp1 = PluginComponentId("com.example.async1", "com.example.async1.Svc")
            val comp2 = PluginComponentId("com.example.async2", "com.example.async2.Svc")
            val desc1 = compliantDescriptor(comp1, versionCode = 1L)
            val desc2 = compliantDescriptor(comp2, versionCode = 1L)
            val currentInstalled = java.util.concurrent.atomic.AtomicReference(listOf(desc1))
            val scanCount = AtomicInteger(0)
            val registerCount = AtomicInteger(0)
            val firstScanStarted = java.util.concurrent.CountDownLatch(1)
            val allowFirstScanFinish = java.util.concurrent.CountDownLatch(1)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val discovery =
                    object : PluginDiscoverySource {
                        override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> {
                            val seq = scanCount.incrementAndGet()
                            if (seq == 1) {
                                firstScanStarted.countDown()
                                allowFirstScanFinish.await(3L, java.util.concurrent.TimeUnit.SECONDS)
                            }
                            return currentInstalled.get()
                        }

                        override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                            currentInstalled.get().firstOrNull { it.component == component }
                    }
                val trustStore = NoBackupPluginTrustStore(File(tempFolder.newFolder(), "trust.json"))
                val registry = PluginRegistryManager(discovery, trustStore)
                val connMgr =
                    PluginConnectionManager(
                        registryManager = registry,
                        binderConnector =
                            IsolatedPluginBinderConnector { _, _, _, _ ->
                                error("静态扫描绝不得发起跨包绑定")
                            },
                    )
                val coordinator =
                    PluginRuntimeCoordinator(
                        registryManager = registry,
                        connectionManager = connMgr,
                        budgetGuard = PluginMemoryBudgetGuard(),
                        appScope = scope,
                        ioDispatcher = Dispatchers.IO,
                        devicePrimaryAbi = "arm64-v8a",
                        registerPackageReceiver = {
                            registerCount.incrementAndGet()
                            null
                        },
                    )

                // startAsync 立即返回不阻塞，且幂等只触发一次广播注册
                coordinator.startAsync()
                coordinator.startAsync()
                assertTrue("首轮扫描应在后台线程启动", firstScanStarted.await(2L, java.util.concurrent.TimeUnit.SECONDS))

                // 首轮扫描进行中：新安装第二个插件并连续触发两次异步刷新，应合并为恰好一次尾随补跑
                currentInstalled.set(listOf(desc1, desc2))
                coordinator.refreshInstalledPluginsAsync()
                coordinator.refreshInstalledPluginsAsync()

                allowFirstScanFinish.countDown()
                val deadlineMs = System.currentTimeMillis() + 2_000L
                while (coordinator.snapshot.value.plugins.size < 2 && System.currentTimeMillis() < deadlineMs) {
                    delay(10L)
                }

                assertEquals(1, registerCount.get())
                assertEquals("首轮扫描 + 合并后单次尾随补跑应恰好为 2 次", 2, scanCount.get())
                assertEquals(setOf(comp1, comp2), coordinator.snapshot.value.plugins.map { it.component }.toSet())
            } finally {
                allowFirstScanFinish.countDown()
                scope.cancel()
            }
        }

    /**
     * 测试场景：验证 [PluginRegistryManager.getEligiblePlugins] 在冷启动尚未完成异步对账时的双路径行为：
     * 路径一为无已授权插件（零 IPC 快速空返回），路径二为已持久化授权插件通过外部 Intent 冷启动直达选路。
     * 触发操作：分别在空信任库与预写入已自检通过信任记录的新建 [PluginRegistryManager] 实例上直接调用
     * `getEligiblePlugins()`（不提前调用 `reconcileInstalledPlugins()`）。
     * 预期结果：空信任库直接返回空列表且触发 `0` 次发现扫描；已授权非空信任库按需完成首次对账并返回目标插件，
     * 后续重复调用不再触发额外扫描。
     */
    @Test
    fun registry_getEligiblePluginsSkipsScanWhenNoTrustedPluginsAndLazyReconcilesWhenTrustedExists() {
        val comp = PluginComponentId("com.example.cold", "com.example.cold.Svc")
        val desc = compliantDescriptor(comp, versionCode = 1L)
        val emptyScanCount = AtomicInteger(0)
        val emptyDiscovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> {
                    emptyScanCount.incrementAndGet()
                    return listOf(desc)
                }

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    desc.takeIf { it.component == component }
            }
        val emptyRegistry = PluginRegistryManager(emptyDiscovery, NoBackupPluginTrustStore(File(tempFolder.newFolder(), "empty.json")))
        assertTrue(emptyRegistry.getEligiblePlugins().isEmpty())
        assertEquals("无已授权插件时 getEligiblePlugins 必须零扫描开销", 0, emptyScanCount.get())

        // 模拟应用重启后已有持久化授权插件，尚未完成异步 startAsync() 对账即收到外部 Intent 直接选路
        val persistedFile = File(tempFolder.newFolder(), "trusted.json")
        val seedStore = NoBackupPluginTrustStore(persistedFile)
        val seedRegistry = PluginRegistryManager(emptyDiscovery, seedStore)
        val seedConnMgr =
            PluginConnectionManager(
                registryManager = seedRegistry,
                binderConnector =
                    IsolatedPluginBinderConnector { _, _, _, _ ->
                        IsolatedBindTransportResult.Connected(createJvmFakePluginBinder(), unbind = {})
                    },
            )
        try {
            seedRegistry.reconcileInstalledPlugins()
            assertNotNull(seedRegistry.authorizePlugin(comp))
            val seedOutcome = seedConnMgr.connectAndVerify(comp)
            assertTrue(seedOutcome is PluginConnectOutcome.Success)
            (seedOutcome as PluginConnectOutcome.Success).connection.close()
        } finally {
            seedConnMgr.close()
        }

        val coldScanCount = AtomicInteger(0)
        val coldDiscovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> {
                    coldScanCount.incrementAndGet()
                    return listOf(desc)
                }

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    desc.takeIf { it.component == component }
            }
        val coldRegistry = PluginRegistryManager(coldDiscovery, NoBackupPluginTrustStore(persistedFile))
        val firstEligible = coldRegistry.getEligiblePlugins()
        assertEquals("已授权插件冷启动直达选路绝不得漏选", listOf(comp), firstEligible.map { it.trustKey.component })
        assertEquals("首次按需对账恰好执行 1 次", 1, coldScanCount.get())

        val secondEligible = coldRegistry.getEligiblePlugins()
        assertEquals(listOf(comp), secondEligible.map { it.trustKey.component })
        assertEquals("对账完成后热路径选路必须零额外扫描", 1, coldScanCount.get())
    }

    private fun buildTestCoordinator(
        scope: CoroutineScope,
        descriptorsProvider: () -> List<DiscoveredPluginDescriptor>,
        connector: IsolatedPluginBinderConnector,
    ): Pair<PluginRuntimeCoordinator, PluginRegistryManager> {
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = descriptorsProvider()

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    descriptorsProvider().firstOrNull { it.component == component }
            }
        val trustStore = NoBackupPluginTrustStore(File(tempFolder.newFolder(), "trust.json"))
        val registry = PluginRegistryManager(discovery, trustStore)
        val connMgr = PluginConnectionManager(registry, connector, handshakeTimeoutMs = 1_500L)
        val coordinator =
            PluginRuntimeCoordinator(
                registryManager = registry,
                connectionManager = connMgr,
                budgetGuard = PluginMemoryBudgetGuard(),
                appScope = scope,
                ioDispatcher = Dispatchers.Default,
                devicePrimaryAbi = "arm64-v8a",
            )
        return coordinator to registry
    }

    private fun compliantDescriptor(
        component: PluginComponentId,
        versionCode: Long,
    ): DiscoveredPluginDescriptor =
        DiscoveredPluginDescriptor(
            component = component,
            displayName = "Reference Audio Plugin",
            versionName = "1.0.$versionCode",
            versionCode = versionCode,
            signingCertSha256s = setOf("a".repeat(64)),
            minProtocolMajor = 1,
            maxProtocolMajor = 1,
            protocolMinor = 0,
            complianceIssues = emptySet(),
            sourceApkPath = "",
            nativeAbis = setOf("arm64-v8a"),
            declaredAudioMimes = listOf(MimeTypes.AUDIO_FLAC, MimeTypes.AUDIO_OPUS),
        )

    private fun createJvmFakePluginBinder(): android.os.IBinder {
        lateinit var proxyBinder: android.os.IBinder
        val pluginImpl = FakeHealthyPluginImpl { proxyBinder }
        proxyBinder =
            Proxy.newProxyInstance(
                android.os.IBinder::class.java.classLoader,
                arrayOf(android.os.IBinder::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "queryLocalInterface" -> pluginImpl
                    "isBinderAlive", "pingBinder", "unlinkToDeath" -> true
                    "getInterfaceDescriptor" -> IDecoderPlugin.DESCRIPTOR
                    "linkToDeath" -> null
                    else -> null
                }
            } as android.os.IBinder
        return proxyBinder
    }

    /** 进程内健康假插件接口实现（不继承 Android `Binder`，适配纯 JVM 单元测试）。 */
    private class FakeHealthyPluginImpl(
        private val binderProvider: () -> android.os.IBinder,
    ) : IDecoderPlugin {
        override fun asBinder(): android.os.IBinder = binderProvider()

        override fun handshake(request: PluginHandshakeRequest): PluginHandshakeResult =
            PluginHandshakeResult(
                errorCode = DecoderPluginContract.ERROR_NONE,
                negotiatedMajor = 1,
                negotiatedMinor = 0,
                negotiatedFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
                pluginVersionName = "1.0.0",
                pluginVersionCode = 1L,
                effectiveMaxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                effectiveMaxConcurrentSessions = 2,
                isolatedPid = 12345,
                isolatedUid = 99001,
                selfCheckSummary = "ok",
                echoedNonce = request.handshakeNonce,
            )

        override fun getCapabilities(): PluginCapabilities =
            PluginCapabilities(
                codecs =
                    listOf(
                        CodecCapability(
                            mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                            mimeType = MimeTypes.AUDIO_FLAC,
                            codecDisplayName = "Reference FLAC",
                            supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                            maxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                            maxConcurrentSessions = 2,
                            maxAudioChannels = 8,
                            supportedPcmEncodings =
                                (1 shl DecoderPluginContract.PCM_ENCODING_S16LE) or
                                    (1 shl DecoderPluginContract.PCM_ENCODING_F32LE),
                        ),
                        CodecCapability(
                            mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                            mimeType = MimeTypes.AUDIO_OPUS,
                            codecDisplayName = "Reference Opus",
                            supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                            maxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                            maxConcurrentSessions = 2,
                            maxAudioChannels = 8,
                            supportedPcmEncodings = 1 shl DecoderPluginContract.PCM_ENCODING_S16LE,
                        ),
                    ),
                nativeLibraryAbi = "arm64-v8a",
                engineSummary = "fake",
            )

        override fun createSession(
            config: DecoderSessionConfig?,
            inputMemory: android.os.SharedMemory?,
            outputMemory: android.os.SharedMemory?,
            callback: IDecoderCallback?,
        ): IDecoderSession? = null
    }
}
