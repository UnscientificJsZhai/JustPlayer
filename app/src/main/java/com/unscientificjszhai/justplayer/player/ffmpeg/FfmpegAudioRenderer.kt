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

/**
 * 基于 FFmpeg 软解的 Media3 音频渲染器，补充 AC-3、E-AC-3、DTS、TrueHD、FLAC、Opus 等解码能力。
 *
 * @param eventHandler 派发音频渲染器回调事件的主线程处理器。
 * @param eventListener 监听解码器启用与输出事件的监听器。
 * @param audioSink 下游音频输出槽，承载均衡器、音量增益与倍速保调处理器。
 */
@OptIn(UnstableApi::class)
internal class FfmpegAudioRenderer(
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink,
) : DecoderAudioRenderer<FfmpegAudioDecoder>(eventHandler, eventListener, audioSink) {
    override fun getName(): String = "JustPlayerFfmpegAudioRenderer"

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
        val pcmFormat =
            Format
                .Builder()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setChannelCount(format.channelCount.takeIf { it != Format.NO_VALUE && it > 0 } ?: 2)
                .setSampleRate(format.sampleRate.takeIf { it != Format.NO_VALUE && it > 0 } ?: 48_000)
                .setPcmEncoding(C.ENCODING_PCM_16BIT)
                .build()
        return if (sinkSupportsFormat(pcmFormat)) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE
    }

    override fun createDecoder(
        format: Format,
        cryptoConfig: CryptoConfig?,
    ): FfmpegAudioDecoder = FfmpegAudioDecoder(format)

    override fun getOutputFormat(decoder: FfmpegAudioDecoder): Format =
        Format
            .Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(decoder.channelCount)
            .setSampleRate(decoder.sampleRate)
            .setPcmEncoding(decoder.encoding)
            .build()

    override fun supportsMixedMimeTypeAdaptation(): Int = ADAPTIVE_NOT_SEAMLESS
}
