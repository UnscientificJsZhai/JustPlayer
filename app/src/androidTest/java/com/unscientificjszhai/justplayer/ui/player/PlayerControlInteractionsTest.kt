package com.unscientificjszhai.justplayer.ui.player

import android.os.SystemClock
import android.view.HapticFeedbackConstants
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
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

/** 在无状态 [PlayerScreen] 与 [PlayerGestures] 上验证进度条动画、选轨意图、手势分区与控制层自动隐藏。 */
@Suppress("TooManyFunctions")
@RunWith(AndroidJUnit4::class)
class PlayerControlInteractionsTest {
    @get:Rule
    val compose = createComposeRule()

    /** 按住与松开进度条圆形光标时，光标直径应平滑放大至峰值并在松手后恢复初始大小。 */
    @Test
    fun progressSlider_pressAndReleaseThumb_animatesThumbDiameterUpAndBack() {
        val slider = showProgressAtMidpoint()
        compose.mainClock.autoAdvance = false
        try {
            val initial = thumbDiameterAfter(slider, 200L)
            slider.performTouchInput { down(center) }
            val growing = thumbDiameterAfter(slider, 96L)
            val held = thumbDiameterAfter(slider, 200L)
            slider.performTouchInput { up() }
            val shrinking = thumbDiameterAfter(slider, 96L)
            val released = thumbDiameterAfter(slider, 200L)

            assertTrue("按下时应逐渐放大", growing in (initial + 1)..<held)
            assertTrue("松手时应逐渐缩小", shrinking in (released + 1)..<held)
            assertEquals(initial, released)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 按住光标中心时应显示波纹，取消按压后波纹应消失，再按光标外接矩形的角时不应出现波纹。 */
    @Test
    fun progressSlider_downOnThumb_rendersRippleWhileTrackPressDoesNot() {
        val slider = showProgressAtMidpoint()
        // Android 的 RippleDrawable 不受 Compose 测试时钟控制，需要等待实际绘制结果。
        slider.performTouchInput { down(center) }
        try {
            compose.waitUntil("按住光标中心后应显示波纹", 2_000L) { hasRipple(slider) }
        } finally {
            slider.performTouchInput { cancel() }
        }
        compose.waitUntil("取消按压后波纹应消失", 2_000L) { !hasRipple(slider) }

        slider.performTouchInput { down(center + Offset(5.dp.toPx(), 5.dp.toPx())) }
        try {
            // 覆盖波纹起始动画，避免只检查尚未绘制波纹的首帧。
            val observeUntil = SystemClock.uptimeMillis() + 250L
            compose.waitUntil(2_000L) {
                assertFalse("落在光标圆外时不应触发波纹", hasRipple(slider))
                SystemClock.uptimeMillis() >= observeUntil
            }
        } finally {
            slider.performTouchInput { cancel() }
        }
    }

    /** 点击进度条左侧空白轨道位置时，分发目标位置小于中点的 `PlayerIntent.Seek`。 */
    @Test
    fun progressSlider_tapTrack_dispatchesSeekToTappedPosition() {
        val seeks = mutableListOf<Long>()
        val slider = showProgressAtMidpoint { seeks += it }

        slider.performTouchInput {
            down(Offset(width * 0.25f, centerY))
            up()
        }

        compose.runOnIdle { assertTrue("点击前半段轨道应定位到 30 秒之前", seeks.single() < 30_000L) }
    }

    /** 存在多条视频轨时打开轨道面板并点击第二轨，确认分发对应视频轨切换意图。 */
    @Test
    fun videoTrackPicker_multipleVideoTracks_clickSecondTrackDispatchesVideoIntent() {
        val main = EngineTrack("video/0", "主画面", selected = true)
        val second = EngineTrack("video/1", "第二角度", selected = false)
        val intents = mutableListOf<PlayerIntent>()
        val playback =
            PlaybackSessionState(
                status = PlaybackStatus.PLAYING,
                videoTracks = listOf(main, second),
                audioTracks = listOf(EngineTrack("audio/0", "原声", selected = true)),
            )
        compose.setContent { PlayerScreen(PlayerUiState(playback = playback), ControlState(), false, {}, intents::add) {} }

        compose.onNodeWithContentDescription("视频轨、音轨与字幕").performClick()
        compose.onNodeWithText(main.label).assertIsSelected()
        compose.onNodeWithText(second.label).assertIsNotSelected().performClick()

        compose.runOnIdle { assertEquals(listOf(PlayerIntent.Video(second.id)), intents) }
    }

    /** 仅有单条视频轨时打开轨道面板，确认不展示视频轨选项而仅保留音轨与字幕项。 */
    @Test
    fun videoTrackPicker_singleVideoTrack_omitsVideoTrackOptions() {
        val main = EngineTrack("video/0", "主画面", selected = true)
        val playback =
            PlaybackSessionState(
                status = PlaybackStatus.PLAYING,
                videoTracks = listOf(main),
                audioTracks = listOf(EngineTrack("audio/0", "原声", selected = true)),
                subtitleTracks = listOf(EngineTrack("spu/0", "中文字幕", selected = false)),
            )
        compose.setContent { PlayerScreen(PlayerUiState(playback = playback), ControlState(), false, {}, {}) {} }

        compose.onNodeWithContentDescription("音轨与字幕").performClick()

        compose.onNodeWithText(main.label).assertDoesNotExist()
        compose.onNodeWithText("原声").assertIsSelected()
        compose.onNodeWithText("中文字幕").assertIsNotSelected()
    }

    /** 关闭双击跳转手势后双击画面右侧，确认不会触发快进而改为切换播放/暂停。 */
    @Test
    fun playerGestures_doubleTapSeekDisabled_sideDoubleTapDispatchesTogglePlay() {
        val sent = mutableListOf<PlayerIntent>()
        compose.setContent {
            PlayerGestures(ControlSettings(doubleTapGestureEnabled = false), ControlState(), 20_000L, 120_000L, true, sent::add)
        }

        compose.onNodeWithTag("player-gestures").performTouchInput { doubleClick(Offset(width * 0.85f, centerY)) }

        compose.runOnIdle {
            assertFalse(sent.any { it is PlayerIntent.Seek })
            assertEquals(1, sent.count { it == PlayerIntent.TogglePlay })
        }
    }

    /** 开启单击播放模式后双击画面中央，首击切换播放状态，第二击仅呼出控制层不再切回。 */
    @Test
    fun playerGestures_tapPlaybackEnabled_centerDoubleTapTogglesPlayOnceAndShowsControls() {
        val sent = mutableListOf<PlayerIntent>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                PlayerGestures(ControlSettings(tapPlaybackEnabled = true), ControlState(), 20_000L, 120_000L, true, sent::add)
            }
            compose.mainClock.advanceTimeByFrame()

            compose.onNodeWithTag("player-gestures").performTouchInput { doubleClick(Offset(centerX, centerY)) }
            compose.mainClock.advanceTimeBy(400L)

            compose.runOnIdle {
                assertEquals(listOf(PlayerIntent.TogglePlay, PlayerIntent.Control(ControlAction.SetVisible(true))), sent)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 播放状态下长按画面并松手，确认成对分发 `HoldDoubleSpeed(true)` 与 `HoldDoubleSpeed(false)`。 */
    @Test
    fun playerGestures_longPressWhilePlaying_dispatchesHoldDoubleSpeedTrueThenFalse() {
        val sent = mutableListOf<PlayerIntent>()
        compose.setContent {
            PlayerGestures(ControlSettings(holdForDoubleSpeed = true), ControlState(), 20_000L, 120_000L, true, sent::add, playing = true)
        }

        compose.onNodeWithTag("player-gestures").performTouchInput { longClick() }

        compose.runOnIdle {
            assertEquals(
                listOf(
                    PlayerIntent.Control(ControlAction.HoldDoubleSpeed(true)),
                    PlayerIntent.Control(ControlAction.HoldDoubleSpeed(false)),
                ),
                sent,
            )
        }
    }

    /** 长按请求等待确认时无触感，两倍速生效与松手时各反馈一次。 */
    @Test
    fun playerGestures_longPressPerformsKeyHapticsOnlyAfterDoubleSpeedTakesEffect() {
        val feedback = mutableListOf<Int>()
        var control by mutableStateOf(ControlState())
        var longPressMs = 0L
        compose.setContent {
            longPressMs = LocalViewConfiguration.current.longPressTimeoutMillis
            RecordHapticFeedback(feedback) {
                PlayerGestures(ControlSettings(holdForDoubleSpeed = true), control, 20_000L, 120_000L, true, { intent ->
                    val hold = (intent as? PlayerIntent.Control)?.action as? ControlAction.HoldDoubleSpeed
                    if (hold != null) control = control.copy(holdingDoubleSpeed = hold.active)
                }, playing = true)
            }
        }

        val canvas = compose.onNodeWithTag("player-gestures")
        canvas.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs + 50L)
        compose.runOnIdle {
            assertTrue(control.holdingDoubleSpeed)
            assertTrue(feedback.isEmpty())
            control = control.copy(speed = 2f)
        }
        compose.runOnIdle { assertEquals(listOf(HapticFeedbackConstants.VIRTUAL_KEY), feedback) }
        canvas.performTouchInput { up() }
        compose.runOnIdle {
            assertEquals(listOf(HapticFeedbackConstants.VIRTUAL_KEY, HapticFeedbackConstants.VIRTUAL_KEY_RELEASE), feedback)
        }
    }

    /** 长按已发起加速请求但引擎尚未确认两倍速前松手时，按下与松开均不触发按键触感。 */
    @Test
    fun playerGestures_releaseBeforeDoubleSpeedTakesEffect_doesNotPerformKeyHaptics() {
        val feedback = mutableListOf<Int>()
        var control by mutableStateOf(ControlState())
        var longPressMs = 0L
        compose.setContent {
            longPressMs = LocalViewConfiguration.current.longPressTimeoutMillis
            RecordHapticFeedback(feedback) {
                PlayerGestures(ControlSettings(holdForDoubleSpeed = true), control, 20_000L, 120_000L, true, { intent ->
                    val hold = (intent as? PlayerIntent.Control)?.action as? ControlAction.HoldDoubleSpeed
                    if (hold != null) control = control.copy(holdingDoubleSpeed = hold.active)
                }, playing = true)
            }
        }

        val canvas = compose.onNodeWithTag("player-gestures")
        canvas.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(longPressMs + 50L)
        compose.runOnIdle {
            assertTrue(control.holdingDoubleSpeed)
            assertTrue(feedback.isEmpty())
        }
        canvas.performTouchInput { up() }
        compose.runOnIdle {
            assertFalse(control.holdingDoubleSpeed)
            assertTrue(feedback.isEmpty())
        }
    }

    /** 横向微动距离小于系统触摸阈值时，不触发滑动预览也不提交定位意图。 */
    @Test
    fun playerGestures_subSlopHorizontalMove_doesNotDispatchPreviewOrSeek() {
        val sent = mutableListOf<PlayerIntent>()
        var touchSlop = 0f
        compose.setContent {
            touchSlop = LocalViewConfiguration.current.touchSlop
            PlayerGestures(ControlSettings(), ControlState(visible = false), 30_000L, 120_000L, true, sent::add, playing = true)
        }

        compose.onNodeWithTag("player-gestures").performTouchInput {
            down(center)
            moveBy(Offset(touchSlop / 2f, 0f))
            up()
        }

        compose.runOnIdle {
            assertTrue(sent.none { it is PlayerIntent.Seek })
            assertTrue(sent.none { (it as? PlayerIntent.Control)?.action is ControlAction.ScrubPreview })
        }
    }

    /** 播放中向右横向拖动超过视口 40% 后松手，确认展示预览 HUD 且松手提交继续播放的定位意图。 */
    @Test
    fun playerGestures_horizontalDragWhilePlaying_dispatchesScrubPreviewAndResumingSeek() {
        val sent = mutableListOf<PlayerIntent>()
        var touchSlop = 0f
        compose.setContent {
            touchSlop = LocalViewConfiguration.current.touchSlop
            var controls by remember { mutableStateOf(ControlState(visible = false)) }
            PlayerScreen(
                PlayerUiState(
                    settings = AppSettings(control = ControlSettings()),
                    playback = PlaybackSessionState(PlaybackStatus.PLAYING, 30_000L, 120_000L, true),
                ),
                controls,
                false,
                {},
                { action ->
                    val preview = (action as? PlayerIntent.Control)?.action as? ControlAction.ScrubPreview
                    if (preview != null) controls = controls.copy(scrubPreviewMs = preview.targetMs, scrubDeltaMs = preview.deltaMs)
                    sent += action
                },
            ) {}
        }

        val canvas = compose.onNodeWithTag("player-gestures")
        canvas.performTouchInput {
            down(center)
            moveBy(Offset(width * 0.4f + touchSlop, 0f))
        }
        compose.onNodeWithText("/", substring = true).assertIsDisplayed()
        canvas.performTouchInput { up() }

        compose.runOnIdle {
            val seek = sent.filterIsInstance<PlayerIntent.Seek>().single()
            assertEquals(78_000.0, seek.position.toDouble(), 2.0)
            assertTrue(seek.resumePlayback)
        }
    }

    /** 暂停态向左横向拖动 20% 后松手，确认提交保持暂停的定位意图。 */
    @Test
    fun playerGestures_horizontalDragWhilePaused_dispatchesNonResumingSeek() {
        val sent = mutableListOf<PlayerIntent>()
        var touchSlop = 0f
        compose.setContent {
            touchSlop = LocalViewConfiguration.current.touchSlop
            PlayerGestures(ControlSettings(), ControlState(visible = false), 30_000L, 120_000L, true, sent::add, playing = false)
        }

        compose.onNodeWithTag("player-gestures").performTouchInput {
            down(center)
            moveBy(Offset(-width * 0.2f - touchSlop, 0f))
            up()
        }

        compose.runOnIdle {
            val seek = sent.filterIsInstance<PlayerIntent.Seek>().single()
            assertEquals(6_000.0, seek.position.toDouble(), 2.0)
            assertFalse(seek.resumePlayback)
        }
    }

    /** 暂停态推进超过自动隐藏时长后，不应分发隐藏控制层意图。 */
    @Test
    fun playerScreen_pausedBeyondTimeout_doesNotDispatchHideControls() {
        val timeoutMs = DEFAULT_CONTROLS_AUTO_HIDE_MS.toLong()
        val sent = mutableListOf<PlayerIntent>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                CompositionLocalProvider(LocalControlsTimeoutMs provides { timeoutMs }) {
                    PlayerScreen(
                        PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PAUSED, 20_000L, 120_000L, true)),
                        ControlState(visible = true),
                        false,
                        {},
                        sent::add,
                    ) {}
                }
            }
            compose.mainClock.advanceTimeBy(timeoutMs + 1_000L)

