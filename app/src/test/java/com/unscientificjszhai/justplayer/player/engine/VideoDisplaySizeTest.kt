package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 检查视频方向和非方形像素共同决定的实际显示尺寸。 */
class VideoDisplaySizeTest {
    /** 变形宽屏先修正像素比，再处理 90 度旋转、镜像或缺失的元数据。 */
    @Test fun displaySizeAccountsForPixelAspectRatioBeforeOrientation() {
        assertEquals(1024 to 576, displaySize(720, 576, 64, 45, VideoOrientation.TOP_RIGHT))
        assertEquals(576 to 1024, displaySize(720, 576, 64, 45, VideoOrientation.RIGHT_TOP))
        assertEquals(720 to 1280, displaySize(1280, 720, 0, 0, VideoOrientation.LEFT_BOTTOM))
        assertNull(displaySize(0, 720, 1, 1, VideoOrientation.TOP_LEFT))
    }
}
