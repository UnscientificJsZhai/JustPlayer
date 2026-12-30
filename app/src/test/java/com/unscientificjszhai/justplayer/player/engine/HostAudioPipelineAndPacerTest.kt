package com.unscientificjszhai.justplayer.player.engine

import android.media.AudioDeviceInfo
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.Clock
import androidx.media3.common.util.HandlerWrapper
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.player.plugin.PluginAudioOutputPacer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * 覆盖阶段 2 准出项 `P2-02`（无损透传、头尾编码裁剪、样本精确时钟无漂移）与
 * `P2-03`（宿主统一 ITU-R BS.775 立体声下混、`F32LE` 浮点余量保留与 Float→S16 量化桥接）。
 */
@OptIn(UnstableApi::class)
class HostAudioPipelineAndPacerTest {
    /**
     * 测试场景：关闭均衡器、增益为 100% 且关闭下混时，将固定 16-bit 立体声无损 PCM 样本依次送入三段宿主音频处理链。
     * 触发操作：驱动 [AudioEffectsProcessor]、[HostStereoDownmixAudioProcessor] 与 [FloatToPcm16BridgeAudioProcessor]。
     * 预期结果：下混与量化桥接处理器处于非活跃透传态，输出 PCM 16-bit 数据与输入逐样本完全一致。
     */
    @Test
    fun s16leLosslessPassthrough_preservesExactSamplesWhenEffectsAndDownmixDisabled() {
        val effects = AudioEffectsProcessor()
        val downmix = HostStereoDownmixAudioProcessor(stereoDownmixEnabled = false)
        val bridge = FloatToPcm16BridgeAudioProcessor()
        val fmt = AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)

        assertEquals(fmt, effects.configure(fmt))
        assertEquals(AudioFormat.NOT_SET, downmix.configure(fmt))
        assertEquals(AudioFormat.NOT_SET, bridge.configure(fmt))
        effects.flush(AudioProcessor.StreamMetadata.DEFAULT)
        assertFalse(downmix.isActive)
        assertFalse(bridge.isActive)

        val sourceSamples = ShortArray(256) { idx -> ((idx * 257) - 32_000).toShort() }
        val inBuf = ByteBuffer.allocate(sourceSamples.size * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        sourceSamples.forEach(inBuf::putShort)
        inBuf.flip()

        effects.queueInput(inBuf)
        val outBuf = effects.output
        assertEquals(sourceSamples.size * Short.SIZE_BYTES, outBuf.remaining())
        val actualSamples = ShortArray(sourceSamples.size) { outBuf.short }
        assertArrayEquals("关闭音效与下混时 16-bit PCM 必须逐样本一致", sourceSamples, actualSamples)
    }

