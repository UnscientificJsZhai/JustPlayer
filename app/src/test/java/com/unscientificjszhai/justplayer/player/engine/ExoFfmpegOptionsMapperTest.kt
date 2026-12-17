package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.DeblockingMode
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证用户设置、单会话覆盖与故障回退状态如何转换为 ExoPlayer + FFmpeg 混合解码选项。 */
class ExoFfmpegOptionsMapperTest {
    /** 验证硬件优先模式下快速定位、音频下混、优先 FFmpeg 音频、跳帧与局域网缓冲时长均被准确映射。 */
    @Test
    fun lanPlayback_mapsHardwarePreferAudioRoutingFrameSkipAndCustomCaching() {
        val settings =
            AppSettings(
                advanced =
                    AdvancedPlaybackSettings(
                        frameSkipEnabled = true,
                        networkCachingMs = 1800,
                        stereoDownmixEnabled = true,
                        preferFfmpegAudio = true,
                        deblockingMode = DeblockingMode.MEDIUM,
                    ),
                playback = PlaybackSettings(decodeMode = VideoDecodeMode.HARDWARE_PREFER, fastSeekEnabled = true),
            )
        val mapped = ExoFfmpegOptionsMapper.map(settings, isLan = true, hdrDisplay = true)
        assertEquals(VideoDecodeMode.HARDWARE_PREFER, mapped.decodeMode)
        assertTrue(mapped.hardwareEnabled)
        assertTrue(mapped.fastSeek)
        assertTrue(mapped.frameSkipEnabled)
        assertTrue(mapped.stereoDownmixEnabled)
        assertTrue(mapped.preferFfmpegAudio)
        assertEquals(DeblockingMode.MEDIUM, mapped.deblockingMode)
        assertEquals(1800, mapped.cachingMs)
    }

    /** 组合硬件优先与 Android Surface 渲染器设置，验证硬解开关、直出渲染器与本地缓冲时长的映射。 */
    @Test
    fun hardwarePreferAndSurfaceRenderer_mapHardwareDirectAndLocalCaching() {
        val settings =
            AppSettings(
                playback = PlaybackSettings(decodeMode = VideoDecodeMode.HARDWARE_PREFER),
                advanced = AdvancedPlaybackSettings(videoRenderer = VideoRendererOption.ANDROID_SURFACE),
            )
        val mapped = ExoFfmpegOptionsMapper.map(settings, isLan = false, hdrDisplay = false)
        assertEquals(VideoDecodeMode.HARDWARE_PREFER, mapped.decodeMode)
        assertTrue(mapped.hardwareEnabled)
        assertFalse(mapped.useOpenGlRenderer)
        assertFalse(mapped.stereoDownmixEnabled)
        assertFalse(mapped.preferFfmpegAudio)
        assertEquals(ExoFfmpegOptionsMapper.LOCAL_FILE_CACHING_MS, mapped.cachingMs)
    }

    /** 比较 SDR 屏/HDR 屏与 SDR/HDR 片源四种组合，确认自动渲染后端仅在 HDR 屏播放 HDR 内容时走直出。 */
    @Test
    fun hardwarePreferAutoRenderer_usesDirectDisplayOnlyForHdrOnHdrDisplay() {
        val settings = AppSettings()
        val ordinary = ExoFfmpegOptionsMapper.map(settings, isLan = false, hdrDisplay = false, hdrContent = false)
        val sdrOnHdrDisplay = ExoFfmpegOptionsMapper.map(settings, isLan = false, hdrDisplay = true, hdrContent = false)
        val toneMapped = ExoFfmpegOptionsMapper.map(settings, isLan = false, hdrDisplay = false, hdrContent = true)
        val direct = ExoFfmpegOptionsMapper.map(settings, isLan = false, hdrDisplay = true, hdrContent = true)

        assertTrue(ordinary.hardwareEnabled && ordinary.useOpenGlRenderer)
        assertFalse(ordinary.toneMapHdrToSdr)
        assertTrue(sdrOnHdrDisplay.hardwareEnabled && sdrOnHdrDisplay.useOpenGlRenderer)
        assertTrue(toneMapped.hardwareEnabled && toneMapped.useOpenGlRenderer && toneMapped.toneMapHdrToSdr)
        assertTrue(direct.hardwareEnabled && !direct.useOpenGlRenderer && !direct.toneMapHdrToSdr)
    }

    /** 验证软件解码模式强制关闭硬件视频解码并强制启用 OpenGL ES 2 渲染管线承载软解 YUV 帧。 */
    @Test
    fun softwareOnlyMode_forcesSoftwareDecodeAndOpenGlRenderer() {
        val settings =
            AppSettings(
                playback = PlaybackSettings(decodeMode = VideoDecodeMode.SOFTWARE_ONLY),
                advanced = AdvancedPlaybackSettings(videoRenderer = VideoRendererOption.ANDROID_SURFACE),
            )
        val mapped = ExoFfmpegOptionsMapper.map(settings, isLan = false, hdrDisplay = true, hdrContent = true)
        assertEquals(VideoDecodeMode.SOFTWARE_ONLY, mapped.decodeMode)
        assertFalse(mapped.hardwareEnabled)
        assertTrue(mapped.useOpenGlRenderer)
    }

