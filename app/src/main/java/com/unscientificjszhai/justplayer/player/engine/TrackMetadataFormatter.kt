package com.unscientificjszhai.justplayer.player.engine

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.domain.usecase.SubtitleLanguageMatcher
import java.util.Locale
import kotlin.math.roundToInt

private const val CHANNEL_MONO = 1
private const val CHANNEL_STEREO = 2
private const val CHANNEL_SURROUND_5_1 = 6
private const val CHANNEL_SURROUND_7_1 = 8
private const val HZ_PER_KHZ = 1_000
private const val BPS_PER_KBPS = 1_000

/** 将轨道的语言、格式、声道数、采样率与标志位整理为面向用户的中文元数据说明。 */
@OptIn(UnstableApi::class)
internal object TrackMetadataFormatter {
    /**
     * 将语言标签或 ISO 代码格式化为中文语言名称。
     *
     * @param rawLanguage 轨道元数据或文件名提取出的语言代码，可为空。
     * @param displayLocale 目标展示语言环境，默认使用当前系统语言环境。
     * @return 可读的语言名称；未指定或无法识别为有效语言时返回空。
     */
    fun formatLanguage(
        rawLanguage: String?,
        displayLocale: Locale = Locale.getDefault(),
    ): String? {
        val cleaned = rawLanguage?.trim()?.takeIf { it.isNotEmpty() && !it.equals(C.LANGUAGE_UNDETERMINED, ignoreCase = true) }
            ?: return null
        val normalized = SubtitleLanguageMatcher.parseLanguageSuffix(cleaned) ?: cleaned
        val locale = Locale.forLanguageTag(normalized)
        val display = locale.getDisplayName(displayLocale).takeIf { it.isNotBlank() && !it.equals(normalized, ignoreCase = true) }
        return display ?: locale.getDisplayLanguage(displayLocale).takeIf { it.isNotBlank() } ?: cleaned
    }

