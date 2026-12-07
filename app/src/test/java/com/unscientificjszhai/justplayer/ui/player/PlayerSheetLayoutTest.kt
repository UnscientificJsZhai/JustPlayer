package com.unscientificjszhai.justplayer.ui.player

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/** 验证播放页底部弹窗顶部安全间距在不同窗口高度下的分级计算规则。 */
class PlayerSheetLayoutTest {
    /** 紧凑横屏或小高分屏窗口下返回较小的顶部间距，避免压缩可视列表高度。 */
    @Test
    fun playerSheetTopMargin_usesCompactSpacingForShortWindows() {
        assertEquals(8.dp, playerSheetTopMargin(360.dp))
        assertEquals(8.dp, playerSheetTopMargin(427.dp))
        assertEquals(8.dp, playerSheetTopMargin(479.dp))
    }

    /** 达到常规高度阈值的竖屏及平板窗口下返回标准顶部间距，保证圆角与遮罩区清晰可见。 */
    @Test
    fun playerSheetTopMargin_usesRegularSpacingAtAndAboveThreshold() {
        assertEquals(24.dp, playerSheetTopMargin(480.dp))
        assertEquals(24.dp, playerSheetTopMargin(800.dp))
        assertEquals(24.dp, playerSheetTopMargin(1280.dp))
    }
}
