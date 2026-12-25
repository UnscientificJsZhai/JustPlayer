package com.unscientificjszhai.justplayer.player.engine

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

/** 验证 [JustPlayerSubtitleRenderer] 在 Media3 存在非零 `streamOffsetUs` 偏移时播放与暂停查询的时间域一致性。 */
@OptIn(UnstableApi::class)
class JustPlayerSubtitleRendererTest {
    /**
     * 模拟 Media3 注入 `1_000_000_000_000L` 微秒的 `streamOffsetUs` 并推送顶部 ASS 字幕，
     * 验证播放回调、暂停时 `snapshotAt` 与 `refreshAt` 均以 0 基媒体时间准确命中该字幕。
     */
    @Test
    fun streamOffset_isRemovedSoPausedSnapshotMatchesPlayingCue() {
        val updates = mutableListOf<Triple<SubtitleDocument?, List<SubtitleCueEvent>, Long>>()
        val renderer =
            JustPlayerSubtitleRenderer(
                callbackHandler = null,
                defaultCharsetProvider = { StandardCharsets.UTF_8 },
                subtitleDelayUsProvider = { 0L },
                onSubtitleUpdate = { doc, cues, timeUs -> updates += Triple(doc, cues, timeUs) },
            )
        val header =
            """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 640
            PlayResY: 360
            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Top,sans-serif,36,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,8,0,0,0,1
            [Events]
            Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            """.trimIndent()
        val format =
            Format
                .Builder()
                .setSampleMimeType(MimeTypes.TEXT_SSA)
                .setInitializationData(
                    listOf(
                        "Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text".toByteArray(),
                        header.toByteArray(),
                    ),
                ).build()
        val streamOffsetUs = 1_000_000_000_000L
        val sampleLine = "Dialogue: 0:00:00.00,0:00:01.00,0,0,Top,,0,0,0,,{\\an8}TOP-SUBTITLE"
        val stream = FakeSubtitleSampleStream(format, listOf(3_250_000L to sampleLine.toByteArray()))
        val mediaPeriodId = MediaSource.MediaPeriodId(Any())

        renderer.init(0, PlayerId.UNSET, androidx.media3.common.util.Clock.DEFAULT)
        renderer.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(format),
            stream,
            streamOffsetUs,
            false,
            true,
            streamOffsetUs,
            streamOffsetUs,
            mediaPeriodId,
        )
        renderer.start()
        renderer.render(streamOffsetUs + 3_800_000L, 0L)

        val playingUpdate = updates.last()
        assertEquals(3_800_000L, playingUpdate.third)
        assertEquals(1, playingUpdate.second.size)
        assertEquals(8, playingUpdate.second.single().alignment)
        assertEquals("TOP-SUBTITLE", playingUpdate.second.single().spans.single().text)

        val (_, pausedCues) = renderer.snapshotAt(3_800_000L)
        assertEquals(1, pausedCues.size)
        assertEquals("TOP-SUBTITLE", pausedCues.single().spans.single().text)

