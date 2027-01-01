package com.unscientificjszhai.justplayer.player.ffmpeg

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.player.engine.DownmixAwareMediaCodecAudioRenderer
import com.unscientificjszhai.justplayer.player.engine.FallbackSystemVideoMediaCodecSelector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 验证 Android 运行时加载的精简版 FFmpeg 原生动态库已彻底移除专利/商业专有软件解码器，
 * 同时保留免版税及无有效专利的软件解码器，并确认上下游混合路由选择器自动适配裁剪结果。
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class FfmpegLibraryTrimmedDecodersTest {
    /**
     * 测试场景：应用在 Android 设备上加载内置 `libavcodec.so` 与 JNI 桥接库后查询保留列表中的解码器。
     * 触发操作：依次调用 [FfmpegLibrary.isAvailable] 与 [FfmpegLibrary.hasDecoder] 检查 22 项保留解码器。
     * 预期结果：原生库加载成功，AV1 (`libdav1d`)、VP8/VP9、MJPEG、FLAC、ALAC、Opus、Vorbis、MP3 及全部 PCM 解码器均返回可用。
     */
    @Test
    fun retainedRoyaltyFreeDecoders_loadedInNativeLibrary_allReportAvailable() {
        assertTrue("FFmpeg 原生库应成功加载", FfmpegLibrary.isAvailable())
        assertTrue("FFmpeg 版本号不应为空", FfmpegLibrary.version().isNotBlank())

        val retainedDecoders =
            listOf(
                "vp8",
                "vp9",
                "libdav1d",
                "mjpeg",
                "flac",
                "alac",
                "opus",
                "vorbis",
                "mp3",
                "mp3float",
                "pcm_s16le",
                "pcm_s16be",
                "pcm_s24le",
                "pcm_s24be",
                "pcm_s32le",
                "pcm_s32be",
                "pcm_f32le",
                "pcm_f32be",
                "pcm_f64le",
                "pcm_u8",
                "pcm_mulaw",
                "pcm_alaw",
            )
        retainedDecoders.forEach { codecName ->
            assertTrue("保留解码器 $codecName 必须在运行时可用", FfmpegLibrary.hasDecoder(codecName))
        }
    }

    /**
     * 测试场景：应用加载裁剪后的 `libavcodec.so` 后查询全部 21 项已移除的专利池及商业专有软件解码器。
     * 触发操作：依次调用 [FfmpegLibrary.hasDecoder]、[FfmpegLibrary.supportsVideoMime] 与 [FfmpegLibrary.supportsAudioMime]。
     * 预期结果：AVC/H.264、HEVC、MPEG-1/2/4、VC-1/WMV3、DNxHD、ProRes、AAC、AC-3/E-AC-3、DTS、TrueHD/MLP、MP2、AMR 全部返回不可用。
     */
    @Test
    fun trimmedPatentDecoders_queriedInNativeLibrary_allReportUnavailable() {
        val trimmedDecoders =
            listOf(
                "h264",
                "hevc",
                "mpeg4",
                "mpeg2video",
                "mpeg1video",
                "msmpeg4v2",
                "msmpeg4v3",
                "vc1",
                "wmv3",
                "dnxhd",
                "prores",
                "aac",
                "aac_latm",
                "ac3",
                "eac3",
                "dca",
                "truehd",
                "mlp",
                "mp2",
                "amrnb",
                "amrwb",
            )
        trimmedDecoders.forEach { codecName ->
            assertFalse("已裁剪专利解码器 $codecName 不得存在于内置 libavcodec.so", FfmpegLibrary.hasDecoder(codecName))
        }

        assertFalse(FfmpegLibrary.supportsVideoMime(MimeTypes.VIDEO_H264))
        assertFalse(FfmpegLibrary.supportsVideoMime(MimeTypes.VIDEO_H265))
        assertFalse(FfmpegLibrary.supportsVideoMime(MimeTypes.VIDEO_MP4V))
        assertFalse(FfmpegLibrary.supportsVideoMime(MimeTypes.VIDEO_VC1))
        assertTrue(FfmpegLibrary.supportsVideoMime(MimeTypes.VIDEO_AV1))
        assertTrue(FfmpegLibrary.supportsVideoMime(MimeTypes.VIDEO_VP9))

        assertFalse(FfmpegLibrary.supportsAudioMime(MimeTypes.AUDIO_AAC))
        assertFalse(FfmpegLibrary.supportsAudioMime(MimeTypes.AUDIO_AC3))
        assertFalse(FfmpegLibrary.supportsAudioMime(MimeTypes.AUDIO_E_AC3))
        assertFalse(FfmpegLibrary.supportsAudioMime(MimeTypes.AUDIO_DTS))
        assertFalse(FfmpegLibrary.supportsAudioMime(MimeTypes.AUDIO_TRUEHD))
        assertTrue(FfmpegLibrary.supportsAudioMime(MimeTypes.AUDIO_FLAC))
        assertTrue(FfmpegLibrary.supportsAudioMime(MimeTypes.AUDIO_OPUS))
    }

    /**
     * 测试场景：内置 H.264/HEVC/AAC/E-AC-3 软件解码器被裁剪后，视频系统兜底选择器与音频多声道让位器按真实原生能力路由。
     * 触发操作：使用默认绑定 [FfmpegLibrary] 的 [FallbackSystemVideoMediaCodecSelector.acceptsCodec] 与
     * [DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg] 评估已裁剪和保留格式。
     * 预期结果：H.264/HEVC 自动放行系统软解兜底而 AV1 仍由内置 `libdav1d` 独占；多声道 AAC/E-AC-3 保留在系统解码器而不误让位给 FFmpeg，多声道 FLAC 继续让位给 FFmpeg 下混。
     */
    @Test
    fun hybridRoutingSelectors_withTrimmedNativeLibrary_fallbackToSystemForTrimmedFormats() {
        assertTrue(
            FallbackSystemVideoMediaCodecSelector.acceptsCodec(
                mimeType = MimeTypes.VIDEO_H264,
                decoderName = "c2.android.avc.decoder",
                hardwareAccelerated = false,
                softwareOnly = true,
                allowHardware = false,
            ),
        )
        assertTrue(
            FallbackSystemVideoMediaCodecSelector.acceptsCodec(
                mimeType = MimeTypes.VIDEO_H265,
                decoderName = "c2.android.hevc.decoder",
                hardwareAccelerated = false,
                softwareOnly = true,
                allowHardware = false,
            ),
        )
        assertFalse(
            FallbackSystemVideoMediaCodecSelector.acceptsCodec(
                mimeType = MimeTypes.VIDEO_AV1,
                decoderName = "c2.android.av1.decoder",
                hardwareAccelerated = false,
                softwareOnly = true,
                allowHardware = true,
            ),
        )

        assertFalse(
            DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg(
                sampleMimeType = MimeTypes.AUDIO_AAC,
                channelCount = 6,
                yieldMultiChannelToFfmpeg = true,
            ),
        )
        assertFalse(
            DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg(
                sampleMimeType = MimeTypes.AUDIO_E_AC3,
                channelCount = 6,
                yieldMultiChannelToFfmpeg = true,
            ),
        )
        assertTrue(
            DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg(
                sampleMimeType = MimeTypes.AUDIO_FLAC,
                channelCount = 6,
                yieldMultiChannelToFfmpeg = true,
            ),
        )
    }
}