    /**
     * 为音频轨生成包含语言、编码格式、声道数、采样率、码率及来源标记的辅助元数据文本。
     *
     * @param format Media3 解析出的音轨格式。
     * @param external 是否来自外部加载的音轨文件。
     * @param displayLocale 语言名称的展示区域设置。
     * @return 用间隔符拼接的元数据摘要；无任何有效元数据时返回空。
     */
    fun formatAudioMetadata(
        format: Format,
        external: Boolean = false,
        displayLocale: Locale = Locale.getDefault(),
    ): String? {
        val parts = mutableListOf<String>()
        if (external) parts += "外挂"
        formatLanguage(format.language, displayLocale)?.let { parts += it }
        formatAudioCodec(format.sampleMimeType, format.codecs)?.let { parts += it }
        formatChannels(format.channelCount)?.let { parts += it }
        formatSampleRate(format.sampleRate)?.let { parts += it }
        formatBitrate(format.bitrate)?.let { parts += it }
        if (!external && (format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) parts += "默认"
        return parts.distinct().joinToString(" · ").ifEmpty { null }
    }

    /**
     * 为内置字幕轨生成包含语言、字幕格式与默认/强制标志的辅助元数据文本。
     *
     * @param format Media3 解析出的字幕轨格式。
     * @param displayLocale 语言名称的展示区域设置。
     * @return 用间隔符拼接的元数据摘要；无任何有效元数据时返回空。
     */
    fun formatEmbeddedSubtitleMetadata(
        format: Format,
        displayLocale: Locale = Locale.getDefault(),
    ): String? {
        val parts = mutableListOf<String>()
        formatLanguage(format.language, displayLocale)?.let { parts += it }
        formatSubtitleCodec(format.sampleMimeType, format.codecs)?.let { parts += it }
        if ((format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0) parts += "默认"
        if ((format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0) parts += "强制"
        return parts.distinct().joinToString(" · ").ifEmpty { null }
    }

    /**
     * 为外挂字幕生成包含语言、格式扩展名与来源标签的辅助元数据文本。
     *
     * @param languageTag 从文件名或元数据识别出的语言标签，可为空。
     * @param extensionOrFormat 字幕扩展名或格式名（如 `ass`、`srt`、`vtt`）。
     * @param sourceTag 来源标记（如 `"外挂"` 或 `"同目录"`），为空时省略。
     * @param displayLocale 语言名称的展示区域设置。
     * @return 用间隔符拼接的元数据摘要；无有效信息时返回空。
     */
    fun formatExternalSubtitleMetadata(
        languageTag: String?,
        extensionOrFormat: String?,
        sourceTag: String? = "外挂",
        displayLocale: Locale = Locale.getDefault(),
    ): String? {
        val parts = mutableListOf<String>()
        formatLanguage(languageTag, displayLocale)?.let { parts += it }
        formatSubtitleExtension(extensionOrFormat)?.let { parts += it }
        sourceTag?.takeIf(String::isNotBlank)?.let { parts += it }
        return parts.distinct().joinToString(" · ").ifEmpty { null }
    }

    /**
     * 为视频轨生成包含编码格式、分辨率、帧率与语言的辅助元数据文本。
     *
     * @param format Media3 解析出的视频轨格式。
     * @param displayLocale 语言名称的展示区域设置。
     * @return 用间隔符拼接的视频元数据摘要；无有效信息时返回空。
     */
    fun formatVideoMetadata(
        format: Format,
        displayLocale: Locale = Locale.getDefault(),
    ): String? {
        val parts = mutableListOf<String>()
        formatVideoCodec(format.sampleMimeType, format.codecs)?.let { parts += it }
        if (format.width > 0 && format.height > 0) parts += "${format.width}×${format.height}"
        if (format.frameRate > 0f) {
            val rounded = format.frameRate.roundToInt()
            val fps =
                if (kotlin.math.abs(format.frameRate - rounded) < 0.05f) {
                    "$rounded fps"
                } else {
                    String.format(Locale.ROOT, "%.2f fps", format.frameRate)
                }
            parts += fps
        }
        formatLanguage(format.language, displayLocale)?.let { parts += it }
        return parts.distinct().joinToString(" · ").ifEmpty { null }
    }

    /**
     * 将声道数转换为可读的中文声道描述。
     *
     * @param channelCount 声道数量，无效时为非正数。
     * @return 可读声道文本，声道数无效时为空。
     */
    fun formatChannels(channelCount: Int): String? =
        when {
            channelCount <= 0 -> null
            channelCount == CHANNEL_MONO -> "单声道 (1 声道)"
            channelCount == CHANNEL_STEREO -> "立体声 (2 声道)"
            channelCount == CHANNEL_SURROUND_5_1 -> "5.1 声道 (6 声道)"
            channelCount == CHANNEL_SURROUND_7_1 -> "7.1 声道 (8 声道)"
            else -> "$channelCount 声道"
        }

    /**
     * 将采样率（Hz）格式化为易读的 kHz 或 Hz 文本。
     *
     * @param sampleRateHz 音频采样率，单位为 Hz。
     * @return 格式化后的采样率文本，无效时为空。
     */
    fun formatSampleRate(sampleRateHz: Int): String? {
        if (sampleRateHz <= 0) return null
        return if (sampleRateHz % HZ_PER_KHZ == 0) {
            "${sampleRateHz / HZ_PER_KHZ} kHz"
        } else if (sampleRateHz >= HZ_PER_KHZ) {
            String.format(Locale.ROOT, "%.1f kHz", sampleRateHz / HZ_PER_KHZ.toFloat())
        } else {
            "$sampleRateHz Hz"
        }
    }

    private fun formatBitrate(bitrate: Int): String? {
        if (bitrate <= 0) return null
        val kbps = (bitrate + BPS_PER_KBPS / 2) / BPS_PER_KBPS
        return if (kbps > 0) "$kbps kbps" else null
    }

    /**
     * 将音频 MIME 类型转换为简洁格式名称。
     *
     * @param mimeType 音频采样 MIME 类型。
     * @param codecs 可选的编解码器字符串。
     * @return 可读音频格式名称，均未知时为空。
     */
    fun formatAudioCodec(
        mimeType: String?,
        codecs: String? = null,
    ): String? =
        when (mimeType?.lowercase(Locale.ROOT)) {
            MimeTypes.AUDIO_AAC -> "AAC"
            MimeTypes.AUDIO_AC3 -> "AC-3"
            MimeTypes.AUDIO_E_AC3 -> "E-AC-3"
            MimeTypes.AUDIO_E_AC3_JOC -> "E-AC-3 Atmos"
            MimeTypes.AUDIO_AC4 -> "AC-4"
            MimeTypes.AUDIO_TRUEHD -> "TrueHD"
            MimeTypes.AUDIO_DTS -> "DTS"
            MimeTypes.AUDIO_DTS_HD -> "DTS-HD"
            "audio/vnd.dts.uhd;profile=p2" -> "DTS:X"
            MimeTypes.AUDIO_FLAC -> "FLAC"
            MimeTypes.AUDIO_OPUS -> "Opus"
            MimeTypes.AUDIO_VORBIS -> "Vorbis"
            MimeTypes.AUDIO_MPEG -> "MP3"
            MimeTypes.AUDIO_MPEG_L2 -> "MP2"
            MimeTypes.AUDIO_ALAC -> "ALAC"
            MimeTypes.AUDIO_RAW -> "PCM"
            MimeTypes.AUDIO_AMR_NB, MimeTypes.AUDIO_AMR_WB -> "AMR"
            "audio/x-ms-wma" -> "WMA"
            "audio/x-ape" -> "APE"
            "audio/x-wavpack" -> "WavPack"
            else -> codecs?.takeIf(String::isNotBlank)?.uppercase(Locale.ROOT)
                ?: mimeType?.substringAfter('/')?.uppercase(Locale.ROOT)
        }

    /**
     * 将字幕 MIME 类型转换为简洁格式名称。
     *
     * @param mimeType 字幕 MIME 类型。
     * @param codecs 可选的编解码器字符串。
     * @return 可读字幕格式名称，均未知时为空。
     */
    fun formatSubtitleCodec(
        mimeType: String?,
        codecs: String? = null,
    ): String? =
        when (mimeType?.lowercase(Locale.ROOT)) {
            // Media3 转换字幕时将原始 MIME 类型保存在 codecs 中。
            MimeTypes.APPLICATION_MEDIA3_CUES -> formatSubtitleCodec(codecs)
            MimeTypes.TEXT_SSA -> "ASS/SSA"
            MimeTypes.APPLICATION_SUBRIP -> "SRT"
            MimeTypes.TEXT_VTT -> "WebVTT"
            MimeTypes.APPLICATION_PGS -> "PGS"
            MimeTypes.APPLICATION_VOBSUB -> "VobSub"
            MimeTypes.APPLICATION_DVBSUBS -> "DVB"
            MimeTypes.APPLICATION_TTML -> "TTML"
            MimeTypes.APPLICATION_CEA608 -> "CEA-608"
            MimeTypes.APPLICATION_CEA708 -> "CEA-708"
            MimeTypes.APPLICATION_TX3G -> "TX3G"
            else -> codecs?.takeIf(String::isNotBlank)?.uppercase(Locale.ROOT)
                ?: mimeType?.substringAfter('/')?.uppercase(Locale.ROOT)
        }

    /**
     * 将字幕文件扩展名或格式名规范为大写展示名。
     *
     * @param extensionOrFormat 扩展名或格式标识。
     * @return 规范化后的字幕格式名，无效时为空。
     */
    fun formatSubtitleExtension(extensionOrFormat: String?): String? =
        when (extensionOrFormat?.trim()?.lowercase(Locale.ROOT)) {
            "ass" -> "ASS"
            "ssa" -> "SSA"
            "srt" -> "SRT"
            "vtt", "webvtt" -> "WebVTT"
            null, "" -> null
            else -> extensionOrFormat.uppercase(Locale.ROOT)
        }

    private fun formatVideoCodec(
        mimeType: String?,
        codecs: String?,
    ): String? =
        when (mimeType?.lowercase(Locale.ROOT)) {
            MimeTypes.VIDEO_H264 -> "H.264"
            MimeTypes.VIDEO_H265 -> "HEVC"
            MimeTypes.VIDEO_AV1 -> "AV1"
            MimeTypes.VIDEO_VP9 -> "VP9"
            MimeTypes.VIDEO_VP8 -> "VP8"
            MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
            MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
            MimeTypes.VIDEO_MP4V -> "MPEG-4"
            else -> codecs?.takeIf(String::isNotBlank) ?: mimeType?.substringAfter('/')?.uppercase(Locale.ROOT)
        }
}
