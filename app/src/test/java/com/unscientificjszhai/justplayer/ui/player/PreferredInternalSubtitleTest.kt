package com.unscientificjszhai.justplayer.ui.player

import com.unscientificjszhai.justplayer.player.engine.EngineTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 验证内置字幕的结构化语言信息与轨道名称之间的选择优先级。 */
class PreferredInternalSubtitleTest {
    /** 在较早出现英文名称、另一轨正式标记为英语时确认优先选择后者；无结构化匹配时才按轨道名称回退。 */
    @Test
    fun structuredLanguageWinsEvenWhenAnEarlierLabelContainsTheLanguageCode() {
        val french = EngineTrack("1", "French", false, language = "fr")
        val unnamed = EngineTrack("2", "English SDH", false)
        val english = EngineTrack("3", "评论", false, language = "eng")

        assertEquals(english, preferredInternalSubtitle(listOf(french, unnamed, english), "en"))
        assertNull(preferredInternalSubtitle(listOf(french.copy(language = null)), "en"))
        assertEquals(unnamed, preferredInternalSubtitle(listOf(french, unnamed), "en"))
    }
}
