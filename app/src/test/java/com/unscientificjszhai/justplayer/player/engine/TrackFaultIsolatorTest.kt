package com.unscientificjszhai.justplayer.player.engine

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.text.Cue
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.Subtitle
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.media3.extractor.text.SubtitleParser as Media3SubtitleParser

/**
 * 验证 [TrackFaultIsolator]、[SafeSubtitleParser] 与 [orderContainerExtractors] 的多流故障隔离行为。
 */
@OptIn(UnstableApi::class)
class TrackFaultIsolatorTest {
    /** 系统音频渲染器发生可恢复解码异常时，一级降级应优先切换至 FFmpeg 音频软解且暂不拉黑当前音轨。 */
    @Test
    fun audioError_fromSystemRenderer_triggersL1FfmpegFallbackFirst() {
        val isolator = TrackFaultIsolator()

        val recovery =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = false,
                alreadyPreferFfmpegAudio = false,
                ffmpegAvailable = true,
                currentTrackId = "audio/1",
                candidateTrackIds = listOf("audio/1", "audio/2"),
            )

        assertEquals(TrackFaultRecovery.FallbackAudioToFfmpeg, recovery)
        assertTrue(isolator.audioFallbackToFfmpeg)
        assertFalse(isolator.audioDisabledByFault)
        assertTrue(isolator.failedAudioTrackIds.isEmpty())
    }

    /** 多音轨场景连续注入故障时，应严格按 L1（切 FFmpeg）-> L2（切健康音轨）-> L3（静音保画面）递进并有界终止。 */
    @Test
    fun audioError_escalatesAcrossAllThreeLevelsAndStopsBounded() {
        val isolator = TrackFaultIsolator()
        val candidates = listOf("audio/1", "audio/2")

        val step1 =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
                isFfmpegRenderer = false,
                alreadyPreferFfmpegAudio = false,
                ffmpegAvailable = true,
                currentTrackId = "audio/1",
                candidateTrackIds = candidates,
            )
        assertEquals(TrackFaultRecovery.FallbackAudioToFfmpeg, step1)

        val step2 =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = true,
                alreadyPreferFfmpegAudio = true,
                ffmpegAvailable = true,
                currentTrackId = "audio/1",
                candidateTrackIds = candidates,
            )
        assertEquals(TrackFaultRecovery.SwitchAudioTrack("audio/2"), step2)
        assertEquals(setOf("audio/1"), isolator.failedAudioTrackIds)
        assertFalse(isolator.audioDisabledByFault)

        val step3 =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = true,
                alreadyPreferFfmpegAudio = true,
                ffmpegAvailable = true,
                currentTrackId = "audio/2",
                candidateTrackIds = candidates,
            )
        assertEquals(TrackFaultRecovery.DisableAudioTrack, step3)
        assertEquals(setOf("audio/1", "audio/2"), isolator.failedAudioTrackIds)
        assertTrue(isolator.audioDisabledByFault)

        val step4 =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = true,
                alreadyPreferFfmpegAudio = true,
                ffmpegAvailable = true,
                currentTrackId = "audio/2",
                candidateTrackIds = candidates,
            )
        assertNull(step4)
    }

    /** 已处于优先 FFmpeg 音频或 FFmpeg 不可用时，故障音轨应跳过 L1 直接拉黑并切换至下一条健康音轨。 */
    @Test
    fun audioError_whenFfmpegAlreadyPreferredOrUnavailable_skipsDirectlyToNextHealthyTrack() {
        val isolator = TrackFaultIsolator()

        val recovery =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = false,
                alreadyPreferFfmpegAudio = false,
                ffmpegAvailable = false,
                currentTrackId = "audio/1",
                candidateTrackIds = listOf("audio/1", "audio/2"),
            )

        assertEquals(TrackFaultRecovery.SwitchAudioTrack("audio/2"), recovery)
        assertFalse(isolator.audioFallbackToFfmpeg)
        assertEquals(setOf("audio/1"), isolator.failedAudioTrackIds)
    }

    /** 纯音频模式下全部音轨均解码失败且不允许静音保画面时，应返回空以向调用方上报失败而非播放无声空白。 */
    @Test
    fun audioError_whenAudioOnlyAndAllTracksExhausted_returnsNullInsteadOfMuting() {
        val isolator = TrackFaultIsolator()

        val recovery =
            isolator.onAudioRendererError(
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                isFfmpegRenderer = true,
                alreadyPreferFfmpegAudio = true,
                ffmpegAvailable = true,
                currentTrackId = "audio/1",
                candidateTrackIds = listOf("audio/1"),
                canMuteAudio = false,
            )

        assertNull(recovery)
        assertFalse(isolator.audioDisabledByFault)
        assertEquals(setOf("audio/1"), isolator.failedAudioTrackIds)
    }

    /** 字幕渲染器异常应拉黑故障字幕轨并立即禁用内嵌字幕；重复异常返回空，手动切新字幕轨后允许再次隔离。 */
    @Test
    fun subtitleError_isolatesFaultyTrackWithoutLoopAndAllowsRecoveryOnNewTrack() {
        val isolator = TrackFaultIsolator()

        assertEquals(TrackFaultRecovery.DisableSubtitleTrack, isolator.onSubtitleRendererError("spu/1"))
        assertTrue(isolator.subtitlesDisabledByFault)
        assertEquals(setOf("spu/1"), isolator.failedSubtitleTrackIds)
        assertNull(isolator.onSubtitleRendererError("spu/1"))
        assertNull(isolator.onSubtitleRendererError(null))

        isolator.onUserSelectedSubtitle("spu/2")
        assertFalse(isolator.subtitlesDisabledByFault)

        assertEquals(TrackFaultRecovery.DisableSubtitleTrack, isolator.onSubtitleRendererError("spu/2"))
        assertEquals(setOf("spu/1", "spu/2"), isolator.failedSubtitleTrackIds)
    }

    /** 多视频轨容器在当前轨解码耗尽后应切换至下一健康视频轨，且仅硬件优先模式要求重置视频软解退避标记。 */
    @Test
    fun videoError_switchesToNextHealthyTrackAndResetsFallbackOnlyInHardwarePreferMode() {
        val isolator = TrackFaultIsolator()
        val tracks = listOf("video/1", "video/2", "video/3")

        val hwSwitch = isolator.onVideoRendererError("video/1", tracks, VideoDecodeMode.HARDWARE_PREFER)
        assertEquals(TrackFaultRecovery.SwitchVideoTrack("video/2", resetVideoFallback = true), hwSwitch)

        val swSwitch = isolator.onVideoRendererError("video/2", tracks, VideoDecodeMode.SOFTWARE_ONLY)
        assertEquals(TrackFaultRecovery.SwitchVideoTrack("video/3", resetVideoFallback = false), swSwitch)

        assertNull(isolator.onVideoRendererError("video/3", tracks, VideoDecodeMode.HARDWARE_PREFER))
        assertEquals(setOf("video/1", "video/2", "video/3"), isolator.failedVideoTrackIds)
    }

    /** 容器解析异常仅在 FFmpeg 可用且匹配容器错误码时触发一次兜底切换，第二次调用返回空防止死循环。 */
    @Test
    fun containerParseError_triggersOneShotFfmpegExtractorFallbackOnlyForSupportedErrors() {
        val isolator = TrackFaultIsolator()

        assertNull(isolator.onContainerParseError(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, ffmpegAvailable = true))
        assertNull(isolator.onContainerParseError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, ffmpegAvailable = false))
        assertFalse(isolator.preferFfmpegExtractor)

        assertEquals(
            TrackFaultRecovery.FallbackToFfmpegExtractor,
            isolator.onContainerParseError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, ffmpegAvailable = true),
        )
        assertTrue(isolator.preferFfmpegExtractor)
        assertNull(isolator.onContainerParseError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, ffmpegAvailable = true))
    }

    /** 用户手动切换有效音轨应解除静音锁定，调用 `reset()` 应彻底清空所有黑名单与会话回退标记。 */
    @Test
    fun userSelectionAndReset_clearDisabledLocksAndAllSessionFaultState() {
        val isolator = TrackFaultIsolator()
        isolator.onAudioRendererError(
            errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            isFfmpegRenderer = false,
            alreadyPreferFfmpegAudio = false,
            ffmpegAvailable = true,
            currentTrackId = "audio/1",
            candidateTrackIds = listOf("audio/1"),
        )
        isolator.onAudioRendererError(
            errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            isFfmpegRenderer = true,
            alreadyPreferFfmpegAudio = true,
            ffmpegAvailable = true,
            currentTrackId = "audio/1",
            candidateTrackIds = listOf("audio/1"),
        )
        isolator.onSubtitleRendererError("spu/1")
        isolator.onVideoRendererError("video/1", listOf("video/1", "video/2"), VideoDecodeMode.HARDWARE_PREFER)
        isolator.onContainerParseError(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, ffmpegAvailable = true)

        isolator.onUserSelectedAudio("-1")
        assertTrue(isolator.audioDisabledByFault)
        isolator.onUserSelectedAudio("audio/ext/1")
        assertFalse(isolator.audioDisabledByFault)

        isolator.reset()
        assertFalse(isolator.audioFallbackToFfmpeg)
        assertFalse(isolator.audioDisabledByFault)
        assertFalse(isolator.subtitlesDisabledByFault)
        assertFalse(isolator.preferFfmpegExtractor)
        assertTrue(isolator.failedAudioTrackIds.isEmpty())
        assertTrue(isolator.failedVideoTrackIds.isEmpty())
        assertTrue(isolator.failedSubtitleTrackIds.isEmpty())
    }

    /** 验证 [orderContainerExtractors] 默认将 FFmpeg 提取器置末，开启兜底后置于首位且保留其余提取器顺序。 */
    @Test
    fun orderContainerExtractors_placesFfmpegLastByDefaultAndFirstWhenPreferred() {
        val defaultA = StubExtractor("default-a")
        val defaultB = StubExtractor("default-b")
        val ffmpeg = StubExtractor("ffmpeg")

        val normalOrder = orderContainerExtractors(arrayOf(defaultA, defaultB), ffmpeg, preferFfmpegExtractor = false)
        assertEquals(3, normalOrder.size)
        assertSame(defaultA, normalOrder[0])
        assertSame(defaultB, normalOrder[1])
        assertSame(ffmpeg, normalOrder[2])

        val fallbackOrder = orderContainerExtractors(arrayOf(defaultA, defaultB), ffmpeg, preferFfmpegExtractor = true)
        assertEquals(3, fallbackOrder.size)
        assertSame(ffmpeg, fallbackOrder[0])
        assertSame(defaultA, fallbackOrder[1])
        assertSame(defaultB, fallbackOrder[2])
    }

    /** 验证 [SafeSubtitleParser] 拦截损坏字幕样本抛出的异常，同时正常透传后续合法样本的解析结果。 */
    @Test
    fun safeSubtitleParser_swallowsMalformedSampleExceptionsAndPreservesHealthyCues() {
        val received = mutableListOf<CuesWithTiming>()
        val faultyThenValidDelegate = FaultyThenValidSubtitleParser()
        val factory = createFaultTolerantSubtitleParserFactory(StubSubtitleParserFactory(faultyThenValidDelegate))

        val assFormat = Format.Builder().setSampleMimeType(MimeTypes.TEXT_SSA).build()
        val pgsFormat = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_PGS).build()
        assertFalse(factory.supportsFormat(assFormat))
        assertTrue(factory.supportsFormat(pgsFormat))

        val parser = factory.create(pgsFormat)
        parser.parse(
            "BAD".toByteArray(),
            Media3SubtitleParser.OutputOptions.allCues(),
        ) { cue -> received += cue }
        parser.parse(
            "OK".toByteArray(),
            Media3SubtitleParser.OutputOptions.allCues(),
        ) { cue -> received += cue }

        assertEquals(1, received.size)
        assertEquals("OK", received.single().cues.single().text.toString())

        val legacyOnError = parser.parseToLegacySubtitle("BAD".toByteArray(), 0, 3)
        assertEquals(0, legacyOnError.eventTimeCount)
        assertTrue(legacyOnError.getCues(0L).isEmpty())
    }

    /**
     * 用于验证提取器排序顺序的无状态空实现替身。
     *
     * @param tag 调试标识名称。
     */
    private class StubExtractor(
        private val tag: String,
    ) : Extractor {
        override fun sniff(input: ExtractorInput): Boolean = false

        override fun init(output: ExtractorOutput) = Unit

        override fun read(
            input: ExtractorInput,
            seekPosition: PositionHolder,
        ): Int = Extractor.RESULT_END_OF_INPUT

        override fun seek(
            position: Long,
            timeUs: Long,
        ) = Unit

        override fun release() = Unit

        override fun toString(): String = tag
    }

    /**
     * 遇到 `"BAD"` 载荷时抛出运行时异常、遇到其他载荷时正常输出字幕事件的可控解析器替身。
     */
    private class FaultyThenValidSubtitleParser : Media3SubtitleParser {
        override fun parse(
            data: ByteArray,
            offset: Int,
            length: Int,
            outputOptions: Media3SubtitleParser.OutputOptions,
            output: Consumer<CuesWithTiming>,
        ) {
            val payload = String(data, offset, length, Charsets.UTF_8)
            if (payload == "BAD") error("模拟畸形图形字幕包解析崩溃")
            output.accept(CuesWithTiming(listOf(Cue.Builder().setText(payload).build()), 0L, 1_000_000L))
        }

        override fun parseToLegacySubtitle(
            data: ByteArray,
            offset: Int,
            length: Int,
        ): Subtitle {
            val payload = String(data, offset, length, Charsets.UTF_8)
            if (payload == "BAD") error("模拟兼容图形字幕解析崩溃")
            return object : Subtitle {
                override fun getNextEventTimeIndex(timeUs: Long): Int = C.INDEX_UNSET

                override fun getEventTimeCount(): Int = 1

                override fun getEventTime(index: Int): Long = 0L

                override fun getCues(timeUs: Long): List<Cue> = listOf(Cue.Builder().setText(payload).build())
            }
        }

        override fun getCueReplacementBehavior(): Int = Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE
    }

    /**
     * 仅声明支持图形字幕并将创建请求转发给注入解析器替身的轻量工厂。
     *
     * @param parser 待返回的测试解析器实例。
     */
    private class StubSubtitleParserFactory(
        private val parser: Media3SubtitleParser,
    ) : Media3SubtitleParser.Factory {
        override fun supportsFormat(format: Format): Boolean =
            format.sampleMimeType == MimeTypes.APPLICATION_PGS || format.sampleMimeType == MimeTypes.TEXT_SSA

        override fun getCueReplacementBehavior(format: Format): Int = Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE

        override fun create(format: Format): Media3SubtitleParser = parser
    }
}
