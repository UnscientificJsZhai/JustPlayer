package com.unscientificjszhai.justplayer.player.engine

import java.nio.ByteBuffer
import java.util.Locale

/**
 * 利用 Matroska 的 SeekHead 与 Cues 读取选定文本轨的字幕包。
 * 定位表、页缓存和每次调用的 I/O 预算均有上限，视频与音频包不参与扫描。
 *
 * @param length 允许寻址的原容器字节数。
 * @param readAt 独立读取指定偏移的指定字节数；短读视为不可用。
 */
internal class IndexedMatroskaCaptions(
    private val length: Long,
    private val readAt: (offset: Long, count: Int) -> ByteArray,
) {
    /**
     * 保留文本格式与动画时钟的单轨字幕。
     *
     * @property extension VLC 解复用时使用的文件扩展名。
     * @property text 字幕正文及原轨样式，空字符串表示经真实块完整核实的无字幕区间。
     * @property renderTimeUs 合成器应当采样的时间，单位微秒。
     */
    data class Sidecar(
        val extension: String,
        val text: String,
        val renderTimeUs: Long,
    )

    /**
     * EBML 元素的载荷区间。
     * @property id 原始元素标识。
     * @property data 首个载荷字节。
     * @property end 载荷结束后的第一个位置。
     */
    private data class Element(
        val id: Int,
        val data: Long,
        val end: Long,
    )

    /**
     * 字幕定位表里的一项。
     * @property time 起始 Segment Tick。
     * @property duration 可选的 CueDuration，单位为 Segment Tick。
     * @property cluster Cluster 的绝对字节偏移。
     * @property relative 块相对 Cluster 载荷起点的偏移。
     */
    private data class Cue(
        val time: Long,
        val duration: Long?,
        val cluster: Long,
        val relative: Long,
    )

    /**
     * 经字幕块头和时长核对的字幕包。
     * @property start 包含的起点，单位为 Segment Tick。
     * @property stop 排他的终点，单位为 Segment Tick。
     * @property text 未改写的 UTF-8 载荷。
     */
    private data class Packet(
        val start: Long,
        val stop: Long,
        val text: String,
    )

    /**
     * 复用同一轨道和容器的定位信息。
     * @property scaleNs 每个 Segment Tick 的纳秒数。
     * @property codec Matroska 文本轨 CodecID。
     * @property header ASS/SSA 原始 CodecPrivate，普通文本无样式头。
     * @property cues 所选轨道的定位项。
     * @property segment 包含这些簇和索引的原始 Segment。
     */
    private data class Index(
        val scaleNs: Long,
        val codec: String,
        val header: String,
        val cues: List<Cue>,
        val segment: Element,
    )

    /**
     * 缓存原始块核实过的字幕，重复逐帧不再访问远端。
     * @property from 已核实范围包含的起始时间，单位为 Segment Tick。
     * @property until 第一处未核实的可能起始时间，单位为 Segment Tick。
     * @property packets 核实时间内可能生效的所有字幕，包括未被 Cues 引用的块。
     */
    private data class Checked(
        val from: Long,
        val until: Long,
        val packets: List<Packet>,
    )

    private val pages =
        object : LinkedHashMap<Long, ByteArray>(48, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean = size > MAX_CACHED_PAGES
        }
    private val indices = mutableMapOf<Int, Index>()
    private val checked = mutableMapOf<Int, Checked>()
    private val retryAfterNs = mutableMapOf<Int, Long>()
    private var videoNumbers: List<Int>? = null
    private var checking = false
    private var deadlineNs = 0L
    private var readsLeft = 0
    private var elementsLeft = 0

    /** 按 TrackEntry 的文件顺序返回视频 TrackNumber，供不公开 Matroska 轨号的提取器对齐。 */
    fun videoTrackNumbers(): List<Int>? {
        videoNumbers?.let { return it }
        return try {
            readsLeft = 64
            elementsLeft = 32_768
            val ebml = element(0, length)
            require(ebml.id == 0x1a45dfa3)
            val segment = children(Element(0, ebml.end, length)).first { it.id == 0x18538067 }
            val tracks =
                children(segment).takeWhile { it.id != 0x1f43b675 }.firstNotNullOf { item ->
                    when (item.id) {
                        0x1654ae6b -> {
                            item
                        }

                        0x114d9b74 -> {
                            seekTargets(segment, item)[0x1654ae6b]?.let { offset ->
                                element(offset, segment.end).also { require(it.id == 0x1654ae6b) }
                            }
                        }

                        else -> {
                            null
                        }
                    }
                }
            val numbers =
                trackEntries(tracks)
                    .filter { uint(it.getValue(0x83)) == 1L }
                    .map {
                        val number = uint(it.getValue(0xd7))
                        require(number in 1..Int.MAX_VALUE.toLong())
                        number.toInt()
                    }.toList()
            require(numbers.distinct().size == numbers.size)
            numbers.also { videoNumbers = it }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 定位半开时间区间内的文本包；没有可信结果时保留原容器解码路径。
     *
     * @param trackId VLC 的原容器字幕轨标识。
     * @param timeUs 已校正用户延迟的播放时间，单位微秒。
     * @return 可供 VLC 选取首轨渲染的独立字幕，未命中或格式不可可靠重建时为空。
     */
    fun at(
        trackId: String,
        timeUs: Long,
    ): Sidecar? {
        if (!trackId.startsWith("spu/") || timeUs < 0 || length < 8) return null
        val number = trackId.substringAfter('/').toIntOrNull()?.takeIf { it > 0 } ?: return null
        return try {
            readsLeft = 64
            elementsLeft = 32_768
            val index = indices.getOrPut(number) { index(number) }
            val tick = Math.multiplyExact(timeUs, 1000L) / index.scaleNs
            val proof =
                checked[number]?.takeIf { tick in it.from until it.until } ?: run {
                    // Cues 可能漏掉与已索引包重叠的字幕。首次定位不论是否命中，都先核对可能生效的实际块。
                    val now = System.nanoTime()
                    if (retryAfterNs[number]?.let { now < it } == true) return null
                    retryAfterNs[number] = now + 8_000_000_000L
                    verifyBlocks(index, number, tick).also {
                        retryAfterNs.remove(number)
                        checked[number] = it
                    }
                }
            val active = proof.packets.filter { tick in it.start until it.stop }
            if (active.isEmpty()) return Sidecar("", "", 0)
            require(active.size <= 64)
            if (index.codec == "S_TEXT/UTF8") {
                val srt =
                    active
                        .mapIndexed { i, packet ->
                            require(packet.text.isNotBlank() && !Regex("\\n[ \\t\\r]*\\n").containsMatchIn(packet.text))
                            "${i + 1}\n00:00:00,000 --> 00:00:05,000\n${packet.text}\n"
                        }.joinToString("\n")
                Sidecar("srt", srt, 2_000_000L)
            } else {
                styled(index, active, timeUs)
            }
        } catch (_: Exception) {
            null
        } finally {
            checking = false
        }
    }

    private fun verifyBlocks(
        index: Index,
        track: Int,
        tick: Long,
    ): Checked {
        require(index.segment.end == length)
        checking = true
        readsLeft = 384
        deadlineNs = System.nanoTime() + 3_000_000_000L
        var until = Long.MAX_VALUE
        val packets = mutableListOf<Packet>()
        var characters = 0
        var clusters = 0
        var trailingAfterTick = 0
        val locations = index.cues.associateBy { it.cluster to it.relative }
        val lookbackTicks = 900_000_000_000L / index.scaleNs
        val anchor = if (tick > lookbackTicks) index.cues.lastOrNull { it.time <= tick - lookbackTicks } else null
        val from = anchor?.time ?: 0L
        var pos = anchor?.cluster ?: index.segment.data
        while (pos < index.segment.end) {
            val cluster = element(pos, index.segment.end)
            if (cluster.id == 0x1f43b675) {
                require(++clusters <= 16_384)
                val base = uint(children(cluster).first { it.id == 0xe7 })
                // 块时间戳是有符号 16 位。后一个簇也可能包含更早开始的字幕。
                val earliest = base - 32_768L
                if (earliest > tick) {
                    until = minOf(until, earliest)
                    if (++trailingAfterTick >= 2) break
                } else {
                    trailingAfterTick = 0
                    var cursor = cluster.data
                    while (cursor < cluster.end) {
                        val item = element(cursor, cluster.end)
                        if (item.id == 0xa0 || item.id == 0xa3) {
                            val cue = locations[pos to (cursor - cluster.data)]
                            val result = packetAt(item, base, track, cue)
                            if (result != null) {
                                characters += result.text.length
                                require(packets.size < 512 && characters <= 256_000)
                                packets += result
                            } else {
                                require(cue == null)
                            }
                        }
                        cursor = item.end
                    }
                }
            }
            pos = cluster.end
        }
        require(clusters > 0)
        return Checked(from, until, packets)
    }

    private fun styled(
        index: Index,
        active: List<Packet>,
        timeUs: Long,
    ): Sidecar {
        val ass = index.codec == "S_TEXT/ASS"
        val lines =
            active.sortedBy { it.text.substringBefore(',').toInt() }.map { packet ->
                // Matroska 的前两栏是 ReadOrder、Layer；其余含 Effect、Text 可含逗号及绘图命令。
                val fields = packet.text.split(',', limit = 9)
                require(fields.size == 9)
                val layer = if (ass) fields[1].toInt().toString() else "Marked=" + fields[1].removePrefix("Marked=").ifEmpty { "0" }.toInt()
                val start = assTime(packet.start, index.scaleNs)
                val end = assTime(packet.stop, index.scaleNs)
                "Dialogue: $layer,$start,$end,${fields.drop(2).joinToString(",")}"
            }
        return Sidecar(if (ass) "ass" else "ssa", index.header.trimEnd() + "\n" + lines.joinToString("\n"), timeUs)
    }

    private fun index(wanted: Int): Index {
        require(element(0, length).id == 0x1a45dfa3)
        val seg = children(Element(0, 0, length)).first { it.id == 0x18538067 }
        val head = children(seg).takeWhile { it.id != 0x1f43b675 }.first { it.id == 0x114d9b74 }
        val targets = seekTargets(seg, head)
        // 首个 SeekHead 列出附件等顶层元数据；附件可能提供原渲染使用的字体。
        require(0x1941a469 !in targets && 0x114d9b74 !in targets)

        fun table(id: Int): Element = element(targets.getValue(id), seg.end).also { require(it.id == id) }
        val scale = children(table(0x1549a966)).firstOrNull { it.id == 0x2ad7b1 }?.let(::uint) ?: 1_000_000L
        require(scale > 0)
        val tracks = trackEntries(table(0x1654ae6b))
        val entry = tracks.first { uint(it.getValue(0xd7)) == wanted.toLong() }
        require(uint(entry.getValue(0x83)) == 17L && entry[0x6d80] == null && entry[0x23314f] == null)
        require(entry[0x56aa]?.let(::uint) in setOf(null, 0L))
        // ContentEncodings、TrackTimestampScale、TrackOffset 或 CodecDelay 都会改变包的解释或时间。
        require(entry[0x537f] == null && entry[0xaa] == null && entry[0x56bb]?.let(::uint) in setOf(null, 0L))
        val codec = string(entry.getValue(0x86))
        require(codec in setOf("S_TEXT/UTF8", "S_TEXT/ASS", "S_TEXT/SSA"))
        val header = entry[0x63a2]?.let(::string).orEmpty()
        if (codec != "S_TEXT/UTF8") {
            // 原生独立 ASS 解复用器以固定列序解析 Dialogue。其他自定义表头继续由原容器解码。
            val events =
                header
                    .substringAfterLast("[Events]", "")
                    .trim()
                    .lines()
                    .filter { it.isNotBlank() && !it.startsWith(';') }
            val format = events.single().substringAfter("Format:", "").lowercase(Locale.ROOT)
            val columns = format.split(',').map { it.trim() }
            val layer = if (codec == "S_TEXT/ASS") "layer" else "marked"
            require(columns.size == 10 && columns[4] in setOf("name", "actor"))
            require(columns == listOf(layer, "start", "end", "style", columns[4], "marginl", "marginr", "marginv", "effect", "text"))
        }
        val cues = table(0x1c53bb6b)
        require(cues.end - cues.data <= 2 * 1024 * 1024)
        val found = mutableListOf<Cue>()
        for (point in children(cues).filter { it.id == 0xbb }) {
            val fields = children(point).toList()
            val time = uint(fields.first { it.id == 0xb3 })
            for (pos in fields.filter { it.id == 0xb7 }) {
                val values = children(pos).associateBy { it.id }
                if (uint(values.getValue(0xf7)) != wanted.toLong()) continue
                val cluster = Math.addExact(seg.data, uint(values.getValue(0xf1)))
                val relative = uint(values.getValue(0xf0))
                require(found.size < 8192)
                found += Cue(time, values[0xb2]?.let(::uint), cluster, relative)
            }
        }
        require(found.isNotEmpty())
        return Index(scale, codec, header, found, seg)
    }

    private fun packetAt(
        item: Element,
        base: Long,
        track: Int,
        cue: Cue?,
    ): Packet? {
        require(item.id == 0xa0 || item.id == 0xa3)
        val group = if (item.id == 0xa0) children(item).associateBy { it.id } else emptyMap()
        val block = if (item.id == 0xa0) group.getValue(0xa1) else item
        val (number, afterTrack) = vint(block.data)
        if (number != track.toLong()) return null
        require(group.keys.none { it in setOf(0x75a1, 0xa4, 0x75a2, 0x8e, 0xfb) })
        val duration = group[0x9b]?.let(::uint) ?: requireNotNull(cue?.duration)
        require(cue?.duration == null || cue.duration == duration)
        require(block.end - afterTrack >= 3)
        val delta = ((byte(afterTrack) shl 8) + byte(afterTrack + 1)).toShort().toInt()
        require(byte(afterTrack + 2) and 14 == 0) // lacing 或 invisible 的字幕块须由原容器解释。
        val start = Math.addExact(base, delta.toLong())
        require((cue == null || start == cue.time) && duration > 0)
        return Packet(start, Math.addExact(start, duration), string(Element(0, afterTrack + 3, block.end)))
    }

    private fun seekTargets(
        segment: Element,
        head: Element,
    ): Map<Int, Long> =
        children(head).filter { it.id == 0x4dbb }.associate { seek ->
            val fields = children(seek).associateBy { it.id }
            uint(fields.getValue(0x53ab)).toInt() to Math.addExact(segment.data, uint(fields.getValue(0x53ac)))
        }

    private fun trackEntries(tracks: Element) =
        children(tracks).filter { it.id == 0xae }.map { children(it).associateBy { field -> field.id } }

    private fun children(parent: Element): Sequence<Element> =
        sequence {
            var p = parent.data
            while (p < parent.end) {
                val e = element(p, parent.end)
                yield(e)
                p = e.end
            }
        }

    private fun element(
        pos: Long,
        bound: Long,
    ): Element {
        require(elementsLeft-- > 0)
        val (id, sizeAt) = vint(pos, true)
        val (size, start) = vint(sizeAt)
        require(start <= bound)
        val end = if (size < 0 && id == 0x18538067L) bound else Math.addExact(start, size)
        require(end in start..bound)
        return Element(id.toInt(), start, end)
    }

    private fun vint(
        pos: Long,
        id: Boolean = false,
    ): Pair<Long, Long> {
        val b = byte(pos)
        require(b != 0)
        val n = Integer.numberOfLeadingZeros(b) - 23
        require(n in 1..if (id) 4 else 8)
        var value = (if (id) b else (b and ((1 shl (8 - n)) - 1))).toLong()
        for (i in 1 until n) value = (value shl 8) or byte(pos + i).toLong()
        if (!id && value == (1L shl (7 * n)) - 1) value = -1
        return value to pos + n
    }

    private fun uint(e: Element): Long {
        require(e.end - e.data in 1L..8L)
        var value = 0L
        for (p in e.data until e.end) value = Math.addExact(Math.multiplyExact(value, 256), byte(p).toLong())
        return value
    }

    private fun string(e: Element): String {
        require(e.end - e.data in 0L..256_000L)
        val data = ByteArray((e.end - e.data).toInt()) { byte(e.data + it).toByte() }
        return Charsets.UTF_8
            .newDecoder()
            .decode(ByteBuffer.wrap(data))
            .toString()
    }

    private fun byte(pos: Long): Int {
        require(pos in 0 until length)
        val aligned = pos - pos % PAGE_BYTES
        val page =
            pages.getOrPut(aligned) {
                require(readsLeft-- > 0 && (!checking || System.nanoTime() < deadlineNs))
                val n = minOf(PAGE_BYTES.toLong(), length - aligned).toInt()
                readAt(aligned, n).also { require(it.size == n) }
            }
        return page[(pos - aligned).toInt()].toInt() and 255
    }

    private fun assTime(
        tick: Long,
        scaleNs: Long,
    ): String {
        val ns = Math.multiplyExact(tick, scaleNs)
        require(ns >= 0 && ns % 10_000_000L == 0L)
        val units = ns / 10_000_000L
        val sec = units / 100
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", sec / 3600, sec / 60 % 60, sec % 60, units % 100)
    }

    /** 限制跨网遍历字幕块时的按页读取粒度与缓存页数。 */
    private companion object {
        const val PAGE_BYTES = 64 * 1024
        const val MAX_CACHED_PAGES = 32
    }
}
