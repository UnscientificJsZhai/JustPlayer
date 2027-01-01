package com.unscientificjszhai.justplayer.player.engine

import android.media.AudioDeviceInfo
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * 宿主全位深线性 PCM 规范化处理器，挂载于 [HostProcessingAudioSink] 前置链最前端（[AudioEffectsProcessor] 之前）。
 *
 * 将 `PCM_8BIT`、`PCM_16BIT_BIG_ENDIAN`、`PCM_24BIT`、`PCM_24BIT_BIG_ENDIAN`、
 * `PCM_32BIT`、`PCM_32BIT_BIG_ENDIAN` 与 `PCM_DOUBLE` 无损高精度规范化为 `ENCODING_PCM_FLOAT`，
 * 使后续 [AudioEffectsProcessor]、[HostStereoDownmixAudioProcessor] 与 [FloatToPcm16BridgeAudioProcessor]
 * 均能统一安全处理，杜绝 24 位等高位深 PCM 触发 `UnhandledAudioFormatException` 导致宿主进程崩溃。
 *
 * 当输入本就是 `ENCODING_PCM_16BIT` 或 `ENCODING_PCM_FLOAT` 时返回 [AudioFormat.NOT_SET] 实现零拷贝透传。
 */
@OptIn(UnstableApi::class)
internal class HostPcmNormalizationAudioProcessor : BaseAudioProcessor() {
    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat =
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_FLOAT,
            -> AudioFormat.NOT_SET

            C.ENCODING_PCM_8BIT,
            C.ENCODING_PCM_16BIT_BIG_ENDIAN,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_24BIT_BIG_ENDIAN,
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_32BIT_BIG_ENDIAN,
            C.ENCODING_PCM_DOUBLE,
            -> AudioFormat(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, C.ENCODING_PCM_FLOAT)

