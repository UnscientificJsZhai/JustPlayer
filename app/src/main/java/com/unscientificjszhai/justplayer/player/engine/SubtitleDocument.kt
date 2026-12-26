package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Path
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.StringReader
import java.util.Locale

private const val DEFAULT_PLAY_RES_X = 384f
private const val DEFAULT_PLAY_RES_Y = 288f
private const val DEFAULT_FONT_SIZE = 20f
private const val DEFAULT_ALIGNMENT = 2
private const val DEFAULT_OUTLINE = 1.5f
private const val DEFAULT_SHADOW = 1f
private const val DEFAULT_MARGIN = 10f
private const val DEFAULT_SHADOW_ALPHA = 128
private const val MAX_ASS_ALIGNMENT = 9
private const val ASS_CUBIC_COORDS = 6
private const val ASS_TAG_MOVE_PREFIX_LEN = 5
private const val ASS_TAG_POS_PREFIX_LEN = 4
private const val ASS_TAG_ALPHA_PREFIX_LEN = 5
private const val ASS_TAG_SCALE_PREFIX_LEN = 4
private const val ASS_TAG_BORD_PREFIX_LEN = 4
private const val ASS_TAG_FRZ_PREFIX_LEN = 3
private const val ASS_HEX_WITH_ALPHA_LEN = 8
private const val ASS_MOVE_START_MS_INDEX = 4
private const val ASS_MOVE_END_MS_INDEX = 5
private const val ASS_MOVE_Y2_INDEX = 3
private const val ASS_DRAW_Y2_OFFSET = 3
private const val ASS_DRAW_X3_OFFSET = 4
private const val ASS_DRAW_Y3_OFFSET = 5
private val LEGACY_V4_ALIGNMENT_MAP =
    mapOf(
        1 to 1,
        2 to 2,
        3 to 3,
        5 to 7,
        6 to 8,
        7 to 9,
        9 to 4,
        10 to 5,
        11 to 6,
    )
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val MILLIS_PER_SECOND = 1_000L
private const val MICROS_PER_MILLISECOND = 1_000L
private const val MILLIS_PER_CENTISECOND = 10L
private const val FULL_OPAQUE = 255
private const val BYTE_MASK = 0xFF
private const val HEX_RADIX = 16
private const val COLOR_MASK_RGB = 0x00FFFFFF
private const val ALPHA_SHIFT = 24
private const val RED_SHIFT = 16
private const val BLUE_SHIFT = 16
private const val GREEN_SHIFT = 8
private const val COLOR_WHITE = -0x1
private const val COLOR_BLACK = -0x1000000
private const val DEFAULT_PERCENT = 100f
private const val SOFT_MAX_STREAM_ASS_PACKETS = 8_192
private const val HARD_MAX_STREAM_ASS_PACKETS = 65_536
private const val HARD_MAX_STREAM_ASS_CHARS = 16L * 1024L * 1024L
private const val MAX_SINGLE_STREAM_PACKET_CHARS = 512 * 1024
private const val EXPIRED_STREAM_KEEP_MARGIN_MS = 15_000L
private const val TIGHT_EXPIRED_KEEP_MARGIN_MS = 1_000L
private const val FUTURE_PROTECT_WINDOW_MS = 5_000L
private const val LONG_SPAN_STREAM_DURATION_MS = 20_000L
private const val ASS_PEEK_BYTES = 4_096
private const val MATROSKA_ASS_FIELD_COUNT = 9
private const val ASS_EFFECT_COLUMN_INDEX = 7
private const val ASS_TEXT_COLUMN_INDEX = 8
private val ASS_ANIMATION_TAG_REGEX = Regex("""\\(?:move|fad|fade|t)\(|\\[kK][fo]?\d""")

private fun packArgb(
    alpha: Int,
    red: Int,
    green: Int,
    blue: Int,
): Int =
    ((alpha and BYTE_MASK) shl ALPHA_SHIFT) or
        ((red and BYTE_MASK) shl RED_SHIFT) or
        ((green and BYTE_MASK) shl GREEN_SHIFT) or
        (blue and BYTE_MASK)

private fun unpackAlpha(argb: Int): Int = (argb ushr ALPHA_SHIFT) and BYTE_MASK

/** 描述单条已解析的字幕事件样式来源类型。 */
internal enum class SubtitleFormatKind {
    /** 普通文本字幕（SRT / WebVTT / TX3G），渲染时应用全局用户字幕样式设置。 */
    PLAIN_TEXT,

    /** 高级脚本字幕（ASS v4.00+ / SSA v4.00），渲染时保留原脚本排版、颜色与矢量绘图。 */
    ASS_SSA,
}

/**
 * 描述 ASS/SSA 脚本中一条命名样式的基础渲染属性。
 *
 * @property name 样式名称。
 * @property fontSize 基准字号，单位为脚本坐标像素。
 * @property primaryColor 主填充颜色（Android ARGB）。
 * @property outlineColor 描边颜色（Android ARGB）。
 * @property backColor 阴影或背景颜色（Android ARGB）。
 * @property bold 是否加粗。
 * @property italic 是否斜体。
 * @property underline 是否下划线。
 * @property strikeOut 是否删除线。
 * @property scaleX 水平缩放百分比，默认 100。
 * @property scaleY 垂直缩放百分比，默认 100。
 * @property angle Z 轴旋转角度，单位为度。
 * @property borderStyle 边框样式：1 为描边+阴影，3 为不透明背景框。
 * @property outline 描边宽度，单位为脚本像素。
 * @property shadow 阴影偏移，单位为脚本像素。
 * @property alignment 数字键盘风格对齐码（1..9）。
 * @property marginL 左边距。
 * @property marginR 右边距。
 * @property marginV 垂直边距。
 */
internal data class AssStyle(
    val name: String = "Default",
    val fontSize: Float = DEFAULT_FONT_SIZE,
    val primaryColor: Int = COLOR_WHITE,
    val outlineColor: Int = COLOR_BLACK,
    val backColor: Int = packArgb(DEFAULT_SHADOW_ALPHA, 0, 0, 0),
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strikeOut: Boolean = false,
    val scaleX: Float = DEFAULT_PERCENT,
    val scaleY: Float = DEFAULT_PERCENT,
    val angle: Float = 0f,
    val borderStyle: Int = 1,
    val outline: Float = DEFAULT_OUTLINE,
    val shadow: Float = DEFAULT_SHADOW,
    val alignment: Int = DEFAULT_ALIGNMENT,
    val marginL: Float = DEFAULT_MARGIN,
    val marginR: Float = DEFAULT_MARGIN,
    val marginV: Float = DEFAULT_MARGIN,
)

/**
 * 描述 ASS/SSA 单条对白中的局部样式与文本/矢量片段。
 *
 * @property text 文本内容，当 [drawingScale] 大于 0 时为 ASS 矢量绘图命令串。
 * @property drawingScale 矢量绘图缩放等级（`\p1` 为 1）；0 表示普通文本。
 * @property primaryColor 主填充颜色（Android ARGB）。
 * @property outlineColor 描边颜色（Android ARGB）。
 * @property backColor 阴影或背景颜色（Android ARGB）。
 * @property fontSize 字号（脚本坐标系）。
 * @property bold 是否加粗。
 * @property italic 是否斜体。
 * @property underline 是否下划线。
 * @property strikeOut 是否删除线。
 * @property outline 描边宽度。
 * @property shadow 阴影偏移。
 * @property scaleX 水平缩放百分比。
 * @property scaleY 垂直缩放百分比。
 * @property angle 旋转角度。
 */
internal data class SubtitleSpan(
    val text: String,
    val drawingScale: Int = 0,
    val primaryColor: Int = COLOR_WHITE,
    val outlineColor: Int = COLOR_BLACK,
    val backColor: Int = packArgb(DEFAULT_SHADOW_ALPHA, 0, 0, 0),
    val fontSize: Float = DEFAULT_FONT_SIZE,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strikeOut: Boolean = false,
    val outline: Float = DEFAULT_OUTLINE,
    val shadow: Float = DEFAULT_SHADOW,
    val scaleX: Float = DEFAULT_PERCENT,
    val scaleY: Float = DEFAULT_PERCENT,
    val angle: Float = 0f,
)

