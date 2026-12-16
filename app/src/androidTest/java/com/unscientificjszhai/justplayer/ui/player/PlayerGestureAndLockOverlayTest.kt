package com.unscientificjszhai.justplayer.ui.player

import android.view.SurfaceView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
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

    /** 验证自定义布局策略在 320dp 折行居中、640dp 单行对齐，以及有/无队列时上下项按钮启用状态与切换动作正确。 */
    @Test
    fun bottomControlGroupsKeepPlaybackCenteredAsActionsChange() {
        val media = MediaSource.LanVideo("server", "video.mp4", "video.mp4", ContentSignature(1, 0))
        val queue = (1L..3L).mapIndexed { index, id -> PlaylistItem(id, 1, index, media) }
        var showQueue by mutableStateOf(false)
        var showSeek by mutableStateOf(true)
        var containerWidth by mutableStateOf(320.dp)
        var contentDensity = compose.density
        val intents = mutableListOf<PlayerIntent>()
        compose.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(containerWidth, 360.dp))) {
                contentDensity = LocalDensity.current
                val insets = if (containerWidth == 640.dp) WindowInsets(left = 32.dp, right = 16.dp) else WindowInsets(0)
                CompositionLocalProvider(LocalPlayerSafeDrawingInsets provides insets) {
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
        }

        fun bounds(label: String) =
            compose
                .onNodeWithContentDescription(label)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInWindow

        for ((withQueue, withSeek) in listOf(false to true, true to false, true to true)) {
            compose.runOnIdle {
                containerWidth = 320.dp
                intents.clear()
                showQueue = withQueue
                showSeek = withSeek
            }
            val touchTarget = with(contentDensity) { 48.dp.toPx() }
            val viewport = compose.onNodeWithTag("player-progress-row").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val pause = bounds("暂停")
            val lock = bounds("锁定控制层")
            assertEquals("暂停键水平居中", viewport.center.x, pause.center.x, 1f)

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

            val center =
                if (withSeek) {
                    listOf(prev, bounds("快退 10 秒"), pause, bounds("快进 10 秒"), next)
                } else {
                    compose.onNodeWithContentDescription("快退 10 秒").assertDoesNotExist()
                    compose.onNodeWithContentDescription("快进 10 秒").assertDoesNotExist()
                    listOf(prev, pause, next)
                }
            val narrowButtons = listOf("锁定控制层", "上一项", "暂停", "下一项", "画面比例与缩放", "切换横竖屏") +
                if (withSeek) listOf("快退 10 秒", "快进 10 秒") else emptyList()
            val targets = narrowButtons.map { compose.onNodeWithContentDescription(it).fetchSemanticsNode().touchBoundsInRoot }
            targets.forEachIndexed { index, rect ->
                assertTrue("触摸区域过小：$rect", rect.width >= touchTarget - 1f && rect.height >= touchTarget - 1f)
                assertTrue("窄屏触摸区域重叠：$targets", targets.drop(index + 1).none { rect.deflate(1f).overlaps(it) })
            }
            assertTrue("两侧按钮遮挡中央播放控件", (left + right).none { side -> center.any { side.overlaps(it) } })
            if (withQueue) {
                compose.onNodeWithContentDescription("下一项").performTouchInput { click() }
                compose.runOnIdle { assertEquals(listOf(PlayerIntent.Control(ControlAction.Move(1))), intents) }
            }
        }

        compose.runOnIdle {
            containerWidth = 640.dp
            showQueue = true
            showSeek = true
        }
        val singleRowPause = bounds("暂停")
        val singleRowLock = bounds("锁定控制层")
        assertEquals(singleRowPause.center.y, singleRowLock.center.y, 1f)
        val labels = listOf("锁定控制层", "上一项", "快退 10 秒", "暂停", "快进 10 秒", "下一项", "画面比例与缩放", "切换横竖屏")
        val row = labels.map { compose.onNodeWithContentDescription(it).assertIsDisplayed().fetchSemanticsNode().touchBoundsInRoot }
        val scrim = compose.onNodeWithTag("player-bottom-scrim").fetchSemanticsNode().boundsInRoot
        assertTrue(row.first().left >= scrim.left + with(contentDensity) { 32.dp.toPx() } - 1f)
        assertTrue(row.last().right <= scrim.right - with(contentDensity) { 16.dp.toPx() } + 1f)
        val minSize = with(contentDensity) { 48.dp.toPx() } - 1f
        row.forEach {
            assertEquals("宽屏控件应在同一行", row.first().center.y, it.center.y, 1f)
            assertTrue("触摸区域被裁切：$it", it.width >= minSize && it.height >= minSize)
        }
        assertTrue("宽屏按钮重叠：$row", row.zipWithNext().all { (a, b) -> a.right <= b.left + 1f })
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

            val fallback = listOf(PlayerIntent.Control(ControlAction.ToggleVisible), PlayerIntent.TogglePlay)
            compose.runOnIdle {
                preferences = ControlSettings(doubleTapGestureEnabled = false)
                sent.clear()
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            canvas.performTouchInput { doubleClick(Offset(width * 0.85f, centerY)) }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            compose.onNodeWithTag("double-tap-seek-ripple-right").assertDoesNotExist()

            compose.runOnIdle {
                assertEquals(fallback, sent)
                preferences = ControlSettings(doubleTapGestureEnabled = true)
                seekable = false
                sent.clear()
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            canvas.performTouchInput { doubleClick(Offset(width * 0.15f, centerY)) }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            compose.onNodeWithTag("double-tap-seek-ripple-left").assertDoesNotExist()
            compose.runOnIdle { assertEquals(fallback, sent) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 切换播放控制层可见状态，验证退场中途反向切回可恢复保留、完整退场后移除且重新展开后可交互。 */
    @Test
    fun playerMenus_recoverOnMidExitToggleAndUnmountAfterExit() {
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

            // 退场中途反向切回可见，控制层应恢复而非被错误卸载。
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /**
     * 验证解锁态下两侧双击（含极短间隔快速双击与第二击滑出取消）绝不误触单击；两侧单击在双击超时后才切换控制层，
     * 中央单击则立即呼出控制层，中央双击保留首击呼出的控制层并切换播放状态。
     */
    @Test
    fun sideDoubleTap_neverTriggersSingleTapWhileCenterSingleTapTogglesImmediately() {
        val seeks = mutableListOf<Long>()
        val toggleVisibleEvents = mutableListOf<Boolean>()
        var togglePlayCount = 0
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

                override fun setAudioDelay(delayUs: Long) = Unit

                override fun setSubtitleDelay(delayUs: Long) = Unit

                override fun setScale(mode: VideoScaleMode) = Unit

                override fun setEqualizer(curve: EqualizerCurve?) = Unit

                override fun mediaInfo() = ""

                override suspend fun addSubtitle(
                    uri: android.net.Uri,
                    displayName: String?,
                ): String? = null

                override fun stop() = Unit

                override fun close() = Unit
            }
        var fixture: PlaybackControlsFixture? = null
        var doubleTapMinMs = 40L
        var doubleTapTimeoutMs = 300L
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                val context = LocalContext.current
                val viewConfig = LocalViewConfiguration.current
                doubleTapMinMs = viewConfig.doubleTapMinTimeMillis
                doubleTapTimeoutMs = viewConfig.doubleTapTimeoutMillis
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

                            PlayerIntent.TogglePlay -> {
                                togglePlayCount++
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

            // 快速双击右侧（抬手到第二击按下小于 doubleTapMinTimeMillis）：应直接触发快进且全程不闪出控制层。
            val settleMs = maxOf(650L, doubleTapTimeoutMs + 200L)
            val fastGapMs = (doubleTapMinMs / 2L).coerceAtLeast(1L)
            val validGapMs = ((doubleTapMinMs + doubleTapTimeoutMs) / 2L).coerceAtLeast(doubleTapMinMs + 5L)
            val canvas = compose.onNodeWithTag("player-gestures")
            canvas.performTouchInput {
                val point = Offset(width * 0.85f, centerY)
                down(point)
                advanceEventTime(10L)
                up()
                advanceEventTime(fastGapMs)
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
            compose.mainClock.advanceTimeBy(settleMs)
            compose.waitForIdle()
            canvas.performTouchInput {
                val point = Offset(width * 0.85f, centerY)
                down(point)
                advanceEventTime(10L)
                up()
                advanceEventTime(validGapMs)
                down(point)
                moveBy(Offset(0f, 64.dp.toPx()))
                up()
            }
            compose.mainClock.advanceTimeBy(doubleTapTimeoutMs + 100L)
            compose.waitForIdle()
            assertTrue("第二击滑出取消后也不应误触发单击", toggleVisibleEvents.isEmpty())
            assertFalse(checkNotNull(fixture).controls.state.value.visible)

            // 单击右侧：需等待双击窗口确认不是快进，超时前不提前闪烁，超时后回退为单击呼出控制层。
            compose.mainClock.advanceTimeBy(settleMs)
            compose.waitForIdle()
            canvas.performTouchInput { click(Offset(width * 0.85f, centerY)) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertFalse("两侧单击在双击超时前不应提前切出控制层", checkNotNull(fixture).controls.state.value.visible)
            compose.mainClock.advanceTimeBy(doubleTapTimeoutMs + 50L)
            compose.waitForIdle()
            assertTrue("两侧单击满双击超时后应显示控制层", checkNotNull(fixture).controls.state.value.visible)

            // 直接收起控制层复位，避免点击落在控制层按钮上。
            compose.runOnUiThread { checkNotNull(fixture).controls.dispatch(ControlAction.SetVisible(false)) }
            compose.mainClock.advanceTimeBy(settleMs)
            compose.waitForIdle()
            assertFalse(checkNotNull(fixture).controls.state.value.visible)

            // 单击中央：无需等待双击超时，下一帧即呼出控制层。
            canvas.performTouchInput { click(Offset(centerX, centerY)) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertTrue("中央单击应立即显示控制层", checkNotNull(fixture).controls.state.value.visible)
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
            compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed()

            // 控制层隐藏时双击中央：首击立即呼出控制层且第二击不再收起，并只切换一次播放状态。
            compose.mainClock.advanceTimeBy(settleMs)
            compose.runOnUiThread { checkNotNull(fixture).controls.dispatch(ControlAction.SetVisible(false)) }
            compose.mainClock.advanceTimeBy(settleMs)
            compose.waitForIdle()
            assertFalse(checkNotNull(fixture).controls.state.value.visible)
            assertEquals(0, togglePlayCount)
            canvas.performTouchInput { doubleClick(Offset(centerX, centerY)) }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            assertTrue("中央双击应保留首击呼出的控制层", checkNotNull(fixture).controls.state.value.visible)
            assertEquals("中央双击应切换一次播放状态", 1, togglePlayCount)
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { fixture?.close() }
        }
    }
}