            else -> throw UnhandledAudioFormatException(inputAudioFormat)
        }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val encoding = inputAudioFormat.encoding
        val bytesPerSample = bytesPerSampleFor(encoding)
        val channels = inputAudioFormat.channelCount.coerceAtLeast(1)
        val inFrameBytes = bytesPerSample * channels
        if (bytesPerSample <= 0 || inputBuffer.remaining() < inFrameBytes) return
        val frameCount = inputBuffer.remaining() / inFrameBytes
        val sampleCount = frameCount * channels
        val output = replaceOutputBuffer(sampleCount * Float.SIZE_BYTES)
        when (encoding) {
            C.ENCODING_PCM_8BIT -> convertPcm8ToFloat(inputBuffer, output, sampleCount)
            C.ENCODING_PCM_16BIT_BIG_ENDIAN -> convertPcm16BeToFloat(inputBuffer, output, sampleCount)
            C.ENCODING_PCM_24BIT -> convertPcm24LeToFloat(inputBuffer, output, sampleCount)
            C.ENCODING_PCM_24BIT_BIG_ENDIAN -> convertPcm24BeToFloat(inputBuffer, output, sampleCount)
            C.ENCODING_PCM_32BIT -> convertPcm32LeToFloat(inputBuffer, output, sampleCount)
            C.ENCODING_PCM_32BIT_BIG_ENDIAN -> convertPcm32BeToFloat(inputBuffer, output, sampleCount)
            C.ENCODING_PCM_DOUBLE -> convertPcmDoubleToFloat(inputBuffer, output, sampleCount)
            else -> return
        }
        output.flip()
    }

    private fun convertPcm8ToFloat(
        input: ByteBuffer,
        output: ByteBuffer,
        sampleCount: Int,
    ) {
        repeat(sampleCount) {
            val unsigned = input.get().toInt() and BYTE_MASK
            output.putFloat(((unsigned - PCM8_MIDPOINT) / PCM8_SCALE).toFloat())
        }
    }

    private fun convertPcm16BeToFloat(
        input: ByteBuffer,
        output: ByteBuffer,
        sampleCount: Int,
    ) {
        repeat(sampleCount) {
            val b0 = input.get().toInt()
            val b1 = input.get().toInt() and BYTE_MASK
            val signed = ((b0 shl SHIFT_8) or b1).toShort().toDouble()
            output.putFloat((signed / PCM16_FULL_SCALE).toFloat())
        }
    }

    private fun convertPcm24LeToFloat(
        input: ByteBuffer,
        output: ByteBuffer,
        sampleCount: Int,
    ) {
        repeat(sampleCount) {
            val b0 = input.get().toInt() and BYTE_MASK
            val b1 = input.get().toInt() and BYTE_MASK
            val b2 = input.get().toInt() // 保留符号位自动符号扩展至 32 位有符号整数
            val signed = b0 or (b1 shl SHIFT_8) or (b2 shl SHIFT_16)
            output.putFloat((signed / PCM24_FULL_SCALE).toFloat())
        }
    }

    private fun convertPcm24BeToFloat(
        input: ByteBuffer,
        output: ByteBuffer,
        sampleCount: Int,
    ) {
        repeat(sampleCount) {
            val b0 = input.get().toInt() // 保留符号位自动符号扩展
            val b1 = input.get().toInt() and BYTE_MASK
            val b2 = input.get().toInt() and BYTE_MASK
            val signed = (b0 shl SHIFT_16) or (b1 shl SHIFT_8) or b2
            output.putFloat((signed / PCM24_FULL_SCALE).toFloat())
        }
    }

    private fun convertPcm32LeToFloat(
        input: ByteBuffer,
        output: ByteBuffer,
        sampleCount: Int,
    ) {
        repeat(sampleCount) {
            val b0 = input.get().toInt() and BYTE_MASK
            val b1 = input.get().toInt() and BYTE_MASK
            val b2 = input.get().toInt() and BYTE_MASK
            val b3 = input.get().toInt()
            val signed = b0 or (b1 shl SHIFT_8) or (b2 shl SHIFT_16) or (b3 shl SHIFT_24)
            output.putFloat((signed / PCM32_FULL_SCALE).toFloat())
        }
    }

    private fun convertPcm32BeToFloat(
        input: ByteBuffer,
        output: ByteBuffer,
        sampleCount: Int,
    ) {
        repeat(sampleCount) {
            val b0 = input.get().toInt()
            val b1 = input.get().toInt() and BYTE_MASK
            val b2 = input.get().toInt() and BYTE_MASK
            val b3 = input.get().toInt() and BYTE_MASK
            val signed = (b0 shl SHIFT_24) or (b1 shl SHIFT_16) or (b2 shl SHIFT_8) or b3
            output.putFloat((signed / PCM32_FULL_SCALE).toFloat())
        }
    }

    private fun convertPcmDoubleToFloat(
        input: ByteBuffer,
        output: ByteBuffer,
        sampleCount: Int,
    ) {
        val leInput = if (input.order() == ByteOrder.LITTLE_ENDIAN) input else input.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        repeat(sampleCount) {
            val sample = leInput.double
            output.putFloat(if (sample.isFinite()) sample.toFloat() else 0f)
        }
        if (leInput !== input) {
            input.position(leInput.position())
        }
    }

    /** 提供宿主前置链可接受的线性 PCM 编码判定及采样宽度映射。 */
    internal companion object {
        private const val BYTE_MASK = 0xFF
        private const val SHIFT_8 = 8
        private const val SHIFT_16 = 16
        private const val SHIFT_24 = 24
        private const val BYTES_PER_SAMPLE_8 = 1
        private const val BYTES_PER_SAMPLE_16 = 2
        private const val BYTES_PER_SAMPLE_24 = 3
        private const val BYTES_PER_SAMPLE_32 = 4
        private const val BYTES_PER_SAMPLE_64 = 8
        private const val PCM8_MIDPOINT = 128
        private const val PCM8_SCALE = 128.0
        private const val PCM16_FULL_SCALE = 32_768.0
        private const val PCM24_FULL_SCALE = 8_388_608.0
        private const val PCM32_FULL_SCALE = 2_147_483_648.0

        /**
         * 判断指定 Media3 PCM 编码是否需要由本处理器规范化为 `ENCODING_PCM_FLOAT`。
         *
         * @param encoding Media3 `C.PcmEncoding` 常量。
         * @return 属于需规范化的线性 PCM 编码时返回真。
         */
        internal fun isNormalizablePcmEncoding(encoding: Int): Boolean =
            when (encoding) {
                C.ENCODING_PCM_8BIT,
                C.ENCODING_PCM_16BIT_BIG_ENDIAN,
                C.ENCODING_PCM_24BIT,
                C.ENCODING_PCM_24BIT_BIG_ENDIAN,
                C.ENCODING_PCM_32BIT,
                C.ENCODING_PCM_32BIT_BIG_ENDIAN,
                C.ENCODING_PCM_DOUBLE,
                -> true

                else -> false
            }

        /**
         * 判断指定 Media3 PCM 编码是否可安全进入宿主前置音频处理链。
         *
         * @param encoding Media3 `C.PcmEncoding` 常量。
         * @return 为 `PCM_16BIT`、`PCM_FLOAT` 或可规范化的线性 PCM 编码时返回真。
         */
        internal fun isHostChainSupportedPcmEncoding(encoding: Int): Boolean =
            encoding == C.ENCODING_PCM_16BIT ||
                encoding == C.ENCODING_PCM_FLOAT ||
                isNormalizablePcmEncoding(encoding)

        private fun bytesPerSampleFor(encoding: Int): Int =
            when (encoding) {
                C.ENCODING_PCM_8BIT -> BYTES_PER_SAMPLE_8
                C.ENCODING_PCM_16BIT_BIG_ENDIAN -> BYTES_PER_SAMPLE_16
                C.ENCODING_PCM_24BIT,
                C.ENCODING_PCM_24BIT_BIG_ENDIAN,
                -> BYTES_PER_SAMPLE_24

                C.ENCODING_PCM_32BIT,
                C.ENCODING_PCM_32BIT_BIG_ENDIAN,
                -> BYTES_PER_SAMPLE_32

                C.ENCODING_PCM_DOUBLE -> BYTES_PER_SAMPLE_64
                else -> 0
            }
    }
}

