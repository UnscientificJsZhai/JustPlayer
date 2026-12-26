package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale

/** 验证 SRT、WebVTT、ASS v4.00+ 与旧版 SSA v4.00 字幕解析结果、流式加载及分桶索引查询边界语义。 */
class SubtitleDocumentTest {
    /** 每个测试独立的临时目录，结束后自动清理。 */
    @get:Rule
    val tempFolder = TemporaryFolder()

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

    /**
     * 生成包含 6,000 条普通对白与 1 条全片常驻字幕的 SRT 文件，通过 `SubtitleParser.loadExternalDocument` 流式加载，
     * 验证时间分桶索引在片头、片中与片尾均能精确命中微秒级边界并召回常驻字幕。
     */
    @Test
    fun loadExternalDocument_streamingSrtUsesTimelineBucketIndexAccurately() {
        val srtFile = tempFolder.newFile("large_index.srt")
        srtFile.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("1\n00:00:00,000 --> 01:41:00,000\nFULL_DURATION_SRT\n\n")
            for (i in 1..6_000) {
                val startSec = i
                val endSec = i + 1
                writer.append("${i + 1}\n")
                writer.append("${formatSrtTime(startSec, 100)} --> ${formatSrtTime(endSec, 0)}\n")
                writer.append("SRT_LINE_$i\n\n")
            }
        }

        val doc = SubtitleParser.loadExternalDocument(srtFile, "srt", libassAvailable = false)
        assertEquals(SubtitleFormatKind.PLAIN_TEXT, doc.format)
        assertTrue("外挂 SRT 必须改用磁盘索引，主内存 cues 列表须为空", doc.cues.isEmpty())
        assertTrue("磁盘索引存在事件时 hasAnyEvents 必须为真", doc.hasAnyEvents)
        assertEquals(6_001, requireNotNull(doc.indexedTextTrack).eventCount)

        val atMid = doc.activeCues(3_000_500_000L)
        assertEquals(listOf("FULL_DURATION_SRT", "SRT_LINE_3000"), atMid.map { it.spans.single().text })

        val beforeStart = doc.activeCues(3_000_050_000L)
        assertEquals(listOf("FULL_DURATION_SRT"), beforeStart.map { it.spans.single().text })

        val atEnd = doc.activeCues(6_000_500_000L)
        assertEquals(listOf("FULL_DURATION_SRT", "SRT_LINE_6000"), atEnd.map { it.spans.single().text })
    }

    private fun formatSrtTime(
        totalSeconds: Int,
        millis: Int,
    ): String =
        String.format(
            Locale.ROOT,
            "%02d:%02d:%02d,%03d",
            totalSeconds / 3600,
            (totalSeconds / 60) % 60,
            totalSeconds % 60,
            millis,
        )
}
