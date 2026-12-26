package com.unscientificjszhai.justplayer.player.engine

import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.RendererCapabilities
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge
import java.nio.charset.Charset

private const val DEFAULT_PLAIN_CUE_DURATION_US = 5_000_000L
private const val ASS_ANIMATION_BUCKET_US = 20_000L
private const val MICROS_PER_MILLISECOND = 1_000L
private const val SOFT_MAX_CACHED_CUES = 8_192
private const val HARD_MAX_CACHED_CUES = 65_536
private const val HARD_MAX_CACHED_CUE_CHARS = 16L * 1024L * 1024L
private const val MAX_SINGLE_CACHED_CUE_CHARS = 512 * 1024
private const val EXPIRED_CUE_KEEP_MARGIN_US = 15_000_000L
private const val TIGHT_EXPIRED_CUE_KEEP_MARGIN_US = 1_000_000L
private const val FUTURE_PROTECT_CUE_WINDOW_US = 5_000_000L
private const val LONG_SPAN_CUE_DURATION_US = 20_000_000L
private const val ASS_EVENT_TYPE_SRT = 1
private const val ASS_EVENT_TYPE_ASS = 2

/**
 * 接管 Media3 文本字幕轨道（ASS/SSA/SRT/WebVTT/TX3G）的自定义渲染器。
 *
 * 绕过 Media3 默认 `SsaParser` 对 `\p1` 矢量绘图与复杂覆盖标签的丢弃行为，
 * 保留原始 `Format.initializationData` 样式头与完整样本载荷，按扣除用户字幕延迟后的媒体时间
 * 驱动 [SubtitleOverlayRenderer] 渲染。图形位图字幕（PGS/DVB/VobSub）返回不支持以交由默认 `TextRenderer` 处理。
 *
 * @param callbackHandler 派发字幕快照更新的主线程处理器；为空时在当前线程直接同步回调（便于单元测试）。
 * @param defaultCharsetProvider 提供用户配置的非 UTF-8 默认文本编码的回调。
 * @param subtitleDelayUsProvider 提供当前字幕延迟（微秒）的回调。
 * @param onSubtitleUpdate 当前生效字幕集合变更时的回调（文档模板、生效事件列表、采样时刻）。
 * @param parseAssFallbackCues 收到流式 ASS 样本时是否同步解析 Kotlin 回退事件树；原生 `libass` 可用时默认关闭以节省 CPU 与堆分配。
 */
