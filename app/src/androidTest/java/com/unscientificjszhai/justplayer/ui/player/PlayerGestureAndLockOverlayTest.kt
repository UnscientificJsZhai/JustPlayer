package com.unscientificjszhai.justplayer.ui.player

import android.view.SurfaceView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.player.engine.FrameStepDirection
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.FrameStepUnavailableReason
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import com.unscientificjszhai.justplayer.ui.player.controls.ControlAction
import com.unscientificjszhai.justplayer.ui.player.controls.ControlState
import com.unscientificjszhai.justplayer.ui.player.controls.PlaybackControlsFixture
import com.unscientificjszhai.justplayer.ui.player.controls.PlayerGestures
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在 Compose 播放界面中验证手势开关、单击显隐与控制层锁定。 */
@RunWith(AndroidJUnit4::class)
class PlayerGestureAndLockOverlayTest {
    @get:Rule val compose = createComposeRule()

    /** 控件隐藏时读屏可执行显示动作，锁定时键盘可唤回解锁入口。 */
    @Test
    fun hiddenControlsCanBeRevealedByAccessibilityAndKeyboard() {
        var control by mutableStateOf(ControlState(visible = false))
        compose.setContent {
            PlayerScreen(PlayerUiState(), control, false, {}, {
                if (it == PlayerIntent.Control(ControlAction.ToggleVisible)) control = control.copy(visible = true)
            }) {}
        }
        compose.onNodeWithContentDescription("显示播放控件").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithContentDescription("锁定控制层").assertIsDisplayed()
        compose.runOnIdle { control = control.copy(locked = true, visible = false) }
        compose
            .onNodeWithContentDescription("显示解锁按钮")
            .performSemanticsAction(SemanticsActions.RequestFocus)
            .performKeyInput { pressKey(Key.Enter) }
        val leftUnlock = compose.onNodeWithTag("player-unlock-left").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val rightUnlock = compose.onNodeWithTag("player-unlock-right").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        assertTrue("左解锁按钮应在右解锁按钮左侧", leftUnlock.right < rightUnlock.left)
        assertEquals("左右解锁按钮应垂直居中对齐", leftUnlock.center.y, rightUnlock.center.y, 2f)
    }