    /**
     * 测试场景：向宿主下混与量化桥接链输入按声道独立编码的 5.1 浮点样本（FL/FR/FC/LFE/SL/SR），验证 ITU-R BS.775 精确系数与 LFE 归零。
     * 触发操作：配置 6 声道 `ENCODING_PCM_FLOAT` 通过 [HostStereoDownmixAudioProcessor] 与 [FloatToPcm16BridgeAudioProcessor]。
     * 预期结果：左声道等于 `FL + 0.70710678*FC + 0.70710678*SL`，右声道等于 `FR + 0.70710678*FC + 0.70710678*SR`，LFE 贡献严格为 0，且输出量化为 `ENCODING_PCM_16BIT`。
     */
    @Test
    fun hostDownmixAndFloatBridge_appliesExactItuBs775WithZeroLfeAndQuantizesToS16() {
        val downmix = HostStereoDownmixAudioProcessor(stereoDownmixEnabled = true)
        val bridge = FloatToPcm16BridgeAudioProcessor()
        val inFmt = AudioFormat(48_000, 6, C.ENCODING_PCM_FLOAT)
        val midFmt = downmix.configure(inFmt)
        val outFmt = bridge.configure(midFmt)

        assertEquals(2, midFmt.channelCount)
        assertEquals(C.ENCODING_PCM_FLOAT, midFmt.encoding)
        assertEquals(2, outFmt.channelCount)
        assertEquals(C.ENCODING_PCM_16BIT, outFmt.encoding)
        assertTrue(downmix.isDownmixingActive)
        assertTrue(bridge.lastConfiguredInputWasFloat)

        downmix.flush(AudioProcessor.StreamMetadata.DEFAULT)
        bridge.flush(AudioProcessor.StreamMetadata.DEFAULT)

        // 构造单帧 5.1 独立声道信号：FL=0.20, FR=0.10, FC=0.30, LFE=0.95(必须乘 0), SL=0.16, SR=0.24
        val inBuf = ByteBuffer.allocate(6 * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        inBuf.putFloat(0.20f)
        inBuf.putFloat(0.10f)
        inBuf.putFloat(0.30f)
        inBuf.putFloat(0.95f)
        inBuf.putFloat(0.16f)
        inBuf.putFloat(0.24f)
        inBuf.flip()

        downmix.queueInput(inBuf)
        val stereoFloatBuf = downmix.output.order(ByteOrder.LITTLE_ENDIAN)
        val expectedL = 0.20 + 0.30 * HostStereoDownmixAudioProcessor.CENTER_COEFF + 0.16 * HostStereoDownmixAudioProcessor.SURROUND_COEFF
        val expectedR = 0.10 + 0.30 * HostStereoDownmixAudioProcessor.CENTER_COEFF + 0.24 * HostStereoDownmixAudioProcessor.SURROUND_COEFF

        val dupFloat = stereoFloatBuf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val actualFloatL = dupFloat.float.toDouble()
        val actualFloatR = dupFloat.float.toDouble()
        assertTrue("左声道下混系数偏差超限: $actualFloatL vs $expectedL", abs(actualFloatL - expectedL) < 1e-5)
        assertTrue("右声道下混系数偏差超限: $actualFloatR vs $expectedR", abs(actualFloatR - expectedR) < 1e-5)

        // 再经 Float->S16 量化桥接输出给下游 Sonic / AudioTrack
        bridge.queueInput(stereoFloatBuf)
        val s16Buf = bridge.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2 * Short.SIZE_BYTES, s16Buf.remaining())
        val s16L = s16Buf.short.toInt()
        val s16R = s16Buf.short.toInt()
        assertTrue(abs(s16L - (expectedL * 32_767.0)) <= 1.5)
        assertTrue(abs(s16R - (expectedR * 32_767.0)) <= 1.5)
    }

    /**
     * 测试场景：`F32LE` 音频流进入 [AudioEffectsProcessor] 施加 `+6 dB` 前置增益（峰值达 `~1.6 > 0 dBFS`）后进入宿主桥接量化器。
     * 触发操作：对 0.8f 恒定样本开启 `+6 dB` 均衡前置增益并检查浮点输出与最终量化输出。
     * 预期结果：浮点音效处理器完整保留 `> 1.0f` 的峰值余量而不提前硬削波；仅在下游 [FloatToPcm16BridgeAudioProcessor] 最终限幅至 `32767`。
     */
    @Test
    fun floatEffectsProcessor_preservesAboveZeroDbfsHeadroomUntilFinalQuantization() {
        val effects = AudioEffectsProcessor()
        val bridge = FloatToPcm16BridgeAudioProcessor()
        val fmt = AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT)
        effects.configure(fmt)
        bridge.configure(fmt)
        effects.flush(AudioProcessor.StreamMetadata.DEFAULT)
        bridge.flush(AudioProcessor.StreamMetadata.DEFAULT)
        effects.setEqualizer(EqualizerCurve(preAmp = 6.0f, bands = List(10) { 0f }))

        val inBuf = ByteBuffer.allocate(Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.8f).apply { flip() }
        effects.queueInput(inBuf)
        val floatOut = effects.output.order(ByteOrder.LITTLE_ENDIAN)
        val peakSample = floatOut.duplicate().order(ByteOrder.LITTLE_ENDIAN).float
        assertTrue("浮点音效链必须保留 > 1.0f 的峰值余量，实测=$peakSample", peakSample > 1.5f)

