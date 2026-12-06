package com.unscientificjszhai.justplayer.data.subtitle

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** 兼容同包调用方的字幕格式异常别名。 */
internal typealias InvalidSubtitleFormat = com.unscientificjszhai.justplayer.domain.model.InvalidSubtitleFormat

/** 识别字幕编码并检查 SRT、WebVTT、ASS 或 SSA 的基本文件结构。 */
internal object SubtitleEncodingConverter {
    private val timestamp = Regex("""(?m)^\s*(?:\d+:)?\d{2}:\d{2}[.,]\d{3}\s+-->\s+(?:\d+:)?\d{2}:\d{2}[.,]\d{3}""")
    private val dialogue = Regex("""(?im)^\s*Dialogue\s*:""")

    /**
     * 按字节序标记、UTF-8 和后备编码解码，并校验文本是否符合扩展名对应的字幕格式。
     *
     * @param bytes 从字幕文件读取的原始字节。
     * @param extension 用于校验字幕结构的文件扩展名。
     * @param fallbackEncoding 无字节序标记且 UTF-8 解码失败时使用的首选字符集，设为 UTF-8 时回退到 GB18030。
     * @return 解码并通过格式检查的字幕文本。
     */
    fun decode(
        bytes: ByteArray,
        extension: String,
        fallbackEncoding: String,
    ): String {
        fun prefix(vararg values: Int): Boolean =
            bytes.size >= values.size && values.indices.all { bytes[it].toUByte().toInt() == values[it] }

        val text =
            when {
                prefix(0xff, 0xfe, 0x00, 0x00) || prefix(0x00, 0x00, 0xfe, 0xff) -> {
                    throw CharacterCodingException()
                }

                prefix(0xef, 0xbb, 0xbf) -> {
                    decodeStrict(bytes, Charsets.UTF_8, 3)
                }

                prefix(0xff, 0xfe) -> {
                    decodeStrict(bytes, Charsets.UTF_16LE, 2)
                }

                prefix(0xfe, 0xff) -> {
                    decodeStrict(bytes, Charsets.UTF_16BE, 2)
                }

                else -> {
                    try {
                        decodeStrict(bytes, Charsets.UTF_8)
                    } catch (_: CharacterCodingException) {
                        val fallback = Charset.forName(fallbackEncoding)
                        decodeStrict(bytes, if (fallback == Charsets.UTF_8) Charset.forName("GB18030") else fallback)
                    }
                }
            }
        val valid =
            when (extension.lowercase()) {
                "srt" -> timestamp.containsMatchIn(text)
                "vtt" -> text.trimStart().startsWith("WEBVTT") && timestamp.containsMatchIn(text)
                "ass", "ssa" -> text.contains("[Events]", ignoreCase = true) && dialogue.containsMatchIn(text)
                else -> false
            }
        if (!valid || text.any { it.isISOControl() && it !in "\r\n\t" }) throw InvalidSubtitleFormat()
        return text
    }

    private fun decodeStrict(
        bytes: ByteArray,
        charset: Charset,
        offset: Int = 0,
    ): String =
        charset
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
            .toString()
}
