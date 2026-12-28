package com.unscientificjszhai.justplayer.player.ffmpeg

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import java.io.IOException
import java.util.Locale
import kotlin.math.abs

private const val PROBE_BUFFER_BYTES = 32 * 1024
private const val MAX_INLINE_SKIP_BYTES = 32 * 1024L
private const val DEMUXER_INFO_SIZE = 2
private const val IDX_INFO_DURATION_US = 0
private const val IDX_INFO_STREAM_COUNT = 1
private const val TRACK_INT_INFO_SIZE = 18
private const val TRACK_FLOAT_INFO_SIZE = 1
private const val PACKET_META_SIZE = 5
private const val TRACK_TYPE_VIDEO = 1
private const val TRACK_TYPE_AUDIO = 2
private const val TRACK_TYPE_TEXT = 3
private const val IDX_TRACK_TYPE = 0
private const val IDX_WIDTH = 1
private const val IDX_HEIGHT = 2
private const val IDX_ROTATION = 3
private const val IDX_SAMPLE_RATE = 4
private const val IDX_CHANNELS = 5
private const val IDX_PCM_CODE = 6
private const val IDX_SAR_NUM = 7
private const val IDX_SAR_DEN = 8
private const val IDX_BIT_RATE = 9
private const val IDX_PROFILE = 10
private const val IDX_LEVEL = 11
private const val IDX_CONSTRAINT_OR_TIER = 12
private const val IDX_LUMA_BITDEPTH = 13
private const val IDX_CHROMA_BITDEPTH = 14
private const val IDX_COLOR_SPACE = 15
private const val IDX_COLOR_RANGE = 16
private const val IDX_COLOR_TRANSFER = 17
private const val IDX_FPS = 0
private const val AV_PROFILE_UNKNOWN = -99
private const val AV_LEVEL_UNKNOWN = -99
private const val COLOR_SPACE_BT709 = 1
private const val COLOR_SPACE_BT601 = 2
private const val COLOR_SPACE_BT2020 = 3
private const val COLOR_RANGE_LIMITED = 1
private const val COLOR_RANGE_FULL = 2
private const val COLOR_TRANSFER_SDR = 1
private const val COLOR_TRANSFER_ST2084 = 2
private const val COLOR_TRANSFER_HLG = 3
private const val COLOR_TRANSFER_LINEAR = 4
private const val COLOR_TRANSFER_SRGB = 5
private const val COLOR_TRANSFER_GAMMA_2_2 = 6
private const val H264_CONSTRAINED_FLAG = 1 shl 9
private const val H264_CONSTRAINED_COMPATIBILITY = 0x40
private const val DEFAULT_H264_LEVEL = 40
private const val DEFAULT_HEVC_LEVEL = 93
private const val HEVC_PROFILE_COMPAT_MAX_BIT = 31
private const val DEFAULT_VP9_LEVEL = 10
private const val DEFAULT_VIDEO_BITDEPTH = 8
private const val MAX_VALID_BITDEPTH = 16
private const val AAC_PROFILE_MAIN = 0
private const val AAC_PROFILE_LOW = 1
private const val AAC_PROFILE_SSR = 2
private const val AAC_PROFILE_LTP = 3
private const val AAC_PROFILE_HE = 4
private const val AAC_PROFILE_LD = 22
private const val AAC_PROFILE_HE_V2 = 28
private const val AAC_PROFILE_ELD = 38
private const val AAC_PROFILE_USAC = 41
private const val AAC_PROFILE_MPEG2_LOW = 128
private const val AAC_PROFILE_MPEG2_HE = 131
private const val HEX_BYTE_MASK = 0xFF
private const val AV1_LEVEL_MASK = 0x1F
private const val BYTE_VALUE_MAX = 99
private const val HDR_STATIC_INFO_BYTES = 25
private const val IDX_META_STREAM = 0
private const val IDX_META_PTS_US = 1
private const val IDX_META_KEYFRAME = 2
private const val IDX_META_DURATION_US = 4
private const val MICROS_PER_CENTISECOND = 10_000L
private const val CENTISECONDS_PER_SECOND = 100L
private const val SECONDS_PER_MINUTE = 60L
private const val MINUTES_PER_HOUR = 60L
private const val SECONDS_PER_HOUR = SECONDS_PER_MINUTE * MINUTES_PER_HOUR
private const val DEFAULT_ASS_PACKET_DURATION_US = 5_000_000L
private val SSA_DIALOGUE_FORMAT_BYTES =
    "Format: Start, End, ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text".toByteArray(Charsets.UTF_8)