    /** 在紧凑与宽屏窗口增减队列和快进按钮，检查大号播放键始终居中且大于其他按钮、右下角为画面比例与旋转按钮并互不遮挡。 */
    @Test
    fun bottomControlGroupsKeepPlaybackCenteredAsActionsChange() {
        val media = MediaSource.LanVideo("server", "video.mp4", "video.mp4", ContentSignature(1, 0))
        val queue = (1L..3L).mapIndexed { index, id -> PlaylistItem(id, 1, index, media) }
        var showQueue by mutableStateOf(false)
        var showSeek by mutableStateOf(true)
        var containerWidth by mutableStateOf(320.dp)
        val intents = mutableListOf<PlayerIntent>()
        compose.setContent {
            Box(Modifier.width(containerWidth)) {
                PlayerScreen(
                    PlayerUiState(
                        playback = PlaybackSessionState(PlaybackStatus.PLAYING, 10_000, 60_000, true),
                        settings = AppSettings(control = ControlSettings(showSeekStepButtons = showSeek)),
                    ),
                    if (showQueue) ControlState(queue = queue, itemId = 2, queueId = 1) else ControlState(),
                    false,
                    {},
                    intents::add,
                ) {}
            }
        }

        fun bounds(label: String) =
            compose
                .onNodeWithContentDescription(label)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow

        val touchTarget = with(compose.density) { 48.dp.toPx() }
        for ((withQueue, withSeek) in listOf(false to true, true to true, true to false)) {
            compose.runOnIdle {
                containerWidth = 320.dp
                showQueue = withQueue
                showSeek = withSeek
            }
            compose.onNodeWithContentDescription("从头播放").assertDoesNotExist()
            val viewport = compose.onNodeWithTag("player-progress-row").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val pause = bounds("暂停")
            val lock = bounds("锁定控制层")
            assertEquals("暂停键水平居中", viewport.center.x, pause.center.x, 1f)
            assertTrue("播放暂停键宽度应大于常规按钮", pause.width > lock.width)
            assertTrue("播放暂停键高度应大于常规按钮", pause.height > lock.height)

            val prevNode = compose.onNodeWithContentDescription("上一项").assertIsDisplayed()
            val nextNode = compose.onNodeWithContentDescription("下一项").assertIsDisplayed()
            if (withQueue) {
                prevNode.assertIsEnabled()
                nextNode.assertIsEnabled()
            } else {
                prevNode.assertIsNotEnabled()
                nextNode.assertIsNotEnabled()
            }
            val prev = prevNode.fetchSemanticsNode().boundsInWindow
            val next = nextNode.fetchSemanticsNode().boundsInWindow
            val left = listOf(lock)
            val right = listOf(bounds("画面比例与缩放"), bounds("切换横竖屏"))
            assertTrue(left.first().center.x - viewport.left < touchTarget)
            assertTrue(viewport.right - right.last().center.x < touchTarget)
            assertTrue(lock.right <= right.first().left)
            assertTrue(bounds("音轨与字幕").bottom < viewport.top)
            assertEquals(pause.center.x, (prev.center.x + next.center.x) / 2, 1f)
            assertTrue(pause.width > prev.width && pause.height > prev.height)

            val center =
                if (withSeek) {
                    val rewind = bounds("快退 10 秒")
                    val forward = bounds("快进 10 秒")
                    assertTrue(prev.right <= rewind.left && rewind.right <= pause.left)
                    assertTrue(pause.right <= forward.left && forward.right <= next.left)
                    assertEquals(pause.center.x, (rewind.center.x + forward.center.x) / 2, 1f)
                    assertEquals(pause.center.y, rewind.center.y, 1f)
                    assertEquals(pause.center.y, forward.center.y, 1f)
                    assertTrue(pause.width > rewind.width && pause.height > rewind.height)
                    listOf(prev, rewind, pause, forward, next)
                } else {
                    compose.onNodeWithContentDescription("快退 10 秒").assertDoesNotExist()
                    compose.onNodeWithContentDescription("快进 10 秒").assertDoesNotExist()
                    assertTrue(prev.right <= pause.left && pause.right <= next.left)
                    listOf(prev, pause, next)
                }
            assertTrue("两侧按钮遮挡中央播放控件", (left + right).none { side -> center.any { side.overlaps(it) } })
            if (withQueue && withSeek) {
                compose.onNodeWithContentDescription("下一项").performTouchInput { click() }
                compose.runOnIdle { assertEquals(listOf(PlayerIntent.Control(ControlAction.Move(1))), intents) }
            }
        }

        compose.runOnIdle {
            containerWidth = 640.dp
            showQueue = false
            showSeek = false
        }
        val singleRowPause = bounds("暂停")
        val singleRowLock = bounds("锁定控制层")
        assertEquals(singleRowPause.center.y, singleRowLock.center.y, 1f)
        assertTrue(singleRowPause.height > singleRowLock.height)
    }

    /** 验证双击左右区域显示对应侧波纹与秒数并在连击时累加，动画完成后自动清除，中间双击或禁用时不显示波纹。 */
    @Test
    fun doubleTapSeek_showsSideRippleAccumulatesAndClearsAfterAnimation() {
        var preferences by mutableStateOf(ControlSettings(doubleTapGestureEnabled = true))
        var seekable by mutableStateOf(true)
        val sent = mutableListOf<PlayerIntent>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                Box(Modifier.size(480.dp, 320.dp)) {
                    PlayerGestures(preferences, ControlState(visible = false), 30_000L, 120_000L, seekable, sent::add)
                }
            }
            val canvas = compose.onNodeWithTag("player-gestures")

            canvas.performTouchInput { doubleClick(Offset(width * 0.15f, centerY)) }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            compose.onNodeWithTag("double-tap-seek-ripple-left").assertIsDisplayed()
            compose.onNodeWithText("-10 秒").assertIsDisplayed()