        bridge.queueInput(floatOut)
        val s16 = bridge.output.order(ByteOrder.LITTLE_ENDIAN).short
        assertEquals(Short.MAX_VALUE, s16)
    }

    /**
     * 测试场景：验证 [PluginAudioOutputPacer] 的开头 `encoderDelay` 裁剪、尾部 `encoderPadding` 裁剪与 1,000 块 44.1 kHz 累计样本时钟无漂移。
     * 触发操作：配置 10 帧延迟与 8 帧填充，连续喂入 44.1 kHz PCM 块并执行 EOS 排空。
     * 预期结果：准确裁掉前 10 帧与后 8 帧且保留精确样本值；1,000 块累计 PTS 与精确公式误差为 0 微秒。
     */
    @Test
    fun audioOutputPacer_trimsDelayAndPaddingAccuratelyAndPreventsTimestampDrift() {
        val pacer = PluginAudioOutputPacer()
        pacer.configure(
            sampleRateHz = 44_100,
            channelCount = 1,
            isFloat = false,
            encoderDelayFrames = 10,
            encoderPaddingFrames = 8,
        )
        // 写入 0..99 共 100 帧（单声道 S16LE），裁掉前 10 帧与后 8 帧后应恰好保留 10..91 共 82 帧
        val raw = ByteBuffer.allocate(100 * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 100) raw.putShort(i.toShort())
        val emitted = mutableListOf<Short>()
        val first = checkNotNull(pacer.acceptDecodedChunk(raw.array(), reportedPtsUs = 5_000L))
        assertEquals(5_000L, first.second)
        val b1 = ByteBuffer.wrap(first.first).order(ByteOrder.LITTLE_ENDIAN)
        while (b1.hasRemaining()) emitted += b1.short
        pacer.flushTrailingAtEndOfStream()?.let { tail ->
            val b2 = ByteBuffer.wrap(tail.first).order(ByteOrder.LITTLE_ENDIAN)
            while (b2.hasRemaining()) emitted += b2.short
        }
        assertEquals(82, emitted.size)
        assertEquals(10.toShort(), emitted.first())
        assertEquals(91.toShort(), emitted.last())

        // 1,000 块 44.1 kHz（每块 1024 帧，非整数微秒周期）无漂移校验
        pacer.configure(sampleRateHz = 44_100, channelCount = 2, isFloat = false)
        val chunk1024 = ByteArray(1024 * 2 * Short.SIZE_BYTES)
        var lastPts = 0L
        repeat(1_000) { idx ->
            val res = checkNotNull(pacer.acceptDecodedChunk(chunk1024, reportedPtsUs = 100_000L))
            val expectedPts = 100_000L + (idx.toLong() * 1024L * 1_000_000L) / 44_100L
            assertEquals("第 $idx 块 PTS 不得存在截断漂移", expectedPts, res.second)
            lastPts = res.second
        }
        assertTrue(lastPts > 23_000_000L)

        // 验证媒体信息面板对插件音频管线的格式化输出
        val lines =
            HybridDecodePolicy.formatDecoderPipelineLines(
                ActiveDecoderInfo(
                    audioDecoderName = "Plugin (Reference FLAC)",
                    audioIsFfmpeg = false,
                    audioOutputFloat = true,
                    audioStereoDownmixed = true,
                ),
            )
        assertNotNull(lines.firstOrNull { "Plugin (Reference FLAC)" in it && "32-bit Float PCM" in it && "ITU 立体声下混" in it })
    }

    /**
     * 测试场景：无插件或常规播放场景输入 `PCM_24BIT`（S24LE）、`PCM_32BIT`（S32LE）、`PCM_8BIT`（U8）、
     * `PCM_16BIT` 与 `PCM_FLOAT` 样本通过 [HostPcmNormalizationAudioProcessor]。
     * 触发操作：对各线性 PCM 编码调用 `configure` 与 `queueInput` 并校验输出浮点数值。
     * 预期结果：非常规线性 PCM 均被无损高精度规范化为 `ENCODING_PCM_FLOAT`（`S24LE` 最大正/负满刻度误差 `< 1e-6`），
     * `PCM_16BIT` 与 `PCM_FLOAT` 保持零拷贝透传；不支持的非法编码在 `HostProcessingAudioSink.configure`
     * 被包装为受检 [androidx.media3.exoplayer.audio.AudioSink.ConfigurationException] 而绝不抛出未捕获异常。
     */
    @Test
    fun pcmNormalization_handlesPcm24Pcm32Pcm8AndWrapsInvalidConfigAsCheckedException() {
        val normalizer = HostPcmNormalizationAudioProcessor()

        // 1) 44.1 kHz 单声道 PCM S24LE（精确对齐 P0 复现现场 encoding=21）
        val s24Out = normalizer.configure(AudioFormat(44_100, 1, C.ENCODING_PCM_24BIT))
        assertEquals(AudioFormat(44_100, 1, C.ENCODING_PCM_FLOAT), s24Out)
        normalizer.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val s24Bytes =
            byteArrayOf(
                0x00, 0x00, 0x40,
                0x00, 0x00, 0x80.toByte(),
                0x00, 0x00, 0x00,
            )
        normalizer.queueInput(ByteBuffer.wrap(s24Bytes).order(ByteOrder.LITTLE_ENDIAN))
        val out24 = normalizer.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(3 * Float.SIZE_BYTES, out24.remaining())
        assertEquals(0.5f, out24.float, 1e-6f)
        assertEquals(-1.0f, out24.float, 1e-6f)
        assertEquals(0.0f, out24.float, 1e-6f)

        // 2) PCM S32LE
        val s32Out = normalizer.configure(AudioFormat(48_000, 1, C.ENCODING_PCM_32BIT))
        assertEquals(AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT), s32Out)
        normalizer.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val s32Buf =
            ByteBuffer
                .allocate(2 * Int.SIZE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(1_073_741_824)
                .putInt(Int.MIN_VALUE)
                .apply { flip() }
        normalizer.queueInput(s32Buf)
        val out32 = normalizer.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0.5f, out32.float, 1e-6f)
        assertEquals(-1.0f, out32.float, 1e-6f)

        // 3) PCM U8（无符号 0..255，中点 128）
        val u8Out = normalizer.configure(AudioFormat(48_000, 1, C.ENCODING_PCM_8BIT))
        assertEquals(AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT), u8Out)
        normalizer.flush(AudioProcessor.StreamMetadata.DEFAULT)
        normalizer.queueInput(ByteBuffer.wrap(byteArrayOf(0, 128.toByte(), 192.toByte())))
        val out8 = normalizer.output.order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(-1.0f, out8.float, 1e-6f)
        assertEquals(0.0f, out8.float, 1e-6f)
        assertEquals(0.5f, out8.float, 1e-6f)

        // 4) S16LE 与 F32LE 零拷贝透传
        assertEquals(AudioFormat.NOT_SET, normalizer.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)))
        assertEquals(AudioFormat.NOT_SET, normalizer.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)))

        // 5) 非法 RAW 编码必须在 HostProcessingAudioSink.configure 中包装为受检 AudioSink.ConfigurationException
        val proxyDelegate =
            java.lang.reflect.Proxy.newProxyInstance(
                androidx.media3.exoplayer.audio.AudioSink::class.java.classLoader,
                arrayOf(androidx.media3.exoplayer.audio.AudioSink::class.java),
            ) { _, method, _ ->
                when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            } as androidx.media3.exoplayer.audio.AudioSink
        val sink =
            HostProcessingAudioSink(
                delegate = proxyDelegate,
                effectsProcessor = AudioEffectsProcessor(),
                downmixProcessor = HostStereoDownmixAudioProcessor(),
                floatBridgeProcessor = FloatToPcm16BridgeAudioProcessor(),
            )
        val unsupportedRaw =
            androidx.media3.common.Format
                .Builder()
                .setSampleMimeType(androidx.media3.common.MimeTypes.AUDIO_RAW)
                .setSampleRate(44_100)
                .setChannelCount(1)
                .setPcmEncoding(C.ENCODING_INVALID)
                .build()
        assertFalse(sink.supportsFormat(unsupportedRaw))
        var caughtChecked = false
        try {
            @Suppress("DEPRECATION")
            sink.configure(unsupportedRaw, 0, null)
        } catch (_: androidx.media3.exoplayer.audio.AudioSink.ConfigurationException) {
            caughtChecked = true
        }
        assertTrue("HostProcessingAudioSink.configure 必须将格式错误包装为受检 ConfigurationException", caughtChecked)
    }

    /**
     * 测试场景：通过 [HostProcessingAudioSink] 调用 `AudioSink` 的全部 Java `default` 方法与 `configure(AudioSink.AudioSinkConfig)`。
     * 触发操作：依次触发 `setPlayerId`、`setClock`、`getFormatOffloadSupport`、`getAudioCapabilities`、`setPreferredDevice`、
     * `setVirtualDeviceId`、`setOutputStreamOffsetUs`、`audioTrackBufferSizeUs`、`setOffloadMode`、`setOffloadDelayPadding`、
     * `setAudioOutputProvider` 以及针对 RAW Float PCM 与压缩直通格式的 `configure(AudioSinkConfig)`。
     * 预期结果：所有方法均准确透传到底层 `delegate`（不落入接口空默认实现且不引发 `configure` 相互递归），
     * 其中 RAW Float PCM 经宿主链转换为 16-bit PCM 并保留 `AudioSinkConfig` 扩展字段，压缩格式原样直通。
     */
    @Test
    @Suppress("DEPRECATION")
    fun hostProcessingAudioSink_forwardsAudioSinkJavaDefaultMethodsToDelegate() {
        val delegate = RecordingDelegateAudioSink()
        val sink =
            HostProcessingAudioSink(
                delegate = delegate,
                effectsProcessor = AudioEffectsProcessor(),
                downmixProcessor = HostStereoDownmixAudioProcessor(),
                floatBridgeProcessor = FloatToPcm16BridgeAudioProcessor(),
            )
        val playerId = PlayerId.UNSET
        val fakeClock = TestJvmClock()
        val sampleRate = 48_000
        val channels = 2
        val virtualDeviceId = 42
        val streamOffsetUs = 123_456L
        val offloadDelayFrames = 512
        val offloadPaddingFrames = 128
        val preferredBufferOverride = 4096
        val ac3Format =
            Format
                .Builder()
                .setSampleMimeType(MimeTypes.AUDIO_AC3)
                .setSampleRate(sampleRate)
                .setChannelCount(channels)
                .build()
        val rawFloatFormat =
            Format
                .Builder()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setSampleRate(sampleRate)
                .setChannelCount(channels)
                .setPcmEncoding(C.ENCODING_PCM_FLOAT)
                .build()
        val fakeProvider =
            Proxy.newProxyInstance(
                AudioOutputProvider::class.java.classLoader,
                arrayOf(AudioOutputProvider::class.java),
            ) { _, method, _ ->
                when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    else -> null
                }
            } as AudioOutputProvider

        sink.setPlayerId(playerId)
        sink.setClock(fakeClock)
        val offloadSupport = sink.getFormatOffloadSupport(ac3Format)
        assertEquals(null, sink.audioCapabilities)
        sink.setPreferredDevice(null)
        sink.setVirtualDeviceId(virtualDeviceId)
        sink.setOutputStreamOffsetUs(streamOffsetUs)
        val bufferSizeUs = sink.audioTrackBufferSizeUs
        sink.setOffloadMode(AudioSink.OFFLOAD_MODE_ENABLED_GAPLESS_NOT_REQUIRED)
        sink.setOffloadDelayPadding(offloadDelayFrames, offloadPaddingFrames)
        sink.setAudioOutputProvider(fakeProvider)

        assertEquals(1, delegate.setPlayerIdCallCount)
        assertSame(playerId, delegate.lastPlayerId)
        assertEquals(1, delegate.setClockCallCount)
        assertSame(fakeClock, delegate.lastClock)
        assertEquals(1, delegate.getFormatOffloadSupportCallCount)
        assertEquals(delegate.offloadSupport, offloadSupport)
        assertEquals(1, delegate.getAudioCapabilitiesCallCount)
        assertEquals(1, delegate.setPreferredDeviceCallCount)
        assertEquals(virtualDeviceId, delegate.lastVirtualDeviceId)
        assertEquals(streamOffsetUs, delegate.lastOutputStreamOffsetUs)
        assertEquals(delegate.bufferSizeUs, bufferSizeUs)
        assertEquals(AudioSink.OFFLOAD_MODE_ENABLED_GAPLESS_NOT_REQUIRED, delegate.lastOffloadMode)
        assertEquals(offloadDelayFrames, delegate.lastOffloadDelayFrames)
        assertEquals(offloadPaddingFrames, delegate.lastOffloadPaddingFrames)
        assertSame(fakeProvider, delegate.lastAudioOutputProvider)

        // 验证 configure(AudioSinkConfig) 正确走宿主链转 S16 并保留扩展元数据，且不递归调用三参数重载
        val periodId = MediaSource.MediaPeriodId("period_config")
        val rawConfig =
            AudioSink.AudioSinkConfig
                .Builder(rawFloatFormat)
                .setPreferredBufferSizeOverride(preferredBufferOverride)
                .setTimeline(Timeline.EMPTY)
                .setMediaPeriodId(periodId)
                .build()
        sink.configure(rawConfig)
        assertEquals(1, delegate.configureConfigCallCount)
        assertEquals(0, delegate.configureLegacyCallCount)
        val forwardedRawConfig = checkNotNull(delegate.lastAudioSinkConfig)
        assertEquals(C.ENCODING_PCM_16BIT, forwardedRawConfig.format.pcmEncoding)
        assertEquals(preferredBufferOverride, forwardedRawConfig.preferredBufferSizeOverride)
        assertSame(Timeline.EMPTY, forwardedRawConfig.timeline)
        assertEquals(periodId, forwardedRawConfig.mediaPeriodId)

        // 验证非 RAW 压缩直通格式直接原样透传 AudioSinkConfig
        val passthroughConfig = AudioSink.AudioSinkConfig.Builder(ac3Format).build()
        sink.configure(passthroughConfig)
        assertEquals(2, delegate.configureConfigCallCount)
        assertEquals(0, delegate.configureLegacyCallCount)
        assertEquals(MimeTypes.AUDIO_AC3, delegate.lastAudioSinkConfig?.format?.sampleMimeType)
    }

    /** 记录全部 `AudioSink`（含 Java `default` 方法）调用轨迹的纯 JVM 测试替身。 */
    @Suppress("TooManyFunctions") // 实现 Media3 AudioSink 接口以校验代理透传行为。
    private class RecordingDelegateAudioSink : AudioSink {
        val offloadSupport: AudioOffloadSupport =
            AudioOffloadSupport
                .Builder()
                .setIsFormatSupported(true)
                .setIsGaplessSupported(true)
                .build()
        val bufferSizeUs: Long = 98_765L

        var setPlayerIdCallCount = 0
        var lastPlayerId: PlayerId? = null
        var setClockCallCount = 0
        var lastClock: Clock? = null
        var getFormatOffloadSupportCallCount = 0
        var getAudioCapabilitiesCallCount = 0
        var setPreferredDeviceCallCount = 0
        var lastVirtualDeviceId = C.INDEX_UNSET
        var lastOutputStreamOffsetUs = C.TIME_UNSET
        var lastOffloadMode = AudioSink.OFFLOAD_MODE_DISABLED
        var lastOffloadDelayFrames = -1
        var lastOffloadPaddingFrames = -1
        var lastAudioOutputProvider: AudioOutputProvider? = null
        var configureLegacyCallCount = 0
        var configureConfigCallCount = 0
        var lastAudioSinkConfig: AudioSink.AudioSinkConfig? = null

        private var playbackParameters = PlaybackParameters.DEFAULT

        override fun setListener(listener: AudioSink.Listener) = Unit

        override fun setPlayerId(playerId: PlayerId?) {
            setPlayerIdCallCount++
            lastPlayerId = playerId
        }

        override fun setClock(clock: Clock) {
            setClockCallCount++
            lastClock = clock
        }

        override fun supportsFormat(format: Format): Boolean = true

        override fun getFormatSupport(format: Format): Int = AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY

        override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport {
            getFormatOffloadSupportCallCount++
            return offloadSupport
        }

        override fun getCurrentPositionUs(sourceEnded: Boolean): Long = AudioSink.CURRENT_POSITION_NOT_SET

        @Deprecated("Deprecated in Media3 AudioSink.")
        override fun configure(
            inputFormat: Format,
            specifiedBufferSize: Int,
            outputChannels: IntArray?,
        ) {
            configureLegacyCallCount++
        }

        override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
            configureConfigCallCount++
            lastAudioSinkConfig = audioSinkConfig
        }

        override fun play() = Unit

        override fun handleDiscontinuity() = Unit

        override fun handleBuffer(
            buffer: ByteBuffer,
            presentationTimeUs: Long,
            encodedAccessUnitCount: Int,
        ): Boolean = true

        override fun playToEndOfStream() = Unit

        override fun isEnded(): Boolean = false

        override fun hasPendingData(): Boolean = false

        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
            this.playbackParameters = playbackParameters
        }

        override fun getPlaybackParameters(): PlaybackParameters = playbackParameters

        override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) = Unit

        override fun getSkipSilenceEnabled(): Boolean = false

        override fun setAudioAttributes(audioAttributes: AudioAttributes) = Unit

        override fun getAudioAttributes(): AudioAttributes? = null

        override fun getAudioCapabilities(): AudioCapabilities? {
            getAudioCapabilitiesCallCount++
            return null
        }

        override fun setAudioSessionId(audioSessionId: Int) = Unit

        override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) = Unit

        override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) {
            setPreferredDeviceCallCount++
        }

        override fun setVirtualDeviceId(virtualDeviceId: Int) {
            lastVirtualDeviceId = virtualDeviceId
        }

        override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
            lastOutputStreamOffsetUs = outputStreamOffsetUs
        }

        override fun getAudioTrackBufferSizeUs(): Long = bufferSizeUs

        override fun enableTunnelingV21() = Unit

        override fun disableTunneling() = Unit

        override fun setOffloadMode(offloadMode: Int) {
            lastOffloadMode = offloadMode
        }

        override fun setOffloadDelayPadding(
            delayInFrames: Int,
            paddingInFrames: Int,
        ) {
            lastOffloadDelayFrames = delayInFrames
            lastOffloadPaddingFrames = paddingInFrames
        }

        override fun setAudioOutputProvider(audioOutputProvider: AudioOutputProvider) {
            lastAudioOutputProvider = audioOutputProvider
        }

        override fun setVolume(volume: Float) = Unit

        override fun pause() = Unit

        override fun flush() = Unit

        override fun reset() = Unit

        override fun release() = Unit
    }

    /** 纯 JVM 单测专用的轻量可控时钟替身。 */
    private class TestJvmClock : Clock {
        override fun currentTimeMillis(): Long = 1_000L

        override fun elapsedRealtime(): Long = 1_000L

        override fun uptimeMillis(): Long = 1_000L

        override fun nanoTime(): Long = 1_000_000L

        override fun createHandler(
            looper: Looper,
            callback: Handler.Callback?,
        ): HandlerWrapper = error("JVM 单测不创建 Handler")

        override fun onThreadBlocked() = Unit
    }
}
