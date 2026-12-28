package com.unscientificjszhai.justplayer.player.engine

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.RendererCapabilities
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证混合渲染器路由优先级矩阵、真硬件筛选、高规格让位、多声道下混让位、静默退避与冷门容器探针。 */
@OptIn(UnstableApi::class)
class HybridRenderersRoutingTest {
    /** 在模拟器和真机上选择暂停后端时，仅模拟器的 10 位 AV1 应绕开系统离屏解码优先路径。 */
    @Test
    fun pausedFrame_prefersFfmpegOnlyForTenBitAv1OnEmulator() {
        val av1 = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_AV1)
        val tenBit = av1.setCodecs("av01.0.04M.10").build()
        val eightBit = av1.setCodecs("av01.0.04M.08").build()
        val vp9 = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_VP9).setCodecs("vp09.02.10.10").build()

        assertTrue(preferFfmpegForPausedFrame(tenBit, "ranchu"))
        assertTrue(preferFfmpegForPausedFrame(tenBit, "goldfish"))
        assertFalse(preferFfmpegForPausedFrame(tenBit, "caiman"))
        assertFalse(preferFfmpegForPausedFrame(eightBit, "ranchu"))
        assertFalse(preferFfmpegForPausedFrame(vp9, "ranchu"))
        assertFalse(preferFfmpegForPausedFrame(null, "ranchu"))
    }

    /** 验证硬件优先与软件解码及音频偏好组合下的 Media3 扩展渲染器模式决策矩阵。 */
    @Test
    fun resolveExtensionRendererMode_followsHybridRoutingMatrix() {
        val defaultHw = ExoFfmpegOptionsMapper.map(AppSettings(), isLan = false, hdrDisplay = false)
        assertEquals(
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
            HybridRenderersFactory.resolveExtensionRendererMode(defaultHw),
        )

        val hwPreferFfmpegAudio =
            ExoFfmpegOptionsMapper.map(
                AppSettings(advanced = AdvancedPlaybackSettings(preferFfmpegAudio = true)),
                isLan = false,
                hdrDisplay = false,
            )
        assertEquals(
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER,
            HybridRenderersFactory.resolveExtensionRendererMode(hwPreferFfmpegAudio),
        )

        val softwareOnly =
            ExoFfmpegOptionsMapper.map(
                AppSettings(playback = PlaybackSettings(decodeMode = VideoDecodeMode.SOFTWARE_ONLY)),
                isLan = false,
                hdrDisplay = false,
            )
        assertEquals(
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER,
            HybridRenderersFactory.resolveExtensionRendererMode(softwareOnly),
        )

        val fallbackSoft =
            ExoFfmpegOptionsMapper.map(
                AppSettings(),
                isLan = false,
                hdrDisplay = true,
                hdrContent = true,
                sessionVideoFallbackActive = true,
            )
        assertEquals(
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER,
            HybridRenderersFactory.resolveExtensionRendererMode(fallbackSoft),
        )
    }

    /** 验证音频扩展渲染器按 PREFER 插首位、ON 插末尾、OFF 不注入的 Media3 队列索引契约。 */
    @Test
    fun resolveAudioExtensionInsertIndex_matchesMedia3Contract() {
        assertEquals(
            0,
            HybridRenderersFactory.resolveAudioExtensionInsertIndex(
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER,
                currentCount = 1,
            ),
        )
        assertEquals(
            1,
            HybridRenderersFactory.resolveAudioExtensionInsertIndex(
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
                currentCount = 1,
            ),
        )
        assertNull(
            HybridRenderersFactory.resolveAudioExtensionInsertIndex(
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF,
                currentCount = 1,
            ),
        )
    }

    /** 验证真硬件解码器选择器严格保留 SoC 硬件芯片，并过滤系统软件解码与模拟器虚拟解码器。 */
    @Test
    fun hardwareOnlySelector_acceptsRealSocCodecsAndRejectsSoftwareAndEmulatorCodecs() {
        assertTrue(
            HardwareOnlyMediaCodecSelector.isRealHardwareCodec(
                name = "c2.qti.hevc.decoder",
                hardwareAccelerated = true,
                softwareOnly = false,
            ),
        )
        assertTrue(
            HardwareOnlyMediaCodecSelector.isRealHardwareCodec(
                name = "c2.mtk.av1.decoder",
                hardwareAccelerated = true,
                softwareOnly = false,
            ),
        )
        assertFalse(
            HardwareOnlyMediaCodecSelector.isRealHardwareCodec(
                name = "c2.android.avc.decoder",
                hardwareAccelerated = true,
                softwareOnly = false,
            ),
        )
        assertFalse(
            HardwareOnlyMediaCodecSelector.isRealHardwareCodec(
                name = "OMX.google.h264.decoder",
                hardwareAccelerated = true,
                softwareOnly = false,
            ),
        )
        assertFalse(
            HardwareOnlyMediaCodecSelector.isRealHardwareCodec(
                name = "c2.goldfish.h264.decoder",
                hardwareAccelerated = true,
                softwareOnly = false,
            ),
        )
        assertFalse(
            HardwareOnlyMediaCodecSelector.isRealHardwareCodec(
                name = "OMX.ranchu.hevc.decoder",
                hardwareAccelerated = true,
                softwareOnly = false,
            ),
        )
        assertFalse(
            HardwareOnlyMediaCodecSelector.isRealHardwareCodec(
                name = "c2.qti.avc.decoder",
                hardwareAccelerated = true,
                softwareOnly = true,
            ),
        )
        assertFalse(
            HardwareOnlyMediaCodecSelector.isRealHardwareCodec(
                name = "c2.qti.avc.decoder",
                hardwareAccelerated = false,
                softwareOnly = false,
            ),
        )
    }

    /** 验证硬件视频渲染器对超出能力的 Profile 返回 FORMAT_UNSUPPORTED_SUBTYPE，防止抢占软解轨道。 */
    @Test
    fun downgradeUnsupportedHardwareProfile_convertsExceedsCapabilitiesToUnsupportedSubtype() {
        val exceedsWithFlags =
            RendererCapabilities.create(
                C.FORMAT_EXCEEDS_CAPABILITIES,
                RendererCapabilities.ADAPTIVE_SEAMLESS,
                RendererCapabilities.TUNNELING_NOT_SUPPORTED,
            )
        val downgraded = AudioDelayMediaCodecVideoRenderer.downgradeUnsupportedHardwareProfile(exceedsWithFlags)
        assertEquals(C.FORMAT_UNSUPPORTED_SUBTYPE, RendererCapabilities.getFormatSupport(downgraded))

        val handled =
            RendererCapabilities.create(
                C.FORMAT_HANDLED,
                RendererCapabilities.ADAPTIVE_SEAMLESS,
                RendererCapabilities.TUNNELING_NOT_SUPPORTED,
            )
        assertEquals(handled, AudioDelayMediaCodecVideoRenderer.downgradeUnsupportedHardwareProfile(handled))

        val unsupportedType = RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        assertEquals(unsupportedType, AudioDelayMediaCodecVideoRenderer.downgradeUnsupportedHardwareProfile(unsupportedType))
    }

    /** 验证多声道下混开启时仅对超过双声道且 FFmpeg 支持的音轨让位，保留双声道系统解码与未知编码安全兜底。 */
    @Test
    fun downmixAwareAudioRenderer_yieldsOnlyMultiChannelFfmpegSupportedTracks() {
        val ffmpegSupported = { mime: String? -> mime in setOf(MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_FLAC) }

        assertTrue(
            DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg(
                sampleMimeType = MimeTypes.AUDIO_E_AC3,
                channelCount = 6,
                yieldMultiChannelToFfmpeg = true,
                ffmpegSupportsAudioMime = ffmpegSupported,
            ),
        )
        assertTrue(
            DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg(
                sampleMimeType = MimeTypes.AUDIO_FLAC,
                channelCount = 8,
                yieldMultiChannelToFfmpeg = true,
                ffmpegSupportsAudioMime = ffmpegSupported,
            ),
        )
        assertFalse(
            DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg(
                sampleMimeType = MimeTypes.AUDIO_AAC,
                channelCount = 2,
                yieldMultiChannelToFfmpeg = true,
                ffmpegSupportsAudioMime = ffmpegSupported,
            ),
        )
        assertFalse(
            DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg(
                sampleMimeType = MimeTypes.AUDIO_AAC,
                channelCount = Format.NO_VALUE,
                yieldMultiChannelToFfmpeg = true,
                ffmpegSupportsAudioMime = ffmpegSupported,
            ),
        )
        assertFalse(
            DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg(
                sampleMimeType = MimeTypes.AUDIO_E_AC3,
                channelCount = 6,
                yieldMultiChannelToFfmpeg = false,
                ffmpegSupportsAudioMime = ffmpegSupported,
            ),
        )
        assertFalse(
            DownmixAwareMediaCodecAudioRenderer.shouldYieldToFfmpeg(
                sampleMimeType = MimeTypes.AUDIO_RAW,
                channelCount = 6,
                yieldMultiChannelToFfmpeg = true,
                ffmpegSupportsAudioMime = ffmpegSupported,
            ),
        )
    }

    /** 验证运行期静默软解热回退仅在硬件优先模式首次捕获硬件视频解码失败时触发。 */
    @Test
    fun silentVideoFallback_triggersOnceForHardwareVideoDecoderErrorsInHardwarePreferMode() {
        val fallbackCodes =
            listOf(
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            )
        fallbackCodes.forEach { code ->
            assertTrue(
                HybridDecodePolicy.shouldTriggerSilentVideoFallback(
                    effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                    alreadyFallbackActive = false,
                    isRendererError = true,
                    isVideoRenderer = true,
                    isFfmpegRenderer = false,
                    errorCode = code,
                ),
            )
        }

        // 软件模式、已触发回退、非渲染器异常、音频轨异常、FFmpeg 自身异常及网络 IO 错误均不得重复触发回退。
        assertFalse(
            HybridDecodePolicy.shouldTriggerSilentVideoFallback(
                effectiveMode = VideoDecodeMode.SOFTWARE_ONLY,
                alreadyFallbackActive = false,
                isRendererError = true,
                isVideoRenderer = true,
                isFfmpegRenderer = false,
                errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            ),
        )
        assertFalse(
            HybridDecodePolicy.shouldTriggerSilentVideoFallback(
                effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                alreadyFallbackActive = true,
                isRendererError = true,
                isVideoRenderer = true,
                isFfmpegRenderer = false,
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            ),
        )
        assertFalse(
            HybridDecodePolicy.shouldTriggerSilentVideoFallback(
                effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                alreadyFallbackActive = false,
                isRendererError = false,
                isVideoRenderer = true,
                isFfmpegRenderer = false,
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            ),
        )
        assertFalse(
            HybridDecodePolicy.shouldTriggerSilentVideoFallback(
                effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                alreadyFallbackActive = false,
                isRendererError = true,
                isVideoRenderer = false,
                isFfmpegRenderer = false,
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            ),
        )
        assertFalse(
            HybridDecodePolicy.shouldTriggerSilentVideoFallback(
                effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                alreadyFallbackActive = false,
                isRendererError = true,
                isVideoRenderer = true,
                isFfmpegRenderer = true,
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            ),
        )
        assertFalse(
            HybridDecodePolicy.shouldTriggerSilentVideoFallback(
                effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                alreadyFallbackActive = false,
                isRendererError = true,
                isVideoRenderer = true,
                isFfmpegRenderer = false,
                errorCode = PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            ),
        )
    }

    /** 验证解码器名称分类、渲染路径解析、音频下混检测与媒体信息管线明细文本拼装。 */
    @Test
    fun decoderInfoClassificationAndPipelineFormatting_coverHardwareAndSoftwarePaths() {
        assertTrue(HybridDecodePolicy.isHardwareVideoDecoderName("c2.qti.hevc.decoder"))
        assertFalse(HybridDecodePolicy.isHardwareVideoDecoderName("FFmpeg (libdav1d)"))
        assertFalse(HybridDecodePolicy.isHardwareVideoDecoderName("c2.android.avc.decoder"))
        assertFalse(HybridDecodePolicy.isHardwareVideoDecoderName("OMX.google.vp9.decoder"))
        assertFalse(HybridDecodePolicy.isHardwareVideoDecoderName(null))

        assertTrue(HybridDecodePolicy.isFfmpegDecoderName("FFmpeg (eac3)"))
        assertTrue(HybridDecodePolicy.isFfmpegDecoderName("JustPlayerFfmpegVideoRenderer"))
        assertFalse(HybridDecodePolicy.isFfmpegDecoderName("c2.android.aac.decoder"))

        assertEquals(
            HybridDecodePolicy.RENDER_PATH_DIRECT_SURFACE,
            HybridDecodePolicy.resolveVideoRenderPath(hasActiveVideoDecoder = true, audioOnly = false, useOpenGl = false),
        )
        assertEquals(
            HybridDecodePolicy.RENDER_PATH_OPENGL,
            HybridDecodePolicy.resolveVideoRenderPath(hasActiveVideoDecoder = true, audioOnly = false, useOpenGl = true),
        )
        assertNull(
            HybridDecodePolicy.resolveVideoRenderPath(hasActiveVideoDecoder = true, audioOnly = true, useOpenGl = true),
        )
        assertNull(
            HybridDecodePolicy.resolveVideoRenderPath(hasActiveVideoDecoder = false, audioOnly = false, useOpenGl = true),
        )

        assertTrue(HybridDecodePolicy.resolveAudioStereoDownmixed(audioIsFfmpeg = true, sourceChannels = 6, outputChannels = 2))
        assertFalse(HybridDecodePolicy.resolveAudioStereoDownmixed(audioIsFfmpeg = true, sourceChannels = 2, outputChannels = 2))
        assertFalse(HybridDecodePolicy.resolveAudioStereoDownmixed(audioIsFfmpeg = true, sourceChannels = 6, outputChannels = 6))
        assertFalse(HybridDecodePolicy.resolveAudioStereoDownmixed(audioIsFfmpeg = false, sourceChannels = 6, outputChannels = 2))

        assertTrue(HybridDecodePolicy.formatDecoderPipelineLines(ActiveDecoderInfo()).isEmpty())

        val hwLines =
            HybridDecodePolicy.formatDecoderPipelineLines(
                ActiveDecoderInfo(
                    effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                    videoDecoderName = "c2.qti.hevc.decoder",
                    videoIsHardware = true,
                    audioDecoderName = "FFmpeg (eac3)",
                    audioIsFfmpeg = true,
                    audioOutputFloat = true,
                    audioStereoDownmixed = true,
                    videoRenderPath = HybridDecodePolicy.RENDER_PATH_DIRECT_SURFACE,
                ),
            )
        assertEquals(
            listOf(
                "当前解码管线：",
                "视频解码：c2.qti.hevc.decoder · 硬件加速 · 渲染：Android Surface 直出",
                "音频解码：FFmpeg (eac3) · 32-bit Float PCM · ITU 立体声下混",
            ),
            hwLines,
        )

        val fallbackLines =
            HybridDecodePolicy.formatDecoderPipelineLines(
                ActiveDecoderInfo(
                    effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                    autoFallbackTriggered = true,
                    videoDecoderName = "FFmpeg (libdav1d)",
                    videoIsHardware = false,
                    audioDecoderName = "c2.android.aac.decoder",
                    audioIsFfmpeg = false,
                    audioOutputFloat = false,
                    audioStereoDownmixed = false,
                    videoRenderPath = HybridDecodePolicy.RENDER_PATH_OPENGL,
                ),
            )
        assertEquals(
            listOf(
                "当前解码管线：",
                "视频解码：FFmpeg (libdav1d) · FFmpeg 软件解码（已自动退避） · 渲染：OpenGL ES 2.0",
                "音频解码：c2.android.aac.decoder · 16-bit PCM · 原生声道输出",
            ),
            fallbackLines,
        )
    }

    /** 验证冷门封装 FFmpeg 探针的容器 MIME 映射与含非方形像素/旋转的显示尺寸计算。 */
    @Test
    fun playbackInputFfmpegProbeHelpers_mapRareContainersAndComputeDisplayDimensions() {
        assertEquals("video/x-ms-asf", PlaybackInput.mapFfmpegFormatNameToContainerMime("asf"))
        assertEquals("application/mxf", PlaybackInput.mapFfmpegFormatNameToContainerMime("mxf"))
        assertEquals("video/x-msvideo", PlaybackInput.mapFfmpegFormatNameToContainerMime("avi"))
        assertEquals("video/x-flv", PlaybackInput.mapFfmpegFormatNameToContainerMime("flv"))
        assertEquals("video/x-matroska", PlaybackInput.mapFfmpegFormatNameToContainerMime("matroska,webm"))
        assertEquals("video/webm", PlaybackInput.mapFfmpegFormatNameToContainerMime("webm"))
        assertNull(PlaybackInput.mapFfmpegFormatNameToContainerMime(" "))
        assertNull(PlaybackInput.mapFfmpegFormatNameToContainerMime(null))

        val input = PlaybackInput()
        input.updateVideoDimensions(rawW = 720, rawH = 480, rotation = 0, sarW = 32, sarH = 27)
        assertEquals(720, input.videoBufferWidth)
        assertEquals(480, input.videoBufferHeight)
        assertEquals(853, input.videoDisplayWidth)
        assertEquals(480, input.videoDisplayHeight)

        input.updateVideoDimensions(rawW = 1920, rawH = 1080, rotation = 90, sarW = 1, sarH = 1)
        assertEquals(1080, input.videoBufferWidth)
        assertEquals(1920, input.videoBufferHeight)
        assertEquals(1080, input.videoDisplayWidth)
        assertEquals(1920, input.videoDisplayHeight)
    }

    /** 系统兜底选择器仅对 FFmpeg 未覆盖的视频格式（如 H.263）放行，且纯软解模式不放行芯片硬解。 */
    @Test
    fun fallbackSystemVideoSelector_rescuesH263AndNeverStealsFfmpegSupportedCodecs() {
        val ffmpegSupported = { mime: String? -> mime in setOf(MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H265, MimeTypes.VIDEO_AV1) }

        assertTrue(
            FallbackSystemVideoMediaCodecSelector.acceptsCodec(
                mimeType = MimeTypes.VIDEO_H263,
                decoderName = "c2.android.h263.decoder",
                hardwareAccelerated = false,
                softwareOnly = true,
                allowHardware = true,
                ffmpegSupportsVideoMime = ffmpegSupported,
            ),
        )
        assertTrue(
            FallbackSystemVideoMediaCodecSelector.acceptsCodec(
                mimeType = MimeTypes.VIDEO_H263,
                decoderName = "c2.android.h263.decoder",
                hardwareAccelerated = false,
                softwareOnly = true,
                allowHardware = false,
                ffmpegSupportsVideoMime = ffmpegSupported,
            ),
        )
        assertTrue(
            FallbackSystemVideoMediaCodecSelector.acceptsCodec(
                mimeType = MimeTypes.VIDEO_H263,
                decoderName = "c2.qti.h263.decoder",
                hardwareAccelerated = true,
                softwareOnly = false,
                allowHardware = true,
                ffmpegSupportsVideoMime = ffmpegSupported,
            ),
        )
        assertFalse(
            FallbackSystemVideoMediaCodecSelector.acceptsCodec(
                mimeType = MimeTypes.VIDEO_H263,
                decoderName = "c2.qti.h263.decoder",
                hardwareAccelerated = true,
                softwareOnly = false,
                allowHardware = false,
                ffmpegSupportsVideoMime = ffmpegSupported,
            ),
        )
        assertFalse(
            FallbackSystemVideoMediaCodecSelector.acceptsCodec(
                mimeType = MimeTypes.VIDEO_H264,
                decoderName = "c2.android.avc.decoder",
                hardwareAccelerated = false,
                softwareOnly = true,
                allowHardware = true,
                ffmpegSupportsVideoMime = ffmpegSupported,
            ),
        )
    }

    /** 逐帧预览可见时重建播放器必须优先使用已呈现帧时间戳，常规播放与顺序流恢复能力校验符合预期。 */
    @Test
    fun sessionRebuildPositionAndResumeCapability_prioritizeSteppedFrameAndGuardSequentialStreams() {
        assertEquals(
            4_000L,
            HybridDecodePolicy.resolveSessionRebuildPositionMs(
                visibleFrameUs = 4_000_500L,
                pausedSeekMs = 1_500L,
                exoPositionMs = 1_000L,
                confirmedPositionMs = 1_000L,
                statePositionMs = 4_000L,
            ),
        )
        assertEquals(
            2_500L,
            HybridDecodePolicy.resolveSessionRebuildPositionMs(
                visibleFrameUs = null,
                pausedSeekMs = 2_500L,
                exoPositionMs = 1_000L,
                confirmedPositionMs = 1_000L,
                statePositionMs = 1_000L,
            ),
        )
        assertEquals(
            1_200L,
            HybridDecodePolicy.resolveSessionRebuildPositionMs(
                visibleFrameUs = null,
                pausedSeekMs = null,
                exoPositionMs = 1_200L,
                confirmedPositionMs = 1_000L,
                statePositionMs = 900L,
            ),
        )

        assertTrue(HybridDecodePolicy.canRebuildSessionAtPosition(canResume = true, positionMs = 10_000L))
        assertTrue(HybridDecodePolicy.canRebuildSessionAtPosition(canResume = false, positionMs = 0L))
        assertFalse(HybridDecodePolicy.canRebuildSessionAtPosition(canResume = false, positionMs = 1L))
    }
}
