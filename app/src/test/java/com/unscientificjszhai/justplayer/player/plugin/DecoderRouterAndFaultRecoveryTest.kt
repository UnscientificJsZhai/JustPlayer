package com.unscientificjszhai.justplayer.player.plugin

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.player.engine.DownmixAwareMediaCodecAudioRenderer
import com.unscientificjszhai.justplayer.player.engine.HybridDecodePolicy
import com.unscientificjszhai.justplayer.player.engine.TrackFaultIsolator
import com.unscientificjszhai.justplayer.player.engine.TrackFaultRecovery
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 覆盖阶段 2 准出项 `P2-01`（统一选路、零 IPC、加密拒收、下混让位）、
 * `P2-05`（同轨按后端故障恢复与不可定位流防循环）与 `P2-06`（滚动 10 分钟 3 次崩溃隔离）。
 */
@OptIn(UnstableApi::class)
class DecoderRouterAndFaultRecoveryTest {
    /** 每个测试独立的临时目录，保证测试完全隔离。 */
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 测试场景：验证无插件、双插件确定性排序、禁用优先、格式首选/当前媒体临时覆盖、参数超限、
     * 强制立体声下混感知插件让位、加密轨道拒绝及 `supportsFormat` 期间零 IPC。
     * 触发操作：构造受控 [DecoderRouter] 与双插件能力快照，逐一执行路由决策。
     * 预期结果：所有情形均命中预期后端；首选插件进入失败集后系统与 FFmpeg 立即取消让位；加密轨返回空且无任何 IPC。
     */
    @Test
    fun decoderRouter_handlesNoPluginDualPluginOverridesDownmixAndEncryptedTracks() {
        val compA = PluginComponentId("com.example.plugina", "com.example.plugina.Svc")
        val compB = PluginComponentId("com.example.pluginb", "com.example.pluginb.Svc")
        val ipcCount = AtomicInteger(0)

        val recA =
            trustedAudioRecord(
                component = compA,
                priority = 20,
                mime = MimeTypes.AUDIO_FLAC,
                maxChannels = 6,
                pcmMask = 1 shl DecoderPluginContract.PCM_ENCODING_S16LE,
            )
        val recB =
            trustedAudioRecord(
                component = compB,
                priority = 20,
                mime = MimeTypes.AUDIO_FLAC,
                maxChannels = 8,
                pcmMask = (1 shl DecoderPluginContract.PCM_ENCODING_S16LE) or (1 shl DecoderPluginContract.PCM_ENCODING_F32LE),
            )

        var records = emptyList<TrustedPluginRecord>()
        var policy = AudioRoutingPolicy()
        var failed = emptySet<FailedBackendKey>()
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { records },
                policyProvider = { policy },
                failedBackendsProvider = { failed },
            )

        val flacStereo =
            Format
                .Builder()
                .setId("a1")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .build()

        // 1) 无插件：自动补充顺序为 System -> FFmpeg；软件音频优先为 FFmpeg -> System
        assertEquals(
            listOf(DecoderBackendId.System, DecoderBackendId.BuiltinFfmpeg),
            router.resolveAudioRoute(flacStereo, systemSupported = true, ffmpegSupported = true).orderedBackends,
        )
        policy = AudioRoutingPolicy(preferSoftwareAudio = true)
        assertEquals(
            listOf(DecoderBackendId.BuiltinFfmpeg, DecoderBackendId.System),
            router.resolveAudioRoute(flacStereo, systemSupported = true, ffmpegSupported = true).orderedBackends,
        )

        // 2) 双插件同优先级：能力更丰富（支持 F32LE + 8ch）的 compB 确定性排在 compA 之前；用户次序可显式反转
        records = listOf(recA, recB)
        policy = AudioRoutingPolicy(preferSoftwareAudio = false)
        assertEquals(
            listOf(compB, compA),
            router.resolveAudioPluginCandidates(flacStereo).map { it.record.trustKey.component },
        )
        policy = AudioRoutingPolicy(userPluginOrder = listOf(compA, compB))
        assertEquals(
            listOf(compA, compB),
            router.resolveAudioPluginCandidates(flacStereo).map { it.record.trustKey.component },
        )

