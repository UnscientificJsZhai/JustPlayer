package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.SubtitleTooLarge
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Arrays

private const val TEXT_SCAN_BUFFER_BYTES = 64 * 1024
private const val TEXT_LINE_PREVIEW_BYTES = 512
private const val TEXT_LENGTH_BITS = 24
private const val TEXT_LENGTH_MASK = 0xFFFFFFL
private const val MAX_SINGLE_TEXT_CUE_BYTES = 64 * 1024
private const val MAX_INDEXED_TEXT_EVENTS = 5_000_000
private const val TEXT_INITIAL_EVENT_CAPACITY = 1_024
private const val TEXT_GROWTH_SWITCH_THRESHOLD = 65_536
private const val TEXT_PREWARM_LOOKBEHIND_MS = 5_000
private const val TEXT_PREWARM_LOOKAHEAD_MS = 30_000
private const val TEXT_PREWARM_MARGIN_MS = 10_000
private const val TEXT_PREWARM_AHEAD_DIVISOR = 3
private const val MAX_PREWARMED_TEXT_CUES = 512
private const val TEXT_BASE_TABLE_BYTES_PER_EVENT = 16L
private const val TEXT_COALESCE_GAP_BYTES = 16L * 1024L
private const val TEXT_READ_BUFFER_BYTES = 128 * 1024
private const val TEXT_BYTE_MASK = 0xFF
private const val TEXT_BOM_LENGTH = 3
private const val TEXT_BOM_EF = 0xEF
private const val TEXT_BOM_BB = 0xBB
private const val TEXT_BOM_BF = 0xBF
private const val TEXT_ASCII_CR = 0x0D.toByte()
private const val TEXT_ASCII_LF = 0x0A.toByte()
private const val TEXT_ASCII_SPACE = 0x20.toByte()
private const val TEXT_ASCII_TAB = 0x09.toByte()
private const val TEXT_ASCII_COLON = 0x3A.toByte()
private const val TEXT_ASCII_DOT = 0x2E.toByte()
private const val TEXT_ASCII_COMMA = 0x2C.toByte()
private const val TEXT_ASCII_DASH = 0x2D.toByte()
private const val TEXT_ASCII_GT = 0x3E.toByte()
private const val TEXT_ASCII_ZERO = 0x30.toByte()
private const val TEXT_MAX_DIGIT = 9
private const val TEXT_DECIMAL_BASE = 10L
private const val TEXT_SECONDS_PER_MINUTE = 60L
private const val TEXT_SECONDS_PER_HOUR = 3_600L
private const val TEXT_MILLIS_PER_SECOND = 1_000L
private const val TEXT_MICROS_PER_MILLISECOND = 1_000L
private const val TEXT_MILLISECOND_DIGITS = 3
private const val TEXT_TWO_DIGITS = 2
private const val TEXT_ARROW_LENGTH = 3
private const val TEXT_SCORE_SHIFT_BITS = 32
private const val TEXT_LOW_INT_MASK = 0xFFFFFFFFL

/**
 * 描述普通文本字幕磁盘索引在纯内存无 I/O 查询模式下的返回结果。
 *
 * @property cues 当前内存中已就绪的生效字幕事件列表。
 * @property cacheMiss 为真表示当前时刻至少有一条生效事件尚未预热入内存，需交由后台 IO 预热后再刷新。
 */
internal data class TextCueMemoryLookup(
    val cues: List<SubtitleCueEvent>,
    val cacheMiss: Boolean,
)

/**
 * 面向大规模外挂 SRT / WebVTT 文件的零装箱磁盘索引轨道。
 *
 * 主表仅用原始类型数组记录每条对白的毫秒区间与正文磁盘字节范围（零 `String` / `SubtitleCueEvent` 常驻），
 * 复用 [TimelineBucketIndex]（不建字节统计以节省内存）实现 O(1) 时间查询；
 * 实时主线程路径通过 [queryActiveCuesMemoryOnly] 严格零磁盘 I/O 命中微缓存或后台预热窗，
 * 离线暂停截图或测试路径可通过 [queryActiveCues] 按需读取当前生效的少量对白。
 *
 * @property file 落盘的 UTF-8 SRT / WebVTT 缓存文件。
 * @param startMsArray 各事件生效起点毫秒数组。
 * @param endMsArray 各事件生效终点毫秒数组（排他）。
 * @param packedRanges 高 40 位正文起始字节偏移、低 24 位正文有效字节长度的打包数组。
 * @property timelineIndex 复用的零装箱两级时间分桶索引。
 */
