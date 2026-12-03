package com.unscientificjszhai.justplayer.ui.player

import com.unscientificjszhai.justplayer.domain.usecase.SubtitleLanguageMatcher
import com.unscientificjszhai.justplayer.player.engine.EngineTrack
import java.util.Locale

/**
 * 从内置字幕中按首选语言匹配，缺少语言元数据时再核对轨道名称。
 *
 * @param tracks 引擎报告的全部字幕轨道。
 * @param preferred 用户首选字幕语言标签。
 * @return 首个符合偏好的内置轨道，标签无效或未匹配时为空。
 */
internal fun preferredInternalSubtitle(
    tracks: List<EngineTrack>,
    preferred: String,
): EngineTrack? {
    val language = SubtitleLanguageMatcher.parseLanguageSuffix(preferred) ?: return null
    val internal = tracks.filterNot { it.external }
    internal.firstOrNull { SubtitleLanguageMatcher.parseLanguageSuffix(it.language.orEmpty()) == language }?.let { return it }
    internal.firstOrNull { SubtitleLanguageMatcher.matches(it.language, language) }?.let { return it }

    val locale = Locale.forLanguageTag(language)
    val labels = listOf(locale.displayLanguage, locale.getDisplayLanguage(Locale.ENGLISH), locale.language).filter(String::isNotBlank)
    if (labels.isEmpty()) return null
    val alternatives =
        labels.distinct().joinToString("|") {
            """(?<![\p{L}\p{N}])${Regex.escape(it)}(?![\p{L}\p{N}])"""
        }
    val name = Regex(alternatives, RegexOption.IGNORE_CASE)
    return internal.firstOrNull { track ->
        SubtitleLanguageMatcher.parseLanguageSuffix(track.language.orEmpty()) == null && name.containsMatchIn(track.label)
    }
}
