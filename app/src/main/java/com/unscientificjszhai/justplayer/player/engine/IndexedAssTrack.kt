package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.SubtitleTooLarge
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Arrays
import java.util.Locale

/** 单条 ASS `Dialogue:` 事件允许索引与读取的最大字节数（4 MiB），超出视为畸形事件安全跳过。 */
internal const val MAX_SINGLE_ASS_EVENT_BYTES = 4 * 1024 * 1024

/** ASS/SSA/Aegisub 合法标准段标题集合（小写），用于在 `[Fonts]`/`[Graphics]` 段内防 UUencode `[...]` 误判。 */
internal val KNOWN_ASS_SECTION_HEADERS =
    setOf(
        "[script info]",
        "[v4 styles]",
        "[v4+ styles]",
        "[v4++ styles]",
        "[events]",
        "[fonts]",
        "[graphics]",
        "[aegisub project garbage]",
        "[aegisub extradata]",
    )

private const val SMALL_SCRIPT_MAX_EVENTS = 2_500
private const val SMALL_SCRIPT_MAX_BYTES = 512L * 1024L
private const val DEFAULT_TARGET_WINDOW_BYTES = 8L * 1024L * 1024L
private const val DEFAULT_HARD_CAP_WINDOW_BYTES = 16L * 1024L * 1024L
private const val DEFAULT_HARD_CAP_WINDOW_EVENTS = 32_000
private const val DEFAULT_MAX_BATCH_BYTES = 1 * 1024 * 1024
private const val DEFAULT_MAX_BATCH_EVENTS = 2_048
private const val CHUNK_OVERHEAD_RESERVE_BYTES = 64
private const val PRIORITY_ACTIVE_LONG = 0
private const val PRIORITY_ACTIVE_SHORT = 1
private const val PRIORITY_INACTIVE_LONG = 2
private const val PRIORITY_INACTIVE_SHORT = 3
private const val LENGTH_BITS = 24
private const val LENGTH_MASK = 0xFFFFFFL
private const val OVERSIZED_LENGTH_SENTINEL = 0xFFFFFF
private const val COALESCE_GAP_BYTES = 16L * 1024L
private const val READ_BUFFER_BYTES = 256 * 1024
private const val SCAN_BUFFER_BYTES = 64 * 1024
private const val MAX_LINE_PREVIEW_BYTES = 4_096
private const val INITIAL_EVENT_CAPACITY = 1_024
private const val GROWTH_SWITCH_THRESHOLD = 65_536
private const val OVERSIZED_ENTRY_ESTIMATED_BYTES = 32L
private const val CHAR_BYTES = 2L
private const val ASS_BASE_TABLE_BYTES_PER_EVENT = 20L
private const val INITIAL_BATCH_BYTES = 64 * 1024
private const val INITIAL_BATCH_EVENTS = 1_024
private const val MAX_SINGLE_EMBEDDED_FONT_BYTES = 32 * 1024 * 1024
private const val MAX_TOTAL_EMBEDDED_FONTS_BYTES = 96 * 1024 * 1024
private const val UUDECODE_MIN_BYTE = 33
private const val UUDECODE_MAX_BYTE = 96
private const val UUDECODE_GROUP_SIZE = 4
private const val UUDECODE_BYTES_PER_GROUP = 3
private const val UUDECODE_TAIL_TWO = 2
private const val UUDECODE_TAIL_THREE = 3
private const val UUDECODE_SHIFT_2 = 2
private const val UUDECODE_SHIFT_4 = 4
private const val UUDECODE_SHIFT_6 = 6
private const val UUDECODE_MASK_LOW4 = 0x0F
private const val UUDECODE_MASK_LOW2 = 0x03
private const val BYTE_MASK = 0xFF
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val MILLIS_PER_SECOND = 1_000L
private const val MICROS_PER_MILLISECOND = 1_000L
private const val DECISECOND_TO_MILLIS = 100L
private const val CENTISECOND_TO_MILLIS = 10L
private const val MAX_FRACTION_DIGITS = 3
private const val DECIMAL_BASE = 10
private const val DECIMAL_BASE_LONG = 10L
private const val MAX_DECIMAL_DIGIT = 9
private const val MAX_INT_DECIMAL_DIGITS = 11
private const val UTF8_BOM_LENGTH = 3
private const val ASS_STANDARD_COLUMN_COUNT = 10
private const val ASS_INDEX_LAYER = 0
private const val ASS_INDEX_START = 1
private const val ASS_INDEX_END = 2
private const val ASS_INDEX_STYLE = 3
private const val ASS_INDEX_NAME = 4
private const val ASS_INDEX_MARGIN_L = 5
private const val ASS_INDEX_MARGIN_R = 6
private const val ASS_INDEX_MARGIN_V = 7
private const val ASS_INDEX_EFFECT = 8
private const val ASS_INDEX_TEXT = 9
private const val DEFAULT_PLAY_RES_X = 384f
private const val DEFAULT_PLAY_RES_Y = 288f
private const val ASCII_CR = 0x0D.toByte()
private const val ASCII_LF = 0x0A.toByte()
private const val ASCII_SPACE = 0x20.toByte()
private const val ASCII_TAB = 0x09.toByte()
private const val ASCII_COLON = 0x3A.toByte()
private const val ASCII_COMMA = 0x2C.toByte()
private const val ASCII_DOT = 0x2E.toByte()
private const val ASCII_ZERO = 0x30.toByte()
private const val ASCII_MINUS = 0x2D.toByte()
private const val ASCII_PLUS = 0x2B.toByte()
private const val BOM_EF = 0xEF
private const val BOM_BB = 0xBB
private const val BOM_BF = 0xBF
private const val MAX_CUSTOM_SECTION_HEADER_LEN = 40
private const val MIN_CUSTOM_SECTION_HEADER_LEN = 3

/**
 * 依据当前所处段类型判定某 `[...]` 行是否为合法的 ASS/SSA 段标题。
 *
 * 在 `[Fonts]` 与 `[Graphics]` 段内严格仅接受 [KNOWN_ASS_SECTION_HEADERS]，
 * 防止 80 字符 UUencode 数据行恰好以 `[` 开头、`]` 结尾时被误判为新段标题导致字体被腰斩。
 *
 * @param trimmedLower 已去首尾空白并转为小写的行文本。
 * @param currentSection 当前所处段名（小写）。
 * @return 属于合法段切换标题时返回真。
 */
internal fun isRecognizedAssSectionHeader(
    trimmedLower: String,
    currentSection: String,
): Boolean {
    if (trimmedLower in KNOWN_ASS_SECTION_HEADERS) return true
    if (currentSection == "[fonts]" || currentSection == "[graphics]") return false
    if (trimmedLower.length !in MIN_CUSTOM_SECTION_HEADER_LEN..MAX_CUSTOM_SECTION_HEADER_LEN) return false
    if (!trimmedLower.startsWith('[') || !trimmedLower.endsWith(']')) return false
    for (i in 1..<(trimmedLower.length - 1)) {
        val c = trimmedLower[i]
        val validChar = c.isLetterOrDigit() || c == ' ' || c == '+' || c == '_' || c == '-'
        if (!validChar) return false
    }
    return true
}

/**
 * 描述 ASS 磁盘窗口规划、硬上限裁剪与有界分批提交的预算配置，支持单测注入小预算毫秒级复现边界场景。
 *
 * @property targetBytes 弹性窗口规划的目标字节预算，默认 8 MiB。
 * @property hardCapBytes 单窗口允许装载的最大原始事件总字节硬上限，默认 16 MiB。
 * @property hardCapEvents 单窗口允许装载的最大事件条数硬上限，默认 32,000 条。
 * @property maxBatchBytes 单个 [AssChunkBatch] 的字节上限，默认 1 MiB。
 * @property maxBatchEvents 单个 [AssChunkBatch] 的事件条数上限，默认 2,048 条。
 */
internal data class AssWindowBudget(
    val targetBytes: Long = DEFAULT_TARGET_WINDOW_BYTES,
    val hardCapBytes: Long = DEFAULT_HARD_CAP_WINDOW_BYTES,
    val hardCapEvents: Int = DEFAULT_HARD_CAP_WINDOW_EVENTS,
    val maxBatchBytes: Int = DEFAULT_MAX_BATCH_BYTES,
    val maxBatchEvents: Int = DEFAULT_MAX_BATCH_EVENTS,
) {
    /** 提供生产默认窗口与分批预算实例。 */
    internal companion object {
        /** 生产环境默认的窗口与批次内存预算。 */
        val DEFAULT = AssWindowBudget()
    }
}

/**
 * 描述窗口事件预算筛选结果及经被丢弃事件精确收缩后的无遗漏实际覆盖区间。
 *
 * @property selectedEventIds 按原始 `ReadOrder` 升序排列的选中事件 ID 数组。
 * @property actualWindow 保证零遗漏的实际覆盖时间范围 `[startMs, endMs)`。
 * @property reachesTrackEnd 实际窗口是否已无遗漏覆盖至轨道末尾。
 * @property capped 是否因触发条数或字节硬上限丢弃了部分候选事件。
 */
internal class WindowEventSelection(
    val selectedEventIds: IntArray,
    val actualWindow: IndexedWindowBounds,
    val reachesTrackEnd: Boolean,
    val capped: Boolean,
)

/**
 * 描述外挂 ASS/SSA 文件 `[Fonts]` 段中单个内封字体在磁盘上的原始 UUencode 字节区间。
 *
 * @property fontName 字体声明名称（`fontname:` 后的值）。
 * @property dataStartOffset 字体 UUencode 正文在文件中的起始字节偏移（含）。
 * @property dataEndOffset 字体 UUencode 正文在文件中的结束字节偏移（不含）。
 */
