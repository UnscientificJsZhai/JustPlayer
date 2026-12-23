package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 验证底栏播放按钮的状态同步和错位滑动效果。 */
@RunWith(AndroidJUnit4::class)
class PlayPauseButtonTest {
    @get:Rule
    val compose = createComposeRule()

    /** 开始播放后，暂停图标左竖条先于右竖条上滑，最终两条顶端对齐，暂停后恢复播放三角形。 */
    @Test
    fun playPause_statusChanges_staggersBarsAndRestoresPlayIcon() {
        var status by mutableStateOf(PlaybackStatus.PAUSED)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            Box(Modifier.background(Color.Black)) {
                PlayPauseButton(status) {
                    status = if (status == PlaybackStatus.PAUSED) PlaybackStatus.PLAYING else PlaybackStatus.PAUSED
                }
            }
        }
        val play = compose.onNodeWithContentDescription("播放")
        val pause = compose.onNodeWithContentDescription("暂停")
        val initial = play.captureToImage().toPixelMap()
        assertTrue(initial.centerIsLit())
        play.performClick()
        compose.mainClock.advanceTimeBy(208L)

        val moving = pause.captureToImage().toPixelMap()
        assertTrue(moving.barTop(left = true) < moving.barTop(left = false))
        compose.mainClock.advanceTimeBy(200L)
        val settled = pause.captureToImage().toPixelMap()
        assertTrue(settled.barTop(left = true) < moving.barTop(left = true))
        assertEquals(settled.barTop(left = true), settled.barTop(left = false))
        assertTrue(!settled.centerIsLit())

        pause.performClick()
        compose.mainClock.advanceTimeBy(350L)
        assertTrue(play.captureToImage().toPixelMap().centerIsLit())
    }

    /** 加载完成后显示暂停键，点击未获确认时保持原图标，状态快速反转时最终与最新状态一致。 */
    @Test
    fun playPause_rapidReversal_followsConfirmedStatus() {
        var status by mutableStateOf(PlaybackStatus.OPENING)
        var clicks = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            Box(Modifier.background(Color.Black)) {
                PlayPauseButton(status) { clicks++ }
            }
        }
        compose.onNodeWithContentDescription("播放").assertIsNotEnabled()
        compose.runOnIdle { status = PlaybackStatus.BUFFERING }
        compose.mainClock.advanceTimeByFrame()
        val pause = compose.onNodeWithContentDescription("暂停")
        pause.performClick()
        compose.mainClock.advanceTimeBy(350L)
        compose.runOnIdle { assertEquals(1, clicks) }
        assertTrue(!pause.captureToImage().toPixelMap().centerIsLit())

        compose.runOnIdle { status = PlaybackStatus.PAUSED }
        compose.mainClock.advanceTimeBy(144L)
        compose.onNodeWithContentDescription("播放").performClick()
        compose.runOnIdle {
            assertEquals(2, clicks)
            status = PlaybackStatus.PLAYING
        }
        compose.mainClock.advanceTimeBy(220L)
        val settled = pause.captureToImage().toPixelMap()
        assertEquals(settled.barTop(left = true), settled.barTop(left = false))
        assertTrue(!settled.centerIsLit())
    }

    private fun PixelMap.centerIsLit(): Boolean = this[width / 2, height / 2].red > 0.5f

    private fun PixelMap.barTop(left: Boolean): Int {
        val offset = width / 10
        val x = width / 2 + if (left) -offset else offset
        val threshold = 0.2f
        return (0 until height).first { y -> this[x, y].red > threshold }
    }
}