            canvas.performTouchInput { doubleClick(Offset(width * 0.85f, centerY)) }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            compose.onNodeWithTag("double-tap-seek-ripple-left").assertDoesNotExist()
            compose.onNodeWithTag("double-tap-seek-ripple-right").assertIsDisplayed()
            compose.onNodeWithText("+10 秒").assertIsDisplayed()

            canvas.performTouchInput { doubleClick(Offset(width * 0.85f, centerY)) }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            compose.onNodeWithTag("double-tap-seek-ripple-right").assertIsDisplayed()
            compose.onNodeWithText("+20 秒").assertIsDisplayed()

            compose.mainClock.advanceTimeBy(650)
            compose.waitForIdle()
            compose.onNodeWithTag("double-tap-seek-ripple-right").assertDoesNotExist()

            sent.clear()
            canvas.performTouchInput { doubleClick(Offset(centerX, centerY)) }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            compose.onNodeWithTag("double-tap-seek-ripple-left").assertDoesNotExist()
            compose.onNodeWithTag("double-tap-seek-ripple-right").assertDoesNotExist()
            assertTrue(PlayerIntent.TogglePlay in sent)

            compose.runOnIdle { preferences = ControlSettings(doubleTapGestureEnabled = false) }
            canvas.performTouchInput { doubleClick(Offset(width * 0.85f, centerY)) }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            compose.onNodeWithTag("double-tap-seek-ripple-right").assertDoesNotExist()

