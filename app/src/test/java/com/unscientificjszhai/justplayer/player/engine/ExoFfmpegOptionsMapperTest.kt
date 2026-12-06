package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.DeblockingMode
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
import com.unscientificjszhai.justplayer.domain.model.SubtitleBackgroundStyle
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证用户设置和设备能力如何转换为普通播放与精确步进所用的 ExoPlayer + FFmpeg 参数。 */
class ExoFfmpegOptionsMapperTest {
    /** 用同一组全局设置生成普通与逐帧配置，确认逐帧模式禁用快速定位、跳帧和硬解，返回普通模式后配置与原先一致。 */
    @Test
    fun exactStepping_bypassesLossyDecoderAndFastSeekOptionsAndKeepsGlobalSettings() {
        val settings =
            AppSettings(
                advanced = AdvancedPlaybackSettings(frameSkipEnabled = true, networkCachingMs = 1800),
                playback = PlaybackSettings(hardwareAcceleration = HardwareAccelerationMode.FULL, fastSeekEnabled = true),
            )
        val normal = ExoFfmpegOptionsMapper.map(settings, isLan = true, hdrDisplay = true, precise = false)
        val exact = ExoFfmpegOptionsMapper.map(settings, isLan = true, hdrDisplay = true, precise = true)
        assertTrue(normal.fastSeek && normal.forceHardware && normal.hardwareEnabled)
        assertTrue(normal.frameSkipEnabled)
        assertEquals(1800, normal.cachingMs)
        assertTrue(normal.isLanCaching)
        assertFalse(exact.fastSeek || exact.hardwareEnabled || exact.forceHardware || exact.frameSkipEnabled)
        assertEquals(HardwareAccelerationMode.DISABLED, exact.hardwareAcceleration)
        assertEquals(
            normal,
            ExoFfmpegOptionsMapper.map(
                settings,
                isLan = true,
                hdrDisplay = true,
                precise = false,
            ),
        )
    }

    /** 组合渲染器、仅硬解、字幕样式、音频保调及去块滤波设置，检查各自对应的结构化选项，并确认本地媒体使用本地缓存时长。 */
    @Test
    fun rendererAndHardwareAndSubtitleStyles_mapIndependently() {
        val settings =
            AppSettings(
                subtitle =
                    SubtitleSettings(
                        fontSizeSp = 26,
                        textColorArgb = 0xff00ff00,
                        backgroundStyle = SubtitleBackgroundStyle.OPAQUE_BOX,
                        boldText = true,
                    ),
                playback = PlaybackSettings(hardwareAcceleration = HardwareAccelerationMode.DECODING_ONLY),
                advanced =
                    AdvancedPlaybackSettings(
                        videoRenderer = VideoRendererOption.ANDROID_SURFACE,
                        timeStretchingAudio = false,
                        deblockingMode = DeblockingMode.MEDIUM,
                    ),
            )
        val mapped = ExoFfmpegOptionsMapper.map(settings, isLan = false, hdrDisplay = false, precise = false)
        assertTrue(mapped.hardwareEnabled)
        assertTrue(mapped.forceHardware)
        assertFalse(mapped.useOpenGlRenderer)
        assertEquals(26, mapped.subtitleSettings.fontSizeSp)
        assertEquals(0xff00ff00, mapped.subtitleSettings.textColorArgb)
        assertEquals(SubtitleBackgroundStyle.OPAQUE_BOX, mapped.subtitleSettings.backgroundStyle)
        assertTrue(mapped.subtitleSettings.boldText)
        assertFalse(mapped.timeStretchingAudio)
        assertEquals(DeblockingMode.MEDIUM, mapped.deblockingMode)
        assertEquals(ExoFfmpegOptionsMapper.LOCAL_FILE_CACHING_MS, mapped.cachingMs)
        assertFalse(mapped.isLanCaching)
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
                precise = false,
                hdrContent = false,
                automaticHardwareAvailable = false,
            )
        val sdrOnHdrDisplay =
            ExoFfmpegOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = true,
                precise = false,
                hdrContent = false,
            )
        val toneMapped =
            ExoFfmpegOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = false,
                precise = false,
                hdrContent = true,
            )
        val direct =
            ExoFfmpegOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = true,
                precise = false,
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

    /** 归一化越界缓冲、异常字号、未知编码及无效亮度，检查回退值和传给引擎的缓冲、字幕参数。 */
    @Test
    fun oldInvalidValues_cannotReachTheDecoder() {
        val old =
            AppSettings(
                advanced = AdvancedPlaybackSettings(networkCachingMs = Int.MAX_VALUE),
                subtitle = SubtitleSettings(fontSizeSp = Int.MIN_VALUE, defaultTextEncoding = "unknown!"),
                playback = PlaybackSettings(rememberedScreenBrightness = Float.NaN),
            )
        val settings = SettingsValues.normalize(old)
        assertEquals(60_000, settings.advanced.networkCachingMs)
        assertEquals("UTF-8", settings.subtitle.defaultTextEncoding)
        assertEquals(null, settings.playback.rememberedScreenBrightness)
        val mapped =
            ExoFfmpegOptionsMapper.map(
                settings,
                isLan = true,
                hdrDisplay = false,
                precise = false,
            )
        assertEquals(SettingsValues.subtitleSizeSp.first, mapped.subtitleSettings.fontSizeSp)
        assertEquals(60_000, mapped.cachingMs)
    }

    /** 验证默认局域网配置采用低门控 400 毫秒缓冲，配合应用层双层分块缓存缩短定位后起播等待。 */
    @Test
    fun defaultLanSettings_useLowLatencyNetworkCachingMs() {
        val defaults = AppSettings()
        assertEquals(400, defaults.advanced.networkCachingMs)
        val mapped = ExoFfmpegOptionsMapper.map(defaults, isLan = true, hdrDisplay = false, precise = false)
        assertEquals(400, mapped.cachingMs)
    }
}
