package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用内存中的微型 Matroska 容器验证明确的字幕时间区间和不能重建时的原生后备。 */
class IndexedMatroskaCaptionsTest {
    /** 在起止点前后各一微秒取字，检查两端包含规则、原始格式标记和索引读取的范围。 */
    @Test
    fun actualBlockBoundariesPreserveFormattingAndSkipUnrelatedPayload() {
        val bytes = fixture()
        val reads = mutableListOf<LongRange>()
        val reader =
            IndexedMatroskaCaptions(bytes.size.toLong()) { offset, count ->
                reads += offset until (offset + count)
                bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
            }
        assertTrue(reader.at("spu/4", 499_999)!!.text.contains("not indexed"))
        val expected = requireNotNull(reader.at("spu/4", 500_000))
        assertTrue(expected.text.contains("<i>English</i>"))
        assertEquals("srt", expected.extension)
        assertEquals(expected, reader.at("spu/4", 4_499_999))
        assertEquals("", reader.at("spu/4", 4_500_000)?.text)
        assertTrue(reads.size <= 4)
        assertTrue(reads.none { 400_000L in it })
    }

    /** 定位表缺少的字幕从实际块恢复；没有 CueDuration 时由块内时长确定显示终点。 */
    @Test
    fun unindexedActivePacketIsRecoveredAndBlockDurationBoundsAnIndexedPacket() {
        val reader = reader(fixture(cueDuration = null))
        assertTrue(reader.at("spu/4", 480_000)!!.text.contains("not indexed"))
        assertNotNull(reader.at("spu/4", 500_000))
        assertEquals("", reader.at("spu/4", 4_500_000)?.text)
        assertNull(reader.at("spu/3", 500_000))
        assertNull(reader(fixture(cueDuration = 2000)).at("spu/4", 500_000))
    }

    /** 两个索引项之间的未索引对白与相互重叠的包均通过实际块判定，空档与单微秒边界可反复查验。 */
    @Test
    fun verifiesMissingAndOverlappingEventsBetweenIndexedPacketsAndCachesTheProof() {
        val data = fixture()
        var reads = 0
        val reader =
            IndexedMatroskaCaptions(data.size.toLong()) { pos, count ->
                reads++
                data.copyOfRange(pos.toInt(), pos.toInt() + count)
            }
        assertEquals("", reader.at("spu/4", 4_500_000)?.text)
        val cost = reads
        assertEquals("", reader.at("spu/4", 4_599_999)?.text)
        val both = requireNotNull(reader.at("spu/4", 4_650_000))
        assertTrue(both.text.contains("hidden A") && both.text.contains("hidden B"))
        assertTrue(reader.at("spu/4", 4_699_999)!!.text.contains("hidden B"))
        assertEquals("", reader.at("spu/4", 4_700_000)?.text)
        assertTrue(reader.at("spu/4", 5_000_000)!!.text.contains("second indexed"))
        assertEquals(cost, reads)
    }

    /** 首次查询命中索引时同时显示未索引的重叠对白；该重叠包缺失块时长时安全退让，不返回残缺字幕。 */
    @Test
    fun firstIndexedHitIncludesTheUnindexedOverlapAndDefersIfProofFails() {
        val source = reader(fixture(overlapAtStart = true))
        val active = requireNotNull(source.at("spu/4", 1_000_000)).text
        assertTrue(active.contains("<i>English</i>") && active.contains("overlap"))
        assertTrue(!requireNotNull(source.at("spu/4", 1_100_000)).text.contains("overlap"))
        assertNull(reader(fixture(overlapAtStart = true, unknownOverlapDuration = true)).at("spu/4", 1_000_000))
    }