            compose.runOnIdle {
                preferences = ControlSettings(doubleTapGestureEnabled = true)
                seekable = false
            }
            canvas.performTouchInput { doubleClick(Offset(width * 0.15f, centerY)) }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            compose.onNodeWithTag("double-tap-seek-ripple-left").assertDoesNotExist()
            assertFalse(sent.any { it is PlayerIntent.Seek && seekable })
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 注入非零系统安全区边距，验证顶部与底部渐变衬底贴齐屏幕边缘而内部操作按钮避让安全区。 */
    @Test
    fun topAndBottomScrims_coverSystemBarInsetsWhileControlsRespectPadding() {
        val topInset = 24.dp
        val bottomInset = 32.dp
        val horizontalInset = 16.dp
        compose.setContent {
            CompositionLocalProvider(
                LocalPlayerSafeDrawingInsets provides
                    WindowInsets(left = horizontalInset, top = topInset, right = horizontalInset, bottom = bottomInset),
            ) {
                Box(Modifier.size(400.dp, 700.dp).testTag("player-root")) {
                    PlayerScreen(
                        PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 10_000L, 60_000L, true)),
                        ControlState(),
                        false,
                        {},
                        {},
                    ) {}
                }
            }
        }

        val root = compose.onNodeWithTag("player-root").fetchSemanticsNode().boundsInWindow
        val topScrim =
            compose
                .onNodeWithTag("player-top-scrim")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow
        val bottomScrim =
            compose
                .onNodeWithTag("player-bottom-scrim")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow
        val backButton =
            compose
                .onNodeWithContentDescription("返回")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow
        val lockButton =
            compose
                .onNodeWithContentDescription("锁定控制层")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow
        val tracksButton =
            compose
                .onNodeWithContentDescription("音轨与字幕")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow

        val topPx = with(compose.density) { topInset.toPx() }
        val bottomPx = with(compose.density) { bottomInset.toPx() }
        val horizontalPx = with(compose.density) { horizontalInset.toPx() }

        assertEquals("顶部渐变应从屏幕最顶端开始", root.top, topScrim.top, 1f)
        assertEquals("底部渐变应延伸至屏幕最底端", root.bottom, bottomScrim.bottom, 1f)
        assertTrue("返回按钮应位于状态栏安全区下方", backButton.top >= root.top + topPx - 1f)
        assertTrue("返回按钮应避开左侧安全区", backButton.left >= root.left + horizontalPx - 1f)
        assertTrue("底部控制区按钮应位于导航栏安全区上方", lockButton.bottom <= root.bottom - bottomPx + 1f)
        assertTrue("底部右侧按钮应避开右侧安全区", tracksButton.right <= root.right - horizontalPx + 1f)
    }

    /** 切换播放控制层与锁屏解锁入口的可见状态，验证出现、消失及中途反向切换均经过平滑渐变并在退场完成后移除。 */
    @Test
    fun playerMenus_fadeInAndFadeOutSmoothlyOnVisibilityChange() {
        var control by mutableStateOf(ControlState(visible = true))
        val intents = mutableListOf<PlayerIntent>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                PlayerScreen(
                    PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 10_000L, 60_000L, true)),
                    control,
                    false,
                    {},
                    intents::add,
                ) {}
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
            compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed()

            compose.runOnIdle { control = control.copy(visible = false) }
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
            compose.onNodeWithTag("player-top-scrim").assertExists()
            compose.onNodeWithTag("player-bottom-scrim").assertExists()

            // 退场中途反向切回可见，控制层应平滑恢复而非被错误卸载。
            compose.runOnIdle { control = control.copy(visible = true) }
            compose.mainClock.advanceTimeBy(240)
            compose.waitForIdle()
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
            compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed()

            compose.runOnIdle { control = control.copy(visible = false) }
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
            compose.onNodeWithTag("player-top-scrim").assertExists()
            compose.onNodeWithTag("player-bottom-scrim").assertExists()

            compose.mainClock.advanceTimeBy(180)
            compose.waitForIdle()
            compose.onNodeWithTag("player-top-scrim").assertDoesNotExist()
            compose.onNodeWithTag("player-bottom-scrim").assertDoesNotExist()

            compose.runOnIdle { control = control.copy(visible = true) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
            compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed()

            compose.mainClock.advanceTimeBy(240)
            compose.waitForIdle()
            compose.onNodeWithContentDescription("暂停").performClick()
            compose.runOnIdle { assertEquals(listOf(PlayerIntent.TogglePlay), intents) }

            compose.runOnIdle { control = ControlState(locked = true, visible = true) }
            compose.mainClock.advanceTimeBy(240)
            compose.waitForIdle()
            compose.onNodeWithTag("player-unlock-left").assertIsDisplayed()
            compose.onNodeWithTag("player-unlock-right").assertIsDisplayed()

            compose.runOnIdle { control = control.copy(visible = false) }
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
            compose.onNodeWithTag("player-unlock-left").assertExists()
            compose.onNodeWithTag("player-unlock-right").assertExists()

            compose.mainClock.advanceTimeBy(180)
            compose.waitForIdle()
            compose.onNodeWithTag("player-unlock-left").assertDoesNotExist()
            compose.onNodeWithTag("player-unlock-right").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 验证解锁态下双击（含极短间隔快速双击与第二击滑出取消）绝不误触单击，单击则在双击超时后正常切换控制层。 */
    @Test
    fun doubleTap_neverTriggersSingleTapWhileSingleTapTogglesAfterTimeout() {
        val seeks = mutableListOf<Long>()
        val toggleVisibleEvents = mutableListOf<Boolean>()
        val engineState =
            MutableStateFlow(
                PlaybackSessionState(
                    status = PlaybackStatus.PLAYING,
                    positionMs = 30_000L,
                    durationMs = 120_000L,
                    seekable = true,
                ),
            )
        val stubEngine =
            object : PlayerEngine {
                override val state = engineState.asStateFlow()
                override val softwareVolumePercent = 100

                override suspend fun open(
                    source: MediaSource,
                    settings: AppSettings,
                    positionMs: Long,
                    startPaused: Boolean,
                ) = Unit

                override fun attach(
                    video: SurfaceView,
                    subtitles: SurfaceView,
                ) = Unit

                override fun detach() = Unit

                override fun setAudioOnly(enabled: Boolean) = Unit

                override fun play() = Unit

                override fun restart() = true

                override fun pause() = Unit

                override fun seek(
                    positionMs: Long,
                    precise: Boolean,
                ) {
                    seeks += positionMs
                    engineState.value = engineState.value.copy(positionMs = positionMs)
                }

                override fun selectVideo(id: String) = Unit

                override fun selectAudio(id: String) = Unit

                override fun selectSubtitle(id: String?) = Unit

                override suspend fun step(direction: FrameStepDirection) =
                    FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)

                override suspend fun setSpeed(speed: Float) = true

                override fun setTimeStretching(enabled: Boolean) = true

                override fun setVolume(percent: Int) = Unit

                override fun setAudioDelay(delayUs: Long) = Unit

                override fun setSubtitleDelay(delayUs: Long) = Unit

                override fun setScale(mode: VideoScaleMode) = Unit

                override fun setEqualizer(curve: EqualizerCurve?) = Unit

                override fun mediaInfo() = ""

                override suspend fun addSubtitle(uri: android.net.Uri): String? = null

                override fun stop() = Unit

                override fun close() = Unit
            }
        var fixture: PlaybackControlsFixture? = null
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                val holder =
                    remember {
                        PlaybackControlsFixture(context, stubEngine, scope).also {
                            it.controls.dispatch(ControlAction.SetVisible(false))
                            fixture = it
                        }
                    }
                val control by holder.controls.state.collectAsState()
                val playback by stubEngine.state.collectAsState()
                PlayerScreen(
                    PlayerUiState(
                        settings = AppSettings(control = ControlSettings(doubleTapGestureEnabled = true)),
                        playback = playback,
                    ),
                    control,
                    false,
                    {},
                    { intent ->
                        when (intent) {
                            is PlayerIntent.Control -> {
                                if (intent.action == ControlAction.ToggleVisible) {
                                    toggleVisibleEvents += !holder.controls.state.value.visible
                                }
                                holder.controls.dispatch(intent.action)
                            }

                            is PlayerIntent.Seek -> {
                                stubEngine.seek(intent.position)
                            }

                            else -> {
                                Unit
                            }
                        }
                    },
                ) {}
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithTag("player-top-scrim").assertDoesNotExist()
            compose.onNodeWithTag("player-bottom-scrim").assertDoesNotExist()

            // 快速双击右侧（抬手到第二击按下仅间隔 20ms < doubleTapMinTimeMillis）：应直接触发快进且全程不闪出控制层。
            val canvas = compose.onNodeWithTag("player-gestures")
            canvas.performTouchInput {
                val point = Offset(width * 0.85f, centerY)
                down(point)
                advanceEventTime(10L)
                up()
                advanceEventTime(20L)
                down(point)
                advanceEventTime(10L)
                up()
            }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            assertEquals("快速双击右侧应触发快进", listOf(40_000L), seeks)
            assertTrue("双击过程绝不应误触单击切换控制层", toggleVisibleEvents.isEmpty())
            assertFalse(checkNotNull(fixture).controls.state.value.visible)
            compose.onNodeWithTag("double-tap-seek-ripple-right").assertIsDisplayed()
            compose.onNodeWithTag("player-top-scrim").assertDoesNotExist()

            // 第二击按下后发生较大幅度滑动取消：同样不得回退误触发单击。
            compose.mainClock.advanceTimeBy(650)
            compose.waitForIdle()
            canvas.performTouchInput {
                val point = Offset(width * 0.85f, centerY)
                down(point)
                advanceEventTime(10L)
                up()
                advanceEventTime(60L)
                down(point)
                moveBy(Offset(0f, 120f))
                up()
            }
            compose.mainClock.advanceTimeBy(400)
            compose.waitForIdle()
            assertTrue("第二击滑出取消后也不应误触发单击", toggleVisibleEvents.isEmpty())
            assertFalse(checkNotNull(fixture).controls.state.value.visible)

            // 单击屏幕：超时前不提前闪烁，超过双击窗口后正常呼出控制层。
            canvas.performTouchInput { click(Offset(centerX, centerY)) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertFalse("单击在双击超时前不应提前切出控制层", checkNotNull(fixture).controls.state.value.visible)
            compose.mainClock.advanceTimeBy(350)
            compose.waitForIdle()
            assertTrue("单击满双击超时后应显示控制层", checkNotNull(fixture).controls.state.value.visible)
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
            compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { fixture?.close() }
        }
    }
}
