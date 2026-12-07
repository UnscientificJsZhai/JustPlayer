package com.unscientificjszhai.justplayer.ui.player

import android.view.SurfaceView
import android.view.View
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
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

    /** 关闭双击跳转后检查三种滑动仍可用，锁定时隐藏播放按钮，解锁后点击只发送一次播放命令。 */
    @Test
    fun dragsStayEnabledAndLockPreventsPlaybackButtons() {
        val transmitted = mutableListOf<PlayerIntent>()
        val preferences = ControlSettings(doubleTapGestureEnabled = false)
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
        compose.runOnIdle {
            assertTrue(transmitted.any { it is PlayerIntent.Seek })
            val commands = transmitted.filterIsInstance<PlayerIntent.Control>().map { it.action }
            assertTrue(commands.any { it is ControlAction.Brightness })
            assertTrue(commands.any { it is ControlAction.Volume })
            transmitted.clear()
        }
        canvas.performTouchInput { click(Offset(centerX, height * .35f)) }
        compose.waitUntil(2_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("锁定控制层")).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithContentDescription("锁定控制层").assertDoesNotExist()
        canvas.performClick()
        compose.waitUntil(2_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("锁定控制层")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("锁定控制层").performClick()
        compose.onNodeWithContentDescription("播放").assertDoesNotExist()
        canvas.performTouchInput { click(Offset(centerX, height * .35f)) }
        compose.onNodeWithTag("player-unlock-left").assertIsDisplayed()
        compose.onNodeWithTag("player-unlock-right").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("播放").performClick()
        compose.runOnIdle { assertEquals(listOf(PlayerIntent.TogglePlay), transmitted) }
    }

    /** 关闭双击跳转后分别双击两侧和中央，确认左中右均响应暂停/播放；同时开启单击暂停时双击任意位置均展示播放器菜单。 */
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
        }
    }

    /** 启用单击播放模式后双击中央、双击右侧及单击，依次检查显示面板、快进和暂停只触发各自的动作。 */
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
        compose.waitUntil(2_000) { PlayerIntent.TogglePlay in sent }
        compose.runOnIdle {
            assertEquals(
                listOf(PlayerIntent.Control(ControlAction.SetVisible(true)), PlayerIntent.Seek(30000), PlayerIntent.TogglePlay),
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

                            else -> {}
                        }
                    },
                ) {}
            }

            // 播放、缓冲与暂停态下时间进度旁均不显示多余状态文案，当前时间在进度条左侧同行、完整时间在右侧同行。
            val currentTimeNode = compose.onNodeWithTag("player-current-time").assertIsDisplayed()
            val totalTimeNode = compose.onNodeWithTag("player-total-time").assertIsDisplayed()
            val sliderBounds = compose.onNodeWithContentDescription("播放进度").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val currentBounds = currentTimeNode.fetchSemanticsNode().boundsInWindow
            val totalBounds = totalTimeNode.fetchSemanticsNode().boundsInWindow
            compose.onNodeWithText("00:10").assertIsDisplayed()
            compose.onNodeWithText("01:40").assertIsDisplayed()
            assertTrue("当前时间应位于进度条左侧", currentBounds.right <= sliderBounds.left + 1f)
            assertTrue("完整时间应位于进度条右侧", totalBounds.left >= sliderBounds.right - 1f)
            assertEquals("当前时间与完整时间应与进度条同一水平行", currentBounds.center.y, totalBounds.center.y, 4f)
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
            compose.onNodeWithText("00:10").assertDoesNotExist()
        } finally {
            compose.runOnUiThread { fixture?.close() }
        }
    }
}