internal data class AssEmbeddedFontRange(
    val fontName: String,
    val dataStartOffset: Long,
    val dataEndOffset: Long,
)

/**
 * 封装索引化 ASS/SSA 轨道的脚本头与样式元数据。
 *
 * @property codecPrivateUtf8 合成后的标准脚本头 UTF-8 字节（含样式表、兼容补齐项与标准 10 列 `[Events] Format:`）。
 * @property playResX 脚本水平分辨率。
 * @property playResY 脚本垂直分辨率。
 * @property styles 已解析的样式表，供无 `libass` 时的回退绘制使用。
 * @property columnMap 源文件 `[Events] Format:` 的真实列映射。
 * @property embeddedFonts 索引阶段记录的 `[Fonts]` 字节区间列表。
 */
internal class AssIndexedHeaderMeta(
    val codecPrivateUtf8: ByteArray,
    val playResX: Float,
    val playResY: Float,
    val styles: Map<String, AssStyle>,
    val columnMap: AssEventColumnMap,
    val embeddedFonts: List<AssEmbeddedFontRange>,
)

/**
 * 封装零装箱 SoA 事件主表数组，供 [IndexedAssTrack] 按 `eventId` O(1) 访问时间区间与磁盘偏移。
 *
 * @property startMsArray 各事件生效起点毫秒数组。
 * @property endMsArray 各事件生效终点毫秒数组（排他）。
 * @property packedRanges 高 40 位无符号字节偏移、低 24 位字节长度的打包长整型数组。
 * @property oversizedLengths 单行长度达到或超过 16 MiB 时的稀疏长度兜底映射。
 * @property totalEventBytes 全部已索引有效事件的原始字节总和。
 * @property hasSkippedOversizedEvents 索引阶段是否跳过过超过 [MAX_SINGLE_ASS_EVENT_BYTES] 的超大畸形单行。
 * @property timelineIndex 基于时间区间与字节长度构建的零装箱两级时间分桶索引。
 */
internal class AssIndexedEventTable(
    val startMsArray: IntArray,
    val endMsArray: IntArray,
    val packedRanges: LongArray,
    val oversizedLengths: Map<Int, Int>,
    val totalEventBytes: Long,
    val hasSkippedOversizedEvents: Boolean,
    val timelineIndex: TimelineBucketIndex,
)

/**
 * 描述 ASS/SSA `[Events]` 段 `Format:` 行声明的列映射，支持任意列序、精简列与旧版 SSA `Marked` 列。
 *
 * @property columnCount 声明的列总数。
 * @property layerIndex `Layer` 列下标；仅在显式存在 `Layer` 列时非负，旧版 SSA `Marked` 列不映射至此。
 * @property startIndex `Start` 时间列下标。
 * @property endIndex `End` 时间列下标。
 * @property styleIndex `Style` 列下标，缺失时为 `-1`。
 * @property nameIndex `Name` 或 `Actor` 说话人列下标，缺失时为 `-1`。
 * @property marginLIndex `MarginL` 列下标，缺失时为 `-1`。
 * @property marginRIndex `MarginR` 列下标，缺失时为 `-1`。
 * @property marginVIndex `MarginV` 列下标，缺失时为 `-1`。
 * @property effectIndex `Effect` 列下标，缺失时为 `-1`。
 * @property textIndex `Text` 列下标，缺失时为 `-1`。
 * @property isCustomFormat 是否不同于标准 10 列 ASS/SSA 顺序，用于兼容补齐 `ScaledBorderAndShadow: yes`。
 */
@Suppress("LongParameterList") // 对应 ASS [Events] Format 标准的 10 个固定列下标与自定义标记。
internal class AssEventColumnMap(
    val columnCount: Int,
    val layerIndex: Int,
    val startIndex: Int,
    val endIndex: Int,
    val styleIndex: Int,
    val nameIndex: Int,
    val marginLIndex: Int,
    val marginRIndex: Int,
    val marginVIndex: Int,
    val effectIndex: Int,
    val textIndex: Int,
    val isCustomFormat: Boolean,
) {
    /** 解析 `[Events] Format:` 声明并提供默认标准 10 列映射。 */
    internal companion object {
        /** 标准 10 列 ASS 事件列映射。 */
        val DEFAULT_ASS =
            AssEventColumnMap(
                columnCount = ASS_STANDARD_COLUMN_COUNT,
                layerIndex = ASS_INDEX_LAYER,
                startIndex = ASS_INDEX_START,
                endIndex = ASS_INDEX_END,
                styleIndex = ASS_INDEX_STYLE,
                nameIndex = ASS_INDEX_NAME,
                marginLIndex = ASS_INDEX_MARGIN_L,
                marginRIndex = ASS_INDEX_MARGIN_R,
                marginVIndex = ASS_INDEX_MARGIN_V,
                effectIndex = ASS_INDEX_EFFECT,
                textIndex = ASS_INDEX_TEXT,
                isCustomFormat = false,
            )

        /**
         * 从 `Format:` 冒号后的原始列名串解析 [AssEventColumnMap]。
         *
         * @param rawColumns 逗号分隔的列名列表。
         * @return 解析后的列映射；无法识别有效列时回退为 [DEFAULT_ASS]。
         */
        fun parse(rawColumns: String): AssEventColumnMap {
            val cols = rawColumns.split(',').map { it.trim().lowercase(Locale.ROOT) }
            if (cols.isEmpty()) return DEFAULT_ASS
            val layerIdx = cols.indexOf("layer")
            val startIdx = cols.indexOf("start")
            val endIdx = cols.indexOf("end")
            val styleIdx = cols.indexOf("style")
            val nameIdx = cols.indexOf("name").takeIf { it >= 0 } ?: cols.indexOf("actor")
            val marginLIdx = cols.indexOf("marginl")
            val marginRIdx = cols.indexOf("marginr")
            val marginVIdx = cols.indexOf("marginv")
            val effectIdx = cols.indexOf("effect")
            val textIdx = cols.indexOf("text")
            val standardTail =
                cols.size == ASS_STANDARD_COLUMN_COUNT &&
                    (cols[0] == "layer" || cols[0] == "marked") &&
                    cols[1] == "start" &&
                    cols[2] == "end" &&
                    cols[ASS_INDEX_STYLE] == "style" &&
                    (cols[ASS_INDEX_NAME] == "name" || cols[ASS_INDEX_NAME] == "actor") &&
                    cols[ASS_INDEX_MARGIN_L] == "marginl" &&
                    cols[ASS_INDEX_MARGIN_R] == "marginr" &&
                    cols[ASS_INDEX_MARGIN_V] == "marginv" &&
                    cols[ASS_INDEX_EFFECT] == "effect" &&
                    cols[ASS_INDEX_TEXT] == "text"
            return AssEventColumnMap(
                columnCount = cols.size,
                layerIndex = layerIdx,
                startIndex = startIdx,
                endIndex = endIdx,
                styleIndex = styleIdx,
                nameIndex = nameIdx,
                marginLIndex = marginLIdx,
                marginRIndex = marginRIdx,
                marginVIndex = marginVIdx,
                effectIndex = effectIdx,
                textIndex = textIdx,
                isCustomFormat = !standardTail,
            )
        }
    }
}

/**
 * 供批量 JNI 通道 `ass_process_chunk` 复用的有界打包对白块缓冲区。
 *
 * 将多个规范化的 9 字段 Matroska Chunk 紧凑拼接在受 [maxBytes] / [maxEvents] 严格限制的 [utf8Bytes] 数组中，
 * 杜绝无上限倍增扩容触发 OOM；仅当空批次接收单条超 `maxBytes` 的合法大事件时按精确需求分配并在 [reset] 时立刻缩回基准容量。
 *
 * @property maxBytes 常规批次允许累积的最大字节数上限，默认 1 MiB。
 * @property maxEvents 单批次允许累积的最大事件条数上限，默认 2,048 条。
 */
