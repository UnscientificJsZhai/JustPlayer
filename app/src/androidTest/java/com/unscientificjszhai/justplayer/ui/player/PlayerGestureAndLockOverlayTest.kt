package com.unscientificjszhai.justplayer.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.player.controls.ControlAction
import com.unscientificjszhai.justplayer.ui.player.controls.ControlState
import com.unscientificjszhai.justplayer.ui.player.controls.PlaybackButtonBar
import com.unscientificjszhai.justplayer.ui.player.controls.PlayerGestures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态 [PlayerScreen] 与 [PlayerGestures] 上验证手势响应、底栏响应式排布、锁屏解锁入口与淡出动画。 */
@Suppress("TooManyFunctions")
@RunWith(AndroidJUnit4::class)
class PlayerGestureAndLockOverlayTest {
    @get:Rule
    val compose = createComposeRule()

    /** 控制层隐藏时通过无障碍点击“显示播放控件”，确认分发 `ToggleVisible` 意图。 */
    @Test
    fun playerScreen_hiddenControls_accessibilityOnClickDispatchesToggleVisible() {
        val intents = mutableListOf<PlayerIntent>()
        compose.setContent { PlayerScreen(PlayerUiState(), ControlState(visible = false), false, {}, intents::add) {} }

        compose.onNodeWithContentDescription("显示播放控件").performSemanticsAction(SemanticsActions.OnClick)

        compose.runOnIdle { assertEquals(listOf(PlayerIntent.Control(ControlAction.ToggleVisible)), intents) }
    }

    /** 锁定且隐藏控制层时通过键盘聚焦并按下回车键，确认左右两个解锁按钮同时显示并水平对齐。 */
    @Test
    fun playerScreen_lockedAndHidden_enterKeyRevealsAlignedUnlockButtons() {
        var control by mutableStateOf(ControlState(locked = true, visible = false))
        compose.setContent {
            PlayerScreen(
                PlayerUiState(),
                control,
                false,
                {},
                { intent ->
                    if (intent == PlayerIntent.Control(ControlAction.ToggleVisible)) {
                        control = control.copy(visible = true)
                    }
                },
            ) {}
        }

        compose
            .onNodeWithContentDescription("显示解锁按钮")
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .performKeyInput { pressKey(Key.Enter) }

        val leftUnlock = compose.onNodeWithTag("player-unlock-left").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val rightUnlock = compose.onNodeWithTag("player-unlock-right").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        assertTrue("左解锁按钮应在右解锁按钮左侧", leftUnlock.right < rightUnlock.left)
        assertEquals("左右解锁按钮应垂直居中对齐", leftUnlock.center.y, rightUnlock.center.y, 2f)
    }

