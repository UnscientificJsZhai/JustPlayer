package com.unscientificjszhai.justplayer.ui.player

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.ExternalSubtitle
import com.unscientificjszhai.justplayer.player.engine.EngineTrack
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.player.controls.ControlAction
import com.unscientificjszhai.justplayer.ui.player.controls.ControlState
import com.unscientificjszhai.justplayer.ui.player.controls.PlayerGestures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态播放器控件上验证倍速按钮、外挂轨道卸载、延迟加载动画、画幅旋转按钮及双指缩放手势。 */
@RunWith(AndroidJUnit4::class)
class PlayerNewControlsAndTracksTest {
    @get:Rule
    val compose = createComposeRule()

    /** 长按倍速按钮并横向拖动调速后再拖回 1.00×，确认速度标签保持等宽且直到松手才隐藏。 */
    @Test
    fun speedButton_longPressAndHorizontalDrag_keepsFixedWidthLabelUntilRelease() {
        var control by mutableStateOf(ControlState(speed = 1f))
        var longPressMs = 0L
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                longPressMs = LocalViewConfiguration.current.longPressTimeoutMillis
                PlayerScreen(
                    PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 10_000L, 60_000L, true)),
                    control,
                    false,
                    {},
                    { intent ->
                        val speed = (intent as? PlayerIntent.Control)?.action as? ControlAction.Speed
                        if (speed != null) control = control.copy(speed = speed.value)
                    },
                ) {}
            }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("player-speed-label", useUnmergedTree = true).assertDoesNotExist()

            val speedBtn = compose.onNodeWithTag("player-speed")
            speedBtn.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(longPressMs + 50L)
            val unityWidth =
                compose.onNodeWithTag(
                    "player-speed-label",
                    useUnmergedTree = true,
                ).assertIsDisplayed().fetchSemanticsNode().boundsInWindow.width

            speedBtn.performTouchInput { moveBy(Offset(40.dp.toPx(), 0f)) }
            compose.mainClock.advanceTimeByFrame()
            val fasterWidth =
                compose.onNodeWithTag(
                    "player-speed-label",
                    useUnmergedTree = true,
                ).assertIsDisplayed().fetchSemanticsNode().boundsInWindow.width

            speedBtn.performTouchInput { moveBy(Offset(-40.dp.toPx(), 0f)) }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("player-speed-label", useUnmergedTree = true).assertIsDisplayed()

            speedBtn.performTouchInput { up() }
            compose.mainClock.advanceTimeByFrame()

            assertEquals("不同倍速文字应保持固定宽度避免抖动", unityWidth, fasterWidth, 1f)
            assertEquals(1f, control.speed, 0.001f)
            compose.onNodeWithTag("player-speed-label", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 轨道选择面板同时展示内嵌与外挂轨道时，仅外挂音轨和外挂字幕提供取消加载按钮并分发移除意图。 */
    @Test
    fun subtitleSelectionSheet_internalAndExternalTracks_showsRemoveButtonsOnlyOnExternalTracks() {
        val intents = mutableListOf<PlayerIntent>()
        compose.setContent { SubtitleSelectionSheet(sampleTrackState(), intents::add) {} }

        compose.onNode(hasContentDescription("取消加载 日语原声")).assertDoesNotExist()
        compose.onNode(hasContentDescription("取消加载 简中特效")).assertDoesNotExist()
        compose.onNode(hasContentDescription("取消加载 commentary.flac")).performScrollTo().assertIsDisplayed().performTouchInput { click() }
        compose.onNode(hasContentDescription("取消加载 custom.srt")).performScrollTo().assertIsDisplayed().performTouchInput { click() }

        compose.runOnIdle {
            assertEquals(
                listOf(
                    PlayerIntent.RemoveExternalAudio("ext-audio:1"),
                    PlayerIntent.RemoveExternalSubtitle("content://subs/custom.srt"),
                ),
                intents,
            )
        }
    }

    /** 在轨道选择面板中点击本地加载音轨和手动选择本地字幕入口，分别分发对应选择器意图。 */
    @Test
    fun subtitleSelectionSheet_clickLocalLoaders_dispatchesPickAudioAndPickSubtitleIntents() {
        val intents = mutableListOf<PlayerIntent>()
        compose.setContent { SubtitleSelectionSheet(sampleTrackState(), intents::add) {} }

        compose.onNodeWithText("加载本地音轨").performScrollTo().assertIsDisplayed().performTouchInput { click() }
        compose.onNodeWithText("手动选择本地字幕").performScrollTo().assertIsDisplayed().performTouchInput { click() }

        compose.runOnIdle { assertEquals(listOf(PlayerIntent.PickAudioFile, PlayerIntent.PickSubtitleFile), intents) }
    }

    /** 状态从 `OPENING` 连续过渡到 `BUFFERING` 时，累计等待满 250 ms 后显示加载动画，恢复播放立即隐藏。 */
    @Test
    fun playerScreen_openingThenBuffering_showsLoadingIndicatorAfterCumulative250Ms() {
        var playback by mutableStateOf(PlaybackSessionState(PlaybackStatus.OPENING))
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { PlayerScreen(PlayerUiState(playback = playback), ControlState(), false, {}, {}) {} }
            val indicator = compose.onNodeWithTag("player-loading-indicator")

            compose.mainClock.advanceTimeBy(96L)
            indicator.assertDoesNotExist()

            compose.runOnIdle { playback = playback.copy(status = PlaybackStatus.BUFFERING) }
            compose.mainClock.advanceTimeBy(144L)
            indicator.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(32L)
            indicator.assertIsDisplayed()

            compose.runOnIdle { playback = playback.copy(status = PlaybackStatus.PLAYING) }
            compose.mainClock.advanceTimeByFrame()
            indicator.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 滑动预览 HUD 显示期间发生持续 IO 缓冲，加载动画出现时不与 HUD 重叠且不引起 HUD 纵向位移。 */
    @Test
    fun playerScreen_ioBufferingDuringScrubPreview_keepsLoadingIndicatorOutsideHud() {
        var playback by mutableStateOf(PlaybackSessionState(PlaybackStatus.PLAYING, 9_000L, 5_400_000L, true, ioBuffering = false))
        val control = ControlState(visible = true, scrubPreviewMs = 9_000L, scrubDeltaMs = 5_000L)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { PlayerScreen(PlayerUiState(playback = playback), control, false, {}, {}) {} }
            compose.mainClock.advanceTimeBy(200L)
            val hudBefore = compose.onNodeWithTag("player-hud").assertIsDisplayed().fetchSemanticsNode().boundsInWindow

            compose.runOnIdle { playback = playback.copy(ioBuffering = true) }
            compose.mainClock.advanceTimeBy(288L)

            val hudDuring = compose.onNodeWithTag("player-hud").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val loadingBounds = compose.onNodeWithTag("player-loading-indicator").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertFalse("原生加载动画不应与中央预览 HUD 重叠", hudDuring.overlaps(loadingBounds))
            assertEquals("加载动画出现不应导致 HUD 纵向位移", hudBefore.top, hudDuring.top, 1f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 滑动预览时间戳从分钟级跨越至小时级时，HUD 宽度、左侧当前时间宽度及进度滑块左右边界保持稳定。 */
    @Test
    fun playerScreen_crossHourScrubPreview_preservesHudWidthAndSliderBounds() {
        val playback = PlaybackSessionState(PlaybackStatus.PLAYING, 9_000L, 5_400_000L, true)
        var control by mutableStateOf(ControlState(visible = true, scrubPreviewMs = 9_000L, scrubDeltaMs = 5_000L))
        compose.setContent { PlayerScreen(PlayerUiState(playback = playback), control, false, {}, {}) {} }

        val hudBefore = compose.onNodeWithTag("player-hud").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val currentBefore = compose.onNodeWithTag("player-current-time").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val sliderBefore = compose.onNodeWithTag("player-progress-slider").assertIsDisplayed().fetchSemanticsNode().boundsInWindow

        compose.runOnIdle { control = control.copy(scrubPreviewMs = 3_912_000L, scrubDeltaMs = -754_000L) }

        val hudAfter = compose.onNodeWithTag("player-hud").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val currentAfter = compose.onNodeWithTag("player-current-time").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val sliderAfter = compose.onNodeWithTag("player-progress-slider").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        assertEquals(hudBefore.width, hudAfter.width, 1f)
        assertEquals(currentBefore.width, currentAfter.width, 1f)
        assertEquals(sliderBefore.left, sliderAfter.left, 1f)
        assertEquals(sliderBefore.right, sliderAfter.right, 1f)
    }

    /** 点击底栏右下角画面比例按钮时，分发 `ControlAction.CycleScale`。 */
    @Test
    fun playerScreen_clickAspectRatioButton_dispatchesCycleScale() {
        val actions = mutableListOf<ControlAction>()
        compose.setContent {
            PlayerScreen(
                PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 20_000L, 120_000L, true)),
                ControlState(),
                false,
                {},
                { if (it is PlayerIntent.Control) actions += it.action },
            ) {}
        }

        compose.onNodeWithTag("player-aspect-ratio").assertIsDisplayed().performClick()

        compose.runOnIdle { assertEquals(listOf(ControlAction.CycleScale), actions) }
    }

    /** 在横屏视口下点击旋转屏幕按钮，确认分发携带 `currentlyLandscape = true` 的 `RotateScreen`。 */
    @Test
    fun playerScreen_clickRotateButtonInLandscape_dispatchesRotateScreenWithLandscapeTrue() {
        val actions = mutableListOf<ControlAction>()
        compose.setContent {
            val landscapeConfig = Configuration(LocalConfiguration.current).apply { orientation = Configuration.ORIENTATION_LANDSCAPE }
            CompositionLocalProvider(LocalConfiguration provides landscapeConfig) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(640.dp, 360.dp))) {
                    PlayerScreen(
                        PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 20_000L, 120_000L, true)),
                        ControlState(),
                        false,
                        {},
                        { if (it is PlayerIntent.Control) actions += it.action },
                    ) {}
                }
            }
        }

        compose.onNodeWithTag("player-rotate-screen").assertIsDisplayed().performClick()

        compose.runOnIdle { assertEquals(listOf(ControlAction.RotateScreen(currentlyLandscape = true)), actions) }
    }

    /** 双指缩放设置关闭时，在播放画布上执行双指外张不产生任何 `Zoom` 动作。 */
    @Test
    fun playerGestures_pinchZoomDisabled_ignoresOutwardPinch() {
        val zoomEvents = mutableListOf<ControlAction.Zoom>()
        compose.setContent {
            Box(Modifier.size(400.dp, 300.dp)) {
                PlayerGestures(
                    preferences = ControlSettings(pinchToZoomEnabled = false),
                    control = ControlState(visible = false),
                    positionMs = 10_000L,
                    durationMs = 60_000L,
                    seekable = true,
                    send = { intent ->
                        ((intent as? PlayerIntent.Control)?.action as? ControlAction.Zoom)?.let(zoomEvents::add)
                    },
                )
            }
        }

        compose.onNodeWithTag("player-gestures").performTouchInput {
            pinch(
                start0 = Offset(width * 0.4f, centerY),
                end0 = Offset(width * 0.2f, centerY),
                start1 = Offset(width * 0.6f, centerY),
                end1 = Offset(width * 0.8f, centerY),
            )
        }

        compose.runOnIdle { assertTrue("关闭双指缩放时不应触发缩放命令", zoomEvents.isEmpty()) }
    }

    /** 双指缩放设置开启时，双指外张应分发倍率大于 1.2 的 `Zoom` 动作且松手后 `pinching` 置为 `false`。 */
    @Test
    fun playerGestures_pinchZoomEnabled_outwardPinchDispatchesZoomFactorAboveOne() {
        var control by mutableStateOf(ControlState(visible = false))
        val zoomEvents = mutableListOf<ControlAction.Zoom>()
        compose.setContent {
            Box(Modifier.size(400.dp, 300.dp)) {
                PlayerGestures(
                    preferences = ControlSettings(pinchToZoomEnabled = true),
                    control = control,
                    positionMs = 10_000L,
                    durationMs = 60_000L,
                    seekable = true,
                    send = { intent ->
                        val zoom = (intent as? PlayerIntent.Control)?.action as? ControlAction.Zoom
                        if (zoom != null) {
                            zoomEvents += zoom
                            control = control.copy(zoom = zoom.factor)
                        }
                    },
                )
            }
        }

        compose.onNodeWithTag("player-gestures").performTouchInput {
            pinch(
                start0 = Offset(width * 0.4f, centerY),
                end0 = Offset(width * 0.2f, centerY),
                start1 = Offset(width * 0.6f, centerY),
                end1 = Offset(width * 0.8f, centerY),
            )
        }

        compose.runOnIdle {
            assertTrue("开启双指缩放后应触发缩放命令", zoomEvents.isNotEmpty())
            assertTrue("双指外张应放大画面", zoomEvents.last().factor > 1.2f)
            assertFalse("松手后 pinching 标记应置假", zoomEvents.last().pinching)
        }
    }

    private fun sampleTrackState(): PlayerUiState =
        PlayerUiState(
            playback =
                PlaybackSessionState(
                    status = PlaybackStatus.PLAYING,
                    audioTracks =
                        listOf(
                            EngineTrack(id = "audio/1", label = "日语原声", selected = false),
                            EngineTrack(
                                id = "ext-audio:1/1",
                                label = "commentary.flac",
                                selected = true,
                                external = true,
                                externalSourceId = "ext-audio:1",
                            ),
                        ),
                    subtitleTracks =
                        listOf(
                            EngineTrack(id = "spu/1", label = "简中特效", selected = false),
                            EngineTrack(
                                id = "ext:1",
                                label = "custom.srt",
                                selected = true,
                                external = true,
                                externalSourceId = "ext:1",
                            ),
                        ),
                ),
            customSubtitles = listOf(ExternalSubtitle("content://subs/custom.srt", "custom.srt", "zh-Hans")),
            loadedExternalSubtitles = mapOf("content://subs/custom.srt" to "ext:1"),
            chosenSubtitle = "content://subs/custom.srt",
            chosenExternalTrackId = "ext:1",
            chosenExternalName = "custom.srt",
        )
}
