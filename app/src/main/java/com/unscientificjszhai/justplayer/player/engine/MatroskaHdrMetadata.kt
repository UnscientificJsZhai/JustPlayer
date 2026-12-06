package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CLUSTER
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.COLOUR
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CRC
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.EBML
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.PRIMARIES
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SEEK
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SEEK_HEAD
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SEEK_POSITION
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SEGMENT
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TRACKS
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TRACK_ENTRY
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TRACK_TYPE
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TRANSFER
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.VIDEO
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.VOID
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * 等长覆盖 Matroska 头部，保留 Cluster 及媒体载荷的位置，使 Cues 继续指向原有的簇。
 *
 * @param start 补丁首字节在文件中的绝对偏移。
 * @param replacement 覆盖原区间时使用的字节。
 */
class MatroskaHeaderPatch internal constructor(
    private val start: Int,
    private val replacement: ByteArray,
) {
    /**
     * 将补丁与本次读取相交的部分写回缓冲区。
     *
     * @param offset 本次读取在文件中的起始字节偏移。
     * @param buffer 保存已读取文件内容的缓冲区。
     * @param bufferOffset 本次数据在缓冲区中的起始下标。
     * @param length 本次读取的有效字节数。
     */
    fun apply(
        offset: Long,
        buffer: ByteArray,
        bufferOffset: Int,
        length: Int,
    ) {
        require(offset >= 0 && bufferOffset >= 0 && length in 0..buffer.size - bufferOffset)
        if (offset >= start.toLong() + replacement.size || offset < start.toLong() - length || length == 0) return
        val from = maxOf(start.toLong(), offset)
        val count = minOf(replacement.size - (from - start).toInt(), length - (from - offset).toInt())
        replacement.copyInto(buffer, bufferOffset + (from - offset).toInt(), (from - start).toInt(), (from - start).toInt() + count)
    }
}

/** 根据实际视频轨的 ISO/IEC 23001-8 色彩参数补全 Matroska 头部缺失的字段。 */
object MatroskaHdrMetadata {
    const val MAX_HEADER_BYTES = 1024 * 1024

    /**
     * ISO/IEC 23001-8 色彩信息。
     *
     * @property primaries 色度原色编号。
     * @property transfer 传递特性编号。
     */
    private data class ColorParameters(
        val primaries: Int,
        val transfer: Int,
    )

