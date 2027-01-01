package com.unscientificjszhai.justplayer.player.engine

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

private const val MAX_BOOST_PERCENT = 200
private const val FILTER_Q_FACTOR = 1.41421356
private const val GAIN_EPSILON_DB = 0.01f
private const val PCM16_MAX_DOUBLE = 32_767.0
private const val PCM16_MIN_DOUBLE = -32_768.0
private const val BIQUAD_STATE_SLOTS = 4
private const val STATE_SLOT_Y2 = 3
private const val NYQUIST_SAFETY_RATIO = 0.49

/**
 * 单个 Peaking EQ 双二阶滤波器的归一化系数快照。
 *
 * @property b0 输入当前样本系数。
 * @property b1 输入前一帧样本系数。
 * @property b2 输入前两帧样本系数。
 * @property a1 反馈前一帧输出系数。
 * @property a2 反馈前两帧输出系数。
 * @property active 增益不为零且滤波器生效时为真。
 */
private data class BiquadCoefficients(
    val b0: Double = 1.0,
    val b1: Double = 0.0,
    val b2: Double = 0.0,
    val a1: Double = 0.0,
    val a2: Double = 0.0,
    val active: Boolean = false,
)

/**
 * 均衡器与软件增益在音频线程上使用的不可变参数快照。
 *
 * @property preAmpLinear 综合前置增益与超 100% 软件音量增益后的线性倍率。
 * @property bands 十个频段对应的双二阶系数数组。
 * @property hasActiveFilters 是否存在至少一个非零增益频段。
 */
private data class AudioFilterSnapshot(
    val preAmpLinear: Double = 1.0,
    val bands: List<BiquadCoefficients> = emptyList(),
    val hasActiveFilters: Boolean = false,
)

/**
 * 挂载于 ExoPlayer 音频槽之前的 PCM 实时处理器，提供十段双二阶均衡器、前置增益、
 * 超 100% 软件音量放大以及已输出音频块计数。
 */
@OptIn(UnstableApi::class)
internal class AudioEffectsProcessor : BaseAudioProcessor() {
    private val renderedBufferCount = AtomicLong(0L)

    @Volatile
    private var equalizerCurve: EqualizerCurve? = null

    @Volatile
    private var volumeBoostPercent: Int = UNITY_VOLUME_PERCENT

    @Volatile
    private var snapshot: AudioFilterSnapshot = AudioFilterSnapshot()

    private var currentSampleRate: Int = 0
    private var currentChannelCount: Int = 0
    private var filterStates: Array<DoubleArray> = emptyArray()

    /** 返回累计输出到下游音频槽的非空音频缓冲区数量。 */
    val playedAudioBuffers: Long
        get() = renderedBufferCount.get()

    /** 重置已输出音频缓冲计数，供新会话起播使用。 */
    fun resetPlayedBufferCount() {
        renderedBufferCount.set(0L)
    }

    /**
     * 更新十段均衡器曲线，可从主线程安全调用并立即在后续音频帧生效。
     *
     * @param curve 新的前置增益与十段增益曲线；为空时关闭均衡器。
     */
    fun setEqualizer(curve: EqualizerCurve?) {
        equalizerCurve = curve
        rebuildSnapshot()
    }

    /**
     * 设置软件音量百分比；超过 100 时施加线性增益并做饱和限幅保护。
     *
     * @param percent 目标音量百分比，范围 0 至 200。
     */
    fun setSoftwareVolumePercent(percent: Int) {
        volumeBoostPercent = percent.coerceIn(0, MAX_BOOST_PERCENT)
        rebuildSnapshot()
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        currentSampleRate = inputAudioFormat.sampleRate
        currentChannelCount = inputAudioFormat.channelCount
        resetFilterStates()
        rebuildSnapshot()
        return inputAudioFormat
    }

    override fun onFlush() {
        resetFilterStates()
    }