/**
 * 宿主统一 ITU-R BS.775 多声道立体声下混处理器，挂载于 [AudioEffectsProcessor] 之后、
 * [FloatToPcm16BridgeAudioProcessor] 之前。
 *
 * 严格遵循阶段 2.2 架构边界：插件仅按源声道输出原始 PCM；当用户开启多声道立体声下混、
 * 源声道数超过 [MAX_DIRECT_CHANNELS]（8 声道）或下游设备不支持多声道直出时，
 * 统一在宿主音频处理链内执行一次标准 ITU-R BS.775 下混（`center = 0.70710678`、
 * `surround = 0.70710678`、`lfe = 0`）。
 *
 * 当输入为 1/2 声道或未开启下混且声道数未超限时，返回 [AudioFormat.NOT_SET] 实现零拷贝透传。
 *
 * @param stereoDownmixEnabled 用户是否开启多声道立体声下混。
 * @param forceDownmixForUnsupportedOutput 当下游 AudioTrack 不支持源多声道时强制由宿主下混。
 */
@OptIn(UnstableApi::class)
internal class HostStereoDownmixAudioProcessor(
    @Volatile private var stereoDownmixEnabled: Boolean = false,
    @Volatile private var forceDownmixForUnsupportedOutput: Boolean = false,
) : BaseAudioProcessor() {
    /** 当前配置的音频流是否正在由本处理器执行宿主侧立体声下混。 */
    @Volatile
    var isDownmixingActive: Boolean = false
        private set

    /**
     * 更新是否强制因下游不支持源多声道而启用宿主下混（下次 `configure` 生效）。
     *
     * @param force 为真时只要输入声道数超过 2 均下混至立体声。
     */
    fun setForceDownmixForUnsupportedOutput(force: Boolean) {
        forceDownmixForUnsupportedOutput = force
    }

    /**
     * 更新用户立体声下混开关（下次 `configure` 生效）。
     *
     * @param enabled 为真时超过 2 声道的输入均下混至立体声。
     */
    fun setStereoDownmixEnabled(enabled: Boolean) {
        stereoDownmixEnabled = enabled
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        val ch = inputAudioFormat.channelCount
        val shouldDownmix =
            ch > STEREO_CHANNELS &&
                (stereoDownmixEnabled || forceDownmixForUnsupportedOutput || ch > MAX_DIRECT_CHANNELS)
        if (!shouldDownmix) {
            isDownmixingActive = false
            return AudioFormat.NOT_SET
        }
        isDownmixingActive = true
        return AudioFormat(inputAudioFormat.sampleRate, STEREO_CHANNELS, encoding)
    }

    override fun onReset() {
        isDownmixingActive = false
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val channels = inputAudioFormat.channelCount
        val isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val sampleBytes = if (isFloat) Float.SIZE_BYTES else Short.SIZE_BYTES
        val inFrameBytes = channels * sampleBytes
        if (inFrameBytes <= 0 || inputBuffer.remaining() < inFrameBytes) return
        val frameCount = inputBuffer.remaining() / inFrameBytes
        val outBytes = frameCount * STEREO_CHANNELS * sampleBytes
        val output = replaceOutputBuffer(outBytes)
        val scratch = DoubleArray(channels)
        val stereoOut = DoubleArray(STEREO_CHANNELS)
        if (isFloat) {
            repeat(frameCount) {
                for (c in 0 until channels) {
                    scratch[c] = inputBuffer.float.toDouble()
                }
                downmixFrameItuBs775(scratch, stereoOut)
                // 浮点域保留 > 0 dBFS 余量，由下游 FloatToPcm16BridgeAudioProcessor 统一限幅与量化
                output.putFloat(stereoOut[0].toFloat())
                output.putFloat(stereoOut[1].toFloat())
            }
        } else {
            repeat(frameCount) {
                for (c in 0 until channels) {
                    scratch[c] = inputBuffer.short.toDouble()
                }
                downmixFrameItuBs775(scratch, stereoOut)
                output.putShort(clampPcm16(stereoOut[0]))
                output.putShort(clampPcm16(stereoOut[1]))
            }
        }
        output.flip()
    }

    /** 提供符合 ITU-R BS.775 标准的逐帧多声道立体声下混数学实现与常量。 */
    internal companion object {
        internal const val STEREO_CHANNELS = 2
        internal const val MAX_DIRECT_CHANNELS = 8

        /** ITU-R BS.775 中置声道下混系数（`-3 dB = sqrt(0.5)`）。 */
        internal const val CENTER_COEFF = 0.7071067811865476

        /** ITU-R BS.775 环绕声道下混系数（`-3 dB = sqrt(0.5)`）。 */
        internal const val SURROUND_COEFF = 0.7071067811865476

        /** 6.1 单后中置声道下混系数（均分至左右声道）。 */
        internal const val BACK_CENTER_COEFF = 0.5

        /** ITU-R BS.775 低频效果（LFE）声道下混系数（严格为 0）。 */
        internal const val LFE_COEFF = 0.0

        private const val CHANNELS_3 = 3
        private const val CHANNELS_4 = 4
        private const val CHANNELS_5 = 5
        private const val CHANNELS_6 = 6
        private const val CHANNELS_7 = 7
        private const val CHANNELS_8 = 8
        private const val IDX_FL = 0
        private const val IDX_FR = 1
        private const val IDX_FC = 2
        private const val IDX_LFE = 3
        private const val IDX_BL_OR_BC = 4
        private const val IDX_BR_OR_SL = 5
        private const val IDX_SL_8CH = 6
        private const val IDX_SR_8CH = 7
        private const val PCM16_MIN = -32_768
        private const val PCM16_MAX = 32_767

        /**
         * 将单帧源多声道样本按 ITU-R BS.775 系数混缩为双声道 `[left, right]` 写入 [outStereo]。
         *
         * @param srcFrame 源声道样本数组，长度须不小于 3。
         * @param outStereo 长度不小于 2 的输出数组，`outStereo[0]` 为左声道，`outStereo[1]` 为右声道。
         */
        internal fun downmixFrameItuBs775(
            srcFrame: DoubleArray,
            outStereo: DoubleArray,
        ) {
            var left = srcFrame[IDX_FL]
            var right = srcFrame[IDX_FR]
            when (srcFrame.size) {
                CHANNELS_3 -> {
                    val c = srcFrame[IDX_FC] * CENTER_COEFF
                    left += c
                    right += c
                }

                CHANNELS_4 -> {
                    left += srcFrame[IDX_FC] * SURROUND_COEFF
                    right += srcFrame[IDX_LFE] * SURROUND_COEFF
                }

                CHANNELS_5 -> {
                    val c = srcFrame[IDX_FC] * CENTER_COEFF
                    left += c + srcFrame[IDX_LFE] * SURROUND_COEFF
                    right += c + srcFrame[IDX_BL_OR_BC] * SURROUND_COEFF
                }

                CHANNELS_6 -> {
                    // 5.1 布局：FL, FR, FC, LFE(系数 0), BL/SL, BR/SR
                    val c = srcFrame[IDX_FC] * CENTER_COEFF
                    val lfe = srcFrame[IDX_LFE] * LFE_COEFF
                    left += c + lfe + srcFrame[IDX_BL_OR_BC] * SURROUND_COEFF
                    right += c + lfe + srcFrame[IDX_BR_OR_SL] * SURROUND_COEFF
                }

                CHANNELS_7 -> {
                    // 6.1 布局：FL, FR, FC, LFE(0), BC, SL, SR
                    val c = srcFrame[IDX_FC] * CENTER_COEFF
                    val bc = srcFrame[IDX_BL_OR_BC] * BACK_CENTER_COEFF
                    left += c + bc + srcFrame[IDX_BR_OR_SL] * SURROUND_COEFF
                    right += c + bc + srcFrame[IDX_SL_8CH] * SURROUND_COEFF
                }

                CHANNELS_8 -> {
                    // 7.1 布局：FL, FR, FC, LFE(0), BL, BR, SL, SR
                    val c = srcFrame[IDX_FC] * CENTER_COEFF
                    left += c + (srcFrame[IDX_BL_OR_BC] + srcFrame[IDX_SL_8CH]) * SURROUND_COEFF
                    right += c + (srcFrame[IDX_BR_OR_SL] + srcFrame[IDX_SR_8CH]) * SURROUND_COEFF
                }

                else -> {
                    val c = srcFrame[IDX_FC] * CENTER_COEFF
                    left += c
                    right += c
                    for (idx in IDX_BL_OR_BC until srcFrame.size) {
                        if (idx % 2 == 0) {
                            left += srcFrame[idx] * SURROUND_COEFF
                        } else {
                            right += srcFrame[idx] * SURROUND_COEFF
                        }
                    }
                }
            }
            outStereo[0] = left
            outStereo[1] = right
        }

        private fun clampPcm16(value: Double): Short =
            value.roundToInt().coerceIn(PCM16_MIN, PCM16_MAX).toShort()
    }
}

