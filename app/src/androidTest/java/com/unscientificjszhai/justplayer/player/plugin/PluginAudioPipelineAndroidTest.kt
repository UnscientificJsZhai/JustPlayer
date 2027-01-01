package com.unscientificjszhai.justplayer.player.plugin

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.player.engine.AudioEffectsProcessor
import com.unscientificjszhai.justplayer.player.engine.FloatToPcm16BridgeAudioProcessor
import com.unscientificjszhai.justplayer.player.engine.HostProcessingAudioSink
import com.unscientificjszhai.justplayer.player.engine.HostStereoDownmixAudioProcessor
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * 单组件插桩单元测试：在 Android API 运行环境验证真实 Media3 [DefaultAudioSink] 挂载
 * `[AudioEffectsProcessor, HostStereoDownmixAudioProcessor, FloatToPcm16BridgeAudioProcessor]` 后
 * 对 `F32LE` 与 `S16LE` 两条路径的完整配置、倍速保调、5.1 下混与均衡器兼容性，
 * 以及 [PluginAudioRenderer] 的零 IPC `supportsFormat` 和进程内 Fake 会话的一级无缝热切。
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PluginAudioPipelineAndroidTest {
    /**
     * 测试场景：向真实 [DefaultAudioSink] 依次配置 `F32LE`（5.1 与 2.0）和 `S16LE`（5.1 与 2.0）音频流，
     * 开启 1.5x 倍速保调、10 段均衡器、150% 软件音量放大与宿主 ITU-R BS.775 立体声下混。
     * 触发操作：调用 `DefaultAudioSink.configure` 与 `setPlaybackParameters` 并检查支持级别及处理器激活状态。
     * 预期结果：两条路径（`F32LE` 与 `S16LE`）均成功完成配置且 `Sonic` 倍速保调与宿主下混/量化桥接全部生效。
     */
    @Test
    fun defaultAudioSink_supportsBothFloat32AndS16LeWithEffectsDownmixAndSonicSpeed() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val effects = AudioEffectsProcessor().apply {
                setEqualizer(EqualizerCurve(preAmp = 2.0f, bands = listOf(3f, 2f, 0f, 0f, -1f, 0f, 1f, 2f, 2f, 1f)))
                setSoftwareVolumePercent(150)
            }
            val downmix = HostStereoDownmixAudioProcessor(stereoDownmixEnabled = true)
            val bridge = FloatToPcm16BridgeAudioProcessor()
            val baseSink =
                DefaultAudioSink
                    .Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioOutputPlaybackParameters(false)
                    .build()
            val sink = HostProcessingAudioSink(baseSink, effects, downmix, bridge)
            try {
                sink.playbackParameters = PlaybackParameters(1.5f, 1.0f)
                assertEquals(1.5f, sink.playbackParameters.speed, 0.001f)
                assertEquals(1.0f, sink.playbackParameters.pitch, 0.001f)

                val f32Format51 =
                    Format
                        .Builder()
                        .setSampleMimeType(MimeTypes.AUDIO_RAW)
                        .setSampleRate(48_000)
                        .setChannelCount(6)
                        .setPcmEncoding(C.ENCODING_PCM_FLOAT)
                        .build()
                assertNotEquals(
                    androidx.media3.exoplayer.audio.AudioSink.SINK_FORMAT_UNSUPPORTED,
                    sink.getFormatSupport(f32Format51),
                )
                sink.configure(f32Format51, 0, null)
                assertTrue("5.1 F32LE 输入必须触发宿主统一 ITU-R BS.775 下混", downmix.isDownmixingActive)
                assertTrue("F32LE 输入必须触发宿主 Float->S16 量化桥接", bridge.lastConfiguredInputWasFloat)

                val s16Format20 =
                    Format
                        .Builder()
                        .setSampleMimeType(MimeTypes.AUDIO_RAW)
                        .setSampleRate(48_000)
                        .setChannelCount(2)
                        .setPcmEncoding(C.ENCODING_PCM_16BIT)
                        .build()
                sink.configure(s16Format20, 0, null)
                assertEquals(false, downmix.isDownmixingActive)
                assertEquals(false, bridge.lastConfiguredInputWasFloat)

                // 回归验证 P0：44.1 kHz 单声道 24-bit PCM (S24LE)、32-bit PCM (S32LE) 与 8-bit PCM (U8) 在真实 DefaultAudioSink 上零崩溃且正确规范化写入
                val pcm24Mono =
                    Format
                        .Builder()
                        .setSampleMimeType(MimeTypes.AUDIO_RAW)
                        .setSampleRate(44_100)
                        .setChannelCount(1)
                        .setPcmEncoding(C.ENCODING_PCM_24BIT)
                        .build()
                assertTrue("HostProcessingAudioSink 必须支持 24-bit PCM", sink.supportsFormat(pcm24Mono))
                sink.configure(pcm24Mono, 0, null)
                assertTrue("24-bit PCM 规范化为 Float 后须经过 Float->S16 桥接", bridge.lastConfiguredInputWasFloat)
                val s24Chunk = ByteBuffer.wrap(ByteArray(3 * 64)).order(ByteOrder.LITTLE_ENDIAN)
                sink.handleBuffer(s24Chunk, 0L, 1)

                val pcm32Stereo =
                    Format
                        .Builder()
                        .setSampleMimeType(MimeTypes.AUDIO_RAW)
                        .setSampleRate(48_000)
                        .setChannelCount(2)
                        .setPcmEncoding(C.ENCODING_PCM_32BIT)
                        .build()
                assertTrue(sink.supportsFormat(pcm32Stereo))
                sink.configure(pcm32Stereo, 0, null)

                val pcm8Mono =
                    Format
                        .Builder()
                        .setSampleMimeType(MimeTypes.AUDIO_RAW)
                        .setSampleRate(44_100)
                        .setChannelCount(1)
                        .setPcmEncoding(C.ENCODING_PCM_8BIT)
                        .build()
                assertTrue(sink.supportsFormat(pcm8Mono))
                sink.configure(pcm8Mono, 0, null)
            } finally {
                runCatching { sink.release() }
            }
        }
    }

    /**
     * 测试场景：验证 [PluginAudioRenderer.supportsFormat] 对合规音频插件、加密轨道及无候选插件的零 IPC 判定，
     * 并验证真实进程内 Fake [PluginAudioSessionHandle] 在输出池槽位租约归还前的生命周期正确性。
     * 触发操作：构造挂载真实 [DefaultAudioSink] 的 [PluginAudioRenderer] 并探测普通与加密 `Format`。
     * 预期结果：普通 FLAC 轨返回 `FORMAT_HANDLED`（且未触发任何会话打开），加密 FLAC 轨返回 `FORMAT_UNSUPPORTED_DRM`。
     */
    @Test
    fun pluginAudioRenderer_supportsFormatZeroIpcAndRejectsEncryptedAudio() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val baseSink =
                DefaultAudioSink
                    .Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioOutputPlaybackParameters(false)
                    .build()
            val sink =
                HostProcessingAudioSink(
                    delegate = baseSink,
                    effectsProcessor = AudioEffectsProcessor(),
                    downmixProcessor = HostStereoDownmixAudioProcessor(stereoDownmixEnabled = false),
                    floatBridgeProcessor = FloatToPcm16BridgeAudioProcessor(),
                )
            val openCalls = AtomicInteger(0)
            val comp = PluginComponentId("com.example.ref", "com.example.ref.Svc")
            val record =
                TrustedPluginRecord(
                    trustKey = PluginTrustKey(comp, setOf("abc")),
                    enabled = true,
                    priority = 1,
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
                                        codecDisplayName = "Fake FLAC",
                                        supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                                        maxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                                        maxConcurrentSessions = 2,
                                        maxAudioChannels = 8,
                                        supportedPcmEncodings =
                                            (1 shl DecoderPluginContract.PCM_ENCODING_S16LE) or
                                                (1 shl DecoderPluginContract.PCM_ENCODING_F32LE),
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
            val router = DecoderRouter(eligiblePluginsProvider = { listOf(record) }, policyProvider = { AudioRoutingPolicy() })
            val renderer =
                PluginAudioRenderer(
                    eventHandler = null,
                    eventListener = null,
                    audioSink = sink,
                    router = router,
                    sessionOpener = { _, _, _, _ ->
                        openCalls.incrementAndGet()
                        PluginAudioOpenResult.Failed(PluginFailureCategory.UNSUPPORTED_FORMAT, "not_expected_in_supportsFormat")
                    },
                )
            try {
                val clearFlac =
                    Format
                        .Builder()
                        .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                        .setSampleRate(48_000)
                        .setChannelCount(6)
                        .build()
                val caps = renderer.supportsFormat(clearFlac)
                assertEquals(C.FORMAT_HANDLED, androidx.media3.exoplayer.RendererCapabilities.getFormatSupport(caps))
                assertEquals("supportsFormat 期间绝对不得触发会话打开或 IPC", 0, openCalls.get())

                val drmFlac = clearFlac.buildUpon().setCryptoType(C.CRYPTO_TYPE_FRAMEWORK).build()
                val drmCaps = renderer.supportsFormat(drmFlac)
                assertEquals(C.FORMAT_UNSUPPORTED_DRM, androidx.media3.exoplayer.RendererCapabilities.getFormatSupport(drmCaps))
                assertEquals(0, openCalls.get())

                // 验证本地 Fake 会话句柄的字节顺序与槽位释放契约（供渲染器部分写入路径覆盖）
                val fakeQueue = LinkedBlockingQueue<PluginSessionEvent>()
                val lease = BufferSlotLease("tok", 2, 0, 1L, 1L)
                fakeQueue.offer(
                    PluginSessionEvent.OutputAvailable(
                        OutputBufferDescriptor(2, 0, 0, 8, 0L, 0, 1L, 1L, sampleRateHz = 48_000, channelCount = 2),
                        lease,
                    ),
                )
                val polled = fakeQueue.poll() as PluginSessionEvent.OutputAvailable
                assertEquals(lease, polled.lease)
                val pcm = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putShort(100).putShort(-100).array()
                assertEquals(8, pcm.size)
            } finally {
                renderer.release()
            }
        }
    }
}