internal class AssChunkBatch(
    val maxBytes: Int = DEFAULT_MAX_BATCH_BYTES,
    val maxEvents: Int = DEFAULT_MAX_BATCH_EVENTS,
) {
    /** 所有已打包对白块的连续 UTF-8 字节数组。 */
    var utf8Bytes: ByteArray = ByteArray(INITIAL_BATCH_BYTES.coerceAtMost(maxBytes.coerceAtLeast(1)))
        private set

    /** [utf8Bytes] 中当前有效字节长度。 */
    var utf8Length: Int = 0
        private set

    /** 成对记录每条对白块在 [utf8Bytes] 中的 `[offset, length]`。 */
    var offsetsAndLengths: IntArray = IntArray(INITIAL_BATCH_EVENTS.coerceAtMost(maxEvents.coerceAtLeast(1)) * 2)
        private set

    /** 成对记录每条对白块的 `[startMs, durationMs]`。 */
    var startAndDurationsMs: LongArray = LongArray(INITIAL_BATCH_EVENTS.coerceAtMost(maxEvents.coerceAtLeast(1)) * 2)
        private set

    /** 当前批次已写入的对白块条数。 */
    var count: Int = 0
        private set

    /**
     * 判断当前批次是否还能在不超出 [maxBytes] / [maxEvents] 的前提下容纳预计长度为 [estimatedChunkBytes] 的下一条事件。
     *
     * 空批次始终返回真，以允许单条处于 `maxBytes..MAX_SINGLE_ASS_EVENT_BYTES` 之间的合法大矢量事件独立成批。
     *
     * @param estimatedChunkBytes 预计写入本条规范化 Chunk 的字节数。
     * @return 可直接写入当前批次时返回真；需要先切分刷出再开新批时返回假。
     */
    fun canAccommodate(estimatedChunkBytes: Int): Boolean {
        if (count == 0) return true
        return count < maxEvents && utf8Length + estimatedChunkBytes <= maxBytes
    }

    /**
     * 创建仅包含当前有效字节与事件切片的紧凑只读副本，供后台锁外分批收集后安全跨线程提交。
     *
     * @return 与当前批次有效内容一致的紧凑 [AssChunkBatch] 副本。
     */
    fun snapshotCopy(): AssChunkBatch {
        val copy =
            AssChunkBatch(
                maxBytes = maxOf(maxBytes, utf8Length.coerceAtLeast(1)),
                maxEvents = maxOf(maxEvents, count.coerceAtLeast(1)),
            )
        copy.utf8Bytes = utf8Bytes.copyOf(utf8Length)
        copy.utf8Length = utf8Length
        copy.offsetsAndLengths = offsetsAndLengths.copyOf(count * 2)
        copy.startAndDurationsMs = startAndDurationsMs.copyOf(count * 2)
        copy.count = count
        return copy
    }

    /** 重置当前批次计数；若上一批因超长单条事件分配了大于 [maxBytes] 的缓冲则立即缩回基准容量。 */
    fun reset() {
        utf8Length = 0
        count = 0
        if (utf8Bytes.size > maxBytes) {
            utf8Bytes = ByteArray(INITIAL_BATCH_BYTES.coerceAtMost(maxBytes.coerceAtLeast(1)))
        }
    }

    /**
     * 追加单个字节至打包缓冲末尾。
     *
     * @param value 待写入的字节值。
     */
    fun appendByte(value: Byte) {
        ensureUtf8Capacity(1)
        utf8Bytes[utf8Length++] = value
    }

    /**
     * 追加源数组切片至打包缓冲末尾。
     *
     * @param source 源字节数组。
     * @param offset 切片起始下标。
     * @param length 切片字节数。
     */
    fun appendBytes(
        source: ByteArray,
        offset: Int,
        length: Int,
    ) {
        if (length <= 0) return
        ensureUtf8Capacity(length)
        System.arraycopy(source, offset, utf8Bytes, utf8Length, length)
        utf8Length += length
    }

    /**
     * 将十进制非负或有符号整数以 ASCII 字节直接写入缓冲末尾（零 String 分配）。
     *
     * @param value 待格式化的整数值。
     */
    fun appendInt(value: Int) {
        if (value == 0) {
            appendByte(ASCII_ZERO)
            return
        }
        var remaining = value
        if (remaining < 0) {
            if (remaining == Int.MIN_VALUE) {
                val minBytes = "-2147483648".toByteArray(Charsets.US_ASCII)
                appendBytes(minBytes, 0, minBytes.size)
                return
            }
            appendByte(ASCII_MINUS)
            remaining = -remaining
        }
        val startPos = utf8Length
        ensureUtf8Capacity(MAX_INT_DECIMAL_DIGITS)
        while (remaining > 0) {
            utf8Bytes[utf8Length++] = (ASCII_ZERO.toInt() + (remaining % DECIMAL_BASE)).toByte()
            remaining /= DECIMAL_BASE
        }
        var lo = startPos
        var hi = utf8Length - 1
        while (lo < hi) {
            val tmp = utf8Bytes[lo]
            utf8Bytes[lo] = utf8Bytes[hi]
            utf8Bytes[hi] = tmp
            lo++
            hi--
        }
    }

    /**
     * 提交当前已写入区间为一条完整的 Matroska Chunk 记录。
     *
     * @param chunkStartOffset 该条对白块在 [utf8Bytes] 中的起始偏移。
     * @param startMs 对白开始时间，单位毫秒。
     * @param durationMs 对白持续时间，单位毫秒。
     */
    fun commitChunk(
        chunkStartOffset: Int,
        startMs: Long,
        durationMs: Long,
    ) {
        val length = utf8Length - chunkStartOffset
        if (length <= 0) return
        val pairIndex = count * 2
        if (pairIndex + 2 > offsetsAndLengths.size) {
            val nextPairs = (offsetsAndLengths.size shl 1).coerceAtMost((maxEvents.coerceAtLeast(1) + 1) * 2)
            val finalSize = maxOf(nextPairs, pairIndex + 2)
            offsetsAndLengths = offsetsAndLengths.copyOf(finalSize)
            startAndDurationsMs = startAndDurationsMs.copyOf(finalSize)
        }
        offsetsAndLengths[pairIndex] = chunkStartOffset
        offsetsAndLengths[pairIndex + 1] = length
        startAndDurationsMs[pairIndex] = startMs
        startAndDurationsMs[pairIndex + 1] = durationMs.coerceAtLeast(1L)
        count++
    }

    private fun ensureUtf8Capacity(additional: Int) {
        val needed = utf8Length + additional
        if (needed <= utf8Bytes.size) return
        val hardCap = maxOf(maxBytes, MAX_SINGLE_ASS_EVENT_BYTES + CHUNK_OVERHEAD_RESERVE_BYTES)
        check(needed <= hardCap) { "AssChunkBatch 容量超过安全硬上限：$needed > $hardCap" }
        val newCap =
            if (needed <= maxBytes) {
                var cap = utf8Bytes.size.coerceAtLeast(INITIAL_BATCH_BYTES.coerceAtMost(maxBytes))
                while (cap < needed && cap < maxBytes) {
                    cap = (cap shl 1).coerceAtMost(maxBytes)
                }
                cap.coerceAtLeast(needed)
            } else {
                // 单条合法超 maxBytes 事件仅精确分配所需长度，严禁无界倍增扩容。
                needed
            }
        utf8Bytes = utf8Bytes.copyOf(newCap)
    }
}

/**
 * 磁盘支持的零装箱索引化 ASS/SSA 轨道。
 *
 * 所有 `Dialogue:` 行仅以原始类型数组记录时间区间与 64 位磁盘字节范围，不驻留对白文本对象；
 * 渲染时按条数与字节双预算规划时间窗口，并通过无常驻 FD 的 `FileChannel` 合并顺序读取、
 * 按有界小批次规范化为标准 9 字段 Matroska Chunk，严格保留原始 0 基 `ReadOrder` 以确保同层叠放与碰撞避让一致。
 *
 * @property file 落盘的 UTF-8 ASS/SSA 缓存文件。
 * @property fileSizeBytes 磁盘文件总字节数。
 * @param headerMeta 脚本头、样式表、列映射与 `[Fonts]` 字节区间元数据。
 * @param eventTable 零装箱 SoA 事件主表与两级时间分桶索引。
 */