    override fun onReset() {
        currentSampleRate = 0
        currentChannelCount = 0
        filterStates = emptyArray()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        renderedBufferCount.incrementAndGet()

        val activeSnapshot = snapshot
        val passthrough = !activeSnapshot.hasActiveFilters && abs(activeSnapshot.preAmpLinear - 1.0) < 1e-4
        val output = replaceOutputBuffer(remaining)
        if (passthrough) {
            output.put(inputBuffer)
            output.flip()
            return
        }
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
            processPcm16(inputBuffer, output, activeSnapshot)
        } else {
            processPcmFloat(inputBuffer, output, activeSnapshot)
        }
        output.flip()
    }

    private fun processPcm16(
        input: ByteBuffer,
        output: ByteBuffer,
        active: AudioFilterSnapshot,
    ) {
        val channels = currentChannelCount.coerceAtLeast(1)
        val states = ensureStates(channels)
        var channel = 0
        while (input.remaining() >= Short.SIZE_BYTES) {
            var sample = input.short.toDouble() / PCM16_MAX_DOUBLE
            sample = applyEffects(sample, states[channel], active, clampOutput = true)
            val quantized = (sample * PCM16_MAX_DOUBLE).roundToInt().coerceIn(PCM16_MIN_DOUBLE.toInt(), PCM16_MAX_DOUBLE.toInt())
            output.putShort(quantized.toShort())
            channel++
            if (channel >= channels) channel = 0
        }
    }

    private fun processPcmFloat(
        input: ByteBuffer,
        output: ByteBuffer,
        active: AudioFilterSnapshot,
    ) {
        val channels = currentChannelCount.coerceAtLeast(1)
        val states = ensureStates(channels)
        var channel = 0
        while (input.remaining() >= Float.SIZE_BYTES) {
            // 浮点路径保留 > 0 dBFS 峰值余量，交由下游宿主量化桥接统一限幅与转 16-bit，避免中间削波
            val sample = applyEffects(input.float.toDouble(), states[channel], active, clampOutput = false)
            output.putFloat(sample.toFloat())
            channel++
            if (channel >= channels) channel = 0
        }
    }

    private fun applyEffects(
        inputSample: Double,
        channelState: DoubleArray,
        active: AudioFilterSnapshot,
        clampOutput: Boolean,
    ): Double {
        var sample = inputSample * active.preAmpLinear
        if (active.hasActiveFilters) {
            val bands = active.bands
            for (i in bands.indices) {
                val coeff = bands[i]
                if (!coeff.active) continue
                val base = i * BIQUAD_STATE_SLOTS
                val x1 = channelState[base]
                val x2 = channelState[base + 1]
                val y1 = channelState[base + 2]
                val y2 = channelState[base + STATE_SLOT_Y2]
                val y0 = coeff.b0 * sample + coeff.b1 * x1 + coeff.b2 * x2 - coeff.a1 * y1 - coeff.a2 * y2
                channelState[base] = sample
                channelState[base + 1] = x1
                channelState[base + 2] = y0
                channelState[base + STATE_SLOT_Y2] = y1
                sample = y0
            }
        }
        return if (clampOutput) sample.coerceIn(-1.0, 1.0) else sample
    }

    private fun ensureStates(channels: Int): Array<DoubleArray> {
        val requiredBands = EqualizerManager.STANDARD_BAND_FREQUENCIES_HZ.size
        if (filterStates.size != channels || (channels > 0 && filterStates[0].size != requiredBands * BIQUAD_STATE_SLOTS)) {
            filterStates = Array(channels) { DoubleArray(requiredBands * BIQUAD_STATE_SLOTS) }
        }
        return filterStates
    }

    private fun resetFilterStates() {
        val channels = currentChannelCount.coerceAtLeast(0)
        val requiredBands = EqualizerManager.STANDARD_BAND_FREQUENCIES_HZ.size
        filterStates = Array(channels) { DoubleArray(requiredBands * BIQUAD_STATE_SLOTS) }
    }

    private fun rebuildSnapshot() {
        val curve = equalizerCurve
        val boostFactor = if (volumeBoostPercent > UNITY_VOLUME_PERCENT) volumeBoostPercent / 100.0 else 1.0
        val preAmpFactor = if (curve != null) 10.0.pow(curve.preAmp / 20.0) else 1.0
        val sampleRate = currentSampleRate
        if (curve == null || sampleRate <= 0) {
            snapshot = AudioFilterSnapshot(preAmpLinear = boostFactor * preAmpFactor)
            return
        }
        val bands =
            EqualizerManager.STANDARD_BAND_FREQUENCIES_HZ.mapIndexed { index, freqHz ->
                computePeakingBiquad(freqHz.toDouble(), curve.bands[index], sampleRate.toDouble())
            }
        snapshot =
            AudioFilterSnapshot(
                preAmpLinear = boostFactor * preAmpFactor,
                bands = bands,
                hasActiveFilters = bands.any(BiquadCoefficients::active),
            )
    }

    private fun computePeakingBiquad(
        centerFreqHz: Double,
        gainDb: Float,
        sampleRateHz: Double,
    ): BiquadCoefficients {
        if (abs(gainDb) < GAIN_EPSILON_DB || centerFreqHz >= sampleRateHz * NYQUIST_SAFETY_RATIO) {
            return BiquadCoefficients(active = false)
        }
        val a = 10.0.pow(gainDb / 40.0)
        val omega = 2.0 * PI * centerFreqHz / sampleRateHz
        val sinOmega = sin(omega)
        val cosOmega = cos(omega)
        val alpha = sinOmega / (2.0 * FILTER_Q_FACTOR)
        val b0 = 1.0 + alpha * a
        val b1 = -2.0 * cosOmega
        val b2 = 1.0 - alpha * a
        val a0 = 1.0 + alpha / a
        val a1 = -2.0 * cosOmega
        val a2 = 1.0 - alpha / a
        return BiquadCoefficients(
            b0 = b0 / a0,
            b1 = b1 / a0,
            b2 = b2 / a0,
            a1 = a1 / a0,
            a2 = a2 / a0,
            active = true,
        )
    }
}
