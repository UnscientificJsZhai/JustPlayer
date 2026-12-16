package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** 用内存中的微型 Matroska 容器验证明确的字幕时间区间和不能重建时的原生后备。 */
class IndexedMatroskaCaptionsTest {
    /** 验证不含块内时长的 SimpleBlock 仅在对应 CueDuration 给出的时间区间内生效。 */
    @Test
    fun simpleBlockUsesDurationFromMatchingCue() {
        val info = element(0x1549a966, element(0x2ad7b1, uint(1_000_000)))
        val tracks = element(0x1654ae6b, fixtureSubtitleTrack())
        val lead = element(0xe7, uint(0))
        val simpleBlock = element(0xa3, byteArrayOf(0x84.toByte(), 0x01, 0xf4.toByte(), 0x00) + "OK".toByteArray())
        val cluster = element(0x1f43b675, lead + simpleBlock)
        val container =
            buildSegment { clusterAt ->
                val cuePoint =
                    element(
                        0xbb,
                        element(0xb3, uint(500)) +
                            element(
                                0xb7,
                                element(0xf7, uint(4)) +
                                    element(0xf1, uint(clusterAt)) +
                                    element(0xf0, uint(lead.size)) +
                                    element(0xb2, uint(1000)),
                            ),
                    )
                listOf(info, tracks, cluster, element(0x1c53bb6b, cuePoint))
            }
        val sample = reader(container)
        assertTrue(requireNotNull(sample.at("spu/4", 500_000)).text.contains("OK"))
        assertTrue(requireNotNull(sample.at("spu/4", 1_499_999)).text.contains("OK"))
        assertEquals("", sample.at("spu/4", 1_500_000)?.text)
    }

