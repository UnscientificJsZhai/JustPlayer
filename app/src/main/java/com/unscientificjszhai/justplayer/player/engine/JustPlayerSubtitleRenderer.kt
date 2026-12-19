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
import java.nio.charset.Charset
import java.util.concurrent.CopyOnWriteArrayList

private const val DEFAULT_PLAIN_CUE_DURATION_US = 5_000_000L
private const val ASS_ANIMATION_BUCKET_US = 20_000L
private const val MICROS_PER_MILLISECOND = 1_000L
private const val MAX_CACHED_CUES = 4_096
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
 */
@OptIn(UnstableApi::class)
internal class JustPlayerSubtitleRenderer(
    private val callbackHandler: Handler?,
    private val defaultCharsetProvider: () -> Charset,
    private val subtitleDelayUsProvider: () -> Long,
    private val onSubtitleUpdate: (SubtitleDocument?, List<SubtitleCueEvent>, Long) -> Unit,
) : BaseRenderer(C.TRACK_TYPE_TEXT) {
    private val inputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private val cachedCues = CopyOnWriteArrayList<SubtitleCueEvent>()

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
        cachedCues.clear()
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
        if (!inputStreamEnded) {
            drainInputPackets()
        }
        val mediaPositionUs = toMediaTimeUs(positionUs)
        val sampleTimeUs = mediaPositionUs - subtitleDelayUsProvider()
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
        val active =
            cachedCues
                .filter { sampleTimeUs in it.startUs until it.endUs }
                .sortedWith(compareBy<SubtitleCueEvent> { it.layer }.thenBy { it.readOrder })
        return header to active
    }

    /** 在字幕延迟或样式变更时，按指定媒体时间强制重推一次内嵌字幕快照。 */
    fun refreshAt(positionUs: Long) {
        val sampleTimeUs = positionUs - subtitleDelayUsProvider()
        publishIfChanged(sampleTimeUs, force = true)
    }

    @Suppress("TooGenericExceptionCaught") // 隔离损坏字幕样式头触发的任意解析异常，防止中断音视频播放。
    private fun applyFormat(format: Format) {
        cachedCues.clear()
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
            trimCacheIfNeeded()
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
            val cue = SubtitleParser.parseAssSampleLine(header, line, startUs, fallbackEndUs, sampleOrder++) ?: continue
            addCueDeduplicated(cue)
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
                addCueDeduplicated(adjusted)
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
        addCueDeduplicated(cue)
    }

    private fun addCueDeduplicated(cue: SubtitleCueEvent) {
        val exists =
            cachedCues.any { existing ->
                existing.startUs == cue.startUs &&
                    existing.endUs == cue.endUs &&
                    existing.spans == cue.spans
            }
        if (!exists) {
            cachedCues.add(cue)
        }
    }

    private fun trimCacheIfNeeded() {
        while (cachedCues.size > MAX_CACHED_CUES) {
            cachedCues.removeAt(0)
        }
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
        cachedCues.clear()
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
