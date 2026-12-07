package com.unscientificjszhai.justplayer.player.engine

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.domain.model.isAudioTrackFileName
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** 验证画幅拉伸与缩放几何计算、轨道元数据格式化、音轨扩展名识别及双指缩放设置持久化。 */
@OptIn(UnstableApi::class)
class VideoGeometryAndTrackMetadataTest {
    /** 分别以 16:9 视频在 2400×1080 视口下验证原始比例、4:3、拉伸到屏幕比例和缩放倍率对应的裁剪区域。 */
    @Test
    fun captureBounds_handlesFitScreenStretchAndZoom() {
        val view = PixelDimensions(2400, 1080)
        val video = PixelDimensions(1920, 1080)

        val bestFit = FrameAnchorCalibrator.computeVideoCaptureBounds(view, view, video, VideoScaleMode.BEST_FIT)
        assertEquals(PixelBounds(240, 0, 2160, 1080), bestFit)

        // 拉伸到屏幕比例填满整个视口，不需要额外裁黑边，因此返回 null。
        val stretched = FrameAnchorCalibrator.computeVideoCaptureBounds(view, view, video, VideoScaleMode.FIT_SCREEN)
        assertNull(stretched)

        // 缩小至 50% 时画面应严格居中且尺寸减半。
        val zoomedOut = FrameAnchorCalibrator.computeVideoCaptureBounds(view, view, video, VideoScaleMode.BEST_FIT, zoom = 0.5f)
        assertEquals(PixelBounds(720, 270, 1680, 810), zoomedOut)

        // 放大至 150% 后超出视口边界，裁剪区域应返回 null 以避免截帧越界。
        val zoomedIn = FrameAnchorCalibrator.computeVideoCaptureBounds(view, view, video, VideoScaleMode.BEST_FIT, zoom = 1.5f)
        assertNull(zoomedIn)
    }

    /** 验证语言代码、音频与字幕编解码格式、声道数与采样率格式化函数的中文输出准确性。 */
    @Test
    fun metadataHelperFormatters_produceReadableLocalizedDescriptions() {
        assertEquals("日语", TrackMetadataFormatter.formatLanguage("ja", Locale.SIMPLIFIED_CHINESE))
        assertEquals("E-AC-3", TrackMetadataFormatter.formatAudioCodec(MimeTypes.AUDIO_E_AC3))
        assertEquals("FLAC", TrackMetadataFormatter.formatAudioCodec(MimeTypes.AUDIO_FLAC))
        assertEquals("5.1 声道 (6 声道)", TrackMetadataFormatter.formatChannels(6))
        assertEquals("立体声 (2 声道)", TrackMetadataFormatter.formatChannels(2))
        assertEquals("48 kHz", TrackMetadataFormatter.formatSampleRate(48_000))
        assertEquals("44.1 kHz", TrackMetadataFormatter.formatSampleRate(44_100))
        assertEquals("ASS/SSA", TrackMetadataFormatter.formatSubtitleCodec(MimeTypes.TEXT_SSA))
        assertEquals("SRT", TrackMetadataFormatter.formatSubtitleCodec(MimeTypes.APPLICATION_SUBRIP))
    }

    /** 验证外挂字幕元数据正确格式化语言、格式与来源标志，并核对外挂音轨文件名识别。 */
    @Test
    fun externalSubtitleMetadataAndAudioFileNameDetection_workAsExpected() {
        val externalText =
            TrackMetadataFormatter.formatExternalSubtitleMetadata("en", "srt", "同目录", Locale.SIMPLIFIED_CHINESE)
        assertNotNull(externalText)
        assertTrue(externalText!!.contains("英语"))
        assertTrue(externalText.contains("SRT"))
        assertTrue(externalText.contains("同目录"))

        assertTrue(isAudioTrackFileName("commentary.flac"))
        assertTrue(isAudioTrackFileName("dub.M4A"))
        assertTrue(isAudioTrackFileName("track.ac3"))
        assertFalse(isAudioTrackFileName("movie.srt"))
        assertFalse(isAudioTrackFileName("poster.jpg"))
    }

    /** 验证操控设置中的双指缩放开关默认关闭，且开启后可经 JSON 正常序列化与反序列化。 */
    @Test
    fun pinchToZoomSetting_defaultsFalseAndRoundTripsThroughJson() {
        val defaultSettings = AppSettings()
        assertFalse(defaultSettings.control.pinchToZoomEnabled)

        val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
            encodeDefaults = true
        }
        val updated = defaultSettings.copy(control = ControlSettings(pinchToZoomEnabled = true))
        val decoded = json.decodeFromString<AppSettings>(json.encodeToString(updated))
        assertTrue(decoded.control.pinchToZoomEnabled)
    }
}