private const val STREAM_EOF = -1L
private const val WHENCE_SET = 0
private const val WHENCE_CUR = 1
private const val WHENCE_END = 2
private const val WHENCE_SIZE = 3
private const val PCM_CODE_U8 = 1
private const val PCM_CODE_S16LE = 2
private const val PCM_CODE_S16BE = 3
private const val PCM_CODE_S24LE = 4
private const val PCM_CODE_S24BE = 5
private const val PCM_CODE_S32LE = 6
private const val PCM_CODE_S32BE = 7
private const val PCM_CODE_F32LE = 8

/**
 * 供 `libavformat` 自定义 `AVIOContext` 通过 JNI 回调读写和定位字节流的桥接接口。
 */
internal interface FfmpegAvioCallback {
    /**
     * 读取不超过 [length] 字节到 [buffer] 起始位置。
     *
     * @param buffer 接收数据的字节数组。
     * @param length 本次最多读取的字节数。
     * @return 实际读取字节数；到达流尾或读取失败时返回 `<= 0`。
     */
    fun read(
        buffer: ByteArray,
        length: Int,
    ): Int

    /**
     * 按原生桥接约定的 `whence`（0=SET、1=CUR、2=END、3=SIZE）定位字节流。
     *
     * @param offset 目标偏移量。
     * @param whence 定位基准枚举值。
     * @return 定位后的绝对字节位置或总长度；不支持定位时返回 `-1L`。
     */
    fun seek(
        offset: Long,
        whence: Int,
    ): Long
}

/**
 * 基于纯 LGPL-2.1 `libavformat` 实现的 Media3 容器兜底解复用器。
 *
 * 在 `ExtractorsFactory` 中排在 Media3 默认提取器之后，仅在内置提取器均未识别容器
 * （例如 MXF、ASF/WMV 等）时接管解复用。常规顺序读包直连当前 [ExtractorInput] 以保持
 * Media3 加载回压，头部远距探测与随机定位按需通过 [dataSourceFactory] 辅助读取。
 *
 * @param dataSourceFactory 辅助随机读取所用的数据源工厂（本地 `pread` 或局域网回环 HTTP）。
 * @param streamUri 当前媒体流的 URI。
 * @param exactSeekable 底层流是否支持精确随机定位。
 * @param fileNameHint 供容器格式探测参考的文件名提示。
 */
