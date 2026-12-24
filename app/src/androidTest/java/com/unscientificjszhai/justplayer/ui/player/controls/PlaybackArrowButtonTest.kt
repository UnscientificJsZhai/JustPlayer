package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 使用可控的 Compose 时钟验证底栏箭头的滑动方向、复位和重复点击行为。 */
@RunWith(AndroidJUnit4::class)
class PlaybackArrowButtonTest {
    @get:Rule
    val compose = createComposeRule()

    /** 同时点击四个按钮，双箭头应滑过中心，左右竖线向外回弹，动画结束后恢复原位。 */
    @Test
    fun arrows_click_slideAndReturnToRest() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalContentColor provides Color.White) {
                Row(Modifier.background(Color.Black)) {
                    PlaybackArrow.entries.forEach { arrow -> PlaybackArrowButton(arrow, enabled = true) {} }
                }
            }
        }
        val labels = listOf("上一项", "快退 10 秒", "快进 10 秒", "下一项")
        val initial = labels.map(::arrowPixels)
        labels.forEach { compose.onNodeWithContentDescription(it).performClick() }
        compose.mainClock.advanceTimeBy(160L)

        val moving = labels.map(::arrowPixels)
        assertTrue(moving.first().min() < initial.first().min())
        assertTrue(moving.last().max() > initial.last().max())
        for (index in 1..2) {
            assertTrue(0 !in initial[index] && 0 in moving[index])
        }
        compose.mainClock.advanceTimeBy(300L)
        assertEquals(initial, labels.map(::arrowPixels))
    }

    /** 动画播放中再次点击快进，两个操作均应立即执行，第二次动画在第一轮结束后仍在播放。 */
    @Test
    fun forward_repeatedClick_dispatchesImmediatelyAndRestartsAnimation() {
        var clicks = 0
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalContentColor provides Color.White) {
                Row(Modifier.background(Color.Black)) {
                    PlaybackArrowButton(PlaybackArrow.FORWARD, enabled = true) { clicks++ }
                }
            }
        }
        val forward = compose.onNodeWithContentDescription("快进 10 秒")
        forward.performClick()
        compose.mainClock.advanceTimeBy(220L)
        forward.performClick()
        compose.runOnIdle { assertEquals(2, clicks) }
        compose.mainClock.advanceTimeBy(160L)
        assertTrue(0 in arrowPixels("快进 10 秒"))
    }

    // 只取中线上的亮色像素，排除触摸波纹，并以按钮中心为原点。
    private fun arrowPixels(label: String): Set<Int> {
        val pixels = compose.onNodeWithContentDescription(label).captureToImage().toPixelMap()
        val threshold = 0.6f
        return (0 until pixels.width)
            .filter { pixels[it, pixels.height / 2].red > threshold }
            .mapTo(mutableSetOf()) { it - pixels.width / 2 }
    }
}
