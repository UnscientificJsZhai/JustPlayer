package com.unscientificjszhai.justplayer.data.subtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

/** 验证字幕编码识别、流式 O(1) 内存转码落盘、大 `[Fonts]` 段回退与体积上限校验。 */
class SubtitleEncodingConverterTest {
    /** 每个测试独立的临时缓存目录，运行后自动清理。 */
    @get:Rule
    val tempFolder = TemporaryFolder()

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

    /**
     * 构造超过 150 KiB 且多字节中文字符精确跨 64 KiB 块边界的 UTF-8 与 GB18030 SRT 内容，
     * 触发流式转码落盘，验证输出无 BOM、内容完整还原且缓存目录无残留 `.tmp` 临时文件。
     */
    @Test
    fun transcodeToUtf8File_handlesMultibyteCharactersSplitAcross64KiBChunks() {
        val builder = StringBuilder()
        var index = 1
        while (builder.length < 90_000) {
            builder.append(index).append('\n')
            builder.append("00:00:01,000 --> 00:00:02,000\n")
            builder.append("跨块多字节中文字幕行第").append(index).append("条测试内容\n\n")
            index++
        }
        val expected = builder.toString()
        val cacheDir = tempFolder.newFolder("subtitles-chunks")

        val utf8Bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + expected.toByteArray(Charsets.UTF_8)
        val utf8File =
            SubtitleEncodingConverter.transcodeToUtf8File(
                streamOpener = { ByteArrayInputStream(utf8Bytes) },
                extension = "srt",
                fallbackEncoding = "UTF-8",
                cacheDir = cacheDir,
            )
        val utf8Raw = utf8File.readBytes()
        assertFalse(utf8Raw.size >= 3 && utf8Raw[0] == 0xEF.toByte() && utf8Raw[1] == 0xBB.toByte() && utf8Raw[2] == 0xBF.toByte())
        assertEquals(expected, utf8Raw.toString(Charsets.UTF_8))

        val gbBytes = expected.toByteArray(Charset.forName("GB18030"))
        val gbFile =
            SubtitleEncodingConverter.transcodeToUtf8File(
                streamOpener = { ByteArrayInputStream(gbBytes) },
                extension = "srt",
                fallbackEncoding = "UTF-8",
                cacheDir = cacheDir,
            )
        assertEquals(expected, gbFile.readText(Charsets.UTF_8))
        assertEquals(utf8File.absolutePath, gbFile.absolutePath)
        assertTrue(cacheDir.listFiles()?.none { it.name.endsWith(".tmp") } == true)
    }

