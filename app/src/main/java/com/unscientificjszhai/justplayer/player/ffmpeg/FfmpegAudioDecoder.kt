package com.unscientificjszhai.justplayer.player.ffmpeg

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import java.io.ByteArrayOutputStream

private const val INPUT_BUFFER_COUNT = 16
private const val OUTPUT_BUFFER_COUNT = 16
private const val INITIAL_INPUT_BUFFER_SIZE = 16 * 1024
private const val FORMAT_INFO_FIELD_COUNT = 3
private const val FORMAT_INFO_ENCODING_UNSET = -1
private const val DEFAULT_AUDIO_SAMPLE_RATE = 48_000
private const val DEFAULT_STEREO_CHANNELS = 2
private const val MAX_PASSTHROUGH_CHANNELS = 8
private const val VORBIS_PACKET_COUNT_HEADER = 0x02
private const val VORBIS_COMMENT_HEADER_TYPE: Byte = 0x03
private const val VORBIS_THREE_HEADER_COUNT = 3
private const val VORBIS_MAX_LACING_BYTE = 255
private const val VORBIS_HEADER_PADDING_BYTES = 16

/**
 * 表示 FFmpeg 音视频软解管线在初始化或解码期间发生的异常。
 *
 * @param message 面向诊断日志的错误描述。
 * @param cause 原始底层异常，可为空。
 */
@OptIn(UnstableApi::class)
internal class FfmpegDecoderException(
    message: String,
    cause: Throwable? = null,
) : DecoderException(message, cause)

/**
 * 使用 FFmpeg `libavcodec` 与 `libswresample` 解码音频包的 Media3 软解器。
 *
 * 优先输出 32-bit Float PCM（不支持时回退 16-bit 整型 PCM），原生侧通过动态缓冲池完整收集单包
 * 解出的全部样本以杜绝超长帧截断，并支持按 ITU-R BS.775 系数将多声道音轨下混为立体声。
 *
 * @param format 当前音频轨道格式与编解码初始化数据。
 * @param outputFloat 是否以 32-bit Float PCM 格式输出重采样结果。
 * @param downmixToStereo 是否在多声道输入时启用 ITU-R BS.775 立体声下混。
 */