/**
 * 宿主浮点到 16-bit PCM 量化桥接处理器，位于 [AudioEffectsProcessor] 与
 * [HostStereoDownmixAudioProcessor] 之后、Media3 `SonicAudioProcessor` 之前。
 *
 * 当上游（如输出 `PCM F32LE` 的解码插件）以 `ENCODING_PCM_FLOAT` 进入音频处理链时，
 * 完整保留浮点域前置增益、10 段均衡与下混余量，随后由本处理器统一限幅至 `[-1.0, 1.0]`
 * 并量化为 `ENCODING_PCM_16BIT`，从而确保下游 `Sonic` 软件倍速保调与全机型 `AudioTrack` 100% 生效。
 * 当输入本就是 `ENCODING_PCM_16BIT` 时直接返回 [AudioFormat.NOT_SET] 实现零拷贝透传。
 */
@OptIn(UnstableApi::class)
internal class FloatToPcm16BridgeAudioProcessor : BaseAudioProcessor() {
    /** 最近一次配置进入音频处理链的输入格式是否为 32-bit Float PCM。 */
    @Volatile
    var lastConfiguredInputWasFloat: Boolean = false
        private set

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_FLOAT -> {
                lastConfiguredInputWasFloat = true
                AudioFormat(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, C.ENCODING_PCM_16BIT)
            }

