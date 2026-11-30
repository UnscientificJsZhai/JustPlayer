package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.zip.CRC32

/** 验证补全 Matroska 轨道的 HDR 色彩信息时，文件偏移、媒体载荷和校验值保持有效。 */
class MatroskaHdrMetadataTest {
    // EBML、未知长度 Segment、一个视频 Track 和首个 Cluster 的最小样本。
    private val header = hex("1a45dfa3 80 18538067 ff")
    private val cluster = hex("1f43b675 87 e78100 a3820102")
    private val noPadTrack = hex("1654ae6b 8b ae89 838101 e084 55b081ec")
    private val track = hex("1654ae6b 8a ae88 838101 e083 55b080")
    private val color = hex("55bb8109 55ba8110")

    /** 用小字节块应用色彩补丁，检查文件长度与 Cluster 载荷保持一致、轨道 CRC 随内容重算，并确认修复后的元数据无需重复补写。 */
    @Test fun chunkedRangesKeepPayloadAndRecomputeTrackCrc() {
        val tracks = hex("1654ae6b 9a bf8400000000 ae92 838101 e083 55b080 ec880000000000000000")
        val file = header + tracks + cluster
        val patched = copyWithPatch(file)
        assertEquals(file.size, patched.size)
        assertArrayEquals(cluster, patched.takeLast(cluster.size).toByteArray())
        assertNotNull(patched.locate(color))
        val crcElement = requireNotNull(patched.locate(hex("bf84")))
        val crc = CRC32().apply { update(patched, crcElement + 6, header.size + tracks.size - crcElement - 6) }
        for (i in 0..3) assertEquals((crc.value ushr (8 * i)).toByte(), patched[crcElement + 2 + i])
        assertNull(MatroskaHdrMetadata.patch(patched, 0, 9, 16))
    }

    /** 利用轨道前的空闲元素腾出色彩字段空间，检查 SeekHead 指向移动后的轨道，而 Cluster 仍位于原偏移。 */
    @Test fun segmentVoidBeforeTracksRelocatesSeekTargetAndPreservesCueOffsets() {
        // SeekHead 指向 Tracks；其后为 Void 和 Info。Tracks 向前移动，Cluster 保持原地址。
        val seek = hex("114d9b74 8e 4dbb8b 53ab841654ae6b 53ac8100")
        val padding = hex("ec8a00000000000000000000")
        val info = hex("1549a96680")
        seek[seek.lastIndex] = (seek.size + padding.size + info.size).toByte()
        val file = header + seek + padding + info + track + cluster
        val patched = copyWithPatch(file)
        val target = header.size + (patched[header.size + seek.lastIndex].toInt() and 255)
        assertArrayEquals(hex("1654ae6b"), patched.copyOfRange(target, target + 4))
        assertEquals(header.size + seek.size + padding.size + info.size - color.size, target)
        assertNotNull(patched.locate(color))
        assertArrayEquals(cluster, patched.takeLast(cluster.size).toByteArray())
    }

    /** 提供恰好够用的轨道后置空闲元素，确认能写入色彩字段且 Cluster 保留原位置和内容。 */
    @Test fun segmentVoidAfterTracksSupportsExactFitWithoutMovingCluster() {
        val file = header + track + hex("ec86000000000000") + cluster
        val patched = copyWithPatch(file)
        assertNotNull(patched.locate(color))
        assertArrayEquals(cluster, patched.takeLast(cluster.size).toByteArray())
    }

    /** 传入被截断的头部、无法扩展的轨道或相互冲突的色彩信息，确认不会生成修补方案。 */
    @Test fun truncatedConflictingAndUnextendibleHeadersStayUntouched() {
        assertNull(MatroskaHdrMetadata.patch(header + track, 1, 9, 16))
        assertNull(MatroskaHdrMetadata.patch(header + noPadTrack, 0, 9, 16))
        assertNull(MatroskaHdrMetadata.patch((header + track).copyOf(header.size + 5), 0, 9, 16))
        assertNull(MatroskaHdrMetadata.patch(header + track + cluster, 0, 9, 16))
        val corrected = copyWithPatch(header + track + hex("ec86000000000000") + cluster)
        assertNull(MatroskaHdrMetadata.patch(corrected, 0, 1, 16))
    }

    private fun copyWithPatch(input: ByteArray): ByteArray {
        val patch = requireNotNull(MatroskaHdrMetadata.patch(input, 0, 9, 16))
        val out = ByteArray(input.size)
        for (at in input.indices step 3) {
            val n = minOf(3, input.size - at)
            val buffer = ByteArray(n + 2) { 0x42 }
            input.copyInto(buffer, 1, at, at + n)
            patch.apply(at.toLong(), buffer, 1, n)
            assertEquals(0x42.toByte(), buffer.first())
            assertEquals(0x42.toByte(), buffer.last())
            buffer.copyInto(out, at, 1, 1 + n)
        }
        patch.apply(Long.MAX_VALUE, ByteArray(0), 0, 0)
        return out
    }

    private fun ByteArray.locate(pattern: ByteArray): Int? =
        indices.firstOrNull { at ->
            at + pattern.size <= size &&
                pattern.indices.all { this[at + it] == pattern[it] }
        }

    private fun hex(value: String) =
        value
            .replace(" ", "")
            .chunked(2)
            .map { it.toInt(16).toByte() }
            .toByteArray()
}
