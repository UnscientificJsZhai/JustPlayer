package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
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
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在可控虚拟时钟上验证无状态 [FrameControls] 的长按连发、渲染背压、首帧禁用与取消停止行为。 */
@RunWith(AndroidJUnit4::class)
class FrameControlsTest {
    @get:Rule
    val compose = createComposeRule()

    private var control by mutableStateOf(ControlState(frameStepEnabled = true))
    private val sent = mutableListOf<PlayerIntent>()
    private val feedback = mutableListOf<HapticFeedbackType>()
    private val forward = PlayerIntent.Control(ControlAction.Step(FrameStepDirection.FORWARD))
    private val backward = PlayerIntent.Control(ControlAction.Step(FrameStepDirection.BACKWARD))
    private var longPressMs = 0L

    /** 挂载暂停态逐帧控制条并接管虚拟时钟与触觉反馈替身。 */
    @Before
    fun setUp() {
        val playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, positionMs = 1_000L, seekable = true)
        val haptics =
            object : HapticFeedback {
                override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                    feedback += hapticFeedbackType
                }
            }
        compose.setContent {
            longPressMs = LocalViewConfiguration.current.longPressTimeoutMillis
            CompositionLocalProvider(LocalHapticFeedback provides haptics) {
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

    /** 长按下一帧超过阈值后触发一次长按触觉反馈，每秒连续发出 6 次步进指令，松手后立即停止且不误触单击。 */
    @Test
    fun holdNextFrame_pastLongPressTimeout_repeatsSixTimesPerSecondUntilReleased() {
        val next = compose.onNodeWithContentDescription("下一帧")

        next.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs + 40L)
        compose.mainClock.advanceTimeBy(1_000L)
        next.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(500L)

        assertEquals(List(7) { forward }, sent)
        assertEquals(listOf(HapticFeedbackType.LongPress), feedback)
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

    /** 控制状态到达首帧结果时，上一帧按钮应禁用而下一帧按钮保持可用。 */
    @Test
    fun frameControls_atFirstFrameResult_disablesPreviousFrameButton() {
        compose.runOnIdle {
            control = control.copy(frame = FrameStepResult.Success(0L, atFirstFrame = true, atLastFrame = false))
        }
        compose.mainClock.advanceTimeByFrame()

        compose.onNodeWithContentDescription("上一帧").assertIsNotEnabled()
        compose.onNodeWithContentDescription("下一帧").assertIsEnabled()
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
    }
}
