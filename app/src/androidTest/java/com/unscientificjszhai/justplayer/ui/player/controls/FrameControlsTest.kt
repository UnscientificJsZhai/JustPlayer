package com.unscientificjszhai.justplayer.ui.player.controls

import android.view.HapticFeedbackConstants
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.player.engine.FrameStepDirection
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.FrameStepUnavailableReason
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import com.unscientificjszhai.justplayer.ui.player.RecordHapticFeedback
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在可控虚拟时钟上验证无状态 [FrameControls] 的长按连发、按键触感、滑出保持、渲染背压、边界禁用与取消停止行为。 */
@RunWith(AndroidJUnit4::class)
class FrameControlsTest {
    @get:Rule
    val compose = createComposeRule()

    private var control by mutableStateOf(ControlState(frameStepEnabled = true))
    private val sent = mutableListOf<PlayerIntent>()
    private val feedback = mutableListOf<Int>()
    private val pressAndRelease = listOf(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.VIRTUAL_KEY_RELEASE)
    private val forward = PlayerIntent.Control(ControlAction.Step(FrameStepDirection.FORWARD))
    private val backward = PlayerIntent.Control(ControlAction.Step(FrameStepDirection.BACKWARD))
    private var longPressMs = 0L

    /** 挂载暂停态逐帧控制条并接管虚拟时钟与触觉反馈替身。 */
    @Before
    fun setUp() {
        val playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, positionMs = 1_000L, seekable = true)
        compose.setContent {
            longPressMs = LocalViewConfiguration.current.longPressTimeoutMillis
            RecordHapticFeedback(feedback) {
                FrameControls(playback, control, sent::add)
            }
        }
        compose.mainClock.autoAdvance = false
    }

    /** 恢复虚拟时钟自动推进状态。 */
    @After
    fun tearDown() {
        compose.mainClock.autoAdvance = true
    }

    /** 按住下一帧按钮但未达到长按阈值时，不应发出步进指令也不应触发触觉反馈。 */
    @Test
    fun holdNextFrame_beforeLongPressTimeout_doesNotStepOrTriggerHaptics() {
        compose.onNodeWithContentDescription("下一帧").performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs - 60L)

        assertTrue(sent.isEmpty())
        assertTrue(feedback.isEmpty())
    }

    /** 长按下一帧每秒连续步进约 6 次，仅在连发开始和松手时各反馈一次，松手后不误触单击。 */
    @Test
    fun holdNextFrame_pastLongPressTimeout_repeatsSixTimesPerSecondUntilReleased() {
        val next = compose.onNodeWithContentDescription("下一帧")

        next.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs + 40L)
        compose.mainClock.advanceTimeBy(1_000L)
        assertEquals(listOf(HapticFeedbackConstants.VIRTUAL_KEY), feedback)
        next.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(500L)

        assertEquals(List(7) { forward }, sent)
        assertEquals(pressAndRelease, feedback)
    }

    /** 长按上一帧后移出按钮仍沿原方向连发，在按钮外松手才停止。 */
    @Test
    fun holdPreviousFrame_dragOutsideAfterLongPress_repeatsUntilFingerLifts() {
        val previous = compose.onNodeWithContentDescription("上一帧")
        previous.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs + 50L)
        previous.performTouchInput { moveBy(Offset(width * 2f, 0f)) }
        compose.mainClock.advanceTimeBy(350L)

        assertEquals(List(3) { backward }, sent)
        assertEquals(listOf(HapticFeedbackConstants.VIRTUAL_KEY), feedback)
        previous.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(500L)
        assertEquals(List(3) { backward }, sent)
        assertEquals(pressAndRelease, feedback)
    }

    /** 长按尚未生效就滑出按钮时，不应开始连发或误触单击。 */
    @Test
    fun holdNextFrame_dragOutsideBeforeLongPress_doesNotStepOrTriggerHaptics() {
        val next = compose.onNodeWithContentDescription("下一帧")
        next.performTouchInput {
            down(center)
            moveBy(Offset(-width * 2f, 0f))
        }
        compose.mainClock.advanceTimeBy(longPressMs + 200L)
        next.performTouchInput { up() }
        compose.mainClock.advanceTimeByFrame()

        assertTrue(sent.isEmpty())
        assertTrue(feedback.isEmpty())
    }

    /** 长按上一帧且控制层处于 `stepping = true` 时暂停追加步进指令，待 `stepping` 清除后恢复步进。 */
    @Test
    fun holdPreviousFrame_whileSteppingTrue_pausesRepeatUntilSteppingClears() {
        val previous = compose.onNodeWithContentDescription("上一帧")

        previous.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs + 50L)
        compose.runOnIdle { control = control.copy(stepping = true) }
        compose.mainClock.advanceTimeBy(500L)
        assertEquals(listOf(backward), sent)

        compose.runOnIdle { control = control.copy(stepping = false) }
        compose.mainClock.advanceTimeBy(200L)
        previous.performTouchInput { up() }

        assertEquals(listOf(backward, backward), sent)
    }

    /** 连续后退至首帧立即停止，手指移出已禁用的按钮后抬起才触发释放反馈。 */
    @Test
    fun holdPreviousFrame_atFirstFrame_stopsSteppingButWaitsForRelease() {
        val previous = compose.onNodeWithContentDescription("上一帧")
        previous.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs + 50L)
        compose.runOnIdle {
            control = control.copy(frame = FrameStepResult.Success(0L, atFirstFrame = true, atLastFrame = false))
        }
        compose.mainClock.advanceTimeByFrame()
        previous.assertIsNotEnabled()
        compose.onNodeWithContentDescription("下一帧").assertIsEnabled()
        previous.performTouchInput { moveBy(Offset(width * 2f, 0f)) }
        compose.mainClock.advanceTimeBy(500L)
        assertEquals(listOf(backward), sent)
        assertEquals(listOf(HapticFeedbackConstants.VIRTUAL_KEY), feedback)

        previous.performTouchInput { up() }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(pressAndRelease, feedback)
        assertEquals(listOf(backward), sent)
    }

    /** 引擎报告已无下一帧时，手指仍按住就不应触发释放反馈。 */
    @Test
    fun holdNextFrame_atLastFrame_stopsSteppingButWaitsForRelease() {
        val next = compose.onNodeWithContentDescription("下一帧")
        next.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs + 50L)
        compose.runOnIdle {
            val end = FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.AT_LAST_FRAME)
            control = control.copy(frame = end)
        }
        compose.mainClock.advanceTimeByFrame()
        next.assertIsNotEnabled()
        compose.onNodeWithContentDescription("上一帧").assertIsEnabled()
        compose.mainClock.advanceTimeBy(500L)
        assertEquals(listOf(forward), sent)
        assertEquals(listOf(HapticFeedbackConstants.VIRTUAL_KEY), feedback)

        next.performTouchInput { up() }
        compose.mainClock.advanceTimeByFrame()
        assertEquals(pressAndRelease, feedback)
        assertEquals(listOf(forward), sent)
    }

    /** 长按过程中收到系统取消触摸事件后立即停止连发，且后续单击仍可正常触发一次步进。 */
    @Test
    fun holdNextFrame_onTouchCancel_stopsRepeating() {
        val next = compose.onNodeWithContentDescription("下一帧")

        next.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs + 50L)
        next.performTouchInput { cancel() }
        compose.mainClock.advanceTimeBy(500L)
        assertEquals(listOf(forward), sent)

        next.performTouchInput { click() }
        assertEquals(listOf(forward, forward), sent)
        assertEquals(pressAndRelease, feedback)
    }
}