internal class IndexedTextTrack(
    val file: File,
    private val startMsArray: IntArray,
    private val endMsArray: IntArray,
    private val packedRanges: LongArray,
    val timelineIndex: TimelineBucketIndex,
) {
    private val lock = Any()
    private var lastActiveIds: IntArray = IntArray(0)
    private var lastActiveCues: List<SubtitleCueEvent> = emptyList()
    private var prewarmStartMs: Int = 0
    private var prewarmEndMs: Int = 0
    private var prewarmAnchorMs: Int = Int.MIN_VALUE
    private var prewarmReachedEnd: Boolean = false
    private var prewarmCapped: Boolean = false
    private var prewarmedCues: Map<Int, SubtitleCueEvent> = emptyMap()

    /** 已索引的有效文本字幕事件总数。 */
    val eventCount: Int
        get() = timelineIndex.eventCount

    /** 全部事件的最大结束时间（毫秒）。 */
    val maxEndMs: Int
        get() = timelineIndex.maxEndMs

    /**
     * 读取指定事件正文在文件中的 64 位起始字节偏移。
     *
     * @param eventId 0 基事件下标。
     * @return 文件内起始字节偏移。
     */
    fun bodyOffsetOf(eventId: Int): Long = packedRanges[eventId] ushr TEXT_LENGTH_BITS

    /**
     * 读取指定事件正文在文件中的字节长度（已限制在单条上限内）。
     *
     * @param eventId 0 基事件下标。
     * @return 正文字节长度。
     */
    fun bodyLengthOf(eventId: Int): Int = (packedRanges[eventId] and TEXT_LENGTH_MASK).toInt()

    /**
     * 判断当前时刻是否需要触发后台 IO 窗口预热。
     *
     * 结合上次提交锚点与截断后的实际覆盖边界判定，避免密集字幕在原地停顿或缓冲时反复触发自激预热循环。
     *
     * @param timeMs 当前采样时刻，单位毫秒。
     * @return 尚未覆盖、或前移进入有效滑窗预热区且可扩张新边界时返回真。
     */
    fun needsPrewarm(timeMs: Long): Boolean {
        if (eventCount <= 0) return false
        val tMs = timeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val curStart: Int
        val curEnd: Int
        val curAnchor: Int
        val curReachedEnd: Boolean
        val curCapped: Boolean
        synchronized(lock) {
            curStart = prewarmStartMs
            curEnd = prewarmEndMs
            curAnchor = prewarmAnchorMs
            curReachedEnd = prewarmReachedEnd
            curCapped = prewarmCapped
        }
        return when {
            curEnd <= curStart || tMs < curStart -> true
            tMs >= curEnd -> !(curReachedEnd && !curCapped)
            curReachedEnd && !curCapped -> false
            curAnchor != Int.MIN_VALUE && tMs <= curAnchor -> false
            else -> needsForwardPrewarmInCoveredWindow(timeMs, tMs, curStart, curEnd, curAnchor, curCapped)
        }
    }

    @Suppress("LongParameterList") // 判断已覆盖窗口内是否进入有效前向预热区且能扩张窗口边界。
    private fun needsForwardPrewarmInCoveredWindow(
        timeMs: Long,
        tMs: Int,
        curStart: Int,
        curEnd: Int,
        curAnchor: Int,
        curCapped: Boolean,
    ): Boolean {
        val anchorRef = if (curAnchor != Int.MIN_VALUE) maxOf(curStart, curAnchor) else curStart
        val actualAhead = (curEnd - anchorRef).coerceAtLeast(1)
        val margin = minOf(TEXT_PREWARM_MARGIN_MS, actualAhead / TEXT_PREWARM_AHEAD_DIVISOR)
        if (tMs < curEnd - margin) return false
        if (!curCapped) return true
        val nextBounds = planPrewarmBounds(timeMs) ?: return false
        return nextBounds.endMs > curEnd || nextBounds.startMs < curStart
    }

    /**
     * 计算目标时刻对应的后台预热实际覆盖范围（已含密集截断收缩，纯内存零磁盘 I/O），供单飞加载器去重复用。
     *
     * @param timeMs 目标采样时刻，单位毫秒。
     * @return 计划覆盖的真实 `[startMs, endMs)` 范围；无事件时返回空。
     */
    fun planPrewarmBounds(timeMs: Long): IndexedWindowBounds? {
        if (eventCount <= 0) return null
        val anchor = timeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val rawWindow = buildRawPrewarmWindow(anchor)
        val candidates = timelineIndex.queryRange(rawWindow.startMs, rawWindow.endMs)
        return selectBoundedTextEvents(candidates, rawWindow, anchor).actualWindow
    }

    private fun buildRawPrewarmWindow(anchor: Int): IndexedWindowBounds {
        val startMs = (anchor - TEXT_PREWARM_LOOKBEHIND_MS).coerceAtLeast(0)
        val endMs =
            (anchor.toLong() + TEXT_PREWARM_LOOKAHEAD_MS.toLong())
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
                .coerceAtLeast(startMs + 1)
        return IndexedWindowBounds(startMs, endMs)
    }

    /**
     * 在后台 IO 线程合并读取并解析 `[timeMs - 5s, timeMs + 30s)` 窗口内的文本对白写入内存预热表。
     *
     * 所有 `FileChannel` 读取与正则标记清理均在锁外执行，支持通过 [isCancelled] 提前中止过期任务；
     * 若底层缓存文件已缺失则显式抛出 [FileNotFoundException] 交由上层异步加载器隔离熔断。
     *
     * @param timeMs 目标采样时刻，单位毫秒。
     * @param isCancelled 协作取消检查回调。
     * @return 成功提交预热窗口时返回真；无事件或被取消时返回假。
     */
    fun prewarmWindow(
        timeMs: Long,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        if (eventCount <= 0 || isCancelled()) return false
        if (!file.isFile) throw FileNotFoundException("外挂字幕缓存文件不可用")
        val anchor = timeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val planned = buildRawPrewarmWindow(anchor)
        val candidates = timelineIndex.queryRange(planned.startMs, planned.endMs)
        val selection = selectBoundedTextEvents(candidates, planned, anchor)
        if (isCancelled()) return false
        val loaded = readCuesFromDisk(selection.selectedIds, isCancelled) ?: return false
        if (isCancelled()) return false
        synchronized(lock) {
            prewarmedCues = loaded
            prewarmStartMs = selection.actualWindow.startMs
            prewarmEndMs = selection.actualWindow.endMs
            prewarmAnchorMs = anchor
            prewarmReachedEnd = selection.reachesTrackEnd
            prewarmCapped = selection.capped
            lastActiveIds = IntArray(0)
            lastActiveCues = emptyList()
        }
        return true
    }

    /**
     * 严格零磁盘 I/O 查询当前时刻在内存中已就绪的生效文本事件，供主线程实时 `renderToSurface` 调用。
     *
     * 若当前时刻存在生效事件但部分尚未预热，返回已就绪子集并标记 `cacheMiss = true`。
     *
     * @param timeUs 媒体采样时刻，单位微秒。
     * @return 内存命中结果与未命中标记。
     */
    fun queryActiveCuesMemoryOnly(timeUs: Long): TextCueMemoryLookup {
        if (timeUs < 0L || eventCount <= 0) return TextCueMemoryLookup(emptyList(), cacheMiss = false)
        val timeMs = (timeUs / TEXT_MICROS_PER_MILLISECOND).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val ids = timelineIndex.queryAt(timeMs)
        if (ids.isEmpty()) return TextCueMemoryLookup(emptyList(), cacheMiss = false)
        synchronized(lock) {
            if (Arrays.equals(ids, lastActiveIds)) {
                return TextCueMemoryLookup(lastActiveCues, cacheMiss = false)
            }
            val found = ArrayList<SubtitleCueEvent>(ids.size)
            var missing = false
            for (id in ids) {
                val cue = prewarmedCues[id]
                if (cue != null) {
                    if (timeUs in cue.startUs..<cue.endUs) found += cue
                } else {
                    missing = true
                }
            }
            if (!missing) {
                lastActiveIds = ids
                lastActiveCues = found
            }
            return TextCueMemoryLookup(found, cacheMiss = missing)
        }
    }

    /**
     * 同步查询当前时刻生效的全部文本事件（先查微缓存与预热表，未命中再按需读取磁盘），
     * 供已在 `withContext(io)` 中的暂停离屏字幕渲染与单测调用。
     *
     * @param timeUs 媒体采样时刻，单位微秒。
     * @return 按原始顺序排列的生效字幕事件列表。
     */
    fun queryActiveCues(timeUs: Long): List<SubtitleCueEvent> {
        if (timeUs < 0L || eventCount <= 0) return emptyList()
        val timeMs = (timeUs / TEXT_MICROS_PER_MILLISECOND).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val ids = timelineIndex.queryAt(timeMs)
        if (ids.isEmpty()) return emptyList()
        val missingIds = IntArray(ids.size)
        var missingCount = 0
        val cachedSnapshot: Map<Int, SubtitleCueEvent>
        synchronized(lock) {
            if (Arrays.equals(ids, lastActiveIds)) {
                return lastActiveCues
            }
            cachedSnapshot = prewarmedCues
            for (id in ids) {
                if (id !in cachedSnapshot) {
                    missingIds[missingCount++] = id
                }
            }
        }
        val fetched =
            if (missingCount > 0 && file.isFile) {
                readCuesFromDisk(missingIds.copyOf(missingCount)) { false }.orEmpty()
            } else {
                emptyMap()
            }
        val resolved = ArrayList<SubtitleCueEvent>(ids.size)
        for (id in ids) {
            val cue = cachedSnapshot[id] ?: fetched[id] ?: continue
            if (timeUs in cue.startUs..<cue.endUs) {
                resolved += cue
            }
        }
        synchronized(lock) {
            lastActiveIds = ids
            lastActiveCues = resolved
        }
        return resolved
    }

    private fun selectBoundedTextEvents(
        candidates: IntArray,
        planned: IndexedWindowBounds,
        anchor: Int,
    ): TextSelectionResult {
        if (candidates.size <= MAX_PREWARMED_TEXT_CUES) {
            return TextSelectionResult(
                selectedIds = candidates,
                actualWindow = planned,
                reachesTrackEnd = planned.endMs > maxEndMs,
                capped = false,
            )
        }
        val scored =
            Array(candidates.size) { idx ->
                val id = candidates[idx]
                val s = startMsArray[id]
                val e = endMsArray[id]
                val distance =
                    when {
                        anchor in s..<e -> 0
                        anchor < s -> s - anchor
                        else -> anchor - e + 1
                    }
                (distance.toLong() shl TEXT_SCORE_SHIFT_BITS) or (idx.toLong() and TEXT_LOW_INT_MASK)
            }
        Arrays.sort(scored)
        val chosenMask = BooleanArray(candidates.size)
        val selected = IntArray(MAX_PREWARMED_TEXT_CUES)
        for (i in 0..<MAX_PREWARMED_TEXT_CUES) {
            val candIdx = scored[i].toInt()
            chosenMask[candIdx] = true
            selected[i] = candidates[candIdx]
        }
        var actualStart = planned.startMs
        var actualEnd = planned.endMs
        var reachesEnd = planned.endMs > maxEndMs
        for (i in candidates.indices) {
            if (chosenMask[i]) continue
            val id = candidates[i]
            val dStart = startMsArray[id]
            val dEnd = endMsArray[id]
            when {
                dStart > anchor -> {
                    actualEnd = minOf(actualEnd, dStart)
                    reachesEnd = false
                }

                dEnd <= anchor -> {
                    actualStart = maxOf(actualStart, dEnd)
                }

                else -> {
                    actualStart = anchor
                    actualEnd = minOf(actualEnd, anchor + 1)
                    reachesEnd = false
                }
            }
        }
        actualStart = actualStart.coerceAtMost(anchor)
        actualEnd = actualEnd.coerceAtLeast(anchor + 1)
        Arrays.sort(selected)
        return TextSelectionResult(
            selectedIds = selected,
            actualWindow = IndexedWindowBounds(actualStart, actualEnd),
            reachesTrackEnd = reachesEnd,
            capped = true,
        )
    }

    private fun readCuesFromDisk(
        eventIds: IntArray,
        isCancelled: () -> Boolean,
    ): Map<Int, SubtitleCueEvent>? {
        if (eventIds.isEmpty()) return emptyMap()
        val result = HashMap<Int, SubtitleCueEvent>(eventIds.size)
        val sharedBuf = ByteArray(TEXT_READ_BUFFER_BYTES)
        FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
            var idx = 0
            while (idx < eventIds.size) {
                if (isCancelled()) return null
                val groupLastIdx = findCoalescedGroupEnd(eventIds, idx)
                val groupStart = bodyOffsetOf(eventIds[idx])
                val lastId = eventIds[groupLastIdx]
                val spanBytes = (bodyOffsetOf(lastId) + bodyLengthOf(lastId) - groupStart).toInt()
                val buf = if (spanBytes <= sharedBuf.size) sharedBuf else ByteArray(spanBytes)
                val read = readFullyFromChannel(channel, groupStart, buf, spanBytes)
                decodeCoalescedBlock(eventIds, idx, groupLastIdx, groupStart, buf, read, result)
                idx = groupLastIdx + 1
            }
        }
        return result
    }

    @Suppress("LongParameterList") // 解码合并读取块中的连续对白正文并写入目标缓存表。
    private fun decodeCoalescedBlock(
        eventIds: IntArray,
        firstIdx: Int,
        lastIdx: Int,
        groupStart: Long,
        buf: ByteArray,
        bytesRead: Int,
        out: MutableMap<Int, SubtitleCueEvent>,
    ) {
        for (k in firstIdx..lastIdx) {
            val eventId = eventIds[k]
            val relStart = (bodyOffsetOf(eventId) - groupStart).toInt()
            val len = bodyLengthOf(eventId)
            if (relStart < 0 || relStart + len > bytesRead) continue
            val rawBody =
                String(buf, relStart, len, Charsets.UTF_8)
                    .replace("\u0000", "")
                    .replace("\r\n", "\n")
                    .replace('\r', '\n')
            val clean = SubtitleParser.stripSimpleMarkupInternal(rawBody)
            if (clean.isNotBlank()) {
                out[eventId] =
                    SubtitleCueEvent(
                        startUs = startMsArray[eventId].toLong() * TEXT_MICROS_PER_MILLISECOND,
                        endUs = endMsArray[eventId].toLong() * TEXT_MICROS_PER_MILLISECOND,
                        readOrder = eventId,
                        format = SubtitleFormatKind.PLAIN_TEXT,
                        spans = listOf(SubtitleSpan(text = clean)),
                    )
            }
        }
    }

    private fun findCoalescedGroupEnd(
        eventIds: IntArray,
        startIdx: Int,
    ): Int {
        val groupStart = bodyOffsetOf(eventIds[startIdx])
        var groupEnd = groupStart + bodyLengthOf(eventIds[startIdx])
        var groupLastIdx = startIdx
        while (groupLastIdx + 1 < eventIds.size) {
            val nextId = eventIds[groupLastIdx + 1]
            val nextOff = bodyOffsetOf(nextId)
            val nextEnd = nextOff + bodyLengthOf(nextId)
            val gap = nextOff - groupEnd
            val span = nextEnd - groupStart
            if (gap in 0L..TEXT_COALESCE_GAP_BYTES && span <= TEXT_READ_BUFFER_BYTES.toLong()) {
                groupEnd = nextEnd
                groupLastIdx++
            } else {
                break
            }
        }
        return groupLastIdx
    }

    private fun readFullyFromChannel(
        channel: FileChannel,
        offset: Long,
        dst: ByteArray,
        count: Int,
    ): Int {
        var copied = 0
        val bb = ByteBuffer.wrap(dst, 0, count)
        while (copied < count) {
            val read = channel.read(bb, offset + copied)
            if (read <= 0) break
            copied += read
        }
        return copied
    }

    /**
     * 封装普通文本窗口裁剪结果及收缩后的实际无遗漏覆盖区间。
     *
     * @property selectedIds 按升序排列的选中事件 ID 数组。
     * @property actualWindow 实际完整覆盖的时间区间 `[startMs, endMs)`。
     * @property reachesTrackEnd 实际窗口是否已无遗漏覆盖至轨道末尾。
     * @property capped 本次筛选是否因超过单窗口对白上限而发生了截断。
     */
    private class TextSelectionResult(
        val selectedIds: IntArray,
        val actualWindow: IndexedWindowBounds,
        val reachesTrackEnd: Boolean,
        val capped: Boolean,
    )
}