internal class IndexedAssTrack(
    val file: File,
    val fileSizeBytes: Long,
    headerMeta: AssIndexedHeaderMeta,
    eventTable: AssIndexedEventTable,
) {
    /** 合成后的标准脚本头 UTF-8 字节（含全部样式表、兼容补齐项与标准 10 列 `[Events] Format:`）。 */
    val codecPrivateUtf8: ByteArray = headerMeta.codecPrivateUtf8

    /** 脚本水平分辨率。 */
    val playResX: Float = headerMeta.playResX

    /** 脚本垂直分辨率。 */
    val playResY: Float = headerMeta.playResY

    /** 已解析的样式表，供无 `libass` 时的回退绘制使用。 */
    val styles: Map<String, AssStyle> = headerMeta.styles

    /** 源文件 `[Events] Format:` 的真实列映射。 */
    val columnMap: AssEventColumnMap = headerMeta.columnMap

    /** 索引阶段记录的 `[Fonts]` 字节区间列表。 */
    val embeddedFonts: List<AssEmbeddedFontRange> = headerMeta.embeddedFonts

    /** 零装箱两级时间分桶索引。 */
    val timelineIndex: TimelineBucketIndex = eventTable.timelineIndex

    /** 全部已索引有效事件的累计字节数。 */
    val totalEventBytes: Long = eventTable.totalEventBytes

    /** 索引阶段是否跳过过超过单条上限的超大畸形事件。 */
    val hasSkippedOversizedEvents: Boolean = eventTable.hasSkippedOversizedEvents

    private val startMsArray: IntArray = eventTable.startMsArray
    private val endMsArray: IntArray = eventTable.endMsArray
    private val packedRanges: LongArray = eventTable.packedRanges
    private val oversizedLengths: Map<Int, Int> = eventTable.oversizedLengths

    /** 有效 `Dialogue:` 事件总数。 */
    val eventCount: Int
        get() = timelineIndex.eventCount

    /** 全部事件的最大结束时间（毫秒）。 */
    val maxEndMs: Int
        get() = timelineIndex.maxEndMs

    /** 脚本是否包含需要提取注入 `libass` 的内封 `[Fonts]` 段。 */
    val hasEmbeddedFonts: Boolean
        get() = embeddedFonts.isNotEmpty()

    /**
     * 判断当前脚本是否足够小，可直接一次性装入全部事件而无需滑动窗口。
     *
     * @return 事件数、文件总体积与累计事件字节均处于小脚本阈值内且无超大跳过行时返回真。
     */
    fun isSmallEnoughForFullLoad(): Boolean =
        eventCount <= SMALL_SCRIPT_MAX_EVENTS &&
            fileSizeBytes <= SMALL_SCRIPT_MAX_BYTES &&
            totalEventBytes <= SMALL_SCRIPT_MAX_BYTES &&
            !hasSkippedOversizedEvents

    /**
     * 读取指定事件在源文件中的 64 位字节偏移。
     *
     * @param eventId 0 基事件下标。
     * @return 文件内起始字节偏移。
     */
    fun byteOffsetOf(eventId: Int): Long = packedRanges[eventId] ushr LENGTH_BITS

    /**
     * 读取指定事件行在源文件中的有效字节长度（不含行尾换行符）。
     *
     * @param eventId 0 基事件下标。
     * @return 事件行字节长度。
     */
    fun byteLengthOf(eventId: Int): Int {
        val raw = (packedRanges[eventId] and LENGTH_MASK).toInt()
        return if (raw == OVERSIZED_LENGTH_SENTINEL) oversizedLengths.getValue(eventId) else raw
    }

    /**
     * 读取指定事件的开始时间（毫秒）。
     *
     * @param eventId 0 基事件下标。
     * @return 开始时间毫秒数。
     */
    fun startMsOf(eventId: Int): Int = startMsArray[eventId]

    /**
     * 读取指定事件的结束时间（毫秒）。
     *
     * @param eventId 0 基事件下标。
     * @return 结束时间毫秒数。
     */
    fun endMsOf(eventId: Int): Int = endMsArray[eventId]

    /**
     * 按条数与字节数双重硬预算筛选候选事件，并在发生截断时基于全部被丢弃事件的真实时间戳精确收缩实际无遗漏覆盖区间。
     *
     * @param candidateIds 按 `ReadOrder` 升序排列的窗口候选事件 ID 数组。
     * @param plannedWindow 初始规划的窗口范围 `[startMs, endMs)`。
     * @param anchorTimeMs 当前播放或定位锚点时间，单位毫秒。
     * @param budget 窗口条数与字节数预算配置。
     * @return 含选中升序事件 ID、收缩后的精确覆盖范围、是否触达轨尾与是否截断标记的筛选结果。
     */
    fun selectWindowEvents(
        candidateIds: IntArray,
        plannedWindow: IndexedWindowBounds,
        anchorTimeMs: Int,
        budget: AssWindowBudget = AssWindowBudget.DEFAULT,
    ): WindowEventSelection {
        if (candidateIds.isEmpty()) {
            return WindowEventSelection(
                selectedEventIds = candidateIds,
                actualWindow = plannedWindow,
                reachesTrackEnd = plannedWindow.endMs > maxEndMs,
                capped = false,
            )
        }
        var totalBytes = 0L
        for (id in candidateIds) {
            totalBytes += byteLengthOf(id).toLong()
        }
        if (candidateIds.size <= budget.hardCapEvents && totalBytes <= budget.hardCapBytes) {
            return WindowEventSelection(
                selectedEventIds = candidateIds,
                actualWindow = plannedWindow,
                reachesTrackEnd = plannedWindow.endMs > maxEndMs,
                capped = false,
            )
        }
        return selectCappedWindowEvents(candidateIds, plannedWindow, anchorTimeMs, budget)
    }

    /**
     * 以有界小批次流式读取 [eventIds] 并通过 [onBatchReady] 逐批提交给调用方，单批缓冲严格受 [batchBuffer] 上限约束。
     *
     * @param eventIds 按 `ReadOrder` 升序排列的待加载事件 ID 数组。
     * @param batchBuffer 可复用的有界批次缓冲区。
     * @param isCancelled 协作取消检查回调，用于拖动进度条或切轨时提前中止磁盘读取。
     * @param onBatchReady 每当批次装满或全部读取完成时执行的提交回调。
     * @return 完整执行完成返回真；中途被 [isCancelled] 取消或文件不可用时返回假。
     */
    fun streamChunksInBatches(
        eventIds: IntArray,
        batchBuffer: AssChunkBatch,
        isCancelled: () -> Boolean = { false },
        onBatchReady: (AssChunkBatch) -> Unit,
    ): Boolean {
        batchBuffer.reset()
        if (isCancelled()) return false
        if (eventIds.isEmpty()) return true
        if (!file.isFile) throw FileNotFoundException("外挂字幕缓存文件不可用")
        val fieldStarts = IntArray(columnMap.columnCount)
        val fieldEnds = IntArray(columnMap.columnCount)
        val sharedReadBuf = ByteArray(READ_BUFFER_BYTES)
        var cancelled = false

        FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
            var idx = 0
            while (idx < eventIds.size && !cancelled) {
                if (isCancelled()) {
                    cancelled = true
                } else {
                    val groupLastIdx = findCoalescedGroupEnd(eventIds, idx)
                    readAndStreamCoalescedGroup(
                        channel = channel,
                        eventIds = eventIds,
                        firstIdx = idx,
                        lastIdx = groupLastIdx,
                        sharedReadBuf = sharedReadBuf,
                        fieldStarts = fieldStarts,
                        fieldEnds = fieldEnds,
                        batchBuffer = batchBuffer,
                        onBatchReady = onBatchReady,
                    )
                    idx = groupLastIdx + 1
                }
            }
        }
        if (cancelled || isCancelled()) {
            batchBuffer.reset()
            return false
        }
        if (batchBuffer.count > 0) {
            onBatchReady(batchBuffer)
            batchBuffer.reset()
        }
        return true
    }

    /**
     * 在后台锁外读取 [eventIds] 并切分为有界小批次列表（单批字节受 [budget] 约束，总字节受单窗口硬预算约束）。
     *
     * @param eventIds 按 `ReadOrder` 升序排列的待加载事件 ID 数组。
     * @param budget 单批容量预算配置。
     * @param isCancelled 协作取消检查回调。
     * @return 有界批次列表；中途取消或文件不可用时返回空。
     */
    fun loadChunksAsBatches(
        eventIds: IntArray,
        budget: AssWindowBudget = AssWindowBudget.DEFAULT,
        isCancelled: () -> Boolean = { false },
    ): List<AssChunkBatch>? {
        if (eventIds.isEmpty()) return if (isCancelled()) null else emptyList()
        val batches = mutableListOf<AssChunkBatch>()
        val scratchBatch = AssChunkBatch(maxBytes = budget.maxBatchBytes, maxEvents = budget.maxBatchEvents)
        val ok =
            streamChunksInBatches(
                eventIds = eventIds,
                batchBuffer = scratchBatch,
                isCancelled = isCancelled,
            ) { ready ->
                batches += ready.snapshotCopy()
            }
        return if (ok) batches else null
    }

    @Suppress("LongParameterList") // 单次磁盘合并读取块内事件的共享缓冲区、字段解析与批次输出参数。
    private fun readAndStreamCoalescedGroup(
        channel: FileChannel,
        eventIds: IntArray,
        firstIdx: Int,
        lastIdx: Int,
        sharedReadBuf: ByteArray,
        fieldStarts: IntArray,
        fieldEnds: IntArray,
        batchBuffer: AssChunkBatch,
        onBatchReady: ((AssChunkBatch) -> Unit)?,
    ) {
        val groupStart = byteOffsetOf(eventIds[firstIdx])
        val lastId = eventIds[lastIdx]
        val spanBytes = (byteOffsetOf(lastId) + byteLengthOf(lastId) - groupStart).toInt()
        if (spanBytes > MAX_SINGLE_ASS_EVENT_BYTES) return
        val buf = if (spanBytes <= sharedReadBuf.size) sharedReadBuf else ByteArray(spanBytes)
        val actuallyRead = readFullyFromChannel(channel, groupStart, buf, spanBytes)
        for (k in firstIdx..lastIdx) {
            val eventId = eventIds[k]
            val len = byteLengthOf(eventId)
            val relStart = (byteOffsetOf(eventId) - groupStart).toInt()
            if (len > MAX_SINGLE_ASS_EVENT_BYTES || relStart < 0 || relStart + len > actuallyRead) continue
            if (onBatchReady != null && !batchBuffer.canAccommodate(len + CHUNK_OVERHEAD_RESERVE_BYTES)) {
                onBatchReady(batchBuffer)
                batchBuffer.reset()
            }
            normalizeDialogueToChunk(eventId, buf, relStart, len, batchBuffer, fieldStarts, fieldEnds)
        }
    }

    /**
     * 从磁盘按需流式 UUdecode 解码 `[Fonts]` 段中的全部内封字体附件。
     *
     * 严格遵循 `libass` 字体解码规则（每 4 个 `[33..96]` 字节还原 3 字节并处理 2/3 尾块），
     * 施加单字体 32 MiB 与总计 96 MiB 内存防护上限。
     *
     * @return 解码后的内封字体附件列表。
     */
    fun decodeEmbeddedFonts(): List<EmbeddedFontAttachment> {
        if (embeddedFonts.isEmpty()) return emptyList()
        if (!file.isFile) throw FileNotFoundException("外挂字幕缓存文件不可用")
        val result = mutableListOf<EmbeddedFontAttachment>()
        var totalDecoded = 0
        FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
            val readBuf = ByteArray(SCAN_BUFFER_BYTES)
            for (range in embeddedFonts) {
                if (totalDecoded >= MAX_TOTAL_EMBEDDED_FONTS_BYTES) break
                val remainingBudget = minOf(MAX_SINGLE_EMBEDDED_FONT_BYTES, MAX_TOTAL_EMBEDDED_FONTS_BYTES - totalDecoded)
                val decoded = decodeSingleFontRange(channel, range, readBuf, remainingBudget)
                if (decoded != null && decoded.isNotEmpty()) {
                    totalDecoded += decoded.size
                    result += EmbeddedFontAttachment(range.fontName, decoded)
                }
            }
        }
        return result
    }

    /**
     * 在原生 `libass` 不可用的纯 JVM 回退路径下，按需读取并解析当前时刻活跃的对白事件。
     *
     * @param timeUs 媒体采样时刻，单位微秒。
     * @return 按层级与原始 `ReadOrder` 排序的活跃字幕事件列表。
     */
    fun parseActiveCuesFallback(timeUs: Long): List<SubtitleCueEvent> {
        if (timeUs < 0L || eventCount == 0 || !file.isFile) return emptyList()
        val timeMs = (timeUs / MICROS_PER_MILLISECOND).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val ids = timelineIndex.queryAt(timeMs)
        if (ids.isEmpty()) return emptyList()
        val header =
            SubtitleDocument(
                format = SubtitleFormatKind.ASS_SSA,
                playResX = playResX,
                playResY = playResY,
                styles = styles,
                eventFormatColumns = fallbackColumnNames(),
            )
        val cues = mutableListOf<SubtitleCueEvent>()
        FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
            for (id in ids) {
                val len = byteLengthOf(id)
                if (len <= 0 || len > MAX_SINGLE_ASS_EVENT_BYTES) continue
                val buf = ByteArray(len)
                val read = readFullyFromChannel(channel, byteOffsetOf(id), buf, len)
                if (read <= 0) continue
                val line = String(buf, 0, read, Charsets.UTF_8)
                val cue =
                    SubtitleParser.parseAssSampleLine(
                        header = header,
                        line = line,
                        fallbackStartUs = startMsArray[id].toLong() * MICROS_PER_MILLISECOND,
                        fallbackEndUs = endMsArray[id].toLong() * MICROS_PER_MILLISECOND,
                        readOrder = id,
                    )
                if (cue != null && timeUs in cue.startUs..<cue.endUs) {
                    cues += cue
                }
            }
        }
        cues.sortWith(compareBy<SubtitleCueEvent> { it.layer }.thenBy { it.readOrder })
        return cues
    }

    private fun selectCappedWindowEvents(
        candidateIds: IntArray,
        plannedWindow: IndexedWindowBounds,
        anchorTimeMs: Int,
        budget: AssWindowBudget,
    ): WindowEventSelection {
        val rankedIndices =
            Array(candidateIds.size) { idx -> idx }.also { arr ->
                arr.sortWith(
                    compareBy<Int> { priorityTier(candidateIds[it], anchorTimeMs) }
                        .thenBy { temporalDistanceToAnchor(candidateIds[it], anchorTimeMs) }
                        .thenBy { candidateIds[it] },
                )
            }
        val selectedMask = BooleanArray(candidateIds.size)
        val selectedBuf = IntArray(minOf(candidateIds.size, budget.hardCapEvents))
        var selectedCount = 0
        var selectedBytes = 0L
        for (candIdx in rankedIndices) {
            if (selectedCount >= budget.hardCapEvents) break
            val id = candidateIds[candIdx]
            val len = byteLengthOf(id).toLong()
            if (len > MAX_SINGLE_ASS_EVENT_BYTES.toLong()) continue
            if (selectedBytes + len <= budget.hardCapBytes || selectedCount == 0) {
                selectedMask[candIdx] = true
                selectedBuf[selectedCount++] = id
                selectedBytes += len
            }
        }
        val selectedIds = selectedBuf.copyOf(selectedCount)
        Arrays.sort(selectedIds)
        return shrinkActualWindowForDropped(candidateIds, selectedMask, selectedIds, plannedWindow, anchorTimeMs)
    }

    private fun priorityTier(
        eventId: Int,
        anchorTimeMs: Int,
    ): Int {
        val isActive = anchorTimeMs in startMsArray[eventId]..<endMsArray[eventId]
        val isLong = timelineIndex.isLongSpan(eventId)
        return when {
            isLong && isActive -> PRIORITY_ACTIVE_LONG
            isActive -> PRIORITY_ACTIVE_SHORT
            isLong -> PRIORITY_INACTIVE_LONG
            else -> PRIORITY_INACTIVE_SHORT
        }
    }

    private fun temporalDistanceToAnchor(
        eventId: Int,
        anchorTimeMs: Int,
    ): Int {
        val s = startMsArray[eventId]
        val e = endMsArray[eventId]
        return when {
            anchorTimeMs in s..<e -> 0
            anchorTimeMs < s -> s - anchorTimeMs
            else -> anchorTimeMs - e + 1
        }
    }

    private fun shrinkActualWindowForDropped(
        candidateIds: IntArray,
        selectedMask: BooleanArray,
        selectedIds: IntArray,
        plannedWindow: IndexedWindowBounds,
        anchorTimeMs: Int,
    ): WindowEventSelection {
        var actualStart = plannedWindow.startMs
        var actualEnd = plannedWindow.endMs
        var reachesTrackEnd = plannedWindow.endMs > maxEndMs
        for (i in candidateIds.indices) {
            if (selectedMask[i]) continue
            val id = candidateIds[i]
            val dStart = startMsArray[id]
            val dEnd = endMsArray[id]
            when {
                dStart > anchorTimeMs -> {
                    actualEnd = minOf(actualEnd, dStart)
                    reachesTrackEnd = false
                }

                dEnd <= anchorTimeMs -> {
                    actualStart = maxOf(actualStart, dEnd)
                }

                else -> {
                    actualStart = anchorTimeMs
                    actualEnd = minOf(actualEnd, anchorTimeMs + 1)
                    reachesTrackEnd = false
                }
            }
        }
        // 安全钳制，保证锚点始终落在实际覆盖窗口 [actualStart, actualEnd) 内。
        actualStart = actualStart.coerceAtMost(anchorTimeMs)
        actualEnd = actualEnd.coerceAtLeast(anchorTimeMs + 1)
        return WindowEventSelection(
            selectedEventIds = selectedIds,
            actualWindow = IndexedWindowBounds(actualStart, actualEnd),
            reachesTrackEnd = reachesTrackEnd,
            capped = true,
        )
    }

    private fun findCoalescedGroupEnd(
        selected: IntArray,
        startIdx: Int,
    ): Int {
        val groupStart = byteOffsetOf(selected[startIdx])
        var groupEnd = groupStart + byteLengthOf(selected[startIdx])
        var groupLastIdx = startIdx
        while (groupLastIdx + 1 < selected.size) {
            val nextId = selected[groupLastIdx + 1]
            val nextOff = byteOffsetOf(nextId)
            val nextEnd = nextOff + byteLengthOf(nextId)
            val gap = nextOff - groupEnd
            val span = nextEnd - groupStart
            if (gap in 0L..COALESCE_GAP_BYTES && span <= READ_BUFFER_BYTES.toLong()) {
                groupEnd = nextEnd
                groupLastIdx++
            } else {
                break
            }
        }
        return groupLastIdx
    }

    private fun fallbackColumnNames(): List<String> {
        val cols = MutableList(columnMap.columnCount) { "" }
        if (columnMap.layerIndex in cols.indices) cols[columnMap.layerIndex] = "layer"
        if (columnMap.startIndex in cols.indices) cols[columnMap.startIndex] = "start"
        if (columnMap.endIndex in cols.indices) cols[columnMap.endIndex] = "end"
        if (columnMap.styleIndex in cols.indices) cols[columnMap.styleIndex] = "style"
        if (columnMap.nameIndex in cols.indices) cols[columnMap.nameIndex] = "name"
        if (columnMap.marginLIndex in cols.indices) cols[columnMap.marginLIndex] = "marginl"
        if (columnMap.marginRIndex in cols.indices) cols[columnMap.marginRIndex] = "marginr"
        if (columnMap.marginVIndex in cols.indices) cols[columnMap.marginVIndex] = "marginv"
        if (columnMap.effectIndex in cols.indices) cols[columnMap.effectIndex] = "effect"
        if (columnMap.textIndex in cols.indices) cols[columnMap.textIndex] = "text"
        return cols
    }

    @Suppress("LongParameterList") // 零分配字节级规范化需要同时接收源切片与复用字段边界数组。
    private fun normalizeDialogueToChunk(
        eventId: Int,
        buf: ByteArray,
        relStart: Int,
        length: Int,
        outBatch: AssChunkBatch,
        fieldStarts: IntArray,
        fieldEnds: IntArray,
    ) {
        var lineEnd = relStart + length
        while (lineEnd > relStart && (buf[lineEnd - 1] == ASCII_CR || buf[lineEnd - 1] == ASCII_LF)) {
            lineEnd--
        }
        val colonPos = findFirstColon(buf, relStart, lineEnd)
        if (colonPos < 0) return
        var pos = colonPos + 1
        while (pos < lineEnd && (buf[pos] == ASCII_SPACE || buf[pos] == ASCII_TAB)) {
            pos++
        }
        val colCount = columnMap.columnCount
        if (colCount <= 0) return
        var fieldIdx = 0
        fieldStarts[0] = pos
        while (fieldIdx < colCount - 1 && pos < lineEnd) {
            if (buf[pos] == ASCII_COMMA) {
                fieldEnds[fieldIdx] = pos
                fieldIdx++
                fieldStarts[fieldIdx] = pos + 1
            }
            pos++
        }
        if (fieldIdx < colCount - 1) return
        fieldEnds[colCount - 1] = lineEnd

        val chunkOffset = outBatch.utf8Length
        outBatch.appendInt(eventId)
        outBatch.appendByte(ASCII_COMMA)
        appendLayerField(outBatch, buf, fieldStarts, fieldEnds)
        outBatch.appendByte(ASCII_COMMA)
        appendTrimmedField(outBatch, buf, fieldStarts, fieldEnds, columnMap.styleIndex, defaultZero = false)
        outBatch.appendByte(ASCII_COMMA)
        appendTrimmedField(outBatch, buf, fieldStarts, fieldEnds, columnMap.nameIndex, defaultZero = false)
        outBatch.appendByte(ASCII_COMMA)
        appendTrimmedField(outBatch, buf, fieldStarts, fieldEnds, columnMap.marginLIndex, defaultZero = true)
        outBatch.appendByte(ASCII_COMMA)
        appendTrimmedField(outBatch, buf, fieldStarts, fieldEnds, columnMap.marginRIndex, defaultZero = true)
        outBatch.appendByte(ASCII_COMMA)
        appendTrimmedField(outBatch, buf, fieldStarts, fieldEnds, columnMap.marginVIndex, defaultZero = true)
        outBatch.appendByte(ASCII_COMMA)
        appendTrimmedField(outBatch, buf, fieldStarts, fieldEnds, columnMap.effectIndex, defaultZero = false)
        outBatch.appendByte(ASCII_COMMA)
        val textIdx = columnMap.textIndex
        if (textIdx in 0..<colCount) {
            val tStart = fieldStarts[textIdx]
            val tEnd = fieldEnds[textIdx]
            if (tEnd > tStart) {
                outBatch.appendBytes(buf, tStart, tEnd - tStart)
            }
        }
        val startMs = startMsArray[eventId].toLong()
        val durationMs = (endMsArray[eventId] - startMsArray[eventId]).coerceAtLeast(1).toLong()
        outBatch.commitChunk(chunkOffset, startMs, durationMs)
    }

    private fun findFirstColon(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        for (p in start..<end) {
            if (buf[p] == ASCII_COLON) return p
        }
        return -1
    }

    private fun appendLayerField(
        outBatch: AssChunkBatch,
        buf: ByteArray,
        fieldStarts: IntArray,
        fieldEnds: IntArray,
    ) {
        val layerIdx = columnMap.layerIndex
        if (layerIdx < 0 || layerIdx >= fieldStarts.size) {
            outBatch.appendByte(ASCII_ZERO)
            return
        }
        val parsed = parseAsciiIntOrZero(buf, fieldStarts[layerIdx], fieldEnds[layerIdx])
        outBatch.appendInt(parsed)
    }

    @Suppress("LongParameterList") // 抽取单个字段字节切片并按需回退默认值 `0`。
    private fun appendTrimmedField(
        outBatch: AssChunkBatch,
        buf: ByteArray,
        fieldStarts: IntArray,
        fieldEnds: IntArray,
        colIdx: Int,
        defaultZero: Boolean,
    ) {
        if (colIdx < 0 || colIdx >= fieldStarts.size) {
            if (defaultZero) outBatch.appendByte(ASCII_ZERO)
            return
        }
        var s = fieldStarts[colIdx]
        var e = fieldEnds[colIdx]
        while (s < e && (buf[s] == ASCII_SPACE || buf[s] == ASCII_TAB)) s++
        while (e > s && (buf[e - 1] == ASCII_SPACE || buf[e - 1] == ASCII_TAB)) e--
        if (e > s) {
            outBatch.appendBytes(buf, s, e - s)
        } else if (defaultZero) {
            outBatch.appendByte(ASCII_ZERO)
        }
    }

    private fun parseAsciiIntOrZero(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        var s = start
        var e = end
        while (s < e && (buf[s] == ASCII_SPACE || buf[s] == ASCII_TAB)) s++
        while (e > s && (buf[e - 1] == ASCII_SPACE || buf[e - 1] == ASCII_TAB)) e--
        if (s >= e) return 0
        var negative = false
        if (buf[s] == ASCII_MINUS) {
            negative = true
            s++
        } else if (buf[s] == ASCII_PLUS) {
            s++
        }
        var acc = 0L
        var valid = s < e
        var p = s
        while (valid && p < e) {
            val d = buf[p] - ASCII_ZERO
            if (d !in 0..MAX_DECIMAL_DIGIT) {
                valid = false
            } else {
                acc = acc * DECIMAL_BASE_LONG + d.toLong()
                if (acc > Int.MAX_VALUE.toLong()) valid = false
            }
            p++
        }
        return if (!valid) 0 else if (negative) -acc.toInt() else acc.toInt()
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

    private fun decodeSingleFontRange(
        channel: FileChannel,
        range: AssEmbeddedFontRange,
        readBuf: ByteArray,
        maxDecodedBytes: Int,
    ): ByteArray? {
        val decoder = UuFontDecoder(maxDecodedBytes)
        var pos = range.dataStartOffset
        while (pos < range.dataEndOffset) {
            val toRead = minOf(readBuf.size.toLong(), range.dataEndOffset - pos).toInt()
            val read = readFullyFromChannel(channel, pos, readBuf, toRead)
            if (read <= 0) break
            pos += read
            if (!decoder.consume(readBuf, read)) return null
        }
        return decoder.finish()
    }

    /**
     * 按 `libass` 规则流式 UUdecode 单个 `[Fonts]` 字节区间的有状态解码器。
     *
     * @param maxDecodedBytes 允许解码输出的最大字节数上限。
     */
    private class UuFontDecoder(
        private val maxDecodedBytes: Int,
    ) {
        private val out = ByteArrayOutputStream()
        private val group = IntArray(UUDECODE_GROUP_SIZE)
        private var groupLen = 0

        fun consume(
            buf: ByteArray,
            length: Int,
        ): Boolean {
            for (i in 0..<length) {
                val b = buf[i].toInt() and BYTE_MASK
                if (b !in UUDECODE_MIN_BYTE..UUDECODE_MAX_BYTE) continue
                group[groupLen++] = b - UUDECODE_MIN_BYTE
                if (groupLen == UUDECODE_GROUP_SIZE) {
                    if (out.size() + UUDECODE_BYTES_PER_GROUP > maxDecodedBytes) return false
                    out.write(((group[0] shl UUDECODE_SHIFT_2) or (group[1] ushr UUDECODE_SHIFT_4)) and BYTE_MASK)
                    out.write(
                        (((group[1] and UUDECODE_MASK_LOW4) shl UUDECODE_SHIFT_4) or (group[2] ushr UUDECODE_SHIFT_2)) and BYTE_MASK,
                    )
                    out.write((((group[2] and UUDECODE_MASK_LOW2) shl UUDECODE_SHIFT_6) or group[UUDECODE_TAIL_THREE]) and BYTE_MASK)
                    groupLen = 0
                }
            }
            return true
        }

        fun finish(): ByteArray {
            if (groupLen == UUDECODE_TAIL_TWO && out.size() + 1 <= maxDecodedBytes) {
                out.write(((group[0] shl UUDECODE_SHIFT_2) or (group[1] ushr UUDECODE_SHIFT_4)) and BYTE_MASK)
            } else if (groupLen == UUDECODE_TAIL_THREE && out.size() + UUDECODE_TAIL_TWO <= maxDecodedBytes) {
                out.write(((group[0] shl UUDECODE_SHIFT_2) or (group[1] ushr UUDECODE_SHIFT_4)) and BYTE_MASK)
                out.write((((group[1] and UUDECODE_MASK_LOW4) shl UUDECODE_SHIFT_4) or (group[2] ushr UUDECODE_SHIFT_2)) and BYTE_MASK)
            }
            return out.toByteArray()
        }
    }
}