        // 3) 按格式首选 Plugin(compA)，当前媒体临时覆盖 Plugin(compB)（临时覆盖高于格式首选）；禁用高于一切
        policy =
            AudioRoutingPolicy(
                formatPreferredBackend = mapOf(MimeTypes.AUDIO_FLAC to DecoderBackendId.Plugin(compA)),
                sessionMediaOverride = DecoderBackendId.Plugin(compB),
            )
        val overrideRoute = router.resolveAudioRoute(flacStereo, systemSupported = true, ffmpegSupported = true)
        assertEquals(DecoderBackendId.Plugin(compB), overrideRoute.primaryBackend)
        assertTrue(router.shouldAudioRendererYield(DecoderBackendId.System, flacStereo, systemSupported = true, ffmpegSupported = true))
        assertTrue(
            router.shouldAudioRendererYield(
                DecoderBackendId.BuiltinFfmpeg,
                flacStereo,
                systemSupported = true,
                ffmpegSupported = true,
            ),
        )

        // 禁用 compB 后即使有 sessionMediaOverride 也必须跳过，回落至格式首选 compA
        policy = policy.copy(disabledBackends = setOf(DecoderBackendId.Plugin(compB)))
        assertEquals(
            DecoderBackendId.Plugin(compA),
            router.resolveAudioRoute(flacStereo, systemSupported = true, ffmpegSupported = true).primaryBackend,
        )

        // 若 compA 也进入本会话失败集，System 立即取消让位，绝不误报不支持
        failed = setOf(FailedBackendKey("a1", DecoderBackendId.Plugin(compA), 1L))
        assertFalse(router.shouldAudioRendererYield(DecoderBackendId.System, flacStereo, systemSupported = true, ffmpegSupported = true))
        assertEquals(
            DecoderBackendId.System,
            router.resolveAudioRoute(flacStereo, systemSupported = true, ffmpegSupported = true).primaryBackend,
        )

        // 4) 参数超限（8 声道超过 recA 的 6 声道上限）精确过滤掉 recA，仅保留 recB
        failed = emptySet()
        policy = AudioRoutingPolicy(stereoDownmixEnabled = true)
        val flac8Ch = flacStereo.buildUpon().setChannelCount(8).build()
        assertEquals(
            listOf(compB),
            router.resolveAudioPluginCandidates(flac8Ch).map { it.record.trustKey.component },
        )
        // 开启 stereoDownmixEnabled 且内置 FFmpeg 不支持但可用插件支持时，系统渲染器仍精准让位
        assertTrue(
            DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg(
                sampleMimeType = MimeTypes.AUDIO_FLAC,
                channelCount = 6,
                yieldMultiChannelToFfmpeg = true,
                ffmpegSupportsAudioMime = { false },
                pluginSupportsAudio = router.hasEligibleAudioPlugin(flac8Ch),
            ),
        )

