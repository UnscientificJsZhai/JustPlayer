package com.unscientificjszhai.justplayer.player.ffmpeg

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证 FFmpeg 音频软解格式映射、extradata 拼接及 32-bit Float / ITU 立体声下混协商策略。 */
class FfmpegAudioCodecTest {
    /** 常见音频 MIME 类型应精确映射为对应的 FFmpeg 解码器名称。 */
    @Test
    fun audioCodecName_supportedMimes_returnsExpectedNames() {
        assertEquals("aac", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_AAC))
        assertEquals("mp3", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_MPEG))
        assertEquals("mp2", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_MPEG_L2))
        assertEquals("ac3", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_AC3))
        assertEquals("eac3", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_E_AC3))
        assertEquals("eac3", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_E_AC3_JOC))
        assertEquals("truehd", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_TRUEHD))
        assertEquals("dca", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_DTS))
        assertEquals("dca", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_DTS_HD))
        assertEquals("dca", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_DTS_EXPRESS))
        assertEquals("vorbis", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_VORBIS))
        assertEquals("opus", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_OPUS))
        assertEquals("flac", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_FLAC))
        assertEquals("alac", FfmpegLibrary.audioCodecName(MimeTypes.AUDIO_ALAC))
        assertNull(FfmpegLibrary.audioCodecName("audio/unknown-custom"))
        assertNull(FfmpegLibrary.audioCodecName(null))
    }

    /** 音频解码器对外展示名称应严格遵循 `FFmpeg (<codec>)` 格式。 */
    @Test
    fun formatAudioDecoderName_returnsStandardFormat() {
        assertEquals("FFmpeg (eac3)", FfmpegAudioDecoder.formatAudioDecoderName("eac3"))
        assertEquals("FFmpeg (truehd)", FfmpegAudioDecoder.formatAudioDecoderName("truehd"))
        assertEquals("FFmpeg (aac)", FfmpegAudioDecoder.formatAudioDecoderName("aac"))
    }

    /** 初始化数据列表为空时，所有音频格式的 extradata 构建结果均为 null。 */
    @Test
    fun buildAudioExtraData_emptyInitializationData_returnsNull() {
        assertNull(FfmpegAudioDecoder.buildAudioExtraData(MimeTypes.AUDIO_AAC, emptyList()))
        assertNull(FfmpegAudioDecoder.buildAudioExtraData(MimeTypes.AUDIO_AC3, emptyList()))
        assertNull(FfmpegAudioDecoder.buildAudioExtraData(MimeTypes.AUDIO_E_AC3, emptyList()))
        assertNull(FfmpegAudioDecoder.buildAudioExtraData(MimeTypes.AUDIO_DTS, emptyList()))
        assertNull(FfmpegAudioDecoder.buildAudioExtraData(MimeTypes.AUDIO_TRUEHD, emptyList()))
    }

    /** AAC、Opus、ALAC 与 FLAC 仅保留首个初始化头段作为 FFmpeg extradata。 */
    @Test
    fun buildAudioExtraData_singleHeadFormats_takesFirstElement() {
        val head = byteArrayOf(0x11, 0x90.toByte())
        val extra = byteArrayOf(0x00, 0x00, 0x00, 0x01)
        val formats = listOf(MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_OPUS, MimeTypes.AUDIO_ALAC, MimeTypes.AUDIO_FLAC)

        formats.forEach { mime ->
            val result = FfmpegAudioDecoder.buildAudioExtraData(mime, listOf(head, extra))
            assertArrayEquals("格式 $mime 应只取首段配置数据", head, result)
        }
    }

    /** AC-3、E-AC-3、DTS 与 TrueHD 在存在单段或多段配置数据时应保持原样或顺序拼接。 */
    @Test
    fun buildAudioExtraData_dolbyAndDtsFormats_preservesOrConcatenates() {
        val part1 = byteArrayOf(0x01, 0x02)
        val part2 = byteArrayOf(0x03, 0x04, 0x05)
        val expectedConcat = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)
        val formats = listOf(MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_TRUEHD)

        formats.forEach { mime ->
            assertArrayEquals(part1, FfmpegAudioDecoder.buildAudioExtraData(mime, listOf(part1)))
            assertArrayEquals(expectedConcat, FfmpegAudioDecoder.buildAudioExtraData(mime, listOf(part1, part2)))
        }
    }

    /** Vorbis 仅传入单段已打包数据时应原样返回。 */
    @Test
    fun buildAudioExtraData_vorbisSinglePacket_returnsDirectly() {
        val prepacked = byteArrayOf(0x02, 0x01, 0x01, 0x10, 0x20, 0x30)
        assertArrayEquals(prepacked, FfmpegAudioDecoder.buildAudioExtraData(MimeTypes.AUDIO_VORBIS, listOf(prepacked)))
    }

    /** Vorbis 传入 Media3 两段头部（识别头 + 设置头）时应插入最小注释头并按 Xiph lacing 打包。 */
    @Test
    fun buildAudioExtraData_vorbisTwoHeaders_packsWithMinimalCommentHeader() {
        val idHeader = ByteArray(30) { index -> (index + 1).toByte() }
        val setupHeader = ByteArray(40) { index -> (index + 100).toByte() }

        val packed = FfmpegAudioDecoder.buildAudioExtraData(MimeTypes.AUDIO_VORBIS, listOf(idHeader, setupHeader))
        assertNotNull(packed)
        val bytes = checkNotNull(packed)
        // [0x02, idSize(30), commentSize(16), idHeader(30), commentHeader(16), setupHeader(40)]
        assertEquals(0x02.toByte(), bytes[0])
        assertEquals(30.toByte(), bytes[1])
        assertEquals(16.toByte(), bytes[2])
        assertArrayEquals(idHeader, bytes.copyOfRange(3, 33))
        assertEquals(0x03.toByte(), bytes[33])
        assertEquals("vorbis", String(bytes.copyOfRange(34, 40), Charsets.US_ASCII))
        assertArrayEquals(setupHeader, bytes.copyOfRange(49, 89))
        assertEquals(89, bytes.size)
    }

    /** Vorbis 头部长度超过 255 字节时应按 Xiph lacing 规则输出多个 0xFF 续延字节。 */
    @Test
    fun buildAudioExtraData_vorbisLargeHeader_encodesMultiByteXiphLacing() {
        val largeIdHeader = ByteArray(300) { 0x5A }
        val customComment = ByteArray(255) { 0x33 }
        val setupHeader = byteArrayOf(0x05, 0x76, 0x6F, 0x72)

        val packed =
            FfmpegAudioDecoder.buildAudioExtraData(
                MimeTypes.AUDIO_VORBIS,
                listOf(largeIdHeader, customComment, setupHeader),
            )
        assertNotNull(packed)
        val bytes = checkNotNull(packed)
        // 300 = 255 + 45；255 = 255 + 0
        assertEquals(0x02.toByte(), bytes[0])
        assertEquals(0xFF.toByte(), bytes[1])
        assertEquals(45.toByte(), bytes[2])
        assertEquals(0xFF.toByte(), bytes[3])
        assertEquals(0.toByte(), bytes[4])
        assertArrayEquals(largeIdHeader, bytes.copyOfRange(5, 305))
        assertArrayEquals(customComment, bytes.copyOfRange(305, 560))
        assertArrayEquals(setupHeader, bytes.copyOfRange(560, 564))
    }

    /** 音频槽支持 32-bit Float 时，立体声源优先协商输出 `ENCODING_PCM_FLOAT`。 */
    @Test
    fun resolveAudioOutputPlan_stereoFloatSupported_prefersFloatPcm() {
        val plan =
            resolveAudioOutputPlan(
                sourceChannelCount = 2,
                sourceSampleRate = 48_000,
                forceStereoDownmix = false,
                sinkSupports = { channels, _, encoding ->
                    channels == 2 && (encoding == C.ENCODING_PCM_FLOAT || encoding == C.ENCODING_PCM_16BIT)
                },
            )
        assertEquals(FfmpegAudioOutputPlan(2, 48_000, C.ENCODING_PCM_FLOAT, downmixToStereo = false), plan)
        assertTrue(checkNotNull(plan).outputFloat)
    }

    /** 音频槽仅支持 16-bit PCM 时应平滑回退 `ENCODING_PCM_16BIT`。 */
    @Test
    fun resolveAudioOutputPlan_floatUnsupported_fallsBackTo16BitPcm() {
        val plan =
            resolveAudioOutputPlan(
                sourceChannelCount = 2,
                sourceSampleRate = 44_100,
                forceStereoDownmix = false,
                sinkSupports = { channels, _, encoding -> channels == 2 && encoding == C.ENCODING_PCM_16BIT },
            )
        assertEquals(FfmpegAudioOutputPlan(2, 44_100, C.ENCODING_PCM_16BIT, downmixToStereo = false), plan)
        assertFalse(checkNotNull(plan).outputFloat)
    }

    /** 未开启强制下混且设备支持 5.1 声道 Float 时保留 6 声道 Float 输出。 */
    @Test
    fun resolveAudioOutputPlan_multiChannelSupportedBySink_preservesChannels() {
        val plan =
            resolveAudioOutputPlan(
                sourceChannelCount = 6,
                sourceSampleRate = 48_000,
                forceStereoDownmix = false,
                sinkSupports = { channels, _, encoding -> channels == 6 && encoding == C.ENCODING_PCM_FLOAT },
            )
        assertEquals(FfmpegAudioOutputPlan(6, 48_000, C.ENCODING_PCM_FLOAT, downmixToStereo = false), plan)
    }

    /** 未开启强制下混但设备不支持 5.1 声道时，自动回退为立体声下混并优先选择 Float PCM。 */
    @Test
    fun resolveAudioOutputPlan_multiChannelUnsupportedBySink_downmixesToStereoFloat() {
        val plan =
            resolveAudioOutputPlan(
                sourceChannelCount = 6,
                sourceSampleRate = 48_000,
                forceStereoDownmix = false,
                sinkSupports = { channels, _, encoding -> channels == 2 && encoding == C.ENCODING_PCM_FLOAT },
            )
        assertEquals(FfmpegAudioOutputPlan(2, 48_000, C.ENCODING_PCM_FLOAT, downmixToStereo = true), plan)
    }

    /** 开启强制立体声下混时，即使设备支持 7.1 声道也强制输出立体声并标记下混。 */
    @Test
    fun resolveAudioOutputPlan_forceStereoDownmixEnabled_forcesStereoForMultiChannel() {
        val plan =
            resolveAudioOutputPlan(
                sourceChannelCount = 8,
                sourceSampleRate = 96_000,
                forceStereoDownmix = true,
                sinkSupports = { _, _, encoding -> encoding == C.ENCODING_PCM_FLOAT || encoding == C.ENCODING_PCM_16BIT },
            )
        assertEquals(FfmpegAudioOutputPlan(2, 96_000, C.ENCODING_PCM_FLOAT, downmixToStereo = true), plan)
    }

    /** 开启强制立体声下混对单声道源不触发下混，保持单声道输出。 */
    @Test
    fun resolveAudioOutputPlan_forceStereoDownmixOnMono_keepsMono() {
        val plan =
            resolveAudioOutputPlan(
                sourceChannelCount = 1,
                sourceSampleRate = 48_000,
                forceStereoDownmix = true,
                sinkSupports = { channels, _, encoding -> channels == 1 && encoding == C.ENCODING_PCM_FLOAT },
            )
        assertEquals(FfmpegAudioOutputPlan(1, 48_000, C.ENCODING_PCM_FLOAT, downmixToStereo = false), plan)
    }

    /** 超过 8 声道的非常规音轨始终触发立体声下混以适配 Android AudioTrack 上限。 */
    @Test
    fun resolveAudioOutputPlan_moreThanEightChannels_forcesStereoDownmix() {
        val plan =
            resolveAudioOutputPlan(
                sourceChannelCount = 10,
                sourceSampleRate = 48_000,
                forceStereoDownmix = false,
                sinkSupports = { _, _, encoding -> encoding == C.ENCODING_PCM_16BIT },
            )
        assertEquals(FfmpegAudioOutputPlan(2, 48_000, C.ENCODING_PCM_16BIT, downmixToStereo = true), plan)
    }

    /** 轨道元数据缺少声道与采样率时应使用默认 2 声道 / 48 kHz 进行探测，且全不支持时返回空。 */
    @Test
    fun resolveAudioOutputPlan_unsetMetadataAndUnsupportedSink_handlesGracefully() {
        val defaulted =
            resolveAudioOutputPlan(
                sourceChannelCount = Format.NO_VALUE,
                sourceSampleRate = Format.NO_VALUE,
                forceStereoDownmix = false,
                sinkSupports = { channels, rate, encoding ->
                    channels == 2 && rate == 48_000 && encoding == C.ENCODING_PCM_FLOAT
                },
            )
        assertEquals(FfmpegAudioOutputPlan(2, 48_000, C.ENCODING_PCM_FLOAT, downmixToStereo = false), defaulted)

        val unsupported =
            resolveAudioOutputPlan(
                sourceChannelCount = 6,
                sourceSampleRate = 48_000,
                forceStereoDownmix = false,
                sinkSupports = { _, _, _ -> false },
            )
        assertNull(unsupported)
    }

    /** 初始输出声道推导应与重采样下混规则完全一致。 */
    @Test
    fun resolveInitialChannelCount_matchesDownmixPolicy() {
        assertEquals(1, FfmpegAudioDecoder.resolveInitialChannelCount(1, downmixToStereo = true))
        assertEquals(2, FfmpegAudioDecoder.resolveInitialChannelCount(2, downmixToStereo = true))
        assertEquals(6, FfmpegAudioDecoder.resolveInitialChannelCount(6, downmixToStereo = false))
        assertEquals(2, FfmpegAudioDecoder.resolveInitialChannelCount(6, downmixToStereo = true))
        assertEquals(2, FfmpegAudioDecoder.resolveInitialChannelCount(12, downmixToStereo = false))
        assertEquals(2, FfmpegAudioDecoder.resolveInitialChannelCount(Format.NO_VALUE, downmixToStereo = false))
    }

    /** 非 EOS 空音频包必须直接跳过，防止误发 drain 使解码器永久进入 EOF；EOS 空包和有效包则应送入原生层。 */
    @Test
    fun shouldSkipEmptyAudioInput_skipsOnlyNonEosEmptyPackets() {
        assertTrue(FfmpegAudioDecoder.shouldSkipEmptyAudioInput(inputSize = 0, isEndOfStream = false))
        assertTrue(FfmpegAudioDecoder.shouldSkipEmptyAudioInput(inputSize = -1, isEndOfStream = false))
        assertFalse(FfmpegAudioDecoder.shouldSkipEmptyAudioInput(inputSize = 0, isEndOfStream = true))
        assertFalse(FfmpegAudioDecoder.shouldSkipEmptyAudioInput(inputSize = 128, isEndOfStream = false))
    }

    /** 原生层未回填浮点标识（负值哨兵）时应保留当前 Float/16-bit 编码，不被误覆盖为 16-bit。 */
    @Test
    fun resolveReportedPcmEncoding_preservesCurrentWhenUnsetAndUpdatesWhenReported() {
        assertEquals(C.ENCODING_PCM_FLOAT, FfmpegAudioDecoder.resolveReportedPcmEncoding(-1, C.ENCODING_PCM_FLOAT))
        assertEquals(C.ENCODING_PCM_16BIT, FfmpegAudioDecoder.resolveReportedPcmEncoding(-1, C.ENCODING_PCM_16BIT))
        assertEquals(C.ENCODING_PCM_FLOAT, FfmpegAudioDecoder.resolveReportedPcmEncoding(1, C.ENCODING_PCM_16BIT))
        assertEquals(C.ENCODING_PCM_16BIT, FfmpegAudioDecoder.resolveReportedPcmEncoding(0, C.ENCODING_PCM_FLOAT))
    }

    /** 下游音频槽禁用浮点直出以启用均衡器和软件倍速时，Float 返回转码支持应直接协商为 16-bit PCM。 */
    @Test
    fun isSinkSupportAcceptedForEncoding_rejectsTranscodedFloatSoPcm16PreservesProcessorChain() {
        assertTrue(isSinkSupportAcceptedForEncoding(C.ENCODING_PCM_FLOAT, AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY))
        assertFalse(isSinkSupportAcceptedForEncoding(C.ENCODING_PCM_FLOAT, AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING))
        assertFalse(isSinkSupportAcceptedForEncoding(C.ENCODING_PCM_FLOAT, AudioSink.SINK_FORMAT_UNSUPPORTED))
        assertTrue(isSinkSupportAcceptedForEncoding(C.ENCODING_PCM_16BIT, AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY))
        assertTrue(isSinkSupportAcceptedForEncoding(C.ENCODING_PCM_16BIT, AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING))
        assertFalse(isSinkSupportAcceptedForEncoding(C.ENCODING_PCM_16BIT, AudioSink.SINK_FORMAT_UNSUPPORTED))

        val plan =
            resolveAudioOutputPlan(
                sourceChannelCount = 2,
                sourceSampleRate = 48_000,
                forceStereoDownmix = false,
                sinkSupports = { _, _, encoding ->
                    val simulatedSupport =
                        if (encoding == C.ENCODING_PCM_FLOAT) {
                            AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING
                        } else {
                            AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                        }
                    isSinkSupportAcceptedForEncoding(encoding, simulatedSupport)
                },
            )
        assertEquals(FfmpegAudioOutputPlan(2, 48_000, C.ENCODING_PCM_16BIT, downmixToStereo = false), plan)
        assertFalse(checkNotNull(plan).outputFloat)
    }
}
