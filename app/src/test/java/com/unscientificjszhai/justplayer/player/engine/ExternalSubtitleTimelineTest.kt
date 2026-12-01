package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证 SRT、WebVTT 与 ASS/SSA 外挂文本字幕的轻量时间轴解析与空白区间判定。 */
class ExternalSubtitleTimelineTest {
    /** 解析包含两段对白的 SRT 文本，核对起点前、句间空档、生效期间及结束后的区间判定。 */
    @Test
    fun srtTimeline_detectsActiveCuesAndSilentGaps() {
        val srt =
            """
            1
            00:00:01,000 --> 00:00:03,500
            第一句对白

            2
            00:00:05,000 --> 00:00:07,250
            第二句对白
            """.trimIndent()
        val timeline = checkNotNull(ExternalSubtitleTimeline.parse(srt, extension = "srt"))
        assertFalse(timeline.hasActiveCue(999_999L))
        assertTrue(timeline.hasActiveCue(1_000_000L))
        assertTrue(timeline.hasActiveCue(3_499_999L))
        assertFalse(timeline.hasActiveCue(3_500_000L))
        assertFalse(timeline.hasActiveCue(4_200_000L))
        assertTrue(timeline.hasActiveCue(6_000_000L))
        assertFalse(timeline.hasActiveCue(7_250_000L))
    }

    /** 解析省略小时与含小时且带布局参数的 WebVTT 片段，确认不同精度时间戳都能正确命中。 */
    @Test
    fun vttTimeline_supportsMmSsAndHhMmSsFormatsWithCueSettings() {
        val vtt =
            """
            WEBVTT

            00:01.200 --> 00:04.000 align:start position:10%
            短时间格式

            01:02:03.000 --> 01:02:05.500
            含小时格式
            """.trimIndent()
        val timeline = checkNotNull(ExternalSubtitleTimeline.parse(vtt, extension = "vtt"))
        assertFalse(timeline.hasActiveCue(1_100_000L))
        assertTrue(timeline.hasActiveCue(2_000_000L))
        assertFalse(timeline.hasActiveCue(4_000_000L))
        assertTrue(timeline.hasActiveCue(3_723_500_000L))
        assertFalse(timeline.hasActiveCue(3_725_500_000L))
    }

    /** 解析自定义列顺序的 ASS `[Events]` 块，确认按 `Format:` 顺序提取 `Dialogue:` 并忽略 `Comment:` 行。 */
    @Test
    fun assTimeline_respectsCustomColumnOrderAndIgnoresComments() {
        val ass =
            """
            [Script Info]
            ScriptType: v4.00+

            [Events]
            Format: Marked, End, Start, Style, Text
            Comment: 0,0:00:02.00,0:00:01.00,Default,不应计入对白
            Dialogue: 0,0:00:06.50,0:00:04.10,Default,自定义列顺序对白
            """.trimIndent()
        val timeline = checkNotNull(ExternalSubtitleTimeline.parse(ass, extension = "ass"))
        assertFalse(timeline.hasActiveCue(1_500_000L))
        assertTrue(timeline.hasActiveCue(4_100_000L))
        assertTrue(timeline.hasActiveCue(6_499_999L))
        assertFalse(timeline.hasActiveCue(6_500_000L))
    }

    /** 解析旧式 SubStation Alpha v4.00 事件格式，核对 `Marked=0` 对白区间命中与空白间隙。 */
    @Test
    fun legacySsaV4Timeline_detectsMarkedDialogueIntervals() {
        val ssa =
            """
            [Script Info]
            ScriptType: v4.00

            [V4 Styles]
            Format: Name, Fontname, Fontsize
            Style: Default,sans-serif,48

            [Events]
            Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: Marked=0,0:00:00.50,0:00:02.00,Default,,0000,0000,0000,,经典 SSA 文本
            """.trimIndent()
        val timeline = checkNotNull(ExternalSubtitleTimeline.parse(ssa, extension = "ssa"))
        assertFalse(timeline.hasActiveCue(499_999L))
        assertTrue(timeline.hasActiveCue(500_000L))
        assertTrue(timeline.hasActiveCue(1_999_999L))
        assertFalse(timeline.hasActiveCue(2_000_000L))
    }
}