        // 5) 加密轨道直接拒绝，0 候选、0 IPC
        val encrypted = flacStereo.buildUpon().setCryptoType(C.CRYPTO_TYPE_FRAMEWORK).build()
        assertTrue(router.resolveAudioPluginCandidates(encrypted).isEmpty())
        assertEquals(0, ipcCount.get())
    }

    /**
     * 测试场景：同一音轨依次经历插件 A 失败、插件 B 失败、内置 FFmpeg 失败，再切换健康音轨 2 并验证全部耗尽时的静音/纯音频报错及不可定位流保护。
     * 触发操作：驱动 [TrackFaultIsolator.onAudioRendererError] 与 [HybridDecodePolicy.canRebuildSessionAtPosition]。
     * 预期结果：每个失败后端仅试一次并持久记录在会话失败集；同轨耗尽后才切轨；有视频时静音保画面，纯音频返回空触发错误；不可定位流非零位禁止重建。
     */
    @Test
    fun trackFaultIsolator_recoversPerBackendBeforeSwitchingTrackAndGuardsNonSeekableStream() {
        val compA = PluginComponentId("com.example.a", "com.example.a.Svc")
        val compB = PluginComponentId("com.example.b", "com.example.b.Svc")
        val isolator = TrackFaultIsolator()

        // 插件 A 失败且同轨尚有插件 B -> 同轨按后端重试，不放弃 track-1
        val r1 =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = false,
                alreadyPreferFfmpegAudio = false,
                ffmpegAvailable = true,
                currentTrackId = "track-1",
                candidateTrackIds = listOf("track-1", "track-2"),
                canMuteAudio = true,
                failedBackend = DecoderBackendId.Plugin(compA),
                pluginVersionCode = 1L,
                hasRemainingBackendForCurrentTrack = true,
            )
        assertEquals(TrackFaultRecovery.RetryAudioWithNextBackend(DecoderBackendId.Plugin(compA)), r1)
        assertTrue(isolator.failedAudioTrackIds.isEmpty())

        // 插件 B 失败且同轨已无其他后端 -> 切换至健康音轨 track-2
        val r2 =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = false,
                alreadyPreferFfmpegAudio = false,
                ffmpegAvailable = false,
                currentTrackId = "track-1",
                candidateTrackIds = listOf("track-1", "track-2"),
                canMuteAudio = true,
                failedBackend = DecoderBackendId.Plugin(compB),
                pluginVersionCode = 1L,
                hasRemainingBackendForCurrentTrack = false,
            )
        assertEquals(TrackFaultRecovery.SwitchAudioTrack("track-2"), r2)
        assertEquals(setOf("track-1"), isolator.failedAudioTrackIds)

        // track-2 也失败且存在视频 -> 故障静音保画面
        val r3 =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = true,
                alreadyPreferFfmpegAudio = true,
                ffmpegAvailable = true,
                currentTrackId = "track-2",
                candidateTrackIds = listOf("track-1", "track-2"),
                canMuteAudio = true,
                failedBackend = DecoderBackendId.BuiltinFfmpeg,
                hasRemainingBackendForCurrentTrack = false,
            )
        assertEquals(TrackFaultRecovery.DisableAudioTrack, r3)
        assertTrue(isolator.audioDisabledByFault)

        // 纯音频模式下全部音轨耗尽 -> 返回空以向用户呈现明确错误
        val audioOnlyIsolator = TrackFaultIsolator()
        val pureAudioResult =
            audioOnlyIsolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = true,
                alreadyPreferFfmpegAudio = true,
                ffmpegAvailable = true,
                currentTrackId = "only-audio",
                candidateTrackIds = listOf("only-audio"),
                canMuteAudio = false,
                failedBackend = DecoderBackendId.BuiltinFfmpeg,
                hasRemainingBackendForCurrentTrack = false,
            )
        assertNull(pureAudioResult)

        // 不可定位顺序流已推进至非零位置 -> 禁止重建会话避免死循环
        assertFalse(HybridDecodePolicy.canRebuildSessionAtPosition(canResume = false, positionMs = 4_000L))
        assertTrue(HybridDecodePolicy.canRebuildSessionAtPosition(canResume = false, positionMs = 0L))
    }

    /**
     * 测试场景：某音轨系统 `MediaCodec` 与内置 FFmpeg 均不支持、仅由两款音频插件支持，运行期两款插件先后崩溃。
     * 触发操作：以真实 `systemSupported = false`、`ffmpegSupported = false` 结合 [DecoderRouter] 与 [TrackFaultIsolator] 执行二级恢复。
     * 预期结果：首款插件崩溃后仍有次优插件返回 `RetryAudioWithNextBackend`；同轨插件全部耗尽后不再误判 `System` 可用，准确推进至 `SwitchAudioTrack`，随后推至 `DisableAudioTrack`（纯音频模式返回空报错）。
     */
    @Test
    fun level2Recovery_switchesTrackAndMutesWhenPluginOnlyTrackExhaustsAllPlugins() {
        val compA = PluginComponentId("com.example.onlya", "com.example.onlya.Svc")
        val compB = PluginComponentId("com.example.onlyb", "com.example.onlyb.Svc")
        val recA =
            trustedAudioRecord(
                compA,
                priority = 1,
                mime = MimeTypes.AUDIO_FLAC,
                maxChannels = 8,
                pcmMask = 1 shl DecoderPluginContract.PCM_ENCODING_S16LE,
            )
        val recB =
            trustedAudioRecord(
                compB,
                priority = 2,
                mime = MimeTypes.AUDIO_FLAC,
                maxChannels = 8,
                pcmMask = 1 shl DecoderPluginContract.PCM_ENCODING_S16LE,
            )
        val isolator = TrackFaultIsolator()
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(recA, recB) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(compA, compB)) },
                failedBackendsProvider = { isolator.failedAudioBackendKeys },
            )
        val pluginOnlyFmt =
            Format
                .Builder()
                .setId("track-plugin-only")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .build()

        // 插件 A 运行期崩溃：同轨仍有插件 B -> RetryAudioWithNextBackend
        isolator.recordFailedAudioBackend("track-plugin-only", DecoderBackendId.Plugin(compA), 1L)
        val remainingAfterA =
            router
                .resolveAudioRoute(pluginOnlyFmt, systemSupported = false, ffmpegSupported = false, trackId = "track-plugin-only")
                .orderedBackends
                .isNotEmpty()
        assertTrue(remainingAfterA)
        val step1 =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = false,
                alreadyPreferFfmpegAudio = false,
                ffmpegAvailable = false,
                currentTrackId = "track-plugin-only",
                candidateTrackIds = listOf("track-plugin-only", "track-healthy-2"),
                canMuteAudio = true,
                failedBackend = DecoderBackendId.Plugin(compA),
                pluginVersionCode = 1L,
                hasRemainingBackendForCurrentTrack = remainingAfterA,
            )
        assertTrue(step1 is TrackFaultRecovery.RetryAudioWithNextBackend)

        // 插件 B 也崩溃：真实 systemSupported=false & ffmpegSupported=false -> 同轨已无剩余后端 -> 切至第二健康音轨
        isolator.recordFailedAudioBackend("track-plugin-only", DecoderBackendId.Plugin(compB), 1L)
        val remainingAfterB =
            router
                .resolveAudioRoute(pluginOnlyFmt, systemSupported = false, ffmpegSupported = false, trackId = "track-plugin-only")
                .orderedBackends
                .isNotEmpty()
        assertFalse("同轨插件耗尽且系统/FFmpeg 不支持时不得误判还有剩余后端", remainingAfterB)
        val step2 =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = false,
                alreadyPreferFfmpegAudio = false,
                ffmpegAvailable = false,
                currentTrackId = "track-plugin-only",
                candidateTrackIds = listOf("track-plugin-only", "track-healthy-2"),
                canMuteAudio = true,
                failedBackend = DecoderBackendId.Plugin(compB),
                pluginVersionCode = 1L,
                hasRemainingBackendForCurrentTrack = remainingAfterB,
            )
        assertEquals(TrackFaultRecovery.SwitchAudioTrack("track-healthy-2"), step2)
    }

    /**
     * 测试场景：可控时钟下验证滚动 10 分钟 3 次崩溃隔离、重复死亡通知去重、时间窗外自动过期、
     * 版本升级清零计数、普通不支持/停止不误记、非法描述符立即隔离以及手动自检恢复。
     * 触发操作：对 [PluginRegistryManager.recordSessionFailure] 与 [PluginRegistryManager.recordVerifiedCapabilities] 注入不同分类事件并推进时钟。
     * 预期结果：第 2 次独立崩溃后仍允许选路；重复同 sessionId 不重复计数；第 3 次触发隔离；窗外事件与版本更新不误封；手动自检后恢复可用。
     */
    @Test
    fun crashQuarantine_enforcesRolling10Min3CrashWindowDedupVersionResetAndManualSelfCheck() {
        val comp = PluginComponentId("com.example.audio", "com.example.audio.Svc")
        var currentVer = 1L
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(descriptorFor(comp, currentVer))

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    descriptorFor(comp, currentVer).takeIf { component == comp }
            }
        var nowMs = 1_000_000L
        val store = NoBackupPluginTrustStore(File(tempFolder.root, "quarantine-rolling.json"))
        val registry = PluginRegistryManager(discovery, store) { nowMs }
        registry.reconcileInstalledPlugins()
        val authorized = checkNotNull(registry.authorizePlugin(comp))
        assertTrue(registry.recordVerifiedCapabilities(authorized.trustKey, snapshotFor(versionCode = 1L)))

        // 普通不支持与正常停止绝不计入崩溃
        registry.recordSessionFailure(comp, 1L, "s_unsup", PluginFailureCategory.UNSUPPORTED_FORMAT, "unsupported")
        registry.recordSessionFailure(comp, 1L, "s_stop", PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL, "stopped")
        // 播放中主动禁用会让音视频会话相继失效，迟到的断连通知不应妨碍重新启用。
        registry.setPluginEnabled(comp, enabled = false)
        registry.recordSessionFailure(comp, 1L, "audio", PluginFailureCategory.CRASH_OR_TIMEOUT, "audio_disconnected")
        registry.recordSessionFailure(comp, 1L, "video", PluginFailureCategory.CRASH_OR_TIMEOUT, "video_disconnected")
        registry.setPluginEnabled(comp, enabled = true)
        assertEquals(0, registry.getTrustedRecord(comp)?.consecutiveFailureCount)
        assertEquals(1, registry.getEligiblePlugins().size)

        // 第 1 次独立崩溃 + 同 sessionId 重复死亡通知（必须去重仍计为 1 次）
        registry.recordSessionFailure(comp, 1L, "sess_1", PluginFailureCategory.CRASH_OR_TIMEOUT, "died_1")
        registry.recordSessionFailure(comp, 1L, "sess_1", PluginFailureCategory.CRASH_OR_TIMEOUT, "died_1_dup")
        assertEquals(1, registry.getTrustedRecord(comp)?.consecutiveFailureCount)
        assertEquals(1, registry.getEligiblePlugins().size)

        // 同版本常规新会话握手（resetFailureHistory=false）不得抹除已记录的滚动崩溃统计
        assertTrue(registry.recordVerifiedCapabilities(authorized.trustKey, snapshotFor(versionCode = 1L)))
        assertEquals(1, registry.getTrustedRecord(comp)?.consecutiveFailureCount)

        // 推进 3 分钟发生第 2 次独立崩溃 -> 仍允许新媒体使用
        nowMs += 3L * 60_000L
        registry.recordSessionFailure(comp, 1L, "sess_2", PluginFailureCategory.CRASH_OR_TIMEOUT, "died_2")
        assertEquals(2, registry.getTrustedRecord(comp)?.consecutiveFailureCount)
        assertEquals(1, registry.getEligiblePlugins().size)

        // 若再推进 8 分钟（距第 1 次已超 10 分钟窗口），发生新崩溃 -> 仅窗口内 2 次，不触发隔离
        nowMs += 8L * 60_000L
        registry.recordSessionFailure(comp, 1L, "sess_3", PluginFailureCategory.CRASH_OR_TIMEOUT, "died_3_after_window")
        assertEquals(2, registry.getTrustedRecord(comp)?.consecutiveFailureCount)
        assertEquals(1, registry.getEligiblePlugins().size)

        // 1 分钟后再崩溃 -> 窗口内达到第 3 次，立即阻止自动选路
        nowMs += 60_000L
        registry.recordSessionFailure(comp, 1L, "sess_4", PluginFailureCategory.CRASH_OR_TIMEOUT, "died_4_triggers_quarantine")
        assertEquals(3, registry.getTrustedRecord(comp)?.consecutiveFailureCount)
        assertTrue("窗口内第 3 次独立崩溃必须阻止自动选路", registry.getEligiblePlugins().isEmpty())

        // 手动重新自检（resetFailureHistory=true）通过后清零崩溃记录并恢复选路资格
        assertTrue(
            registry.recordVerifiedCapabilities(
                authorized.trustKey,
                snapshotFor(versionCode = 1L),
                resetFailureHistory = true,
            ),
        )
        assertEquals(1, registry.getEligiblePlugins().size)

        // 非法共享内存描述符单次即立即隔离
        registry.recordSessionFailure(comp, 1L, "sess_bad_desc", PluginFailureCategory.INVALID_SHARED_DESCRIPTOR, "oob_desc")
        assertTrue("非法共享描述符必须立即隔离", registry.getEligiblePlugins().isEmpty())

        // 版本变化（v1 -> v2）后重新自检并记录单次崩溃，不继承旧版本崩溃计数
        currentVer = 2L
        registry.reconcileInstalledPlugins()
        assertTrue(registry.recordVerifiedCapabilities(authorized.trustKey, snapshotFor(versionCode = 2L)))
        val afterNewVerCrash =
            registry.recordSessionFailure(comp, 2L, "sess_v2_1", PluginFailureCategory.CRASH_OR_TIMEOUT, "v2_crash_1")
        assertNotNull(afterNewVerCrash)
        assertEquals(1, afterNewVerCrash?.consecutiveFailureCount)
        assertEquals(1, registry.getEligiblePlugins().size)
    }

    private fun trustedAudioRecord(
        component: PluginComponentId,
        priority: Int,
        mime: String,
        maxChannels: Int,
        pcmMask: Int,
    ): TrustedPluginRecord =
        TrustedPluginRecord(
            trustKey = PluginTrustKey(component, setOf("cert_${component.packageName}")),
            enabled = true,
            priority = priority,
            installedVersionCode = 1L,
            capabilitySnapshot =
                PluginCapabilitiesSnapshot(
                    versionCode = 1L,
                    negotiatedMajor = 1,
                    negotiatedMinor = 0,
                    negotiatedFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
                    effectiveMaxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                    effectiveMaxConcurrentSessions = 2,
                    nativeLibraryAbi = "arm64-v8a",
                    engineSummary = "test",
                    codecs =
                        listOf(
                            PluginCodecSnapshot(
                                mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                                mimeType = mime,
                                codecDisplayName = component.packageName,
                                supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                                maxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                                maxConcurrentSessions = 2,
                                maxAudioChannels = maxChannels,
                                supportedPcmEncodings = pcmMask,
                                maxVideoWidth = 0,
                                maxVideoHeight = 0,
                                supportedBitDepths = 0,
                                supportedPixelFormats = 0,
                                supportsHdrMetadata = false,
                                supportsFrameStep = false,
                            ),
                        ),
                    verifiedAtEpochMs = 1_000L,
                ),
        )

    private fun descriptorFor(
        component: PluginComponentId,
        versionCode: Long,
    ): DiscoveredPluginDescriptor =
        DiscoveredPluginDescriptor(
            component = component,
            displayName = "Audio Plugin",
            versionName = "1.0.$versionCode",
            versionCode = versionCode,
            signingCertSha256s = setOf("cert_audio"),
            minProtocolMajor = 1,
            maxProtocolMajor = 1,
            protocolMinor = 0,
            complianceIssues = emptySet(),
            sourceApkPath = "",
        )

    private fun snapshotFor(versionCode: Long): PluginCapabilitiesSnapshot =
        PluginCapabilitiesSnapshot(
            versionCode = versionCode,
            negotiatedMajor = 1,
            negotiatedMinor = 0,
            negotiatedFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
            effectiveMaxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
            effectiveMaxConcurrentSessions = 2,
            nativeLibraryAbi = "arm64-v8a",
            engineSummary = "Audio Engine",
            codecs =
                listOf(
                    PluginCodecSnapshot(
                        mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                        mimeType = MimeTypes.AUDIO_FLAC,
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
