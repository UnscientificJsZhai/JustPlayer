package com.unscientificjszhai.justplayer.player.engine

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.Locale

private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val MILLIS_PER_SECOND = 1_000L
private const val MILLIS_PER_CENTISECOND = 10L
private const val MICROS_PER_MILLISECOND = 1_000L

/**
 * 轻量解析外挂文本字幕的时间轴区间，用于在暂停逐帧的空白对白区间跳过昂贵的离屏合成。
 *
 * @property ranges 全部有效字幕事件的微秒显示区间（含起点、不含终点）。
 */
internal class ExternalSubtitleTimeline(
    private val ranges: List<LongRange>,
) {
    /**
     * 判断指定时刻是否存在至少一条生效的字幕事件。
     *
     * @param timeUs 扣除字幕延迟后的媒体时间，单位为微秒。
     * @return 该时刻命中任意事件区间时为真。
     */
    fun hasActiveCue(timeUs: Long): Boolean = ranges.any { timeUs in it }

    /** 解析各类常见外挂文本字幕时间轴的工具入口。 */
    companion object {
        private val srtVttPattern =
            Regex(
                """(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{3})\s+-->\s+(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{3})""",
            )
        private val assTimePattern = Regex("""^(\d+):(\d{2}):(\d{2})[.,](\d{2})$""")

        /**
         * 从本地文件或内容 URI 读取并解析外挂字幕时间轴。
         *
         * @param context 用于打开 `content://` 字幕流的应用上下文。
         * @param uri 外挂字幕地址。
         * @return 可判定空白区间的轻量时间轴；格式未知或读取失败时返回空，回退原生采样。
         */
        fun load(
            context: Context,
            uri: Uri,
        ): ExternalSubtitleTimeline? =
            try {
                val text =
                    when (uri.scheme) {
                        "file" -> File(checkNotNull(uri.path)).readText(Charsets.UTF_8)
                        "content" -> context.contentResolver.openInputStream(uri)?.use { it.reader(Charsets.UTF_8).readText() }
                        else -> null
                    } ?: return null
                parse(text, extension = uri.path?.substringAfterLast('.', ""))
            } catch (_: Exception) {
                null
            }

        /**
         * 从已解码的字幕文本提取微秒时间区间列表。
         *
         * @param text UTF-8 字幕正文。
         * @param extension 可选的文件扩展名提示。
         * @return 成功识别为 SRT、VTT、ASS 或 SSA 时返回时间轴，否则为空。
         */
        fun parse(
            text: String,
            extension: String? = null,
        ): ExternalSubtitleTimeline? {
            val normalized = text.removePrefix("\uFEFF")
            val ext = extension?.lowercase(Locale.ROOT)
            val isAss = ext == "ass" || ext == "ssa" || normalized.contains("[Events]", ignoreCase = true)
            val ranges =
                if (isAss) {
                    parseAss(normalized) ?: return null
                } else if (ext == "srt" || ext == "vtt" || normalized.trimStart().startsWith("WEBVTT") ||
                    srtVttPattern.containsMatchIn(normalized)
                ) {
                    parseSrtOrVtt(normalized)
                } else {
                    return null
                }
            return ExternalSubtitleTimeline(ranges)
        }

        private fun parseSrtOrVtt(text: String): List<LongRange> =
            buildList {
                for (match in srtVttPattern.findAll(text)) {
                    val startUs =
                        hmsMillisToUs(
                            hours = match.groupValues[1].toLongOrNull() ?: 0L,
                            minutes = match.groupValues[2].toLong(),
                            seconds = match.groupValues[3].toLong(),
                            millis = match.groupValues[4].toLong(),
                        )
                    val endUs =
                        hmsMillisToUs(
                            hours = match.groupValues[5].toLongOrNull() ?: 0L,
                            minutes = match.groupValues[6].toLong(),
                            seconds = match.groupValues[7].toLong(),
                            millis = match.groupValues[8].toLong(),
                        )
                    if (endUs > startUs) add(startUs until endUs)
                }
            }

        private fun parseAss(text: String): List<LongRange>? {
            var inEvents = false
            var startIndex = -1
            var endIndex = -1
            var columnCount = 0
            val result = mutableListOf<LongRange>()
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith(';')) continue
                if (line.startsWith('[')) {
                    inEvents = line.equals("[Events]", ignoreCase = true)
                } else if (inEvents && line.startsWith("Format:", ignoreCase = true)) {
                    val cols = line.substringAfter(':').split(',').map { it.trim().lowercase(Locale.ROOT) }
                    columnCount = cols.size
                    startIndex = cols.indexOf("start")
                    endIndex = cols.indexOf("end")
                } else if (inEvents && line.startsWith("Dialogue:", ignoreCase = true)) {
                    if (startIndex < 0 || endIndex < 0 || columnCount <= maxOf(startIndex, endIndex)) return null
                    parseAssDialogue(line, columnCount, startIndex, endIndex)?.let(result::add)
                }
            }
            return if (startIndex >= 0 && endIndex >= 0) result else null
        }

        private fun parseAssDialogue(line: String, columnCount: Int, startIndex: Int, endIndex: Int): LongRange? {
            val fields = line.substringAfter(':').split(',', limit = columnCount)
            if (fields.size <= maxOf(startIndex, endIndex)) return null
            val startUs = parseAssTimeUs(fields[startIndex].trim()) ?: return null
            val endUs = parseAssTimeUs(fields[endIndex].trim()) ?: return null
            return (startUs until endUs).takeUnless { it.isEmpty() }
        }

        private fun parseAssTimeUs(value: String): Long? {
            val match = assTimePattern.matchEntire(value) ?: return null
            val hours = match.groupValues[1].toLong()
            val minutes = match.groupValues[2].toLong()
            val seconds = match.groupValues[3].toLong()
            val centis = match.groupValues[4].toLong()
            return hmsMillisToUs(hours, minutes, seconds, centis * MILLIS_PER_CENTISECOND)
        }

        private fun hmsMillisToUs(
            hours: Long,
            minutes: Long,
            seconds: Long,
            millis: Long,
        ): Long {
            val totalSeconds = hours * SECONDS_PER_HOUR + minutes * SECONDS_PER_MINUTE + seconds
            return (totalSeconds * MILLIS_PER_SECOND + millis) * MICROS_PER_MILLISECOND
        }
    }
}
