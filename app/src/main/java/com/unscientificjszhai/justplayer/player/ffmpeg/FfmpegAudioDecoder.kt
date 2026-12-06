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
private const val OUTPUT_PCM_BUFFER_BYTES = 128 * 1024
private const val VORBIS_PACKET_COUNT_HEADER = 0x02
private const val VORBIS_MAX_LACING_BYTE = 255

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
 * 将任意支持的编码格式统一解码重采样为交错 16-bit PCM，供下游均衡器与音量增益处理器消费。
 *
 * @param format 当前音频轨道格式与编解码初始化数据。
 */
@OptIn(UnstableApi::class)
internal class FfmpegAudioDecoder(
    format: Format,
) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, FfmpegDecoderException>(
        arrayOfNulls(INPUT_BUFFER_COUNT),
        arrayOfNulls(OUTPUT_BUFFER_COUNT),
    ) {
    private val codecName: String =
        FfmpegLibrary.audioCodecName(format.sampleMimeType)
            ?: throw FfmpegDecoderException("不支持的 FFmpeg 音频格式：${format.sampleMimeType}")
    private val extraData: ByteArray? = buildAudioExtraData(format.sampleMimeType, format.initializationData)
    private var nativeHandle: Long = 0L
    private val formatInfo = IntArray(2)

    /** 解码器确认后的输出采样率，单位为 Hz。 */
    @Volatile
    var sampleRate: Int = format.sampleRate.takeIf { it != Format.NO_VALUE && it > 0 } ?: 48_000
        private set

    /** 解码器确认后的输出声道数。 */
    @Volatile
    var channelCount: Int = format.channelCount.takeIf { it != Format.NO_VALUE && it > 0 } ?: 2
        private set

    /** 统一输出的 PCM 采样编码格式。 */
    val encoding: Int = C.ENCODING_PCM_16BIT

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
            )
        if (handle == 0L) {
            throw FfmpegDecoderException("无法初始化 FFmpeg 音频解码器：$codecName")
        }
        nativeHandle = handle
        setInitialInputBufferSize(INITIAL_INPUT_BUFFER_SIZE)
    }

    override fun getName(): String = "JustPlayerFfmpegAudio-$codecName"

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
        val outData = outputBuffer.init(inputBuffer.timeUs, OUTPUT_PCM_BUFFER_BYTES)
        val written =
            FfmpegLibrary.decodeAudio(
                handle = handle,
                inputBuffer = if (inputSize > 0) data else null,
                inputSize = inputSize,
                outputBuffer = outData,
                outputCapacity = OUTPUT_PCM_BUFFER_BYTES,
                outFormatInfo = formatInfo,
            )
        if (written < 0) {
            // 坏包或切轨残包跳过当前输出，避免中断整个媒体会话
            outData.position(0)
            outData.limit(0)
            outputBuffer.shouldBeSkipped = true
            return null
        }
        if (formatInfo[0] > 0) sampleRate = formatInfo[0]
        if (formatInfo[1] > 0) channelCount = formatInfo[1]
        outData.position(0)
        outData.limit(written)
        if (written == 0) outputBuffer.shouldBeSkipped = true
        return null
    }

    override fun release() {
        super.release()
        val handle = nativeHandle
        nativeHandle = 0L
        if (handle != 0L) {
            FfmpegLibrary.releaseAudioDecoder(handle)
        }
    }

    /** 根据不同音频编码格式拼装 FFmpeg 期望的 extradata 字节布局。 */
    internal companion object {
        internal fun buildAudioExtraData(
            mimeType: String?,
            initializationData: List<ByteArray>,
        ): ByteArray? {
            if (initializationData.isEmpty()) return null
            return when (mimeType) {
                MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_OPUS, MimeTypes.AUDIO_ALAC, MimeTypes.AUDIO_FLAC -> {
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
            val header2 = initializationData[1]
            // 构造最小合法 Vorbis 注释头，按 Xiph lacing 打包三个头部包
            val commentHeader =
                byteArrayOf(
                    0x03,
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
            val stream = ByteArrayOutputStream(header0.size + commentHeader.size + header2.size + 16)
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
