package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 检查视频方向和非方形像素共同决定的实际显示尺寸。 */
class VideoDisplaySizeTest {
    /** 变形宽屏先修正像素比，再处理 90 度旋转或无效编码尺寸。 */
    @Test fun displaySizeAccountsForPixelAspectRatioBeforeOrientation() {
        assertEquals(576 to 1024, displaySize(720, 576, 64, 45, VideoOrientation.RIGHT_TOP))
        assertNull(displaySize(0, 720, 1, 1, VideoOrientation.TOP_LEFT))
    }
}