/**
 * 单遍纯字节流式扫描 UTF-8 SRT / WebVTT 文件并构建零装箱 [IndexedTextTrack]。
 *
 * 使用 64 KiB 固定读缓冲与 512 字节行头预览缓冲，跳过 WebVTT `NOTE`/`STYLE`/`REGION` 块，
 * 支持 `H+:MM:SS[.,]mmm` 与 WebVTT 省略小时 `MM:SS[.,]mmm` 格式及行尾 cue settings，
 * 建表期间结合动态堆预算进行 1.5x 扩容并在超限时安全抛出 [SubtitleTooLarge]。
 */
internal object TextSubtitleFileIndexer {
    /**
     * 对已落盘的 UTF-8 SRT / WebVTT 文件执行单遍纯字节流式索引构建。
     *
     * @param utf8File 已转码落盘的 UTF-8 文本字幕文件。
     * @param maxHeapBytes 进程最大可用堆估算（字节），用于推导建表峰值内存上限，单测可注入受控值。
     * @return 构建完成的磁盘支持文本索引轨道。
     */
    fun index(
        utf8File: File,
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
    ): IndexedTextTrack {
        val peakBudgetBytes = SubtitleIndexMemoryBudget.computeTrackIndexPeakBudgetBytes(maxHeapBytes)
        val state = ScanState(peakBudgetBytes)
        val buffer = ByteArray(TEXT_SCAN_BUFFER_BYTES)
        var fileOffset = 0L
        var bomHandled = false

        FileInputStream(utf8File).use { fis ->
            var eof = false
            while (!eof) {
                val read = fis.read(buffer)
                if (read < 0) {
                    eof = true
                } else if (read > 0) {
                    val start = if (!bomHandled) detectLeadingBomOffset(buffer, read, state) else 0
                    bomHandled = true
                    if (start > 0) fileOffset = start.toLong()
                    processChunkBytes(state, buffer, start, read, fileOffset)
                    fileOffset += (read - start).toLong()
                }
            }
        }
        if (state.lineTotalLength > 0L) {
            consumeScannedLine(state)
        }
        state.finalizePendingCue()
        return state.buildTrack(utf8File)
    }