@OptIn(UnstableApi::class)
internal class JustPlayerSubtitleRenderer(
    private val callbackHandler: Handler?,
    private val defaultCharsetProvider: () -> Charset,
    private val subtitleDelayUsProvider: () -> Long,
    private val onSubtitleUpdate: (SubtitleDocument?, List<SubtitleCueEvent>, Long) -> Unit,
    private val parseAssFallbackCues: Boolean = !LibassBridge.isAvailable(),
) : BaseRenderer(C.TRACK_TYPE_TEXT) {
    private val inputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private val cueBuffer = IndexedStreamCueBuffer()

    @Volatile
    private var documentHeader: SubtitleDocument? = null

    private var currentMime: String? = null
    private var streamKind: Int = 0
    private var inputStreamEnded = false
    private var sampleOrder = 0
    private var lastPublishedSignature: String? = null
    private var lastSampleTimeUs: Long = C.TIME_UNSET

    override fun getName(): String = "JustPlayerSubtitleRenderer"

    override fun supportsFormat(format: Format): Int {
        val mime = format.sampleMimeType
        if (!MimeTypes.isText(mime)) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        return if (mime in SUPPORTED_TEXT_MIMES) {
            RendererCapabilities.create(C.FORMAT_HANDLED)
        } else {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
    }

    override fun onEnabled(
        joining: Boolean,
        mayRenderStartOfStream: Boolean,
    ) {
        clearState(notifyEmpty = true)
    }

    override fun onStreamChanged(
        formats: Array<Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
    ) {
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
        val format = formats.firstOrNull() ?: return
        applyFormat(format)
    }

    override fun onPositionReset(
        positionUs: Long,
        joining: Boolean,
        sampleStreamIsResetToKeyFrame: Boolean,
    ) {
        val mediaPositionUs = toMediaTimeUs(positionUs)
        inputStreamEnded = false
        cueBuffer.clear()
        documentHeader?.assStreamBuffer?.flush()
        lastPublishedSignature = null
        lastSampleTimeUs = mediaPositionUs
        publishIfChanged(mediaPositionUs - subtitleDelayUsProvider(), force = true)
    }

    override fun onDisabled() {
        clearState(notifyEmpty = true)
    }

    override fun isReady(): Boolean = true

    override fun isEnded(): Boolean = inputStreamEnded

    override fun render(
        positionUs: Long,
        elapsedRealtimeUs: Long,
    ) {
        val mediaPositionUs = toMediaTimeUs(positionUs)
        val sampleTimeUs = mediaPositionUs - subtitleDelayUsProvider()
        // 先推进真实采样时钟再读取解复用器，确保预读队列淘汰严格基于当前采样时刻而非预读前沿。
        cueBuffer.advanceSampleTime(sampleTimeUs)
        documentHeader?.assStreamBuffer?.advanceSampleTime((sampleTimeUs / MICROS_PER_MILLISECOND).coerceAtLeast(0L))
        if (!inputStreamEnded) {
            drainInputPackets()
        }
        lastSampleTimeUs = sampleTimeUs
        publishIfChanged(sampleTimeUs, force = false)
    }

    /**
     * 查询当前内存缓存中在指定时刻生效的内嵌字幕快照。
     *
     * @param sampleTimeUs 扣除字幕延迟后的采样时刻，单位为微秒。
     * @return 脚本头模板与生效事件列表的配对。
     */
    fun snapshotAt(sampleTimeUs: Long): Pair<SubtitleDocument?, List<SubtitleCueEvent>> {
        val header = documentHeader
        return header to cueBuffer.activeAt(sampleTimeUs)
    }

    /**
     * 在字幕延迟或样式变更时，按指定媒体时间强制重推一次内嵌字幕快照。
     *
     * @param positionUs 当前媒体播放位置，单位微秒。
     */
    fun refreshAt(positionUs: Long) {
        val sampleTimeUs = positionUs - subtitleDelayUsProvider()
        publishIfChanged(sampleTimeUs, force = true)
    }

    @Suppress("TooGenericExceptionCaught") // 隔离损坏字幕样式头触发的任意解析异常，防止中断音视频播放。
    private fun applyFormat(format: Format) {
        cueBuffer.clear()
        sampleOrder = 0
        lastPublishedSignature = null
        currentMime = format.sampleMimeType
        if (currentMime == MimeTypes.TEXT_SSA) {
            streamKind = ASS_EVENT_TYPE_ASS
            documentHeader =
                try {
                    val headerStrings = format.initializationData.map(::decodeBytes)
                    SubtitleParser.parseAssHeader(headerStrings)
                } catch (error: RuntimeException) {
                    RedactingLogger.w(
                        "SubtitleIsolation",
                        "字幕轨道样式头解析异常，已降级为空文档：${error.javaClass.simpleName}",
                    )
                    SubtitleDocument(format = SubtitleFormatKind.ASS_SSA)
                }
        } else {
            streamKind = ASS_EVENT_TYPE_SRT
            documentHeader = SubtitleDocument(format = SubtitleFormatKind.PLAIN_TEXT)
        }
    }

    private fun drainInputPackets() {
        val holder = formatHolder
        var readCount = 0
        while (readCount++ < MAX_READS_PER_LOOP) {
            holder.clear()
            inputBuffer.clear()
            when (readSource(holder, inputBuffer, 0)) {
                C.RESULT_FORMAT_READ -> {
                    holder.format?.let(::applyFormat)
                }

                C.RESULT_BUFFER_READ -> {
                    if (inputBuffer.isEndOfStream) {
                        inputStreamEnded = true
                        return
                    }
                    inputBuffer.flip()
                    consumePacket(inputBuffer)
                }

                else -> {
                    return
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // 隔离单条损坏字幕包解析异常并跳过该包，保障正常音视频流持续播放。
    private fun consumePacket(buffer: DecoderInputBuffer) {
        val data = buffer.data ?: return
        val length = data.remaining()
        if (length <= 0) return
        val bytes = ByteArray(length)
        data.get(bytes)
        try {
            val raw = decodeBytes(bytes)
            if (raw.isBlank()) return
            val startUs = toMediaTimeUs(buffer.timeUs)
            if (streamKind == ASS_EVENT_TYPE_ASS) {
                consumeAssPacket(raw, startUs)
            } else {
                consumePlainTextPacket(raw, startUs)
            }
        } catch (error: RuntimeException) {
            RedactingLogger.w("SubtitleIsolation", "丢弃损坏的内嵌字幕样本：${error.javaClass.simpleName}")
        }
    }

    private fun toMediaTimeUs(rendererTimeUs: Long): Long = (rendererTimeUs - streamOffsetUs).coerceAtLeast(0L)

    private fun consumeAssPacket(
        raw: String,
        startUs: Long,
    ) {
        val header = documentHeader ?: SubtitleDocument(format = SubtitleFormatKind.ASS_SSA)
        val fallbackEndUs = startUs + DEFAULT_PLAIN_CUE_DURATION_US
        for (line in raw.lineSequence()) {
            header.assStreamBuffer?.appendPacket(line, startUs, DEFAULT_PLAIN_CUE_DURATION_US)
            if (parseAssFallbackCues) {
                val cue = SubtitleParser.parseAssSampleLine(header, line, startUs, fallbackEndUs, sampleOrder++) ?: continue
                cueBuffer.add(cue)
            }
        }
    }

    private fun consumePlainTextPacket(
        raw: String,
        startUs: Long,
    ) {
        val parsedDoc = SubtitleParser.parse(raw, extension = if (currentMime == MimeTypes.TEXT_VTT) "vtt" else "srt")
        if (parsedDoc.cues.isNotEmpty()) {
            parsedDoc.cues.forEach { cue ->
                val adjusted =
                    if (cue.startUs == 0L && startUs > 0L) {
                        cue.copy(startUs = startUs, endUs = startUs + cue.endUs, readOrder = sampleOrder++)
                    } else {
                        cue.copy(readOrder = sampleOrder++)
                    }
                cueBuffer.add(adjusted)
            }
            return
        }
        val clean = raw.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (clean.isEmpty()) return
        val cue =
            SubtitleCueEvent(
                startUs = startUs,
                endUs = startUs + DEFAULT_PLAIN_CUE_DURATION_US,
                readOrder = sampleOrder++,
                format = SubtitleFormatKind.PLAIN_TEXT,
                spans = listOf(SubtitleSpan(text = clean)),
            )
        cueBuffer.add(cue)
    }

    private fun publishIfChanged(
        sampleTimeUs: Long,
        force: Boolean,
    ) {
        val (header, active) = snapshotAt(sampleTimeUs)
        val sampleTimeMs = (sampleTimeUs / MICROS_PER_MILLISECOND).coerceAtLeast(0L)
        val activeStreamPackets = header?.assStreamBuffer?.activePacketsAt(sampleTimeMs).orEmpty()
        val hasAnimation =
            active.any { it.moveToX != null && it.moveToY != null } ||
                activeStreamPackets.any { it.hasAnimation }
        val signature =
            if (hasAnimation) {
                val frameBucket = sampleTimeUs / ASS_ANIMATION_BUCKET_US
                "anim:$frameBucket:${activeStreamPackets.size}:${active.size}"
            } else {
                val cuePart = active.joinToString("|") { "${it.startUs}:${it.endUs}:${it.readOrder}" }
                val streamPart = activeStreamPackets.joinToString(",") { it.id.toString() }
                "$cuePart#$streamPart"
            }
        if (!force && signature == lastPublishedSignature) return
        lastPublishedSignature = signature
        dispatchSubtitleUpdate(header, active, sampleTimeUs)
    }

    private fun clearState(notifyEmpty: Boolean) {
        inputStreamEnded = false
        currentMime = null
        streamKind = 0
        documentHeader = null
        cueBuffer.clear()
        sampleOrder = 0
        lastPublishedSignature = null
        if (notifyEmpty) {
            dispatchSubtitleUpdate(null, emptyList(), 0L)
        }
    }

    private fun dispatchSubtitleUpdate(
        header: SubtitleDocument?,
        active: List<SubtitleCueEvent>,
        sampleTimeUs: Long,
    ) {
        val handler = callbackHandler
        if (handler != null) {
            handler.post { onSubtitleUpdate(header, active, sampleTimeUs) }
        } else {
            onSubtitleUpdate(header, active, sampleTimeUs)
        }
    }

    private fun decodeBytes(bytes: ByteArray): String {
        val utf8 =
            try {
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                null
            }
        return utf8 ?: String(bytes, defaultCharsetProvider())
    }

    /**
     * 线程安全的流式字幕事件缓冲区，提供 O(1) `HashSet` 去重与基于真实采样时刻的五级阶梯硬封顶淘汰机制，
     * 淘汰或清空时同步清理去重集合与字符计数以杜绝长流播放内存泄漏与硬上限突破。
     *
     * @param softMaxCues 软上限条数，超过时触发常规 15 秒历史过期淘汰。
     * @param hardMaxCues 绝对硬上限条数，出锁前严格保证缓冲条数不超过该值。
     * @param hardMaxChars 绝对硬上限总字符数，出锁前严格保证累计文本字符数不超过该值。
     * @param maxSingleCueChars 单条事件允许的最大文本字符数，超出视为畸形包直接忽略。
     */
    internal class IndexedStreamCueBuffer(
        private val softMaxCues: Int = SOFT_MAX_CACHED_CUES,
        private val hardMaxCues: Int = HARD_MAX_CACHED_CUES,
        private val hardMaxChars: Long = HARD_MAX_CACHED_CUE_CHARS,
        private val maxSingleCueChars: Int = MAX_SINGLE_CACHED_CUE_CHARS,
    ) {
        /**
         * 用于 O(1) 事件去重的内容键。
         *
         * @property startUs 开始时间微秒数。
         * @property endUs 结束时间微秒数。
         * @property spans 字幕文本与矢量片段列表。
         */
        private data class CueKey(
            val startUs: Long,
            val endUs: Long,
            val spans: List<SubtitleSpan>,
        )

        private val lock = Any()
        private val cues = ArrayDeque<SubtitleCueEvent>()
        private val seenKeys = HashSet<CueKey>()
        private var currentSampleTimeUs: Long = 0L
        private var totalCueChars: Long = 0L

        /**
         * 更新当前实际媒体采样时刻并按需触发过期历史事件淘汰。
         *
         * @param sampleTimeUs 扣除用户延迟后的实际采样时刻，单位微秒。
         */
        fun advanceSampleTime(sampleTimeUs: Long) {
            val clamped = sampleTimeUs.coerceAtLeast(0L)
            synchronized(lock) {
                currentSampleTimeUs = clamped
                if (cues.size > softMaxCues || cues.size > hardMaxCues || totalCueChars > hardMaxChars) {
                    evictOverflowLocked()
                }
            }
        }

        /**
         * 追加一条解析后的流式字幕事件，执行 O(1) 去重与单包超大防护，并在超限时执行五级阶梯淘汰。
         *
         * @param cue 新到达的流式字幕事件。
         */
        fun add(cue: SubtitleCueEvent) {
            val cueChars = measureCueChars(cue)
            val effectiveSingleMax = minOf(maxSingleCueChars.toLong(), hardMaxChars)
            if (cueChars > effectiveSingleMax) return
            val key = CueKey(cue.startUs, cue.endUs, cue.spans)
            synchronized(lock) {
                if (!seenKeys.add(key)) return
                cues.addLast(cue)
                totalCueChars += cueChars
                if (cues.size > softMaxCues || cues.size > hardMaxCues || totalCueChars > hardMaxChars) {
                    evictOverflowLocked()
                }
            }
        }

        /** 清空全部已缓存事件、去重集合与字符统计。 */
        fun clear() {
            synchronized(lock) {
                cues.clear()
                seenKeys.clear()
                currentSampleTimeUs = 0L
                totalCueChars = 0L
            }
        }

        /**
         * 查询指定采样时刻生效的事件列表并按层级与顺序排序。
         *
         * @param sampleTimeUs 目标采样时刻，单位微秒。
         * @return 生效字幕事件列表。
         */
        fun activeAt(sampleTimeUs: Long): List<SubtitleCueEvent> =
            synchronized(lock) {
                cues
                    .filter { sampleTimeUs in it.startUs..<it.endUs }
                    .sortedWith(compareBy<SubtitleCueEvent> { it.layer }.thenBy { it.readOrder })
            }

        /**
         * 返回当前缓冲条数、去重键集合大小与累计字符数（供单测验证硬上限与去重同步不变量）。
         *
         * @return `(cueCount, seenKeyCount, totalCueChars)` 三元组。
         */
        internal fun statsForTesting(): Triple<Int, Int, Long> =
            synchronized(lock) {
                Triple(cues.size, seenKeys.size, totalCueChars)
            }

        private fun measureCueChars(cue: SubtitleCueEvent): Long {
            var total = 0L
            for (span in cue.spans) {
                total += span.text.length.toLong()
            }
            return total
        }

        private fun exceedsHardCapLocked(): Boolean = cues.size > hardMaxCues || totalCueChars > hardMaxChars

        private fun evictOverflowLocked() {
            // Step 1: 15 秒历史过期淘汰。
            val normalCutoff = (currentSampleTimeUs - EXPIRED_CUE_KEEP_MARGIN_US).coerceAtLeast(0L)
            evictExpiredBeforeLocked(normalCutoff)
            if (!exceedsHardCapLocked()) return

            // Step 2: 1 秒紧缩历史过期淘汰。
            val tightCutoff = (currentSampleTimeUs - TIGHT_EXPIRED_CUE_KEEP_MARGIN_US).coerceAtLeast(0L)
            evictExpiredBeforeLocked(tightCutoff)
            if (!exceedsHardCapLocked()) return

            // Step 3: 优先从队尾淘汰远未来非长跨度短事件。
            val protectUntilUs = currentSampleTimeUs + FUTURE_PROTECT_CUE_WINDOW_US
            evictTailMatchingLocked { cue ->
                cue.startUs > protectUntilUs && (cue.endUs - cue.startUs) < LONG_SPAN_CUE_DURATION_US
            }
            if (!exceedsHardCapLocked()) return

            // Step 4: 从队尾淘汰任意 startUs > currentSampleTimeUs 的未来事件（含长跨度与近场）。
            evictTailMatchingLocked { cue -> cue.startUs > currentSampleTimeUs }
            if (!exceedsHardCapLocked()) return

            // Step 5a: 优先淘汰刚刚结束的事件（endUs <= currentSampleTimeUs）。
            evictTailMatchingLocked { cue -> cue.endUs <= currentSampleTimeUs }

            // Step 5b: 同屏活跃事件极端溢出时从队尾弹出直至严格满足条数与字符双硬上限。
            while (cues.isNotEmpty() && exceedsHardCapLocked()) {
                val dropped = cues.removeLast()
                seenKeys.remove(CueKey(dropped.startUs, dropped.endUs, dropped.spans))
                totalCueChars = (totalCueChars - measureCueChars(dropped)).coerceAtLeast(0L)
            }
        }

        private fun evictExpiredBeforeLocked(cutoffUs: Long) {
            if (cutoffUs <= 0L) return
            var evictedAny = false
            val kept = ArrayList<SubtitleCueEvent>(cues.size)
            for (cue in cues) {
                if (cue.endUs < cutoffUs) {
                    seenKeys.remove(CueKey(cue.startUs, cue.endUs, cue.spans))
                    totalCueChars = (totalCueChars - measureCueChars(cue)).coerceAtLeast(0L)
                    evictedAny = true
                } else {
                    kept += cue
                }
            }
            if (evictedAny) {
                cues.clear()
                cues.addAll(kept)
            }
        }

        private fun evictTailMatchingLocked(predicate: (SubtitleCueEvent) -> Boolean) {
            val dropFlags = BooleanArray(cues.size)
            var remainingCount = cues.size
            var remainingChars = totalCueChars
            for (i in cues.size - 1 downTo 0) {
                if (remainingCount <= hardMaxCues && remainingChars <= hardMaxChars) break
                val cue = cues[i]
                if (predicate(cue)) {
                    dropFlags[i] = true
                    remainingCount--
                    remainingChars = (remainingChars - measureCueChars(cue)).coerceAtLeast(0L)
                }
            }
            if (remainingCount == cues.size) return
            val kept = ArrayList<SubtitleCueEvent>(remainingCount)
            for (i in cues.indices) {
                val cue = cues[i]
                if (dropFlags[i]) {
                    seenKeys.remove(CueKey(cue.startUs, cue.endUs, cue.spans))
                } else {
                    kept += cue
                }
            }
            cues.clear()
            cues.addAll(kept)
            totalCueChars = remainingChars
        }
    }

    /** 定义本自定义渲染器接管的文本字幕 MIME 集合及单次读取上限。 */
    internal companion object {
        private const val MAX_READS_PER_LOOP = 16
        val SUPPORTED_TEXT_MIMES =
            setOf(
                MimeTypes.TEXT_SSA,
                MimeTypes.APPLICATION_SUBRIP,
                MimeTypes.TEXT_VTT,
                MimeTypes.APPLICATION_MP4VTT,
                MimeTypes.APPLICATION_TX3G,
            )
    }
}
