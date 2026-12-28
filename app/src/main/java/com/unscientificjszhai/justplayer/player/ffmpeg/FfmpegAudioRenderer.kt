package com.unscientificjszhai.justplayer.player.ffmpeg

import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import com.unscientificjszhai.justplayer.player.plugin.DecoderBackendId
import com.unscientificjszhai.justplayer.player.plugin.DecoderRouter

private const val DEFAULT_CHANNEL_COUNT = 2
private const val DEFAULT_SAMPLE_RATE = 48_000
private const val MAX_DIRECT_CHANNEL_COUNT = 8

/**
 * 描述 FFmpeg 音频软解与下游 [AudioSink] 协商后确定的输出 PCM 策略。
 *
 * @property channelCount 最终输出到 [AudioSink] 的目标声道数。
 * @property sampleRate 最终输出采样率（Hz）。
 * @property pcmEncoding 最终选定的 PCM 采样编码（`ENCODING_PCM_FLOAT` 或 `ENCODING_PCM_16BIT`）。
 * @property downmixToStereo 是否需要在原生重采样层执行 ITU-R BS.775 多声道立体声下混。
 */
internal data class FfmpegAudioOutputPlan(
    val channelCount: Int,
    val sampleRate: Int,
    val pcmEncoding: Int,
    val downmixToStereo: Boolean,
) {
    /** 当前协商结果是否输出 32-bit Float PCM。 */
    val outputFloat: Boolean
        get() = pcmEncoding == C.ENCODING_PCM_FLOAT
}

/**
 * 根据源音频轨道参数、立体声下混设置与下游音频槽支持能力，协商 FFmpeg 音频软解输出格式。
 *
 * 协商优先级如下：
 * 1. 当开启 [forceStereoDownmix] 且源声道数大于 2，或源声道数超过 8 时，直接以立体声（2 声道）探测，
 *    优先选择 32-bit Float PCM，其次回退 16-bit PCM；
 * 2. 否则先以源声道数探测 32-bit Float PCM 与 16-bit PCM；若下游不支持源多声道且源声道数大于 2，
 *    则自动回退至 ITU-R BS.775 立体声下混并按 Float 优先协商。
 *
 * @param sourceChannelCount 轨道声明的源声道数，未知或非法时按立体声处理。
 * @param sourceSampleRate 轨道声明的源采样率，未知或非法时按 48 kHz 处理。
 * @param forceStereoDownmix 是否强制将多声道（`> 2` 声道）音频下混至立体声。
 * @param sinkSupports 查询下游 [AudioSink] 是否支持指定声道数、采样率与 PCM 编码的回调。
 * @return 协商成功的输出方案；若下游均不支持则返回空。
 */
internal fun resolveAudioOutputPlan(
    sourceChannelCount: Int,
    sourceSampleRate: Int,
    forceStereoDownmix: Boolean,
    sinkSupports: (channelCount: Int, sampleRate: Int, pcmEncoding: Int) -> Boolean,
): FfmpegAudioOutputPlan? {
    val srcChannels = sourceChannelCount.takeIf { it != Format.NO_VALUE && it > 0 } ?: DEFAULT_CHANNEL_COUNT
    val srcSampleRate = sourceSampleRate.takeIf { it != Format.NO_VALUE && it > 0 } ?: DEFAULT_SAMPLE_RATE
    val mustDownmix = (forceStereoDownmix && srcChannels > DEFAULT_CHANNEL_COUNT) || srcChannels > MAX_DIRECT_CHANNEL_COUNT
    if (mustDownmix) {
        return pickEncodingForChannels(DEFAULT_CHANNEL_COUNT, srcSampleRate, downmixToStereo = true, sinkSupports = sinkSupports)
    }
    val directPlan = pickEncodingForChannels(srcChannels, srcSampleRate, downmixToStereo = false, sinkSupports = sinkSupports)
    if (directPlan != null) {
        return directPlan
    }
    return if (srcChannels > DEFAULT_CHANNEL_COUNT) {
        pickEncodingForChannels(DEFAULT_CHANNEL_COUNT, srcSampleRate, downmixToStereo = true, sinkSupports = sinkSupports)
    } else {
        null
    }
}

private fun pickEncodingForChannels(
    channels: Int,
    sampleRate: Int,
    downmixToStereo: Boolean,
    sinkSupports: (channelCount: Int, sampleRate: Int, pcmEncoding: Int) -> Boolean,
): FfmpegAudioOutputPlan? =
    when {
        sinkSupports(channels, sampleRate, C.ENCODING_PCM_FLOAT) ->
            FfmpegAudioOutputPlan(
                channelCount = channels,
                sampleRate = sampleRate,
                pcmEncoding = C.ENCODING_PCM_FLOAT,
                downmixToStereo = downmixToStereo,
            )

        sinkSupports(channels, sampleRate, C.ENCODING_PCM_16BIT) ->
            FfmpegAudioOutputPlan(
                channelCount = channels,
                sampleRate = sampleRate,
                pcmEncoding = C.ENCODING_PCM_16BIT,
                downmixToStereo = downmixToStereo,
            )

        else -> null
    }