    private fun detectLeadingBomOffset(
        buffer: ByteArray,
        read: Int,
        state: ScanState,
    ): Int {
        val hasBom =
            read >= TEXT_BOM_LENGTH &&
                (buffer[0].toInt() and TEXT_BYTE_MASK) == TEXT_BOM_EF &&
                (buffer[1].toInt() and TEXT_BYTE_MASK) == TEXT_BOM_BB &&
                (buffer[2].toInt() and TEXT_BYTE_MASK) == TEXT_BOM_BF
        if (hasBom) {
            state.lineStartOffset = TEXT_BOM_LENGTH.toLong()
            return TEXT_BOM_LENGTH
        }
        return 0
    }

    private fun processChunkBytes(
        state: ScanState,
        buffer: ByteArray,
        start: Int,
        end: Int,
        chunkBaseOffset: Long,
    ) {
        var i = start
        while (i < end) {
            val b = buffer[i]
            val absPos = chunkBaseOffset + (i - start).toLong()
            if (state.pendingCr && b == TEXT_ASCII_LF) {
                state.pendingCr = false
                state.lineStartOffset = absPos + 1L
                i++
            } else {
                state.pendingCr = false
                if (b == TEXT_ASCII_CR || b == TEXT_ASCII_LF) {
                    consumeScannedLine(state)
                    state.pendingCr = (b == TEXT_ASCII_CR)
                    state.lineStartOffset = absPos + 1L
                    i++
                } else {
                    if (state.previewLength < TEXT_LINE_PREVIEW_BYTES) {
                        state.previewBuf[state.previewLength++] = b
                    }
                    state.lineTotalLength++
                    i++
                }
            }
        }
    }