/**
 * 描述一条在指定时间区间生效的字幕事件。
 *
 * @property startUs 生效起点，单位为微秒（含）。
 * @property endUs 生效终点，单位为微秒（不含）。
 * @property layer 渲染层级，数值越大越靠上层。
 * @property readOrder 原始读取顺序，用于同层稳定排序。
 * @property format 字幕格式类型（普通文本或 ASS/SSA）。
 * @property alignment 数字键盘风格对齐码（1..9）。
 * @property posX 显式指定的 X 定位坐标（脚本坐标系），未指定时为空。
 * @property posY 显式指定的 Y 定位坐标（脚本坐标系），未指定时为空。
 * @property moveToX `\move` 动画终点 X 坐标，未指定时为空。
 * @property moveToY `\move` 动画终点 Y 坐标，未指定时为空。
 * @property moveStartMs `\move` 相对事件起点的动画开始毫秒数，可为空。
 * @property moveEndMs `\move` 相对事件起点的动画结束毫秒数，可为空。
 * @property marginL 左边距（脚本坐标系）。
 * @property marginR 右边距（脚本坐标系）。
 * @property marginV 垂直边距（脚本坐标系）。
 * @property borderStyle 边框模式（1=描边阴影，3=背景框）。
 * @property spans 该事件拆解后的文本或矢量绘图片段列表。
 */
internal data class SubtitleCueEvent(
    val startUs: Long,
    val endUs: Long,
    val layer: Int = 0,
    val readOrder: Int = 0,
    val format: SubtitleFormatKind = SubtitleFormatKind.PLAIN_TEXT,
    val alignment: Int = DEFAULT_ALIGNMENT,
    val posX: Float? = null,
    val posY: Float? = null,
    val moveToX: Float? = null,
    val moveToY: Float? = null,
    val moveStartMs: Long? = null,
    val moveEndMs: Long? = null,
    val marginL: Float = DEFAULT_MARGIN,
    val marginR: Float = DEFAULT_MARGIN,
    val marginV: Float = DEFAULT_MARGIN,
    val borderStyle: Int = 1,
    val spans: List<SubtitleSpan> = emptyList(),
)

/**
 * 描述流式内嵌 ASS/SSA 轨道中收到的一条原始对白数据包。
 *
 * @property id 轨道内单调递增的数据包序号。
 * @property startMs 生效起点，单位毫秒（含）。
 * @property durationMs 持续时长，单位毫秒。
 * @property payload 传给 `libass` 的原始载荷（9 字段 Matroska 块或完整 `Dialogue:` 行）。
 * @property isMatroskaChunk 为真时使用 `ass_process_chunk`，否则使用 `ass_process_data`。
 * @property hasAnimation 是否包含 `\fad`、`\move`、`\t`、卡拉 OK 或滚动特效。
 */
internal data class AssStreamPacket(
    val id: Long,
    val startMs: Long,
    val durationMs: Long,
    val payload: String,
    val isMatroskaChunk: Boolean,
    val hasAnimation: Boolean,
)

/**
 * 描述 [EmbeddedAssStreamBuffer.snapshotSince] 返回的增量数据包快照与过期修剪水位线。
 *
 * @property flushGeneration 当前流式清空代数，变化表示发生 Seek 重置。
 * @property prunedBeforeMs 缓冲区已淘汰过期事件的截止时刻（毫秒），供原生 `ass_prune_events` 同步修剪。
 * @property newPackets 序号严格大于调用方已同步序号的新数据包列表。
 */
internal data class AssStreamDelta(
    val flushGeneration: Long,
    val prunedBeforeMs: Long,
    val newPackets: List<AssStreamPacket>,
)

/**
 * 线程安全地保存流式内嵌 ASS/SSA 轨道的 `CodecPrivate` 头部与原始对白数据包。
 *
 * 使用 `ArrayDeque` 与 `HashSet` 实现 O(1) 去重，容量超限时优先淘汰已过期事件并保留尚未过期的长跨度特效，
 * 淘汰与清空时同步维护去重表防止内存无限增长；增量同步按单调递增的 [AssStreamPacket.id] 切片，杜绝长流断流。
 *
 * @property codecPrivate 容器提供的原始 ASS/SSA 头部文本（`[Script Info]` 与样式表）。
 * @param softMaxPackets 软上限条数，超过时触发常规 15 秒历史过期淘汰。
 * @param hardMaxPackets 绝对硬上限条数，出锁前严格保证缓冲条数不超过该值。
 * @param hardMaxPayloadChars 绝对硬上限载荷总字符数，出锁前严格保证总字符数不超过该值。
 * @param maxSinglePacketChars 单条流式数据包允许的最大字符数，超出视为畸形包直接丢弃。
 */