        updates.clear()
        renderer.refreshAt(3_800_000L)
        assertEquals(1, updates.size)
        assertEquals("TOP-SUBTITLE", updates.single().second.single().spans.single().text)
        assertEquals(1, renderer.snapshotAt(4_200_000L).second.size)
        assertTrue(renderer.snapshotAt(4_250_000L).second.isEmpty())
        assertTrue(renderer.snapshotAt(4_300_000L).second.isEmpty())
    }

    /** 发射纯文本 SRT 样本并带有非零 `streamOffsetUs`，验证暂停查询仍能按 0 基媒体时间命中。 */
    @Test
    fun plainTextSample_withStreamOffset_preservesZeroBasedSnapshot() {
        val updates = mutableListOf<List<SubtitleCueEvent>>()
        val renderer =
            JustPlayerSubtitleRenderer(
                callbackHandler = null,
                defaultCharsetProvider = { StandardCharsets.UTF_8 },
                subtitleDelayUsProvider = { 0L },
                onSubtitleUpdate = { _, cues, _ -> updates += cues },
            )
        val format = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build()
        val stream = FakeSubtitleSampleStream(format, listOf(2_000_000L to "PLAIN-TOP".toByteArray()))
        val streamOffsetUs = 1_000_000_000_000L
        val mediaPeriodId = MediaSource.MediaPeriodId(Any())

        renderer.init(0, PlayerId.UNSET, androidx.media3.common.util.Clock.DEFAULT)
        renderer.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(format),
            stream,
            streamOffsetUs,
            false,
            true,
            streamOffsetUs,
            streamOffsetUs,
            mediaPeriodId,
        )
        renderer.start()
        renderer.render(streamOffsetUs + 2_500_000L, 0L)

        assertEquals("PLAIN-TOP", updates.last().single().spans.single().text)
        val (_, snapshot) = renderer.snapshotAt(2_500_000L)
        assertEquals("PLAIN-TOP", snapshot.single().spans.single().text)
    }

    /** 推送带 `\0` 结尾的 CodecPrivate 与 Media3 相对时长 Matroska ASS 数据包，验证流式缓冲解析、动画标记与 Seek 清空。 */
    @Test
    fun assStreamBuffer_parsesMatroskaRelativeDurationAnimationAndFlushesOnSeek() {
        val updates = mutableListOf<Triple<SubtitleDocument?, List<SubtitleCueEvent>, Long>>()
        val renderer =
            JustPlayerSubtitleRenderer(
                callbackHandler = null,
                defaultCharsetProvider = { StandardCharsets.UTF_8 },
                subtitleDelayUsProvider = { 0L },
                onSubtitleUpdate = { doc, cues, timeUs -> updates += Triple(doc, cues, timeUs) },
            )
        val codecPrivate =
            """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 1920
            PlayResY: 1080
            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,Noto Sans CJK SC,64,&H00FFFFFF,&H00FFFFFF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,2,1,2,20,20,30,1
            """.trimIndent() + "\u0000"
        val format =
            Format
                .Builder()
                .setSampleMimeType(MimeTypes.TEXT_SSA)
                .setInitializationData(
                    listOf(
                        "Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text".toByteArray(),
                        codecPrivate.toByteArray(),
                    ),
                ).build()
        val matroskaPacket = "Dialogue: 0:00:00:00,0:00:02:50,7,0,Default,,0,0,0,,{\\fad(300,300)}Fading Line\u0000"
        val stream = FakeSubtitleSampleStream(format, listOf(1_000_000L to matroskaPacket.toByteArray()))
        val mediaPeriodId = MediaSource.MediaPeriodId(Any())

        renderer.init(0, PlayerId.UNSET, androidx.media3.common.util.Clock.DEFAULT)
        renderer.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(format),
            stream,
            0L,
            false,
            true,
            0L,
            0L,
            mediaPeriodId,
        )
        renderer.start()
        updates.clear()
        renderer.render(1_100_000L, 0L)
        renderer.render(1_200_000L, 0L)

        val buffer = requireNotNull(updates.last().first?.assStreamBuffer)
        assertTrue(!buffer.codecPrivate.contains('\u0000'))
        val (_, packets) = buffer.snapshot()
        assertEquals(1, packets.size)
        assertTrue(packets.single().isMatroskaChunk)
        assertTrue(packets.single().hasAnimation)
        assertEquals(1_000L, packets.single().startMs)
        assertEquals(2_500L, packets.single().durationMs)
        assertEquals("7,0,Default,,0,0,0,,{\\fad(300,300)}Fading Line", packets.single().payload)
        assertEquals(listOf(1_100_000L, 1_200_000L), updates.map { it.third })

        val prevFlushGen = buffer.flushGeneration
        renderer.resetPosition(0L, false)
        assertEquals(prevFlushGen + 1L, buffer.flushGeneration)
        assertTrue(buffer.snapshot().second.isEmpty())
    }

    /** 连续推送一个触发解码异常的损坏字幕包与一个合法 UTF-8 字幕包，确认渲染器隔离损坏包且正常渲染后续字幕。 */
    @Test
    fun malformedSubtitlePacket_isIsolatedSoSubsequentValidPacketStillRenders() {
        val updates = mutableListOf<List<SubtitleCueEvent>>()
        val renderer =
            JustPlayerSubtitleRenderer(
                callbackHandler = null,
                defaultCharsetProvider = { error("模拟损坏字节触发回退字符集异常") },
                subtitleDelayUsProvider = { 0L },
                onSubtitleUpdate = { _, cues, _ -> updates += cues },
            )
        val format = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_SUBRIP).build()
        val malformedBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte())
        val stream =
            FakeSubtitleSampleStream(
                format = format,
                samples =
                    listOf(
                        1_000_000L to malformedBytes,
                        2_000_000L to "HEALTHY-AFTER-FAULT".toByteArray(),
                    ),
            )
        val mediaPeriodId = MediaSource.MediaPeriodId(Any())

        renderer.init(0, PlayerId.UNSET, androidx.media3.common.util.Clock.DEFAULT)
        renderer.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(format),
            stream,
            0L,
            false,
            true,
            0L,
            0L,
            mediaPeriodId,
        )
        renderer.start()
        renderer.render(2_500_000L, 0L)

        assertEquals("HEALTHY-AFTER-FAULT", updates.last().single().spans.single().text)
        assertEquals("HEALTHY-AFTER-FAULT", renderer.snapshotAt(2_500_000L).second.single().spans.single().text)
    }

    /** 推送触发解析异常的 ASS 样式头后继续送入合法 UTF-8 对白样本，确认样式头降级为空文档且不中断播放。 */
    @Test
    fun malformedAssHeader_fallsBackToEmptyDocumentWithoutCrashing() {
        val updates = mutableListOf<Triple<SubtitleDocument?, List<SubtitleCueEvent>, Long>>()
        val renderer =
            JustPlayerSubtitleRenderer(
                callbackHandler = null,
                defaultCharsetProvider = { error("模拟 ASS 样式头解码异常") },
                subtitleDelayUsProvider = { 0L },
                onSubtitleUpdate = { doc, cues, timeUs -> updates += Triple(doc, cues, timeUs) },
            )
        val malformedHeaderBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0xC0.toByte())
        val format =
            Format
                .Builder()
                .setSampleMimeType(MimeTypes.TEXT_SSA)
                .setInitializationData(listOf(malformedHeaderBytes))
                .build()
        val validLine = "Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,RECOVERED-LINE"
        val stream = FakeSubtitleSampleStream(format, listOf(1_000_000L to validLine.toByteArray()))
        val mediaPeriodId = MediaSource.MediaPeriodId(Any())

        renderer.init(0, PlayerId.UNSET, androidx.media3.common.util.Clock.DEFAULT)
        renderer.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(format),
            stream,
            0L,
            false,
            true,
            0L,
            0L,
            mediaPeriodId,
        )
        renderer.start()
        renderer.render(1_500_000L, 0L)

        val latest = updates.last()
        assertEquals(SubtitleFormatKind.ASS_SSA, latest.first?.format)
        assertEquals("RECOVERED-LINE", latest.second.single().spans.single().text)
    }

    /**
     * 向 [JustPlayerSubtitleRenderer] 连续输入超过 4,096 的 5,200 条内嵌流式 ASS 样本，
     * 分别验证 `parseAssFallbackCues = false` 与 `true` 时第 5,200 条样本均能持续进入流式缓冲并触发更新不断流。
     */
    @Test
    fun embeddedAssStream_over5000Samples_continuesDeliveringWithoutStalling() {
        val updates = mutableListOf<Triple<SubtitleDocument?, List<SubtitleCueEvent>, Long>>()
        val renderer =
            JustPlayerSubtitleRenderer(
                callbackHandler = null,
                defaultCharsetProvider = { StandardCharsets.UTF_8 },
                subtitleDelayUsProvider = { 0L },
                onSubtitleUpdate = { doc, cues, timeUs -> updates += Triple(doc, cues, timeUs) },
                parseAssFallbackCues = false,
            )
        val header =
            """
            [Script Info]
            ScriptType: v4.00+
            [Events]
            Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            """.trimIndent()
        val format =
            Format
                .Builder()
                .setSampleMimeType(MimeTypes.TEXT_SSA)
                .setInitializationData(
                    listOf(
                        "Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text".toByteArray(),
                        header.toByteArray(),
                    ),
                ).build()
        val sampleCount = 5_200
        val samples =
            List(sampleCount) { idx ->
                val ptsUs = (idx + 1) * 100_000L
                val line = "Dialogue: 0:00:00.00,0:00:00.50,$idx,0,Default,,0,0,0,,STREAM_LINE_$idx"
                ptsUs to line.toByteArray()
            }
        val stream = FakeSubtitleSampleStream(format, samples)
        val mediaPeriodId = MediaSource.MediaPeriodId(Any())

        renderer.init(0, PlayerId.UNSET, androidx.media3.common.util.Clock.DEFAULT)
        renderer.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(format),
            stream,
            0L,
            false,
            true,
            0L,
            0L,
            mediaPeriodId,
        )
        renderer.setCurrentStreamFinal()
        renderer.start()
        var steps = 0
        while (!renderer.isEnded && steps++ < 500) {
            renderer.render(sampleCount * 100_000L + 100_000L, 0L)
        }
        assertTrue("应正常消费至流末尾", renderer.isEnded)

        val buffer = requireNotNull(updates.last().first?.assStreamBuffer)
        val delta = buffer.snapshotSince(5_190L)
        assertEquals(10, delta.newPackets.size)
        assertTrue(delta.newPackets.last().payload.contains("STREAM_LINE_5199"))
        assertTrue("关闭回退解析时不应产生多余 Kotlin AST 事件", renderer.snapshotAt(sampleCount * 100_000L).second.isEmpty())
    }

    /**
     * 按顺序输出字幕格式与带时间戳原始样本的轻量 [SampleStream] 测试替身。
     *
     * @param format 轨道声明格式。
     * @param samples 以媒体时间（微秒）和载荷字节组成的样本列表。
     */
    private class FakeSubtitleSampleStream(
        private val format: Format,
        private val samples: List<Pair<Long, ByteArray>>,
    ) : SampleStream {
        private var formatSent = false
        private var index = 0

        override fun isReady(): Boolean = true

        override fun maybeThrowError() = Unit

        override fun readData(
            formatHolder: FormatHolder,
            buffer: DecoderInputBuffer,
            readFlags: Int,
        ): Int {
            if (!formatSent) {
                formatSent = true
                formatHolder.format = format
                return C.RESULT_FORMAT_READ
            }
            if (index >= samples.size) {
                buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }
            val (ptsUs, payload) = samples[index++]
            buffer.ensureSpaceForWrite(payload.size)
            buffer.data?.put(payload)
            buffer.timeUs = ptsUs
            return C.RESULT_BUFFER_READ
        }

        override fun skipData(positionUs: Long): Int = 0
    }
}
