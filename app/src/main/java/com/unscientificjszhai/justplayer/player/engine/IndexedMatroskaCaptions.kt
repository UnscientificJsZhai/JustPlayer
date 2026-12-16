package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.ATTACHED_FILE
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.ATTACHMENTS
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.BLOCK
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.BLOCK_ADDITIONS
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.BLOCK_DURATION
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.BLOCK_GROUP
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CLUSTER
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CODEC_DECODE_ALL
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CODEC_DELAY
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CODEC_ID
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CODEC_PRIVATE
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CODEC_STATE
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CONTENT_ENCODINGS
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CUES
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CUE_CLUSTER_POSITION
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CUE_DURATION
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CUE_POINT
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CUE_RELATIVE_POSITION
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CUE_TIME
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CUE_TRACK
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.CUE_TRACK_POSITIONS
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.DISCARD_PADDING
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.EBML
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.FILE_DATA
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.FILE_MIME_TYPE
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.FILE_NAME
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.INFO
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.REFERENCE_BLOCK
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SEEK
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SEEK_HEAD
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SEEK_ID
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SEEK_POSITION
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SEEK_PRE_ROLL
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SEGMENT
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SIMPLE_BLOCK
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.SLICES
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TIMESTAMP
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TIMESTAMP_SCALE
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TRACKS
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TRACK_ENTRY
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TRACK_NUMBER
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TRACK_OFFSET
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TRACK_TIMESTAMP_SCALE
import com.unscientificjszhai.justplayer.player.engine.MatroskaFormat.TRACK_TYPE
import java.nio.ByteBuffer
import java.util.Locale

/**
 * 描述从 Matroska 容器 `Attachments` 中提取的内封字体附件。
 *
 * @property name 字体文件名或标识名称。
 * @property data 原始字体二进制字节（TTF/OTF/TTC/WOFF）。
 */
internal data class EmbeddedFontAttachment(
    val name: String,
    val data: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmbeddedFontAttachment) return false
        return name == other.name && data.contentEquals(other.data)
    }

    override fun hashCode(): Int = 31 * name.hashCode() + data.contentHashCode()
}

/**
 * 利用 Matroska 的 SeekHead 与 Cues 读取选定文本轨的字幕包，并按需提取容器内封字体附件。
 * 定位表、页缓存和每次调用的 I/O 预算均有上限，视频与音频包不参与扫描。
 *
 * @param length 允许寻址的原容器字节数。
 * @param nanoTime 提供单调纳秒时间戳的时钟源，默认使用系统单调时钟。
 * @param readAt 独立读取指定偏移的指定字节数；短读视为不可用。
 */