internal class EmbeddedAssStreamBuffer(
    val codecPrivate: String,
    private val softMaxPackets: Int = SOFT_MAX_STREAM_ASS_PACKETS,
    private val hardMaxPackets: Int = HARD_MAX_STREAM_ASS_PACKETS,
    private val hardMaxPayloadChars: Long = HARD_MAX_STREAM_ASS_CHARS,
    private val maxSinglePacketChars: Int = MAX_SINGLE_STREAM_PACKET_CHARS,
) {
    /**
     * 用于 O(1) 去重的流式数据包内容键。
     *
     * @property startMs 开始时间，单位毫秒。
     * @property durationMs 持续时间，单位毫秒。
     * @property payload 原始载荷文本。
     */
    private data class PacketKey(
        val startMs: Long,
        val durationMs: Long,
        val payload: String,
    )

    private val lock = Any()
    private val packets = ArrayDeque<AssStreamPacket>()
    private val seenKeys = HashSet<PacketKey>()
    private var nextPacketId: Long = 1L
    private var prunedBeforeMs: Long = 0L
    private var totalPayloadChars: Long = 0L

    @Volatile
    private var currentSampleTimeMs: Long = 0L

    @Volatile
    var flushGeneration: Long = 0L
        private set

    /**
     * 更新当前扣除用户字幕延迟后的实际媒体采样时刻，并据此按需触发真实过期历史包的淘汰。
     *
     * @param sampleTimeMs 当前实际采样时刻，单位毫秒。
     */
    fun advanceSampleTime(sampleTimeMs: Long) {
        val clamped = sampleTimeMs.coerceAtLeast(0L)
        synchronized(lock) {
            currentSampleTimeMs = clamped
            if (packets.size > softMaxPackets || packets.size > hardMaxPackets || totalPayloadChars > hardMaxPayloadChars) {
                evictOverflowLocked()
            }
        }
    }

    /**
     * 追加一条从解复用器收到的流式 ASS/SSA 对白行并执行 O(1) 去重。
     *
     * 单条载荷字符数超过 [maxSinglePacketChars]（且钳制不超过 [hardMaxPayloadChars]）时直接忽略，
     * 防止巨型畸形脏包挤空正常缓冲。
     *
     * @param rawLine 原始样本行（可为 Media3 合成的 `Dialogue: 0:00:00:00,<dur>,<9字段>` 或标准 `Dialogue:` 行）。
     * @param startUs 样本时间戳起点，单位微秒。
     * @param fallbackDurationUs 无法解析时长时的回退持续时间，单位微秒。
     */
    fun appendPacket(
        rawLine: String,
        startUs: Long,
        fallbackDurationUs: Long,
    ) {
        val clean = rawLine.replace("\u0000", "").trim()
        if (clean.isEmpty() || clean.startsWith("Comment:", ignoreCase = true)) return
        val packet = parseStreamPacket(clean, startUs, fallbackDurationUs)
        val effectiveSingleMax = minOf(maxSinglePacketChars.toLong(), hardMaxPayloadChars)
        if (packet.payload.length.toLong() > effectiveSingleMax) return
        val key = PacketKey(packet.startMs, packet.durationMs, packet.payload)
        synchronized(lock) {
            if (!seenKeys.add(key)) return
            packets.addLast(packet.copy(id = nextPacketId++))
            totalPayloadChars += packet.payload.length.toLong()
            if (packets.size > softMaxPackets || packets.size > hardMaxPackets || totalPayloadChars > hardMaxPayloadChars) {
                evictOverflowLocked()
            }
        }
    }

    /**
     * 返回当前缓冲区已存储的数据包条数与累计载荷字符数（供单测核验硬上限不变量）。
     *
     * @return `(packetCount, totalPayloadChars)` 二元组。
     */
    internal fun statsForTesting(): Pair<Int, Long> =
        synchronized(lock) {
            packets.size to totalPayloadChars
        }

    /** 清空已缓冲的流式数据包与去重集合，重置采样时刻与修剪水位线，并递增清空代数（用于 Seek 重置）。 */
    fun flush() {
        synchronized(lock) {
            packets.clear()
            seenKeys.clear()
            currentSampleTimeMs = 0L
            prunedBeforeMs = 0L
            totalPayloadChars = 0L
            flushGeneration++
        }
    }

    /**
     * 查询指定时刻可能生效的流式数据包列表。
     *
     * @param timeMs 扣除延迟后的采样时刻，单位毫秒。
     * @return 在 [timeMs] 处于生效区间内的数据包列表。
     */
    fun activePacketsAt(timeMs: Long): List<AssStreamPacket> =
        synchronized(lock) {
            packets.filter { timeMs in it.startMs until (it.startMs + it.durationMs) }
        }

    /**
     * 返回当前清空代数与已收到数据包列表的只读快照。
     *
     * @return `(flushGeneration, packets)` 二元组。
     */
    fun snapshot(): Pair<Long, List<AssStreamPacket>> =
        synchronized(lock) {
            flushGeneration to packets.toList()
        }

    /**
     * 基于单调递增的数据包序号执行 O(log N) 二分切片，仅返回 `id > lastSyncedId` 的新增数据包与修剪水位线。
     *
     * @param lastSyncedId 上一次已同步至原生 `libass` 的最大数据包 ID。
     * @return 含清空代数、过期修剪时刻与增量数据包列表的快照。
     */
    fun snapshotSince(lastSyncedId: Long): AssStreamDelta =
        synchronized(lock) {
            if (packets.isEmpty() || packets.last().id <= lastSyncedId) {
                return@synchronized AssStreamDelta(flushGeneration, prunedBeforeMs, emptyList())
            }
            val startIdx = findFirstIndexAfter(lastSyncedId)
            val result = ArrayList<AssStreamPacket>(packets.size - startIdx)
            for (i in startIdx until packets.size) {
                result += packets[i]
            }
            AssStreamDelta(flushGeneration, prunedBeforeMs, result)
        }

    private fun findFirstIndexAfter(lastSyncedId: Long): Int {
        var lo = 0
        var hi = packets.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (packets[mid].id <= lastSyncedId) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        return lo
    }

    private fun exceedsHardCapLocked(): Boolean = packets.size > hardMaxPackets || totalPayloadChars > hardMaxPayloadChars

    private fun evictOverflowLocked() {
        // Step 1: 严格以实际采样时刻（减 15 秒安全回看余量）淘汰真实已过期历史包。
        val normalCutoff = (currentSampleTimeMs - EXPIRED_STREAM_KEEP_MARGIN_MS).coerceAtLeast(0L)
        evictExpiredBeforeLocked(normalCutoff)
        if (!exceedsHardCapLocked()) return

        // Step 2: 触发硬上限时先将历史回看余量压缩至 1 秒（prunedBeforeMs 仍严格早于当前采样时刻）。
        val tightCutoff = (currentSampleTimeMs - TIGHT_EXPIRED_KEEP_MARGIN_MS).coerceAtLeast(0L)
        evictExpiredBeforeLocked(tightCutoff)
        if (!exceedsHardCapLocked()) return

        // Step 3: 优先从队尾移除超过当前采样时刻 + 5 秒的远未来非长跨度短包（绝不推进 prunedBeforeMs）。
        val protectUntilMs = currentSampleTimeMs + FUTURE_PROTECT_WINDOW_MS
        evictTailMatchingLocked { packet ->
            packet.startMs > protectUntilMs && packet.durationMs < LONG_SPAN_STREAM_DURATION_MS
        }
        if (!exceedsHardCapLocked()) return

        // Step 4: 仍超硬上限时从队尾移除任意 startMs > currentSampleTimeMs 的未来包（含长跨度与近场，不推进 prunedBeforeMs）。
        evictTailMatchingLocked { packet -> packet.startMs > currentSampleTimeMs }
        if (!exceedsHardCapLocked()) return

        // Step 5a: 优先移除已于 [currentSampleTimeMs - 1s, currentSampleTimeMs] 结束的包（不推进 prunedBeforeMs）。
        evictTailMatchingLocked { packet -> packet.startMs + packet.durationMs <= currentSampleTimeMs }

        // Step 5b: 同屏活跃包极端溢出时直接从队尾弹出直至严格 <= hardMaxPackets 且 <= hardMaxPayloadChars。
        while (packets.isNotEmpty() && exceedsHardCapLocked()) {
            val dropped = packets.removeLast()
            seenKeys.remove(PacketKey(dropped.startMs, dropped.durationMs, dropped.payload))
            totalPayloadChars = (totalPayloadChars - dropped.payload.length.toLong()).coerceAtLeast(0L)
        }
    }

    private fun evictExpiredBeforeLocked(cutoffMs: Long) {
        if (cutoffMs <= 0L) return
        var evictedAny = false
        val kept = ArrayList<AssStreamPacket>(packets.size)
        for (packet in packets) {
            if (packet.startMs + packet.durationMs < cutoffMs) {
                seenKeys.remove(PacketKey(packet.startMs, packet.durationMs, packet.payload))
                totalPayloadChars = (totalPayloadChars - packet.payload.length.toLong()).coerceAtLeast(0L)
                evictedAny = true
            } else {
                kept += packet
            }
        }
        if (evictedAny) {
            packets.clear()
            packets.addAll(kept)
            if (cutoffMs > prunedBeforeMs) {
                prunedBeforeMs = cutoffMs
            }
        }
    }

    private fun evictTailMatchingLocked(predicate: (AssStreamPacket) -> Boolean) {
        val dropFlags = BooleanArray(packets.size)
        var remainingCount = packets.size
        var remainingChars = totalPayloadChars
        for (i in packets.size - 1 downTo 0) {
            if (remainingCount <= hardMaxPackets && remainingChars <= hardMaxPayloadChars) break
            val packet = packets[i]
            if (predicate(packet)) {
                dropFlags[i] = true
                remainingCount--
                remainingChars = (remainingChars - packet.payload.length.toLong()).coerceAtLeast(0L)
            }
        }
        if (remainingCount == packets.size) return
        val kept = ArrayList<AssStreamPacket>(remainingCount)
        for (i in packets.indices) {
            val packet = packets[i]
            if (dropFlags[i]) {
                seenKeys.remove(PacketKey(packet.startMs, packet.durationMs, packet.payload))
            } else {
                kept += packet
            }
        }
        packets.clear()
        packets.addAll(kept)
        totalPayloadChars = remainingChars
    }

    private fun parseStreamPacket(
        cleanLine: String,
        startUs: Long,
        fallbackDurationUs: Long,
    ): AssStreamPacket {
        val fallbackMs = (fallbackDurationUs / MICROS_PER_MILLISECOND).coerceAtLeast(1L)
        if (!cleanLine.startsWith("Dialogue:", ignoreCase = true)) {
            val startMs = (startUs / MICROS_PER_MILLISECOND).coerceAtLeast(0L)
            return AssStreamPacket(
                id = 0L,
                startMs = startMs,
                durationMs = fallbackMs,
                payload = cleanLine,
                isMatroskaChunk = true,
                hasAnimation = detectMatroskaChunkAnimation(cleanLine),
            )
        }
        val body = cleanLine.substringAfter(':').trimStart()
        val firstComma = body.indexOf(',')
        val secondComma = if (firstComma >= 0) body.indexOf(',', firstComma + 1) else -1
        if (firstComma in 1..<secondComma) {
            val field0 = body.substring(0, firstComma).trim()
            val field1 = body.substring(firstComma + 1, secondComma).trim()
            val parsedStartUs = SubtitleParser.parseAssTimeUsInternal(field0)
            val parsedEndUs = SubtitleParser.parseAssTimeUsInternal(field1)
            val remainder = body.substring(secondComma + 1)
            val isMatroskaRelative =
                parsedStartUs == 0L &&
                    parsedEndUs != null &&
                    parsedEndUs > 0L &&
                    remainder.count { it == ',' } >= MATROSKA_ASS_FIELD_COUNT - 1
            if (isMatroskaRelative) {
                val startMs = (startUs / MICROS_PER_MILLISECOND).coerceAtLeast(0L)
                val durationMs = (parsedEndUs / MICROS_PER_MILLISECOND).coerceAtLeast(1L)
                return AssStreamPacket(
                    id = 0L,
                    startMs = startMs,
                    durationMs = durationMs,
                    payload = remainder,
                    isMatroskaChunk = true,
                    hasAnimation = detectMatroskaChunkAnimation(remainder),
                )
            }
        }
        // 标准完整 Dialogue 行（如 Layer,Start,End,Style,...）
        val fields = body.split(',', limit = 10)
        val parsedStartUs = fields.getOrNull(1)?.trim()?.let(SubtitleParser::parseAssTimeUsInternal)
        val parsedEndUs = fields.getOrNull(2)?.trim()?.let(SubtitleParser::parseAssTimeUsInternal)
        val startMs = ((parsedStartUs ?: startUs) / MICROS_PER_MILLISECOND).coerceAtLeast(0L)
        val durationMs =
            if (parsedStartUs != null && parsedEndUs != null && parsedEndUs > parsedStartUs) {
                ((parsedEndUs - parsedStartUs) / MICROS_PER_MILLISECOND).coerceAtLeast(1L)
            } else {
                fallbackMs
            }
        val effect = fields.getOrNull(8)?.trim().orEmpty()
        val text = fields.getOrNull(9).orEmpty()
        return AssStreamPacket(
            id = 0L,
            startMs = startMs,
            durationMs = durationMs,
            payload = cleanLine,
            isMatroskaChunk = false,
            hasAnimation = effect.isNotEmpty() || ASS_ANIMATION_TAG_REGEX.containsMatchIn(text),
        )
    }

    private fun detectMatroskaChunkAnimation(chunk: String): Boolean {
        val fields = chunk.split(',', limit = MATROSKA_ASS_FIELD_COUNT)
        val effect = fields.getOrNull(ASS_EFFECT_COLUMN_INDEX)?.trim().orEmpty()
        val text = fields.getOrNull(ASS_TEXT_COLUMN_INDEX).orEmpty()
        return effect.isNotEmpty() || ASS_ANIMATION_TAG_REGEX.containsMatchIn(text)
    }
}

