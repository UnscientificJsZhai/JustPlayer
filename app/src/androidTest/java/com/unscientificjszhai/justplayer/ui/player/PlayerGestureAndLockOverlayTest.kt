package com.unscientificjszhai.justplayer.ui.player

import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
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
import androidx.test.core.app.ApplicationProvider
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

    /** 在紧凑窗口增减队列和快进按钮，检查播放键始终居中、两侧贴边且所有操作互不遮挡。 */
    @Test
    fun bottomControlGroupsKeepPlaybackCenteredAsActionsChange() {
        val media = MediaSource.LanVideo("server", "video.mp4", "video.mp4", ContentSignature(1, 0))
        val queue = (1L..3L).mapIndexed { index, id -> PlaylistItem(id, 1, index, media) }
        var showQueue by mutableStateOf(false)
        var showSeek by mutableStateOf(true)
        val intents = mutableListOf<PlayerIntent>()
        compose.setContent {
            Box(Modifier.width(320.dp)) {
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

        val viewport = bounds("播放进度")
        val touchTarget = with(compose.density) { 48.dp.toPx() }
        for ((withQueue, withSeek) in listOf(false to true, true to true, true to false)) {
            compose.runOnIdle {
                showQueue = withQueue
                showSeek = withSeek
            }
            val pause = bounds("暂停")
            assertEquals("暂停键水平居中", viewport.center.x, pause.center.x, 1f)
            val left = (if (withQueue) listOf("锁定控制层", "上一项", "下一项") else listOf("锁定控制层")).map(::bounds)
            val right = (if (withQueue) listOf("音轨与字幕", "从头播放") else listOf("音轨与字幕")).map(::bounds)
            assertTrue(left.first().center.x - viewport.left < touchTarget)
            assertTrue(viewport.right - right.last().center.x < touchTarget)
            assertTrue(left.maxOf { it.right } <= right.minOf { it.left })
            if (!withQueue) {
                assertEquals(pause.center.y, left.single().center.y, 1f)
                assertEquals(pause.center.y, right.single().center.y, 1f)
            }
            val center =
                if (withSeek) {
                    val rewind = bounds("快退 10 秒")
                    val forward = bounds("快进 10 秒")
                    assertTrue(rewind.right <= pause.left && pause.right <= forward.left)
                    assertEquals(pause.center.x, (rewind.center.x + forward.center.x) / 2, 1f)
                    assertEquals(rewind.center.y, forward.center.y, 1f)
                    assertEquals(pause.center.y, forward.center.y, 1f)
                    listOf(rewind, pause, forward)
                } else {
                    compose.onNodeWithContentDescription("快退 10 秒").assertDoesNotExist()
                    compose.onNodeWithContentDescription("快进 10 秒").assertDoesNotExist()
                    listOf(pause)
                }
            assertTrue("两侧按钮遮挡中央播放控件", (left + right).none { side -> center.any { side.overlaps(it) } })
            if (withQueue && withSeek) {
                compose.onNodeWithContentDescription("下一项").performTouchInput { click() }
                compose.runOnIdle { assertEquals(listOf(PlayerIntent.Control(ControlAction.Move(1))), intents) }
            }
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
}