/**
 * 根据目标 PCM 编码与下游 [AudioSink.getFormatSupport] 返回级别，判断该格式是否可直接用于 FFmpeg 输出协商。
 *
 * 32-bit Float 仅在下游明确支持直出（`SINK_FORMAT_SUPPORTED_DIRECTLY`）时启用；当 [AudioSink]
 * 为保留均衡器与倍速处理链而禁用浮点直出时，Media3 对 Float 返回 `SINK_FORMAT_SUPPORTED_WITH_TRANSCODING`，
 * 此处将其排除以直接协商 16-bit PCM，避免无意义的重采样往返并确保音频处理链始终生效。
 *
 * @param pcmEncoding 待探测的 PCM 编码类型。
 * @param sinkFormatSupport 下游 [AudioSink.getFormatSupport] 返回的支持级别。
 * @return 允许采用该 PCM 编码时返回真。
 */
@OptIn(UnstableApi::class)
internal fun isSinkSupportAcceptedForEncoding(
    pcmEncoding: Int,
    sinkFormatSupport: Int,
): Boolean =
    when (pcmEncoding) {
        C.ENCODING_PCM_FLOAT -> sinkFormatSupport == AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        else -> sinkFormatSupport != AudioSink.SINK_FORMAT_UNSUPPORTED
    }

/**
 * 基于 FFmpeg 软解的 Media3 音频渲染器，补充 AC-3、E-AC-3、DTS、TrueHD、FLAC、Opus 等解码能力。
 *
 * 优先与下游 [AudioSink] 协商 32-bit Float PCM 输出，并支持按用户配置或设备声道上限触发
 * ITU-R BS.775 立体声下混。
 *
 * @param eventHandler 派发音频渲染器回调事件的主线程处理器。
 * @param eventListener 监听解码器启用与输出事件的监听器。
 * @param audioSink 下游音频输出槽，承载均衡器、音量增益与倍速保调处理器。
 * @param forceStereoDownmix 是否强制将超过 2 声道的音轨下混为立体声输出。
 * @param decoderRouter 可选的统一音频路由器，使 FFmpeg 与系统/插件渲染器共享同一份选路与让位决策。
 * @param systemSupportsAudioFormat 判定系统 MediaCodec 是否支持该音频格式的本地回调，用于精确让位。
 */
@OptIn(UnstableApi::class)
internal class FfmpegAudioRenderer(
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink,
    private val forceStereoDownmix: Boolean = false,
    private val decoderRouter: DecoderRouter? = null,
    private val systemSupportsAudioFormat: (Format) -> Boolean = { false },
) : DecoderAudioRenderer<FfmpegAudioDecoder>(eventHandler, eventListener, audioSink) {
    override fun getName(): String = "JustPlayerFfmpegAudioRenderer"

    @Suppress("ReturnCount") // 按可用性、DRM、MIME、路由让位与输出协商依次早返回。
    override fun supportsFormatInternal(format: Format): Int {
        val mimeType = format.sampleMimeType
        if (!FfmpegLibrary.isAvailable() || !MimeTypes.isAudio(mimeType)) {
            return C.FORMAT_UNSUPPORTED_TYPE
        }
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) {
            return C.FORMAT_UNSUPPORTED_DRM
        }
        if (!FfmpegLibrary.supportsAudioMime(mimeType)) {
            return C.FORMAT_UNSUPPORTED_SUBTYPE
        }
        if (negotiateOutputPlan(format) == null) {
            return C.FORMAT_UNSUPPORTED_SUBTYPE
        }
        val shouldYield =
            decoderRouter?.shouldAudioRendererYield(
                selfBackend = DecoderBackendId.BuiltinFfmpeg,
                format = format,
                systemSupported = systemSupportsAudioFormat(format),
                ffmpegSupported = true,
            ) == true
        return if (shouldYield) C.FORMAT_UNSUPPORTED_SUBTYPE else C.FORMAT_HANDLED
    }

    override fun createDecoder(
        format: Format,
        cryptoConfig: CryptoConfig?,
    ): FfmpegAudioDecoder {
        val plan = negotiateOutputPlan(format)
        val outputFloat = plan?.outputFloat ?: false
        val downmixToStereo = plan?.downmixToStereo ?: (forceStereoDownmix && format.channelCount > DEFAULT_CHANNEL_COUNT)
        return FfmpegAudioDecoder(
            format = format,
            outputFloat = outputFloat,
            downmixToStereo = downmixToStereo,
        )
    }

    override fun getOutputFormat(decoder: FfmpegAudioDecoder): Format =
        Format
            .Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(decoder.channelCount)
            .setSampleRate(decoder.sampleRate)
            .setPcmEncoding(decoder.encoding)
            .build()

    override fun supportsMixedMimeTypeAdaptation(): Int = ADAPTIVE_NOT_SEAMLESS

    private fun negotiateOutputPlan(format: Format): FfmpegAudioOutputPlan? =
        resolveAudioOutputPlan(
            sourceChannelCount = format.channelCount,
            sourceSampleRate = format.sampleRate,
            forceStereoDownmix = forceStereoDownmix,
            sinkSupports = { channels, sampleRate, pcmEncoding ->
                val candidate =
                    Format
                        .Builder()
                        .setSampleMimeType(MimeTypes.AUDIO_RAW)
                        .setChannelCount(channels)
                        .setSampleRate(sampleRate)
                        .setPcmEncoding(pcmEncoding)
                        .build()
                isSinkSupportAcceptedForEncoding(pcmEncoding, getSinkFormatSupport(candidate))
            },
        )
}