/**
 * 保存一份完整、磁盘索引化或流式字幕轨道的脚本头信息、样式表、原文与事件列表。
 *
 * @property format 字幕格式类型。
 * @property playResX 脚本水平分辨率。
 * @property playResY 脚本垂直分辨率。
 * @property styles 已解析的 ASS/SSA 样式映射（按小写名称索引）。
 * @property eventFormatColumns `[Events]` 中 `Format:` 声明的列名序列（小写）。
 * @property cues 已解析的字幕事件列表（SRT/WebVTT 或内存回退路径使用）。
 * @property rawAssScript 完整 ASS/SSA 脚本文本（内嵌重建或测试脚本），供原生 `libass` 直接加载。
 * @property assStreamBuffer 流式内嵌 ASS/SSA 轨道数据包缓冲，供原生 `libass` 增量渲染。
 * @property indexedAssTrack 磁盘支持的零装箱窗口化 ASS/SSA 索引轨道，用于大体积外挂 ASS 字幕。
 * @property indexedTextTrack 磁盘支持的零装箱 SRT / WebVTT 索引轨道，用于任意体积外挂普通文本字幕。
 */
internal data class SubtitleDocument(
    val format: SubtitleFormatKind,
    val playResX: Float = DEFAULT_PLAY_RES_X,
    val playResY: Float = DEFAULT_PLAY_RES_Y,
    val styles: Map<String, AssStyle> = mapOf("default" to AssStyle()),
    val eventFormatColumns: List<String> = emptyList(),
    val cues: List<SubtitleCueEvent> = emptyList(),
    val rawAssScript: String? = null,
    val assStreamBuffer: EmbeddedAssStreamBuffer? = null,
    val indexedAssTrack: IndexedAssTrack? = null,
    val indexedTextTrack: IndexedTextTrack? = null,
) {
    /** 当前字幕文档是否包含任意可渲染的事件（内存 AST、磁盘索引 ASS 或磁盘索引普通文本）。 */
    val hasAnyEvents: Boolean
        get() = cues.isNotEmpty() || (indexedAssTrack?.eventCount ?: 0) > 0 || (indexedTextTrack?.eventCount ?: 0) > 0

    private val cueTimelineIndex: TimelineBucketIndex? by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (cues.isEmpty()) return@lazy null
        val starts = IntArray(cues.size)
        val ends = IntArray(cues.size)
        for (i in cues.indices) {
            val cue = cues[i]
            starts[i] = (cue.startUs / MICROS_PER_MILLISECOND).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            ends[i] = ((cue.endUs + MICROS_PER_MILLISECOND - 1L) / MICROS_PER_MILLISECOND)
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
        }
        TimelineBucketIndex(starts, ends, cues.size, byteLengths = null)
    }

    /**
     * 查询指定时刻全部生效的字幕事件，按层级和原始顺序排序。
     *
     * 基于懒构建的 [TimelineBucketIndex] 执行 O(1) 时间分桶查询，并在微秒粒度做精确边界验证；
     * 若文档持有磁盘索引轨道 [indexedTextTrack] 或 [indexedAssTrack]，则按需从磁盘读取当前时刻生效事件。
     *
     * @param timeUs 媒体时间，单位为微秒。
     * @return 在 [timeUs] 生效的事件列表。
     */
    fun activeCues(timeUs: Long): List<SubtitleCueEvent> {
        if (timeUs < 0L) return emptyList()
        if (cues.isNotEmpty()) {
            val index = cueTimelineIndex ?: return emptyList()
            val timeMs = (timeUs / MICROS_PER_MILLISECOND).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val candidateIds = index.queryAt(timeMs)
            if (candidateIds.isEmpty()) return emptyList()
            val matched = ArrayList<SubtitleCueEvent>(candidateIds.size)
            for (id in candidateIds) {
                val cue = cues[id]
                if (timeUs in cue.startUs..<cue.endUs) {
                    matched += cue
                }
            }
            matched.sortWith(compareBy<SubtitleCueEvent> { it.layer }.thenBy { it.readOrder })
            return matched
        }
        val textTrack = indexedTextTrack
        if (textTrack != null) {
            return textTrack.queryActiveCues(timeUs)
        }
        val indexed = indexedAssTrack
        if (indexed != null) {
            return indexed.parseActiveCuesFallback(timeUs)
        }
        return emptyList()
    }

    /**
     * 严格零磁盘 I/O 查询供实时主线程 `SurfaceView` 渲染使用的普通文本字幕事件。
     *
     * @param timeUs 媒体时间，单位微秒。
     * @return 内存中已就绪的生效事件列表及是否发生预热未命中标记。
     */
    fun activeCuesForRealtimeSurface(timeUs: Long): TextCueMemoryLookup {
        val textTrack = indexedTextTrack
        if (textTrack != null) {
            return textTrack.queryActiveCuesMemoryOnly(timeUs)
        }
        return TextCueMemoryLookup(activeCues(timeUs), cacheMiss = false)
    }
}

/**
 * 解析 SRT、WebVTT、ASS (`v4.00+`) 与 SSA (`v4.00`) 字幕脚本以及 ASS 矢量路径命令。
 */
@Suppress("LargeClass") // 集中解析 SRT、WebVTT、ASS/SSA 脚本及矢量路径命令，避免跨文件分散解析状态。
internal object SubtitleParser {
    private val srtVttTimeRegex =
        Regex("""(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{3})\s+-->\s+(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{3})""")
    private val assTimeRegex = Regex("""^(\d+):(\d{1,2}):(\d{1,2})[.,:](\d{1,3})$""")
    private val htmlTagRegex = Regex("""</?[^>]+>""")
    private val overrideBlockRegex = Regex("""\{([^}]*)\}""")
    private val drawingTokenRegex = Regex("""[a-zA-Z]|-?\d+(?:\.\d+)?""")

    /**
     * 基于落盘的 UTF-8 外挂字幕文件流式构建 [SubtitleDocument]。
     *
     * ASS/SSA 通过 [AssFileIndexer] 构建零装箱磁盘索引 [IndexedAssTrack]，
     * SRT/WebVTT 通过 [TextSubtitleFileIndexer] 构建零装箱磁盘索引 [IndexedTextTrack]，
     * 建表全程受 [maxHeapBytes] 推导的动态堆预算上限防护，超限时抛出 `SubtitleTooLarge`。
     *
     * @param utf8File 已完成 UTF-8 转码的落盘字幕文件。
     * @param extension 文件扩展名提示（不含点号，如 `ass`、`ssa`、`srt`、`vtt`）。
     * @param libassAvailable 当前运行环境原生 `libass` 是否可用。
     * @param maxHeapBytes 进程最大可用堆估算（字节），用于推导建表峰值内存上限，单测可注入受控值。
     * @return 加载完成的字幕文档。
     */
    fun loadExternalDocument(
        utf8File: File,
        extension: String,
        libassAvailable: Boolean = LibassBridge.isAvailable(),
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
    ): SubtitleDocument {
        val ext = extension.lowercase(Locale.ROOT)
        val isAss = ext == "ass" || ext == "ssa" || peekLooksLikeAss(utf8File)
        if (isAss) {
            val indexed = AssFileIndexer.index(utf8File, maxHeapBytes = maxHeapBytes)
            val fallbackCues =
                if (!libassAvailable && indexed.isSmallEnoughForFullLoad()) {
                    parseAssDocument(utf8File.readText(Charsets.UTF_8)).cues
                } else {
                    emptyList()
                }
            return SubtitleDocument(
                format = SubtitleFormatKind.ASS_SSA,
                playResX = indexed.playResX,
                playResY = indexed.playResY,
                styles = indexed.styles,
                cues = fallbackCues,
                indexedAssTrack = indexed,
            )
        }
        val indexedText = TextSubtitleFileIndexer.index(utf8File, maxHeapBytes = maxHeapBytes)
        return SubtitleDocument(format = SubtitleFormatKind.PLAIN_TEXT, indexedTextTrack = indexedText)
    }

