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

/** 验证用户设置和设备能力如何转换为普通播放与精确步进所用的 VLC 参数。 */
class VlcEngineOptionsMapperTest {
    /** 用同一组全局设置生成普通与逐帧配置，确认逐帧模式禁用快速定位、跳帧和硬解，返回普通模式后配置与原先一致。 */
    @Test
    fun exactStepping_bypassesLossyDecoderAndFastSeekOptionsAndKeepsGlobalSettings() {
        val settings =
            AppSettings(
                advanced = AdvancedPlaybackSettings(frameSkipEnabled = true, networkCachingMs = 1800),
                playback = PlaybackSettings(hardwareAcceleration = HardwareAccelerationMode.FULL, fastSeekEnabled = true),
            )
        val normal = VlcEngineOptionsMapper.map(settings, isLan = true, hdrDisplay = true, precise = false)
        val exact = VlcEngineOptionsMapper.map(settings, isLan = true, hdrDisplay = true, precise = true)
        assertTrue(normal.fastSeek && normal.forceHardware)
        assertTrue("--avcodec-skip-frame=2" in normal.instanceOptions)
        assertTrue("--avcodec-skip-idct=2" in normal.instanceOptions)
        assertTrue(":network-caching=1800" in normal.mediaOptions)
        assertFalse(normal.mediaOptions.any { it.startsWith(":file-caching=") })
        assertFalse(exact.fastSeek || exact.hardwareEnabled || exact.forceHardware)
        assertTrue("--avcodec-skip-frame=0" in exact.instanceOptions)
        assertTrue("--avcodec-skip-idct=0" in exact.instanceOptions)
        assertTrue(":codec=avcodec,dav1d,all" in exact.mediaOptions)
        assertEquals(
            normal,
            VlcEngineOptionsMapper.map(
                settings,
                isLan = true,
                hdrDisplay = true,
                precise = false,
            ),
        )
    }

    /** 组合渲染器、仅硬解、字幕样式、音频保调及去块滤波设置，检查各自对应的原生选项，并确认本地媒体不带网络缓冲参数。 */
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
        val mapped = VlcEngineOptionsMapper.map(settings, isLan = false, hdrDisplay = false, precise = false)
        assertTrue(mapped.hardwareEnabled)
        assertTrue("--no-mediacodec-dr" in mapped.instanceOptions)
        assertTrue("--vout=android_display,gles2" in mapped.instanceOptions)
        assertTrue("--sub-text-scale=130" in mapped.instanceOptions)
        assertTrue("--freetype-color=65280" in mapped.instanceOptions)
        assertTrue("--freetype-background-opacity=255" in mapped.instanceOptions)
        assertTrue("--freetype-bold" in mapped.instanceOptions)
        assertTrue("--no-audio-time-stretch" in mapped.instanceOptions)
        assertTrue("--avcodec-skiploopfilter=2" in mapped.instanceOptions)
        assertTrue(":file-caching=${VlcEngineOptionsMapper.LOCAL_FILE_CACHING_MS}" in mapped.mediaOptions)
        assertFalse(mapped.mediaOptions.any { it.startsWith(":network-caching=") })
    }

    /** 比较普通 SDR（SDR/HDR 屏）、SDR 屏播放 HDR 和 HDR 屏直出四种情形，确认自动模式仅在 HDR 屏播放 HDR 内容时使用直出后端。 */
    @Test
    fun automaticModeUsesDirectDisplayOnlyForHdrOnHdrAndHonorsDecoderProbe() {
        val settings = AppSettings()
        val ordinary =
            VlcEngineOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = false,
                precise = false,
                hdrContent = false,
                automaticHardwareAvailable = false,
            )
        val sdrOnHdrDisplay =
            VlcEngineOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = true,
                precise = false,
                hdrContent = false,
            )
        val toneMapped =
            VlcEngineOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = false,
                precise = false,
                hdrContent = true,
            )
        val direct =
            VlcEngineOptionsMapper.map(
                settings,
                isLan = false,
                hdrDisplay = true,
                precise = false,
                hdrContent = true,
            )
        assertTrue("--vout=gles2,android_display" in ordinary.instanceOptions)
        assertFalse(ordinary.hardwareEnabled)
        assertTrue("--vout=gles2,android_display" in sdrOnHdrDisplay.instanceOptions)
        assertTrue("--vout=gles2,android_display" in toneMapped.instanceOptions)
        assertTrue("--vout=android_display,gles2" in direct.instanceOptions)
    }

    /** 归一化越界缓冲、异常字号、未知编码及无效亮度，检查回退值和传给解码器的缓冲、字幕缩放参数。 */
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
            VlcEngineOptionsMapper.map(
                settings,
                isLan = true,
                hdrDisplay = false,
                precise = false,
            )
        assertTrue("--sub-text-scale=10" in mapped.instanceOptions)
        assertTrue(":network-caching=60000" in mapped.mediaOptions)
    }

    /** 验证默认局域网配置采用低门控 400 毫秒缓冲，配合应用层双层分块缓存缩短定位后起播等待。 */
    @Test
    fun defaultLanSettings_useLowLatencyNetworkCachingMs() {
        val defaults = AppSettings()
        assertEquals(400, defaults.advanced.networkCachingMs)
        val mapped = VlcEngineOptionsMapper.map(defaults, isLan = true, hdrDisplay = false, precise = false)
        assertTrue(":network-caching=400" in mapped.mediaOptions)
    }
}
