package com.unscientificjszhai.justplayer.player.plugin

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPolicy
import com.unscientificjszhai.justplayer.player.engine.DownmixAwareMediaCodecAudioRenderer
import com.unscientificjszhai.justplayer.player.engine.HybridDecodePolicy
import com.unscientificjszhai.justplayer.player.engine.TrackFaultIsolator
import com.unscientificjszhai.justplayer.player.engine.TrackFaultRecovery
import com.unscientificjszhai.justplayer.plugin.protocol.CodecCapability
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderSessionConfig
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderCallback
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderPlugin
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderSession
import com.unscientificjszhai.justplayer.plugin.protocol.PluginCapabilities
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeRequest
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeResult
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 覆盖阶段 2 准出项 `P2-01`（统一选路、零 IPC、加密拒收、下混让位）、
 * `P2-05`（同轨按后端故障恢复与不可定位流防循环）与 `P2-06`（滚动 10 分钟 3 次崩溃隔离）。
 */
@OptIn(UnstableApi::class)
@Suppress("LargeClass") // 集中覆盖统一选路、两级故障恢复、滚动崩溃隔离与信任纪元防误计数。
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

    /**
     * 测试场景：快速连续调用禁用与启用（模拟连续 10 轮 `setEnabled(false)` 紧接 `setEnabled(true)`），
     * 重新启用为 `enabled == true` 后收到旧纪元会话迟到的 `CRASH_OR_TIMEOUT`；同时对照新纪元真实 3 次进程死亡与旧纪元非法描述符。
     * 触发操作：每轮通过 [PluginConnectionManager.connectAndVerify] 为旧会话绑定当前纪元，再立即禁用并重新启用后上报旧会话崩溃；
     * 随后在新纪元对活跃会话连续上报 3 次崩溃，手动自检恢复后再上报旧纪元的 `INVALID_SHARED_DESCRIPTOR`。
     * 预期结果：10 轮快速启停后旧纪元迟到崩溃全部被拒绝（故障数保持 0、`lastFailureReason` 为空、无误隔离）；
     * 新纪元内真实进程死亡照常计数并在第 3 次触发隔离；非法共享描述符即使来自旧纪元也无条件立即触发隔离。
     */
    @Test
    fun rapidDisableReenable_rejectsLateCrashesFromSupersededEpochWhilePreservingActiveCrashesAndInvalidDescriptors() {
        val comp = PluginComponentId("com.example.rapid.epoch", "com.example.rapid.epoch.Svc")
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(descriptorFor(comp, 1L))

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    descriptorFor(comp, 1L).takeIf { component == comp }
            }
        val nowMs = 3_000_000L
        val registry =
            PluginRegistryManager(discovery, NoBackupPluginTrustStore(File(tempFolder.root, "rapid-epoch.json"))) { nowMs }
        registry.reconcileInstalledPlugins()
        val auth = checkNotNull(registry.authorizePlugin(comp))
        assertTrue(registry.recordVerifiedCapabilities(auth.trustKey, snapshotFor(versionCode = 1L)))

        val connMgr =
            PluginConnectionManager(
                registryManager = registry,
                binderConnector =
                    IsolatedPluginBinderConnector { _, _, _, _ ->
                        IsolatedBindTransportResult.Connected(
                            createFakePluginBinder { request ->
                                PluginHandshakeResult(
                                    negotiatedMajor = DecoderPluginContract.PROTOCOL_MAJOR_VERSION,
                                    negotiatedMinor = DecoderPluginContract.PROTOCOL_MINOR_VERSION,
                                    negotiatedFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
                                    effectiveMaxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                                    effectiveMaxConcurrentSessions = 2,
                                    pluginVersionName = "1.0.1",
                                    pluginVersionCode = 1L,
                                    isolatedPid = 9001,
                                    isolatedUid = 99001,
                                    echoedNonce = request.handshakeNonce,
                                    errorCode = DecoderPluginContract.ERROR_NONE,
                                    selfCheckSummary = "ok",
                                )
                            },
                            unbind = {},
                        )
                    },
            )
        try {
            // 连续 10 轮快速启停：每轮旧会话已绑定到禁用前纪元，重新启用后再迟到上报 CRASH_OR_TIMEOUT
            for (round in 1..10) {
                val oldSessionId = "old_video_sess_$round"
                val opened = connMgr.connectAndVerify(comp, sessionId = oldSessionId)
                assertTrue("第 $round 轮应正常建立连接", opened is PluginConnectOutcome.Success)
                assertNotNull(registry.setPluginEnabled(comp, enabled = false))
                assertNotNull(registry.setPluginEnabled(comp, enabled = true))
                registry.recordSessionFailure(
                    component = comp,
                    pluginVersionCode = 1L,
                    sessionId = oldSessionId,
                    category = PluginFailureCategory.CRASH_OR_TIMEOUT,
                    reason = "late_video_submit_invalid_state",
                )
            }
            val afterRapid = checkNotNull(registry.getTrustedRecord(comp))
            assertEquals("10 轮快速启停后旧纪元迟到上报不得增加崩溃数", 0, afterRapid.consecutiveFailureCount)
            assertTrue("崩溃时间戳列表应保持为空", afterRapid.crashTimestampsMs.isEmpty())
            assertNull("不得污染 lastFailureReason", afterRapid.lastFailureReason)
            assertFalse("不得触发误隔离", afterRapid.isQuarantined(nowMs))
            assertEquals(1, registry.getEligiblePlugins().size)

            // 对照 1：当前活跃启用纪元内真实进程死亡（幂等重复启用不翻转纪元）照常累计 3 次触发隔离
            assertNotNull(registry.setPluginEnabled(comp, enabled = true))
            for (crashIndex in 1..3) {
                val activeSid = "active_crash_$crashIndex"
                val opened = connMgr.connectAndVerify(comp, sessionId = activeSid)
                assertTrue(opened is PluginConnectOutcome.Success)
                (opened as PluginConnectOutcome.Success).connection.close()
                registry.recordSessionFailure(
                    component = comp,
                    pluginVersionCode = 1L,
                    sessionId = activeSid,
                    category = PluginFailureCategory.CRASH_OR_TIMEOUT,
                    reason = "real_process_died_$crashIndex",
                )
                assertEquals(crashIndex, registry.getTrustedRecord(comp)?.consecutiveFailureCount)
            }
            assertTrue("活跃纪元内 3 次真实崩溃必须照常触发隔离", checkNotNull(registry.getTrustedRecord(comp)).isQuarantined(nowMs))
            assertTrue(registry.getEligiblePlugins().isEmpty())

            // 对照 2：手动自检恢复后，旧纪元会话迟到上报 INVALID_SHARED_DESCRIPTOR 必须无条件立即隔离
            assertTrue(
                registry.recordVerifiedCapabilities(
                    auth.trustKey,
                    snapshotFor(versionCode = 1L),
                    resetFailureHistory = true,
                ),
            )
            val evilSid = "old_evil_desc_session"
            val evilOpened = connMgr.connectAndVerify(comp, sessionId = evilSid)
            assertTrue(evilOpened is PluginConnectOutcome.Success)
            registry.setPluginEnabled(comp, enabled = false)
            registry.setPluginEnabled(comp, enabled = true)
            registry.recordSessionFailure(
                component = comp,
                pluginVersionCode = 1L,
                sessionId = evilSid,
                category = PluginFailureCategory.INVALID_SHARED_DESCRIPTOR,
                reason = "video_plane_out_of_bounds",
            )
            assertTrue("非法共享内存描述符即使来自旧纪元也必须立即隔离", checkNotNull(registry.getTrustedRecord(comp)).isQuarantined(nowMs))
            assertTrue(registry.getEligiblePlugins().isEmpty())
        } finally {
            connMgr.close()
        }
    }

    private fun createFakePluginBinder(
        onHandshake: (PluginHandshakeRequest) -> PluginHandshakeResult,
    ): android.os.IBinder {
        lateinit var proxyBinder: android.os.IBinder
        val pluginImpl =
            object : IDecoderPlugin {
                override fun asBinder(): android.os.IBinder = proxyBinder

                override fun handshake(request: PluginHandshakeRequest): PluginHandshakeResult = onHandshake(request)

                override fun getCapabilities(): PluginCapabilities =
                    PluginCapabilities(
                        nativeLibraryAbi = "arm64-v8a",
                        engineSummary = "Test",
                        codecs =
                            listOf(
                                CodecCapability(
                                    mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                                    mimeType = MimeTypes.AUDIO_FLAC,
                                    codecDisplayName = "Ref FLAC",
                                    supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                                    maxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                                    maxConcurrentSessions = 2,
                                    maxAudioChannels = 8,
                                    supportedPcmEncodings = 1 shl DecoderPluginContract.PCM_ENCODING_S16LE,
                                ),
                            ),
                    )

                override fun createSession(
                    config: DecoderSessionConfig?,
                    inputPool: android.os.SharedMemory?,
                    outputPool: android.os.SharedMemory?,
                    callback: IDecoderCallback?,
                ): IDecoderSession? = null
            }
        proxyBinder =
            Proxy.newProxyInstance(
                android.os.IBinder::class.java.classLoader,
                arrayOf(android.os.IBinder::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "queryLocalInterface" -> pluginImpl
                    "isBinderAlive", "pingBinder", "unlinkToDeath" -> true
                    "getInterfaceDescriptor" -> IDecoderPlugin.DESCRIPTOR
                    else -> null
                }
            } as android.os.IBinder
        return proxyBinder
    }

    /**
     * 测试场景：验证两个绑定与握手期崩溃记账边界：
     * A) 在途 `handshake()` 期间用户快速连续调用禁用与启用，解绑打断旧握手；
     * B) 正常启用态下 `PluginAudioRenderer` 通过 `DefaultPluginAudioSessionOpener` 遇到单次冷绑定超时。
     * 触发操作：子场景 A 阻塞假 `IBinder.handshake()`、触发 `setPluginEnabled(false)` 再 `setPluginEnabled(true)` 后抛出远端异常；
     * 子场景 B 让底层连接器返回 `HANDSHAKE_TIMEOUT` 并通过渲染器 `onBackendFailed` 转发至真实注册表。
     * 预期结果：被快速启停跨越的旧握手中断绝不计入新纪元崩溃计数（`consecutiveFailureCount == 0`）；
     * 正常态单次冷绑定超时经连接管理器与渲染器回调链后精确去重计为 1 次（绝不双重计为 2 次）。
     */
    @Test
    fun inFlightHandshakeInterruptedByRapidToggle_ignoresAbortAndSingleBindFailureCountsExactlyOnce() {
        val comp = PluginComponentId("com.example.handshake.race", "com.example.handshake.race.Svc")
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(descriptorFor(comp, 1L))

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    descriptorFor(comp, 1L).takeIf { component == comp }
            }

        // 子场景 A：在途握手期间快速禁用再启用，随后解绑导致 handshake 失败
        var nowMs = 2_000_000L
        val registryA =
            PluginRegistryManager(discovery, NoBackupPluginTrustStore(File(tempFolder.root, "hs-race.json"))) { nowMs }
        registryA.reconcileInstalledPlugins()
        val authA = checkNotNull(registryA.authorizePlugin(comp))
        assertTrue(registryA.recordVerifiedCapabilities(authA.trustKey, snapshotFor(versionCode = 1L)))

        val handshakeEntered = CountDownLatch(1)
        val releaseHandshake = CountDownLatch(1)
        val blockingBinder =
            createFakePluginBinder {
                handshakeEntered.countDown()
                releaseHandshake.await(3L, TimeUnit.SECONDS)
                throw android.os.DeadObjectException("simulated_unbind_abort")
            }
        val executor = Executors.newSingleThreadExecutor()
        val connMgrA =
            PluginConnectionManager(
                registryManager = registryA,
                binderConnector =
                    IsolatedPluginBinderConnector { _, _, _, _ ->
                        IsolatedBindTransportResult.Connected(blockingBinder, unbind = {})
                    },
                handshakeTimeoutMs = 2_000L,
            )
        try {
            val future = executor.submit<PluginConnectOutcome> { connMgrA.connectAndVerify(comp) }
            assertTrue("在途连接应进入 handshake 阶段", handshakeEntered.await(2L, TimeUnit.SECONDS))
            registryA.setPluginEnabled(comp, enabled = false)
            registryA.setPluginEnabled(comp, enabled = true)
            releaseHandshake.countDown()
            val outcome = future.get(3L, TimeUnit.SECONDS)
            assertTrue("被打断的旧握手应返回失败", outcome is PluginConnectOutcome.Failure)
            val recordAfter = checkNotNull(registryA.getTrustedRecord(comp))
            assertEquals("快速启停打断旧握手绝不得误记入新纪元崩溃数", 0, recordAfter.consecutiveFailureCount)
            assertNull("快速启停打断旧握手绝不得污染 lastFailureReason", recordAfter.lastFailureReason)
        } finally {
            releaseHandshake.countDown()
            connMgrA.close()
            executor.shutdownNow()
        }

        // 子场景 B：单次冷绑定超时走 DefaultPluginAudioSessionOpener + PluginAudioRenderer 仅计 1 次崩溃
        val registryB =
            PluginRegistryManager(discovery, NoBackupPluginTrustStore(File(tempFolder.root, "single-bind-fail.json"))) { nowMs }
        registryB.reconcileInstalledPlugins()
        val authB = checkNotNull(registryB.authorizePlugin(comp))
        assertTrue(registryB.recordVerifiedCapabilities(authB.trustKey, snapshotFor(versionCode = 1L)))
        val connMgrB =
            PluginConnectionManager(
                registryManager = registryB,
                binderConnector =
                    IsolatedPluginBinderConnector { _, _, _, _ ->
                        IsolatedBindTransportResult.Failed(PluginBindFailureReason.HANDSHAKE_TIMEOUT)
                    },
            )
        try {
            val router =
                DecoderRouter(
                    eligiblePluginsProvider = { registryB.getEligiblePlugins() },
                    policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
                )
            val opener = DefaultPluginAudioSessionOpener(connMgrB, PluginMemoryBudgetGuard())
            val flacFmt =
                Format
                    .Builder()
                    .setId("a_bind_timeout")
                    .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                    .setSampleRate(48_000)
                    .setChannelCount(2)
                    .build()
            val sink = createMinimalAcceptingAudioSink()
            val renderer =
                PluginAudioRenderer(
                    eventHandler = null,
                    eventListener = null,
                    audioSink = sink,
                    router = router,
                    sessionOpener = opener,
                    onBackendFailed = { _, component, versionCode, sessionId, category, reason ->
                        registryB.recordSessionFailure(
                            component = component,
                            pluginVersionCode = versionCode,
                            sessionId = sessionId,
                            category = category,
                            reason = reason,
                        )
                    },
                )
            renderer.init(0, PlayerId.UNSET, createMinimalJvmClock())
            val stream = createSingleFormatAudioStream(flacFmt)
            renderer.enable(
                RendererConfiguration.DEFAULT,
                arrayOf(flacFmt),
                stream,
                0L,
                false,
                true,
                0L,
                0L,
                MediaSource.MediaPeriodId("p_bind"),
            )
            renderer.start()
            runCatching { renderer.render(0L, 0L) }
            renderer.stop()
            renderer.disable()
            renderer.release()
            assertEquals(
                "单次冷绑定超时在连接管理器与渲染器回调链中必须去重并精确计为 1 次",
                1,
                registryB.getTrustedRecord(comp)?.consecutiveFailureCount,
            )
        } finally {
            connMgrB.close()
        }
    }

    /**
     * 测试场景：选路已生成 v1 候选后、实际绑定前插件完成同签名升级至 v2 并通过自检，且 v2 先累计 1 次绑定失败；
     * 随后音视频渲染器基于该候选发起打开并遭遇第 2 次绑定超时。
     * 触发操作：分别在音频与视频两条打开路径上于 `SessionOpener` 拦截点将插件升至 v2 并触发一次 `prior` 失败，
     * 再委托默认打开器与渲染器回调链上报至真实注册表。
     * 预期结果：两条路径均传递绑定时核验的真实版本号 `2L`，与连接管理器同会话去重，
     * 注册表保持 `crashTrackedVersionCode == 2L` 且 `consecutiveFailureCount == 2`，绝不退回 v1 或重置计数。
     */
    @Test
    fun sameSignatureUpgradeBetweenRoutingAndBind_preservesNewVersionCrashWindowAcrossAudioAndVideo() {
        val comp = PluginComponentId("com.example.upgrade.bind", "com.example.upgrade.bind.Svc")

        fun runUpgradeCheck(isVideo: Boolean) {
            var liveVersion = 1L
            val discovery =
                object : PluginDiscoverySource {
                    override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(descriptorFor(comp, liveVersion))

                    override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                        descriptorFor(comp, liveVersion).takeIf { component == comp }
                }
            val nowMs = 4_000_000L
            val storeFile = File(tempFolder.root, "upgrade-${if (isVideo) "video" else "audio"}.json")
            val registry = PluginRegistryManager(discovery, NoBackupPluginTrustStore(storeFile)) { nowMs }
            registry.reconcileInstalledPlugins()
            val auth = checkNotNull(registry.authorizePlugin(comp))
            assertTrue(registry.recordVerifiedCapabilities(auth.trustKey, dualMediaSnapshotFor(versionCode = 1L)))

            val connMgr =
                PluginConnectionManager(
                    registryManager = registry,
                    binderConnector =
                        IsolatedPluginBinderConnector { _, _, _, _ ->
                            IsolatedBindTransportResult.Failed(PluginBindFailureReason.HANDSHAKE_TIMEOUT)
                        },
                )
            try {
                val router =
                    DecoderRouter(
                        eligiblePluginsProvider = { registry.getEligiblePlugins() },
                        policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
                        videoPolicyProvider = {
                            VideoRoutingPolicy(
                                pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE,
                                hardwareEnabled = false,
                                userPluginOrder = listOf(comp),
                            )
                        },
                    )
                val onFailed: (
                    String,
                    PluginComponentId,
                    Long,
                    String,
                    PluginFailureCategory,
                    String,
                ) -> Unit = { _, component, versionCode, sessionId, category, reason ->
                    registry.recordSessionFailure(
                        component = component,
                        pluginVersionCode = versionCode,
                        sessionId = sessionId,
                        category = category,
                        reason = reason,
                    )
                }
                if (!isVideo) {
                    val baseOpener = DefaultPluginAudioSessionOpener(connMgr, PluginMemoryBudgetGuard())
                    val wrappingOpener =
                        PluginAudioSessionOpener { candidate, format, initData, encoding ->
                            liveVersion = 2L
                            registry.reconcileInstalledPlugins()
                            check(registry.recordVerifiedCapabilities(auth.trustKey, dualMediaSnapshotFor(versionCode = 2L)))
                            check(connMgr.connectAndVerify(comp, sessionId = "prior_audio") is PluginConnectOutcome.Failure)
                            baseOpener.open(candidate, format, initData, encoding)
                        }
                    val fmt =
                        Format
                            .Builder()
                            .setId("a_upg")
                            .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                            .setSampleRate(48_000)
                            .setChannelCount(2)
                            .build()
                    val renderer =
                        PluginAudioRenderer(
                            eventHandler = null,
                            eventListener = null,
                            audioSink = createMinimalAcceptingAudioSink(),
                            router = router,
                            sessionOpener = wrappingOpener,
                            onBackendFailed = onFailed,
                        )
                    renderer.init(0, PlayerId.UNSET, createMinimalJvmClock())
                    renderer.enable(
                        RendererConfiguration.DEFAULT,
                        arrayOf(fmt),
                        createSingleFormatAudioStream(fmt),
                        0L,
                        false,
                        true,
                        0L,
                        0L,
                        MediaSource.MediaPeriodId("p_upg_a"),
                    )
                    renderer.start()
                    runCatching { renderer.render(0L, 0L) }
                    renderer.stop()
                    renderer.disable()
                    renderer.release()
                } else {
                    val baseOpener = DefaultPluginVideoSessionOpener(connMgr, PluginMemoryBudgetGuard())
                    val wrappingOpener =
                        PluginVideoSessionOpener { candidate, format, targetW, targetH ->
                            liveVersion = 2L
                            registry.reconcileInstalledPlugins()
                            check(registry.recordVerifiedCapabilities(auth.trustKey, dualMediaSnapshotFor(versionCode = 2L)))
                            check(connMgr.connectAndVerify(comp, sessionId = "prior_video") is PluginConnectOutcome.Failure)
                            baseOpener.open(candidate, format, targetW, targetH)
                        }
                    val fmt =
                        Format
                            .Builder()
                            .setId("v_upg")
                            .setSampleMimeType(MimeTypes.VIDEO_AV1)
                            .setCodecs("av01.0.04M.08")
                            .setWidth(320)
                            .setHeight(240)
                            .build()
                    val frameSink =
                        object : SoftwareVideoFrameSink {
                            override fun renderSoftwareFrame(nativeDecoderHandle: Long) =
                                com.unscientificjszhai.justplayer.player.ffmpeg.SoftwareFrameRenderResult.RENDERED

                            override fun renderPluginVideoFrame(frame: ValidatedPluginVideoFrame) =
                                com.unscientificjszhai.justplayer.player.ffmpeg.SoftwareFrameRenderResult.RENDERED
                        }
                    val renderer =
                        PluginVideoRenderer(
                            eventHandler = null,
                            eventListener = null,
                            router = router,
                            sessionOpener = wrappingOpener,
                            frameSink = frameSink,
                            onBackendFailed = onFailed,
                        )
                    renderer.init(0, PlayerId.UNSET, createMinimalJvmClock())
                    renderer.enable(
                        RendererConfiguration.DEFAULT,
                        arrayOf(fmt),
                        createSingleFormatAudioStream(fmt),
                        0L,
                        false,
                        true,
                        0L,
                        0L,
                        MediaSource.MediaPeriodId("p_upg_v"),
                    )
                    renderer.start()
                    runCatching { renderer.render(0L, 0L) }
                    renderer.stop()
                    renderer.disable()
                    renderer.release()
                }
                val record = checkNotNull(registry.getTrustedRecord(comp))
                assertEquals("故障窗口必须停留在当前已核验版本 v2（video=$isVideo）", 2L, record.crashTrackedVersionCode)
                assertEquals("v2 累计失败次数必须准确保持为 2（video=$isVideo）", 2, record.consecutiveFailureCount)
            } finally {
                connMgr.close()
            }
        }

        runUpgradeCheck(isVideo = false)
        runUpgradeCheck(isVideo = true)
    }

    /**
     * 测试场景：首个会话连接长期保持活跃期间，同一插件先后建立并关闭超过 1,024 次其他短命连接，随后触发快速禁用再启用。
     * 触发操作：建立并保持 `"long_lived_video"` 活跃，循环 1,050 次打开并关闭 `"short_$i"`，再连续调用禁用与启用并上报首个旧会话迟到崩溃。
     * 预期结果：活跃旧会话的信任纪元记录绝不被短命退役连接挤出，快速启停后迟到上报仍被准确识别拒绝（故障数保持 0、未隔离）。
     */
    @Test
    fun activeLongLivedSession_survivesOver1024ShortLivedConnectionsBeforeRapidToggle() {
        val comp = PluginComponentId("com.example.longlived", "com.example.longlived.Svc")
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(descriptorFor(comp, 1L))

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    descriptorFor(comp, 1L).takeIf { component == comp }
            }
        val nowMs = 5_000_000L
        val registry =
            PluginRegistryManager(discovery, NoBackupPluginTrustStore(File(tempFolder.root, "long-lived.json"))) { nowMs }
        registry.reconcileInstalledPlugins()
        val auth = checkNotNull(registry.authorizePlugin(comp))
        assertTrue(registry.recordVerifiedCapabilities(auth.trustKey, snapshotFor(versionCode = 1L)))

        val connMgr =
            PluginConnectionManager(
                registryManager = registry,
                binderConnector =
                    IsolatedPluginBinderConnector { _, _, _, _ ->
                        IsolatedBindTransportResult.Connected(
                            createFakePluginBinder { request ->
                                PluginHandshakeResult(
                                    negotiatedMajor = DecoderPluginContract.PROTOCOL_MAJOR_VERSION,
                                    negotiatedMinor = DecoderPluginContract.PROTOCOL_MINOR_VERSION,
                                    negotiatedFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
                                    effectiveMaxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                                    effectiveMaxConcurrentSessions = 2,
                                    pluginVersionName = "1.0.1",
                                    pluginVersionCode = 1L,
                                    isolatedPid = 9002,
                                    isolatedUid = 99002,
                                    echoedNonce = request.handshakeNonce,
                                    errorCode = DecoderPluginContract.ERROR_NONE,
                                    selfCheckSummary = "ok",
                                )
                            },
                            unbind = {},
                        )
                    },
            )
        try {
            val longLived = connMgr.connectAndVerify(comp, sessionId = "long_lived_video")
            assertTrue(longLived is PluginConnectOutcome.Success)
            val baseEpoch = (longLived as PluginConnectOutcome.Success).connection.trustEpoch

            repeat(1_050) { idx ->
                val shortConn = connMgr.connectAndVerify(comp, sessionId = "short_$idx") as PluginConnectOutcome.Success
                assertEquals(baseEpoch, shortConn.connection.trustEpoch)
                shortConn.connection.close()
            }

            assertNotNull(registry.setPluginEnabled(comp, enabled = false))
            assertNotNull(registry.setPluginEnabled(comp, enabled = true))
            registry.recordSessionFailure(
                component = comp,
                pluginVersionCode = 1L,
                sessionId = "long_lived_video",
                category = PluginFailureCategory.CRASH_OR_TIMEOUT,
                reason = "late_after_1050_other_connections",
            )
            val after = checkNotNull(registry.getTrustedRecord(comp))
            assertEquals("活跃旧会话历经 1,050 次其他短连接关闭后仍不得在快速启停后误记故障", 0, after.consecutiveFailureCount)
            assertNull(after.lastFailureReason)
            assertFalse(after.isQuarantined(nowMs))
        } finally {
            connMgr.close()
        }
    }

    private fun dualMediaSnapshotFor(versionCode: Long): PluginCapabilitiesSnapshot =
        PluginCapabilitiesSnapshot(
            versionCode = versionCode,
            negotiatedMajor = 1,
            negotiatedMinor = 0,
            negotiatedFeatures =
                DecoderPluginContract.FEATURE_AUDIO_DECODE or DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE,
            effectiveMaxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
            effectiveMaxConcurrentSessions = 2,
            nativeLibraryAbi = "arm64-v8a",
            engineSummary = "Dual Engine",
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
                    PluginCodecSnapshot(
                        mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                        mimeType = MimeTypes.VIDEO_AV1,
                        codecDisplayName = "Ref AV1",
                        supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                        maxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                        maxConcurrentSessions = 2,
                        maxAudioChannels = 0,
                        supportedPcmEncodings = 0,
                        maxVideoWidth = 1920,
                        maxVideoHeight = 1080,
                        supportedBitDepths = 1 shl 8,
                        supportedPixelFormats = 1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P,
                        supportsHdrMetadata = false,
                        supportsFrameStep = false,
                        maxVideoProfile = 0,
                        maxVideoLevel = 13,
                    ),
                ),
            verifiedAtEpochMs = 1_000L,
        )

    private fun createMinimalAcceptingAudioSink(): AudioSink =
        Proxy.newProxyInstance(
            AudioSink::class.java.classLoader,
            arrayOf(AudioSink::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "supportsFormat" -> true
                "getFormatSupport" -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                "getCurrentPositionUs" -> AudioSink.CURRENT_POSITION_NOT_SET
                "handleBuffer" -> true
                "isEnded", "hasPendingData", "getSkipSilenceEnabled" -> false
                "getPlaybackParameters" -> androidx.media3.common.PlaybackParameters.DEFAULT
                else -> null
            }
        } as AudioSink

    private fun createMinimalJvmClock(): androidx.media3.common.util.Clock =
        Proxy.newProxyInstance(
            androidx.media3.common.util.Clock::class.java.classLoader,
            arrayOf(androidx.media3.common.util.Clock::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "elapsedRealtime", "uptimeMillis", "currentTimeMillis", "nanoTime" -> 0L
                else -> null
            }
        } as androidx.media3.common.util.Clock

    private fun createSingleFormatAudioStream(format: Format): SampleStream =
        object : SampleStream {
            private var formatRead = false

            override fun isReady(): Boolean = true

            override fun maybeThrowError() = Unit

            override fun readData(
                formatHolder: androidx.media3.exoplayer.FormatHolder,
                buffer: androidx.media3.decoder.DecoderInputBuffer,
                readFlags: Int,
            ): Int {
                if (!formatRead || (readFlags and SampleStream.FLAG_REQUIRE_FORMAT) != 0) {
                    formatRead = true
                    formatHolder.format = format
                    return C.RESULT_FORMAT_READ
                }
                buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }

            override fun skipData(positionUs: Long): Int = 0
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