    /**
     * 逐行流式解析 SRT 或 WebVTT 字符流，避免整文件切分 `lines()` 造成的大列表分配。
     *
     * @param reader 已打开的字幕文本缓冲读取器。
     * @return 解析得到的普通文本字幕文档。
     */
    fun parseSrtOrVtt(reader: BufferedReader): SubtitleDocument {
        val cues = mutableListOf<SubtitleCueEvent>()
        val bodyBuilder = StringBuilder()
        var order = 0
        var line = reader.readLine()
        while (line != null) {
            val cleanLine = line.replace("\u0000", "").removePrefix("\uFEFF")
            val match = srtVttTimeRegex.find(cleanLine)
            if (match == null) {
                line = reader.readLine()
            } else {
                val startUs =
                    hmsMillisToUs(
                        match.groupValues[1].toLongOrNull() ?: 0L,
                        match.groupValues[2].toLong(),
                        match.groupValues[3].toLong(),
                        match.groupValues[4].toLong(),
                    )
                val endUs =
                    hmsMillisToUs(
                        match.groupValues[5].toLongOrNull() ?: 0L,
                        match.groupValues[6].toLong(),
                        match.groupValues[7].toLong(),
                        match.groupValues[8].toLong(),
                    )
                bodyBuilder.setLength(0)
                line = reader.readLine()
                while (line != null && line.isNotBlank()) {
                    if (bodyBuilder.isNotEmpty()) bodyBuilder.append('\n')
                    bodyBuilder.append(line.replace("\u0000", ""))
                    line = reader.readLine()
                }
                val clean = stripSimpleMarkup(bodyBuilder.toString())
                if (endUs > startUs && clean.isNotBlank()) {
                    cues +=
                        SubtitleCueEvent(
                            startUs = startUs,
                            endUs = endUs,
                            readOrder = order++,
                            format = SubtitleFormatKind.PLAIN_TEXT,
                            spans = listOf(SubtitleSpan(text = clean)),
                        )
                }
            }
        }
        return SubtitleDocument(format = SubtitleFormatKind.PLAIN_TEXT, cues = cues)
    }

    private fun peekLooksLikeAss(file: File): Boolean {
        if (!file.isFile) return false
        val buf = ByteArray(ASS_PEEK_BYTES)
        val read = FileInputStream(file).use { it.read(buf) }
        if (read <= 0) return false
        val head = String(buf, 0, read, Charsets.UTF_8)
        return head.contains("[Events]", ignoreCase = true) ||
            head.contains("[V4+ Styles]", ignoreCase = true) ||
            head.contains("[V4 Styles]", ignoreCase = true)
    }

    /**
     * 解析完整字幕文本（外挂文件或内嵌重建脚本）。
     *
     * @param rawText 字幕全文。
     * @param extension 可选扩展名提示（如 `ass`、`ssa`、`srt`、`vtt`）。
     * @return 解析后的 [SubtitleDocument]。
     */
    fun parse(
        rawText: String,
        extension: String? = null,
    ): SubtitleDocument {
        val text = rawText.replace("\u0000", "").removePrefix("\uFEFF")
        val ext = extension?.lowercase(Locale.ROOT)
        val isAss =
            ext == "ass" || ext == "ssa" ||
                text.contains("[Events]", ignoreCase = true) ||
                text.contains("[V4+ Styles]", ignoreCase = true) ||
                text.contains("[V4 Styles]", ignoreCase = true)
        return if (isAss) {
            parseAssDocument(text).copy(rawAssScript = text)
        } else {
            parseSrtOrVtt(text)
        }
    }

    /**
     * 仅解析 ASS/SSA 脚本头部信息（用于 Matroska / 流式轨道初始化）。
     *
     * @param headerChunks `Format.initializationData` 提供的全部头文本块。
     * @return 不含事件的头部 [SubtitleDocument] 模板。
     */
    fun parseAssHeader(headerChunks: List<String>): SubtitleDocument {
        val cleanedChunks = headerChunks.map { it.replace("\u0000", "").removePrefix("\uFEFF") }
        val merged = cleanedChunks.joinToString("\n")
        val codecPrivate =
            cleanedChunks
                .filter { chunk ->
                    val trimmed = chunk.trim()
                    trimmed.isNotEmpty() &&
                        !(trimmed.startsWith("Format:", ignoreCase = true) && !trimmed.contains('\n'))
                }.joinToString("\n")
                .ifBlank { merged }
        val doc =
            parseAssDocument(merged).copy(
                cues = emptyList(),
                assStreamBuffer = EmbeddedAssStreamBuffer(codecPrivate),
            )
        val streamFormatLine =
            cleanedChunks
                .asSequence()
                .flatMap { it.lineSequence() }
                .map(String::trim)
                .firstOrNull { line ->
                    line.startsWith("Format:", ignoreCase = true) &&
                        line.contains("readorder", ignoreCase = true)
                }
        return if (streamFormatLine != null) {
            doc.copy(eventFormatColumns = splitColumns(streamFormatLine.substringAfter(':')))
        } else {
            doc
        }
    }

    /**
     * 使用已有 ASS/SSA 头模板解析单条流式对白样本。
     *
     * @param header 已解析的脚本头与样式表。
     * @param line 单条对白文本（可带 `Dialogue:` 前缀或 Matroska 原始字段）。
     * @param fallbackStartUs 样本时间起点，单位为微秒。
     * @param fallbackEndUs 样本时间终点，单位为微秒；不可用时可小于等于起点。
     * @param readOrder 样本递增顺序号。
     * @return 解析出的字幕事件；格式无效时为空。
     */
    fun parseAssSampleLine(
        header: SubtitleDocument,
        line: String,
        fallbackStartUs: Long,
        fallbackEndUs: Long,
        readOrder: Int,
    ): SubtitleCueEvent? {
        val trimmed = line.replace("\u0000", "").trim()
        if (trimmed.isEmpty()) return null
        val columns =
            header.eventFormatColumns.ifEmpty {
                listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
            }
        val payload =
            when {
                trimmed.startsWith("Dialogue:", ignoreCase = true) -> trimmed.substringAfter(':').trimStart()
                trimmed.startsWith("Comment:", ignoreCase = true) -> return null
                else -> trimmed
            }
        return parseDialogueFields(header, columns, payload, fallbackStartUs, fallbackEndUs, readOrder)
    }

    /**
     * 将 ASS 矢量绘图命令串（如 `m 0 0 l 180 0 180 40 0 40`）解析为 Android [Path]。
     *
     * @param command 矢量绘图命令文本。
     * @param drawingScale `\p` 缩放级别（1 表示 1:1，2 表示缩小 2 倍）。
     * @return 解析后的路径对象；无有效顶点时为空。
     */
    fun parseDrawingPath(
        command: String,
        drawingScale: Int,
    ): Path? {
        val scaleDivisor = (1 shl (drawingScale - 1).coerceAtLeast(0)).toFloat()
        val tokens = drawingTokenRegex.findAll(command).map { it.value }.toList()
        if (tokens.isEmpty()) return null
        val path = Path()
        var currentCmd = ""
        var index = 0
        var hasPoints = false
        while (index < tokens.size) {
            val token = tokens[index]
            if (token.length == 1 && token[0].isLetter()) {
                currentCmd = token.lowercase(Locale.ROOT)
                if (currentCmd == "c" && hasPoints) path.close()
                index++
                continue
            }
            val consumed = applyDrawingNumbers(path, currentCmd, tokens, index, scaleDivisor)
            if (consumed <= 0) {
                index++
            } else {
                hasPoints = true
                index += consumed
                if (currentCmd == "m" || currentCmd == "n") currentCmd = "l"
            }
        }
        return path.takeIf { hasPoints }
    }

    private fun applyDrawingNumbers(
        path: Path,
        cmd: String,
        tokens: List<String>,
        index: Int,
        divisor: Float,
    ): Int {
        fun num(offset: Int): Float? = tokens.getOrNull(index + offset)?.toFloatOrNull()?.div(divisor)
        return when (cmd) {
            "m", "n", "l" -> {
                val x = num(0)
                val y = num(1)
                if (x == null || y == null) {
                    0
                } else {
                    if (cmd == "l") path.lineTo(x, y) else path.moveTo(x, y)
                    2
                }
            }

            "b", "s" -> {
                val coords = (0 until ASS_CUBIC_COORDS).map { num(it) }
                if (coords.any { it == null }) {
                    0
                } else {
                    path.cubicTo(
                        coords[0]!!,
                        coords[1]!!,
                        coords[2]!!,
                        coords[ASS_DRAW_Y2_OFFSET]!!,
                        coords[ASS_DRAW_X3_OFFSET]!!,
                        coords[ASS_DRAW_Y3_OFFSET]!!,
                    )
                    ASS_CUBIC_COORDS
                }
            }

            else -> 0
        }
    }

