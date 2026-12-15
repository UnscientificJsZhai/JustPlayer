package com.unscientificjszhai.justplayer.player.engine

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

/** 验证画幅拉伸与缩放几何计算及轨道元数据格式化。 */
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

    /** 验证渲染表面拉伸画幅、放大倍率目标边界以及越界视口源/目标同步裁剪的几何计算。 */
    @Test
    fun surfaceGeometry_stretchesFitScreenAndClipsZoomedSource() {
        val stretched = GlVideoSurfaceManager.computeDestinationBounds(2400, 1080, 1920, 1080, VideoScaleMode.FIT_SCREEN)
        assertEquals(PixelBounds(0, 0, 2400, 1080), stretched)

        val zoomed = GlVideoSurfaceManager.computeDestinationBounds(1000, 1000, 1000, 1000, VideoScaleMode.BEST_FIT, zoom = 2f)
        assertEquals(PixelBounds(-500, -500, 1500, 1500), zoomed)

        val (clippedSrc, clippedDst) =
            GlVideoSurfaceManager.clipBoundsToViewport(PixelBounds(0, 0, 1000, 1000), zoomed, 1000, 1000)
        assertEquals(PixelBounds(0, 0, 1000, 1000), clippedDst)
        assertEquals(PixelBounds(250, 250, 750, 750), clippedSrc)
    }

    /** 验证语言过滤与解析、未知音字幕编码回退以及声道与采样率边界分支的格式化逻辑。 */
    @Test
    fun metadataFormatters_handleFallbacksAndEdgeValues() {
        assertEquals("日语", TrackMetadataFormatter.formatLanguage("ja", Locale.SIMPLIFIED_CHINESE))
        assertNull(TrackMetadataFormatter.formatLanguage("und", Locale.SIMPLIFIED_CHINESE))

        assertEquals("48 kHz", TrackMetadataFormatter.formatSampleRate(48_000))
        assertEquals("44.1 kHz", TrackMetadataFormatter.formatSampleRate(44_100))
        assertNull(TrackMetadataFormatter.formatSampleRate(0))

        assertEquals("MP4A.40.2", TrackMetadataFormatter.formatAudioCodec("audio/custom", codecs = "mp4a.40.2"))
        assertEquals("X-CUSTOM", TrackMetadataFormatter.formatAudioCodec("audio/x-custom"))
        assertEquals("X-SUB", TrackMetadataFormatter.formatSubtitleCodec("text/x-sub"))

        assertNull(TrackMetadataFormatter.formatChannels(0))
        assertEquals("5 声道", TrackMetadataFormatter.formatChannels(5))
    }
}