    /** ASS 事件使用原始字体、位置、动画及原始时钟；支持含字体附件的容器，遇到自定义列序、编码变换或时间偏移交回原容器。 */
    @Test
    fun styledEventKeepsOriginalClockAndDefersWhenContextIsMissing() {
        val styled = requireNotNull(reader(fixture(codec = "S_TEXT/ASS")).at("spu/4", 510_000))
        assertTrue(styled.text.contains("[V4+ Styles]"))
        val expected = "Dialogue: 1,0:00:00.50,0:00:04.50,Default,Name,0,0,0,,{\\fad(200,80)}A,B"
        assertTrue(styled.text.contains(expected))
        assertEquals(510_000L, styled.renderTimeUs)
        assertNotNull(reader(fixture(codec = "S_TEXT/ASS", attachments = true)).at("spu/4", 510_000))
        assertNull(reader(fixture(codec = "S_TEXT/ASS", customColumns = true)).at("spu/4", 510_000))
        assertNull(reader(fixture(transformed = true)).at("spu/4", 510_000))
        assertNull(reader(fixture(offset = true)).at("spu/4", 510_000))
        assertNull(reader(fixture(withIndex = false)).at("spu/4", 510_000))
        assertNull(reader(fixture(chainedHead = true)).at("spu/4", 510_000))
        assertNull(reader(fixture(unknownDuration = true)).at("spu/4", 4_550_000))
    }

