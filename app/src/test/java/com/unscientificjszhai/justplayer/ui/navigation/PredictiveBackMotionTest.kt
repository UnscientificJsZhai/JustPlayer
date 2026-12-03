package com.unscientificjszhai.justplayer.ui.navigation

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证系统样式返回手势的双页缩放、手势边缘方向及提交落位。 */
class PredictiveBackMotionTest {
    private val motion = PredictiveBackMotion(Size(1080f, 2400f), enteringOffset = 252f, margin = 21f)

    /** 左缘与右缘拖到同一进度时，前景左手偏右、右手居中，底层从固定的左侧位置等比缩小。 */
    @Test
    fun preview_scalesBothCardsAndHorizontallyOffsetsOnlyLeftEdgeClosingCard() {
        val start = motion.preview(0f, fromRight = false, touchDeltaY = 0f, closing = true)
        val leftEdgeFront = motion.preview(1f, fromRight = false, touchDeltaY = 0f, closing = true)
        val rightEdgeFront = motion.preview(1f, fromRight = true, touchDeltaY = 0f, closing = true)
        val previous = motion.preview(1f, fromRight = true, touchDeltaY = 0f, closing = false)

        assertEquals(BackCardTransform(), start)
        assertEquals(leftEdgeFront.scale, previous.scale, 0.0001f)
        assertEquals(rightEdgeFront.scale, previous.scale, 0.0001f)
        assertTrue(previous.scale < start.scale)
        assertEquals(21f, 1080f * (1f - leftEdgeFront.scale) / 2f - leftEdgeFront.translation.x, 0.0001f)
        assertEquals(0f, rightEdgeFront.translation.x, 0.0001f)
        assertEquals(-252f, previous.translation.x, 0.0001f)
    }

    /** 把手指大幅向下和向上拖动后，验证两页共同跟随并受视口边距约束。 */
    @Test
    fun preview_movesBothCardsVerticallyWithinTheViewport() {
        val front = motion.preview(1f, fromRight = false, touchDeltaY = 5000f, closing = true)
        val previous = motion.preview(1f, fromRight = false, touchDeltaY = 5000f, closing = false)
        val up = motion.preview(1f, fromRight = false, touchDeltaY = -5000f, closing = true)

        assertEquals(front.translation.y, previous.translation.y, 0.0001f)
        assertEquals(-front.translation.y, up.translation.y, 0.0001f)
        assertEquals(21f, 2400f * (1f - front.scale) / 2f - front.translation.y, 0.0001f)
    }

    /** 从右缘拖动后, 提交应从松手位置连续接续，使底层铺满视口并让前景向右离开。 */
    @Test
    fun commit_preservesReleasePoseAndRestoresEnteringCard() {
        val front = motion.preview(0.4f, fromRight = true, touchDeltaY = 300f, closing = true)
        val previous = motion.preview(0.4f, fromRight = true, touchDeltaY = 300f, closing = false)

        assertEquals(front, motion.commit(front, 0f, 1f, closing = true))
        assertEquals(previous, motion.commit(previous, 0f, 1f, closing = false))
        assertEquals(BackCardTransform(), motion.commit(previous, 1f, 1f, closing = false))
        val closingEnd = motion.commit(front, 1f, 1f, closing = true)
        assertTrue(closingEnd.translation.x > front.translation.x)
        assertEquals(Offset.Zero.y, closingEnd.translation.y, 0.0001f)
    }
}