            C.ENCODING_PCM_16BIT -> {
                lastConfiguredInputWasFloat = false
                AudioFormat.NOT_SET
            }

            else -> throw UnhandledAudioFormatException(inputAudioFormat)
        }
    }

    override fun onReset() {
        lastConfiguredInputWasFloat = false
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val sampleCount = inputBuffer.remaining() / Float.SIZE_BYTES
        if (sampleCount <= 0) return
        val output = replaceOutputBuffer(sampleCount * Short.SIZE_BYTES)
        repeat(sampleCount) {
            output.putShort(quantizeFloatToPcm16(inputBuffer.float))
        }
        output.flip()
    }

    /** 提供 IEEE-754 浮点样本到有符号 16-bit PCM 的确定性限幅量化函数。 */
    internal companion object {
        private const val PCM16_POS_SCALE = 32_767.0
        private const val PCM16_NEG_SCALE = 32_768.0
        private const val PCM16_MIN = -32_768
        private const val PCM16_MAX = 32_767

        /**
         * 将单个 IEEE-754 浮点音频样本限幅至 `[-1.0, 1.0]` 并量化为有符号 16 位整型。
         *
         * 对 `NaN` 安全归零，负数按 `32768` 满刻度映射以保证 `-1.0f -> -32768` 无损对称。
         *
         * @param sample 浮点域音频样本值。
         * @return 饱和限幅后的 16-bit 有符号 PCM 样本。
         */
        internal fun quantizeFloatToPcm16(sample: Float): Short {
            if (sample.isNaN()) return 0
            val clamped = sample.toDouble().coerceIn(-1.0, 1.0)
            val scaled = if (clamped < 0.0) clamped * PCM16_NEG_SCALE else clamped * PCM16_POS_SCALE
            return scaled.roundToInt().coerceIn(PCM16_MIN, PCM16_MAX).toShort()
        }
    }
}