    /**
     * 构造前部含超过 256 KiB 纯 ASCII `[Fonts]` 段、尾部为 GB18030 中文 `Dialogue` 的无 BOM ASS 文件，
     * 触发流式转码并统计重开流次数，验证 UTF-8 晚失败后自动删除 `.tmp` 并重开流按 GB18030 成功落盘，且校验全文件 `[Events]`。
     */
    @Test
    fun transcodeToUtf8File_scansPastLargeFontsSectionAndFallsBackToGb18030() {
        val sb = StringBuilder()
        sb.append("[Script Info]\nScriptType: v4.00+\n\n[Fonts]\nfontname: dummy.ttf\n")
        val asciiLine = "A".repeat(80) + "\n"
        repeat(3_600) { sb.append(asciiLine) }
        sb.append("\n[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
        sb.append("Dialogue: 0,0:00:01.00,0:00:04.00,Default,,0,0,0,,位于巨大字体段之后的中文对白\n")
        val expected = sb.toString()
        val gbBytes = expected.toByteArray(Charset.forName("GB18030"))
        val cacheDir = tempFolder.newFolder("subtitles-large-fonts")
        var openCount = 0

        val output =
            SubtitleEncodingConverter.transcodeToUtf8File(
                streamOpener = {
                    openCount++
                    ByteArrayInputStream(gbBytes)
                },
                extension = "ass",
                fallbackEncoding = "UTF-8",
                cacheDir = cacheDir,
            )

        assertEquals(2, openCount)
        assertEquals(expected, output.readText(Charsets.UTF_8))
        assertTrue(cacheDir.listFiles()?.none { it.name.endsWith(".tmp") } == true)
    }

    /**
     * 传入文件末尾存在截断半个多字节序列的流，触发 EOF 冲刷校验，
     * 确认 `CharsetDecoder` 冲刷阶段抛出 [CharacterCodingException] 而不会静默吞掉尾部损坏字节。
     */
    @Test
    fun transcodeToUtf8File_truncatedTrailingMultibyte_throwsCharacterCodingExceptionOnEofFlush() {
        val validPrefix = "[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,测试".toByteArray(Charsets.UTF_8)
        val truncatedUtf8WithBom =
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + validPrefix + byteArrayOf(0xE4.toByte(), 0xB8.toByte())
        val cacheDir = tempFolder.newFolder("subtitles-truncated")

        assertThrows(CharacterCodingException::class.java) {
            SubtitleEncodingConverter.transcodeToUtf8File(
                streamOpener = { ByteArrayInputStream(truncatedUtf8WithBom) },
                extension = "ass",
                fallbackEncoding = "UTF-8",
                cacheDir = cacheDir,
            )
        }
        assertTrue(cacheDir.listFiles()?.none { it.name.endsWith(".tmp") } == true)
    }

    /**
     * 传入超出 `maxInputBytes` 上限的字幕流，触发流式体积拦截，
     * 验证立即抛出 [SubtitleTooLarge] 且缓存目录不残留 `.tmp` 临时文件。
     */
    @Test
    fun transcodeToUtf8File_exceedingMaxInputBytes_throwsSubtitleTooLargeWithoutTempLeak() {
        val payload = (cue + "A".repeat(8_192)).toByteArray(Charsets.UTF_8)
        val cacheDir = tempFolder.newFolder("subtitles-too-large")

        assertThrows(SubtitleTooLarge::class.java) {
            SubtitleEncodingConverter.transcodeToUtf8File(
                streamOpener = { ByteArrayInputStream(payload) },
                extension = "srt",
                fallbackEncoding = "UTF-8",
                cacheDir = cacheDir,
                maxInputBytes = 1_024L,
            )
        }
        val remainingFiles = cacheDir.listFiles().orEmpty().filter(File::isFile)
        assertTrue(remainingFiles.isEmpty())
    }

    /**
     * 在低配额（8 KiB）缓存目录中连续转码落盘超过默认保留数量的多份外挂字幕，对较旧的活跃文件执行单次与双重 pin 保护，
     * 验证所有已 pin 文件在超出配额和数量上限时绝不被配额修剪误删，引用计数归零 unpin 后可被后续修剪正常回收。
     */
    @Test
    fun transcodeToUtf8File_pinnedCacheFilesSurviveQuotaPruningAndAreCollectedAfterUnpin() {
        val cacheDir = tempFolder.newFolder("subtitles-pinned-quota")
        val baseTime = System.currentTimeMillis() - 60_000L
        val created = mutableListOf<File>()

        fun writeNumberedSubtitle(
            id: Int,
            timestampMs: Long,
        ): File {
            val content = "1\n00:00:01,000 --> 00:00:03,000\n字幕#$id " + "A".repeat(3_200) + "\n"
            val out =
                SubtitleEncodingConverter.transcodeToUtf8File(
                    streamOpener = { ByteArrayInputStream(content.toByteArray(Charsets.UTF_8)) },
                    extension = "srt",
                    fallbackEncoding = "UTF-8",
                    cacheDir = cacheDir,
                    maxCacheTotalBytes = 8_000L,
                )
            out.setLastModified(timestampMs)
            return out
        }

        val pinnedOnce = writeNumberedSubtitle(1, baseTime + 1_000L)
        val pinnedTwice = writeNumberedSubtitle(2, baseTime + 2_000L)
        val unpinnedOld = writeNumberedSubtitle(3, baseTime + 3_000L)
        created += listOf(pinnedOnce, pinnedTwice, unpinnedOld)

        SubtitleEncodingConverter.pinCacheFile(pinnedOnce)
        SubtitleEncodingConverter.pinCacheFile(pinnedTwice)
        SubtitleEncodingConverter.pinCacheFile(pinnedTwice)
        try {
            // 继续写入 4 份新缓存（时间戳更新），触发超过 4 个文件与 8 KiB 配额的修剪。
            for (i in 4..7) {
                created += writeNumberedSubtitle(i, baseTime + i * 1_000L)
            }
            assertTrue("单次 pin 的旧文件必须受保护不被驱逐", pinnedOnce.exists())
            assertTrue("双重 pin 的旧文件必须受保护不被驱逐", pinnedTwice.exists())
            assertFalse("未 pin 且超出配额的旧文件应被正常驱逐", unpinnedOld.exists())

            // 对双重 pin 文件释放一次引用后仍处于 pinned 状态，继续写入新文件仍不得删除。
            SubtitleEncodingConverter.unpinCacheFile(pinnedTwice)
            assertTrue(SubtitleEncodingConverter.isCacheFilePinned(pinnedTwice))
            created += writeNumberedSubtitle(8, baseTime + 8_000L)
            assertTrue("引用计数未归零的缓存文件不得被驱逐", pinnedTwice.exists())

            // 全部释放 pin 后再次写入新文件，两个旧文件均应被配额修剪回收。
            SubtitleEncodingConverter.unpinCacheFile(pinnedOnce)
            SubtitleEncodingConverter.unpinCacheFile(pinnedTwice)
            assertFalse(SubtitleEncodingConverter.isCacheFilePinned(pinnedOnce))
            assertFalse(SubtitleEncodingConverter.isCacheFilePinned(pinnedTwice))
            created += writeNumberedSubtitle(9, baseTime + 9_000L)
            assertFalse("unpin 归零后的旧文件应被正常回收", pinnedOnce.exists())
            assertFalse("unpin 归零后的旧文件应被正常回收", pinnedTwice.exists())
        } finally {
            // 防御性清理可能残留的 pin 状态，保持测试严格独立。
            while (SubtitleEncodingConverter.isCacheFilePinned(pinnedOnce)) {
                SubtitleEncodingConverter.unpinCacheFile(pinnedOnce)
            }
            while (SubtitleEncodingConverter.isCacheFilePinned(pinnedTwice)) {
                SubtitleEncodingConverter.unpinCacheFile(pinnedTwice)
            }
        }
    }
}