    /** 验证硬件优先模式下触发会话静默热回退后，关闭硬解并切入 OpenGL ES 2，同时不篡改生效主模式档位。 */
    @Test
    fun sessionVideoFallbackActive_disablesHardwareAndEnablesOpenGlWithoutMutatingMode() {
        val settings =
            AppSettings(
                playback = PlaybackSettings(decodeMode = VideoDecodeMode.HARDWARE_PREFER),
                advanced = AdvancedPlaybackSettings(videoRenderer = VideoRendererOption.AUTO),
            )
        val mapped =
            ExoFfmpegOptionsMapper.map(
                settings = settings,
                isLan = false,
                hdrDisplay = true,
                hdrContent = true,
                sessionVideoFallbackActive = true,
            )
        assertEquals(VideoDecodeMode.HARDWARE_PREFER, mapped.decodeMode)
        assertFalse(mapped.hardwareEnabled)
        assertTrue(mapped.useOpenGlRenderer)
    }

    /** 验证触发单会话音频向 FFmpeg 软解回退时，仅提升本次会话 `preferFfmpegAudio` 而不影响视频硬解配置。 */
    @Test
    fun sessionAudioFallbackToFfmpeg_enablesPreferFfmpegAudioWithoutAffectingVideoHardware() {
        val settings =
            AppSettings(
                playback = PlaybackSettings(decodeMode = VideoDecodeMode.HARDWARE_PREFER),
                advanced = AdvancedPlaybackSettings(preferFfmpegAudio = false),
            )
        val mapped =
            ExoFfmpegOptionsMapper.map(
                settings = settings,
                isLan = false,
                hdrDisplay = true,
                hdrContent = true,
                sessionAudioFallbackToFfmpeg = true,
            )
        assertTrue(mapped.preferFfmpegAudio)
        assertTrue(mapped.hardwareEnabled)
        assertEquals(VideoDecodeMode.HARDWARE_PREFER, mapped.decodeMode)
    }

    /** 验证单会话解码模式覆盖优先于全局设置，可双向在硬件优先与软件解码之间临时切换。 */
    @Test
    fun sessionDecodeModeOverride_takesPrecedenceOverGlobalSetting() {
        val hwGlobal = AppSettings(playback = PlaybackSettings(decodeMode = VideoDecodeMode.HARDWARE_PREFER))
        val overriddenToSw =
            ExoFfmpegOptionsMapper.map(
                settings = hwGlobal,
                isLan = false,
                hdrDisplay = true,
                hdrContent = true,
                sessionDecodeModeOverride = VideoDecodeMode.SOFTWARE_ONLY,
            )
        assertEquals(VideoDecodeMode.SOFTWARE_ONLY, overriddenToSw.decodeMode)
        assertFalse(overriddenToSw.hardwareEnabled)
        assertTrue(overriddenToSw.useOpenGlRenderer)

        val swGlobal = AppSettings(playback = PlaybackSettings(decodeMode = VideoDecodeMode.SOFTWARE_ONLY))
        val overriddenToHw =
            ExoFfmpegOptionsMapper.map(
                settings = swGlobal,
                isLan = false,
                hdrDisplay = true,
                hdrContent = true,
                sessionDecodeModeOverride = VideoDecodeMode.HARDWARE_PREFER,
            )
        assertEquals(VideoDecodeMode.HARDWARE_PREFER, overriddenToHw.decodeMode)
        assertTrue(overriddenToHw.hardwareEnabled)
        assertFalse(overriddenToHw.useOpenGlRenderer)
    }

    /** 将未归一化的越界网络缓冲时长直接传入映射器，确认到达解码器前已被钳制至允许范围。 */
    @Test
    fun oldInvalidValues_cannotReachTheDecoder() {
        val tooLarge = AppSettings(advanced = AdvancedPlaybackSettings(networkCachingMs = Int.MAX_VALUE))
        val tooSmall = AppSettings(advanced = AdvancedPlaybackSettings(networkCachingMs = 0))
        assertEquals(
            SettingsValues.networkCachingMs.last,
            ExoFfmpegOptionsMapper.map(tooLarge, isLan = true, hdrDisplay = false).cachingMs,
        )
        assertEquals(
            SettingsValues.networkCachingMs.first,
            ExoFfmpegOptionsMapper.map(tooSmall, isLan = true, hdrDisplay = false).cachingMs,
        )
    }
}
