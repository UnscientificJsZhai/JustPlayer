package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证 SRT、WebVTT、ASS v4.00+ 与旧版 SSA v4.00 字幕解析结果及边界语义。 */
class SubtitleDocumentTest {
    /** 解析含 PlayRes、AABBGGRR 十六进制颜色和 \p1 矢量绘图的 ASS 脚本，确认时间轴、对齐、定位与通道映射准确。 */
    @Test
    fun parseAss_preservesVectorDrawingPositionAndColor() {
        val ass =
            """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 640
            PlayResY: 360
            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,sans-serif,48,&H00F123AF,&H00F123AF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:00.50,0:00:08.00,Default,,0,0,0,,{\an7\pos(180,170)\p1}m 0 0 l 180 0 180 40 0 40
            """.trimIndent()
        val doc = SubtitleParser.parse(ass, "ass")
        assertEquals(SubtitleFormatKind.ASS_SSA, doc.format)
        assertEquals(640f, doc.playResX)
        assertEquals(360f, doc.playResY)
        assertEquals(1, doc.cues.size)
        val cue = doc.cues.single()
        assertEquals(500_000L, cue.startUs)
        assertEquals(8_000_000L, cue.endUs)
        assertEquals(7, cue.alignment)
        assertEquals(180f, cue.posX)
        assertEquals(170f, cue.posY)
        val span = cue.spans.single()
        assertEquals(0xFFAF23F1.toInt(), SubtitleParser.parseAssColor("&H00F123AF", 0))
        assertEquals(0xFFAF23F1.toInt(), span.primaryColor)
        assertEquals(1, span.drawingScale)
        assertEquals("m 0 0 l 180 0 180 40 0 40", span.text)
        assertTrue(doc.activeCues(490_000L).isEmpty())
        assertEquals(1, doc.activeCues(510_000L).size)
        assertEquals(1, doc.activeCues(7_990_000L).size)
        assertTrue(doc.activeCues(8_010_000L).isEmpty())
    }

    /** 解析旧版 SSA v4.00 脚本，验证十进制 BGR 颜色、旧版 Alignment 码和 Marked=0 字段被正确接受。 */
    @Test
    fun parseLegacySsaV4_handlesDecimalColorAndLegacyAlignment() {
        val ssa =
            """
            [Script Info]
            ScriptType: v4.00
            PlayResX: 640
            PlayResY: 360
            [V4 Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, TertiaryColour, BackColour, Bold, Italic, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, AlphaLevel, Encoding
            Style: TopStyle,Sans,24,65535,0,0,0,0,0,1,2,0,6,10,10,10,0,1
            [Events]
            Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: Marked=0,0:00:01.00,0:00:04.00,TopStyle,,0,0,0,,Legacy v4 Line
            """.trimIndent()
        val doc = SubtitleParser.parse(ssa, "ssa")
        assertEquals(1, doc.cues.size)
        val cue = doc.cues.single()
        assertEquals(8, cue.alignment)
        val span = cue.spans.single()
        assertEquals(0xFFFFFF00.toInt(), SubtitleParser.parseAssColor("65535", 0))
        assertEquals(0xFFFFFF00.toInt(), span.primaryColor)
        assertEquals("Legacy v4 Line", span.text)
    }

    /** 解析标准 SRT 文本，验证时间轴区间和简单 HTML 标签清理逻辑。 */
    @Test
    fun parseSrt_extractsTimedPlainTextCues() {
        val srt =
            """
            1
            00:00:01,500 --> 00:00:03,250
            <i>Hello</i> World
            """.trimIndent()
        val doc = SubtitleParser.parse(srt, "srt")
        assertEquals(SubtitleFormatKind.PLAIN_TEXT, doc.format)
        assertEquals(1, doc.cues.size)
        assertEquals(1_500_000L, doc.cues.single().startUs)
        assertEquals(3_250_000L, doc.cues.single().endUs)
        assertEquals("Hello World", doc.cues.single().spans.single().text)
    }
}