    /** 构造包含 TrueType 字体、OpenType 字体与 JPEG 封面的 Matroska 附件表，验证仅提取字体并完整保留字节内容。 */
    @Test
    fun fontAttachments_extractsEmbeddedFontsAndSkipsNonFontFiles() {
        val ttfPayload = byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x11, 0x22, 0x33)
        val otfPayload = "OTTO-TEST-FONT".toByteArray()
        val coverPayload = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())

        fun attachedFile(
            name: String,
            mime: String,
            data: ByteArray,
        ) = element(
            0x61a7,
            element(0x466e, name.toByteArray()) +
                element(0x4660, mime.toByteArray()) +
                element(0x465c, data),
        )

        val attachmentsElement =
            element(
                0x1941a469,
                attachedFile("CustomSans.ttf", "application/x-truetype-font", ttfPayload) +
                    attachedFile("cover.jpg", "image/jpeg", coverPayload) +
                    attachedFile("TitleFont.otf", "application/octet-stream", otfPayload),
            )
        val info = element(0x1549a966, element(0x2ad7b1, uint(1_000_000)))
        val tracks = element(0x1654ae6b, fixtureSubtitleTrack("S_TEXT/ASS", transformed = false, offset = false, customColumns = false))
        val cluster = element(0x1f43b675, element(0xe7, uint(0)))

        fun seekEntry(
            id: Int,
            at: Int,
        ) = element(0x4dbb, element(0x53ab, uint(id)) + element(0x53ac, uint(at)))

        val dummyHead = element(0x114d9b74, seekEntry(0x1941a469, 0))
        val attachmentsOffset = dummyHead.size + info.size + tracks.size + cluster.size
        val seekHead = element(0x114d9b74, seekEntry(0x1941a469, attachmentsOffset))
        val container = element(0x1a45dfa3, byteArrayOf()) + element(0x18538067, seekHead + info + tracks + cluster + attachmentsElement)

        val extracted = reader(container).fontAttachments()
        assertEquals(2, extracted.size)
        assertEquals("CustomSans.ttf", extracted[0].name)
        assertTrue(ttfPayload.contentEquals(extracted[0].data))
        assertEquals("TitleFont.otf", extracted[1].name)
        assertTrue(otfPayload.contentEquals(extracted[1].data))
    }

    /** 旧式 `S_TEXT/SSA` 轨在保留 `[V4 Styles]` 与 `Marked=` 字段重建独立字幕后按原始时钟采样。 */
    @Test
    fun legacySsaV4Track_reconstructsMarkedDialogueWithStyles() {
        val styled = requireNotNull(reader(fixture(codec = "S_TEXT/SSA")).at("spu/4", 510_000))
        assertEquals("ssa", styled.extension)
        assertTrue(styled.text.contains("[V4 Styles]"))
        assertTrue(styled.text.contains("Dialogue: Marked=1,0:00:00.50,0:00:04.50,Default,Name,0,0,0,,A,B"))
        assertEquals(510_000L, styled.renderTimeUs)
    }

    /** 跨越多块约 20 KB 音视频载荷的大簇（总跨度约 400 KB）按 64 KB 分页读取，仅需少数几次请求即可完成核对。 */
    @Test
    fun largeClusterWithSpacedMediaBlocks_verifiesCaptionsWithinFewPageReads() {
        val data = fixture(spacedMediaBlocks = 20, spacedMediaBytes = 20_000)
        var reads = 0
        val reader =
            IndexedMatroskaCaptions(data.size.toLong()) { offset, count ->
                reads++
                data.copyOfRange(offset.toInt(), offset.toInt() + count)
            }
        val hit = requireNotNull(reader.at("spu/4", 500_000))
        assertTrue(hit.text.contains("<i>English</i>"))
        assertTrue("期望 64 KB 分页总读取次数 <= 10，实际为 $reads", reads <= 10)
        val afterFirstHit = reads
        assertEquals("", reader.at("spu/4", 4_500_000)?.text)
        assertEquals(afterFirstHit, reads)
    }

    /** Matroska 轨号可以不连续且不按数值排列，Android 提取器仍按文件中的视频 TrackEntry 排列。 */
    @Test
    fun videoTrackNumbersFollowContainerOrderAndExcludeAudioAndSubtitles() {
        fun track(
            number: Int,
            type: Int,
        ) = element(0xae, element(0xd7, uint(number)) + element(0x83, uint(type)))
        val tracks = element(0x1654ae6b, track(9, 1) + track(2, 2) + track(3, 1) + track(5, 17))
        val bytes = element(0x1a45dfa3, byteArrayOf()) + element(0x18538067, tracks)
        assertEquals(listOf(9, 3), reader(bytes).videoTrackNumbers())
        assertNull(reader(bytes.copyOf(bytes.size - 1)).videoTrackNumbers())
    }

    private fun reader(bytes: ByteArray) =
        IndexedMatroskaCaptions(bytes.size.toLong()) { offset, count ->
            bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }

    private fun fixtureSubtitleTrack(codec: String, transformed: Boolean, offset: Boolean, customColumns: Boolean): ByteArray {
        val header =
            if (codec == "S_TEXT/SSA") {
                "[Script Info]\n[V4 Styles]\nStyle: Default,Serif\n[Events]\n" +
                    "Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
            } else {
                "[Script Info]\n[V4+ Styles]\nStyle: Default,Serif\n[Events]\n" +
                    "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
            }
        val codecPrivate = if (customColumns) header.replace("Style, Name", "Name, Style") else header
        return element(
                0xae,
                element(0xd7, uint(4)) + element(0x83, uint(17)) + element(0x86, codec.toByteArray()) +
                    (if (codec in setOf("S_TEXT/ASS", "S_TEXT/SSA")) element(0x63a2, codecPrivate.toByteArray()) else byteArrayOf()) +
                    (if (transformed) element(0x6d80, byteArrayOf()) else byteArrayOf()) +
                    (if (offset) element(0x537f, uint(100)) else byteArrayOf()),
            )
    }

    private fun fixturePacket(
        start: Int,
        duration: Int?,
        text: String,
    ): ByteArray {
        require(start in Short.MIN_VALUE..Short.MAX_VALUE)
        val prefix = byteArrayOf(0x84.toByte(), (start ushr 8).toByte(), start.toByte(), 0)
        return element(
            0xa0,
            element(0xa1, prefix + text.toByteArray()) +
                (duration?.let { element(0x9b, uint(it)) } ?: byteArrayOf()),
        )
    }

    private fun fixtureLeadPadding(
        spacedMediaBlocks: Int,
        spacedMediaBytes: Int,
    ): ByteArray {
        if (spacedMediaBlocks <= 0 || spacedMediaBytes <= 0) {
            return element(0xec, ByteArray(600_000))
        }
        val payload = byteArrayOf(0x81.toByte(), 0, 0, 0) + ByteArray(spacedMediaBytes)
        val block = element(0xa3, payload)
        return ByteArray(spacedMediaBlocks * block.size).also { out ->
            for (i in 0 until spacedMediaBlocks) {
                block.copyInto(out, i * block.size)
            }
        }
    }

    private fun fixture(
        codec: String = "S_TEXT/UTF8",
        cueDuration: Int? = 4000,
        attachments: Boolean = false,
        transformed: Boolean = false,
        offset: Boolean = false,
        withIndex: Boolean = true,
        customColumns: Boolean = false,
        chainedHead: Boolean = false,
        unknownDuration: Boolean = false,
        unknownOverlapDuration: Boolean = false,
        overlapAtStart: Boolean = false,
        spacedMediaBlocks: Int = 0,
        spacedMediaBytes: Int = 0,
    ): ByteArray {
        val info = element(0x1549a966, element(0x2ad7b1, uint(1_000_000)))
        val track = fixtureSubtitleTrack(codec, transformed, offset, customColumns)
        val tracks = element(0x1654ae6b, track)
        val leadPadding = fixtureLeadPadding(spacedMediaBlocks, spacedMediaBytes)
        val lead = element(0xe7, uint(0)) + fixturePacket(450, 50, "not indexed") + leadPadding
        val text =
            when (codec) {
                "S_TEXT/ASS" -> "0,1,Default,Name,0,0,0,,{\\fad(200,80)}A,B"
                "S_TEXT/SSA" -> "0,Marked=1,Default,Name,0,0,0,,A,B"
                else -> "<i>English</i>"
            }
        val overlap =
            if (overlapAtStart) {
                fixturePacket(900, if (unknownOverlapDuration) null else 200, "overlap")
            } else {
                byteArrayOf()
            }
        val hiddenADuration = if (unknownDuration) null else 100
        val beforeSecond =
            lead +
                fixturePacket(500, 4000, text) +
                overlap +
                fixturePacket(4600, hiddenADuration, "hidden A") +
                fixturePacket(4650, 50, "hidden B")
        val cluster = element(0x1f43b675, beforeSecond + fixturePacket(5000, 1000, "second indexed"))

        fun cues(clusterAt: Int): ByteArray {
            val location =
                element(0xf7, uint(4)) + element(0xf1, uint(clusterAt)) + element(0xf0, uint(lead.size)) +
                    (cueDuration?.let { element(0xb2, uint(it)) } ?: byteArrayOf())
            val next =
                element(0xf7, uint(4)) + element(0xf1, uint(clusterAt)) + element(0xf0, uint(beforeSecond.size)) +
                    element(0xb2, uint(1000))
            val first = element(0xbb, element(0xb3, uint(500)) + element(0xb7, location))
            return element(0x1c53bb6b, first + element(0xbb, element(0xb3, uint(5000)) + element(0xb7, next)))
        }
        val indexSize = if (withIndex) cues(0).size else 0
        val secondaryHead = if (chainedHead) element(0x114d9b74, byteArrayOf()) else byteArrayOf()
        val files = if (attachments) element(0x1941a469, byteArrayOf()) else byteArrayOf()

        fun directory(infoAt: Int): ByteArray {
            fun entry(
                id: Int,
                at: Int,
            ) = element(0x4dbb, element(0x53ab, uint(id)) + element(0x53ac, uint(at)))
            val cueAt = infoAt + info.size + tracks.size + cluster.size
            val chainedHeadAt = cueAt + indexSize
            val attachmentsAt = chainedHeadAt + secondaryHead.size
            return element(
                0x114d9b74,
                entry(0x1549a966, infoAt) + entry(0x1654ae6b, infoAt + info.size) +
                    (if (withIndex) entry(0x1c53bb6b, cueAt) else byteArrayOf()) +
                    (if (chainedHead) entry(0x114d9b74, chainedHeadAt) else byteArrayOf()) +
                    (if (attachments) entry(0x1941a469, attachmentsAt) else byteArrayOf()),
            )
        }
        val head = directory(directory(0).size)
        val index = if (withIndex) cues(head.size + info.size + tracks.size) else byteArrayOf()
        val body = head + info + tracks + cluster + index + secondaryHead + files
        return element(0x1a45dfa3, byteArrayOf()) + element(0x18538067, body)
    }

    private fun uint(n: Int) = ByteArray(4) { (n ushr (24 - 8 * it)).toByte() }

    private fun element(
        id: Int,
        body: ByteArray,
    ): ByteArray {
        val name = uint(id).dropWhile { it == 0.toByte() }.toByteArray()
        val size = uint(body.size)
        size[0] = (size[0].toInt() or 0x10).toByte()
        return name + size + body
    }
}
