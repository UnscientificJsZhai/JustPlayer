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

/** 用可控时钟验证逐帧箭头的触摸手势、反馈和实际发出的播放器指令。 */
@RunWith(AndroidJUnit4::class)
class FrameControlsTest {
    @get:Rule val compose = createComposeRule()

    private var control by mutableStateOf(ControlState(frameStepEnabled = true))
    private val sent = mutableListOf<PlayerIntent>()
    private val feedback = mutableListOf<HapticFeedbackType>()
    private val forward = PlayerIntent.Control(ControlAction.Step(FrameStepDirection.FORWARD))
    private val backward = PlayerIntent.Control(ControlAction.Step(FrameStepDirection.BACKWARD))
    private var longPressMs = 0L

    @Before
    fun showPausedFrames() {
        val playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, positionMs = 1_000L, seekable = true)
        val haptics = object : HapticFeedback {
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

    @After
    fun restoreClock() {
        compose.mainClock.autoAdvance = true
    }

    /** 长按达到阈值时才开始，之后一秒前进六帧，松手无额外点击，后续点按仍只退一帧。 */
    @Test
    fun holdRepeatsAtSixFramesPerSecondAndReleaseDoesNotClick() {
        val next = compose.onNodeWithContentDescription("下一帧")
        next.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs - 60L)
        assertTrue(sent.isEmpty())
        assertTrue(feedback.isEmpty())
        compose.mainClock.advanceTimeBy(100L)
        assertEquals(listOf(forward), sent)
        assertEquals(listOf(HapticFeedbackType.LongPress), feedback)

        compose.mainClock.advanceTimeBy(1_000L)
        assertEquals(List(7) { forward }, sent)
        next.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(500L)
        assertEquals(List(7) { forward }, sent)
        compose.onNodeWithContentDescription("上一帧").performTouchInput { click() }
        assertEquals(List(7) { forward } + backward, sent)
        assertEquals(listOf(HapticFeedbackType.LongPress), feedback)
    }

    /** 长按后退时不堆积渲染请求，渲染完成后继续，首帧处停止。 */
    @Test
    fun backwardHoldWaitsForRenderingAndStopsAtFirstFrame() {
        val previous = compose.onNodeWithContentDescription("上一帧")
        previous.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs + 50L)
        assertEquals(listOf(backward), sent)
        compose.runOnIdle { control = control.copy(stepping = true) }
        compose.mainClock.advanceTimeBy(500L)
        assertEquals(listOf(backward), sent)

        compose.runOnIdle { control = control.copy(stepping = false) }
        compose.mainClock.advanceTimeBy(200L)
        assertEquals(listOf(backward, backward), sent)
        compose.runOnIdle {
            control = control.copy(frame = FrameStepResult.Success(0L, atFirstFrame = true, atLastFrame = false))
        }
        compose.mainClock.advanceTimeBy(500L)
        previous.assertIsNotEnabled().performTouchInput { up() }
        compose.onNodeWithContentDescription("下一帧").assertIsEnabled()
        assertEquals(listOf(backward, backward), sent)
        assertEquals(listOf(HapticFeedbackType.LongPress), feedback)
    }

    /** 系统取消触摸后停止连续步进，下一次按压可正常响应。 */
    @Test
    fun cancellationStopsRepeating() {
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