    private fun consumeScannedLine(state: ScanState) {
        val previewLen = state.previewLength
        val lineStart = state.lineStartOffset
        val lineLen = state.lineTotalLength
        state.previewLength = 0
        state.lineTotalLength = 0L

        var trimStart = 0
        var trimEnd = previewLen
        while (trimStart < trimEnd && isAsciiSpaceOrTab(state.previewBuf[trimStart])) trimStart++
        while (trimEnd > trimStart && isAsciiSpaceOrTab(state.previewBuf[trimEnd - 1])) trimEnd--
        val isBlank = trimStart >= trimEnd && lineLen <= TEXT_LINE_PREVIEW_BYTES.toLong()

        when (state.mode) {
            ScanMode.SKIPPING_VTT_BLOCK -> {
                if (isBlank) state.mode = ScanMode.SEEKING_CUE
            }

            ScanMode.COLLECTING_BODY -> {
                if (isBlank) {
                    state.finalizePendingCue()
                    state.mode = ScanMode.SEEKING_CUE
                } else {
                    if (state.bodyStartOffset < 0L) {
                        state.bodyStartOffset = lineStart
                    }
                    state.bodyEndOffset = lineStart + lineLen
                    if (trimStart < trimEnd) {
                        state.hasNonWhitespaceBody = true
                    }
                }
            }

            ScanMode.SEEKING_CUE -> {
                if (isBlank) return
                if (isVttIgnoredBlockHeader(state.previewBuf, trimStart, trimEnd)) {
                    state.mode = ScanMode.SKIPPING_VTT_BLOCK
                    return
                }
                val parsed = parseSrtOrVttTimestampRange(state.previewBuf, trimStart, trimEnd)
                if (parsed != null) {
                    state.beginCue(parsed.first, parsed.second)
                }
            }
        }
    }

