package com.unscientificjszhai.justplayer.domain.usecase

import com.unscientificjszhai.justplayer.domain.model.ExternalSubtitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证外挂字幕的文件名筛选、语言别名和默认选择顺序。 */
class MatchExternalSubtitlesUseCaseTest {
    private val candidates =
        listOf("影片.srt", "影片.zh-Hans.ass", "影片.en.vtt", "其他视频.srt", "影片2.srt", "影片.EP02.srt", "影片.doc")
            .map { ExternalSubtitle(it, it) }

    /** 在同目录混入其他影片、剧集与非字幕文件，检查匹配列表按首选语言、无后缀同名、其他语言排序，显式选择优先。 */
    @Test
    fun preferredLanguage_thenExactName_thenOtherLanguages() {
        fun matches(
            lang: String,
            explicit: String? = null,
        ) = MatchExternalSubtitlesUseCase.match("影片.mkv", candidates, lang, explicit).map { it.key }
        assertEquals(listOf("影片.zh-Hans.ass", "影片.srt", "影片.en.vtt"), matches("zh-Hans"))
        assertEquals("影片.srt", matches("fr").first())
        assertEquals("影片.en.vtt", matches("zh-Hans", "影片.en.vtt").first())
    }

    /** 匹配中文地区和简繁别名，并解析带标记的中日文语言后缀，确认繁体字幕不会误配简体偏好。 */
    @Test
    fun aliasesAndChineseScripts_distinguishSimplifiedAndTraditional() {
        assertTrue(SubtitleLanguageMatcher.matches("chs", "zh-CN"))
        assertTrue(SubtitleLanguageMatcher.matches("zh-TW", "zh-Hant"))
        assertFalse(SubtitleLanguageMatcher.matches("cht", "zh-CN"))
        assertEquals("zh-CN", SubtitleLanguageMatcher.parseLanguageSuffix("zh_CN.default"))
        assertEquals("ja", SubtitleLanguageMatcher.parseLanguageSuffix("jpn"))
    }

    /** 匹配 IANA 三字母语言和威尔士语书目代码，确认首选语言排在同名字幕之前，而未注册后缀仍只能手选。 */
    @Test
    fun registeredThreeLetterLanguagesAndBibliographicAliasesParticipateInSelection() {
        val choices = listOf("film.srt", "film.aai.srt", "film.wel.ass", "film.zzz.vtt").map { ExternalSubtitle(it, it) }
        val rare = MatchExternalSubtitlesUseCase.match("film.mp4", choices, "aai")
        assertEquals(listOf("film.aai.srt", "film.srt", "film.wel.ass"), rare.map { it.key })
        assertEquals("film.wel.ass", MatchExternalSubtitlesUseCase.match("film.mp4", choices, "cy").first().key)
        val regional = listOf("film.en-GB.vtt", "film.en-US.srt").map { ExternalSubtitle(it, it) }
        assertEquals("film.en-US.srt", MatchExternalSubtitlesUseCase.match("film.mp4", regional, "en-US").first().key)
    }
}