/**
 * 描述未截断已加载窗口在执行原生修剪后，仍存活于 `libass` 轨道中的保留事件统计。
 *
 * @property eventCount 修剪后仍存活的保留事件条数。
 * @property totalBytes 修剪后仍存活的保留事件原始字节总和。
 */
internal data class RetainedWindowStats(
    val eventCount: Int,
    val totalBytes: Long,
)

/**
 * 统计未截断已加载窗口 `[loadedStartMs, loadedEndMs)` 在执行原生 `ass_prune_events(pruneBeforeMs)` 后，
 * 仍存活于 `libass` 轨道中的事件条数与原始字节总和。
 *
 * 原生修剪仅移除 `endMs < pruneBeforeMs` 的事件，因此精确保留并计入所有 `endMs >= pruneBeforeMs` 的事件。
 *
 * @param loadedStartMs 当前已加载窗口起点（毫秒）。
 * @param loadedEndMs 当前已加载窗口终点（毫秒，排他）。
 * @param pruneBeforeMs 计划执行的修剪截止时间（毫秒）；为空表示不执行修剪，全部计入。
 * @return 存活保留事件的条数与字节总和。
 */
internal fun IndexedAssTrack.measureRetainedEventsAfterPrune(
    loadedStartMs: Int,
    loadedEndMs: Int,
    pruneBeforeMs: Int?,
): RetainedWindowStats {
    if (loadedEndMs <= loadedStartMs || eventCount <= 0) return RetainedWindowStats(0, 0L)
    val ids = timelineIndex.queryRange(loadedStartMs, loadedEndMs, minStartMs = Int.MIN_VALUE)
    var keptCount = 0
    var keptBytes = 0L
    for (id in ids) {
        if (pruneBeforeMs == null || endMsOf(id) >= pruneBeforeMs) {
            keptCount++
            keptBytes += byteLengthOf(id).toLong()
        }
    }
    return RetainedWindowStats(keptCount, keptBytes)
}