            assertFalse(PlayerIntent.Control(ControlAction.SetVisible(false)) in sent)
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 播放中无操作持续超过自动隐藏时长时，应分发 `SetVisible(false)` 隐藏控制层。 */
    @Test
    fun playerScreen_playingIdleBeyondTimeout_dispatchesSetVisibleFalse() {
        val timeoutMs = DEFAULT_CONTROLS_AUTO_HIDE_MS.toLong()
        val sent = mutableListOf<PlayerIntent>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                CompositionLocalProvider(LocalControlsTimeoutMs provides { timeoutMs }) {
                    PlayerScreen(
                        PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 20_000L, 120_000L, true)),
                        ControlState(visible = true),
                        false,
                        {},
                        sent::add,
                    ) {}
                }
            }
            compose.mainClock.advanceTimeBy(timeoutMs + 200L)

            compose.runOnIdle { assertTrue(PlayerIntent.Control(ControlAction.SetVisible(false)) in sent) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 无障碍超时返回 `Long.MAX_VALUE` 时，播放中推进多倍默认时长仍保持控制层常驻。 */
    @Test
    fun playerScreen_infiniteControlsTimeout_doesNotDispatchHideControls() {
        val sent = mutableListOf<PlayerIntent>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                CompositionLocalProvider(LocalControlsTimeoutMs provides { Long.MAX_VALUE }) {
                    PlayerScreen(
                        PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 12_000L, 60_000L, true)),
                        ControlState(visible = true),
                        false,
                        {},
                        sent::add,
                    ) {}
                }
            }
            compose.mainClock.advanceTimeBy(DEFAULT_CONTROLS_AUTO_HIDE_MS.toLong() * 3)

            assertFalse(PlayerIntent.Control(ControlAction.SetVisible(false)) in sent)
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 点击顶部快捷操作栏中的逐帧查看开关，确认分发 `ToggleFrameStepMode` 动作。 */
    @Test
    fun playerScreen_clickFrameStepToggle_dispatchesToggleFrameStepMode() {
        val sent = mutableListOf<PlayerIntent>()
        compose.setContent {
            PlayerScreen(
                PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PAUSED, 10_000L, 100_000L, true)),
                ControlState(),
                false,
                {},
                sent::add,
            ) {}
        }

        compose.onNodeWithTag("player-current-time").assertIsDisplayed()
        compose.onNodeWithText("00:10").assertIsDisplayed()
        compose.onNodeWithText("01:40").assertIsDisplayed()
        compose.onNodeWithContentDescription("逐帧查看").performClick()

        compose.runOnIdle { assertEquals(listOf(PlayerIntent.Control(ControlAction.ToggleFrameStepMode)), sent) }
    }

    private fun showProgressAtMidpoint(onSeek: (Long) -> Unit = {}): SemanticsNodeInteraction {
        compose.setContent {
            PlayerScreen(
                PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PAUSED, 30_000L, 60_000L, true)),
                ControlState(),
                false,
                {},
                { if (it is PlayerIntent.Seek) onSeek(it.position) },
            ) {}
        }
        return compose.onNodeWithTag("player-progress-slider")
    }

    private fun thumbDiameterAfter(
        slider: SemanticsNodeInteraction,
        millis: Long,
    ): Int {
        compose.mainClock.advanceTimeBy(millis)
        val pixels = slider.captureToImage().toPixelMap()
        val x = pixels.width / 2
        val threshold = pixels[x, pixels.height / 2].luminance() / 2
        return (x - 1..x + 1).map { column ->
            (0 until pixels.height).count { pixels[column, it].luminance() > threshold }
        }.sorted()[1]
    }

    private fun hasRipple(slider: SemanticsNodeInteraction): Boolean {
        val pixels = slider.captureToImage().toPixelMap()
        val y = (pixels.height / 2 - with(compose.density) { 10.dp.roundToPx() }).coerceAtLeast(0)
        val background = pixels[0, y]
        return (0 until pixels.width).count { pixels[it, y] != background } >= 3
    }
}