    /** 在起止点前后各一微秒取字，检查两端包含规则、原始格式标记和索引读取的范围。 */
    @Test
    fun actualBlockBoundariesPreserveFormattingAndSkipUnrelatedPayload() {
        val bytes = fixture()
        val reads = mutableListOf<LongRange>()
        val reader =
            IndexedMatroskaCaptions(bytes.size.toLong(), nanoTime = { 0L }) { offset, count ->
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
            IndexedMatroskaCaptions(data.size.toLong(), nanoTime = { 0L }) { pos, count ->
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
        val source = reader(fixture(overlap = fixturePacket(900, 200, "overlap")))
        val active = requireNotNull(source.at("spu/4", 1_000_000)).text
        assertTrue(active.contains("<i>English</i>") && active.contains("overlap"))
        assertTrue(!requireNotNull(source.at("spu/4", 1_100_000)).text.contains("overlap"))
        assertNull(reader(fixture(overlap = fixturePacket(900, null, "overlap"))).at("spu/4", 1_000_000))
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
        val custom = fixtureSubtitleTrack("S_TEXT/ASS", customColumns = true)
        assertNull(reader(fixture(codec = "S_TEXT/ASS", track = custom)).at("spu/4", 510_000))
        assertNull(reader(fixture(track = fixtureSubtitleTrack(transformed = true))).at("spu/4", 510_000))
        assertNull(reader(fixture(track = fixtureSubtitleTrack(offset = true))).at("spu/4", 510_000))
        assertNull(reader(fixture(withIndex = false)).at("spu/4", 510_000))
        assertNull(reader(fixture(chainedHead = true)).at("spu/4", 510_000))
        assertNull(reader(fixture(hiddenDuration = null)).at("spu/4", 4_550_000))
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
        val tracks = element(0x1654ae6b, fixtureSubtitleTrack("S_TEXT/ASS"))
        val cluster = element(0x1f43b675, element(0xe7, uint(0)))
        val container = buildSegment { listOf(info, tracks, cluster, attachmentsElement) }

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
        val data = fixture(padding = spacedMediaBlocks())
        var reads = 0
        val reader =
            IndexedMatroskaCaptions(data.size.toLong(), nanoTime = { 0L }) { offset, count ->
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
        IndexedMatroskaCaptions(bytes.size.toLong(), nanoTime = { 0L }) { offset, count ->
            bytes.copyOfRange(offset.toInt(), offset.toInt() + count)
        }

    private fun fixtureSubtitleTrack(
        codec: String = "S_TEXT/UTF8",
        transformed: Boolean = false,
        offset: Boolean = false,
        customColumns: Boolean = false,
    ): ByteArray {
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

    private fun spacedMediaBlocks(): ByteArray {
        val block = element(0xa3, byteArrayOf(0x81.toByte(), 0, 0, 0) + ByteArray(20_000))
        return ByteArray(20 * block.size).also { out ->
            repeat(20) { block.copyInto(out, it * block.size) }
        }
    }

    private fun fixture(
        codec: String = "S_TEXT/UTF8",
        cueDuration: Int? = 4000,
        attachments: Boolean = false,
        track: ByteArray = fixtureSubtitleTrack(codec),
        withIndex: Boolean = true,
        chainedHead: Boolean = false,
        hiddenDuration: Int? = 100,
        overlap: ByteArray = byteArrayOf(),
        padding: ByteArray = element(0xec, ByteArray(600_000)),
    ): ByteArray {
        val info = element(0x1549a966, element(0x2ad7b1, uint(1_000_000)))
        val tracks = element(0x1654ae6b, track)
        val lead = element(0xe7, uint(0)) + fixturePacket(450, 50, "not indexed") + padding
        val text =
            when (codec) {
                "S_TEXT/ASS" -> "0,1,Default,Name,0,0,0,,{\\fad(200,80)}A,B"
                "S_TEXT/SSA" -> "0,Marked=1,Default,Name,0,0,0,,A,B"
                else -> "<i>English</i>"
            }
        val beforeSecond =
            lead +
                fixturePacket(500, 4000, text) +
                overlap +
                fixturePacket(4600, hiddenDuration, "hidden A") +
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
        return buildSegment { clusterAt ->
            buildList {
                add(info)
                add(tracks)
                add(cluster)
                if (withIndex) add(cues(clusterAt))
                if (chainedHead) add(element(0x114d9b74, byteArrayOf()))
                if (attachments) add(element(0x1941a469, byteArrayOf()))
            }
        }
    }

    private fun buildSegment(partsForClusterAt: (Int) -> List<ByteArray>): ByteArray {
        val clusterId = uint(0x1f43b675)
        val voidId = byteArrayOf(0xec.toByte())

        // 按 EBML 首字节前导零位数读取 1..4 字节元素 ID，跳过媒体簇与 Void 后按实际顺序生成 SeekHead。
        fun directory(parts: List<ByteArray>, start: Int): ByteArray {
            var offset = start
            val entries = ByteArrayOutputStream()
            for (part in parts) {
                val idLen = ebmlIdLength(part[0])
                val id = part.copyOfRange(0, idLen)
                if (!id.contentEquals(clusterId) && !id.contentEquals(voidId)) {
                    entries.write(element(0x4dbb, element(0x53ab, id) + element(0x53ac, uint(offset))))
                }
                offset += part.size
            }
            return element(0x114d9b74, entries.toByteArray())
        }

        val initialParts = partsForClusterAt(0)
        val headSize = directory(initialParts, 0).size
        val beforeClusterSize =
            initialParts
                .takeWhile { !it.copyOfRange(0, ebmlIdLength(it[0])).contentEquals(clusterId) }
                .sumOf(ByteArray::size)
        val sections = partsForClusterAt(headSize + beforeClusterSize)
        val body = ByteArrayOutputStream()
        body.write(directory(sections, headSize))
        sections.forEach(body::write)
        return element(0x1a45dfa3, byteArrayOf()) + element(0x18538067, body.toByteArray())
    }

    private fun ebmlIdLength(firstByte: Byte): Int {
        val unsigned = firstByte.toInt() and 0xFF
        val len = Integer.numberOfLeadingZeros(unsigned shl 24) + 1
        require(len in 1..4) { "非法顶层 EBML ID 首字节: 0x${unsigned.toString(16)}" }
        return len
    }

    private fun uint(n: Int) = ByteArray(4) { (n ushr (24 - 8 * it)).toByte() }

    private fun element(
        id: Int,
        body: ByteArray,
    ): ByteArray {
        require(body.size < 0x0FFF_FFFF) { "4 字节 EBML VINT 长度越界: ${body.size}" }
        val name = uint(id).dropWhile { it == 0.toByte() }.toByteArray()
        val size = uint(body.size)
        size[0] = (size[0].toInt() or 0x10).toByte()
        return name + size + body
    }
}
