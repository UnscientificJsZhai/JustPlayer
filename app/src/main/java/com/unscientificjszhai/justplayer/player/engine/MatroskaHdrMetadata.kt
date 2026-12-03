package com.unscientificjszhai.justplayer.player.engine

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
    private const val EBML = 0x1a45dfa3
    private const val SEGMENT = 0x18538067
    private const val TRACKS = 0x1654ae6b
    private const val TRACK_ENTRY = 0xae
    private const val TRACK_TYPE = 0x83
    private const val VIDEO = 0xe0
    private const val COLOUR = 0x55b0
    private const val PRIMARIES = 0x55bb
    private const val TRANSFER = 0x55ba
    private const val VOID = 0xec
    private const val CRC = 0xbf
    private const val SEEK_HEAD = 0x114d9b74
    private const val SEEK = 0x4dbb
    private const val SEEK_POSITION = 0x53ac
    private const val CLUSTER = 0x1f43b675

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
        if (videoTrackOrdinal < 0 || primaries !in 1..255 || transfer !in 1..255 || header.size > MAX_HEADER_BYTES) return null
        return try {
            val reader = Reader(header)
            val ebml = reader.read(0)
            if (ebml.id != EBML) return null
            val segment = reader.read(ebml.end)
            if (segment.id != SEGMENT) return null
            val roots = mutableListOf<Element>()
            var position = segment.data
            val segmentEnd = minOf(segment.end, header.size)
            while (position < segmentEnd) {
                // 前缀可在下一个元素头部中间终止。先保留已完整读入的元素。
                val element = runCatching { reader.read(position) }.getOrNull() ?: break
                if (element.id == CRC) return null
                if (element.id == CLUSTER || element.end > segmentEnd) break
                roots += element
                position = element.end
            }
            val tracks = roots.firstOrNull { it.id == TRACKS } ?: return null
            reader.patchTracks(segment.data, roots, tracks, videoTrackOrdinal, primaries, transfer)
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
            val idWidth = width(at, 4)
            val sizeAt = at + idWidth
            val sizeWidth = width(sizeAt, 8)
            val data = sizeAt + sizeWidth
            require(data <= bytes.size)
            var id = 0
            for (i in at until sizeAt) id = (id shl 8) or (bytes[i].toInt() and 255)
            var size = (bytes[sizeAt].toInt() and (0xff ushr sizeWidth)).toLong()
            for (i in sizeAt + 1 until data) size = (size shl 8) or (bytes[i].toLong() and 255)
            val unknown = size == (1L shl (7 * sizeWidth)) - 1
            require(!unknown || id == SEGMENT || id == CLUSTER)
            val end = if (unknown) Int.MAX_VALUE else (data + size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return Element(id, at, data, end)
        }

        private fun width(
            at: Int,
            max: Int,
        ): Int {
            require(at in bytes.indices)
            val value = bytes[at].toInt() and 255
            return (1..max).firstOrNull { value and (0x100 ushr it) != 0 } ?: throw IllegalArgumentException()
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
         * @param primaries 视频轨报告的色度原色编号。
         * @param transfer 视频轨报告的传递特性编号。
         * @return 保留簇偏移的字节补丁；无需修改或无法放入新字段时为空。
         */
        fun patchTracks(
            segmentStart: Int,
            roots: List<Element>,
            tracks: Element,
            ordinal: Int,
            primaries: Int,
            transfer: Int,
        ): MatroskaHeaderPatch? {
            val entries = children(tracks).filter { it.id == TRACK_ENTRY }
            val entry =
                entries.filter { track -> children(track).any { it.id == TRACK_TYPE && unsigned(it) == 1L } }.getOrNull(ordinal)
                    ?: return null
            val video = children(entry).singleOrNull { it.id == VIDEO } ?: return null
            val colors = children(video).filter { it.id == COLOUR }
            require(colors.size <= 1)
            val colour = colors.singleOrNull()
            val fields = colour?.let(::children).orEmpty()
            val additions = ByteArrayOutputStream()
            for ((id, value) in listOf(PRIMARIES to primaries, TRANSFER to transfer)) {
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
            val videoBytes = if (colour == null) rebuild(video, append = colorBytes) else rebuild(video, replace = colour to colorBytes)
            val entryBytes = rebuild(entry, replace = video to videoBytes)
            val parts = parts(tracks, entry to entryBytes)
            val occupied = parts.sumOf { it.second.size }
            val remaining = tracks.end - tracks.data - occupied
            if (remaining < 0) {
                return borrowSegmentPadding(segmentStart, roots, tracks, payload(parts))
            }
            if (remaining == 1) {
                // Void 最少需要两个字节。用等价的长一字节长度字段保存 TrackEntry。
                val index = parts.indexOfFirst { it.first == entry }
                val idWidth = width(entry.start, 4)
                val encodedWidth = vintWidth(entryBytes[idWidth])
                val content = entryBytes.copyOfRange(idWidth + encodedWidth, entryBytes.size)
                parts[index] = entry to element(entry.id, content, encodedWidth + 1)
            } else if (remaining >= 2) {
                parts += null to void(remaining)
            }
            val payload = payload(parts)
            require(payload.size == tracks.end - tracks.data)
            return MatroskaHeaderPatch(tracks.data, payload)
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
                if (target < 0 || target > Int.MAX_VALUE - segmentStart) continue
                val adjusted = shifts[segmentStart + target.toInt()]?.minus(segmentStart) ?: continue
                if (adjusted.toLong() == target) continue
                val width = field.end - field.data
                require(width >= 4 || adjusted < (1 shl (width * 8)))
                for (i in 0 until width) output[field.end - head.start - i - 1] = (adjusted.toLong() ushr (8 * i)).toByte()
                refreshCrc(output, head.start, seek)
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
            require(crc.end - crc.data == 4)
            val sum = CRC32()
            sum.update(output, master.data - start, crc.start - master.data)
            sum.update(output, crc.end - start, master.end - crc.end)
            for (i in 0..3) output[crc.data - start + i] = (sum.value ushr (8 * i)).toByte()
        }

        private fun unsigned(e: Element): Long {
            require(e.end - e.data in 1..8)
            var value = 0L
            for (i in e.data until e.end) value = (value shl 8) or (bytes[i].toLong() and 255)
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
                require(info != null && info.end - info.data == 4)
                val sum = CRC32()
                parts.filter { it.first?.id != CRC }.forEach { sum.update(it.second) }
                for (i in 0..3) bytes[info.data - info.start + i] = (sum.value ushr (8 * i)).toByte()
            }
            return ByteArrayOutputStream().apply { parts.forEach { write(it.second) } }.toByteArray()
        }

        private fun vintWidth(first: Byte): Int = Integer.numberOfLeadingZeros(first.toInt() and 255) - 23

        private fun void(total: Int): ByteArray {
            val width = (1..8).first { total - 1 - it >= 0 && total - 1 - it < (1L shl (7 * it)) - 1 }
            return element(VOID, ByteArray(total - 1 - width), width)
        }

        private fun element(
            id: Int,
            content: ByteArray,
            width: Int = (1..8).first { content.size < (1L shl (7 * it)) - 1 },
        ): ByteArray {
            val idWidth = (32 - Integer.numberOfLeadingZeros(id) + 7) / 8
            val size = content.size.toLong() or (1L shl (7 * width))
            return ByteArray(idWidth + width + content.size).also { out ->
                for (i in 0 until idWidth) out[i] = (id ushr (8 * (idWidth - i - 1))).toByte()
                for (i in 0 until width) out[idWidth + i] = (size ushr (8 * (width - i - 1))).toByte()
                content.copyInto(out, idWidth + width)
            }
        }
    }
}