/**
 * 宿主前置音频处理槽包装器，在进入底层 [AudioSink]（含 Media3 `SonicAudioProcessor` 与 `AudioTrack`）之前，
 * 按固定顺序驱动 `[AudioEffectsProcessor -> HostStereoDownmixAudioProcessor -> FloatToPcm16BridgeAudioProcessor]`。
 *
 * 解决 Media3 `DefaultAudioSink` 在 `enableFloatOutput=false` 时会抢先插入 `ToInt16` 削波、
 * 而在 `enableFloatOutput=true` 时会跳过全部处理链的两难约束：
 * - `F32LE` 先以真 32-bit 浮点保留 `> 0 dBFS` 峰值余量完成 10 段均衡、软件增益与 ITU-R BS.775 下混，
 *   再统一由 [FloatToPcm16BridgeAudioProcessor] 限幅量化为 16-bit 送入下游 `Sonic` 倍速保调与 `AudioTrack`；
 * - `S16LE` 在关闭音效与下混时直接零修改透传，保持逐样本无损一致；
 * - 底层 `handleBuffer` 部分写入时缓存已处理输出，不重复滤波且不提前推进输入位置。
 *
 * @param delegate 底层 Media3 音频输出槽（承载 `Sonic` 倍速保调与 `AudioTrack`）。
 * @param effectsProcessor 宿主 10 段均衡、前置增益与软件音量放大处理器。
 * @param downmixProcessor 宿主统一 ITU-R BS.775 多声道立体声下混处理器。
 * @param floatBridgeProcessor 宿主浮点到 16-bit PCM 量化桥接处理器。
 * @param pcmNormalizer 宿主全位深线性 PCM 规范化处理器。
 */