@OptIn(UnstableApi::class)
internal class FfmpegAudioDecoder(
    format: Format,
    private val outputFloat: Boolean = false,
    private val downmixToStereo: Boolean = false,
) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, FfmpegDecoderException>(
        arrayOfNulls(INPUT_BUFFER_COUNT),
        arrayOfNulls(OUTPUT_BUFFER_COUNT),
    ) {
    private val codecName: String =
        FfmpegLibrary.audioCodecName(format.sampleMimeType)
            ?: throw FfmpegDecoderException("不支持的 FFmpeg 音频格式：${format.sampleMimeType}")
    private val extraData: ByteArray? = buildAudioExtraData(format.sampleMimeType, format.initializationData)
    private var nativeHandle: Long = 0L
    private val formatInfo = IntArray(FORMAT_INFO_FIELD_COUNT)

    /** 解码器确认后的输出采样率，单位为 Hz。 */
    @Volatile
    var sampleRate: Int = format.sampleRate.takeIf { it != Format.NO_VALUE && it > 0 } ?: DEFAULT_AUDIO_SAMPLE_RATE
        private set

    /** 解码器确认后的输出声道数。 */
    @Volatile
    var channelCount: Int = resolveInitialChannelCount(format.channelCount, downmixToStereo)
        private set

    /** 当前实际输出的 PCM 采样编码格式（`ENCODING_PCM_FLOAT` 或 `ENCODING_PCM_16BIT`）。 */
    @Volatile
    var encoding: Int = if (outputFloat) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_16BIT
        private set

    init {
        if (!FfmpegLibrary.isAvailable()) {
            throw FfmpegDecoderException("FFmpeg 原生库不可用")
        }
        val handle =
            FfmpegLibrary.initAudioDecoder(
                codecName = codecName,
                sampleRate = if (format.sampleRate != Format.NO_VALUE) format.sampleRate else 0,
                channelCount = if (format.channelCount != Format.NO_VALUE) format.channelCount else 0,
                extraData = extraData,
                outputFloat = outputFloat,
                downmixToStereo = downmixToStereo,
            )
        if (handle == 0L) {
            throw FfmpegDecoderException("无法初始化 FFmpeg 音频解码器：$codecName")
        }
        nativeHandle = handle
        setInitialInputBufferSize(INITIAL_INPUT_BUFFER_SIZE)
    }

    override fun getName(): String = formatAudioDecoderName(codecName)

    override fun createInputBuffer(): DecoderInputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)

    override fun createOutputBuffer(): SimpleDecoderOutputBuffer = SimpleDecoderOutputBuffer(::releaseOutputBuffer)

    override fun createUnexpectedDecodeException(error: Throwable): FfmpegDecoderException =
        FfmpegDecoderException("FFmpeg 音频解码发生未预期异常", error)

    override fun decode(
        inputBuffer: DecoderInputBuffer,
        outputBuffer: SimpleDecoderOutputBuffer,
        reset: Boolean,
    ): FfmpegDecoderException? {
        val handle = nativeHandle
        if (handle == 0L) return FfmpegDecoderException("FFmpeg 音频解码器已释放")
        if (reset) FfmpegLibrary.flushAudioDecoder(handle)

        val data = inputBuffer.data
        val inputSize = data?.limit() ?: 0
        if (shouldSkipEmptyAudioInput(inputSize, inputBuffer.isEndOfStream)) {
            skipOutputBuffer(outputBuffer, inputBuffer.timeUs)
            return null
        }

        formatInfo[0] = 0
        formatInfo[1] = 0
        formatInfo[2] = FORMAT_INFO_ENCODING_UNSET
        val totalBytes =
            FfmpegLibrary.decodeAudioPacket(
                handle = handle,
                inputBuffer = if (inputSize > 0) data else null,
                inputSize = inputSize,
                outFormatInfo = formatInfo,
            )
        if (totalBytes <= 0) {
            // 坏包、切轨残包或尚未产出完整帧时跳过本次输出，避免中断播放会话
            if (totalBytes == 0) {
                applyReportedFormatInfo()
            }
            skipOutputBuffer(outputBuffer, inputBuffer.timeUs)
            return null
        }

        applyReportedFormatInfo()
        val outData = outputBuffer.init(inputBuffer.timeUs, totalBytes)
        val copied = FfmpegLibrary.copyDecodedAudio(handle, outData, totalBytes)
        if (copied <= 0) {
            outData.position(0)
            outData.limit(0)
            outputBuffer.shouldBeSkipped = true
        } else {
            outData.position(0)
            outData.limit(copied)
        }
        return null
    }

    private fun skipOutputBuffer(
        outputBuffer: SimpleDecoderOutputBuffer,
        timeUs: Long,
    ) {
        val emptyBuf = outputBuffer.init(timeUs, 0)
        emptyBuf.position(0)
        emptyBuf.limit(0)
        outputBuffer.shouldBeSkipped = true
    }

    private fun applyReportedFormatInfo() {
        if (formatInfo[0] > 0) sampleRate = formatInfo[0]
        if (formatInfo[1] > 0) channelCount = formatInfo[1]
        encoding = resolveReportedPcmEncoding(formatInfo[2], encoding)
    }

    override fun release() {
        super.release()
        val handle = nativeHandle
        nativeHandle = 0L
        if (handle != 0L) {
            FfmpegLibrary.releaseAudioDecoder(handle)
        }
    }

    /** 提供音频解码器命名、声道初始化与不同音频编码 extradata 布局拼装工具。 */
    internal companion object {
        /**
         * 构造面向日志与播放器面板展示的规范化 FFmpeg 音频解码器名称。
         *
         * @param codecName FFmpeg 解码器标识（如 `eac3`、`truehd`、`aac`）。
         * @return 统一格式的展示名称 `FFmpeg (<codecName>)`。
         */
        internal fun formatAudioDecoderName(codecName: String): String = "FFmpeg ($codecName)"

        /**
         * 判断当前输入音频包是否属于非流末尾（non-EOS）的空包，避免误发 `null` 包导致原生解码器永久进入 drain/EOF 状态。
         *
         * @param inputSize 输入缓冲区有效字节数。
         * @param isEndOfStream 当前输入包是否携带流末尾（EOS）标记。
         * @return 为非 EOS 空包且应直接跳过时返回真。
         */
        internal fun shouldSkipEmptyAudioInput(
            inputSize: Int,
            isEndOfStream: Boolean,
        ): Boolean = inputSize <= 0 && !isEndOfStream

        /**
         * 根据原生层回填的浮点标识更新 PCM 采样编码；若本次调用未写入标识（负值哨兵）则保留当前编码不变。
         *
         * @param reportedFloatFlag 原生层回填值（`1` = Float，`0` = 16-bit，负值表示未写入）。
         * @param currentEncoding 当前已确认的 PCM 采样编码。
         * @return 更新后的 PCM 采样编码。
         */
        internal fun resolveReportedPcmEncoding(
            reportedFloatFlag: Int,
            currentEncoding: Int,
        ): Int =
            when {
                reportedFloatFlag < 0 -> currentEncoding
                reportedFloatFlag != 0 -> C.ENCODING_PCM_FLOAT
                else -> C.ENCODING_PCM_16BIT
            }

        /**
         * 根据源音轨声道数与立体声下混开关计算解码器的初始输出声道数。
         *
         * @param sourceChannelCount 轨道声明的源声道数，未知时为 [Format.NO_VALUE]。
         * @param downmixToStereo 是否启用多声道立体声下混。
         * @return 预期的初始输出声道数。
         */
        internal fun resolveInitialChannelCount(
            sourceChannelCount: Int,
            downmixToStereo: Boolean,
        ): Int {
            val resolved = sourceChannelCount.takeIf { it != Format.NO_VALUE && it > 0 } ?: DEFAULT_STEREO_CHANNELS
            return if ((downmixToStereo && resolved > DEFAULT_STEREO_CHANNELS) || resolved > MAX_PASSTHROUGH_CHANNELS) {
                DEFAULT_STEREO_CHANNELS
            } else {
                resolved
            }
        }

        /**
         * 根据不同音频编码格式拼装 FFmpeg 期望的 extradata 字节布局。
         *
         * @param mimeType 音频轨道 MIME 类型。
         * @param initializationData Media3 容器提取器传入的初始化配置段列表。
         * @return 适配 FFmpeg 解码器的 extradata；无需或缺失配置数据时返回空。
         */
        internal fun buildAudioExtraData(
            mimeType: String?,
            initializationData: List<ByteArray>,
        ): ByteArray? {
            if (initializationData.isEmpty()) return null
            return when (mimeType) {
                MimeTypes.AUDIO_AAC,
                MimeTypes.AUDIO_OPUS,
                MimeTypes.AUDIO_ALAC,
                MimeTypes.AUDIO_FLAC,
                -> {
                    initializationData.firstOrNull()
                }

                MimeTypes.AUDIO_VORBIS -> {
                    buildVorbisExtraData(initializationData)
                }

                else -> {
                    if (initializationData.size == 1) {
                        initializationData.first()
                    } else {
                        ByteArrayOutputStream()
                            .apply { initializationData.forEach(::write) }
                            .toByteArray()
                    }
                }
            }
        }

        private fun buildVorbisExtraData(initializationData: List<ByteArray>): ByteArray? {
            if (initializationData.size < 2) return initializationData.firstOrNull()
            val header0 = initializationData[0]
            val commentHeader: ByteArray
            val header2: ByteArray
            if (initializationData.size >= VORBIS_THREE_HEADER_COUNT) {
                commentHeader = initializationData[1]
                header2 = initializationData[2]
            } else {
                // Media3 默认提供 [identification, setup] 两段头，补充最小合法 Vorbis 注释头
                commentHeader =
                    byteArrayOf(
                        VORBIS_COMMENT_HEADER_TYPE,
                        'v'.code.toByte(),
                        'o'.code.toByte(),
                        'r'.code.toByte(),
                        'b'.code.toByte(),
                        'i'.code.toByte(),
                        's'.code.toByte(),
                        0x00,
                        0x00,
                        0x00,
                        0x00,
                        0x00,
                        0x00,
                        0x00,
                        0x00,
                        0x01,
                    )
                header2 = initializationData[1]
            }
            val stream = ByteArrayOutputStream(header0.size + commentHeader.size + header2.size + VORBIS_HEADER_PADDING_BYTES)
            stream.write(VORBIS_PACKET_COUNT_HEADER)
            writeXiphLacing(stream, header0.size)
            writeXiphLacing(stream, commentHeader.size)
            stream.write(header0)
            stream.write(commentHeader)
            stream.write(header2)
            return stream.toByteArray()
        }

        private fun writeXiphLacing(
            out: ByteArrayOutputStream,
            size: Int,
        ) {
            var remaining = size
            while (remaining >= VORBIS_MAX_LACING_BYTE) {
                out.write(VORBIS_MAX_LACING_BYTE)
                remaining -= VORBIS_MAX_LACING_BYTE
            }
            out.write(remaining)
        }
    }
}
