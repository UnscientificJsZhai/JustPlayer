package com.unscientificjszhai.justplayer.data.subtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

/** 验证字幕编码识别、中文兼容解码与结构校验。 */
class SubtitleEncodingConverterTest {
    private val cue = "1\r\n00:00:00,500 --> 00:00:02,000\r\n简体字幕测试\r\n"

    /** 将同一条中文字幕分别编码为 UTF-8、带 BOM 的 UTF-16LE/BE 和 GB18030，检查首选编码匹配或回退时均能还原原文。 */
    @Test
    fun detectsUtfBomAndHonoursTraditionalEncoding() {
        val input =
            listOf(
                cue.toByteArray() to "SHIFT_JIS",
                byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + cue.toByteArray(Charsets.UTF_8) to "SHIFT_JIS",
                byteArrayOf(0xff.toByte(), 0xfe.toByte()) + cue.toByteArray(Charsets.UTF_16LE) to "UTF-8",
                byteArrayOf(0xfe.toByte(), 0xff.toByte()) + cue.toByteArray(Charsets.UTF_16BE) to "UTF-8",
                cue.toByteArray(Charset.forName("GB18030")) to "GB18030",
                cue.toByteArray(Charset.forName("GB18030")) to "UTF-8",
            )
        for ((bytes, encoding) in input) assertEquals(cue, SubtitleEncodingConverter.decode(bytes, "srt", encoding))
    }

    /** 传入损坏的 UTF-32/非法字节、缺少必需头或时间轴的 SRT/WebVTT、含控制字符文本与未知扩展名，确认区分编码与结构错误。 */
    @Test
    fun damagedOrUnsupportedCaption_reportsFailureBeforeHandingItToPlayer() {
        assertThrows(CharacterCodingException::class.java) {
            SubtitleEncodingConverter.decode(byteArrayOf(-1, -2, 0, 0, 3), "ass", "UTF-8")
        }
        assertThrows(InvalidSubtitleFormat::class.java) { SubtitleEncodingConverter.decode("无字幕时间轴".toByteArray(), "srt", "UTF-8") }
        assertThrows(InvalidSubtitleFormat::class.java) { SubtitleEncodingConverter.decode(cue.toByteArray(), "vtt", "UTF-8") }
        assertThrows(InvalidSubtitleFormat::class.java) {
            SubtitleEncodingConverter.decode("$cue\u0007".toByteArray(), "srt", "UTF-8")
        }
        assertThrows(InvalidSubtitleFormat::class.java) { SubtitleEncodingConverter.decode(cue.toByteArray(), "unknown", "UTF-8") }
    }

    /** 验证标准 WebVTT 与 ASS/SSA 结构校验均在头部和时间轴/事件完整时放行。 */
    @Test
    fun webVttAndSubStationFormats_requireExpectedStructure() {
        val vtt = "WEBVTT\n\n00:00.500 --> 00:02.000\nWebVTT 中文对白\n"
        assertEquals(vtt, SubtitleEncodingConverter.decode(vtt.toByteArray(), "vtt", "UTF-8"))

        val ass = "[Events]\nDialogue: 0,0:00:00.50,0:00:04.50,Default,,0,0,0,,对白"
        assertEquals(ass, SubtitleEncodingConverter.decode(ass.toByteArray(), "ass", "UTF-8"))
        assertThrows(InvalidSubtitleFormat::class.java) {
            SubtitleEncodingConverter.decode("[Events]\nComment: 0,0:00:00.50,0:00:04.50,Default,,0,0,0,,仅注释".toByteArray(), "ssa", "UTF-8")
        }
    }
}
