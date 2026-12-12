package com.unscientificjszhai.justplayer.ui.player

import android.os.SystemClock
import android.view.SurfaceView
import android.view.View
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.MediaSource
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

/** 验证播放控制、选轨、手势开关及窗口系统栏与播放器状态的一致性。 */
@RunWith(AndroidJUnit4::class)
class PlayerControlInteractionsTest {
    @get:Rule val compose = createComposeRule()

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

    /** 按住与松开时都应经过中间尺寸，松手后恢复原来的大小。 */
    @Test
    fun progressThumbAnimatesOnPressAndRelease() {
        val slider = showProgressAtMidpoint()

        fun diameterAfter(millis: Long): Int {
            compose.mainClock.advanceTimeBy(millis)
            val pixels = slider.captureToImage().toPixelMap()
            // 沿光标中心竖线测量实心部分，排除外围的半透明波纹。
            val x = pixels.width / 2
            val threshold = pixels[x, pixels.height / 2].luminance() / 2
            return (0 until pixels.height).count { pixels[x, it].luminance() > threshold }
        }

        compose.mainClock.autoAdvance = false
        try {
            val initial = diameterAfter(200L)
            slider.performTouchInput { down(center) }
            val growing = diameterAfter(96L)
            val held = diameterAfter(200L)
            slider.performTouchInput { up() }
            val shrinking = diameterAfter(96L)
            val released = diameterAfter(200L)
            assertTrue("按下时应逐渐放大", initial < growing && growing < held)
            assertTrue("松手时应逐渐缩小", held > shrinking && shrinking > released)
            assertEquals(initial, released)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 只有从圆形光标起手才出现波纹，按住拖动时波纹跟随光标，点击轨道仍能跳转。 */
    @Test
    fun progressRippleRequiresInitialThumbHit() {
        val seeks = mutableListOf<Long>()
        val slider = showProgressAtMidpoint { seeks += it }

        fun hasRipple(fromFraction: Float = 0f): Boolean {
            val pixels = slider.captureToImage().toPixelMap()
            // 在放大后的光标与波纹外缘之间取样，避开光标边缘的抗锯齿像素。
            val y = (pixels.height / 2 - with(compose.density) { 10.dp.roundToPx() }).coerceAtLeast(0)
            val start = (pixels.width * fromFraction).toInt()
            return (start until pixels.width).any { pixels[it, y] != pixels[0, y] }
        }

        slider.performTouchInput { down(center) }
        compose.waitUntil(2_000) { hasRipple() }
        slider.performTouchInput { moveTo(Offset(width * .8f, centerY)) }
        compose.waitUntil(2_000) { hasRipple(fromFraction = .6f) }
        slider.performTouchInput { up() }
        compose.waitUntil(2_000) { !hasRipple() }
        compose.runOnIdle { assertTrue(seeks.single() > 30_000L) }

        slider.performTouchInput { down(center + Offset(5.dp.toPx(), 5.dp.toPx())) }
        assertFalse("落在光标外接正方形的角上不应触发波纹", hasRipple())
        slider.performTouchInput { moveTo(Offset(width * .8f, centerY)) }
        assertFalse("从圆外开始拖动不应触发波纹", hasRipple())
        slider.performTouchInput { cancel() }

        slider.performTouchInput { down(Offset(width * .25f, centerY)) }
        assertFalse("直接按下轨道不应触发波纹", hasRipple())
        slider.performTouchInput { up() }
        compose.runOnIdle { assertTrue(seeks.last() < 30_000L) }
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

    /** 关闭双击跳转后分别双击两侧和中央，确认左中右均响应暂停/播放；同时开启单击暂停时双击任意位置均展示播放器菜单且保留首击的播放切换。 */
    @Test
    fun disablingDoubleTapSeek_togglesPlaybackOrShowsMenuAcrossAllZones() {
        val sent = mutableListOf<PlayerIntent>()
        var tapPlayback by mutableStateOf(false)
        compose.setContent {
            PlayerGestures(
                ControlSettings(doubleTapGestureEnabled = false, tapPlaybackEnabled = tapPlayback),
                ControlState(),
                20000,
                120000,
                true,
                sent::add,
            )
        }
        val canvas = compose.onNodeWithTag("player-gestures")
        canvas.performTouchInput {
            doubleClick(Offset(width * .15f, centerY))
            doubleClick(Offset(width * .85f, centerY))
            doubleClick(Offset(centerX, centerY))
        }
        compose.runOnIdle {
            assertFalse(sent.any { it is PlayerIntent.Seek })
            assertEquals(3, sent.count { it == PlayerIntent.TogglePlay })
            sent.clear()
            tapPlayback = true
        }
        canvas.performTouchInput {
            doubleClick(Offset(width * .15f, centerY))
            doubleClick(Offset(width * .85f, centerY))
            doubleClick(Offset(centerX, centerY))
        }
        compose.runOnIdle {
            assertFalse(sent.any { it is PlayerIntent.Seek })
            assertEquals(3, sent.count { it == PlayerIntent.Control(ControlAction.SetVisible(true)) })
            // 每次双击的首击立即切换播放，第二击只显示面板、不再切回。
            assertEquals(3, sent.count { it == PlayerIntent.TogglePlay })
        }
    }

    /** 启用单击播放模式后双击中央、双击右侧及单击，依次检查中央双击立即切换播放后再显示面板、右侧双击只快进、单击只暂停。 */
    @Test
    fun tapPlaybackModeKeepsDoubleTapActionsIndependent() {
        val sent = mutableListOf<PlayerIntent>()
        compose.setContent {
            PlayerGestures(ControlSettings(tapPlaybackEnabled = true), ControlState(), 20000, 120000, true, sent::add)
        }
        val canvas = compose.onNodeWithTag("player-gestures")
        canvas.performTouchInput {
            doubleClick(Offset(centerX, centerY))
            doubleClick(Offset(width * .85f, centerY))
            click(Offset(centerX, centerY))
        }
        compose.waitUntil(2_000) { sent.count { it == PlayerIntent.TogglePlay } == 2 }
        compose.runOnIdle {
            assertEquals(
                listOf(
                    PlayerIntent.TogglePlay,
                    PlayerIntent.Control(ControlAction.SetVisible(true)),
                    PlayerIntent.Seek(30000),
                    PlayerIntent.TogglePlay,
                ),
                sent,
            )
        }
    }

    /** 播放中长按再松手，应成对发送临时两倍速命令且不触发单击或拖动。 */
    @Test
    fun holdAndReleaseOnlyControlsTemporarySpeed() {
        val sent = mutableListOf<PlayerIntent>()
        compose.setContent {
            PlayerGestures(ControlSettings(holdForDoubleSpeed = true), ControlState(), 20000, 120000, true, sent::add, playing = true)
        }
        compose.onNodeWithTag("player-gestures").performTouchInput { longClick() }
        compose.runOnIdle {
            assertEquals(listOf(true, false).map { PlayerIntent.Control(ControlAction.HoldDoubleSpeed(it)) }, sent)
        }
    }

    /** 校验播放与暂停态下横向滑动预览及松手行为：微动不定位，播放态松手继续播放，暂停态松手保持暂停。 */
    @Test
    fun horizontalScrubShowsPreviewHudAndSubSlopJitterDoesNotSeek() {
        val sent = mutableListOf<PlayerIntent>()
        var status by mutableStateOf(PlaybackStatus.PLAYING)
        compose.setContent {
            var controls by remember { mutableStateOf(ControlState(visible = false)) }
            PlayerScreen(
                PlayerUiState(
                    settings = AppSettings(control = ControlSettings()),
                    playback = PlaybackSessionState(status, 30_000L, 120_000L, true),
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
            val seekIntent = sent.filterIsInstance<PlayerIntent.Seek>().single()
            assertTrue("播放态横向拖动松手后应继续从目标位置播放", seekIntent.resumePlayback)
            sent.clear()
            status = PlaybackStatus.PAUSED
        }

        canvas.performTouchInput {
            down(Offset(width * .2f, centerY))
            moveBy(Offset(width * .3f, 0f))
            up()
        }
        compose.runOnIdle {
            val pausedSeek = sent.filterIsInstance<PlayerIntent.Seek>().single()
            assertFalse("暂停态横向拖动松手后应保持暂停，不得自动继续播放", pausedSeek.resumePlayback)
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
            object : StubPlayerEngine(engineState) {
                override fun seek(
                    positionMs: Long,
                    precise: Boolean,
                ) {
                    seeks += positionMs
                    super.seek(positionMs, precise)
                }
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
            compose.onNodeWithTag("player-unlock-left").assertIsDisplayed()
            compose.onNodeWithTag("player-unlock-right").assertIsDisplayed()
            compose.onNodeWithContentDescription("快进 10 秒").assertDoesNotExist()
            compose.onNodeWithTag("player-unlock-left").performClick()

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
        val stubEngine = StubPlayerEngine(engineState)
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

    /**
     * 暂停测试时钟后从隐藏态展开控制层，只推进约三帧动画时间，验证系统栏与控制层同时开始淡入，
     * 不再等到控制层淡入结束后才延迟显示。
     */
    @Test
    fun showingControls_startsSystemBarsWithControlsFade() {
        var controlState by mutableStateOf(ControlState(visible = false))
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

        fun statusBarVisible(): Boolean =
            compose.runOnUiThread {
                decorView
                    ?.let(ViewCompat::getRootWindowInsets)
                    ?.isVisible(WindowInsetsCompat.Type.statusBars()) == true
            }

        compose.waitUntil(timeoutMillis = 5_000L) { !statusBarVisible() }
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread { controlState = controlState.copy(visible = true) }
            // 旧实现会在控制层淡入期间额外等待 180 ms 才请求显示系统栏。
            compose.mainClock.advanceTimeBy(48L)
            val deadline = SystemClock.uptimeMillis() + 2_000L
            while (!statusBarVisible() && SystemClock.uptimeMillis() < deadline) {
                Thread.sleep(16L)
            }
            assertTrue("系统栏应与控制层在同一时刻开始显示", statusBarVisible())
            compose.onNodeWithTag("player-top-scrim").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 验证顶部逐帧查看开关可启用与退出逐帧控制条，且默认暂停态不自动展开逐帧控制条。 */
    @Test
    fun topActionStripFrameStepToggle_enablesAndExitsFrameControls() {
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
            object : StubPlayerEngine(engineState) {
                override suspend fun enterFrameStepMode(): FrameStepResult {
                    enteredCount++
                    engineState.value = engineState.value.copy(status = PlaybackStatus.PAUSED)
                    return FrameStepResult.Success(engineState.value.positionMs * 1_000L, atFirstFrame = false, atLastFrame = false)
                }

                override fun exitFrameStepMode() {
                    exitedCount++
                }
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
                        if (intent is PlayerIntent.Control) {
                            holder.controls.dispatch(intent.action)
                        }
                    },
                ) {}
            }

            compose.onNodeWithTag("player-current-time").assertIsDisplayed()
            compose.onNodeWithTag("player-total-time").assertIsDisplayed()
            compose.onNodeWithText("00:10").assertIsDisplayed()
            compose.onNodeWithText("01:40").assertIsDisplayed()
            compose.runOnIdle { engineState.value = engineState.value.copy(status = PlaybackStatus.PAUSED) }
            compose.onNodeWithContentDescription("上一帧").assertDoesNotExist()
            compose.onNodeWithTag("player-top-action-strip").assertIsDisplayed()

            // 点击逐帧查看按钮启用功能并展示底部逐帧控制。
            compose.onNodeWithContentDescription("逐帧查看").assertIsDisplayed().performClick()
            compose.waitUntil(timeoutMillis = 3_000L) { enteredCount == 1 }
            compose.onNodeWithContentDescription("上一帧").assertIsDisplayed()
            compose.onNodeWithContentDescription("下一帧").assertIsDisplayed()

            // 再次点击逐帧查看按钮关闭功能并隐藏底部逐帧控制。
            compose.onNodeWithContentDescription("逐帧查看").performClick()
            compose.runOnIdle { assertEquals(1, exitedCount) }
            compose.onNodeWithContentDescription("上一帧").assertDoesNotExist()
        } finally {
            compose.runOnUiThread { fixture?.close() }
        }
    }

    /**
     * 提供默认空实现的测试用播放器引擎桩基类，供各交互用例按需重写定位或逐帧行为。
     *
     * @param engineState 由测试用例驱动的可变播放状态流。
     */
    private open class StubPlayerEngine(
        protected val engineState: MutableStateFlow<PlaybackSessionState>,
    ) : PlayerEngine {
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
            engineState.value = engineState.value.copy(positionMs = positionMs)
        }

        override fun selectVideo(id: String) = Unit

        override fun selectAudio(id: String) = Unit

        override fun selectSubtitle(id: String?) = Unit

        override suspend fun step(direction: FrameStepDirection): FrameStepResult =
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
}
