package com.unscientificjszhai.justplayer.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

/** 验证关于页面版本号格式化规则。 */
class AboutVersionFormatTest {
    /** 正式构建传入三段版本号时，保持原样且不追加调试后缀。 */
    @Test fun formatAboutVersionName_releaseKeepsRawVersion() {
        assertEquals("0.1.0", formatAboutVersionName("0.1.0", isDebug = false))
    }

    /** 调试构建传入未带后缀的版本号时，在末尾追加 `-debug`。 */
    @Test fun formatAboutVersionName_debugAppendsSuffixWhenMissing() {
        assertEquals("0.1.0-debug", formatAboutVersionName("0.1.0", isDebug = true))
    }

    /** 调试构建传入已带 `-debug` 后缀的版本号时，不重复追加后缀。 */
    @Test fun formatAboutVersionName_debugDoesNotDuplicateSuffix() {
        assertEquals("0.1.0-debug", formatAboutVersionName("0.1.0-debug", isDebug = true))
    }

    /** 原始版本名包含前后空白时，先裁剪空白再按构建类型格式化。 */
    @Test fun formatAboutVersionName_trimsSurroundingWhitespace() {
        assertEquals("0.1.0-debug", formatAboutVersionName("  0.1.0  ", isDebug = true))
        assertEquals("0.1.0", formatAboutVersionName("  0.1.0  ", isDebug = false))
    }
}