@OptIn(UnstableApi::class)
internal class FfmpegContainerExtractor(
    private val dataSourceFactory: DataSource.Factory,
    private val streamUri: Uri,
    private val exactSeekable: Boolean,
    private val fileNameHint: String?,
) : Extractor {
    private val avioBridge = FfmpegAvioBridge(dataSourceFactory, streamUri, exactSeekable)
    private val packetMeta = LongArray(PACKET_META_SIZE)
    private val trackOutputs = linkedMapOf<Int, TrackOutput>()
    private val trackMimes = linkedMapOf<Int, String>()

    private var extractorOutput: ExtractorOutput? = null
    private var demuxerHandle: Long = 0L
    private var pendingSeekTimeUs: Long = C.TIME_UNSET

    override fun sniff(input: ExtractorInput): Boolean {
        if (!FfmpegLibrary.isAvailable()) return false
        val buffer = ByteArray(PROBE_BUFFER_BYTES)
        var total = 0
        try {
            while (total < buffer.size) {
                val read = input.peek(buffer, total, buffer.size - total)
                if (read == C.RESULT_END_OF_INPUT || read <= 0) break
                total += read
            }
        } finally {
            input.resetPeekPosition()
        }
        if (total <= 0) return false
        val probeSlice = if (total == buffer.size) buffer else buffer.copyOf(total)
        return FfmpegLibrary.probeContainer(probeSlice, fileNameHint) != null
    }

    override fun init(output: ExtractorOutput) {
        extractorOutput = output
    }

    override fun seek(
        position: Long,
        timeUs: Long,
    ) {
        if (demuxerHandle != 0L && exactSeekable) {
            pendingSeekTimeUs = timeUs.coerceAtLeast(0L)
        }
    }

    override fun read(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int {
        avioBridge.attachInput(input)
        return try {
            val needAlign = prepareDemuxerAndSeek(input)
            if (needAlign) {
                avioBridge.closeAux()
                seekPosition.position = avioBridge.logicalPosition
                Extractor.RESULT_SEEK
            } else {
                readNextSample()
            }
        } finally {
            avioBridge.detachInput()
        }
    }

    override fun release() {
        if (demuxerHandle != 0L) {
            FfmpegLibrary.releaseDemuxer(demuxerHandle)
            demuxerHandle = 0L
        }
        avioBridge.closeAux()
        trackOutputs.clear()
        trackMimes.clear()
    }

    private fun prepareDemuxerAndSeek(input: ExtractorInput): Boolean {
        var moved = false
        if (demuxerHandle == 0L) {
            openDemuxer()
            moved = true
        }
        if (pendingSeekTimeUs != C.TIME_UNSET) {
            val targetUs = pendingSeekTimeUs
            pendingSeekTimeUs = C.TIME_UNSET
            FfmpegLibrary.seekDemuxer(demuxerHandle, targetUs)
            moved = true
        }
        return moved && shouldAlignExtractorInput(input)
    }

    private fun shouldAlignExtractorInput(input: ExtractorInput): Boolean =
        exactSeekable &&
            abs(avioBridge.logicalPosition - input.position) > MAX_INLINE_SKIP_BYTES &&
            (avioBridge.knownLength <= 0L || avioBridge.logicalPosition < avioBridge.knownLength)

    private fun readNextSample(): Int {
        val payload = FfmpegLibrary.readDemuxerPacket(demuxerHandle, packetMeta)
        val streamIndex = packetMeta[IDX_META_STREAM]
        if (streamIndex == STREAM_EOF) return Extractor.RESULT_END_OF_INPUT
        val streamIdx = streamIndex.toInt()
        val trackOutput = trackOutputs[streamIdx]
        if (trackOutput != null && payload != null && payload.isNotEmpty()) {
            val ptsUs = packetMeta[IDX_META_PTS_US]
            val flags = if (packetMeta[IDX_META_KEYFRAME] != 0L) C.BUFFER_FLAG_KEY_FRAME else 0
            val data =
                if (trackMimes[streamIdx] == MimeTypes.TEXT_SSA) {
                    wrapAssStreamPacket(payload, packetMeta[IDX_META_DURATION_US])
                } else {
                    payload
                }
            trackOutput.sampleData(ParsableByteArray(data), data.size)
            trackOutput.sampleMetadata(ptsUs, flags, data.size, 0, null)
        }
        return Extractor.RESULT_CONTINUE
    }

    private fun openDemuxer() {
        val output = extractorOutput ?: throw IOException("未初始化 ExtractorOutput")
        val handle = FfmpegLibrary.createDemuxer(avioBridge, exactSeekable, fileNameHint)
        if (handle == 0L) throw IOException("FFmpeg 无法解复用媒体容器")
        demuxerHandle = handle
        val info = LongArray(DEMUXER_INFO_SIZE)
        val formatName = FfmpegLibrary.getDemuxerInfo(handle, info)
        val containerMime = mapFormatNameToContainerMime(formatName)
        val durationUs = info[IDX_INFO_DURATION_US]
        val trackCount = info[IDX_INFO_STREAM_COUNT].toInt().coerceAtLeast(0)
        val intInfo = IntArray(TRACK_INT_INFO_SIZE)
        val frameRate = FloatArray(TRACK_FLOAT_INFO_SIZE)
        for (index in 0 until trackCount) {
            registerStreamTrack(handle, output, index, containerMime, intInfo, frameRate)
        }
        if (trackOutputs.isEmpty()) {
            release()
            throw IOException("媒体容器中不包含可解码的音视频轨道")
        }
        output.endTracks()
        val resolvedDurationUs = if (durationUs > 0L) durationUs else C.TIME_UNSET
        output.seekMap(
            if (exactSeekable && resolvedDurationUs != C.TIME_UNSET) {
                FfmpegSeekMap(resolvedDurationUs)
            } else {
                SeekMap.Unseekable(resolvedDurationUs)
            },
        )
    }

    @Suppress("LongParameterList") // 传递单条流注册所需的复用数组与容器上下文，避免循环内分配对象。
    private fun registerStreamTrack(
        handle: Long,
        output: ExtractorOutput,
        index: Int,
        containerMime: String,
        intInfo: IntArray,
        frameRate: FloatArray,
    ) {
        val sampleMime = FfmpegLibrary.getDemuxerTrackMeta(handle, index, intInfo, frameRate) ?: return
        val trackType =
            when (intInfo[IDX_TRACK_TYPE]) {
                TRACK_TYPE_VIDEO -> C.TRACK_TYPE_VIDEO
                TRACK_TYPE_AUDIO -> C.TRACK_TYPE_AUDIO
                TRACK_TYPE_TEXT -> C.TRACK_TYPE_TEXT
                else -> return
            }
        val language = FfmpegLibrary.getDemuxerTrackLanguage(handle, index)?.takeIf(String::isNotBlank)
        val extraData = FfmpegLibrary.getDemuxerTrackExtraData(handle, index)
        val hdrStaticInfo =
            if (trackType == C.TRACK_TYPE_VIDEO) {
                FfmpegLibrary.getDemuxerTrackHdrStaticInfo(handle, index)
            } else {
                null
            }
        val format =
            buildTrackFormat(
                streamIndex = index,
                containerMime = containerMime,
                sampleMime = sampleMime,
                language = language,
                intInfo = intInfo,
                fps = frameRate[IDX_FPS],
                extraData = extraData,
                hdrStaticInfo = hdrStaticInfo,
            )
        val trackOutput = output.track(index, trackType)
        trackOutput.format(format)
        trackOutputs[index] = trackOutput
        trackMimes[index] = sampleMime
    }

    @Suppress("LongParameterList") // 聚合单条轨道从 JNI 解出的标量元数据、静态 HDR 描述与初始化载荷。
    private fun buildTrackFormat(
        streamIndex: Int,
        containerMime: String,
        sampleMime: String,
        language: String?,
        intInfo: IntArray,
        fps: Float,
        extraData: ByteArray?,
        hdrStaticInfo: ByteArray?,
    ): Format {
        val builder =
            Format
                .Builder()
                .setId(streamIndex.toString())
                .setContainerMimeType(containerMime)
                .setSampleMimeType(sampleMime)
        if (language != null) builder.setLanguage(language)
        if (intInfo[IDX_BIT_RATE] > 0) builder.setAverageBitrate(intInfo[IDX_BIT_RATE])
        if (extraData != null && extraData.isNotEmpty()) {
            if (sampleMime == MimeTypes.TEXT_SSA) {
                builder.setInitializationData(listOf(SSA_DIALOGUE_FORMAT_BYTES, extraData))
            } else {
                builder.setInitializationData(listOf(extraData))
            }
        }
        when (intInfo[IDX_TRACK_TYPE]) {
            TRACK_TYPE_VIDEO -> applyVideoTrackMetadata(builder, sampleMime, intInfo, fps, hdrStaticInfo)
            TRACK_TYPE_AUDIO -> applyAudioTrackMetadata(builder, sampleMime, intInfo)
        }
        return builder.build()
    }

    private fun applyVideoTrackMetadata(
        builder: Format.Builder,
        sampleMime: String,
        intInfo: IntArray,
        fps: Float,
        hdrStaticInfo: ByteArray?,
    ) {
        if (intInfo[IDX_WIDTH] > 0) builder.setWidth(intInfo[IDX_WIDTH])
        if (intInfo[IDX_HEIGHT] > 0) builder.setHeight(intInfo[IDX_HEIGHT])
        if (intInfo[IDX_ROTATION] != 0) builder.setRotationDegrees(intInfo[IDX_ROTATION])
        if (fps > 0f) builder.setFrameRate(fps)
        val sarNum = intInfo[IDX_SAR_NUM]
        val sarDen = intInfo[IDX_SAR_DEN]
        if (sarNum > 0 && sarDen > 0) {
            builder.setPixelWidthHeightRatio(sarNum.toFloat() / sarDen.toFloat())
        }
        val codecs =
            buildVideoCodecsString(
                sampleMime = sampleMime,
                profile = intInfo[IDX_PROFILE],
                level = intInfo[IDX_LEVEL],
                constraintOrTier = intInfo[IDX_CONSTRAINT_OR_TIER],
                lumaBitdepth = intInfo[IDX_LUMA_BITDEPTH],
            )
        if (codecs != null) builder.setCodecs(codecs)
        val colorInfo =
            buildVideoColorInfo(
                colorSpaceCode = intInfo[IDX_COLOR_SPACE],
                colorRangeCode = intInfo[IDX_COLOR_RANGE],
                colorTransferCode = intInfo[IDX_COLOR_TRANSFER],
                lumaBitdepth = intInfo[IDX_LUMA_BITDEPTH],
                chromaBitdepth = intInfo[IDX_CHROMA_BITDEPTH],
                hdrStaticInfo = hdrStaticInfo,
            )
        if (colorInfo != null) builder.setColorInfo(colorInfo)
    }

    private fun applyAudioTrackMetadata(
        builder: Format.Builder,
        sampleMime: String,
        intInfo: IntArray,
    ) {
        if (intInfo[IDX_SAMPLE_RATE] > 0) builder.setSampleRate(intInfo[IDX_SAMPLE_RATE])
        if (intInfo[IDX_CHANNELS] > 0) builder.setChannelCount(intInfo[IDX_CHANNELS])
        val pcmEncoding = mapPcmCodeToEncoding(intInfo[IDX_PCM_CODE])
        if (pcmEncoding != C.ENCODING_INVALID) builder.setPcmEncoding(pcmEncoding)
        val codecs = buildAudioCodecsString(sampleMime, intInfo[IDX_PROFILE])
        if (codecs != null) builder.setCodecs(codecs)
    }

    private fun wrapAssStreamPacket(
        payload: ByteArray,
        durationUs: Long,
    ): ByteArray {
        val text = String(payload, Charsets.UTF_8).trimStart()
        if (text.startsWith("Dialogue:", ignoreCase = true)) return payload
        val effectiveDurationUs = if (durationUs > 0L) durationUs else DEFAULT_ASS_PACKET_DURATION_US
        val prefix = "Dialogue: 0:00:00:00,${formatAssDuration(effectiveDurationUs)},".toByteArray(Charsets.UTF_8)
        return prefix + payload
    }

    private fun formatAssDuration(durationUs: Long): String {
        val centis = (durationUs.coerceAtLeast(MICROS_PER_CENTISECOND) + MICROS_PER_CENTISECOND / 2) / MICROS_PER_CENTISECOND
        val totalSeconds = centis / CENTISECONDS_PER_SECOND
        return String.format(
            Locale.ROOT,
            "%d:%02d:%02d:%02d",
            totalSeconds / SECONDS_PER_HOUR,
            totalSeconds / SECONDS_PER_MINUTE % MINUTES_PER_HOUR,
            totalSeconds % SECONDS_PER_MINUTE,
            centis % CENTISECONDS_PER_SECOND,
        )
    }

    private fun mapPcmCodeToEncoding(code: Int): Int =
        when (code) {
            PCM_CODE_U8 -> C.ENCODING_PCM_8BIT
            PCM_CODE_S16LE -> C.ENCODING_PCM_16BIT
            PCM_CODE_S16BE -> C.ENCODING_PCM_16BIT_BIG_ENDIAN
            PCM_CODE_S24LE -> C.ENCODING_PCM_24BIT
            PCM_CODE_S24BE -> C.ENCODING_PCM_24BIT_BIG_ENDIAN
            PCM_CODE_S32LE -> C.ENCODING_PCM_32BIT
            PCM_CODE_S32BE -> C.ENCODING_PCM_32BIT_BIG_ENDIAN
            PCM_CODE_F32LE -> C.ENCODING_PCM_FLOAT
            else -> C.ENCODING_INVALID
        }

    private fun mapFormatNameToContainerMime(formatName: String?): String {
        val lower = formatName.orEmpty().lowercase(Locale.ROOT)
        if (lower.contains("matroska")) {
            val isWebmHint = fileNameHint.orEmpty().lowercase(Locale.ROOT).endsWith(".webm")
            return if (isWebmHint) "video/webm" else "video/x-matroska"
        }
        return FORMAT_NAME_PREFIXES.firstOrNull { (token, _) -> lower.contains(token) }?.second
            ?: "application/octet-stream"
    }

    /**
     * 为支持定位的 `libavformat` 解复用会话提供按时间定位的 [SeekMap] 实现。
     *
     * @param durationUs 媒体总时长，单位微秒。
     */
    private class FfmpegSeekMap(
        private val durationUs: Long,
    ) : SeekMap {
        override fun isSeekable(): Boolean = true

        override fun getDurationUs(): Long = durationUs

        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            val clamped = timeUs.coerceIn(0L, durationUs)
            return SeekMap.SeekPoints(SeekPoint(clamped, 0L))
        }
    }

    /**
     * 在主 [ExtractorInput] 顺序读取与辅助 [DataSource] 随机读取之间自动切换的 AVIO 桥接器。
     *
     * @param dataSourceFactory 创建辅助随机数据源的工厂。
     * @param streamUri 目标媒体 URI。
     * @param exactSeekable 是否允许随机定位与辅助读取。
     */
    private class FfmpegAvioBridge(
        private val dataSourceFactory: DataSource.Factory,
        private val streamUri: Uri,
        private val exactSeekable: Boolean,
    ) : FfmpegAvioCallback {
        private var currentInput: ExtractorInput? = null
        private var auxDataSource: DataSource? = null
        private var auxPosition: Long = -1L

        var knownLength: Long = C.LENGTH_UNSET.toLong()
            private set

        var logicalPosition: Long = 0L
            private set

        fun attachInput(input: ExtractorInput) {
            currentInput = input
            if (input.length != C.LENGTH_UNSET.toLong() && input.length > 0L) {
                knownLength = input.length
            }
        }

        fun detachInput() {
            currentInput = null
        }

        fun closeAux() {
            val aux = auxDataSource.also { auxDataSource = null }
            auxPosition = -1L
            if (aux != null) {
                runCatching { aux.close() }
            }
        }

        override fun read(
            buffer: ByteArray,
            length: Int,
        ): Int {
            if (length <= 0) return 0
            val input = currentInput
            if (input != null && canReadFromExtractorInput(input)) {
                closeAux()
                return readFromExtractorInput(input, buffer, length)
            }
            if (!exactSeekable) return 0
            return readFromAuxSource(buffer, length)
        }

        override fun seek(
            offset: Long,
            whence: Int,
        ): Long {
            if (whence == WHENCE_SIZE) {
                return if (knownLength > 0L) knownLength else -1L
            }
            if (!exactSeekable) return -1L
            val target =
                when (whence) {
                    WHENCE_SET -> offset
                    WHENCE_CUR -> logicalPosition + offset
                    WHENCE_END -> if (knownLength >= 0L) knownLength + offset else return -1L
                    else -> return -1L
                }
            val maxPosition = if (knownLength >= 0L) knownLength else Long.MAX_VALUE
            if (target !in 0L..maxPosition) return -1L
            logicalPosition = target
            return target
        }

        private fun canReadFromExtractorInput(input: ExtractorInput): Boolean {
            val delta = logicalPosition - input.position
            return delta in 0L..MAX_INLINE_SKIP_BYTES
        }

        private fun readFromExtractorInput(
            input: ExtractorInput,
            buffer: ByteArray,
            length: Int,
        ): Int {
            try {
                while (input.position < logicalPosition) {
                    val toSkip = (logicalPosition - input.position).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val skipped = input.skip(toSkip)
                    if (skipped == C.RESULT_END_OF_INPUT || skipped <= 0) return 0
                }
                val read = input.read(buffer, 0, length)
                if (read == C.RESULT_END_OF_INPUT || read <= 0) return 0
                logicalPosition += read
                return read
            } catch (_: IOException) {
                return 0
            }
        }

        private fun readFromAuxSource(
            buffer: ByteArray,
            length: Int,
        ): Int {
            try {
                if (auxDataSource == null || auxPosition != logicalPosition) {
                    closeAux()
                    val source = dataSourceFactory.createDataSource()
                    val spec =
                        DataSpec
                            .Builder()
                            .setUri(streamUri)
                            .setPosition(logicalPosition)
                            .build()
                    val opened = source.open(spec)
                    if (knownLength == C.LENGTH_UNSET.toLong() && opened != C.LENGTH_UNSET.toLong()) {
                        knownLength = logicalPosition + opened
                    }
                    auxDataSource = source
                    auxPosition = logicalPosition
                }
                val read = checkNotNull(auxDataSource).read(buffer, 0, length)
                if (read == C.RESULT_END_OF_INPUT || read <= 0) return 0
                auxPosition += read
                logicalPosition += read
                return read
            } catch (_: IOException) {
                closeAux()
                return 0
            }
        }
    }

    /** 提供 FFmpeg 容器短名到标准 MIME 类型的静态映射表与轨道元数据格式化工具。 */
    internal companion object {
        /** JNI 色彩空间约定编码：ITU-R BT.709。 */
        internal const val JNI_COLOR_SPACE_BT709 = COLOR_SPACE_BT709

        /** JNI 色彩空间约定编码：ITU-R BT.601。 */
        internal const val JNI_COLOR_SPACE_BT601 = COLOR_SPACE_BT601

        /** JNI 色彩空间约定编码：ITU-R BT.2020。 */
        internal const val JNI_COLOR_SPACE_BT2020 = COLOR_SPACE_BT2020

        /** JNI 色彩范围约定编码：Limited Range。 */
        internal const val JNI_COLOR_RANGE_LIMITED = COLOR_RANGE_LIMITED

        /** JNI 色彩范围约定编码：Full Range。 */
        internal const val JNI_COLOR_RANGE_FULL = COLOR_RANGE_FULL

        /** JNI 传递特性约定编码：SDR。 */
        internal const val JNI_COLOR_TRANSFER_SDR = COLOR_TRANSFER_SDR

        /** JNI 传递特性约定编码：PQ (SMPTE ST.2084)。 */
        internal const val JNI_COLOR_TRANSFER_ST2084 = COLOR_TRANSFER_ST2084

        /** JNI 传递特性约定编码：HLG (ARIB STD-B67)。 */
        internal const val JNI_COLOR_TRANSFER_HLG = COLOR_TRANSFER_HLG

        /** JNI 传递特性约定编码：线性光。 */
        internal const val JNI_COLOR_TRANSFER_LINEAR = COLOR_TRANSFER_LINEAR

        /** JNI 传递特性约定编码：sRGB。 */
        internal const val JNI_COLOR_TRANSFER_SRGB = COLOR_TRANSFER_SRGB

        /** JNI 传递特性约定编码：Gamma 2.2。 */
        internal const val JNI_COLOR_TRANSFER_GAMMA_2_2 = COLOR_TRANSFER_GAMMA_2_2

        private val FORMAT_NAME_PREFIXES =
            listOf(
                "mxf" to "application/mxf",
                "asf" to "video/x-ms-asf",
                "avi" to "video/x-msvideo",
                "flv" to "video/x-flv",
                "webm" to "video/webm",
                "matroska" to "video/x-matroska",
                "mpegts" to "video/mp2t",
                "mpeg" to "video/mp2p",
                "ogg" to "application/ogg",
                "wav" to "audio/wav",
                "mov" to "video/mp4",
                "mp4" to "video/mp4",
            )

        /**
         * 将 FFmpeg 提供的视频档次、级别与像素位深格式化为 RFC 6381 `Format.codecs` 字符串。
         *
         * @param sampleMime 视频轨道的 MIME 类型。
         * @param profile FFmpeg `AV_PROFILE_*` 或从配置盒解析出的档次编号，未知为 `-99`。
         * @param level FFmpeg 级别编号，未知为 `-99`。
         * @param constraintOrTier H.264 约束字节，或 HEVC/AV1 的层级标志（0=Main，1=High），未知为 `-1`。
         * @param lumaBitdepth 亮度通道位深（如 8/10/12），未知为 `<= 0`。
         * @return 标准化 RFC 6381 `codecs` 字符串；无法确定有效档次时返回空。
         */
        internal fun buildVideoCodecsString(
            sampleMime: String,
            profile: Int,
            level: Int,
            constraintOrTier: Int = -1,
            lumaBitdepth: Int = -1,
        ): String? {
            if (profile == AV_PROFILE_UNKNOWN || profile < 0) return null
            val bitdepth = lumaBitdepth.takeIf { it in DEFAULT_VIDEO_BITDEPTH..MAX_VALID_BITDEPTH } ?: DEFAULT_VIDEO_BITDEPTH
            return when (sampleMime) {
                MimeTypes.VIDEO_H264 -> formatH264Codecs(profile, level, constraintOrTier)
                MimeTypes.VIDEO_H265 -> formatHevcCodecs(profile, level, constraintOrTier)
                MimeTypes.VIDEO_AV1 -> formatAv1Codecs(profile, level, constraintOrTier, bitdepth)
                MimeTypes.VIDEO_VP9 -> formatVp9Codecs(profile, level, bitdepth)
                else -> null
            }
        }

        /**
         * 将 FFmpeg 提供的音频档次格式化为标准 `Format.codecs` 字符串（如 AAC `mp4a.40.2`）。
         *
         * @param sampleMime 音频轨道的 MIME 类型。
         * @param profile FFmpeg `AV_PROFILE_*` 编号，未知为 `-99`。
         * @return 标准化 `codecs` 字符串；不适用或未知时返回空。
         */
        internal fun buildAudioCodecsString(
            sampleMime: String,
            profile: Int,
        ): String? {
            if (sampleMime != MimeTypes.AUDIO_AAC || profile == AV_PROFILE_UNKNOWN || profile < 0) {
                return null
            }
            val aot =
                when (profile) {
                    AAC_PROFILE_MAIN -> 1
                    AAC_PROFILE_LOW, AAC_PROFILE_MPEG2_LOW -> 2
                    AAC_PROFILE_SSR -> 3
                    AAC_PROFILE_LTP -> 4
                    AAC_PROFILE_HE, AAC_PROFILE_MPEG2_HE -> 5
                    AAC_PROFILE_LD -> 23
                    AAC_PROFILE_HE_V2 -> 29
                    AAC_PROFILE_ELD -> 39
                    AAC_PROFILE_USAC -> 42
                    else -> return null
                }
            return "mp4a.40.$aot"
        }

        /**
         * 将 JNI 解出的色彩空间、色彩范围、传递函数、位深与 CTA-861.3 静态 HDR 元数据组装为 Media3 [ColorInfo]。
         *
         * @param colorSpaceCode JNI 色彩空间约定编码。
         * @param colorRangeCode JNI 色彩范围约定编码。
         * @param colorTransferCode JNI 光电传递特性约定编码。
         * @param lumaBitdepth 亮度通道位深，未知为 `<= 0`。
         * @param chromaBitdepth 色度通道位深，未知为 `<= 0`。
         * @param hdrStaticInfo CTA-861.3 Type 1 的 25 字节静态 HDR 元数据，可为空。
         * @return 至少包含一项有效色彩或位深信息时返回 [ColorInfo]，全部未知时返回空。
         */
        @Suppress("LongParameterList") // 聚合单个 ColorInfo 的全部六个标准属性，保持无对象装箱。
        internal fun buildVideoColorInfo(
            colorSpaceCode: Int,
            colorRangeCode: Int,
            colorTransferCode: Int,
            lumaBitdepth: Int,
            chromaBitdepth: Int,
            hdrStaticInfo: ByteArray? = null,
        ): ColorInfo? {
            val colorSpace =
                when (colorSpaceCode) {
                    COLOR_SPACE_BT709 -> C.COLOR_SPACE_BT709
                    COLOR_SPACE_BT601 -> C.COLOR_SPACE_BT601
                    COLOR_SPACE_BT2020 -> C.COLOR_SPACE_BT2020
                    else -> Format.NO_VALUE
                }
            val colorRange =
                when (colorRangeCode) {
                    COLOR_RANGE_LIMITED -> C.COLOR_RANGE_LIMITED
                    COLOR_RANGE_FULL -> C.COLOR_RANGE_FULL
                    else -> Format.NO_VALUE
                }
            val colorTransfer =
                when (colorTransferCode) {
                    COLOR_TRANSFER_SDR -> C.COLOR_TRANSFER_SDR
                    COLOR_TRANSFER_ST2084 -> C.COLOR_TRANSFER_ST2084
                    COLOR_TRANSFER_HLG -> C.COLOR_TRANSFER_HLG
                    COLOR_TRANSFER_LINEAR -> C.COLOR_TRANSFER_LINEAR
                    COLOR_TRANSFER_SRGB -> C.COLOR_TRANSFER_SRGB
                    COLOR_TRANSFER_GAMMA_2_2 -> C.COLOR_TRANSFER_GAMMA_2_2
                    else -> Format.NO_VALUE
                }
            val resolvedLuma = lumaBitdepth.takeIf { it in DEFAULT_VIDEO_BITDEPTH..MAX_VALID_BITDEPTH } ?: Format.NO_VALUE
            val resolvedChroma =
                chromaBitdepth.takeIf { it in DEFAULT_VIDEO_BITDEPTH..MAX_VALID_BITDEPTH }
                    ?: resolvedLuma
            val validHdrStatic = hdrStaticInfo?.takeIf { it.size == HDR_STATIC_INFO_BYTES }
            val hasAnyField =
                colorSpace != Format.NO_VALUE ||
                    colorRange != Format.NO_VALUE ||
                    colorTransfer != Format.NO_VALUE ||
                    resolvedLuma != Format.NO_VALUE ||
                    validHdrStatic != null
            if (!hasAnyField) return null
            return ColorInfo
                .Builder()
                .setColorSpace(colorSpace)
                .setColorRange(colorRange)
                .setColorTransfer(colorTransfer)
                .setLumaBitdepth(resolvedLuma)
                .setChromaBitdepth(resolvedChroma)
                .setHdrStaticInfo(validHdrStatic)
                .build()
        }

        private fun formatH264Codecs(
            profile: Int,
            level: Int,
            constraintOrTier: Int,
        ): String {
            val profileIdc = profile and HEX_BYTE_MASK
            val constraints =
                when {
                    constraintOrTier >= 0 -> constraintOrTier and HEX_BYTE_MASK
                    (profile and H264_CONSTRAINED_FLAG) != 0 -> H264_CONSTRAINED_COMPATIBILITY
                    else -> 0
                }
            val resolvedLevel =
                if (level != AV_LEVEL_UNKNOWN && level > 0) {
                    level and HEX_BYTE_MASK
                } else {
                    DEFAULT_H264_LEVEL
                }
            return String.format(Locale.ROOT, "avc1.%02X%02X%02X", profileIdc, constraints, resolvedLevel)
        }

        private fun formatHevcCodecs(
            profile: Int,
            level: Int,
            constraintOrTier: Int,
        ): String {
            val compatHex =
                if (profile in 0..HEVC_PROFILE_COMPAT_MAX_BIT) {
                    String.format(Locale.ROOT, "%X", 1 shl profile)
                } else {
                    "0"
                }
            val tierChar = if (constraintOrTier == 1) 'H' else 'L'
            val resolvedLevel = if (level != AV_LEVEL_UNKNOWN && level > 0) level else DEFAULT_HEVC_LEVEL
            return "hvc1.$profile.$compatHex.$tierChar$resolvedLevel.90"
        }

        private fun formatAv1Codecs(
            profile: Int,
            level: Int,
            constraintOrTier: Int,
            bitdepth: Int,
        ): String {
            val tierChar = if (constraintOrTier == 1) 'H' else 'M'
            val resolvedLevel = if (level != AV_LEVEL_UNKNOWN && level >= 0) level and AV1_LEVEL_MASK else 0
            return String.format(Locale.ROOT, "av01.%d.%02d%c.%02d", profile, resolvedLevel, tierChar, bitdepth)
        }

        private fun formatVp9Codecs(
            profile: Int,
            level: Int,
            bitdepth: Int,
        ): String {
            val resolvedLevel =
                if (level != AV_LEVEL_UNKNOWN && level > 0) {
                    level.coerceAtMost(BYTE_VALUE_MAX)
                } else {
                    DEFAULT_VP9_LEVEL
                }
            return String.format(Locale.ROOT, "vp09.%02d.%02d.%02d", profile, resolvedLevel, bitdepth)
        }
    }
}