    /**
     * 检查已读入的 EBML 头，为指定视频轨生成等长的色彩元数据补丁。
     *
     * @param header 从文件开头读取的字节，最多 MAX_HEADER_BYTES。
     * @param videoTrackOrdinal 目标在视频轨中的序号，从零开始。
     * @param primaries 视频轨报告的色度原色编号。
     * @param transfer 视频轨报告的传递特性编号。
     * @return 可直接覆盖的补丁；字段已齐全、值冲突或头部无法安全改写时为空。
     */
    fun patch(
        header: ByteArray,
        videoTrackOrdinal: Int,
        primaries: Int,
        transfer: Int,
    ): MatroskaHeaderPatch? {
        if (videoTrackOrdinal < 0 || header.size > MAX_HEADER_BYTES) return null
        val validCodes = 1..UByte.MAX_VALUE.toInt()
        if (primaries !in validCodes || transfer !in validCodes) return null
        return try {
            val reader = Reader(header)
            val ebml = reader.read(0)
            require(ebml.id == EBML)
            val segment = reader.read(ebml.end)
            require(segment.id == SEGMENT)
            val roots = reader.headerElements(segment)
            val tracks = roots.firstOrNull { it.id == TRACKS } ?: return null
            reader.patchTracks(segment.data, roots, tracks, videoTrackOrdinal, ColorParameters(primaries, transfer))
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * 保存 EBML 元素在输入头部中的字节范围。
     *
     * @property id EBML 元素标识。
     * @property start 元素标识首字节的偏移。
     * @property data 有效载荷首字节的偏移。
     * @property end 有效载荷的排他结束偏移；长度未知时为 Int.MAX_VALUE。
     */
    private data class Element(
        val id: Int,
        val start: Int,
        val data: Int,
        val end: Int,
    )

    /**
     * 解析给定头部中的 EBML 元素并重建受色彩字段影响的区间。
     *
     * @param bytes 从 Matroska 文件起点读取的原始字节。
     */
    private class Reader(
        private val bytes: ByteArray,
    ) {
        /**
         * 解析指定偏移处的元素标识和可变长度字段。
         *
         * @param at 元素头相对于文件起点的字节偏移。
         * @return 元素的标识、载荷起点与排他终点。
         */
        fun read(at: Int): Element {
            require(at in bytes.indices)
            val idWidth = width(at, MatroskaFormat.MAX_ID_WIDTH)
            val sizeAt = at + idWidth
            val sizeWidth = width(sizeAt, MatroskaFormat.MAX_SIZE_WIDTH)
            val data = sizeAt + sizeWidth
            require(data <= bytes.size)
            var id = 0
            for (i in at until sizeAt) id = (id shl Byte.SIZE_BITS) or bytes[i].toUByte().toInt()
            val markerMask = UByte.MAX_VALUE.toInt() ushr sizeWidth
            var size = (bytes[sizeAt].toUByte().toInt() and markerMask).toLong()
            for (i in sizeAt + 1 until data) size = (size shl Byte.SIZE_BITS) or bytes[i].toUByte().toLong()
            val unknown = size == MatroskaFormat.unknownSize(sizeWidth)
            require(!unknown || id == SEGMENT || id == CLUSTER)
            val end = if (unknown) Int.MAX_VALUE else (data + size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return Element(id, at, data, end)
        }

        /**
         * 取出 Segment 中首个 Cluster 前完整可读的元素。
         *
         * @param segment Header 中读取到的原始 Segment。
         * @return 按文件顺序排列的完整元素。
         */
        fun headerElements(segment: Element): List<Element> =
            buildList {
                var position = segment.data
                val segmentEnd = minOf(segment.end, bytes.size)
                while (position < segmentEnd) {
                    // 前缀可在下一个元素头部中间终止。先保留已完整读入的元素。
                    val element = runCatching { read(position) }.getOrNull()
                    require(element?.id != CRC)
                    if (element == null || element.id == CLUSTER || element.end > segmentEnd) break
                    add(element)
                    position = element.end
                }
            }

        private fun width(
            at: Int,
            max: Int,
        ): Int {
            require(at in bytes.indices)
            return MatroskaFormat.vintWidth(bytes[at].toUByte().toInt(), max)
        }

        private fun children(parent: Element): List<Element> {
            require(parent.end <= bytes.size)
            return buildList {
                var at = parent.data
                while (at < parent.end) {
                    val child = read(at)
                    require(child.end <= parent.end)
                    add(child)
                    at = child.end
                }
            }
        }

        /**
         * 填充目标视频轨缺失的 Colour 子字段并重新分配填充空间。
         *
         * @param segmentStart Segment 有效载荷的起始字节偏移。
         * @param roots 已完整读入的 Segment 直接子元素，按文件顺序排列。
         * @param tracks 待修改的 Tracks 元素。
         * @param ordinal 目标在所有视频轨中的零基序号。
         * @param metadata 视频轨报告的色彩参数。
         * @return 保留簇偏移的字节补丁；无需修改或无法放入新字段时为空。
         */
        fun patchTracks(
            segmentStart: Int,
            roots: List<Element>,
            tracks: Element,
            ordinal: Int,
            metadata: ColorParameters,
        ): MatroskaHeaderPatch? {
            val entries = children(tracks).filter { it.id == TRACK_ENTRY }
            val entry =
                entries.filter { track -> children(track).any { it.id == TRACK_TYPE && unsigned(it) == 1L } }.getOrNull(ordinal)
                    ?: return null
            val video = children(entry).singleOrNull { it.id == VIDEO } ?: return null
            val videoBytes = patchVideo(video, metadata) ?: return null
            val entryBytes = rebuild(entry, replace = video to videoBytes)
            val parts = parts(tracks, entry to entryBytes)
            val occupied = parts.sumOf { it.second.size }
            val remaining = tracks.end - tracks.data - occupied
            return if (remaining < 0) {
                borrowSegmentPadding(segmentStart, roots, tracks, payload(parts))
            } else {
                patchWithTrackPadding(tracks, parts, entry, entryBytes, remaining)
            }
        }

        private fun patchWithTrackPadding(
            tracks: Element,
            parts: MutableList<Pair<Element?, ByteArray>>,
            entry: Element,
            entryBytes: ByteArray,
            remaining: Int,
        ): MatroskaHeaderPatch {
            if (remaining == 1) {
                // Void 最少需要两个字节。用等价的长一字节长度字段保存 TrackEntry。
                val index = parts.indexOfFirst { it.first == entry }
                val idWidth = width(entry.start, MatroskaFormat.MAX_ID_WIDTH)
                val encodedWidth = MatroskaFormat.vintWidth(entryBytes[idWidth].toUByte().toInt(), MatroskaFormat.MAX_SIZE_WIDTH)
                val content = entryBytes.copyOfRange(idWidth + encodedWidth, entryBytes.size)
                parts[index] = entry to element(entry.id, content, encodedWidth + 1)
            } else if (remaining >= 2) {
                parts += null to void(remaining)
            }
            val payload = payload(parts)
            require(payload.size == tracks.end - tracks.data)
            return MatroskaHeaderPatch(tracks.data, payload)
        }

        private fun patchVideo(
            video: Element,
            metadata: ColorParameters,
        ): ByteArray? {
            val colors = children(video).filter { it.id == COLOUR }
            require(colors.size <= 1)
            val colour = colors.singleOrNull()
            val fields = colour?.let(::children).orEmpty()
            val additions = ByteArrayOutputStream()
            for ((id, value) in listOf(PRIMARIES to metadata.primaries, TRANSFER to metadata.transfer)) {
                val field = fields.firstOrNull { it.id == id }
                if (field == null) {
                    additions.write(element(id, byteArrayOf(value.toByte())))
                } else if (unsigned(field) != value.toLong()) {
                    return null
                }
            }
            if (additions.size() == 0) return null
            val colorBytes =
                if (colour ==
                    null
                ) {
                    element(COLOUR, additions.toByteArray())
                } else {
                    rebuild(colour, append = additions.toByteArray())
                }
            return if (colour == null) rebuild(video, append = colorBytes) else rebuild(video, replace = colour to colorBytes)
        }

        /**
         * 借用 Segment 内邻近的 Void 放置增长的 Tracks，修正移动元素的 SeekPosition 并保留 Cluster 偏移。
         *
         * @param segmentStart Segment 有效载荷的起始字节偏移。
         * @param roots 已完整读入的 Segment 直接子元素，按文件顺序排列。
         * @param tracks 待修改的 Tracks 元素。
         * @param contents 重建后的 Tracks 有效载荷。
         * @return 涵盖头部重排区间的补丁；没有合适的填充区间时为空。
         */
        private fun borrowSegmentPadding(
            segmentStart: Int,
            roots: List<Element>,
            tracks: Element,
            contents: ByteArray,
        ): MatroskaHeaderPatch? {
            val compact = element(TRACKS, contents)
            val growth = compact.size - (tracks.end - tracks.start)
            if (growth == 0) return MatroskaHeaderPatch(tracks.start, compact)
            if (growth < 0) return null
            val free =
                roots
                    .filter { it.id == VOID && (it.end - it.start - growth).let { n -> n == 0 || n >= 2 } }
                    .minByOrNull { kotlin.math.abs(it.start - tracks.start) } ?: return null
            val unused = free.end - free.start - growth
            val shifts = mutableMapOf<Int, Int>()
            var at = segmentStart
            for (root in roots) {
                shifts[root.start] = at
                at +=
                    when (root) {
                        tracks -> compact.size
                        free -> unused
                        else -> root.end - root.start
                    }
            }
            require(at == roots.last().end)
            val output = ByteArrayOutputStream(at - segmentStart)
            for (root in roots) {
                when {
                    root == tracks -> output.write(compact)
                    root == free -> if (unused > 0) output.write(void(unused))
                    root.id == SEEK_HEAD -> output.write(updatedSeekHead(root, segmentStart, shifts))
                    else -> output.write(bytes, root.start, root.end - root.start)
                }
            }
            return MatroskaHeaderPatch(segmentStart, output.toByteArray())
        }

        private fun updatedSeekHead(
            head: Element,
            segmentStart: Int,
            shifts: Map<Int, Int>,
        ): ByteArray {
            val output = bytes.copyOfRange(head.start, head.end)
            for (seek in children(head).filter { it.id == SEEK }) {
                val field = requireNotNull(children(seek).singleOrNull { it.id == SEEK_POSITION })
                val target = unsigned(field)
                val adjusted = if (target in 0..(Int.MAX_VALUE - segmentStart).toLong()) shifts[segmentStart + target.toInt()] else null
                if (adjusted != null && adjusted.toLong() - segmentStart != target) {
                    val position = adjusted - segmentStart
                    val width = field.end - field.data
                    require(width >= Int.SIZE_BYTES || position < (1 shl (width * Byte.SIZE_BITS)))
                    for (i in 0 until width) {
                        output[field.end - head.start - i - 1] = (position.toLong() ushr (Byte.SIZE_BITS * i)).toByte()
                    }
                    refreshCrc(output, head.start, seek)
                }
            }
            refreshCrc(output, head.start, head)
            return output
        }

        private fun refreshCrc(
            output: ByteArray,
            start: Int,
            master: Element,
        ) {
            val crc = children(master).firstOrNull { it.id == CRC } ?: return
            require(crc.end - crc.data == Int.SIZE_BYTES)
            val sum = CRC32()
            sum.update(output, master.data - start, crc.start - master.data)
            sum.update(output, crc.end - start, master.end - crc.end)
            for (i in 0 until Int.SIZE_BYTES) output[crc.data - start + i] = (sum.value ushr (Byte.SIZE_BITS * i)).toByte()
        }

        private fun unsigned(e: Element): Long {
            require(e.end - e.data in 1..Long.SIZE_BYTES)
            var value = 0L
            for (i in e.data until e.end) value = (value shl Byte.SIZE_BITS) or bytes[i].toUByte().toLong()
            return value
        }

        private fun parts(
            master: Element,
            replace: Pair<Element, ByteArray>? = null,
        ): MutableList<Pair<Element?, ByteArray>> =
            children(master).filter { it.id != VOID }.mapTo(mutableListOf()) {
                it to if (it == replace?.first) replace.second else bytes.copyOfRange(it.start, it.end)
            }

        private fun rebuild(
            master: Element,
            replace: Pair<Element, ByteArray>? = null,
            append: ByteArray? = null,
        ): ByteArray {
            val parts = parts(master, replace)
            if (append != null) parts += null to append
            return element(master.id, payload(parts))
        }

        private fun payload(parts: List<Pair<Element?, ByteArray>>): ByteArray {
            val crc = parts.filter { it.first?.id == CRC }
            require(crc.size <= 1)
            if (crc.isNotEmpty()) {
                val (info, bytes) = crc.single()
                require(info != null && info.end - info.data == Int.SIZE_BYTES)
                val sum = CRC32()
                parts.filter { it.first?.id != CRC }.forEach { sum.update(it.second) }
                for (i in 0 until Int.SIZE_BYTES) bytes[info.data - info.start + i] = (sum.value ushr (Byte.SIZE_BITS * i)).toByte()
            }
            return ByteArrayOutputStream().apply { parts.forEach { write(it.second) } }.toByteArray()
        }

        private fun void(total: Int): ByteArray {
            val width = (1..MatroskaFormat.MAX_SIZE_WIDTH).first { total - 1 - it in 0 until MatroskaFormat.unknownSize(it) }
            return element(VOID, ByteArray(total - 1 - width), width)
        }

        private fun element(
            id: Int,
            content: ByteArray,
            width: Int = (1..MatroskaFormat.MAX_SIZE_WIDTH).first { content.size < MatroskaFormat.unknownSize(it) },
        ): ByteArray {
            val idBits = Int.SIZE_BITS - Integer.numberOfLeadingZeros(id)
            val idWidth = (idBits + Byte.SIZE_BITS - 1) / Byte.SIZE_BITS
            val size = content.size.toLong() or (1L shl (MatroskaFormat.VINT_DATA_BITS_PER_BYTE * width))
            return ByteArray(idWidth + width + content.size).also { out ->
                for (i in 0 until idWidth) out[i] = (id ushr (Byte.SIZE_BITS * (idWidth - i - 1))).toByte()
                for (i in 0 until width) out[idWidth + i] = (size ushr (Byte.SIZE_BITS * (width - i - 1))).toByte()
                content.copyInto(out, idWidth + width)
            }
        }
    }
}