    private fun isAsciiSpaceOrTab(b: Byte): Boolean = b == TEXT_ASCII_SPACE || b == TEXT_ASCII_TAB

    private fun isVttIgnoredBlockHeader(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Boolean =
        matchesBlockKeyword(buf, start, end, "NOTE") ||
            matchesBlockKeyword(buf, start, end, "STYLE") ||
            matchesBlockKeyword(buf, start, end, "REGION")

    private fun matchesBlockKeyword(
        buf: ByteArray,
        start: Int,
        end: Int,
        keyword: String,
    ): Boolean {
        val len = end - start
        if (len < keyword.length) return false
        for (i in keyword.indices) {
            if ((buf[start + i].toInt() and TEXT_BYTE_MASK) != keyword[i].code) return false
        }
        return len == keyword.length || isAsciiSpaceOrTab(buf[start + keyword.length])
    }

    /**
     * 零分配纯字节解析 SRT / WebVTT 时间轴行（`[H+:]MM:SS[.,]mmm --> [H+:]MM:SS[.,]mmm [cue settings]`）。
     *
     * @param buf UTF-8 行预览字节数组。
     * @param start 行内容起始下标（含）。
     * @param end 行内容结束下标（不含）。
     * @return 解析得到的 `(startMs, endMs)` 毫秒配对；非有效时间轴或 `endMs <= startMs` 时返回空。
     */
    internal fun parseSrtOrVttTimestampRange(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Pair<Int, Int>? {
        val arrowIdx = findArrowIndex(buf, start, end)
        if (arrowIdx <= start) return null
        val leftEnd = trimRight(buf, start, arrowIdx)
        val rightStart = trimLeft(buf, arrowIdx + TEXT_ARROW_LENGTH, end)
        if (leftEnd <= start || rightStart >= end) return null
        var rightEnd = rightStart
        while (rightEnd < end && !isAsciiSpaceOrTab(buf[rightEnd])) {
            rightEnd++
        }
        val startMs = parseSingleTimestampMs(buf, start, leftEnd)
        val endMs = parseSingleTimestampMs(buf, rightStart, rightEnd)
        return if (startMs >= 0 && endMs > startMs) startMs to endMs else null
    }

    private fun findArrowIndex(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        val limit = end - TEXT_ARROW_LENGTH
        for (p in start..limit) {
            if (buf[p] == TEXT_ASCII_DASH && buf[p + 1] == TEXT_ASCII_DASH && buf[p + 2] == TEXT_ASCII_GT) {
                return p
            }
        }
        return -1
    }

    private fun trimLeft(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        var s = start
        while (s < end && isAsciiSpaceOrTab(buf[s])) s++
        return s
    }

    private fun trimRight(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        var e = end
        while (e > start && isAsciiSpaceOrTab(buf[e - 1])) e--
        return e
    }

    private fun parseSingleTimestampMs(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        val c1 = indexOfByte(buf, start, end, TEXT_ASCII_COLON)
        val c2 = if (c1 > start) indexOfByte(buf, c1 + 1, end, TEXT_ASCII_COLON) else -1
        val fracSep = if (c1 > start) findFracSeparator(buf, if (c2 > 0) c2 + 1 else c1 + 1, end) else -1
        val validStructure = c1 > start && fracSep > start && end - (fracSep + 1) == TEXT_MILLISECOND_DIGITS
        if (!validStructure) return -1

        val hasHours = c2 > c1
        val fieldLengthsValid =
            if (hasHours) {
                c2 - (c1 + 1) in 1..TEXT_TWO_DIGITS && fracSep - (c2 + 1) == TEXT_TWO_DIGITS
            } else {
                c1 - start in 1..TEXT_TWO_DIGITS && fracSep - (c1 + 1) == TEXT_TWO_DIGITS
            }
        if (!fieldLengthsValid) return -1

        val hours = if (hasHours) parseUnsignedLong(buf, start, c1) else 0L
        val minutes = if (hasHours) parseUnsignedLong(buf, c1 + 1, c2) else parseUnsignedLong(buf, start, c1)
        val seconds = if (hasHours) parseUnsignedLong(buf, c2 + 1, fracSep) else parseUnsignedLong(buf, c1 + 1, fracSep)
        val millis = parseUnsignedLong(buf, fracSep + 1, end)
        if (hours < 0L || minutes < 0L || seconds < 0L || millis < 0L) return -1
        val totalMs =
            (hours * TEXT_SECONDS_PER_HOUR + minutes * TEXT_SECONDS_PER_MINUTE + seconds) * TEXT_MILLIS_PER_SECOND + millis
        return if (totalMs in 0L..Int.MAX_VALUE.toLong()) totalMs.toInt() else -1
    }

    private fun indexOfByte(
        buf: ByteArray,
        start: Int,
        end: Int,
        target: Byte,
    ): Int {
        for (p in start..<end) {
            if (buf[p] == target) return p
        }
        return -1
    }

    private fun findFracSeparator(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        for (p in start..<end) {
            val b = buf[p]
            if (b == TEXT_ASCII_DOT || b == TEXT_ASCII_COMMA) return p
        }
        return -1
    }

    private fun parseUnsignedLong(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Long {
        if (start >= end) return -1L
        var acc = 0L
        for (p in start..<end) {
            val d = buf[p] - TEXT_ASCII_ZERO
            if (d !in 0..TEXT_MAX_DIGIT) return -1L
            acc = acc * TEXT_DECIMAL_BASE + d.toLong()
        }
        return acc
    }

    /** 扫描 SRT / WebVTT 字节流时的状态机阶段。 */
    private enum class ScanMode {
        /** 寻找下一条字幕时间轴或 WebVTT 块头。 */
        SEEKING_CUE,

        /** 收集当前时间轴之后的正文行直到空行。 */
        COLLECTING_BODY,

        /** 跳过 WebVTT `NOTE`/`STYLE`/`REGION` 块直到空行。 */
        SKIPPING_VTT_BLOCK,
    }

    /**
     * 保存单遍流式扫描 SRT / WebVTT 文件过程中的可变状态与原始类型主表数组。
     *
     * @property peakBudgetBytes 允许的单轨道建索引峰值内存上限（字节）。
     */
    private class ScanState(
        private val peakBudgetBytes: Long,
    ) {
        val previewBuf = ByteArray(TEXT_LINE_PREVIEW_BYTES)
        var previewLength = 0
        var lineStartOffset = 0L
        var lineTotalLength = 0L
        var pendingCr = false
        var mode = ScanMode.SEEKING_CUE

        var pendingStartMs = 0
        var pendingEndMs = 0
        var bodyStartOffset = -1L
        var bodyEndOffset = -1L
        var hasNonWhitespaceBody = false

        private var startMsArray = IntArray(TEXT_INITIAL_EVENT_CAPACITY)
        private var endMsArray = IntArray(TEXT_INITIAL_EVENT_CAPACITY)
        private var packedRanges = LongArray(TEXT_INITIAL_EVENT_CAPACITY)
        private var count = 0

        fun beginCue(
            startMs: Int,
            endMs: Int,
        ) {
            pendingStartMs = startMs
            pendingEndMs = endMs
            bodyStartOffset = -1L
            bodyEndOffset = -1L
            hasNonWhitespaceBody = false
            mode = ScanMode.COLLECTING_BODY
        }

        fun finalizePendingCue() {
            if (mode != ScanMode.COLLECTING_BODY) return
            val offset = bodyStartOffset
            val rawLen = bodyEndOffset - offset
            if (hasNonWhitespaceBody && offset >= 0L && rawLen > 0L) {
                val cappedLen = minOf(rawLen, MAX_SINGLE_TEXT_CUE_BYTES.toLong()).toInt()
                appendEvent(pendingStartMs, pendingEndMs, offset, cappedLen)
            }
            bodyStartOffset = -1L
            bodyEndOffset = -1L
            hasNonWhitespaceBody = false
        }

        private fun appendEvent(
            startMs: Int,
            endMs: Int,
            offset: Long,
            length: Int,
        ) {
            if (count == startMsArray.size) {
                val nextCap =
                    try {
                        SubtitleIndexMemoryBudget.resolveSafeNextCapacity(
                            currentCap = startMsArray.size,
                            count = count,
                            budgetBytes = peakBudgetBytes,
                            growthSwitchThreshold = TEXT_GROWTH_SWITCH_THRESHOLD,
                            maxEventsCap = MAX_INDEXED_TEXT_EVENTS,
                        )
                    } catch (e: SubtitleTooLarge) {
                        releaseScanBuffers()
                        throw e
                    }
                startMsArray = startMsArray.copyOf(nextCap)
                endMsArray = endMsArray.copyOf(nextCap)
                packedRanges = packedRanges.copyOf(nextCap)
            }
            val id = count++
            startMsArray[id] = startMs
            endMsArray[id] = endMs
            packedRanges[id] = (offset shl TEXT_LENGTH_BITS) or (length.toLong() and TEXT_LENGTH_MASK)
        }

        private fun releaseScanBuffers() {
            startMsArray = IntArray(0)
            endMsArray = IntArray(0)
            packedRanges = LongArray(0)
        }

        fun buildTrack(file: File): IndexedTextTrack {
            try {
                SubtitleIndexMemoryBudget.ensureCompactCopyWithinBudget(
                    currentCap = startMsArray.size,
                    count = count,
                    budgetBytes = peakBudgetBytes,
                )
            } catch (e: SubtitleTooLarge) {
                releaseScanBuffers()
                throw e
            }
            val finalStarts = startMsArray.copyOf(count)
            startMsArray = IntArray(0)
            val finalEnds = endMsArray.copyOf(count)
            endMsArray = IntArray(0)
            val finalRanges = packedRanges.copyOf(count)
            packedRanges = LongArray(0)
            val index =
                TimelineBucketIndex(
                    startMsArray = finalStarts,
                    endMsArray = finalEnds,
                    eventCount = count,
                    byteLengths = null,
                    peakBudgetBytes = peakBudgetBytes,
                    baseTableBytes = TEXT_BASE_TABLE_BYTES_PER_EVENT * count.toLong(),
                )
            return IndexedTextTrack(
                file = file,
                startMsArray = finalStarts,
                endMsArray = finalEnds,
                packedRanges = finalRanges,
                timelineIndex = index,
            )
        }
    }
}
