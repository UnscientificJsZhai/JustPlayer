package com.unscientificjszhai.justplayer.data.subtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.nio.charset.Charset

/** 验证字幕编码识别、中文兼容解码与无效格式处理。 */
class SubtitleEncodingConverterTest {
    private val cue = "1\r\n00:00:00,500 --> 00:00:02,000\r\n简体字幕测试\r\n"

    /** 将同一条中文字幕分别编码为 UTF-8、带 BOM 的 UTF-16LE 和 GB18030，检查首选编码匹配或需要回退时均能还原原文。 */
    @Test
    fun detectsUtfBomAndHonoursTraditionalEncoding() {
        val input =
            listOf(
                cue.toByteArray() to "SHIFT_JIS",
                byteArrayOf(0xff.toByte(), 0xfe.toByte()) + cue.toByteArray(Charsets.UTF_16LE) to "UTF-8",
                cue.toByteArray(Charset.forName("GB18030")) to "GB18030",
                cue.toByteArray(Charset.forName("GB18030")) to "UTF-8",
            )
        for ((bytes, encoding) in input) assertEquals(cue, SubtitleEncodingConverter.decode(bytes, "srt", encoding))
    }

    /** 传入损坏的 ASS 字节、缺少时间轴的 SRT 和未支持的扩展名，确认转换阶段均抛出读取错误。 */
    @Test
    fun damagedOrUnsupportedCaption_reportsFailureBeforeHandingItToPlayer() {
        assertThrows(IOException::class.java) { SubtitleEncodingConverter.decode(byteArrayOf(-1, -2, 0, 0, 3), "ass", "UTF-8") }
        assertThrows(IOException::class.java) { SubtitleEncodingConverter.decode("无字幕时间轴".toByteArray(), "srt", "UTF-8") }
        assertThrows(IOException::class.java) { SubtitleEncodingConverter.decode(cue.toByteArray(), "unknown", "UTF-8") }
    }

    /** 使用 UTF-8 和 GB18030 编码的旧式 SubStation Alpha v4.00 文本均能通过结构校验与解码。 */
    @Test
    fun legacySsaV4_decodesUtf8AndGb18030Text() {
        val ssa =
            """
            [Script Info]
            ScriptType: v4.00

            [V4 Styles]
            Format: Name, Fontname, Fontsize
            Style: Default,sans-serif,48

            [Events]
            Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: Marked=0,0:00:00.50,0:00:04.50,Default,,0000,0000,0000,,旧式 SSA 中文对白
            """.trimIndent()
        assertEquals(ssa, SubtitleEncodingConverter.decode(ssa.toByteArray(Charsets.UTF_8), "ssa", "UTF-8"))
        assertEquals(ssa, SubtitleEncodingConverter.decode(ssa.toByteArray(Charset.forName("GB18030")), "ssa", "GB18030"))
    }
}
