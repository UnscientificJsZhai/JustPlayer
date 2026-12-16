package com.unscientificjszhai.justplayer.player.engine

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.NoOpExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** 使用实际播放配置提取 Matroska 字幕轨，验证两种渲染器收到的格式。 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class EmbeddedSubtitleExtractionTest {
    /** 同一容器包含 PGS 和 ASS 时，PGS 应转成 Media3 字幕，ASS 应保留原始格式和样式头。 */
    @Test
    fun mixedTracks_transcodePgsAndPreserveAssHeader() {
        val assHeader = "[Script Info]".toByteArray()
        // 仅构造 Matroska Tracks 元素，包含两条字幕轨的编号、类型、CodecID 和 ASS 的 CodecPrivate。
        val tracks =
            "1654ae6bb8".hexToByteArray() +
                "ae92d78101838111868a".hexToByteArray() + "S_HDMV/PGS".toByteArray() +
                "aea2d78102838111868a".hexToByteArray() + "S_TEXT/ASS".toByteArray() +
                "63a28d".hexToByteArray() + assHeader
        val formats = mutableMapOf<Int, Format>()
        val output =
            object : ForwardingExtractorOutput(NoOpExtractorOutput()) {
                override fun track(
                    id: Int,
                    type: Int,
                ): TrackOutput =
                    object : ForwardingTrackOutput(super.track(id, type)) {
                        override fun format(format: Format) {
                            formats[id] = format
                        }
                    }
            }
        val extractor = createPlaybackExtractorsFactory().createExtractors().filterIsInstance<MatroskaExtractor>().single()
        try {
            extractor.init(output)
            extractor.read(DefaultExtractorInput(tracks.inputStream()::read, 0L, tracks.size.toLong()), PositionHolder())
        } finally {
            extractor.release()
        }

        val pgs = formats.getValue(1)
        assertEquals(MimeTypes.APPLICATION_MEDIA3_CUES, pgs.sampleMimeType)
        assertEquals("PGS", TrackMetadataFormatter.formatSubtitleCodec(pgs.sampleMimeType, pgs.codecs))
        val ass = formats.getValue(2)
        assertEquals(MimeTypes.TEXT_SSA, ass.sampleMimeType)
        assertArrayEquals(assHeader, ass.initializationData.last())
    }
}