/**
 * 单遍流式扫描落盘的 UTF-8 ASS/SSA 文件并构建零装箱 [IndexedAssTrack]。
 *
 * 使用 64 KiB 固定读缓冲与 4 KiB 行前缀预览缓冲，正确处理 UTF-8 BOM、跨块 `\r\n`/`\n`/`\r`/无尾换行、
 * 位于 `[Fonts]` 或 `[Events]` 之后的样式表、超长 `\p1` 矢量绘图行、单行超 4 MiB 畸形跳过、
 * 动态堆预算上限拦截以及严格遵循 `libass` 契约的 `[Fonts]`/`[Graphics]` 段边界识别。
 */
internal object AssFileIndexer {
    /**
     * 对已落盘的 UTF-8 ASS/SSA 文件执行单遍流式索引构建。
     *
     * @param utf8File 已转码落盘的 UTF-8 ASS/SSA 文件。
     * @param maxHeapBytes 进程最大可用堆估算（字节），用于推导建表峰值内存上限，单测可注入受控值。
     * @return 构建完成的磁盘支持索引轨道。
     */
    fun index(
        utf8File: File,
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
    ): IndexedAssTrack {
        val peakBudgetBytes = SubtitleIndexMemoryBudget.computeTrackIndexPeakBudgetBytes(maxHeapBytes)
        val state = ScanState(peakBudgetBytes)
        val buffer = ByteArray(SCAN_BUFFER_BYTES)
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
            consumeScannedLine(state, fileOffset)
        }
        state.closeOpenFont(fileOffset)
        return state.buildTrack(utf8File, utf8File.length())
    }

    private fun detectLeadingBomOffset(
        buffer: ByteArray,
        read: Int,
        state: ScanState,
    ): Int {
        val hasUtf8Bom =
            read >= UTF8_BOM_LENGTH &&
                (buffer[0].toInt() and BYTE_MASK) == BOM_EF &&
                (buffer[1].toInt() and BYTE_MASK) == BOM_BB &&
                (buffer[2].toInt() and BYTE_MASK) == BOM_BF
        if (hasUtf8Bom) {
            state.lineStartOffset = UTF8_BOM_LENGTH.toLong()
            return UTF8_BOM_LENGTH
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
            if (state.pendingCr && b == ASCII_LF) {
                state.pendingCr = false
                state.lineStartOffset = absPos + 1L
                i++
            } else {
                state.pendingCr = false
                if (b == ASCII_CR || b == ASCII_LF) {
                    consumeScannedLine(state, absPos + 1L)
                    state.pendingCr = (b == ASCII_CR)
                    state.lineStartOffset = absPos + 1L
                    i++
                } else {
                    if (state.previewLength < MAX_LINE_PREVIEW_BYTES) {
                        state.previewBuf[state.previewLength++] = b
                    }
                    state.lineTotalLength++
                    i++
                }
            }
        }
    }

    private fun consumeScannedLine(
        state: ScanState,
        nextLineOffset: Long,
    ) {
        val previewLen = state.previewLength
        val lineStart = state.lineStartOffset
        val lineLen = state.lineTotalLength
        state.previewLength = 0
        state.lineTotalLength = 0L

        var trimStart = 0
        var trimEnd = previewLen
        while (trimStart < trimEnd && (state.previewBuf[trimStart] == ASCII_SPACE || state.previewBuf[trimStart] == ASCII_TAB)) {
            trimStart++
        }
        while (trimEnd > trimStart && (state.previewBuf[trimEnd - 1] == ASCII_SPACE || state.previewBuf[trimEnd - 1] == ASCII_TAB)) {
            trimEnd--
        }
        if (trimStart >= trimEnd) return

        // 检查段标题：在 [Fonts]/[Graphics] 内仅接受已知合法段头，防止 UUencode `[...]` 80 字符行误切段。
        if (state.previewBuf[trimStart] == '['.code.toByte() &&
            lineLen <= MAX_LINE_PREVIEW_BYTES.toLong() &&
            state.previewBuf[trimEnd - 1] == ']'.code.toByte()
        ) {
            val headerText = String(state.previewBuf, trimStart, trimEnd - trimStart, Charsets.UTF_8)
            val headerLower = headerText.lowercase(Locale.ROOT)
            if (isRecognizedAssSectionHeader(headerLower, state.section)) {
                handleSectionHeader(state, headerText, headerLower, lineStart)
                return
            }
        }

        when (state.section) {
            "[events]" -> handleEventLine(state, trimStart, trimEnd, lineStart, lineLen)
            "[fonts]" -> handleFontLine(state, trimStart, trimEnd, lineStart, nextLineOffset)
            "[graphics]" -> Unit
            "[v4+ styles]", "[v4++ styles]", "[v4 styles]" -> handleStyleLine(state, trimStart, trimEnd)
            "[script info]", "" -> handleScriptInfoLine(state, trimStart, trimEnd)
        }
    }

    private fun handleSectionHeader(
        state: ScanState,
        headerText: String,
        headerLower: String,
        lineStart: Long,
    ) {
        if (state.section == "[fonts]") {
            state.closeOpenFont(lineStart)
        }
        state.section = headerLower
        if (headerLower == "[v4 styles]") {
            state.isV4Legacy = true
        }
        if (headerLower == "[v4+ styles]" || headerLower == "[v4++ styles]" || headerLower == "[v4 styles]") {
            state.styleSections.append(headerText).append('\n')
        }
    }

    private fun handleScriptInfoLine(
        state: ScanState,
        trimStart: Int,
        trimEnd: Int,
    ) {
        val line = String(state.previewBuf, trimStart, trimEnd - trimStart, Charsets.UTF_8)
        if (line.contains("FFmpeg/Lavc", ignoreCase = true)) {
            state.detectedLegacyFfmpeg = true
        }
        if (line.startsWith(';') || line.startsWith("!:")) return
        state.scriptInfoLines.append(line).append('\n')
        when {
            line.startsWith("PlayResX:", ignoreCase = true) -> {
                line.substringAfter(':').trim().toFloatOrNull()?.takeIf { it > 0f }?.let { state.playResX = it }
            }

            line.startsWith("PlayResY:", ignoreCase = true) -> {
                line.substringAfter(':').trim().toFloatOrNull()?.takeIf { it > 0f }?.let { state.playResY = it }
            }

            line.startsWith("ScriptType:", ignoreCase = true) -> {
                if (line.substringAfter(':').trim().equals("v4.00", ignoreCase = true)) {
                    state.isV4Legacy = true
                }
            }

            line.startsWith("ScaledBorderAndShadow:", ignoreCase = true) -> {
                state.hasScaledBorderAndShadow = true
            }
        }
    }

    private fun handleStyleLine(
        state: ScanState,
        trimStart: Int,
        trimEnd: Int,
    ) {
        val line = String(state.previewBuf, trimStart, trimEnd - trimStart, Charsets.UTF_8)
        if (line.startsWith(';') || line.startsWith("!:")) return
        state.styleSections.append(line).append('\n')
        when {
            line.startsWith("Format:", ignoreCase = true) -> {
                state.styleColumns = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
            }

            line.startsWith("Style:", ignoreCase = true) -> {
                val legacy = state.isV4Legacy || state.section == "[v4 styles]"
                val parsed = SubtitleParser.parseAssStyleInternal(line.substringAfter(':'), state.styleColumns, legacy)
                if (parsed != null) {
                    state.styles[parsed.name.lowercase(Locale.ROOT)] = parsed
                }
            }
        }
    }

    private fun handleFontLine(
        state: ScanState,
        trimStart: Int,
        trimEnd: Int,
        lineStart: Long,
        nextLineOffset: Long,
    ) {
        if (!startsWithAsciiIgnoreCase(state.previewBuf, trimStart, trimEnd, "fontname:")) return
        state.closeOpenFont(lineStart)
        val line = String(state.previewBuf, trimStart, trimEnd - trimStart, Charsets.UTF_8)
        val name = line.substringAfter(':').trim()
        if (name.isNotEmpty()) {
            state.openFontName = name
            state.openFontDataStart = nextLineOffset
        }
    }

    private fun handleEventLine(
        state: ScanState,
        trimStart: Int,
        trimEnd: Int,
        lineStart: Long,
        lineLen: Long,
    ) {
        if (startsWithAsciiIgnoreCase(state.previewBuf, trimStart, trimEnd, "dialogue:")) {
            indexDialogueLine(state, trimStart, trimEnd, lineStart, lineLen)
            return
        }
        if (startsWithAsciiIgnoreCase(state.previewBuf, trimStart, trimEnd, "format:")) {
            val line = String(state.previewBuf, trimStart, trimEnd - trimStart, Charsets.UTF_8)
            state.columnMap = AssEventColumnMap.parse(line.substringAfter(':'))
        }
    }

    private fun indexDialogueLine(
        state: ScanState,
        trimStart: Int,
        trimEnd: Int,
        lineStart: Long,
        lineLen: Long,
    ) {
        if (lineLen > MAX_SINGLE_ASS_EVENT_BYTES.toLong()) {
            state.hasSkippedOversizedEvents = true
            return
        }
        val map = state.columnMap
        if (map.startIndex < 0 || map.endIndex < 0 || map.columnCount <= 0) return
        var pos = trimStart + "dialogue:".length
        while (pos < trimEnd && (state.previewBuf[pos] == ASCII_SPACE || state.previewBuf[pos] == ASCII_TAB)) {
            pos++
        }
        val parsed = extractDialogueTiming(state.previewBuf, pos, trimEnd, map)
        if (parsed != null) {
            state.appendEvent(parsed.first, parsed.second, lineStart, lineLen)
        }
    }

    private fun extractDialogueTiming(
        buf: ByteArray,
        bodyStart: Int,
        bodyEnd: Int,
        map: AssEventColumnMap,
    ): Pair<Int, Int>? {
        val lastCol = map.columnCount - 1
        var col = 0
        var fieldStart = bodyStart
        var startMs = -1
        var endMs = -1
        var pos = bodyStart
        while (pos <= bodyEnd && col <= lastCol) {
            val isEnd = pos == bodyEnd
            val isDelimiter = isEnd || (col < lastCol && buf[pos] == ASCII_COMMA)
            if (isDelimiter) {
                if (col == map.startIndex) startMs = parseAssTimeMs(buf, fieldStart, pos)
                if (col == map.endIndex) endMs = parseAssTimeMs(buf, fieldStart, pos)
                col = if (isEnd && col < lastCol) lastCol + 2 else col + 1
                fieldStart = pos + 1
            }
            pos++
        }
        return if (col == lastCol + 1 && startMs >= 0 && endMs > startMs) startMs to endMs else null
    }

    private fun startsWithAsciiIgnoreCase(
        buf: ByteArray,
        start: Int,
        end: Int,
        prefix: String,
    ): Boolean {
        if (end - start < prefix.length) return false
        for (i in prefix.indices) {
            val b = buf[start + i].toInt() and BYTE_MASK
            val lower = if (b in 'A'.code..'Z'.code) b + ('a'.code - 'A'.code) else b
            if (lower != prefix[i].code) return false
        }
        return true
    }

    /**
     * 零分配解析 ASS 时间戳（`H:MM:SS.cc` / `H:MM:SS.ccc` / `H:MM:SS:cc`）为毫秒整数。
     *
     * @param buf 源 UTF-8 字节数组。
     * @param start 切片起点（含）。
     * @param end 切片终点（不含）。
     * @return 解析得到的非负毫秒数；格式无效时返回 `-1`。
     */
    internal fun parseAssTimeMs(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        var s = start
        var e = end
        while (s < e && (buf[s] == ASCII_SPACE || buf[s] == ASCII_TAB)) s++
        while (e > s && (buf[e - 1] == ASCII_SPACE || buf[e - 1] == ASCII_TAB)) e--
        val c1 = if (s < e) indexOfByte(buf, s, e, ASCII_COLON) else -1
        val c2 = if (c1 > s) indexOfByte(buf, c1 + 1, e, ASCII_COLON) else -1
        val sep = if (c2 > c1 + 1) findFractionSeparator(buf, c2 + 1, e) else -1
        if (sep <= c2 + 1 || sep + 1 >= e) return -1

        val hours = parseUnsignedSegment(buf, s, c1)
        val minutes = parseUnsignedSegment(buf, c1 + 1, c2)
        val seconds = parseUnsignedSegment(buf, c2 + 1, sep)
        val millis = parseFractionMillis(buf, sep + 1, e)
        if (hours < 0L || minutes < 0L || seconds < 0L || millis < 0L) return -1
        val totalMs = (hours * SECONDS_PER_HOUR + minutes * SECONDS_PER_MINUTE + seconds) * MILLIS_PER_SECOND + millis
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

    private fun findFractionSeparator(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Int {
        for (p in start..<end) {
            val b = buf[p]
            if (b == ASCII_DOT || b == ASCII_COMMA || b == ASCII_COLON) return p
        }
        return -1
    }

    private fun parseUnsignedSegment(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Long {
        if (start >= end) return -1L
        var value = 0L
        for (p in start..<end) {
            val d = buf[p] - ASCII_ZERO
            if (d !in 0..MAX_DECIMAL_DIGIT) return -1L
            value = value * DECIMAL_BASE_LONG + d.toLong()
        }
        return value
    }

    private fun parseFractionMillis(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Long {
        val len = end - start
        if (len <= 0) return -1L
        val take = minOf(len, MAX_FRACTION_DIGITS)
        var raw = 0L
        for (i in 0..<take) {
            val d = buf[start + i] - ASCII_ZERO
            if (d !in 0..MAX_DECIMAL_DIGIT) return -1L
            raw = raw * DECIMAL_BASE_LONG + d.toLong()
        }
        for (i in take..<len) {
            val d = buf[start + i] - ASCII_ZERO
            if (d !in 0..MAX_DECIMAL_DIGIT) return -1L
        }
        return when (take) {
            1 -> raw * DECISECOND_TO_MILLIS
            2 -> raw * CENTISECOND_TO_MILLIS
            else -> raw
        }
    }

    /**
     * 保存单遍流式扫描 ASS/SSA 文件过程中的全部可变状态与原始类型事件数组。
     *
     * @property peakBudgetBytes 允许的单轨道建索引峰值内存上限（字节）。
     */
    private class ScanState(
        private val peakBudgetBytes: Long,
    ) {
        val previewBuf = ByteArray(MAX_LINE_PREVIEW_BYTES)
        var previewLength = 0
        var lineStartOffset = 0L
        var lineTotalLength = 0L
        var pendingCr = false
        var section = ""
        var isV4Legacy = false
        var playResX = DEFAULT_PLAY_RES_X
        var playResY = DEFAULT_PLAY_RES_Y
        var hasScaledBorderAndShadow = false
        var detectedLegacyFfmpeg = false
        var hasSkippedOversizedEvents = false
        val scriptInfoLines = StringBuilder()
        val styleSections = StringBuilder()
        var styleColumns = emptyList<String>()
        val styles = linkedMapOf("default" to AssStyle())
        var columnMap = AssEventColumnMap.DEFAULT_ASS
        val embeddedFonts = mutableListOf<AssEmbeddedFontRange>()
        var openFontName: String? = null
        var openFontDataStart: Long = 0L

        private var startMsArray = IntArray(INITIAL_EVENT_CAPACITY)
        private var endMsArray = IntArray(INITIAL_EVENT_CAPACITY)
        private var packedRanges = LongArray(INITIAL_EVENT_CAPACITY)
        private val oversizedLengths = mutableMapOf<Int, Int>()
        private var totalEventBytes = 0L
        private var count = 0

        fun closeOpenFont(endOffset: Long) {
            val name = openFontName ?: return
            if (endOffset > openFontDataStart) {
                embeddedFonts += AssEmbeddedFontRange(name, openFontDataStart, endOffset)
            }
            openFontName = null
            openFontDataStart = 0L
        }

        fun appendEvent(
            startMs: Int,
            endMs: Int,
            byteOffset: Long,
            byteLength: Long,
        ) {
            if (byteLength <= 0L || byteLength > MAX_SINGLE_ASS_EVENT_BYTES.toLong()) {
                if (byteLength > MAX_SINGLE_ASS_EVENT_BYTES.toLong()) hasSkippedOversizedEvents = true
                return
            }
            if (count == startMsArray.size) {
                val extraBytes = estimateExtraHeapBytes()
                val nextCap =
                    try {
                        SubtitleIndexMemoryBudget.resolveSafeNextCapacity(
                            currentCap = startMsArray.size,
                            count = count,
                            budgetBytes = peakBudgetBytes,
                            extraBytes = extraBytes,
                            growthSwitchThreshold = GROWTH_SWITCH_THRESHOLD,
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
            totalEventBytes += byteLength
            val lenInt = byteLength.toInt()
            val packedLen =
                if (lenInt < OVERSIZED_LENGTH_SENTINEL) {
                    lenInt
                } else {
                    oversizedLengths[id] = lenInt
                    OVERSIZED_LENGTH_SENTINEL
                }
            packedRanges[id] = (byteOffset shl LENGTH_BITS) or (packedLen.toLong() and LENGTH_MASK)
        }

        private fun estimateExtraHeapBytes(): Long =
            (scriptInfoLines.length.toLong() + styleSections.length.toLong()) * CHAR_BYTES +
                oversizedLengths.size.toLong() * OVERSIZED_ENTRY_ESTIMATED_BYTES

        private fun releaseScanBuffers() {
            startMsArray = IntArray(0)
            endMsArray = IntArray(0)
            packedRanges = LongArray(0)
            oversizedLengths.clear()
        }

        fun buildTrack(
            file: File,
            fileSizeBytes: Long,
        ): IndexedAssTrack {
            val extraBytes = estimateExtraHeapBytes()
            try {
                SubtitleIndexMemoryBudget.ensureCompactCopyWithinBudget(
                    currentCap = startMsArray.size,
                    count = count,
                    budgetBytes = peakBudgetBytes,
                    extraBytes = extraBytes,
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
            val lengths =
                IntArray(count) { id ->
                    val raw = (finalRanges[id] and LENGTH_MASK).toInt()
                    if (raw == OVERSIZED_LENGTH_SENTINEL) oversizedLengths.getValue(id) else raw
                }
            val headerBuilder = StringBuilder()
            headerBuilder.append("[Script Info]\n")
            headerBuilder.append(scriptInfoLines)
            if ((columnMap.isCustomFormat || detectedLegacyFfmpeg) && !hasScaledBorderAndShadow) {
                headerBuilder.append("ScaledBorderAndShadow: yes\n")
            }
            if (styleSections.isNotEmpty()) {
                headerBuilder.append('\n')
                headerBuilder.append(styleSections)
            }
            headerBuilder.append("\n[Events]\n")
            headerBuilder.append("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            val index =
                TimelineBucketIndex(
                    startMsArray = finalStarts,
                    endMsArray = finalEnds,
                    eventCount = count,
                    byteLengths = lengths,
                    peakBudgetBytes = peakBudgetBytes,
                    baseTableBytes = ASS_BASE_TABLE_BYTES_PER_EVENT * count.toLong() + extraBytes,
                )
            return IndexedAssTrack(
                file = file,
                fileSizeBytes = fileSizeBytes,
                headerMeta =
                    AssIndexedHeaderMeta(
                        codecPrivateUtf8 = headerBuilder.toString().toByteArray(Charsets.UTF_8),
                        playResX = playResX,
                        playResY = playResY,
                        styles = styles,
                        columnMap = columnMap,
                        embeddedFonts = embeddedFonts.toList(),
                    ),
                eventTable =
                    AssIndexedEventTable(
                        startMsArray = finalStarts,
                        endMsArray = finalEnds,
                        packedRanges = finalRanges,
                        oversizedLengths = oversizedLengths.toMap(),
                        totalEventBytes = totalEventBytes,
                        hasSkippedOversizedEvents = hasSkippedOversizedEvents,
                        timelineIndex = index,
                    ),
            )
        }
    }
}
