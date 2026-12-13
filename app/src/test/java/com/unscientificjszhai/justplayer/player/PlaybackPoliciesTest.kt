package com.unscientificjszhai.justplayer.player

import com.unscientificjszhai.justplayer.domain.model.BackgroundPlayAction
import com.unscientificjszhai.justplayer.player.background.BackgroundDecision
import com.unscientificjszhai.justplayer.player.background.PipAndBackgroundCoordinator
import com.unscientificjszhai.justplayer.ui.player.DEFAULT_CONTROLS_AUTO_HIDE_MS
import com.unscientificjszhai.justplayer.ui.player.controls.AbLoopController
import com.unscientificjszhai.justplayer.ui.player.controls.LoopPoint
import com.unscientificjszhai.justplayer.ui.player.controls.parsePlaybackTime
import com.unscientificjszhai.justplayer.ui.player.resolveControlsTimeoutMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证 A–B 循环、后台及画中画策略和跳转时间的解析边界。 */
class PlaybackPoliciesTest {
    /** 先设置无效终点再指定有效区间，确认每次跨过 B 点只返回一次 A 点，清除区间后停止循环。 */
    @Test
    fun abLoop_returnsOncePerCrossingAndOnlyAfterValidEnd() {
        val loop = AbLoopController()
        assertTrue(loop.toggle(LoopPoint.A, 6000))
        assertFalse(loop.toggle(LoopPoint.B, 5000))
        assertNull(loop.seekTarget(7000))
        assertTrue(loop.toggle(LoopPoint.B, 10000))
        assertNull(loop.seekTarget(9999))
        assertEquals(6000L, loop.seekTarget(10000))
        assertNull(loop.seekTarget(10040))
        assertNull(loop.seekTarget(6050))
        assertEquals(6000L, loop.seekTarget(10100))
        assertTrue(loop.toggle(LoopPoint.A, 9000))
        assertNull(loop.seekTarget(12000))
        assertEquals(10000L, loop.end)
        assertFalse(loop.toggle(LoopPoint.A, 10000))
        assertTrue(loop.toggle(LoopPoint.A, 8000))
        assertEquals(8000L, loop.seekTarget(10000))
    }

    /** 组合用户的后台偏好、锁屏和画中画状态，检查暂停、申请画中画、继续音频，以及退出画中画时保留或结束会话的决定。 */
    @Test
    fun homeScreenLockAndPipClosureRespectExplicitBackgroundPolicy() {
        val policy = PipAndBackgroundCoordinator
        val auto = BackgroundPlayAction.AUTO_PIP
        assertEquals(
            BackgroundDecision.PAUSE,
            policy.leaving(
                BackgroundPlayAction.PAUSE_AND_SAVE,
                playing = true,
                locked = false,
                inPip = false,
                canEnterPip = true,
            ),
        )
        assertEquals(
            BackgroundDecision.REQUEST_PIP,
            policy.leaving(
                auto,
                playing = true,
                locked = false,
                inPip = false,
                canEnterPip = true,
            ),
        )
        assertEquals(
            BackgroundDecision.PAUSE,
            policy.leaving(
                auto,
                playing = true,
                locked = false,
                inPip = false,
                canEnterPip = false,
            ),
        )
        assertEquals(
            BackgroundDecision.PAUSE,
            policy.leaving(
                auto,
                playing = true,
                locked = true,
                inPip = false,
                canEnterPip = true,
            ),
        )
        assertEquals(
            BackgroundDecision.KEEP_PLAYING,
            policy.leaving(
                auto,
                playing = true,
                locked = false,
                inPip = true,
                canEnterPip = false,
            ),
        )
        assertEquals(
            BackgroundDecision.CONTINUE_AUDIO,
            policy.leaving(
                BackgroundPlayAction.BACKGROUND_AUDIO,
                playing = true,
                locked = true,
                inPip = false,
                canEnterPip = false,
            ),
        )
        assertEquals(
            BackgroundDecision.END_SESSION,
            policy.pipChanged(
                inPip = false,
                started = false,
            ),
        )
        assertEquals(
            BackgroundDecision.KEEP_PLAYING,
            policy.pipChanged(
                inPip = false,
                started = true,
            ),
        )
    }

    /** 检查时分秒和单独秒数能换算成毫秒，非法分秒、负数与溢出的输入无法解析。 */
    @Test
    fun jumpTime_rejectsOutOfRangeAndAcceptsHours() {
        assertEquals(3723000L, parsePlaybackTime("1:02:03"))
        assertEquals(30000L, parsePlaybackTime("30"))
        assertNull(parsePlaybackTime("3:62"))
        assertNull(parsePlaybackTime("-1"))
        assertNull(parsePlaybackTime("99999999999999999999999999"))
    }

    /** 验证无障碍控件停留时长换算：过短推荐值保底为默认时长，延长推荐值原样保留，`Int.MAX_VALUE` 映射为永久保留。 */
    @Test
    fun controlsTimeout_clampsShortValuesHonorsExtendedAndMapsInfinite() {
        assertEquals(DEFAULT_CONTROLS_AUTO_HIDE_MS.toLong(), resolveControlsTimeoutMs(0))
        assertEquals(DEFAULT_CONTROLS_AUTO_HIDE_MS.toLong(), resolveControlsTimeoutMs(DEFAULT_CONTROLS_AUTO_HIDE_MS - 500))
        assertEquals(12_000L, resolveControlsTimeoutMs(12_000))
        assertEquals(Long.MAX_VALUE, resolveControlsTimeoutMs(Int.MAX_VALUE))
    }
}