internal class IndexedMatroskaCaptions(
    private val length: Long,
    private val nanoTime: () -> Long = System::nanoTime,
    private val readAt: (offset: Long, count: Int) -> ByteArray,
) {
    /**
     * 保留文本格式与动画时钟的单轨字幕。
     *
     * @property extension 字幕解析器识别格式时使用的文件扩展名。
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
        object : LinkedHashMap<Long, ByteArray>(INITIAL_PAGE_CACHE_CAPACITY, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean = size > MAX_CACHED_PAGES
        }
    private val indices = mutableMapOf<Int, Index>()
    private val checked = mutableMapOf<Int, Checked>()
    private val retryAfterNs = mutableMapOf<Int, Long>()
    private var videoNumbers: List<Int>? = null
    private var cachedFontAttachments: List<EmbeddedFontAttachment>? = null
    private var checking = false
    private var deadlineNs = 0L
    private var readsLeft = 0
    private var elementsLeft = 0

    /**
     * 提取 Matroska 容器 `Attachments` 中的全部字体附件（跳过封面图片等非字体文件）。
     *
     * @return 按出现顺序排列的内封字体附件列表；非 Matroska、无字体附件或读取失败时返回空列表。
     */
    fun fontAttachments(): List<EmbeddedFontAttachment> {
        cachedFontAttachments?.let { return it }
        if (length < MIN_CONTAINER_BYTES) return emptyList()
        val extracted =
            try {
                resetIndexBudget()
                val seg = segment()
                val attachmentElements = collectAttachmentElements(seg)
                val result = mutableListOf<EmbeddedFontAttachment>()
                var totalBytes = 0L
                for (container in attachmentElements) {
                    for (attached in children(container).filter { it.id == ATTACHED_FILE }) {
                        if (result.size >= MAX_FONT_ATTACHMENTS) break
                        val font = parseFontAttachment(attached, totalBytes, result.size + 1)
                        if (font != null) {
                            totalBytes += font.data.size
                            result += font
                        }
                    }
                }
                result
            } catch (_: Exception) {
                emptyList()
            }
        cachedFontAttachments = extracted
        return extracted
    }

    private fun parseFontAttachment(
        attached: Element,
        currentTotalBytes: Long,
        fallbackIndex: Int,
    ): EmbeddedFontAttachment? {
        val fields = children(attached).associateBy { it.id }
        val fileData = fields[FILE_DATA] ?: return null
        val fileName = fields[FILE_NAME]?.let(::string)?.trim().orEmpty()
        val fileMime = fields[FILE_MIME_TYPE]?.let(::string)?.trim().orEmpty()
        if (!isFontAttachment(fileName, fileMime)) return null
        val dataSize = fileData.end - fileData.data
        if (dataSize !in 1L..MAX_SINGLE_FONT_BYTES || currentTotalBytes + dataSize > MAX_TOTAL_FONTS_BYTES) return null
        val bytes = readRangeExact(fileData.data, dataSize.toInt())
        return EmbeddedFontAttachment(fileName.ifEmpty { "embedded-font-$fallbackIndex.ttf" }, bytes)
    }

    private fun collectAttachmentElements(seg: Element): List<Element> {
        val result = mutableListOf<Element>()
        val seenOffsets = mutableSetOf<Long>()
        val seekHeads = mutableListOf<Element>()
        for (item in children(seg).takeWhile { it.id != CLUSTER }) {
            when (item.id) {
                ATTACHMENTS -> {
                    if (seenOffsets.add(item.data)) result += item
                }

                SEEK_HEAD -> {
                    seekHeads += item
                }
            }
        }
        val visitedHeads = mutableSetOf<Long>()
        var chainedFollowed = false
        val queue = ArrayDeque(seekHeads)
        while (queue.isNotEmpty()) {
            val head = queue.removeFirst()
            if (!visitedHeads.add(head.data)) continue
            val targets = seekTargets(seg, head)
            targets[ATTACHMENTS]?.let { offset ->
                runCatching { element(offset, seg.end) }
                    .getOrNull()
                    ?.takeIf { it.id == ATTACHMENTS && seenOffsets.add(it.data) }
                    ?.let(result::add)
            }
            if (!chainedFollowed) {
                targets[SEEK_HEAD]?.let { nextHeadOffset ->
                    runCatching { element(nextHeadOffset, seg.end) }
                        .getOrNull()
                        ?.takeIf { it.id == SEEK_HEAD && it.data !in visitedHeads }
                        ?.let {
                            chainedFollowed = true
                            queue.addLast(it)
                        }
                }
            }
        }
        return result
    }

    private fun isFontAttachment(
        fileName: String,
        mimeType: String,
    ): Boolean {
        val lowerMime = mimeType.lowercase(Locale.ROOT)
        if (lowerMime.startsWith("font/") || lowerMime in FONT_MIME_TYPES) return true
        val lowerName = fileName.lowercase(Locale.ROOT)
        return FONT_FILE_EXTENSIONS.any(lowerName::endsWith)
    }

    private fun readRangeExact(
        offset: Long,
        count: Int,
    ): ByteArray {
        require(offset >= 0 && count > 0 && offset + count <= length)
        val out = ByteArray(count)
        var copied = 0
        while (copied < count) {
            val chunkSize = minOf(FONT_READ_CHUNK_BYTES, count - copied)
            val chunk = readAt(offset + copied, chunkSize)
            require(chunk.size == chunkSize)
            chunk.copyInto(out, copied)
            copied += chunkSize
        }
        return out
    }

    /** 按 TrackEntry 的文件顺序返回视频 TrackNumber，供不公开 Matroska 轨号的提取器对齐。 */
    fun videoTrackNumbers(): List<Int>? {
        videoNumbers?.let { return it }
        return try {
            resetIndexBudget()
            val segment = segment()
            val tracks =
                children(segment).takeWhile { it.id != CLUSTER }.firstNotNullOf { item ->
                    when (item.id) {
                        TRACKS -> {
                            item
                        }

                        SEEK_HEAD -> {
                            seekTargets(segment, item)[TRACKS]?.let { offset ->
                                element(offset, segment.end).also { require(it.id == TRACKS) }
                            }
                        }

                        else -> {
                            null
                        }
                    }
                }
            val numbers =
                trackEntries(tracks)
                    .filter { uint(it.getValue(TRACK_TYPE)) == 1L }
                    .map {
                        val number = uint(it.getValue(TRACK_NUMBER))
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
     * @param trackId 播放引擎的原容器字幕轨标识。
     * @param timeUs 已校正用户延迟的播放时间，单位微秒。
     * @return 可供字幕渲染器绘制的独立字幕，未命中或格式不可可靠重建时为空。
     */
    fun at(
        trackId: String,
        timeUs: Long,
    ): Sidecar? {
        if (!trackId.startsWith("spu/") || timeUs < 0 || length < MIN_CONTAINER_BYTES) return null
        val number = trackId.substringAfter('/').toIntOrNull()?.takeIf { it > 0 } ?: return null
        return try {
            resetIndexBudget()
            val index = indices.getOrPut(number) { index(number) }
            val tick = Math.multiplyExact(timeUs, NANOS_PER_MICROSECOND) / index.scaleNs
            val proof = checkedAt(index, number, tick) ?: return null
            val active = proof.packets.filter { tick in it.start until it.stop }
            if (active.isEmpty()) return Sidecar("", "", 0)
            require(active.size <= MAX_ACTIVE_PACKETS)
            if (index.codec == "S_TEXT/UTF8") {
                val srt =
                    active
                        .mapIndexed { i, packet ->
                            require(packet.text.isNotBlank() && !Regex("\\n[ \\t\\r]*\\n").containsMatchIn(packet.text))
                            "${i + 1}\n00:00:00,000 --> 00:00:05,000\n${packet.text}\n"
                        }.joinToString("\n")
                Sidecar("srt", srt, SRT_CUE_SAMPLE_US)
            } else {
                styled(index, active, timeUs)
            }
        } catch (_: Exception) {
            null
        } finally {
            checking = false
        }
    }

    private fun resetIndexBudget() {
        readsLeft = INDEX_PAGE_READS
        elementsLeft = MAX_INDEX_ELEMENTS
    }

    private fun segment(): Element {
        val ebml = element(0, length)
        require(ebml.id == EBML)
        return children(Element(0, ebml.end, length)).first { it.id == SEGMENT }
    }

    private fun checkedAt(
        index: Index,
        track: Int,
        tick: Long,
    ): Checked? {
        checked[track]?.takeIf { tick in it.from until it.until }?.let { return it }
        // Cues 可能漏掉与已索引包重叠的字幕。首次定位先核对可能生效的实际块。
        val now = nanoTime()
        if (retryAfterNs[track]?.let { now < it } == true) return null
        retryAfterNs[track] = now + FAILED_CHECK_DELAY_NS
        return verifyBlocks(index, track, tick).also {
            retryAfterNs.remove(track)
            checked[track] = it
        }
    }

    private fun verifyBlocks(
        index: Index,
        track: Int,
        tick: Long,
    ): Checked {
        require(index.segment.end == length)
        checking = true
        readsLeft = BLOCK_PAGE_READS
        deadlineNs = nanoTime() + BLOCK_CHECK_BUDGET_NS
        var until = Long.MAX_VALUE
        val packets = mutableListOf<Packet>()
        var characters = 0
        var clusters = 0
        var trailingAfterTick = 0
        val locations = index.cues.associateBy { it.cluster to it.relative }
        val lookbackTicks = LOOKBACK_NS / index.scaleNs
        val anchor = if (tick > lookbackTicks) index.cues.lastOrNull { it.time <= tick - lookbackTicks } else null
        val from = anchor?.time ?: 0L
        var pos = anchor?.cluster ?: index.segment.data
        while (pos < index.segment.end) {
            val cluster = element(pos, index.segment.end)
            if (cluster.id == CLUSTER) {
                require(++clusters <= MAX_CLUSTERS)
                val base = uint(children(cluster).first { it.id == TIMESTAMP })
                // 块时间戳是有符号 16 位。后一个簇也可能包含更早开始的字幕。
                val earliest = base + Short.MIN_VALUE
                if (earliest > tick) {
                    until = minOf(until, earliest)
                    if (++trailingAfterTick >= 2) break
                } else {
                    trailingAfterTick = 0
                    for (packet in clusterPackets(cluster, pos, base, track, locations)) {
                        characters += packet.text.length
                        require(packets.size < MAX_CHECKED_PACKETS && characters <= MAX_TEXT_LENGTH)
                        packets += packet
                    }
                }
            }
            pos = cluster.end
        }
        require(clusters > 0)
        return Checked(from, until, packets)
    }

    private fun clusterPackets(
        cluster: Element,
        clusterStart: Long,
        base: Long,
        track: Int,
        locations: Map<Pair<Long, Long>, Cue>,
    ): Sequence<Packet> =
        sequence {
            var cursor = cluster.data
            while (cursor < cluster.end) {
                val item = element(cursor, cluster.end)
                if (item.id == BLOCK_GROUP || item.id == SIMPLE_BLOCK) {
                    val cue = locations[clusterStart to (cursor - cluster.data)]
                    val packet = packetAt(item, base, track, cue)
                    if (packet == null) require(cue == null) else yield(packet)
                }
                cursor = item.end
            }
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
                val fields = packet.text.split(',', limit = STYLED_PACKET_FIELDS)
                require(fields.size == STYLED_PACKET_FIELDS)
                val layer = if (ass) fields[1].toInt().toString() else "Marked=" + fields[1].removePrefix("Marked=").ifEmpty { "0" }.toInt()
                val start = assTime(packet.start, index.scaleNs)
                val end = assTime(packet.stop, index.scaleNs)
                "Dialogue: $layer,$start,$end,${fields.drop(2).joinToString(",")}"
            }
        return Sidecar(if (ass) "ass" else "ssa", index.header.trimEnd() + "\n" + lines.joinToString("\n"), timeUs)
    }

    private fun index(wanted: Int): Index {
        val seg = segment()
        val head = children(seg).takeWhile { it.id != CLUSTER }.first { it.id == SEEK_HEAD }
        val targets = seekTargets(seg, head)
        // 字体附件已由 fontAttachments() 提取注入原生 libass，仅对链式多 SeekHead 退回原容器路径。
        require(SEEK_HEAD !in targets)

        fun table(id: Int): Element = element(targets.getValue(id), seg.end).also { require(it.id == id) }
        val scale = children(table(INFO)).firstOrNull { it.id == TIMESTAMP_SCALE }?.let(::uint) ?: DEFAULT_TICK_NS
        require(scale > 0)
        val tracks = trackEntries(table(TRACKS))
        val entry = tracks.first { uint(it.getValue(TRACK_NUMBER)) == wanted.toLong() }
        require(uint(entry.getValue(TRACK_TYPE)) == SUBTITLE_TRACK_TYPE)
        require(entry[CONTENT_ENCODINGS] == null && entry[TRACK_TIMESTAMP_SCALE] == null)
        require(entry[CODEC_DELAY]?.let(::uint) in setOf(null, 0L))
        // ContentEncodings、TrackTimestampScale、TrackOffset 或 CodecDelay 都会改变包的解释或时间。
        require(entry[TRACK_OFFSET] == null && entry[CODEC_DECODE_ALL] == null && entry[SEEK_PRE_ROLL]?.let(::uint) in setOf(null, 0L))
        val codec = string(entry.getValue(CODEC_ID))
        require(codec in setOf("S_TEXT/UTF8", "S_TEXT/ASS", "S_TEXT/SSA"))
        val header = entry[CODEC_PRIVATE]?.let(::string).orEmpty()
        if (codec != "S_TEXT/UTF8") validateStyledHeader(codec, header)
        val cues = table(CUES)
        require(cues.end - cues.data <= MAX_CUES_BYTES)
        val found = mutableListOf<Cue>()
        for (point in children(cues).filter { it.id == CUE_POINT }) {
            val fields = children(point).toList()
            val time = uint(fields.first { it.id == CUE_TIME })
            for (pos in fields.filter { it.id == CUE_TRACK_POSITIONS }) {
                val values = children(pos).associateBy { it.id }
                if (uint(values.getValue(CUE_TRACK)) != wanted.toLong()) continue
                val cluster = Math.addExact(seg.data, uint(values.getValue(CUE_CLUSTER_POSITION)))
                val relative = uint(values.getValue(CUE_RELATIVE_POSITION))
                require(found.size < MAX_CUES)
                found += Cue(time, values[CUE_DURATION]?.let(::uint), cluster, relative)
            }
        }
        require(found.isNotEmpty())
        return Index(scale, codec, header, found, seg)
    }

    private fun validateStyledHeader(
        codec: String,
        header: String,
    ) {
        // 原生独立 ASS 解复用器以固定列序解析 Dialogue。自定义表头由原容器解码。
        val events = header.substringAfterLast("[Events]", "").trim().lines().filter { it.isNotBlank() && !it.startsWith(';') }
        val format = events.single().substringAfter("Format:", "").lowercase(Locale.ROOT)
        val columns = format.split(',').map { it.trim() }
        require(columns.size == DIALOGUE_COLUMN_COUNT)
        val speaker = columns[DIALOGUE_SPEAKER_COLUMN]
        require(speaker == "name" || speaker == "actor")
        val layer = if (codec == "S_TEXT/ASS") "layer" else "marked"
        require(columns == listOf(layer, "start", "end", "style", speaker, "marginl", "marginr", "marginv", "effect", "text"))
    }

    private fun packetAt(
        item: Element,
        base: Long,
        track: Int,
        cue: Cue?,
    ): Packet? {
        require(item.id == BLOCK_GROUP || item.id == SIMPLE_BLOCK)
        val group = if (item.id == BLOCK_GROUP) children(item).associateBy { it.id } else emptyMap()
        val block = if (item.id == BLOCK_GROUP) group.getValue(BLOCK) else item
        val (number, afterTrack) = vint(block.data)
        if (number != track.toLong()) return null
        require(group.keys.none { it in setOf(BLOCK_ADDITIONS, CODEC_STATE, DISCARD_PADDING, SLICES, REFERENCE_BLOCK) })
        val duration = group[BLOCK_DURATION]?.let(::uint) ?: requireNotNull(cue?.duration)
        require(cue?.duration == null || cue.duration == duration)
        require(block.end - afterTrack >= BLOCK_TIME_AND_FLAGS_BYTES)
        val delta = ((byte(afterTrack) shl Byte.SIZE_BITS) + byte(afterTrack + 1)).toShort().toInt()
        require(byte(afterTrack + Short.SIZE_BYTES) and INVISIBLE_OR_LACED_FLAGS == 0)
        val start = Math.addExact(base, delta.toLong())
        require((cue == null || start == cue.time) && duration > 0)
        return Packet(start, Math.addExact(start, duration), string(Element(0, afterTrack + BLOCK_TIME_AND_FLAGS_BYTES, block.end)))
    }

    private fun seekTargets(
        segment: Element,
        head: Element,
    ): Map<Int, Long> =
        children(head).filter { it.id == SEEK }.associate { seek ->
            val fields = children(seek).associateBy { it.id }
            uint(fields.getValue(SEEK_ID)).toInt() to Math.addExact(segment.data, uint(fields.getValue(SEEK_POSITION)))
        }

    private fun trackEntries(tracks: Element) =
        children(tracks).filter { it.id == TRACK_ENTRY }.map { children(it).associateBy { field -> field.id } }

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
        val end = if (size < 0 && id == SEGMENT.toLong()) bound else Math.addExact(start, size)
        require(end in start..bound)
        return Element(id.toInt(), start, end)
    }

    private fun vint(
        pos: Long,
        id: Boolean = false,
    ): Pair<Long, Long> {
        val b = byte(pos)
        val n = MatroskaFormat.vintWidth(b, if (id) MatroskaFormat.MAX_ID_WIDTH else MatroskaFormat.MAX_SIZE_WIDTH)
        var value = (if (id) b else (b and ((1 shl (Byte.SIZE_BITS - n)) - 1))).toLong()
        for (i in 1 until n) value = (value shl Byte.SIZE_BITS) or byte(pos + i).toLong()
        if (!id && value == MatroskaFormat.unknownSize(n)) value = -1
        return value to pos + n
    }

    private fun uint(e: Element): Long {
        require(e.end - e.data in 1L..Long.SIZE_BYTES.toLong())
        var value = 0L
        for (p in e.data until e.end) value = Math.addExact(Math.multiplyExact(value, 1L shl Byte.SIZE_BITS), byte(p).toLong())
        return value
    }

    private fun string(e: Element): String {
        require(e.end - e.data in 0L..MAX_TEXT_LENGTH.toLong())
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
                require(readsLeft-- > 0 && (!checking || nanoTime() < deadlineNs))
                val n = minOf(PAGE_BYTES.toLong(), length - aligned).toInt()
                readAt(aligned, n).also { require(it.size == n) }
            }
        return page[(pos - aligned).toInt()].toUByte().toInt()
    }

    private fun assTime(
        tick: Long,
        scaleNs: Long,
    ): String {
        val ns = Math.multiplyExact(tick, scaleNs)
        require(ns >= 0 && ns % NANOS_PER_CENTISECOND == 0L)
        val units = ns / NANOS_PER_CENTISECOND
        val sec = units / CENTISECONDS_PER_SECOND
        return String.format(
            Locale.ROOT,
            "%d:%02d:%02d.%02d",
            sec / SECONDS_PER_HOUR,
            sec / SECONDS_PER_MINUTE % MINUTES_PER_HOUR,
            sec % SECONDS_PER_MINUTE,
            units % CENTISECONDS_PER_SECOND,
        )
    }

    /** 限制跨网遍历字幕块时的按页读取粒度与缓存页数。 */
    private companion object {
        const val PAGE_BYTES = 64 * 1024
        const val MAX_CACHED_PAGES = 32
        const val INITIAL_PAGE_CACHE_CAPACITY = 48
        const val MIN_CONTAINER_BYTES = 8L
        const val INDEX_PAGE_READS = 64
        const val MAX_INDEX_ELEMENTS = 32_768
        const val MAX_CUES_BYTES = 2L * 1024 * 1024
        const val MAX_CUES = 8_192
        const val DEFAULT_TICK_NS = 1_000_000L
        const val SUBTITLE_TRACK_TYPE = 17L
        const val FAILED_CHECK_DELAY_NS = 8_000_000_000L
        const val BLOCK_PAGE_READS = 384
        const val BLOCK_CHECK_BUDGET_NS = 3_000_000_000L
        const val LOOKBACK_NS = 900_000_000_000L
        const val MAX_CLUSTERS = 16_384
        const val MAX_CHECKED_PACKETS = 512
        const val MAX_TEXT_LENGTH = 256_000
        const val MAX_ACTIVE_PACKETS = 64
        const val BLOCK_TIME_AND_FLAGS_BYTES = Short.SIZE_BYTES + 1
        const val INVISIBLE_OR_LACED_FLAGS = 0x0e
        const val STYLED_PACKET_FIELDS = 9
        const val DIALOGUE_COLUMN_COUNT = 10
        const val DIALOGUE_SPEAKER_COLUMN = 4
        const val SRT_CUE_SAMPLE_US = 2_000_000L
        const val NANOS_PER_MICROSECOND = 1_000L
        const val NANOS_PER_CENTISECOND = 10_000_000L
        const val CENTISECONDS_PER_SECOND = 100L
        const val SECONDS_PER_MINUTE = 60L
        const val MINUTES_PER_HOUR = 60L
        const val SECONDS_PER_HOUR = SECONDS_PER_MINUTE * MINUTES_PER_HOUR
        const val MAX_FONT_ATTACHMENTS = 128
        const val MAX_SINGLE_FONT_BYTES = 32L * 1024L * 1024L
        const val MAX_TOTAL_FONTS_BYTES = 96L * 1024L * 1024L
        const val FONT_READ_CHUNK_BYTES = 256 * 1024
        val FONT_MIME_TYPES =
            setOf(
                "application/x-truetype-font",
                "application/vnd.ms-opentype",
                "application/x-font-ttf",
                "application/x-font-otf",
                "application/font-sfnt",
                "application/font-woff",
                "application/x-font",
            )
        val FONT_FILE_EXTENSIONS = setOf(".ttf", ".otf", ".ttc", ".otc", ".woff")
    }
}
