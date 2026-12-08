package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证用户设置和设备能力如何转换为 ExoPlayer + FFmpeg 播放参数。 */
class ExoFfmpegOptionsMapperTest {
    /** 验证完全硬解、快速定位、软解跳帧与局域网缓冲时长在映射后生效。 */
    @Test
    fun lanPlayback_mapsFullHardwareFastSeekFrameSkipAndCustomCaching() {
        val settings =
            AppSettings(
                advanced = AdvancedPlaybackSettings(frameSkipEnabled = true, networkCachingMs = 1800),
                playback = PlaybackSettings(hardwareAcceleration = HardwareAccelerationMode.FULL, fastSeekEnabled = true),
            )
        val mapped = ExoFfmpegOptionsMapper.map(settings, isLan = true, hdrDisplay = true)
        assertTrue(mapped.fastSeek && mapped.forceHardware && mapped.hardwareEnabled)
        assertTrue(mapped.frameSkipEnabled)
        assertEquals(1800, mapped.cachingMs)
    }

    /** 组合仅硬解与 Android Surface 渲染器设置，验证硬解开关、直出渲染器与本地缓冲时长的映射。 */
    @Test
    fun decodingOnlyAndSurfaceRenderer_mapHardwareAndLocalCaching() {
        val settings =
            AppSettings(
                playback = PlaybackSettings(hardwareAcceleration = HardwareAccelerationMode.DECODING_ONLY),
                advanced = AdvancedPlaybackSettings(videoRenderer = VideoRendererOption.ANDROID_SURFACE),
            )
        val mapped = ExoFfmpegOptionsMapper.map(settings, isLan = false, hdrDisplay = false)
        assertTrue(mapped.hardwareEnabled)
        assertTrue(mapped.forceHardware)
        assertFalse(mapped.useOpenGlRenderer)
        assertEquals(ExoFfmpegOptionsMapper.LOCAL_FILE_CACHING_MS, mapped.cachingMs)
    }

    /** 比较普通 SDR（SDR/HDR 屏）、SDR 屏播放 HDR 和 HDR 屏直出四种情形，确认自动模式仅在 HDR 屏播放 HDR 内容时使用直出后端。 */
    @Test
    fun automaticModeUsesDirectDisplayOnlyForHdrOnHdrAndHonorsDecoderProbe() {
        val settings = AppSettings()
        val ordinary =
            ExoFfmpegOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = false,
                hdrContent = false,
                automaticHardwareAvailable = false,
            )
        val sdrOnHdrDisplay =
            ExoFfmpegOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = true,
                hdrContent = false,
            )
        val toneMapped =
            ExoFfmpegOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = false,
                hdrContent = true,
            )
        val direct =
            ExoFfmpegOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = true,
                hdrContent = true,
            )
        assertTrue(ordinary.useOpenGlRenderer)
        assertFalse(ordinary.hardwareEnabled)
        assertFalse(ordinary.toneMapHdrToSdr)
        assertTrue(sdrOnHdrDisplay.useOpenGlRenderer)
        assertTrue(toneMapped.useOpenGlRenderer)
        assertTrue(toneMapped.toneMapHdrToSdr)
        assertFalse(direct.useOpenGlRenderer)
        assertFalse(direct.toneMapHdrToSdr)
    }

    /** 将未归一化的越界缓冲、异常字号和未知编码直接传入映射器与归一化工具，确认非法值被钳制和回退。 */
    @Test
    fun oldInvalidValues_cannotReachTheDecoder() {
        val old =
            AppSettings(
                advanced = AdvancedPlaybackSettings(networkCachingMs = Int.MAX_VALUE),
                subtitle = SubtitleSettings(fontSizeSp = Int.MIN_VALUE, defaultTextEncoding = "unknown!"),
            )
        val normalized = SettingsValues.normalize(old)
        assertEquals(60_000, normalized.advanced.networkCachingMs)
        assertEquals(SettingsValues.subtitleSizeSp.first, normalized.subtitle.fontSizeSp)
        assertEquals("UTF-8", normalized.subtitle.defaultTextEncoding)

        val mapped = ExoFfmpegOptionsMapper.map(old, isLan = true, hdrDisplay = false)
        assertEquals(60_000, mapped.cachingMs)
    }
}