    /** 320 dp 窄屏视口下底栏暂停按钮应保持水平居中，且所有操作按钮满足最小触摸热区并互不重叠。 */
    @Test
    fun playerScreen_narrow320DpViewport_centersPauseAndAvoidsButtonOverlap() {
        var contentDensity = compose.density
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 360.dp))) {
                contentDensity = LocalDensity.current
                CompositionLocalProvider(LocalPlayerSafeDrawingInsets provides WindowInsets(0)) {
                    PlayerScreen(
                        PlayerUiState(
                            playback = PlaybackSessionState(PlaybackStatus.PLAYING, 10_000L, 60_000L, true),
                            settings = AppSettings(control = ControlSettings(showSeekStepButtons = true)),
                        ),
                        ControlState(),
                        false,
                        {},
                        {},
                    ) {}
                }
            }
        }

        val touchTarget = with(contentDensity) { 48.dp.toPx() }
        val viewport = compose.onNodeWithTag("player-progress-row").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val pause = compose.onNodeWithContentDescription("暂停").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val labels = listOf("锁定控制层", "上一项", "快退 10 秒", "暂停", "快进 10 秒", "下一项", "画面比例与缩放", "切换横竖屏")
        val targets = labels.map { compose.onNodeWithContentDescription(it).fetchSemanticsNode().touchBoundsInRoot }

        assertEquals("暂停键水平居中", viewport.center.x, pause.center.x, 1f)
        assertTrue("所有按钮热区不小于 48 dp", targets.all { it.width >= touchTarget - 1f && it.height >= touchTarget - 1f })
        assertTrue(
            "窄屏触摸区域不应重叠",
            targets.indices.all { i -> targets.drop(i + 1).none { targets[i].deflate(1f).overlaps(it) } },
        )
    }

    /** 640 dp 宽屏视口结合左右安全边距时，底部全部按钮排在同一行内且完整落于安全区内。 */
    @Test
    fun playerScreen_wide640DpViewport_alignsAllBottomControlsInSingleRowWithinInsets() {
        val media = MediaSource.LanVideo("server", "video.mp4", "video.mp4", ContentSignature(1L, 0L))
        val queue = (1L..3L).mapIndexed { index, id -> PlaylistItem(id, 1L, index, media) }
        var contentDensity = compose.density
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(640.dp, 360.dp))) {
                contentDensity = LocalDensity.current
                CompositionLocalProvider(LocalPlayerSafeDrawingInsets provides WindowInsets(left = 32.dp, right = 16.dp)) {
                    PlayerScreen(
                        PlayerUiState(
                            playback = PlaybackSessionState(PlaybackStatus.PLAYING, 10_000L, 60_000L, true),
                            settings = AppSettings(control = ControlSettings(showSeekStepButtons = true)),
                        ),
                        ControlState(queue = queue, itemId = 2L, queueId = 1L),
                        false,
                        {},
                        {},
                    ) {}
                }
            }
        }

        val labels = listOf("锁定控制层", "上一项", "快退 10 秒", "暂停", "快进 10 秒", "下一项", "画面比例与缩放", "切换横竖屏")
        val row = labels.map { compose.onNodeWithContentDescription(it).assertIsDisplayed().fetchSemanticsNode().touchBoundsInRoot }
        val scrim = compose.onNodeWithTag("player-bottom-scrim").fetchSemanticsNode().boundsInRoot
        assertTrue(row.first().left >= scrim.left + with(contentDensity) { 32.dp.toPx() } - 1f)
        assertTrue(row.last().right <= scrim.right - with(contentDensity) { 16.dp.toPx() } + 1f)
        assertTrue("宽屏控件应在同一行", row.all { kotlin.math.abs(it.center.y - row.first().center.y) <= 1f })
        assertTrue("宽屏按钮不应重叠", row.zipWithNext().all { (a, b) -> a.right <= b.left + 1f })
    }

    /** 打开视频时快退和快进应可见但不可点击，支持定位后点击两者应分别跳转前后 10 秒。 */
    @Test
    fun playbackButtonBar_openingToSeekable_enablesVisibleTenSecondButtons() {
        var playback by mutableStateOf(PlaybackSessionState(PlaybackStatus.OPENING))
        val intents = mutableListOf<PlayerIntent>()
        compose.setContent { PlaybackButtonBar(PlayerUiState(playback = playback), ControlState(), intents::add) }
        val rewind = compose.onNodeWithContentDescription("快退 10 秒")
        val forward = compose.onNodeWithContentDescription("快进 10 秒")

        rewind.assertIsDisplayed().assertIsNotEnabled().performTouchInput { click() }
        forward.assertIsDisplayed().assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle {
            assertTrue(intents.isEmpty())
            playback = PlaybackSessionState(PlaybackStatus.PLAYING, 30_000L, 60_000L, true)
        }

        rewind.assertIsEnabled().performClick()
        forward.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(PlayerIntent.Seek(20_000L), PlayerIntent.Seek(40_000L)), intents) }
    }

    /** 关闭定长跳转按钮设置后，打开可定位的视频也不应显示快退和快进按钮。 */
    @Test
    fun playbackButtonBar_seekButtonsTurnedOff_hidesBothButtons() {
        val state =
            PlayerUiState(
                playback = PlaybackSessionState(PlaybackStatus.PLAYING, 30_000L, 60_000L, true),
                settings = AppSettings(control = ControlSettings(showSeekStepButtons = false)),
            )
        compose.setContent { PlaybackButtonBar(state, ControlState()) {} }

        compose.onNodeWithContentDescription("快退 10 秒").assertDoesNotExist()
        compose.onNodeWithContentDescription("快进 10 秒").assertDoesNotExist()
    }

    /** 未绑定播放队列且无同目录相邻视频时，底栏上一项与下一项按钮均应禁用。 */
    @Test
    fun playerScreen_emptyQueue_disablesPreviousAndNextButtons() {
        compose.setContent {
            PlayerScreen(
                PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 10_000L, 60_000L, true)),
                ControlState(),
                false,
                {},
                {},
            ) {}
        }

        compose.onNodeWithContentDescription("上一项").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithContentDescription("下一项").assertIsDisplayed().assertIsNotEnabled()
    }

    /** 连续两次双击画面右侧时，波纹秒数应从 `+10 秒` 累加至 `+20 秒`，并在动画结束后自动清除。 */
    @Test
    fun playerGestures_consecutiveRightDoubleTaps_accumulatesRippleTextAndClearsAfterAnimation() {
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                Box(Modifier.size(480.dp, 320.dp)) {
                    PlayerGestures(
                        ControlSettings(doubleTapGestureEnabled = true),
                        ControlState(visible = false),
                        30_000L,
                        120_000L,
                        true,
                        {},
                    )
                }
            }
            val canvas = compose.onNodeWithTag("player-gestures")

            canvas.performTouchInput { doubleClick(Offset(width * 0.85f, centerY)) }
            compose.mainClock.advanceTimeBy(120L)
            compose.onNodeWithTag("double-tap-seek-ripple-right").assertIsDisplayed()
            compose.onNodeWithText("+10 秒").assertIsDisplayed()

            canvas.performTouchInput { doubleClick(Offset(width * 0.85f, centerY)) }
            compose.mainClock.advanceTimeBy(120L)
            compose.onNodeWithText("+20 秒").assertIsDisplayed()

            compose.mainClock.advanceTimeBy(650L)
            compose.onNodeWithTag("double-tap-seek-ripple-right").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 媒体不可定位时双击画面左侧，确认不展示跳转波纹且退回普通播放切换。 */
    @Test
    fun playerGestures_unseekableVideo_sideDoubleTapFallsBackToTogglePlayWithoutRipple() {
        val sent = mutableListOf<PlayerIntent>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                Box(Modifier.size(480.dp, 320.dp)) {
                    PlayerGestures(
                        ControlSettings(doubleTapGestureEnabled = true),
                        ControlState(visible = false),
                        30_000L,
                        120_000L,
                        seekable = false,
                        send = sent::add,
                    )
                }
            }

            compose.onNodeWithTag("player-gestures").performTouchInput { doubleClick(Offset(width * 0.15f, centerY)) }
            compose.mainClock.advanceTimeBy(120L)

            compose.onNodeWithTag("double-tap-seek-ripple-left").assertDoesNotExist()
            compose.runOnIdle { assertEquals(listOf(PlayerIntent.Control(ControlAction.ToggleVisible), PlayerIntent.TogglePlay), sent) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 控制层退场动画进行到中途时将 `visible` 切回 `true`，确认顶部与底部控制层恢复显示而不被卸载。 */
    @Test
    fun playerScreen_restoringVisibleMidExit_keepsScrimsDisplayed() {
        var control by mutableStateOf(ControlState(visible = true))
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                PlayerScreen(
                    PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 10_000L, 60_000L, true)),
                    control,
                    false,
                    {},
                    {},
                ) {}
            }
            compose.mainClock.advanceTimeByFrame()

            compose.runOnIdle { control = control.copy(visible = false) }
            compose.mainClock.advanceTimeBy(80L)
            compose.runOnIdle { control = control.copy(visible = true) }
            compose.mainClock.advanceTimeBy(240L)

            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
            compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 控制层隐藏后推进超过退场动画时长，顶部与底部控制层应完整卸载。 */
    @Test
    fun playerScreen_completedExitAnimation_unmountsTopAndBottomScrims() {
        var control by mutableStateOf(ControlState(visible = true))
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                PlayerScreen(
                    PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 10_000L, 60_000L, true)),
                    control,
                    false,
                    {},
                    {},
                ) {}
            }
            compose.mainClock.advanceTimeByFrame()

            compose.runOnIdle { control = control.copy(visible = false) }
            compose.mainClock.advanceTimeBy(260L)

            compose.onNodeWithTag("player-top-scrim").assertDoesNotExist()
            compose.onNodeWithTag("player-bottom-scrim").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 极短间隔快速双击右侧区域时，仅分发快进定位意图且绝不误触切换控制层可见性。 */
    @Test
    fun playerGestures_fastRightDoubleTap_dispatchesForwardSeekWithoutTogglingVisibility() {
        val sent = mutableListOf<PlayerIntent>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                Box(Modifier.size(480.dp, 320.dp)) {
                    PlayerGestures(
                        ControlSettings(doubleTapGestureEnabled = true),
                        ControlState(visible = false),
                        30_000L,
                        120_000L,
                        true,
                        sent::add,
                    )
                }
            }

            compose.onNodeWithTag("player-gestures").performTouchInput {
                val point = Offset(width * 0.85f, centerY)
                down(point)
                advanceEventTime(10L)
                up()
                advanceEventTime(20L)
                down(point)
                advanceEventTime(10L)
                up()
            }
            compose.mainClock.advanceTimeBy(120L)

            compose.runOnIdle {
                assertEquals(listOf(PlayerIntent.Seek(40_000L)), sent)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 单击画面中央区域时无需等待双击超时，下一帧即分发 `ToggleVisible`。 */
    @Test
    fun playerGestures_centerSingleTap_dispatchesToggleVisibleImmediately() {
        val sent = mutableListOf<PlayerIntent>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                Box(Modifier.size(480.dp, 320.dp)) {
                    PlayerGestures(
                        ControlSettings(doubleTapGestureEnabled = true),
                        ControlState(visible = false),
                        30_000L,
                        120_000L,
                        true,
                        sent::add,
                    )
                }
            }

            compose.onNodeWithTag("player-gestures").performTouchInput { click(Offset(centerX, centerY)) }
            compose.mainClock.advanceTimeByFrame()

            compose.runOnIdle { assertEquals(listOf(PlayerIntent.Control(ControlAction.ToggleVisible)), sent) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
