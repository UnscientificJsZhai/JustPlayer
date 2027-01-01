package com.unscientificjszhai.justplayer.player.plugin

import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.SampleStream
import com.unscientificjszhai.justplayer.plugin.protocol.DecodedFormatInfo
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue

/**
 * 进程内假音频槽与假样本流驱动的 [PluginAudioRenderer] 行为单元测试：
 * 覆盖首块 PCM 产出前的一级渲染器内无缝热切与首包重放、部分写入保留槽位租约、
 * 延迟/多块输出、格式变化重配与 EOS 排空。
 */
@OptIn(UnstableApi::class)
@Suppress("LargeClass") // 集中覆盖 PluginAudioRenderer 热切恢复、租约保持、多声道下混、周期循环与编码器延迟边界场景。
class PluginAudioRendererBehaviorTest {
    /**
     * 测试场景：同轨存在插件 A（首帧产出前崩溃）与插件 B（延迟多块输出），且下游 `AudioSink` 首次写入返回假模拟部分消费。
     * 触发操作：驱动 [PluginAudioRenderer.render] 消费两个压缩音频包并排空至 EOS。
     * 预期结果：插件 A 失败后渲染器内无缝切至插件 B 并重放首包（零异常外泄）；`handleBuffer` 返回假期间不归还租约，返回真后精确归还；最终收齐全部 PCM 样本并正常结束。
     */
    @Test
    fun pluginAudioRenderer_performsLevel1SeamlessFailoverAndPreservesLeaseOnPartialSinkWrite() {
        val compA = PluginComponentId("com.example.failfirst", "com.example.failfirst.Svc")
        val compB = PluginComponentId("com.example.healthy", "com.example.healthy.Svc")
        val recA = makeAudioRecord(compA, priority = 1)
        val recB = makeAudioRecord(compB, priority = 2)

        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(recA, recB) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(compA, compB)) },
            )
        val failedReports = mutableListOf<Pair<PluginComponentId, PluginFailureCategory>>()
        val fakeSink = FakePartialWriteAudioSink(rejectFirstHandleBuffer = true)

        val handleA = FakeAudioSessionHandle(compA, failOnFirstPacket = true)
        val handleB = FakeAudioSessionHandle(compB, failOnFirstPacket = false)
        val opener =
            PluginAudioSessionOpener { candidate, _, _, _ ->
                if (candidate.record.trustKey.component == compA) {
                    PluginAudioOpenResult.Opened(handleA)
                } else {
                    PluginAudioOpenResult.Opened(handleB)
                }
            }

        val renderer =
            PluginAudioRenderer(
                eventHandler = null,
                eventListener = null,
                audioSink = fakeSink,
                router = router,
                sessionOpener = opener,
                onBackendFailed = { _, comp, _, _, cat, _ -> failedReports += comp to cat },
            )
        renderer.init(0, PlayerId.UNSET, FakeJvmClock())

        val flacFmt =
            Format
                .Builder()
                .setId("a_main")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .build()
        val pkt0 = byteArrayOf(10, 20, 30, 40)
        val pkt1 = byteArrayOf(50, 60, 70, 80)
        val stream = FakeAudioSampleStream(flacFmt, listOf(pkt0 to 1_000L, pkt1 to 21_000L))
        val periodId = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("period_0")
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(flacFmt), stream, 0L, false, true, 0L, 0L, periodId)
        renderer.setCurrentStreamFinal()
        renderer.start()

        // 多次驱动 render 直到 EOS：首包在 handleA 失败触发一级热切到 handleB 并重放 pkt0
        repeat(16) {
            if (!renderer.isEnded) renderer.render(0L, 0L)
        }

        assertEquals("插件 A 首帧前失败必须上报一次", listOf(compA to PluginFailureCategory.CRASH_OR_TIMEOUT), failedReports)
        assertTrue("插件 A 会话必须已关闭", handleA.closed)
        assertEquals("插件 B 必须收到重放的 pkt0 与后续 pkt1 共 2 包", 2, handleB.submittedPayloads.size)
        assertArrayEquals(pkt0, handleB.submittedPayloads[0])
        assertArrayEquals(pkt1, handleB.submittedPayloads[1])
        assertTrue("handleBuffer 首次返回假后租约须在最终写完后全量归还", handleB.releasedLeases.size == handleB.emittedCount)
        assertEquals("两包各拆两块共 4 块全部送入 AudioSink", 4, fakeSink.acceptedChunks.size)
        assertTrue("最终应排空并标记 AudioSink EOS", renderer.isEnded)

        renderer.stop()
        renderer.disable()
        renderer.release()
        assertTrue("禁用释放后插件 B 会话必须关闭", handleB.closed)
    }

    /**
     * 测试场景：模拟单曲循环（`REPEAT_MODE_ONE`）跨周期无缝切换：第一周期读取至 EOS 后触发 `replaceStream` 进入第二周期同格式流。
     * 触发操作：第一周期排空期间调用 [PluginAudioRenderer.replaceStream]，随后持续驱动 [PluginAudioRenderer.render] 消费第二周期音频包并排空。
     * 预期结果：渲染器不重建插件会话（`openCount == 1`），通过会话 Flush 复用同一插件实例无缝播放两周期全部 PCM 块，且不抛出 `AudioSink` 状态异常。
     */
    @Test
    fun pluginAudioRenderer_reusesActiveSessionAcrossGaplessStreamChangeWithoutAudioSinkMismatch() {
        val comp = PluginComponentId("com.example.loop", "com.example.loop.Svc")
        val rec = makeAudioRecord(comp, priority = 1)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
            )
        val fakeSink = FakePartialWriteAudioSink(rejectFirstHandleBuffer = true)
        val handle = FakeAudioSessionHandle(comp, failOnFirstPacket = false)
        var openCount = 0
        val opener =
            PluginAudioSessionOpener { _, _, _, _ ->
                openCount++
                PluginAudioOpenResult.Opened(handle)
            }

        val renderer =
            PluginAudioRenderer(
                eventHandler = null,
                eventListener = null,
                audioSink = fakeSink,
                router = router,
                sessionOpener = opener,
            )
        renderer.init(0, PlayerId.UNSET, FakeJvmClock())

        val flacFmt =
            Format
                .Builder()
                .setId("a_loop")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .build()
        val stream1 = FakeAudioSampleStream(flacFmt, listOf(byteArrayOf(1, 2, 3, 4) to 1_000L))
        val stream2 = FakeAudioSampleStream(flacFmt, listOf(byteArrayOf(5, 6, 7, 8) to 16_001_000L))
        val period0 = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("period_0")
        val period1 = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("period_1")
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(flacFmt), stream1, 0L, false, true, 0L, 0L, period0)
        renderer.start()

        // 跑完第一周期的输入与输出直到第一周期样本流到达末尾（hasReadStreamToEnd == true）
        repeat(8) {
            renderer.render(0L, 0L)
        }
        assertTrue("第一周期样本流应已读至末尾", renderer.hasReadStreamToEnd())
        assertEquals("第一周期应输出 2 块 PCM", 2, fakeSink.acceptedChunks.size)

        // 模拟单曲循环切换到第二周期同格式流
        renderer.replaceStream(arrayOf(flacFmt), stream2, 16_000_000L, 16_000_000L, period1)
        renderer.setCurrentStreamFinal()
        repeat(12) {
            if (!renderer.isEnded) renderer.render(16_000_000L, 0L)
        }

        assertEquals("无缝单曲循环必须复用同一插件会话不重复打开", 1, openCount)
        assertEquals("两周期合计 2 包 × 2 块共 4 块 PCM 全部送入 AudioSink", 4, fakeSink.acceptedChunks.size)
        assertTrue("第二周期结束后应标记为结束", renderer.isEnded)

        renderer.stop()
        renderer.disable()
        renderer.release()
    }

    /**
     * 测试场景：在扩展优先模式下用户显式指定该格式首选 `System`（或会话覆盖为 `System`）。
     * 触发操作：分别在系统支持、系统不支持与系统已记录本会话失败三种状态下调用 [PluginAudioRenderer.supportsFormat]。
     * 预期结果：系统健康可用时插件渲染器主动让位返回 `FORMAT_UNSUPPORTED_SUBTYPE`（不截胡排在后面的系统渲染器）；当系统不支持或失败后立即恢复返回 `FORMAT_HANDLED`。
     */
    @Test
    fun pluginAudioRenderer_yieldsWhenRouterPrefersSystemOrFfmpegBackend() {
        val comp = PluginComponentId("com.example.yield", "com.example.yield.Svc")
        val rec = makeAudioRecord(comp, priority = 1)
        val failedBackends = mutableSetOf<FailedBackendKey>()
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = {
                    AudioRoutingPolicy(
                        formatPreferredBackend = mapOf(MimeTypes.AUDIO_FLAC to DecoderBackendId.System),
                    )
                },
                failedBackendsProvider = { failedBackends },
            )
        val fakeSink = FakePartialWriteAudioSink(rejectFirstHandleBuffer = false)
        val opener =
            PluginAudioSessionOpener { _, _, _, _ -> PluginAudioOpenResult.Failed(PluginFailureCategory.UNSUPPORTED_FORMAT, "unused") }
        val flacFmt =
            Format
                .Builder()
                .setId("a_yield")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .build()

        var systemSupported = true
        val renderer =
            PluginAudioRenderer(
                eventHandler = null,
                eventListener = null,
                audioSink = fakeSink,
                router = router,
                sessionOpener = opener,
                systemSupportsAudioFormat = { systemSupported },
                ffmpegSupportsAudioFormat = { false },
            )

        assertEquals(
            "用户指定 System 首选且系统可解时，插件渲染器必须让位不截胡",
            C.FORMAT_UNSUPPORTED_SUBTYPE,
            androidx.media3.exoplayer.RendererCapabilities.getFormatSupport(renderer.supportsFormat(flacFmt)),
        )

        systemSupported = false
        assertEquals(
            "系统实际无法处理该格式（如 Profile/声道超限）时，插件渲染器不得错误让位",
            C.FORMAT_HANDLED,
            androidx.media3.exoplayer.RendererCapabilities.getFormatSupport(renderer.supportsFormat(flacFmt)),
        )

        systemSupported = true
        failedBackends += FailedBackendKey("a_yield", DecoderBackendId.System)
        assertEquals(
            "系统后端在本会话失败后，插件渲染器应接管返回 FORMAT_HANDLED",
            C.FORMAT_HANDLED,
            androidx.media3.exoplayer.RendererCapabilities.getFormatSupport(renderer.supportsFormat(flacFmt)),
        )
    }

    /**
     * 测试场景：多声道插件音频因设备不支持 5.1 直出触发共享 `HostStereoDownmixAudioProcessor` 的强制下混开关。
     * 触发操作：先输出 6 声道触发强制下混，随后切换到 2 声道以及执行 `disable()`/`reset()`。
     * 预期结果：6 声道时强制下混激活；切换至 2 声道或禁用/重置渲染器时强制下混立即复位为关闭，避免污染后续系统渲染器。
     */
    @Test
    fun pluginAudioRenderer_resetsSharedHostDownmixForceFlagOnStereoFormatDisableAndReset() {
        val comp = PluginComponentId("com.example.downmix", "com.example.downmix.Svc")
        val rec = makeAudioRecord(comp, priority = 1)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
            )
        val sharedDownmix =
            com.unscientificjszhai.justplayer.player.engine.HostStereoDownmixAudioProcessor(
                stereoDownmixEnabled = false,
            )
        val stereoOnlySink =
            object : FakePartialWriteAudioSink(rejectFirstHandleBuffer = false) {
                override fun getFormatSupport(format: Format): Int =
                    if (format.channelCount > 2) AudioSink.SINK_FORMAT_UNSUPPORTED else AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            }
        val handle = FakeAudioSessionHandle(comp, failOnFirstPacket = false)
        val renderer =
            PluginAudioRenderer(
                eventHandler = null,
                eventListener = null,
                audioSink = stereoOnlySink,
                router = router,
                sessionOpener = PluginAudioSessionOpener { _, _, _, _ -> PluginAudioOpenResult.Opened(handle) },
                hostDownmixProcessor = sharedDownmix,
            )
        renderer.init(0, PlayerId.UNSET, FakeJvmClock())

        val fmt51 =
            Format
                .Builder()
                .setId("a_51")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(48_000)
                .setChannelCount(6)
                .build()
        val stream = FakeAudioSampleStream(fmt51, listOf(byteArrayOf(1, 2, 3, 4) to 0L))
        val period0 = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("p0")
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(fmt51), stream, 0L, false, true, 0L, 0L, period0)
        renderer.start()
        // 注入 6 声道 FormatChanged 触发强制下混
        handle.enqueueFormatChanged(sampleRateHz = 48_000, channelCount = 6)
        renderer.render(0L, 0L)
        sharedDownmix.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        assertTrue("设备不支持 6 声道直出时应开启共享处理器强制下混", sharedDownmix.isDownmixingActive)

        // 切回 2 声道格式 -> 强制下混标志应复位（再次以 6 声道 configure 时不再强制下混）
        handle.enqueueFormatChanged(sampleRateHz = 48_000, channelCount = 2)
        renderer.render(0L, 0L)
        sharedDownmix.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        assertEquals("切回 2 声道后必须复位强制下混开关", false, sharedDownmix.isDownmixingActive)

        // 再次置位后调用 disable() -> 必须复位
        handle.enqueueFormatChanged(sampleRateHz = 48_000, channelCount = 6)
        renderer.render(0L, 0L)
        renderer.stop()
        renderer.disable()
        sharedDownmix.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 6, C.ENCODING_PCM_16BIT))
        assertEquals("disable() 必须复位共享处理器的强制下混状态", false, sharedDownmix.isDownmixingActive)

        renderer.reset()
        renderer.release()
    }

    /**
     * 测试场景：远端插件通过 Binder 返回携带路径与凭据敏感文本的错误消息。
     * 触发操作：向活跃 [PluginAudioRenderer] 注入含敏感自由文本的 [PluginSessionEvent.Error] 并执行 `render()`。
     * 预期结果：回调 `onBackendFailed` 的失败原因与抛出的异常消息均仅含宿主受控错误码，绝不透传插件原始错误文本。
     */
    @Test
    fun pluginAudioRenderer_redactsRemotePluginErrorMessageFromFailureAndException() {
        val comp = PluginComponentId("com.example.leaky", "com.example.leaky.Svc")
        val rec = makeAudioRecord(comp, priority = 1)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
            )
        val recordedReasons = mutableListOf<String>()
        val handle = FakeAudioSessionHandle(comp, failOnFirstPacket = false)
        val renderer =
            PluginAudioRenderer(
                eventHandler = null,
                eventListener = null,
                audioSink = FakePartialWriteAudioSink(rejectFirstHandleBuffer = false),
                router = router,
                sessionOpener = PluginAudioSessionOpener { _, _, _, _ -> PluginAudioOpenResult.Opened(handle) },
                onBackendFailed = { _, _, _, _, _, reason -> recordedReasons += reason },
            )
        renderer.init(0, PlayerId.UNSET, FakeJvmClock())

        val fmt =
            Format
                .Builder()
                .setId("a_err")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .build()
        val stream = FakeAudioSampleStream(fmt, listOf(byteArrayOf(1, 2, 3, 4) to 0L))
        val period0 = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("p0")
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(fmt), stream, 0L, false, true, 0L, 0L, period0)
        renderer.start()
        val secretPayload = "smb://admin:topsecret@192.168.1.9/private/film.mkv"
        handle.enqueueRemoteError(DecoderPluginContract.ERROR_DECODER_INTERNAL, secretPayload)

        val thrown =
            runCatching { renderer.render(0L, 0L) }.exceptionOrNull()
        assertTrue("同轨无备用插件时应抛出异常交由引擎二层恢复", thrown != null)
        val expectedCode = "plugin_error_${DecoderPluginContract.ERROR_DECODER_INTERNAL}"
        assertEquals(listOf(expectedCode), recordedReasons)
        val combinedMessages =
            generateSequence(thrown) { it.cause }
                .mapNotNull { it.message }
                .joinToString("\n")
        assertTrue("异常链绝不得透传插件原始文本：$combinedMessages", !combinedMessages.contains("topsecret") && !combinedMessages.contains("smb://"))
        if (thrown is androidx.media3.exoplayer.ExoPlaybackException) {
            assertTrue(combinedMessages.contains(expectedCode))
        }

        renderer.stop()
        renderer.disable()
        renderer.reset()
        renderer.release()
    }

    /**
     * 测试场景：播放中宿主主动禁用或更新插件触发连接关闭（`ERROR_UNAUTHORIZED_CALLER`），且播放线程抢在主线程释放前消费该事件。
     * 触发操作：连续 3 次向 [PluginAudioRenderer] 注入 `ERROR_UNAUTHORIZED_CALLER` 并将其分类结果上报真实 [PluginRegistryManager.recordSessionFailure]。
     * 预期结果：每次均归类为 [PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL]；注册表 `consecutiveFailureCount` 恒为 0、`lastFailureReason` 不受污染且不触发故障隔离。
     */
    @Test
    fun pluginAudioRenderer_hostInitiatedInvalidationErrorClassifiesAsBenignWithoutIncrementingCrashCount() {
        val comp = PluginComponentId("com.example.benign", "com.example.benign.Svc")
        val desc =
            DiscoveredPluginDescriptor(
                component = comp,
                displayName = "Benign Plugin",
                versionName = "1.0.0",
                versionCode = 1L,
                signingCertSha256s = setOf("a".repeat(64)),
                minProtocolMajor = 1,
                maxProtocolMajor = 1,
                protocolMinor = 0,
                complianceIssues = emptySet(),
                sourceApkPath = "",
            )
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(desc)

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    desc.takeIf { it.component == component }
            }
        val trustFile = java.io.File.createTempFile("benign-trust-", ".json")
        try {
            val registry = PluginRegistryManager(discovery, NoBackupPluginTrustStore(trustFile))
            registry.reconcileInstalledPlugins()
            registry.authorizePlugin(comp)
            val rec = makeAudioRecord(comp, priority = 1)
            val categories = mutableListOf<PluginFailureCategory>()

            repeat(3) { attempt ->
                val router =
                    DecoderRouter(
                        eligiblePluginsProvider = { listOf(rec) },
                        policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
                    )
                val handle = FakeAudioSessionHandle(comp, failOnFirstPacket = false)
                val renderer =
                    PluginAudioRenderer(
                        eventHandler = null,
                        eventListener = null,
                        audioSink = FakePartialWriteAudioSink(rejectFirstHandleBuffer = false),
                        router = router,
                        sessionOpener = PluginAudioSessionOpener { _, _, _, _ -> PluginAudioOpenResult.Opened(handle) },
                        onBackendFailed = { _, component, versionCode, sessionId, category, reason ->
                            categories += category
                            registry.recordSessionFailure(
                                component = component,
                                pluginVersionCode = versionCode,
                                sessionId = "${sessionId}_$attempt",
                                category = category,
                                reason = reason,
                            )
                        },
                    )
                renderer.init(0, PlayerId.UNSET, FakeJvmClock())
                val fmt =
                    Format
                        .Builder()
                        .setId("a_benign_$attempt")
                        .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                        .setSampleRate(48_000)
                        .setChannelCount(2)
                        .build()
                val stream = FakeAudioSampleStream(fmt, listOf(byteArrayOf(1, 2, 3, 4) to 0L))
                val period0 = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("p_$attempt")
                renderer.enable(RendererConfiguration.DEFAULT, arrayOf(fmt), stream, 0L, false, true, 0L, 0L, period0)
                renderer.start()
                handle.enqueueRemoteError(DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER, "plugin_connection_closed")
                runCatching { renderer.render(0L, 0L) }
                renderer.stop()
                renderer.disable()
                renderer.reset()
                renderer.release()
            }

            assertEquals(
                List(3) { PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL },
                categories,
            )
            val stored = checkNotNull(registry.getTrustedRecord(comp))
            assertEquals(0, stored.consecutiveFailureCount)
            assertEquals(null, stored.lastFailureReason)
            assertEquals(0L, stored.quarantinedUntilEpochMs)
        } finally {
            trustFile.delete()
        }
    }

    /**
     * 测试场景：音频插件渲染器在两种并发时机遭遇主动禁用：
     * 1）`AudioSink` 部分写入使渲染器持有 `pendingOutput` 期间会话被并发终止；
     * 2）刚取出合法 `OutputAvailable` 后底层共享池已被并发关闭导致 `copyOutputBytes` 返回空；
     * 3）对照活跃未关闭会话中 `copyOutputBytes` 返回空（真实共享区越界）。
     * 触发操作：分别驱动带真实 [PluginSessionStateMachine] 的假音频句柄执行渲染与终止清理。
     * 预期结果：两种并发禁用场景均保持 `invalidDescriptorsRejected == 0` 且绝不上报 `INVALID_SHARED_DESCRIPTOR`；
     * 活跃未关闭会话中真实拷贝越界仍严格上报 `INVALID_SHARED_DESCRIPTOR`。
     */
    @Test
    fun pluginAudioRenderer_disablingWhileHoldingPendingOutputOrClosingPoolDoesNotReportInvalidDescriptor() {
        val comp = PluginComponentId("com.example.disable.audio", "com.example.disable.audio.Svc")
        val rec = makeAudioRecord(comp, priority = 1)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
            )
        val flacFmt =
            Format
                .Builder()
                .setId("a_dis")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .build()
        val period = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("p_dis")

        // 场景 1：AudioSink 拒写使渲染器持有 pendingOutput，随后并发终止真实状态机再释放渲染器
        val sm1 = createRunningAudioStateMachine("tok_a_hold")
        val queue1 = LinkedBlockingQueue<PluginSessionEvent>()
        val handle1 = StateMachineBackedAudioHandle(comp, sm1, queue1, copyReturnsNull = false)
        val failed1 = mutableListOf<PluginFailureCategory>()
        val renderer1 =
            createAudioRendererForDisableTest(router, handle1, rejectFirstHandleBuffer = true, failed = failed1)
        renderer1.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(flacFmt),
            FakeAudioSampleStream(flacFmt, listOf(byteArrayOf(1, 2, 3, 4) to 0L)),
            0L,
            false,
            true,
            0L,
            0L,
            period,
        )
        renderer1.start()
        handle1.emitValidOutput(slotIndex = 0, leaseSeq = 1L, ptsUs = 0L)
        renderer1.render(0L, 0L)
        sm1.terminateOnce("plugin_connection_closed")
        renderer1.stop()
        renderer1.disable()
        renderer1.release()
        assertEquals("持帧禁用后归还历史合法租约不得累加非法描述符", 0L, sm1.invalidDescriptorsRejected)
        assertTrue("不得误报 INVALID_SHARED_DESCRIPTOR", PluginFailureCategory.INVALID_SHARED_DESCRIPTOR !in failed1)

        // 场景 2：刚取出合法 OutputAvailable，并发禁用关闭共享池导致 copyOutputBytes 返回空且 isSessionClosed == true
        val sm2 = createRunningAudioStateMachine("tok_a_copy")
        val queue2 = LinkedBlockingQueue<PluginSessionEvent>()
        val handle2 = StateMachineBackedAudioHandle(comp, sm2, queue2, copyReturnsNull = true)
        val failed2 = mutableListOf<PluginFailureCategory>()
        val renderer2 =
            createAudioRendererForDisableTest(router, handle2, rejectFirstHandleBuffer = false, failed = failed2)
        renderer2.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(flacFmt),
            FakeAudioSampleStream(flacFmt, listOf(byteArrayOf(1, 2, 3, 4) to 0L)),
            0L,
            false,
            true,
            0L,
            0L,
            period,
        )
        renderer2.start()
        handle2.emitValidOutput(slotIndex = 0, leaseSeq = 1L, ptsUs = 0L)
        sm2.terminateOnce("plugin_connection_closed")
        queue2.offer(PluginSessionEvent.Error(1L, DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER, "plugin_connection_closed"))
        runCatching { renderer2.render(0L, 0L) }
        assertEquals(0L, sm2.invalidDescriptorsRejected)
        assertEquals(listOf(PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL), failed2)
        renderer2.stop()
        renderer2.disable()
        renderer2.release()

        // 场景 3（安全红线对照）：活跃未关闭会话中 copyOutputBytes 返回空必须继续严格上报 INVALID_SHARED_DESCRIPTOR
        val sm3 = createRunningAudioStateMachine("tok_a_oob")
        val queue3 = LinkedBlockingQueue<PluginSessionEvent>()
        val handle3 = StateMachineBackedAudioHandle(comp, sm3, queue3, copyReturnsNull = true)
        val failed3 = mutableListOf<PluginFailureCategory>()
        val renderer3 =
            createAudioRendererForDisableTest(router, handle3, rejectFirstHandleBuffer = false, failed = failed3)
        renderer3.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(flacFmt),
            FakeAudioSampleStream(flacFmt, listOf(byteArrayOf(1, 2, 3, 4) to 0L)),
            0L,
            false,
            true,
            0L,
            0L,
            period,
        )
        renderer3.start()
        handle3.emitValidOutput(slotIndex = 0, leaseSeq = 1L, ptsUs = 0L)
        runCatching { renderer3.render(0L, 0L) }
        assertEquals(listOf(PluginFailureCategory.INVALID_SHARED_DESCRIPTOR), failed3)
        renderer3.stop()
        renderer3.disable()
        renderer3.release()
    }

    /**
     * 测试场景：音频会话在合法输出拷贝或下一包输入提交瞬间遭遇宿主并发禁用，且此时状态机已进入关闭态并废弃池，
     * 但 `PluginSessionEvent.Error` 尚未进入事件队列（对照远端隔离进程意外死亡）。
     * 触发操作：分别在 `copyOutputBytes` 与 `submitPacket` 交错点调用 `sm.terminateOnce("plugin_connection_closed")`
     * 且不提前向队列入队 `Error`，再推进 `render`；并对照注入 `sm.terminateOnce("remote_isolated_process_died")`。
     * 预期结果：宿主并发禁用在拷贝和输入提交两条路径下均归类为 [PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL]
     * 且非法描述符计数保持为 0；远端真实死亡对照仍归类为 [PluginFailureCategory.CRASH_OR_TIMEOUT]。
     */
    @Test
    fun pluginAudioRenderer_concurrentHostDisableBeforeErrorEnqueuedClassifiesCopyAndSubmitAsBenign() {
        val comp = PluginComponentId("com.example.audio.race", "com.example.audio.race.Svc")
        val rec = makeAudioRecord(comp, priority = 1)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
            )
        val flacFmt =
            Format
                .Builder()
                .setId("a_race")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .build()
        val period = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("p_race")

        // 子场景 A：取出合法 OutputAvailable 后，在 copyOutputBytes 期间并发关闭，但 Error 尚未入队
        val smCopy = createRunningAudioStateMachine("tok_a_copy_race")
        val queueCopy = LinkedBlockingQueue<PluginSessionEvent>()
        val handleCopy =
            StateMachineBackedAudioHandle(
                component = comp,
                sm = smCopy,
                queue = queueCopy,
                copyReturnsNull = false,
                onBeforeCopy = { smCopy.terminateOnce("plugin_connection_closed") },
            )
        val failedCopy = mutableListOf<PluginFailureCategory>()
        val rendererCopy =
            createAudioRendererForDisableTest(router, handleCopy, rejectFirstHandleBuffer = false, failed = failedCopy)
        rendererCopy.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(flacFmt),
            FakeAudioSampleStream(flacFmt, listOf(byteArrayOf(1, 2, 3, 4) to 0L)),
            0L,
            false,
            true,
            0L,
            0L,
            period,
        )
        rendererCopy.start()
        handleCopy.emitValidOutput(slotIndex = 0, leaseSeq = 1L, ptsUs = 0L)
        runCatching { rendererCopy.render(0L, 0L) }
        assertEquals("并发禁用关闭期间不得误增非法描述符计数", 0L, smCopy.invalidDescriptorsRejected)
        assertEquals(
            "终止事件尚未入队前 copyOutputBytes 遇宿主禁用必须归类为 BENIGN_STOP_OR_UNINSTALL",
            listOf(PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL),
            failedCopy,
        )
        rendererCopy.stop()
        rendererCopy.disable()
        rendererCopy.release()

        // 子场景 B1：音频输入提交撞上并发宿主禁用（submitPacket 返回 INVALID_STATE 且队列无 Error）
        val smSubmitBenign = createRunningAudioStateMachine("tok_a_submit_benign")
        val queueSubmitBenign = LinkedBlockingQueue<PluginSessionEvent>()
        var benignSubmitCount = 0
        val handleSubmitBenign =
            StateMachineBackedAudioHandle(
                component = comp,
                sm = smSubmitBenign,
                queue = queueSubmitBenign,
                copyReturnsNull = false,
                onBeforeSubmit = {
                    if (++benignSubmitCount == 2) {
                        smSubmitBenign.terminateOnce("plugin_connection_closed")
                    }
                },
            )
        val failedSubmitBenign = mutableListOf<PluginFailureCategory>()
        val rendererSubmitBenign =
            createAudioRendererForDisableTest(
                router,
                handleSubmitBenign,
                rejectFirstHandleBuffer = false,
                failed = failedSubmitBenign,
            )
        rendererSubmitBenign.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(flacFmt),
            FakeAudioSampleStream(flacFmt, listOf(byteArrayOf(1, 2) to 0L, byteArrayOf(3, 4) to 20_000L)),
            0L,
            false,
            true,
            0L,
            0L,
            period,
        )
        rendererSubmitBenign.start()
        handleSubmitBenign.emitValidOutput(slotIndex = 0, leaseSeq = 1L, ptsUs = 0L)
        runCatching { rendererSubmitBenign.render(0L, 0L) }
        assertEquals(
            "音频输入提交撞上宿主主动禁用必须归类为 BENIGN_STOP_OR_UNINSTALL",
            listOf(PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL),
            failedSubmitBenign,
        )
        rendererSubmitBenign.stop()
        rendererSubmitBenign.disable()
        rendererSubmitBenign.release()

        // 子场景 B2（远端真实死亡对照）：输入提交撞上远端进程死亡必须继续归类为 CRASH_OR_TIMEOUT
        val smSubmitCrash = createRunningAudioStateMachine("tok_a_submit_crash")
        val queueSubmitCrash = LinkedBlockingQueue<PluginSessionEvent>()
        var crashSubmitCount = 0
        val handleSubmitCrash =
            StateMachineBackedAudioHandle(
                component = comp,
                sm = smSubmitCrash,
                queue = queueSubmitCrash,
                copyReturnsNull = false,
                onBeforeSubmit = {
                    if (++crashSubmitCount == 2) {
                        smSubmitCrash.terminateOnce("remote_isolated_process_died")
                    }
                },
            )
        val failedSubmitCrash = mutableListOf<PluginFailureCategory>()
        val rendererSubmitCrash =
            createAudioRendererForDisableTest(
                router,
                handleSubmitCrash,
                rejectFirstHandleBuffer = false,
                failed = failedSubmitCrash,
            )
        rendererSubmitCrash.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(flacFmt),
            FakeAudioSampleStream(flacFmt, listOf(byteArrayOf(1, 2) to 0L, byteArrayOf(3, 4) to 20_000L)),
            0L,
            false,
            true,
            0L,
            0L,
            period,
        )
        rendererSubmitCrash.start()
        handleSubmitCrash.emitValidOutput(slotIndex = 0, leaseSeq = 1L, ptsUs = 0L)
        runCatching { rendererSubmitCrash.render(0L, 0L) }
        assertEquals(
            "音频输入提交撞上远端真实死亡必须保持归类为 CRASH_OR_TIMEOUT",
            listOf(PluginFailureCategory.CRASH_OR_TIMEOUT),
            failedSubmitCrash,
        )
        rendererSubmitCrash.stop()
        rendererSubmitCrash.disable()
        rendererSubmitCrash.release()
    }

    /**
     * 测试场景：音频会话已拒绝过远端越界输出描述符（`invalidDescriptorsRejected == 1`），随后在消费前一条合法输出时遭遇宿主并发禁用。
     * 触发操作：先向队列放入合法 `OutputAvailable`，再向状态机注入越界 `OutputBufferDescriptor` 触发拒绝计数，
     * 并在 `copyOutputBytes` 钩子内执行 `sm.terminateOnce("plugin_connection_closed")`，随后推进 `render`。
     * 预期结果：已记录的非法描述符不得被后续关闭分类降级为 `BENIGN_STOP_OR_UNINSTALL`，必须上报
     * [PluginFailureCategory.INVALID_SHARED_DESCRIPTOR] 立即隔离。
     */
    @Test
    fun pluginAudioRenderer_rejectedInvalidDescriptorIsNotMaskedByConcurrentHostDisable() {
        val comp = PluginComponentId("com.example.audio.badclose", "com.example.audio.badclose.Svc")
        val rec = makeAudioRecord(comp, priority = 1)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
            )
        val flacFmt =
            Format
                .Builder()
                .setId("a_bad_close")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .build()
        val sm = createRunningAudioStateMachine("tok_a_bad_close")
        val queue = LinkedBlockingQueue<PluginSessionEvent>()
        val handle =
            StateMachineBackedAudioHandle(
                component = comp,
                sm = sm,
                queue = queue,
                copyReturnsNull = false,
                onBeforeCopy = { sm.terminateOnce("plugin_connection_closed") },
            )
        val failed = mutableListOf<PluginFailureCategory>()
        val renderer = createAudioRendererForDisableTest(router, handle, rejectFirstHandleBuffer = false, failed = failed)
        renderer.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(flacFmt),
            FakeAudioSampleStream(flacFmt, listOf(byteArrayOf(1, 2, 3, 4) to 0L)),
            0L,
            false,
            true,
            0L,
            0L,
            androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("p_bad_close"),
        )
        renderer.start()
        handle.emitValidOutput(slotIndex = 0, leaseSeq = 1L, ptsUs = 0L)
        // 远端回传越界长度输出描述符，状态机拒绝并累加 invalidDescriptorsRejected
        val oobDesc =
            OutputBufferDescriptor(
                poolId = 2,
                slotIndex = 1,
                offsetBytes = 1024,
                lengthBytes = 4096,
                ptsUs = 20_000L,
                flags = 0,
                generation = sm.activeGeneration,
                leaseSeq = 2L,
                sampleRateHz = 48_000,
                channelCount = 2,
                pcmEncoding = DecoderPluginContract.PCM_ENCODING_S16LE,
            )
        assertEquals(null, sm.handleOutputReady(sm.outputTracker.sessionToken, oobDesc))
        assertEquals(1L, sm.invalidDescriptorsRejected)

        runCatching { renderer.render(0L, 0L) }
        renderer.stop()
        renderer.disable()
        renderer.release()

        assertEquals(1L, sm.invalidDescriptorsRejected)
        assertEquals(
            "音频会话已拒绝非法描述符不得被后续并发禁用掩盖",
            listOf(PluginFailureCategory.INVALID_SHARED_DESCRIPTOR),
            failed,
        )
    }

    /**
     * 测试场景：带非零 `Format.encoderDelay`（512 帧）的音频轨依次经历 0 点起播、播放中途 `FormatChanged` 重配、
     * 中途 `resetPosition(5_000_000L)`（含 preroll 包与目标位置包）、`resetPosition(0L)` 回到流起点，
     * 以及单曲循环 `replaceStream` 无缝切入第二周期流起点。
     * 触发操作：驱动 [PluginAudioRenderer] 在各阶段执行 `render`、`resetPosition` 与 `replaceStream`。
     * 预期结果：仅在 0 点起播、`resetPosition(0L)` 与第二周期流起点精确裁剪 512 帧；播放中途 `FormatChanged` 与中途 Seek 后
     * 均不误裁目标位置的有效 PCM 样本，且中途 Seek 后输出 PTS 精确对齐目标块 PTS（`5_000_000L`）。
     */
    @Test
    fun pluginAudioRenderer_appliesEncoderDelayOnlyAtStreamStartAndPreservesSamplesAfterMidStreamSeek() {
        val comp = PluginComponentId("com.example.delay", "com.example.delay.Svc")
        val rec = makeAudioRecord(comp, priority = 1)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
            )
        val sampleRate = 48_000
        val channels = 2
        val encoderDelayFrames = 512
        val framesPerPacket = 1024
        val trimmedFrames = framesPerPacket - encoderDelayFrames
        val midChunkPtsUs = 21_333L
        val prerollPtsUs = 4_980_000L
        val seekTargetPtsUs = 5_000_000L
        val secondPeriodOffsetUs = 16_000_000L
        val midBaseFrame = 2000
        val prerollBaseFrame = 4000
        val seekTargetBaseFrame = 5000
        val secondPeriodBaseFrame = 100
        val renderSteps = 8

        val fakeSink = FakePartialWriteAudioSink(rejectFirstHandleBuffer = false)
        val handle = SequentialFrameAudioSessionHandle(comp, sampleRate, channels, framesPerPacket)
        val renderer =
            PluginAudioRenderer(
                eventHandler = null,
                eventListener = null,
                audioSink = fakeSink,
                router = router,
                sessionOpener = PluginAudioSessionOpener { _, _, _, _ -> PluginAudioOpenResult.Opened(handle) },
            )
        renderer.init(0, PlayerId.UNSET, FakeJvmClock())

        val flacFmt =
            Format
                .Builder()
                .setId("a_delay")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(sampleRate)
                .setChannelCount(channels)
                .setEncoderDelay(encoderDelayFrames)
                .build()
        val stream1 =
            SeekableFakeAudioSampleStream(
                format = flacFmt,
                initialPackets = listOf(encodeBaseFramePacket(0) to 0L),
                emitEndOfStreamWhenEmpty = false,
            )
        val period0 = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("period_delay_0")
        val period1 = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("period_delay_1")

        // 1) 从 0 点起播：必须裁掉前 512 帧，仅输出 512..1023
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(flacFmt), stream1, 0L, false, true, 0L, 0L, period0)
        renderer.start()
        repeat(renderSteps) { renderer.render(0L, 0L) }
        assertEquals("0 点起播应产出 1 块裁剪后的 PCM", 1, fakeSink.acceptedChunks.size)
        val startFrames = decodeLeftChannelFrames(fakeSink.acceptedChunks[0])
        assertEquals(trimmedFrames, startFrames.size)
        assertEquals(encoderDelayFrames.toShort(), startFrames.first())
        assertEquals((framesPerPacket - 1).toShort(), startFrames.last())
        assertEquals(0L, fakeSink.acceptedPresentationTimesUs[0])

        // 2) 播放中途收到 FormatChanged 重配：不得重新裁剪 512 帧
        handle.enqueueFormatChanged(sampleRate, channels)
        stream1.replacePackets(listOf(encodeBaseFramePacket(midBaseFrame) to midChunkPtsUs), emitEndOfStream = false)
        repeat(renderSteps) { renderer.render(midChunkPtsUs, 0L) }
        assertEquals(2, fakeSink.acceptedChunks.size)
        val midFrames = decodeLeftChannelFrames(fakeSink.acceptedChunks[1])
        assertEquals("中途 FormatChanged 后必须保留整包 1024 帧", framesPerPacket, midFrames.size)
        assertEquals(midBaseFrame.toShort(), midFrames.first())
        assertEquals((midBaseFrame + framesPerPacket - 1).toShort(), midFrames.last())

        // 3) 中途 Seek 到 5s：preroll 包由 DECODE_ONLY 丢弃，目标块不得被 encoderDelay 误裁且 PTS 精确对齐 5_000_000L
        stream1.replacePackets(
            listOf(
                encodeBaseFramePacket(prerollBaseFrame) to prerollPtsUs,
                encodeBaseFramePacket(seekTargetBaseFrame) to seekTargetPtsUs,
            ),
            emitEndOfStream = false,
        )
        renderer.resetPosition(seekTargetPtsUs, true)
        repeat(renderSteps) { renderer.render(seekTargetPtsUs, 0L) }
        val seekChunkIndex = 2
        assertEquals("中途 Seek 后仅目标位置包送入 AudioSink（preroll 已丢弃）", 3, fakeSink.acceptedChunks.size)
        val seekFrames = decodeLeftChannelFrames(fakeSink.acceptedChunks[seekChunkIndex])
        assertEquals("中途 Seek 目标块不得重复裁剪 encoderDelay", framesPerPacket, seekFrames.size)
        assertEquals(seekTargetBaseFrame.toShort(), seekFrames.first())
        assertEquals((seekTargetBaseFrame + framesPerPacket - 1).toShort(), seekFrames.last())
        assertEquals("中途 Seek 后输出 PTS 必须精确对齐目标块 PTS", seekTargetPtsUs, fakeSink.acceptedPresentationTimesUs[seekChunkIndex])

        // 4) resetPosition(0L) 回到流起点：必须正常恢复裁剪前 512 帧，并排空第一周期
        stream1.replacePackets(listOf(encodeBaseFramePacket(0) to 0L), emitEndOfStream = true)
        renderer.resetPosition(0L, true)
        repeat(renderSteps) { renderer.render(0L, 0L) }
        val seekZeroChunkIndex = 3
        assertEquals(4, fakeSink.acceptedChunks.size)
        val resetZeroFrames = decodeLeftChannelFrames(fakeSink.acceptedChunks[seekZeroChunkIndex])
        assertEquals("回到 0L 后必须重新裁剪前 512 帧", trimmedFrames, resetZeroFrames.size)
        assertEquals(encoderDelayFrames.toShort(), resetZeroFrames.first())
        assertEquals((framesPerPacket - 1).toShort(), resetZeroFrames.last())
        assertEquals(0L, fakeSink.acceptedPresentationTimesUs[seekZeroChunkIndex])
        assertTrue("第一周期样本流应已读至末尾", renderer.hasReadStreamToEnd())

        // 5) 单曲循环无缝切入第二周期流起点：SampleStream 输出周期内相对起点 0L，BaseRenderer 自动叠加 secondPeriodOffsetUs
        val stream2 =
            SeekableFakeAudioSampleStream(
                format = flacFmt,
                initialPackets = listOf(encodeBaseFramePacket(secondPeriodBaseFrame) to 0L),
                emitEndOfStreamWhenEmpty = true,
            )
        renderer.replaceStream(arrayOf(flacFmt), stream2, secondPeriodOffsetUs, secondPeriodOffsetUs, period1)
        renderer.setCurrentStreamFinal()
        repeat(renderSteps) {
            if (!renderer.isEnded) renderer.render(secondPeriodOffsetUs, 0L)
        }
        val secondPeriodChunkIndex = 4
        assertEquals(5, fakeSink.acceptedChunks.size)
        val period2Frames = decodeLeftChannelFrames(fakeSink.acceptedChunks[secondPeriodChunkIndex])
        assertEquals("第二周期流起点必须恢复裁剪 512 帧", trimmedFrames, period2Frames.size)
        assertEquals((secondPeriodBaseFrame + encoderDelayFrames).toShort(), period2Frames.first())
        assertEquals((secondPeriodBaseFrame + framesPerPacket - 1).toShort(), period2Frames.last())
        assertEquals(secondPeriodOffsetUs, fakeSink.acceptedPresentationTimesUs[secondPeriodChunkIndex])
        assertTrue("第二周期排空后应标记结束", renderer.isEnded)

        renderer.stop()
        renderer.disable()
        renderer.release()
    }

    /**
     * 测试场景：带非零 `Format.encoderDelay`（512 帧）的音频轨直接从非零历史进度（`3_000_000L`）启用起播，
     * 并在样本流中包含 1 个 preroll 包与 1 个目标位置包。
     * 触发操作：以 `startPositionUs = 3_000_000L` 调用 [PluginAudioRenderer.enable] 并驱动 `render` 至 EOS。
     * 预期结果：首次 `configureAudioSinkForFormat` 不误用流头 `encoderDelay`，preroll 包被丢弃，目标包全部 1024 帧完整输出且 PTS 精确为 `3_000_000L`。
     */
    @Test
    fun pluginAudioRenderer_doesNotTrimEncoderDelayWhenEnabledAtNonZeroStartPosition() {
        val comp = PluginComponentId("com.example.resume", "com.example.resume.Svc")
        val rec = makeAudioRecord(comp, priority = 1)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
            )
        val sampleRate = 48_000
        val channels = 2
        val encoderDelayFrames = 512
        val framesPerPacket = 1024
        val prerollPtsUs = 2_980_000L
        val resumeStartPtsUs = 3_000_000L
        val prerollBaseFrame = 2000
        val targetBaseFrame = 3000
        val renderSteps = 12

        val fakeSink = FakePartialWriteAudioSink(rejectFirstHandleBuffer = false)
        val handle = SequentialFrameAudioSessionHandle(comp, sampleRate, channels, framesPerPacket)
        val renderer =
            PluginAudioRenderer(
                eventHandler = null,
                eventListener = null,
                audioSink = fakeSink,
                router = router,
                sessionOpener = PluginAudioSessionOpener { _, _, _, _ -> PluginAudioOpenResult.Opened(handle) },
            )
        renderer.init(0, PlayerId.UNSET, FakeJvmClock())

        val flacFmt =
            Format
                .Builder()
                .setId("a_resume")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(sampleRate)
                .setChannelCount(channels)
                .setEncoderDelay(encoderDelayFrames)
                .build()
        val stream =
            SeekableFakeAudioSampleStream(
                format = flacFmt,
                initialPackets =
                    listOf(
                        encodeBaseFramePacket(prerollBaseFrame) to prerollPtsUs,
                        encodeBaseFramePacket(targetBaseFrame) to resumeStartPtsUs,
                    ),
                emitEndOfStreamWhenEmpty = true,
            )
        val period0 = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("period_resume_0")
        renderer.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(flacFmt),
            stream,
            resumeStartPtsUs,
            false,
            true,
            resumeStartPtsUs,
            0L,
            period0,
        )
        renderer.setCurrentStreamFinal()
        renderer.start()

        repeat(renderSteps) {
            if (!renderer.isEnded) renderer.render(resumeStartPtsUs, 0L)
        }

        assertEquals("仅目标位置有效包应送入 AudioSink", 1, fakeSink.acceptedChunks.size)
        val frames = decodeLeftChannelFrames(fakeSink.acceptedChunks[0])
        assertEquals("非零进度直接起播不得裁剪流头 encoderDelay", framesPerPacket, frames.size)
        assertEquals(targetBaseFrame.toShort(), frames.first())
        assertEquals((targetBaseFrame + framesPerPacket - 1).toShort(), frames.last())
        assertEquals(resumeStartPtsUs, fakeSink.acceptedPresentationTimesUs[0])
        assertTrue(renderer.isEnded)

        renderer.stop()
        renderer.disable()
        renderer.release()
    }

    /**
     * 测试场景：流起点（`0L`）配置 `encoderDelay = 512` 后，首块输出仅 256 帧（尚未裁完延迟），
     * 紧接着在第二块到来前插件再次发送 `FormatChanged`。
     * 触发操作：驱动 [PluginAudioRenderer] 依次消费 256 帧首块、`FormatChanged` 与 1024 帧第二块。
     * 预期结果：二次 `FormatChanged` 保留剩余 256 帧待裁计数而非重置为满额 512 帧，第二块精确裁掉 256 帧并输出剩余 768 帧。
     */
    @Test
    fun pluginAudioRenderer_preservesRemainingEncoderDelayWhenFormatChangesDuringInitialTrim() {
        val comp = PluginComponentId("com.example.partialtrim", "com.example.partialtrim.Svc")
        val rec = makeAudioRecord(comp, priority = 1)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy(userPluginOrder = listOf(comp)) },
            )
        val sampleRate = 48_000
        val channels = 2
        val encoderDelayFrames = 512
        val firstChunkFrames = 256
        val secondChunkFrames = 1024
        val expectedRemainingTrim = encoderDelayFrames - firstChunkFrames
        val expectedOutputFrames = secondChunkFrames - expectedRemainingTrim
        val renderSteps = 8

        val fakeSink = FakePartialWriteAudioSink(rejectFirstHandleBuffer = false)
        val handle =
            SequentialFrameAudioSessionHandle(
                component = comp,
                sampleRateHz = sampleRate,
                channelCount = channels,
                framesPerPacket = firstChunkFrames,
            )
        val renderer =
            PluginAudioRenderer(
                eventHandler = null,
                eventListener = null,
                audioSink = fakeSink,
                router = router,
                sessionOpener = PluginAudioSessionOpener { _, _, _, _ -> PluginAudioOpenResult.Opened(handle) },
            )
        renderer.init(0, PlayerId.UNSET, FakeJvmClock())

        val flacFmt =
            Format
                .Builder()
                .setId("a_partial_trim")
                .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                .setSampleRate(sampleRate)
                .setChannelCount(channels)
                .setEncoderDelay(encoderDelayFrames)
                .build()
        val stream =
            SeekableFakeAudioSampleStream(
                format = flacFmt,
                initialPackets = listOf(encodeBaseFramePacket(0) to 0L),
                emitEndOfStreamWhenEmpty = false,
            )
        val period0 = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("period_partial_0")
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(flacFmt), stream, 0L, false, true, 0L, 0L, period0)
        renderer.start()

        // 首块 256 帧全部被 encoderDelay 吸收，AudioSink 尚无输出
        repeat(renderSteps) { renderer.render(0L, 0L) }
        assertEquals(0, fakeSink.acceptedChunks.size)

        // 此时再发一次 FormatChanged，随后送入 1024 帧第二块（起始序号 256）
        handle.enqueueFormatChanged(sampleRate, channels)
        handle.framesPerPacket = secondChunkFrames
        stream.replacePackets(listOf(encodeBaseFramePacket(firstChunkFrames) to 5_333L), emitEndOfStream = true)
        renderer.setCurrentStreamFinal()
        repeat(renderSteps) {
            if (!renderer.isEnded) renderer.render(5_333L, 0L)
        }

        assertEquals(1, fakeSink.acceptedChunks.size)
        val frames = decodeLeftChannelFrames(fakeSink.acceptedChunks[0])
        assertEquals("不得重复重置满额 512 帧延迟，应仅再裁剩余 256 帧", expectedOutputFrames, frames.size)
        assertEquals(encoderDelayFrames.toShort(), frames.first())
        assertEquals((firstChunkFrames + secondChunkFrames - 1).toShort(), frames.last())

        renderer.stop()
        renderer.disable()
        renderer.release()
    }

    private fun encodeBaseFramePacket(baseFrame: Int): ByteArray =
        ByteBuffer
            .allocate(Int.SIZE_BYTES)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(baseFrame)
            .array()

    private fun decodeLeftChannelFrames(pcmBytes: ByteArray): ShortArray {
        val frameBytes = 2 * Short.SIZE_BYTES
        val frameCount = pcmBytes.size / frameBytes
        val buf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(frameCount) {
            val left = buf.short
            buf.short
            left
        }
    }

    private fun createRunningAudioStateMachine(token: String): PluginSessionStateMachine =
        PluginSessionStateMachine(
            sessionToken = token,
            inputTracker = SlotLeasePoolTracker(token, 1, 2, 1024),
            outputTracker = SlotLeasePoolTracker(token, 2, 2, 1024),
        ).apply {
            check(markConfigured() && markRunning())
        }

    private fun createAudioRendererForDisableTest(
        router: DecoderRouter,
        handle: PluginAudioSessionHandle,
        rejectFirstHandleBuffer: Boolean,
        failed: MutableList<PluginFailureCategory>,
    ): PluginAudioRenderer =
        PluginAudioRenderer(
            eventHandler = null,
            eventListener = null,
            audioSink = FakePartialWriteAudioSink(rejectFirstHandleBuffer = rejectFirstHandleBuffer),
            router = router,
            sessionOpener = PluginAudioSessionOpener { _, _, _, _ -> PluginAudioOpenResult.Opened(handle) },
            onBackendFailed = { _, _, _, _, cat, _ -> failed += cat },
        ).apply {
            init(0, PlayerId.UNSET, FakeJvmClock())
        }

    /** 基于真实 [PluginSessionStateMachine] 的假音频句柄，用于验证持帧/并发关闭与活跃越界的精确区分。 */
    private class StateMachineBackedAudioHandle(
        override val component: PluginComponentId,
        private val sm: PluginSessionStateMachine,
        private val queue: LinkedBlockingQueue<PluginSessionEvent>,
        private val copyReturnsNull: Boolean,
        private val onBeforeCopy: () -> Unit = {},
        private val onBeforeSubmit: () -> Unit = {},
    ) : PluginAudioSessionHandle {
        override val pluginVersionCode: Long = 1L
        override val sessionId: String = "sm_${component.packageName}"
        override val decoderDisplayName: String = "Plugin (SM Audio)"
        override val preferredPcmEncoding: Int = DecoderPluginContract.PCM_ENCODING_S16LE
        override val isSessionClosed: Boolean
            get() = sm.currentState == PluginSessionState.CLOSED
        override val terminationInfo: PluginSessionTermination?
            get() = sm.terminationInfo

        fun emitValidOutput(
            slotIndex: Int,
            leaseSeq: Long,
            ptsUs: Long,
        ) {
            val desc =
                OutputBufferDescriptor(
                    poolId = 2,
                    slotIndex = slotIndex,
                    offsetBytes = slotIndex * 1024,
                    lengthBytes = 16,
                    ptsUs = ptsUs,
                    flags = 0,
                    generation = sm.activeGeneration,
                    leaseSeq = leaseSeq,
                    sampleRateHz = 48_000,
                    channelCount = 2,
                    pcmEncoding = DecoderPluginContract.PCM_ENCODING_S16LE,
                )
            queue.offer(checkNotNull(sm.handleOutputReady(sm.outputTracker.sessionToken, desc)))
        }

        override fun submitPacket(
            packetBytes: ByteArray,
            ptsUs: Long,
            flags: Int,
        ): PluginSubmitOutcome {
            onBeforeSubmit()
            return if (isSessionClosed) PluginSubmitOutcome.INVALID_STATE else PluginSubmitOutcome.SUBMITTED
        }

        override fun pollEvent(timeoutMs: Long): PluginSessionEvent? = queue.poll()

        override fun copyOutputBytes(event: PluginSessionEvent.OutputAvailable): ByteArray? {
            onBeforeCopy()
            return if (copyReturnsNull || isSessionClosed) null else ByteArray(16)
        }

        override fun releaseOutputLease(lease: BufferSlotLease): Boolean = sm.releaseOutputLease(lease)

        override fun flush(): Long = sm.beginFlush()

        override fun drain(): Long = sm.beginDrain()

        override fun setPaused(paused: Boolean) = sm.setPaused(paused)

        override fun diagnoseProgress(): PluginProgressDiagnosis = sm.diagnoseProgress()

        override fun invalidDescriptorCount(): Long = sm.invalidDescriptorsRejected

        override fun close() {
            sm.terminateOnce("closed")
        }
    }

    private fun makeAudioRecord(
        comp: PluginComponentId,
        priority: Int,
    ): TrustedPluginRecord =
        TrustedPluginRecord(
            trustKey = PluginTrustKey(comp, setOf("cert")),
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
                    engineSummary = "fake",
                    codecs =
                        listOf(
                            PluginCodecSnapshot(
                                mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                                mimeType = MimeTypes.AUDIO_FLAC,
                                codecDisplayName = comp.packageName,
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
                ),
        )

    /** 假样本流：先吐出 Format，再依次吐出预设压缩包与 EOS。 */
    private class FakeAudioSampleStream(
        private val format: Format,
        private val packets: List<Pair<ByteArray, Long>>,
    ) : SampleStream {
        private var formatRead = false
        private var index = 0

        override fun isReady(): Boolean = true

        override fun maybeThrowError() = Unit

        override fun readData(
            formatHolder: FormatHolder,
            buffer: DecoderInputBuffer,
            readFlags: Int,
        ): Int {
            if (!formatRead || (readFlags and SampleStream.FLAG_REQUIRE_FORMAT) != 0) {
                formatRead = true
                formatHolder.format = format
                return C.RESULT_FORMAT_READ
            }
            if (index >= packets.size) {
                buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }
            val (bytes, ptsUs) = packets[index++]
            buffer.ensureSpaceForWrite(bytes.size)
            buffer.data?.put(bytes)
            buffer.timeUs = ptsUs
            return C.RESULT_BUFFER_READ
        }

        override fun skipData(positionUs: Long): Int = 0
    }

    /** 假插件会话句柄：支持模拟首包前崩溃，以及一包两块 + 延迟排空输出。 */
    private class FakeAudioSessionHandle(
        override val component: PluginComponentId,
        private val failOnFirstPacket: Boolean,
    ) : PluginAudioSessionHandle {
        override val pluginVersionCode: Long = 1L
        override val sessionId: String = "fake_${component.packageName}"
        override val decoderDisplayName: String = "Plugin (${component.packageName})"
        override val preferredPcmEncoding: Int = DecoderPluginContract.PCM_ENCODING_S16LE

        private val queue = LinkedBlockingQueue<PluginSessionEvent>()
        private val payloadByLease = LinkedHashMap<BufferSlotLease, ByteArray>()
        private var leaseSeq = 0L

        val submittedPayloads = mutableListOf<ByteArray>()
        val releasedLeases = mutableListOf<BufferSlotLease>()
        var emittedCount = 0
        var flushCount = 0
        var activeGen = 1L
        var closed = false

        fun enqueueFormatChanged(
            sampleRateHz: Int,
            channelCount: Int,
        ) {
            queue.offer(
                PluginSessionEvent.FormatChanged(
                    activeGen,
                    DecodedFormatInfo(
                        mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                        sampleRateHz = sampleRateHz,
                        channelCount = channelCount,
                        pcmEncoding = DecoderPluginContract.PCM_ENCODING_S16LE,
                    ),
                ),
            )
        }

        fun enqueueRemoteError(
            errorCode: Int,
            message: String,
        ) {
            queue.offer(PluginSessionEvent.Error(activeGen, errorCode, message))
        }

        override fun submitPacket(
            packetBytes: ByteArray,
            ptsUs: Long,
            flags: Int,
        ): PluginSubmitOutcome {
            submittedPayloads += packetBytes.copyOf()
            if (failOnFirstPacket) {
                queue.offer(PluginSessionEvent.Error(1L, DecoderPluginContract.ERROR_DECODER_INTERNAL, "init_crash"))
                return PluginSubmitOutcome.SUBMITTED
            }
            if (submittedPayloads.size == 1) {
                queue.offer(
                    PluginSessionEvent.FormatChanged(
                        1L,
                        DecodedFormatInfo(
                            mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                            sampleRateHz = 48_000,
                            channelCount = 2,
                            pcmEncoding = DecoderPluginContract.PCM_ENCODING_S16LE,
                        ),
                    ),
                )
            }
            // 每包拆为两块输出，验证一包多块与多租约归还
            repeat(2) { part ->
                val seq = ++leaseSeq
                val lease = BufferSlotLease(sessionId, 2, (seq % 4).toInt(), activeGen, seq)
                val pcm =
                    ByteBuffer
                        .allocate(16)
                        .order(ByteOrder.LITTLE_ENDIAN)
                        .apply {
                            repeat(8) { putShort((packetBytes[0].toInt() * 10 + part).toShort()) }
                        }.array()
                payloadByLease[lease] = pcm
                emittedCount++
                queue.offer(
                    PluginSessionEvent.OutputAvailable(
                        OutputBufferDescriptor(
                            poolId = 2,
                            slotIndex = lease.slotIndex,
                            offsetBytes = 0,
                            lengthBytes = pcm.size,
                            ptsUs = ptsUs + part * 1_000L,
                            flags = 0,
                            generation = activeGen,
                            leaseSeq = seq,
                            sampleRateHz = 48_000,
                            channelCount = 2,
                            pcmEncoding = DecoderPluginContract.PCM_ENCODING_S16LE,
                        ),
                        lease,
                    ),
                )
            }
            return PluginSubmitOutcome.SUBMITTED
        }

        override fun pollEvent(timeoutMs: Long): PluginSessionEvent? = queue.poll()

        override fun copyOutputBytes(event: PluginSessionEvent.OutputAvailable): ByteArray? = payloadByLease[event.lease]

        override fun releaseOutputLease(lease: BufferSlotLease): Boolean {
            releasedLeases += lease
            return true
        }

        override fun flush(): Long {
            flushCount++
            activeGen++
            queue.offer(PluginSessionEvent.FlushCompleted(activeGen))
            return activeGen
        }

        override fun drain(): Long {
            queue.offer(PluginSessionEvent.EndOfStream(activeGen, emittedCount.toLong()))
            return activeGen
        }

        override fun setPaused(paused: Boolean) = Unit

        override fun diagnoseProgress(): PluginProgressDiagnosis = PluginProgressDiagnosis.ACTIVE

        override fun invalidDescriptorCount(): Long = 0L

        override fun close() {
            closed = true
        }
    }

    /** 可按阶段替换压缩包序列的假样本流，用于模拟中途 Seek、回零重播与周期排空。 */
    private class SeekableFakeAudioSampleStream(
        private val format: Format,
        initialPackets: List<Pair<ByteArray, Long>>,
        private var emitEndOfStreamWhenEmpty: Boolean,
    ) : SampleStream {
        private var formatRead = false
        private var packets = initialPackets
        private var index = 0

        fun replacePackets(
            newPackets: List<Pair<ByteArray, Long>>,
            emitEndOfStream: Boolean,
        ) {
            packets = newPackets
            index = 0
            emitEndOfStreamWhenEmpty = emitEndOfStream
        }

        override fun isReady(): Boolean = true

        override fun maybeThrowError() = Unit

        override fun readData(
            formatHolder: FormatHolder,
            buffer: DecoderInputBuffer,
            readFlags: Int,
        ): Int {
            if (!formatRead || (readFlags and SampleStream.FLAG_REQUIRE_FORMAT) != 0) {
                formatRead = true
                formatHolder.format = format
                return C.RESULT_FORMAT_READ
            }
            if (index >= packets.size) {
                return if (emitEndOfStreamWhenEmpty) {
                    buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                    C.RESULT_BUFFER_READ
                } else {
                    C.RESULT_NOTHING_READ
                }
            }
            val (bytes, ptsUs) = packets[index++]
            buffer.ensureSpaceForWrite(bytes.size)
            buffer.data?.put(bytes)
            buffer.timeUs = ptsUs
            return C.RESULT_BUFFER_READ
        }

        override fun skipData(positionUs: Long): Int = 0
    }

    /** 按包内起始帧号生成可精确验证样本序号的假音频插件会话，同时透传 `BUFFER_FLAG_DECODE_ONLY` 与精确 PTS。 */
    private class SequentialFrameAudioSessionHandle(
        override val component: PluginComponentId,
        private val sampleRateHz: Int,
        private val channelCount: Int,
        var framesPerPacket: Int,
    ) : PluginAudioSessionHandle {
        override val pluginVersionCode: Long = 1L
        override val sessionId: String = "seq_${component.packageName}"
        override val decoderDisplayName: String = "Plugin (Seq)"
        override val preferredPcmEncoding: Int = DecoderPluginContract.PCM_ENCODING_S16LE

        private val queue = LinkedBlockingQueue<PluginSessionEvent>()
        private val payloadByLease = LinkedHashMap<BufferSlotLease, ByteArray>()
        private var leaseSeq = 0L
        private var activeGen = 1L
        private var emittedInitialFormat = false
        private var emittedCount = 0

        fun enqueueFormatChanged(
            sampleRate: Int,
            channels: Int,
        ) {
            queue.offer(
                PluginSessionEvent.FormatChanged(
                    activeGen,
                    DecodedFormatInfo(
                        mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                        sampleRateHz = sampleRate,
                        channelCount = channels,
                        pcmEncoding = DecoderPluginContract.PCM_ENCODING_S16LE,
                    ),
                ),
            )
        }

        override fun submitPacket(
            packetBytes: ByteArray,
            ptsUs: Long,
            flags: Int,
        ): PluginSubmitOutcome {
            if (!emittedInitialFormat) {
                emittedInitialFormat = true
                enqueueFormatChanged(sampleRateHz, channelCount)
            }
            val baseFrame = ByteBuffer.wrap(packetBytes).order(ByteOrder.LITTLE_ENDIAN).int
            val pcm =
                ByteBuffer
                    .allocate(framesPerPacket * channelCount * Short.SIZE_BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN)
            for (frameOffset in 0 until framesPerPacket) {
                val sampleValue = (baseFrame + frameOffset).toShort()
                repeat(channelCount) { pcm.putShort(sampleValue) }
            }
            val seq = ++leaseSeq
            val slotModulo = 4
            val lease = BufferSlotLease(sessionId, 2, (seq % slotModulo).toInt(), activeGen, seq)
            val bytes = pcm.array()
            payloadByLease[lease] = bytes
            emittedCount++
            queue.offer(
                PluginSessionEvent.OutputAvailable(
                    OutputBufferDescriptor(
                        poolId = 2,
                        slotIndex = lease.slotIndex,
                        offsetBytes = 0,
                        lengthBytes = bytes.size,
                        ptsUs = ptsUs,
                        flags = flags,
                        generation = activeGen,
                        leaseSeq = seq,
                        sampleRateHz = sampleRateHz,
                        channelCount = channelCount,
                        pcmEncoding = DecoderPluginContract.PCM_ENCODING_S16LE,
                    ),
                    lease,
                ),
            )
            return PluginSubmitOutcome.SUBMITTED
        }

        override fun pollEvent(timeoutMs: Long): PluginSessionEvent? = queue.poll()

        override fun copyOutputBytes(event: PluginSessionEvent.OutputAvailable): ByteArray? = payloadByLease[event.lease]

        override fun releaseOutputLease(lease: BufferSlotLease): Boolean = true

        override fun flush(): Long {
            queue.clear()
            activeGen++
            queue.offer(PluginSessionEvent.FlushCompleted(activeGen))
            return activeGen
        }

        override fun drain(): Long {
            queue.offer(PluginSessionEvent.EndOfStream(activeGen, emittedCount.toLong()))
            return activeGen
        }

        override fun setPaused(paused: Boolean) = Unit

        override fun diagnoseProgress(): PluginProgressDiagnosis = PluginProgressDiagnosis.ACTIVE

        override fun invalidDescriptorCount(): Long = 0L

        override fun close() = Unit
    }

    /** 假 `AudioSink`：支持首次 `handleBuffer` 返回假以验证部分写入期间保留槽位租约不提前释放。 */
    @Suppress("TooManyFunctions") // 实现 Media3 AudioSink 全部接口方法。
    private open class FakePartialWriteAudioSink(
        private val rejectFirstHandleBuffer: Boolean,
    ) : AudioSink {
        private var rejectedOnce = false
        private var ended = false
        private var params = PlaybackParameters.DEFAULT
        val acceptedChunks = mutableListOf<ByteArray>()
        val acceptedPresentationTimesUs = mutableListOf<Long>()

        override fun setListener(listener: AudioSink.Listener) = Unit

        override fun supportsFormat(format: Format): Boolean = true

        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY

        override fun getAudioTrackBufferSizeUs(): Long = C.TIME_UNSET

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = AudioSink.CURRENT_POSITION_NOT_SET

        @Suppress("OVERRIDE_DEPRECATION")
        override fun configure(
            inputFormat: Format,
            specifiedBufferSize: Int,
            outputChannels: IntArray?,
        ) = Unit

        override fun play() = Unit

        override fun handleDiscontinuity() = Unit

        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int,
        ): Boolean {
            if (rejectFirstHandleBuffer && !rejectedOnce) {
                rejectedOnce = true
                return false
            }
            val copy = ByteArray(buffer.remaining())
            buffer.get(copy)
            acceptedChunks += copy
            acceptedPresentationTimesUs += presentationTimeUs
            return true
        }

        override fun playToEndOfStream() {
            ended = true
        }

        override fun isEnded(): Boolean = ended

        override fun hasPendingData(): Boolean = false

        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            params = playbackParameters
        }

        override fun getPlaybackParameters(): PlaybackParameters = params

        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) = Unit

        override fun getSkipSilenceEnabled(): Boolean = false

        override fun setAudioAttributes(audioAttributes: AudioAttributes) = Unit

        override fun getAudioAttributes(): AudioAttributes? = null

        override fun setAudioSessionId(audioSessionId: Int) = Unit

        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) = Unit

        override fun enableTunnelingV21() = Unit

        override fun disableTunneling() = Unit

        override fun setVolume(volume: Float) = Unit

        override fun pause() = Unit

        override fun flush() {
            ended = false
        }

        override fun reset() {
            ended = false
        }
    }

    /** JVM 单元测试专用的轻量可控时钟替身，避免触发 Android `SystemClock` 静态桩异常。 */
    private class FakeJvmClock : androidx.media3.common.util.Clock {
        private var nowMs = 1_000L

        override fun currentTimeMillis(): Long = nowMs

        override fun elapsedRealtime(): Long = ++nowMs

        override fun uptimeMillis(): Long = nowMs

        override fun nanoTime(): Long = nowMs * 1_000_000L

        override fun createHandler(
            looper: android.os.Looper,
            callback: android.os.Handler.Callback?,
        ): androidx.media3.common.util.HandlerWrapper = error("JVM 单测不创建 Handler")

        override fun onThreadBlocked() = Unit
    }
}