@OptIn(UnstableApi::class)
@Suppress("TooManyFunctions") // 完整代理 Media3 AudioSink 接口以透明衔接所有音频渲染器。
internal class HostProcessingAudioSink(
    private val delegate: AudioSink,
    private val effectsProcessor: AudioEffectsProcessor,
    private val downmixProcessor: HostStereoDownmixAudioProcessor,
    private val floatBridgeProcessor: FloatToPcm16BridgeAudioProcessor,
    private val pcmNormalizer: HostPcmNormalizationAudioProcessor = HostPcmNormalizationAudioProcessor(),
) : AudioSink by delegate {
    private var pendingDelegateBuffer: ByteBuffer? = null
    private var bypassHostChain: Boolean = false

    override fun setPlayerId(playerId: PlayerId?) {
        delegate.setPlayerId(playerId)
    }

    override fun setClock(clock: Clock) {
        delegate.setClock(clock)
    }

    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun getFormatSupport(format: Format): Int {
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW) {
            return delegate.getFormatSupport(format)
        }
        if (!HostPcmNormalizationAudioProcessor.isHostChainSupportedPcmEncoding(format.pcmEncoding)) {
            return AudioSink.SINK_FORMAT_UNSUPPORTED
        }
        val probed = resolveDownstreamFormat(format)
        val downstreamSupport = delegate.getFormatSupport(probed)
        val normalizedToFloat =
            format.pcmEncoding == C.ENCODING_PCM_FLOAT ||
                HostPcmNormalizationAudioProcessor.isNormalizablePcmEncoding(format.pcmEncoding)
        return if (downstreamSupport != AudioSink.SINK_FORMAT_UNSUPPORTED && normalizedToFloat) {
            AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        } else {
            downstreamSupport
        }
    }

    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport =
        delegate.getFormatOffloadSupport(format)

    @Deprecated("Deprecated in Media3 AudioSink; retained for renderer compatibility.")
    @Suppress("DEPRECATION")
    override fun configure(
        inputFormat: Format,
        specifiedBufferSize: Int,
        outputChannels: IntArray?,
    ) {
        val downstreamFormat = prepareHostChainForConfigure(inputFormat)
        if (downstreamFormat == null) {
            delegate.configure(inputFormat, specifiedBufferSize, outputChannels)
        } else {
            delegate.configure(downstreamFormat, specifiedBufferSize, outputChannels)
        }
    }

    @Suppress("DEPRECATION")
    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        val downstreamFormat = prepareHostChainForConfigure(audioSinkConfig.format)
        if (downstreamFormat == null) {
            delegate.configure(audioSinkConfig)
            return
        }
        val downstreamConfig =
            AudioSink.AudioSinkConfig
                .Builder(downstreamFormat)
                .setPreferredBufferSizeOverride(audioSinkConfig.preferredBufferSizeOverride)
                .setOutputChannelMapping(audioSinkConfig.outputChannelMapping)
                .setTimeline(audioSinkConfig.timeline)
                .setMediaPeriodId(audioSinkConfig.mediaPeriodId)
                .build()
        delegate.configure(downstreamConfig)
    }

    override fun getAudioCapabilities(): AudioCapabilities? = delegate.audioCapabilities

    override fun setPreferredDevice(audioDeviceInfo: AudioDeviceInfo?) {
        delegate.setPreferredDevice(audioDeviceInfo)
    }

    override fun setVirtualDeviceId(virtualDeviceId: Int) {
        delegate.setVirtualDeviceId(virtualDeviceId)
    }

    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        delegate.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    override fun getAudioTrackBufferSizeUs(): Long = delegate.audioTrackBufferSizeUs

    override fun setOffloadMode(offloadMode: Int) {
        delegate.setOffloadMode(offloadMode)
    }

    override fun setOffloadDelayPadding(
        delayInFrames: Int,
        paddingInFrames: Int,
    ) {
        delegate.setOffloadDelayPadding(delayInFrames, paddingInFrames)
    }

    override fun setAudioOutputProvider(audioOutputProvider: AudioOutputProvider) {
        delegate.setAudioOutputProvider(audioOutputProvider)
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        if (bypassHostChain) {
            return delegate.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        val pending = pendingDelegateBuffer
        if (pending != null) {
            val consumed = delegate.handleBuffer(pending, presentationTimeUs, encodedAccessUnitCount)
            if (consumed) {
                pendingDelegateBuffer = null
                buffer.position(buffer.limit())
            }
            return consumed
        }
        if (!buffer.hasRemaining()) return true

        // 仅在 duplicate 上完成前置全位深规范化/浮点音效/下混/量化，直到下游完全消费后再推进调用方 buffer 位置
        val processed = processThroughHostChain(buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN))
        val consumed =
            if (!processed.hasRemaining()) {
                true
            } else {
                delegate.handleBuffer(processed, presentationTimeUs, encodedAccessUnitCount)
            }
        if (consumed) {
            buffer.position(buffer.limit())
        } else {
            pendingDelegateBuffer = processed
        }
        return consumed
    }

    override fun flush() {
        pendingDelegateBuffer = null
        if (!bypassHostChain) {
            flushHostProcessors()
        }
        delegate.flush()
    }

    override fun reset() {
        pendingDelegateBuffer = null
        bypassHostChain = false
        resetHostProcessors()
        delegate.reset()
    }

    override fun release() {
        pendingDelegateBuffer = null
        bypassHostChain = false
        resetHostProcessors()
        runCatching { delegate.release() }
    }

    private fun prepareHostChainForConfigure(inputFormat: Format): Format? {
        if (pendingDelegateBuffer != null) {
            // 若下游 DefaultAudioSink 仍持有未消费完的旧 inputBuffer 引用，须先 flush 再重配，防止引用不一致异常
            pendingDelegateBuffer = null
            delegate.flush()
        }
        if (inputFormat.sampleMimeType != MimeTypes.AUDIO_RAW) {
            // 非线性 RAW PCM（例如直通压缩比特流）严格与探测契约一致直通下游，绝不强行送入 PCM 处理器
            bypassHostChain = true
            resetHostProcessors()
            return null
        }
        bypassHostChain = false
        val finalFormat =
            try {
                val inAudioFormat =
                    AudioFormat(
                        inputFormat.sampleRate,
                        inputFormat.channelCount,
                        inputFormat.pcmEncoding,
                    )
                val afterNormalizeRaw = pcmNormalizer.configure(inAudioFormat)
                val afterNormalize = if (afterNormalizeRaw == AudioFormat.NOT_SET) inAudioFormat else afterNormalizeRaw
                val afterEffects = effectsProcessor.configure(afterNormalize)
                val afterDownmixRaw = downmixProcessor.configure(afterEffects)
                val afterDownmix = if (afterDownmixRaw == AudioFormat.NOT_SET) afterEffects else afterDownmixRaw
                val afterBridgeRaw = floatBridgeProcessor.configure(afterDownmix)
                if (afterBridgeRaw == AudioFormat.NOT_SET) afterDownmix else afterBridgeRaw
            } catch (e: UnhandledAudioFormatException) {
                resetHostProcessors()
                throw AudioSink.ConfigurationException(e, inputFormat)
            } catch (e: IllegalArgumentException) {
                resetHostProcessors()
                throw AudioSink.ConfigurationException(e, inputFormat)
            }

        flushHostProcessors()

        return inputFormat
            .buildUpon()
            .setSampleRate(finalFormat.sampleRate)
            .setChannelCount(finalFormat.channelCount)
            .setPcmEncoding(finalFormat.encoding)
            .build()
    }

    private fun flushHostProcessors() {
        if (pcmNormalizer.isActive) pcmNormalizer.flush(AudioProcessor.StreamMetadata.DEFAULT)
        if (effectsProcessor.isActive) effectsProcessor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        if (downmixProcessor.isActive) downmixProcessor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        if (floatBridgeProcessor.isActive) floatBridgeProcessor.flush(AudioProcessor.StreamMetadata.DEFAULT)
    }

    private fun resetHostProcessors() {
        pcmNormalizer.reset()
        effectsProcessor.reset()
        downmixProcessor.reset()
        floatBridgeProcessor.reset()
    }

    private fun resolveDownstreamFormat(inputFormat: Format): Format {
        val outEncoding =
            if (
                inputFormat.pcmEncoding == C.ENCODING_PCM_FLOAT ||
                HostPcmNormalizationAudioProcessor.isNormalizablePcmEncoding(inputFormat.pcmEncoding)
            ) {
                C.ENCODING_PCM_16BIT
            } else {
                inputFormat.pcmEncoding
            }
        val outChannels =
            if (inputFormat.channelCount > HostStereoDownmixAudioProcessor.MAX_DIRECT_CHANNELS) {
                HostStereoDownmixAudioProcessor.STEREO_CHANNELS
            } else {
                inputFormat.channelCount
            }
        return inputFormat
            .buildUpon()
            .setPcmEncoding(outEncoding)
            .setChannelCount(outChannels)
            .build()
    }

    private fun processThroughHostChain(input: ByteBuffer): ByteBuffer {
        var current = input
        if (pcmNormalizer.isActive) {
            pcmNormalizer.queueInput(current)
            current = copyRemaining(pcmNormalizer.output)
        }
        if (effectsProcessor.isActive && current.hasRemaining()) {
            effectsProcessor.queueInput(current)
            current = copyRemaining(effectsProcessor.output)
        }
        if (downmixProcessor.isActive && current.hasRemaining()) {
            downmixProcessor.queueInput(current)
            current = copyRemaining(downmixProcessor.output)
        }
        if (floatBridgeProcessor.isActive && current.hasRemaining()) {
            floatBridgeProcessor.queueInput(current)
            current = copyRemaining(floatBridgeProcessor.output)
        }
        return current
    }

    private fun copyRemaining(src: ByteBuffer): ByteBuffer {
        val len = src.remaining()
        if (len <= 0) return ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)
        val out = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        out.put(src)
        out.flip()
        return out
    }
}
