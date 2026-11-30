package com.unscientificjszhai.justplayer.domain.usecase

import com.unscientificjszhai.justplayer.domain.model.ExternalSubtitle
import java.util.IllformedLocaleException
import java.util.Locale

/** 解析字幕文件名或轨道的语言标签，并比较语言和文字系统。 */
object SubtitleLanguageMatcher {
    private val aliases =
        mapOf(
            "chs" to "zh-Hans",
            "sc" to "zh-Hans",
            "cht" to "zh-Hant",
            "tc" to "zh-Hant",
            "alb" to "sq",
            "arm" to "hy",
            "baq" to "eu",
            "bur" to "my",
            "chi" to "zh",
            "cze" to "cs",
            "dut" to "nl",
            "geo" to "ka",
            "gre" to "el",
            "ice" to "is",
            "mac" to "mk",
            "mao" to "mi",
            "may" to "ms",
            "per" to "fa",
            "rum" to "ro",
            "slo" to "sk",
            "tib" to "bo",
            "wel" to "cy",
            "zho" to "zh",
            "jpn" to "ja",
            "kor" to "ko",
            "eng" to "en",
            "fre" to "fr",
            "ger" to "de",
        )
    private val languages by lazy {
        val registry = requireNotNull(SubtitleLanguageMatcher::class.java.getResourceAsStream("/subtitle-languages.txt"))
        buildMap {
            registry.bufferedReader().useLines { lines ->
                lines.filterNot { it.startsWith('#') }.forEach { line ->
                    line.split(' ').forEach { entry -> put(entry.substringBefore('='), entry.substringAfter('=')) }
                }
            }
            Locale.getISOLanguages().forEach { put(Locale.forLanguageTag(it).isO3Language, it) }
        }
    }
    private val flags = setOf("default", "forced", "sdh", "cc")

    /**
     * 解析含常见别名和字幕标志的语言后缀，生成规范语言标签。
     *
     * @param suffix 文件名中的语言后缀，可带 forced、sdh 等标志。
     * @return 规范化的语言标签，后缀含未知语言或标志时为 null。
     */
    fun parseLanguageSuffix(suffix: String): String? {
        val parts = suffix.lowercase(Locale.ROOT).replace('_', '-').split('.')
        if (parts.drop(1).any { it !in flags }) return null
        val raw = parts.first()
        aliases[raw]?.let { return it }
        if ('-' in raw) languages[raw]?.let { return it }
        val first = raw.substringBefore('-')
        val language = aliases[first] ?: languages[first] ?: return null
        val remapped = language + raw.removePrefix(first)
        return try {
            Locale
                .Builder()
                .setLanguageTag(remapped)
                .build()
                .toLanguageTag()
        } catch (_: IllformedLocaleException) {
            null
        }
    }

    /**
     * 比较两个标签的语言，并在双方文字系统已知时比较文字系统。
     *
     * @param language 待匹配字幕的语言标签。
     * @param preferred 用户首选的字幕语言标签。
     * @return 两者语言相同且已知文字系统兼容时为 true。
     */
    fun matches(
        language: String?,
        preferred: String,
    ): Boolean {
        if (language == null || preferred.isBlank()) return false
        val tag = Locale.forLanguageTag(parseLanguageSuffix(language) ?: return false)
        val expected = Locale.forLanguageTag(parseLanguageSuffix(preferred) ?: return false)
        if (tag.language != expected.language) return false

        fun script(locale: Locale): String =
            locale.script.ifEmpty {
                if (locale.language == "zh") {
                    when (locale.country) {
                        "CN", "SG" -> "Hans"
                        "TW", "HK", "MO" -> "Hant"
                        else -> ""
                    }
                } else {
                    ""
                }
            }
        val a = script(tag)
        val b = script(expected)
        return a.isEmpty() || b.isEmpty() || a == b
    }
}

/** 识别可用外挂字幕，并按视频文件名、明确选择和首选语言排列候选。 */
object MatchExternalSubtitlesUseCase {
    private val formats = setOf("srt", "ass", "ssa", "vtt")

    /**
     * 根据文件扩展名判断是否支持读取该字幕。
     *
     * @param name 包含扩展名的文件名。
     * @return 文件属于 SRT、ASS、SSA 或 VTT 格式时为 true。
     */
    fun supported(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in formats

    /**
     * 筛选与视频同名或带可识别语言后缀的字幕，优先排列明确选择和语言匹配的候选。
     *
     * @param videoName 包含扩展名的视频文件名。
     * @param candidates 所在目录中待匹配的字幕。
     * @param preferredLanguage 用户首选字幕的语言标签。
     * @param explicitKey 用户此前明确选择的字幕键，可为空。
     * @return 标注语言并按选择优先级稳定排序的匹配字幕。
     */
    fun match(
        videoName: String,
        candidates: List<ExternalSubtitle>,
        preferredLanguage: String,
        explicitKey: String? = null,
    ): List<ExternalSubtitle> {
        val base = videoName.substringBeforeLast('.')
        val preferred = SubtitleLanguageMatcher.parseLanguageSuffix(preferredLanguage)
        return candidates
            .filter { supported(it.displayName) }
            .mapNotNull { item ->
                val stem = item.displayName.substringBeforeLast('.')
                when {
                    stem.equals(base, ignoreCase = true) -> {
                        item.copy(languageTag = null)
                    }

                    stem.startsWith("$base.", ignoreCase = true) -> {
                        SubtitleLanguageMatcher.parseLanguageSuffix(stem.substring(base.length + 1))?.let { item.copy(languageTag = it) }
                    }

                    else -> {
                        null
                    }
                }
            }.sortedWith(
                compareBy<ExternalSubtitle>(
                    { if (it.key == explicitKey) 0 else 1 },
                    {
                        when {
                            SubtitleLanguageMatcher.matches(it.languageTag, preferredLanguage) -> 0
                            it.languageTag == null -> 1
                            else -> 2
                        }
                    },
                    { if (preferred != null && it.languageTag == preferred) 0 else 1 },
                    { it.displayName.lowercase() },
                    { it.key },
                ),
            )
    }
}
