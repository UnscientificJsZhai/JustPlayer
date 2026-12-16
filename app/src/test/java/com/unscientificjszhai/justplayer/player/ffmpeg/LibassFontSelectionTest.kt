package com.unscientificjszhai.justplayer.player.ffmpeg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 验证 `libass` 精选系统字体的筛选规则与默认回退字体的优先级。 */
class LibassFontSelectionTest {
    /** 名称带精选前缀但包含 `emoji` 的字体文件应被排除。 */
    @Test
    fun isCuratedSystemFontFile_emojiVariantOfCuratedFamily_returnsFalse() {
        assertFalse(isCuratedSystemFontFile("RobotoEmoji-Regular.ttf"))
    }

    /** 精选字体族使用非 TrueType/OpenType 扩展名时应被排除。 */
    @Test
    fun isCuratedSystemFontFile_unsupportedExtension_returnsFalse() {
        assertFalse(isCuratedSystemFontFile("Roboto-Regular.woff"))
    }

    /** 不在精选前缀列表中的字体族应被排除。 */
    @Test
    fun isCuratedSystemFontFile_uncuratedFamily_returnsFalse() {
        assertFalse(isCuratedSystemFontFile("NotoSansThai-Regular.ttf"))
    }

    /** 大小写混合的 CJK 精选字体文件名应被收录。 */
    @Test
    fun isCuratedSystemFontFile_mixedCaseCjkFont_returnsTrue() {
        assertTrue(isCuratedSystemFontFile("NotoSansCJK-Regular.TTC"))
    }

    /** 同时存在多个首选文件名时，按首选列表顺序选出优先级最高的 CJK 字体。 */
    @Test
    fun pickDefaultFallbackFont_multiplePreferredNames_picksHighestPriority() {
        val candidates = fonts("Roboto-Regular.ttf", "DroidSansFallback.ttf", "NotoSansCJK-Regular.ttc")

        assertEquals("NotoSansCJK-Regular.ttc", pickDefaultFallbackFont(candidates)?.name)
    }

    /** 没有首选文件名时，选出名称中带 CJK 提示的字体而不是 Roboto。 */
    @Test
    fun pickDefaultFallbackFont_noPreferredName_picksCjkHintFont() {
        val candidates = fonts("Roboto-Bold.ttf", "NotoSerifCJK-Bold.ttc")

        assertEquals("NotoSerifCJK-Bold.ttc", pickDefaultFallbackFont(candidates)?.name)
    }

    /** 没有任何 CJK 字体时，退回 Roboto 字体族。 */
    @Test
    fun pickDefaultFallbackFont_noCjkFont_picksRobotoFamily() {
        val candidates = fonts("CutiveMono.ttf", "Roboto-Medium.ttf")

        assertEquals("Roboto-Medium.ttf", pickDefaultFallbackFont(candidates)?.name)
    }

    /** 既无 CJK 也无 Roboto 字体时，退回第一个候选字体。 */
    @Test
    fun pickDefaultFallbackFont_onlyOtherFonts_picksFirstCandidate() {
        val candidates = fonts("CutiveMono.ttf", "DroidSansMono.ttf")

        assertEquals("CutiveMono.ttf", pickDefaultFallbackFont(candidates)?.name)
    }

    /** 候选列表为空时返回空。 */
    @Test
    fun pickDefaultFallbackFont_noCandidates_returnsNull() {
        assertNull(pickDefaultFallbackFont(emptyList()))
    }

    private fun fonts(vararg names: String): List<File> = names.map { File("/system/fonts", it) }
}