    private fun parseSrtOrVtt(text: String): SubtitleDocument =
        parseSrtOrVtt(BufferedReader(StringReader(text)))

    /**
     * 剥离纯文本字幕中的简单 HTML 标签与花括号覆盖标记，供同包 [IndexedTextTrack] 复用。
     *
     * @param text 原始对白文本。
     * @return 清理标签并修剪首尾空白后的展示文本。
     */
    internal fun stripSimpleMarkupInternal(text: String): String = stripSimpleMarkup(text)

    private fun stripSimpleMarkup(text: String): String =
        htmlTagRegex
            .replace(text, "")
            .replace(overrideBlockRegex, "")
            .trim()

    /** 保存 ASS 脚本逐行解析过程中的中间可变状态。 */
    private class AssDocumentBuilder {
        var playResX = DEFAULT_PLAY_RES_X
        var playResY = DEFAULT_PLAY_RES_Y
        var isV4Legacy = false
        var section = ""
        var styleColumns = emptyList<String>()
        var eventColumns = emptyList<String>()
        val styles = linkedMapOf("default" to AssStyle())
        val rawDialogues = mutableListOf<String>()
    }

    private fun parseAssDocument(text: String): SubtitleDocument {
        val builder = AssDocumentBuilder()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith(';') || line.startsWith("!:")) continue
            val lower = line.lowercase(Locale.ROOT)
            if (line.startsWith('[') && line.endsWith(']') && isRecognizedAssSectionHeader(lower, builder.section)) {
                builder.section = lower
                if (builder.section == "[v4 styles]") builder.isV4Legacy = true
            } else {
                consumeAssSectionLine(builder, line)
            }
        }
        val header =
            SubtitleDocument(
                format = SubtitleFormatKind.ASS_SSA,
                playResX = builder.playResX,
                playResY = builder.playResY,
                styles = builder.styles,
                eventFormatColumns = builder.eventColumns,
            )
        val effectiveCols =
            builder.eventColumns.ifEmpty {
                listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
            }
        val cues =
            builder.rawDialogues.mapIndexedNotNull { idx, payload ->
                parseDialogueFields(header, effectiveCols, payload, -1L, -1L, idx)
            }
        return header.copy(cues = cues)
    }

    private fun consumeAssSectionLine(
        builder: AssDocumentBuilder,
        line: String,
    ) {
        when (builder.section) {
            "[script info]", "" -> consumeScriptInfoLine(builder, line)
            "[v4+ styles]", "[v4++ styles]", "[v4 styles]" -> consumeStyleLine(builder, line)
            "[events]" -> consumeEventLine(builder, line)
        }
    }

    private fun consumeScriptInfoLine(
        builder: AssDocumentBuilder,
        line: String,
    ) {
        when {
            line.startsWith("PlayResX:", ignoreCase = true) -> {
                line.substringAfter(':').trim().toFloatOrNull()?.takeIf { it > 0f }?.let { builder.playResX = it }
            }

            line.startsWith("PlayResY:", ignoreCase = true) -> {
                line.substringAfter(':').trim().toFloatOrNull()?.takeIf { it > 0f }?.let { builder.playResY = it }
            }

            line.startsWith("ScriptType:", ignoreCase = true) -> {
                if (line.substringAfter(':').trim().equals("v4.00", ignoreCase = true)) builder.isV4Legacy = true
            }

            line.startsWith("Format:", ignoreCase = true) -> {
                val cols = splitColumns(line.substringAfter(':'))
                if ("text" in cols) builder.eventColumns = cols
            }
        }
    }

    private fun consumeStyleLine(
        builder: AssDocumentBuilder,
        line: String,
    ) {
        when {
            line.startsWith("Format:", ignoreCase = true) -> {
                builder.styleColumns = splitColumns(line.substringAfter(':'))
            }

            line.startsWith("Style:", ignoreCase = true) -> {
                val legacy = builder.isV4Legacy || builder.section == "[v4 styles]"
                val parsed = parseAssStyle(line.substringAfter(':'), builder.styleColumns, legacy)
                if (parsed != null) builder.styles[parsed.name.lowercase(Locale.ROOT)] = parsed
            }
        }
    }

    private fun consumeEventLine(
        builder: AssDocumentBuilder,
        line: String,
    ) {
        when {
            line.startsWith("Format:", ignoreCase = true) -> {
                builder.eventColumns = splitColumns(line.substringAfter(':'))
            }

            line.startsWith("Dialogue:", ignoreCase = true) -> {
                builder.rawDialogues += line.substringAfter(':').trimStart()
            }
        }
    }

    private fun splitColumns(raw: String): List<String> = raw.split(',').map { it.trim().lowercase(Locale.ROOT) }

    internal fun parseAssStyleInternal(
        rawValues: String,
        columns: List<String>,
        legacyV4: Boolean,
    ): AssStyle? = parseAssStyle(rawValues, columns, legacyV4)

    private fun parseAssStyle(
        rawValues: String,
        columns: List<String>,
        legacyV4: Boolean,
    ): AssStyle? {
        val values = rawValues.split(',').map { it.trim() }
        if (values.isEmpty()) return null
        val cols = columns.ifEmpty { defaultStyleColumns(legacyV4) }
        val map = cols.indices.associate { idx -> cols[idx] to values.getOrElse(idx) { "" } }
        val name = map["name"]?.takeIf { it.isNotEmpty() } ?: return null
        val rawAlign = map["alignment"]?.toIntOrNull() ?: DEFAULT_ALIGNMENT
        val alignment = if (legacyV4) mapLegacyAlignment(rawAlign) else rawAlign.coerceIn(1, MAX_ASS_ALIGNMENT)
        return AssStyle(
            name = name,
            fontSize = map["fontsize"]?.toFloatOrNull()?.takeIf { it > 0f } ?: DEFAULT_FONT_SIZE,
            primaryColor = parseAssColor(map["primarycolour"], COLOR_WHITE),
            outlineColor = parseAssColor(map["outlinecolour"] ?: map["tertiarycolour"], COLOR_BLACK),
            backColor = parseAssColor(map["backcolour"], packArgb(DEFAULT_SHADOW_ALPHA, 0, 0, 0)),
            bold = parseAssBoolean(map["bold"]),
            italic = parseAssBoolean(map["italic"]),
            underline = parseAssBoolean(map["underline"]),
            strikeOut = parseAssBoolean(map["strikeout"]),
            scaleX = map["scalex"]?.toFloatOrNull()?.takeIf { it > 0f } ?: DEFAULT_PERCENT,
            scaleY = map["scaley"]?.toFloatOrNull()?.takeIf { it > 0f } ?: DEFAULT_PERCENT,
            angle = map["angle"]?.toFloatOrNull() ?: 0f,
            borderStyle = map["borderstyle"]?.toIntOrNull() ?: 1,
            outline = map["outline"]?.toFloatOrNull()?.coerceAtLeast(0f) ?: DEFAULT_OUTLINE,
            shadow = map["shadow"]?.toFloatOrNull()?.coerceAtLeast(0f) ?: DEFAULT_SHADOW,
            alignment = alignment,
            marginL = map["marginl"]?.toFloatOrNull()?.coerceAtLeast(0f) ?: DEFAULT_MARGIN,
            marginR = map["marginr"]?.toFloatOrNull()?.coerceAtLeast(0f) ?: DEFAULT_MARGIN,
            marginV = map["marginv"]?.toFloatOrNull()?.coerceAtLeast(0f) ?: DEFAULT_MARGIN,
        )
    }

    private fun defaultStyleColumns(legacyV4: Boolean): List<String> =
        if (legacyV4) {
            listOf(
                "name", "fontname", "fontsize", "primarycolour", "secondarycolour", "tertiarycolour",
                "backcolour", "bold", "italic", "borderstyle", "outline", "shadow", "alignment",
                "marginl", "marginr", "marginv", "alphalevel", "encoding",
            )
        } else {
            listOf(
                "name", "fontname", "fontsize", "primarycolour", "secondarycolour", "outlinecolour",
                "backcolour", "bold", "italic", "underline", "strikeout", "scalex", "scaley",
                "spacing", "angle", "borderstyle", "outline", "shadow", "alignment",
                "marginl", "marginr", "marginv", "encoding",
            )
        }

    private fun parseDialogueFields(
        header: SubtitleDocument,
        columns: List<String>,
        payload: String,
        fallbackStartUs: Long,
        fallbackEndUs: Long,
        readOrder: Int,
    ): SubtitleCueEvent? {
        val fields = payload.split(',', limit = columns.size)
        if (fields.size < columns.size) return null
        val fieldMap = columns.indices.associate { idx -> columns[idx] to fields[idx] }
        val parsedStart = fieldMap["start"]?.trim()?.let(::parseAssTimeUs)
        val parsedEnd = fieldMap["end"]?.trim()?.let(::parseAssTimeUs)
        val isRelativeStreamDuration = fallbackStartUs >= 0L && parsedStart == 0L && parsedEnd != null && parsedEnd > 0L
        val useParsed = parsedStart != null && parsedEnd != null && parsedEnd > parsedStart
        val startUs =
            when {
                isRelativeStreamDuration -> fallbackStartUs
                useParsed -> parsedStart
                else -> fallbackStartUs
            }
        val endUs =
            when {
                isRelativeStreamDuration -> fallbackStartUs + parsedEnd
                useParsed -> parsedEnd
                else -> fallbackEndUs
            }
        if (startUs !in 0L..<endUs) return null

        val layerRaw = (fieldMap["layer"] ?: fieldMap["marked"])?.trim().orEmpty()
        val layer = layerRaw.removePrefix("Marked=").removePrefix("marked=").toIntOrNull() ?: 0
        val order = fieldMap["readorder"]?.trim()?.toIntOrNull() ?: readOrder
        val styleName = fieldMap["style"]?.trim()?.removePrefix("*").orEmpty().lowercase(Locale.ROOT)
        val baseStyle = header.styles[styleName] ?: header.styles["default"] ?: AssStyle()
        val marginL = fieldMap["marginl"]?.trim()?.toFloatOrNull()?.takeIf { it > 0f } ?: baseStyle.marginL
        val marginR = fieldMap["marginr"]?.trim()?.toFloatOrNull()?.takeIf { it > 0f } ?: baseStyle.marginR
        val marginV = fieldMap["marginv"]?.trim()?.toFloatOrNull()?.takeIf { it > 0f } ?: baseStyle.marginV
        val rawText = fieldMap["text"].orEmpty()

        return buildCueFromOverrides(
            DialogueMeta(
                startUs = startUs,
                endUs = endUs,
                layer = layer,
                readOrder = order,
                baseStyle = baseStyle,
                marginL = marginL,
                marginR = marginR,
                marginV = marginV,
            ),
            rawText = rawText,
        )
    }

    /**
     * 汇总单条 ASS/SSA 对白的公共元数据，用于构造解析后的字幕事件。
     *
     * @property startUs 生效起点微秒数。
     * @property endUs 生效终点微秒数。
     * @property layer 渲染层级。
     * @property readOrder 原始读取顺序。
     * @property baseStyle 解析引用的基准样式。
     * @property marginL 左边距。
     * @property marginR 右边距。
     * @property marginV 垂直边距。
     */
    private data class DialogueMeta(
        val startUs: Long,
        val endUs: Long,
        val layer: Int,
        val readOrder: Int,
        val baseStyle: AssStyle,
        val marginL: Float,
        val marginR: Float,
        val marginV: Float,
    )

    private fun buildCueFromOverrides(
        meta: DialogueMeta,
        rawText: String,
    ): SubtitleCueEvent? {
        val state = MutableOverrideState(meta.baseStyle)
        val spans = mutableListOf<SubtitleSpan>()
        var cursor = 0
        for (match in overrideBlockRegex.findAll(rawText)) {
            if (match.range.first > cursor) {
                emitSpan(spans, rawText.substring(cursor, match.range.first), state)
            }
            applyOverrideBlock(match.groupValues[1], state, meta.baseStyle)
            cursor = match.range.last + 1
        }
        if (cursor < rawText.length) {
            emitSpan(spans, rawText.substring(cursor), state)
        }
        if (spans.isEmpty()) return null
        return SubtitleCueEvent(
            startUs = meta.startUs,
            endUs = meta.endUs,
            layer = meta.layer,
            readOrder = meta.readOrder,
            format = SubtitleFormatKind.ASS_SSA,
            alignment = state.alignment,
            posX = state.posX,
            posY = state.posY,
            moveToX = state.moveToX,
            moveToY = state.moveToY,
            moveStartMs = state.moveStartMs,
            moveEndMs = state.moveEndMs,
            marginL = meta.marginL,
            marginR = meta.marginR,
            marginV = meta.marginV,
            borderStyle = meta.baseStyle.borderStyle,
            spans = spans,
        )
    }

    private fun emitSpan(
        target: MutableList<SubtitleSpan>,
        rawSegment: String,
        state: MutableOverrideState,
    ) {
        val content =
            if (state.drawingScale > 0) {
                rawSegment.trim()
            } else {
                rawSegment
                    .replace("\\N", "\n")
                    .replace("\\n", "\n")
                    .replace("\\h", "\u00A0")
            }
        if (content.isEmpty()) return
        target +=
            SubtitleSpan(
                text = content,
                drawingScale = state.drawingScale,
                primaryColor = state.primaryColor,
                outlineColor = state.outlineColor,
                backColor = state.backColor,
                fontSize = state.fontSize,
                bold = state.bold,
                italic = state.italic,
                underline = state.underline,
                strikeOut = state.strikeOut,
                outline = state.outline,
                shadow = state.shadow,
                scaleX = state.scaleX,
                scaleY = state.scaleY,
                angle = state.angle,
            )
    }

    private fun applyOverrideBlock(
        block: String,
        state: MutableOverrideState,
        baseStyle: AssStyle,
    ) {
        val tags = block.split('\\').drop(1)
        for (rawTag in tags) {
            val tag = rawTag.trim()
            if (tag.isEmpty()) continue
            applySingleTag(tag, state, baseStyle)
        }
    }

    @Suppress("CyclomaticComplexMethod") // ASS 行内覆盖标签集合固定，平铺分支更清晰可读。
    private fun applySingleTag(
        tag: String,
        state: MutableOverrideState,
        baseStyle: AssStyle,
    ) {
        when {
            tag.startsWith("an") -> tag.substring(2).toIntOrNull()?.takeIf { it in 1..MAX_ASS_ALIGNMENT }?.let { state.alignment = it }
            tag.startsWith("a") && tag.length >= 2 && tag[1].isDigit() -> {
                tag.substring(1).toIntOrNull()?.let { state.alignment = mapLegacyAlignment(it) }
            }

            tag.startsWith("pos(") && tag.endsWith(')') -> parsePosTag(tag, state)
            tag.startsWith("move(") && tag.endsWith(')') -> parseMoveTag(tag, state)
            tag.startsWith("p") && (tag.length == 1 || tag[1].isDigit()) -> {
                state.drawingScale = tag.substring(1).toIntOrNull()?.coerceAtLeast(0) ?: 0
            }

            tag.startsWith("1c") -> state.primaryColor = applyBgrColor(tag.substring(2), state.primaryColor)
            tag.startsWith("c") -> state.primaryColor = applyBgrColor(tag.substring(1), state.primaryColor)
            tag.startsWith("3c") -> state.outlineColor = applyBgrColor(tag.substring(2), state.outlineColor)
            tag.startsWith("4c") -> state.backColor = applyBgrColor(tag.substring(2), state.backColor)
            tag.startsWith("alpha") -> {
                val alpha = parseAssAlpha(tag.substring(ASS_TAG_ALPHA_PREFIX_LEN)) ?: return
                state.primaryColor = withAlpha(state.primaryColor, alpha)
                state.outlineColor = withAlpha(state.outlineColor, alpha)
                state.backColor = withAlpha(state.backColor, alpha)
            }

            tag.startsWith("1a") -> parseAssAlpha(tag.substring(2))?.let { state.primaryColor = withAlpha(state.primaryColor, it) }
            tag.startsWith("3a") -> parseAssAlpha(tag.substring(2))?.let { state.outlineColor = withAlpha(state.outlineColor, it) }
            tag.startsWith("4a") -> parseAssAlpha(tag.substring(2))?.let { state.backColor = withAlpha(state.backColor, it) }
            tag.startsWith("fscx") -> tag.substring(ASS_TAG_SCALE_PREFIX_LEN).toFloatOrNull()?.takeIf { it > 0f }?.let { state.scaleX = it }
            tag.startsWith("fscy") -> tag.substring(ASS_TAG_SCALE_PREFIX_LEN).toFloatOrNull()?.takeIf { it > 0f }?.let { state.scaleY = it }
            tag.startsWith("fs") -> tag.substring(2).toFloatOrNull()?.takeIf { it > 0f }?.let { state.fontSize = it }
            tag.startsWith("frz") -> tag.substring(ASS_TAG_FRZ_PREFIX_LEN).toFloatOrNull()?.let { state.angle = it }
            tag.startsWith("fr") && tag.length > 2 && (tag[2].isDigit() || tag[2] == '-') -> {
                tag.substring(2).toFloatOrNull()?.let { state.angle = it }
            }

            tag.startsWith("bord") -> tag.substring(ASS_TAG_BORD_PREFIX_LEN).toFloatOrNull()?.coerceAtLeast(0f)?.let { state.outline = it }
            tag.startsWith("shad") -> tag.substring(ASS_TAG_BORD_PREFIX_LEN).toFloatOrNull()?.coerceAtLeast(0f)?.let { state.shadow = it }
            tag.startsWith("b") && (tag.length == 1 || tag[1].isDigit()) -> state.bold = parseAssBoolean(tag.substring(1))
            tag.startsWith("i") && (tag.length == 1 || tag[1].isDigit()) -> state.italic = parseAssBoolean(tag.substring(1))
            tag.startsWith("u") && (tag.length == 1 || tag[1].isDigit()) -> state.underline = parseAssBoolean(tag.substring(1))
            tag.startsWith("s") && (tag.length == 1 || tag[1].isDigit()) -> state.strikeOut = parseAssBoolean(tag.substring(1))
            tag == "r" -> state.resetTo(baseStyle)
        }
    }

    private fun parsePosTag(
        tag: String,
        state: MutableOverrideState,
    ) {
        val parts = tag.substring(ASS_TAG_POS_PREFIX_LEN, tag.length - 1).split(',')
        val x = parts.getOrNull(0)?.trim()?.toFloatOrNull()
        val y = parts.getOrNull(1)?.trim()?.toFloatOrNull()
        if (x != null && y != null) {
            state.posX = x
            state.posY = y
        }
    }

    private fun parseMoveTag(
        tag: String,
        state: MutableOverrideState,
    ) {
        val parts = tag.substring(ASS_TAG_MOVE_PREFIX_LEN, tag.length - 1).split(',')
        val x1 = parts.getOrNull(0)?.trim()?.toFloatOrNull()
        val y1 = parts.getOrNull(1)?.trim()?.toFloatOrNull()
        val x2 = parts.getOrNull(2)?.trim()?.toFloatOrNull()
        val y2 = parts.getOrNull(ASS_MOVE_Y2_INDEX)?.trim()?.toFloatOrNull()
        if (x1 != null && y1 != null && x2 != null && y2 != null) {
            state.posX = x1
            state.posY = y1
            state.moveToX = x2
            state.moveToY = y2
            state.moveStartMs = parts.getOrNull(ASS_MOVE_START_MS_INDEX)?.trim()?.toLongOrNull()
            state.moveEndMs = parts.getOrNull(ASS_MOVE_END_MS_INDEX)?.trim()?.toLongOrNull()
        }
    }

    private fun applyBgrColor(
        raw: String,
        currentColor: Int,
    ): Int {
        val clean = raw.trim().removePrefix("&").removePrefix("H").removePrefix("h").removeSuffix("&")
        val value = clean.toLongOrNull(HEX_RADIX) ?: return currentColor
        val r = (value and BYTE_MASK.toLong()).toInt()
        val g = ((value ushr GREEN_SHIFT) and BYTE_MASK.toLong()).toInt()
        val b = ((value ushr BLUE_SHIFT) and BYTE_MASK.toLong()).toInt()
        return packArgb(unpackAlpha(currentColor), r, g, b)
    }

    private fun parseAssAlpha(raw: String): Int? {
        val clean = raw.trim().removePrefix("&").removePrefix("H").removePrefix("h").removeSuffix("&")
        val assTransparency = clean.toIntOrNull(HEX_RADIX) ?: return null
        return (FULL_OPAQUE - (assTransparency and BYTE_MASK)).coerceIn(0, FULL_OPAQUE)
    }

    private fun withAlpha(
        argb: Int,
        alpha: Int,
    ): Int = (alpha shl ALPHA_SHIFT) or (argb and COLOR_MASK_RGB)

    /**
     * 解析 ASS (`&HAABBGGRR`) 或 SSA v4 十进制 BGR 颜色为 Android ARGB。
     *
     * @param raw 原始颜色字段文本。
     * @param fallback 解析失败时的默认颜色。
     * @return Android ARGB 整数色值。
     */
    internal fun parseAssColor(
        raw: String?,
        fallback: Int,
    ): Int {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return fallback
        val value =
            if (trimmed.startsWith("&H", ignoreCase = true) || trimmed.startsWith("H", ignoreCase = true)) {
                val hex = trimmed.removePrefix("&").removePrefix("H").removePrefix("h").removeSuffix("&")
                hex.toLongOrNull(HEX_RADIX) ?: return fallback
            } else {
                trimmed.toLongOrNull() ?: return fallback
            }
        val unsigned = value and 0xFFFFFFFFL
        val r = (unsigned and BYTE_MASK.toLong()).toInt()
        val g = ((unsigned ushr GREEN_SHIFT) and BYTE_MASK.toLong()).toInt()
        val b = ((unsigned ushr BLUE_SHIFT) and BYTE_MASK.toLong()).toInt()
        val isHexWithAlpha = trimmed.startsWith("&H", ignoreCase = true) && trimmed.length > ASS_HEX_WITH_ALPHA_LEN
        val highByte = ((unsigned ushr ALPHA_SHIFT) and BYTE_MASK.toLong()).toInt()
        val hasExplicitAlpha = isHexWithAlpha || (!trimmed.startsWith("&H", ignoreCase = true) && highByte != 0)
        val assTransparency = if (hasExplicitAlpha) highByte else 0
        val alpha = (FULL_OPAQUE - assTransparency).coerceIn(0, FULL_OPAQUE)
        return packArgb(alpha, r, g, b)
    }

    private fun parseAssBoolean(raw: String?): Boolean {
        val value = raw?.trim()?.toIntOrNull() ?: return false
        return value != 0
    }

    private fun mapLegacyAlignment(v4Align: Int): Int = LEGACY_V4_ALIGNMENT_MAP[v4Align] ?: DEFAULT_ALIGNMENT

    internal fun parseAssTimeUsInternal(value: String): Long? = parseAssTimeUs(value)

    private fun parseAssTimeUs(value: String): Long? {
        val match = assTimeRegex.matchEntire(value) ?: return null
        val hours = match.groupValues[1].toLong()
        val minutes = match.groupValues[2].toLong()
        val seconds = match.groupValues[3].toLong()
        val frac = match.groupValues[4]
        val millis =
            when (frac.length) {
                1 -> frac.toLong() * 100L
                2 -> frac.toLong() * MILLIS_PER_CENTISECOND
                else -> frac.take(3).toLong()
            }
        return hmsMillisToUs(hours, minutes, seconds, millis)
    }

    private fun hmsMillisToUs(
        hours: Long,
        minutes: Long,
        seconds: Long,
        millis: Long,
    ): Long {
        val totalSeconds = hours * SECONDS_PER_HOUR + minutes * SECONDS_PER_MINUTE + seconds
        return (totalSeconds * MILLIS_PER_SECOND + millis) * MICROS_PER_MILLISECOND
    }

    /** 记录解析单条对白行内覆盖标签时的可变状态。 */
    private class MutableOverrideState(
        base: AssStyle,
    ) {
        var alignment = base.alignment
        var posX: Float? = null
        var posY: Float? = null
        var moveToX: Float? = null
        var moveToY: Float? = null
        var moveStartMs: Long? = null
        var moveEndMs: Long? = null
        var drawingScale = 0
        var primaryColor = base.primaryColor
        var outlineColor = base.outlineColor
        var backColor = base.backColor
        var fontSize = base.fontSize
        var bold = base.bold
        var italic = base.italic
        var underline = base.underline
        var strikeOut = base.strikeOut
        var outline = base.outline
        var shadow = base.shadow
        var scaleX = base.scaleX
        var scaleY = base.scaleY
        var angle = base.angle

        fun resetTo(base: AssStyle) {
            drawingScale = 0
            primaryColor = base.primaryColor
            outlineColor = base.outlineColor
            backColor = base.backColor
            fontSize = base.fontSize
            bold = base.bold
            italic = base.italic
            underline = base.underline
            strikeOut = base.strikeOut
            outline = base.outline
            shadow = base.shadow
            scaleX = base.scaleX
            scaleY = base.scaleY
            angle = base.angle
        }
    }
}
