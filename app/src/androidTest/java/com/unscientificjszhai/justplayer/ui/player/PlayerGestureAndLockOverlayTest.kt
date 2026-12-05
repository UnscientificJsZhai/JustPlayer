package com.unscientificjszhai.justplayer.ui.player

import android.view.SurfaceView
import android.view.View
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.player.engine.EngineTrack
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
    @OptIn(ExperimentalTestApi::class)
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
        compose.onNodeWithContentDescription("解锁控制层").assertIsDisplayed()
    }

    /** 在紧凑与宽屏窗口增减队列和快进按钮，检查大号播放键始终居中且大于其他按钮、上一项/下一项位于中部并互不遮挡。 */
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
                        canRestart = showQueue,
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
            val viewport = bounds("播放进度")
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
            val right = (if (withQueue) listOf("音轨与字幕", "从头播放") else listOf("音轨与字幕")).map(::bounds)
            assertTrue(left.first().center.x - viewport.left < touchTarget)
            assertTrue(viewport.right - right.last().center.x < touchTarget)
            assertTrue(left.maxOf { it.right } <= right.minOf { it.left })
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
        val singleRowTracks = bounds("音轨与字幕")
        assertEquals(singleRowPause.center.y, singleRowLock.center.y, 1f)
        assertEquals(singleRowPause.center.y, singleRowTracks.center.y, 1f)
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
            compose.onNodeWithContentDescription("解锁控制层").assertIsDisplayed()

            compose.runOnIdle { control = control.copy(visible = false) }
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
            compose.onNodeWithContentDescription("解锁控制层").assertExists()

            compose.mainClock.advanceTimeBy(180)
            compose.waitForIdle()
            compose.onNodeWithContentDescription("解锁控制层").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 开启默认双击手势时单击屏幕，验证无需等待双击超时即可在首帧立即呼出控制层，且随后双击右侧快进可还原可见状态。 */
    @Test
    fun singleTapWithDoubleTapEnabled_respondsImmediatelyWithoutWaitingTimeout() {
        val seeks = mutableListOf<Long>()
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
                            is PlayerIntent.Control -> holder.controls.dispatch(intent.action)
                            is PlayerIntent.Seek -> stubEngine.seek(intent.position)
                            else -> Unit
                        }
                    },
                ) {}
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithTag("player-top-scrim").assertDoesNotExist()
            compose.onNodeWithTag("player-bottom-scrim").assertDoesNotExist()

            val canvas = compose.onNodeWithTag("player-gestures")
            canvas.performTouchInput { click(Offset(centerX, centerY)) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertTrue(
                "开启双击手势时单击也应在首帧立刻切换可见状态",
                checkNotNull(fixture)
                    .controls.state.value.visible,
            )
            compose.onNodeWithTag("player-top-scrim").assertExists()
            compose.onNodeWithTag("player-bottom-scrim").assertExists()

            // 等待本次单击超时与入场渐变结束。
            compose.mainClock.advanceTimeBy(350)
            compose.waitForIdle()
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
            compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed()

            // 在控制层可见状态下双击右侧快进：应执行快进波纹并将控制层保持在双击前的可见状态。
            canvas.performTouchInput { doubleClick(Offset(width * 0.85f, centerY)) }
            compose.mainClock.advanceTimeBy(120)
            compose.waitForIdle()
            assertEquals(listOf(40_000L), seeks)
            assertTrue(
                "双击右侧快进后应保留双击前的控制层可见状态",
                checkNotNull(fixture)
                    .controls.state.value.visible,
            )
            compose.onNodeWithTag("double-tap-seek-ripple-right").assertIsDisplayed()
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { fixture?.close() }
        }
    }

    /** 多视频轨时从播放控件打开轨道面板，并根据引擎确认的状态更新选中项。 */
    @Test
    fun videoTrackPicker_dispatchesSelectionAndReflectsPlaybackState() {
        val main = EngineTrack("video/0", "主画面", selected = true)
        val second = EngineTrack("video/1", "第二角度", selected = false)
        val intents = mutableListOf<PlayerIntent>()
        var playback by mutableStateOf(
            PlaybackSessionState(
                status = PlaybackStatus.PLAYING,
                videoTracks = listOf(main, second),
                audioTracks = listOf(EngineTrack("audio/0", "原声", selected = true)),
                subtitleTracks = listOf(EngineTrack("spu/0", "中文字幕", selected = false)),
            ),
        )
        compose.setContent {
            PlayerScreen(PlayerUiState(playback = playback), ControlState(), false, {}, intents::add) {}
        }

        compose.onNodeWithContentDescription("视频轨、音轨与字幕").performClick()
        compose.onNodeWithText(main.label).assertIsSelected()
        compose.onNodeWithText(second.label).assertIsNotSelected().performClick()
        compose.onNodeWithText(main.label).assertIsSelected()
        compose.onNodeWithText(second.label).assertIsNotSelected()
        compose.runOnIdle {
            assertEquals(listOf(PlayerIntent.Video(second.id)), intents)
            playback = playback.copy(videoTracks = listOf(main.copy(selected = false), second.copy(selected = true)))
        }
        compose.onNodeWithText(main.label).assertIsNotSelected()
        compose.onNodeWithText(second.label).assertIsSelected()

        compose.runOnIdle { playback = playback.copy(videoTracks = listOf(main)) }
        compose.onNodeWithText(main.label).assertDoesNotExist()
        compose.onNodeWithText(second.label).assertDoesNotExist()
        compose.onNodeWithText("原声").assertIsSelected()
        compose.onNodeWithText("中文字幕").assertIsNotSelected()
    }

    /** 禁用调节手势后检查滑动不发送命令、单击仍能显隐控件，锁定时播放按钮不可见，解锁后点击只发送一次播放命令。 */
    @Test
    fun disabledGesturesPreserveTapAndLockPreventsPlaybackButtons() {
        val transmitted = mutableListOf<PlayerIntent>()
        val preferences =
            ControlSettings(
                brightnessGestureEnabled = false,
                volumeGestureEnabled = false,
                seekDragGestureEnabled = false,
                doubleTapGestureEnabled = false,
            )
        compose.setContent {
            var controls by remember { mutableStateOf(ControlState()) }
            PlayerScreen(
                PlayerUiState(
                    settings = AppSettings(control = preferences),
                    playback = PlaybackSessionState(PlaybackStatus.PAUSED, 1000, 60000, true),
                ),
                controls,
                false,
                {},
                { action ->
                    when ((action as? PlayerIntent.Control)?.action) {
                        ControlAction.ToggleVisible -> controls = controls.copy(visible = !controls.visible)
                        ControlAction.ToggleLock -> controls = controls.copy(locked = !controls.locked, visible = controls.locked)
                        else -> transmitted.add(action)
                    }
                },
            ) {}
        }
        val canvas = compose.onNodeWithTag("player-gestures")
        canvas.performTouchInput {
            val mid = Offset(centerX, height * .35f)
            swipe(mid.copy(x = width * .2f), mid.copy(x = width * .75f))
            swipe(mid.copy(x = width * .2f), Offset(width * .2f, height * .15f))
            swipe(mid.copy(x = width * .8f), Offset(width * .8f, height * .15f))
        }
        compose.runOnIdle { assertEquals(emptyList<PlayerIntent>(), transmitted) }
        canvas.performTouchInput { click(Offset(centerX, height * .35f)) }
        compose.onNodeWithContentDescription("锁定控制层").assertDoesNotExist()
        canvas.performTouchInput { click(Offset(centerX, height * .35f)) }
        compose.onNodeWithContentDescription("锁定控制层").performClick()
        compose.onNodeWithContentDescription("播放").assertDoesNotExist()
        canvas.performTouchInput { click(Offset(centerX, height * .35f)) }
        compose.onNodeWithContentDescription("解锁控制层").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("播放").performClick()
        compose.runOnIdle { assertEquals(listOf(PlayerIntent.TogglePlay), transmitted) }
    }

    /** 逐个关闭亮度、音量、拖动定位和双击开关，执行相同触摸序列，确认只屏蔽对应操作并保留其他手势。 */
    @Test
    fun eachGestureSwitchOnlyDisablesItsOwnGesture() {
        var preferences by mutableStateOf(ControlSettings())
        val sent = mutableListOf<PlayerIntent>()
        compose.setContent {
            PlayerGestures(preferences, ControlState(brightness = .4f), 20000, 120000, true, sent::add)
        }
        val canvas = compose.onNodeWithTag("player-gestures")

        fun exercise() {
            canvas.performTouchInput {
                swipe(Offset(width * .2f, height * .75f), Offset(width * .2f, height * .25f))
                swipe(Offset(width * .8f, height * .75f), Offset(width * .8f, height * .25f))
                swipe(Offset(width * .2f, centerY), Offset(width * .8f, centerY))
                doubleClick(Offset(centerX, centerY))
            }
        }

        fun verify(settings: ControlSettings) {
            compose.runOnIdle {
                sent.clear()
                preferences = settings
            }
            exercise()
            compose.runOnIdle {
                val commands = sent.filterIsInstance<PlayerIntent.Control>().map { it.action }
                assertEquals(settings.brightnessGestureEnabled, commands.any { it is ControlAction.Brightness })
                assertEquals(settings.volumeGestureEnabled, commands.any { it is ControlAction.Volume })
                assertEquals(settings.seekDragGestureEnabled, sent.any { it is PlayerIntent.Seek })
                assertEquals(settings.doubleTapGestureEnabled, PlayerIntent.TogglePlay in sent)
                if (!settings.doubleTapGestureEnabled) assertTrue(ControlAction.ToggleVisible in commands)
            }
        }
        verify(ControlSettings(brightnessGestureEnabled = false))
        verify(ControlSettings(volumeGestureEnabled = false))
        verify(ControlSettings(seekDragGestureEnabled = false))
        verify(ControlSettings(doubleTapGestureEnabled = false))
    }

    /** 校验低于触摸阈值的横向微动不会触发定位，越过阈值拖动时显示实时进度预览 HUD 并于抬手后提交最终定位。 */
    @Test
    fun horizontalScrubShowsPreviewHudAndSubSlopJitterDoesNotSeek() {
        val sent = mutableListOf<PlayerIntent>()
        compose.setContent {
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
                    val command = (action as? PlayerIntent.Control)?.action
                    if (command is ControlAction.ScrubPreview) {
                        controls = controls.copy(scrubPreviewMs = command.targetMs, scrubDeltaMs = command.deltaMs)
                    }
                    sent.add(action)
                },
            ) {}
        }

        val canvas = compose.onNodeWithTag("player-gestures")
        canvas.performTouchInput {
            down(Offset(centerX, centerY))
            moveBy(Offset(1.5f, 0f))
            up()
        }
        compose.runOnIdle {
            assertTrue(sent.none { it is PlayerIntent.Seek })
            assertTrue(sent.none { (it as? PlayerIntent.Control)?.action is ControlAction.ScrubPreview })
            sent.clear()
        }

        canvas.performTouchInput {
            down(Offset(width * .2f, centerY))
            moveBy(Offset(width * .4f, 0f))
        }
        compose.onNodeWithText("/", substring = true).assertIsDisplayed()
        compose.runOnIdle {
            assertTrue(
                sent.any { ((it as? PlayerIntent.Control)?.action as? ControlAction.ScrubPreview)?.targetMs != null },
            )
            assertTrue(sent.none { it is PlayerIntent.Seek })
        }

        canvas.performTouchInput { up() }
        compose.runOnIdle {
            val previews = sent.mapNotNull { (it as? PlayerIntent.Control)?.action as? ControlAction.ScrubPreview }
            assertEquals(null, previews.last().targetMs)
            assertTrue(sent.any { it is PlayerIntent.Seek })
        }
    }

    /** 接入真实控制层状态机锁定界面，验证仅显示解锁入口；解锁后快进和快退 10 秒按钮立即恢复并提交精确的定位目标。 */
    @Test
    fun unlockControls_restoresSkipButtonsAndDispatchesExpectedSeekOffsets() {
        val seeks = mutableListOf<Long>()
        val engineState =
            MutableStateFlow(
                PlaybackSessionState(
                    status = PlaybackStatus.PLAYING,
                    positionMs = 49_000L,
                    durationMs = 150_000L,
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
        try {
            compose.setContent {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                val holder = remember { PlaybackControlsFixture(context, stubEngine, scope).also { fixture = it } }
                val control by holder.controls.state.collectAsState()
                val playback by stubEngine.state.collectAsState()
                PlayerScreen(
                    PlayerUiState(
                        settings = AppSettings(control = ControlSettings(showSeekStepButtons = true)),
                        playback = playback,
                    ),
                    control,
                    false,
                    {},
                    { intent ->
                        when (intent) {
                            is PlayerIntent.Control -> holder.controls.dispatch(intent.action)
                            is PlayerIntent.Seek -> stubEngine.seek(intent.position)
                            else -> Unit
                        }
                    },
                ) {}
            }

            compose.onNodeWithContentDescription("锁定控制层").assertIsDisplayed()
            compose.onNodeWithContentDescription("快退 10 秒").assertIsDisplayed()
            compose.onNodeWithContentDescription("快进 10 秒").assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(listOf(59_000L), seeks) }

            compose.onNodeWithContentDescription("锁定控制层").performClick()
            compose.onNodeWithContentDescription("快退 10 秒").assertDoesNotExist()
            compose.onNodeWithContentDescription("快进 10 秒").assertDoesNotExist()
            compose.onNodeWithContentDescription("播放进度").assertDoesNotExist()

            compose.onNodeWithTag("player-gestures").performTouchInput {
                click(Offset(centerX, height * .35f))
            }
            compose.onNodeWithContentDescription("解锁控制层").assertIsDisplayed()
            compose.onNodeWithContentDescription("快进 10 秒").assertDoesNotExist()
            compose.onNodeWithContentDescription("解锁控制层").performClick()

            compose.onNodeWithContentDescription("锁定控制层").assertIsDisplayed()
            compose.onNodeWithContentDescription("快进 10 秒").assertIsDisplayed()
            compose.onNodeWithContentDescription("快退 10 秒").assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(listOf(59_000L, 49_000L), seeks) }
        } finally {
            compose.runOnUiThread { fixture?.close() }
        }
    }

    /** 暂停时推进超过自动隐藏时长确认菜单不收起，播放中触摸操作后重置计时，无操作满超时后菜单自动淡出并卸载。 */
    @Test
    fun playingControls_autoHideAfterTimeoutWhileInteractionAndPauseKeepThemVisible() {
        val engineState =
            MutableStateFlow(
                PlaybackSessionState(
                    status = PlaybackStatus.PAUSED,
                    positionMs = 20_000L,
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
                val holder = remember { PlaybackControlsFixture(context, stubEngine, scope).also { fixture = it } }
                val control by holder.controls.state.collectAsState()
                val playback by stubEngine.state.collectAsState()
                PlayerScreen(
                    PlayerUiState(
                        settings = AppSettings(control = ControlSettings(showSeekStepButtons = true)),
                        playback = playback,
                    ),
                    control,
                    false,
                    {},
                    { intent ->
                        when (intent) {
                            is PlayerIntent.Control -> holder.controls.dispatch(intent.action)
                            is PlayerIntent.Seek -> stubEngine.seek(intent.position)
                            else -> Unit
                        }
                    },
                ) {}
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()

            // 暂停态下超过自动隐藏时长也不应自动收起菜单。
            compose.mainClock.advanceTimeBy(DEFAULT_CONTROLS_AUTO_HIDE_MS.toLong() + 1_000L)
            compose.waitForIdle()
            assertTrue(
                "暂停态不应自动隐藏控制层",
                checkNotNull(fixture)
                    .controls.state.value.visible,
            )
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()

            // 切回播放态，推进 2.5 秒后点击按钮操作，验证倒计时被重置。
            compose.runOnIdle { engineState.value = engineState.value.copy(status = PlaybackStatus.PLAYING) }
            compose.mainClock.advanceTimeBy(2_500L)
            compose.waitForIdle()
            compose.onNodeWithContentDescription("快进 10 秒").performTouchInput { click() }
            compose.mainClock.advanceTimeBy(2_500L)
            compose.waitForIdle()
            assertTrue(
                "触摸交互后应重新计算完整自动隐藏时长",
                checkNotNull(fixture)
                    .controls.state.value.visible,
            )
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()

            // 停止交互并等待超过默认自动隐藏时间及退场动画完成，控制层应自动收起卸载。
            compose.mainClock.advanceTimeBy(2_200L)
            compose.waitForIdle()
            assertFalse(
                "播放中无操作超时后应自动隐藏控制层",
                checkNotNull(fixture)
                    .controls.state.value.visible,
            )
            compose.onNodeWithTag("player-top-scrim").assertDoesNotExist()
            compose.onNodeWithTag("player-bottom-scrim").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { fixture?.close() }
        }
    }

    /** 切换播放控制层显隐状态，验证收起后系统状态栏与导航栏一并隐藏，再次展开后恢复显示。 */
    @Test
    fun hidingAndShowingControls_togglesWindowSystemBarsImmersiveState() {
        var controlState by mutableStateOf(ControlState(visible = true))
        var decorView: View? = null
        compose.setContent {
            decorView = LocalView.current.rootView
            PlayerScreen(
                PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PAUSED, 10_000L, 60_000L, true)),
                controlState,
                false,
                {},
                {},
            ) {}
        }

        fun barsMatch(
            expectStatusVisible: Boolean,
            expectNavVisible: Boolean? = null,
        ): Boolean {
            val view = decorView ?: return false
            val insets = ViewCompat.getRootWindowInsets(view) ?: return false
            val statusVisible = insets.isVisible(WindowInsetsCompat.Type.statusBars())
            val navVisible = insets.isVisible(WindowInsetsCompat.Type.navigationBars())
            return statusVisible == expectStatusVisible &&
                (expectNavVisible == null || navVisible == expectNavVisible)
        }

        compose.waitUntil(timeoutMillis = 5_000L) { barsMatch(expectStatusVisible = true) }

        compose.runOnIdle { controlState = controlState.copy(visible = false) }
        compose.waitUntil(timeoutMillis = 5_000L) { barsMatch(expectStatusVisible = false, expectNavVisible = false) }

        compose.runOnIdle { controlState = controlState.copy(visible = true) }
        compose.waitUntil(timeoutMillis = 5_000L) { barsMatch(expectStatusVisible = true) }
    }

    /** 验证顶部返回按钮下方存在逐帧查看按钮区，默认暂停不显示逐帧条，点击后启用逐帧并展示前后帧控制，播放与暂停态不展示状态前缀文案。 */
    @Test
    fun topActionStripFrameStepToggle_andMinimalStatusTextAndSmoothSliderSeek() {
        var enteredCount = 0
        var exitedCount = 0
        val engineState =
            MutableStateFlow(
                PlaybackSessionState(
                    status = PlaybackStatus.PLAYING,
                    positionMs = 10_000L,
                    durationMs = 100_000L,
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

                override fun play() {
                    engineState.value = engineState.value.copy(status = PlaybackStatus.PLAYING)
                }

                override fun restart() = true

                override fun pause() {
                    engineState.value = engineState.value.copy(status = PlaybackStatus.PAUSED)
                }

                override fun seek(
                    positionMs: Long,
                    precise: Boolean,
                ) {
                    engineState.value = engineState.value.copy(positionMs = positionMs)
                }

                override fun selectVideo(id: String) = Unit

                override fun selectAudio(id: String) = Unit

                override fun selectSubtitle(id: String?) = Unit

                override suspend fun step(direction: FrameStepDirection) =
                    FrameStepResult.Success(10_033_333L, atFirstFrame = false, atLastFrame = false)

                override suspend fun enterFrameStepMode(): FrameStepResult {
                    enteredCount++
                    engineState.value = engineState.value.copy(status = PlaybackStatus.PAUSED)
                    return FrameStepResult.Success(engineState.value.positionMs * 1_000L, atFirstFrame = false, atLastFrame = false)
                }

                override fun exitFrameStepMode() {
                    exitedCount++
                }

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
        try {
            compose.setContent {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                val holder = remember { PlaybackControlsFixture(context, stubEngine, scope).also { fixture = it } }
                val control by holder.controls.state.collectAsState()
                val playback by stubEngine.state.collectAsState()
                PlayerScreen(
                    PlayerUiState(playback = playback),
                    control,
                    false,
                    {},
                    { intent ->
                        when (intent) {
                            is PlayerIntent.Control -> {
                                holder.controls.dispatch(intent.action)
                            }

                            is PlayerIntent.Seek -> {
                                stubEngine.seek(intent.position)
                            }

                            PlayerIntent.TogglePlay -> {
                                if (stubEngine.state.value.status == PlaybackStatus.PLAYING) {
                                    stubEngine.pause()
                                } else {
                                    stubEngine.play()
                                    holder.controls.onPlayback(stubEngine.state.value)
                                }
                            }

                            else -> {
                                Unit
                            }
                        }
                    },
                ) {}
            }

            // 播放、缓冲与暂停态下时间进度旁均不显示多余状态文案。
            compose.onNodeWithText("00:10 / 01:40").assertIsDisplayed()
            compose.onNodeWithText("播放中", substring = true).assertDoesNotExist()
            compose.runOnIdle { engineState.value = engineState.value.copy(status = PlaybackStatus.BUFFERING, buffering = 50f) }
            compose.onNodeWithText("缓冲中", substring = true).assertDoesNotExist()
            compose.runOnIdle { engineState.value = engineState.value.copy(status = PlaybackStatus.PAUSED) }
            compose.onNodeWithText("已暂停", substring = true).assertDoesNotExist()
            compose.onNodeWithContentDescription("上一帧").assertDoesNotExist()

            // 验证顶部按钮区位于返回按钮下方。
            val backBounds =
                compose
                    .onNodeWithContentDescription("返回")
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInWindow
            val stripBounds =
                compose
                    .onNodeWithTag("player-top-action-strip")
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInWindow
            val frameToggleBounds =
                compose
                    .onNodeWithContentDescription("逐帧查看")
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInWindow
            assertTrue("顶部按钮区应位于返回按钮下方", stripBounds.top >= backBounds.bottom - 1f)
            assertEquals("逐帧查看按钮应与返回按钮左侧对齐", backBounds.left, frameToggleBounds.left, 2f)

            // 点击逐帧查看按钮启用功能并展示底部逐帧控制。
            compose.onNodeWithContentDescription("逐帧查看").performClick()
            compose.waitUntil(timeoutMillis = 3_000L) { enteredCount == 1 }
            compose.onNodeWithContentDescription("上一帧").assertIsDisplayed()
            compose.onNodeWithContentDescription("下一帧").assertIsDisplayed()

            // 再次点击逐帧查看按钮关闭功能并隐藏底部逐帧控制。
            compose.onNodeWithContentDescription("逐帧查看").performClick()
            compose.runOnIdle { assertEquals(1, exitedCount) }
            compose.onNodeWithContentDescription("上一帧").assertDoesNotExist()

            // 在播放态下拖动进度条至 70%，松手后进度直接保持在目标位置而不闪回 00:10。
            compose.runOnIdle { engineState.value = engineState.value.copy(status = PlaybackStatus.PLAYING, positionMs = 10_000L) }
            compose.onNodeWithContentDescription("播放进度").performTouchInput {
                click(Offset(width * 0.7f, centerY))
            }
            compose.runOnIdle {
                assertTrue("定位后的进度应保持在目标位置附近", engineState.value.positionMs in 60_000L..80_000L)
            }
            compose.onNodeWithText("00:10 / 01:40").assertDoesNotExist()
        } finally {
            compose.runOnUiThread { fixture?.close() }
        }
    }
}
