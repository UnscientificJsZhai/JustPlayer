package com.unscientificjszhai.justplayer.ui.player

import android.content.res.Configuration
import android.view.SurfaceView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.ExternalSubtitle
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
import com.unscientificjszhai.justplayer.ui.player.controls.SessionOrientation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 验证新增的倍速防抖、画幅循环、旋转按钮、双指缩放、加载动画与外挂轨道卸载交互。 */
@RunWith(AndroidJUnit4::class)
class PlayerNewControlsAndTracksTest {
    @get:Rule val compose = createComposeRule()

    /** 在 1.00× 时长按与拖动倍速按钮经过 1.00×，确认文字始终以固定宽度显示直到松手且不误触预设跳转。 */
    @Test
    fun speedButton_keepsFixedWidthLabelVisibleDuringAdjustmentEvenAtUnity() {
        var control by mutableStateOf(ControlState(speed = 1f))
        val speedActions = mutableListOf<ControlAction.Speed>()
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                PlayerScreen(
                    PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, 10_000L, 60_000L, true)),
                    control,
                    false,
                    {},
                    { intent ->
                        val speedAction = (intent as? PlayerIntent.Control)?.action as? ControlAction.Speed
                        if (speedAction != null) {
                            speedActions += speedAction
                            control = control.copy(speed = speedAction.value)
                        }
                    },
                ) {}
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithTag("player-speed-label", useUnmergedTree = true).assertDoesNotExist()

            // 长按超过长按阈值但仍处于 1.00× 时，速度文字必须保持显示。
            val speedBtn = compose.onNodeWithTag("player-speed")
            speedBtn.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(600L)
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val unityWidth =
                compose
                    .onNodeWithTag("player-speed-label", useUnmergedTree = true)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInWindow
                    .width

            // 向右拖动改变倍速后，确认倍速实际升高且文字宽度与 1.00× 时一致以杜绝横向抖动。
            speedBtn.performTouchInput { moveBy(Offset(80f, 0f)) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertTrue("向右拖动应实际提高倍速，当前=${control.speed}", control.speed > 1f)
            assertTrue("拖动应发出预览调速命令", speedActions.any { !it.persist && it.value > 1f })
            val fasterWidth =
                compose
                    .onNodeWithTag("player-speed-label", useUnmergedTree = true)
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInWindow
                    .width
            assertEquals("不同倍速文字应保持固定宽度避免抖动", unityWidth, fasterWidth, 1f)

            // 拖回 1.00× 且未松手时，文字依然保持可见；松手后回到 1.00× 隐藏且不误触单击跳预设。
            speedBtn.performTouchInput { moveBy(Offset(-80f, 0f)) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithTag("player-speed-label", useUnmergedTree = true).assertIsDisplayed()

            speedBtn.performTouchInput { up() }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals(1f, control.speed, 0.001f)
            compose.onNodeWithTag("player-speed-label", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 打开音轨与字幕面板，验证本地与局域网自定义加载项可用，且仅外挂音轨和外挂字幕提供卸载按钮并分发对应移除意图。 */
    @Test
    fun trackSheet_showsCustomLoadersAndExternalRemoveButtonsOnlyForExternalTracks() {
        val intents = mutableListOf<PlayerIntent>()
        val state =
            PlayerUiState(
                playback =
                    PlaybackSessionState(
                        status = PlaybackStatus.PLAYING,
                        audioTracks =
                            listOf(
                                EngineTrack(
                                    id = "audio/1",
                                    label = "日语原声",
                                    selected = false,
                                ),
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
                                EngineTrack(
                                    id = "spu/1",
                                    label = "简中特效",
                                    selected = false,
                                ),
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
        compose.setContent {
            SubtitleSelectionSheet(state, intents::add) {}
        }

        compose.onNodeWithText("加载本地音轨").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("从局域网共享选择音轨").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("手动选择本地字幕").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("从局域网共享选择字幕").performScrollTo().assertIsDisplayed()

        compose.onNode(hasContentDescription("取消加载 日语原声")).assertDoesNotExist()
        compose.onNode(hasContentDescription("取消加载 简中特效")).assertDoesNotExist()
        compose.onNode(hasContentDescription("取消加载 commentary.flac")).performScrollTo().assertIsDisplayed().performClick()
        compose.onNode(hasContentDescription("取消加载 custom.srt")).performScrollTo().assertIsDisplayed().performClick()

        compose.runOnIdle {
            assertTrue(PlayerIntent.PickAudioFile in intents)
            assertTrue(PlayerIntent.PickSubtitleFile in intents)
            assertTrue(PlayerIntent.RemoveExternalAudio("ext-audio:1") in intents)
            assertTrue(PlayerIntent.RemoveExternalSubtitle("content://subs/custom.srt") in intents)
        }
    }

    /** 打开视频转为缓冲时，连续加载满 250 ms 才显示动画，恢复播放时立即隐藏。 */
    @Test
    fun loadingIndicator_keepsWaitingTimeAcrossOpeningAndBuffering() {
        var playback by mutableStateOf(PlaybackSessionState(PlaybackStatus.OPENING))
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                PlayerScreen(PlayerUiState(playback = playback), ControlState(), false, {}, {}) {}
            }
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

    /** 验证短暂的 IO 缓冲不闪现动画，持续缓冲时加载动画与滑动预览 HUD 互不遮挡，进度行布局保持稳定。 */
    @Test
    fun ioBuffering_showsNativeLoadingIndicatorWithoutOverlappingHud() {
        var playback by mutableStateOf(
            PlaybackSessionState(PlaybackStatus.PLAYING, 9_000L, 5_400_000L, seekable = true, ioBuffering = false),
        )
        var control by mutableStateOf(
            ControlState(visible = true, scrubPreviewMs = 9_000L, scrubDeltaMs = 5_000L),
        )
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                PlayerScreen(
                    PlayerUiState(playback = playback),
                    control,
                    false,
                    {},
                    {},
                ) {}
            }
            compose.mainClock.advanceTimeBy(200L)
            compose.waitForIdle()
            val indicator = compose.onNodeWithTag("player-loading-indicator")
            indicator.assertDoesNotExist()
            val hudBeforeLoading = compose.onNodeWithTag("player-hud").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val currentBefore = compose.onNodeWithTag("player-current-time").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val sliderBefore = compose.onNodeWithTag("player-progress-slider").assertIsDisplayed().fetchSemanticsNode().boundsInWindow

            // 快速定位后又开始缓冲，第二次等待应从头计时。
            compose.runOnIdle { playback = playback.copy(ioBuffering = true) }
            compose.mainClock.advanceTimeBy(240L)
            indicator.assertDoesNotExist()
            compose.runOnIdle { playback = playback.copy(ioBuffering = false) }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { playback = playback.copy(ioBuffering = true) }
            compose.mainClock.advanceTimeBy(240L)
            indicator.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(48L)
            compose.waitForIdle()
            val hudDuringLoading = compose.onNodeWithTag("player-hud").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val loadingBounds = indicator.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertFalse("原生加载动画不应与中央预览 HUD 重叠", hudDuringLoading.overlaps(loadingBounds))
            assertEquals("加载动画出现不应导致 HUD 纵向位移", hudBeforeLoading.top, hudDuringLoading.top, 1f)
            assertEquals("加载动画出现不应导致 HUD 底部抖动", hudBeforeLoading.bottom, hudDuringLoading.bottom, 1f)

            // 滑动跨越 00:09 -> 59:59 -> 1:05:12 时，HUD 宽度以及进度行时间与滑块边界均保持固定。
            compose.runOnIdle {
                control = control.copy(scrubPreviewMs = 3_912_000L, scrubDeltaMs = -754_000L)
                playback = playback.copy(ioBuffering = false)
            }
            compose.mainClock.advanceTimeBy(50L)
            compose.waitForIdle()
            indicator.assertDoesNotExist()
            val hudAfterScrub = compose.onNodeWithTag("player-hud").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val currentAfter = compose.onNodeWithTag("player-current-time").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val sliderAfter = compose.onNodeWithTag("player-progress-slider").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertEquals("加载动画消失后 HUD 纵向位置应保持不变", hudBeforeLoading.top, hudAfterScrub.top, 1f)
            assertEquals("滑动预览文本变化时 HUD 宽度应保持稳定", hudBeforeLoading.width, hudAfterScrub.width, 1f)
            assertEquals("跨小时时间戳切换时左侧当前时间宽度应保持固定", currentBefore.width, currentAfter.width, 1f)
            assertEquals("跨小时时间戳切换时进度条左边界应保持固定", sliderBefore.left, sliderAfter.left, 1f)
            assertEquals("跨小时时间戳切换时进度条右边界应保持固定", sliderBefore.right, sliderAfter.right, 1f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 点击右下角画面比例按钮循环切换四种模式并显示 HUD 名称，点击旋转按钮切换横竖屏会话方向。 */
    @Test
    fun aspectRatioCycleAndRotateButtons_updateControlStateAndHud() {
        val appliedScales = mutableListOf<VideoScaleMode>()
        val stubEngine = stubEngineForControls(onScale = appliedScales::add)
        var fixture: PlaybackControlsFixture? = null
        var currentlyLandscape = false
        try {
            compose.setContent {
                val context = LocalContext.current
                currentlyLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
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
                        if (intent is PlayerIntent.Control) holder.controls.dispatch(intent.action)
                    },
                ) {}
            }

            val aspectBtn = compose.onNodeWithTag("player-aspect-ratio").assertIsDisplayed()
            aspectBtn.performClick()
            compose.onNodeWithText("16:9").assertIsDisplayed()
            aspectBtn.performClick()
            compose.onNodeWithText("4:3").assertIsDisplayed()
            aspectBtn.performClick()
            compose.onNodeWithText("拉伸到屏幕比例").assertIsDisplayed()
            aspectBtn.performClick()
            compose.onNodeWithText("原始比例").assertIsDisplayed()

            compose.runOnIdle {
                assertEquals(
                    listOf(VideoScaleMode.RATIO_16_9, VideoScaleMode.RATIO_4_3, VideoScaleMode.FIT_SCREEN, VideoScaleMode.BEST_FIT),
                    appliedScales,
                )
            }

            val expectedOrientation =
                if (currentlyLandscape) SessionOrientation.PORTRAIT else SessionOrientation.LANDSCAPE
            val rotateButton = compose.onNodeWithTag("player-rotate-screen").assertIsDisplayed()
            rotateButton.performClick()
            compose.runOnIdle {
                assertEquals(
                    "点击旋转按钮应切换到当前屏幕方向的反方向",
                    expectedOrientation,
                    checkNotNull(fixture).controls.state.value.sessionOrientation,
                )
                assertFalse("手动旋转后应解除方向锁定", checkNotNull(fixture).controls.state.value.orientationLocked)
            }
        } finally {
            compose.runOnUiThread { fixture?.close() }
        }
    }

    /** 开关双指缩放设置，验证关闭时不触发缩放命令，开启后双指外张触发放大 Zoom 命令并在松手后结束缩放状态。 */
    @Test
    fun pinchToZoomGesture_respectsSettingAndDispatchesZoomActions() {
        var enabled by mutableStateOf(false)
        var control by mutableStateOf(ControlState(visible = false))
        val zoomEvents = mutableListOf<ControlAction.Zoom>()
        compose.setContent {
            Box(Modifier.size(400.dp, 300.dp)) {
                PlayerGestures(
                    preferences = ControlSettings(pinchToZoomEnabled = enabled),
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

        val canvas = compose.onNodeWithTag("player-gestures")
        canvas.performTouchInput {
            pinch(
                start0 = Offset(width * 0.4f, centerY),
                end0 = Offset(width * 0.2f, centerY),
                start1 = Offset(width * 0.6f, centerY),
                end1 = Offset(width * 0.8f, centerY),
            )
        }
        compose.runOnIdle {
            assertTrue("关闭双指缩放时不应触发缩放命令", zoomEvents.isEmpty())
            enabled = true
        }

        canvas.performTouchInput {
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

    private fun stubEngineForControls(onScale: (VideoScaleMode) -> Unit): PlayerEngine {
        val state =
            MutableStateFlow(
                PlaybackSessionState(
                    status = PlaybackStatus.PLAYING,
                    positionMs = 20_000L,
                    durationMs = 120_000L,
                    seekable = true,
                ),
            )
        return object : PlayerEngine {
            override val state = state.asStateFlow()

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
            ) = Unit

            override fun selectVideo(id: String) = Unit

            override fun selectAudio(id: String) = Unit

            override fun selectSubtitle(id: String?) = Unit

            override suspend fun step(direction: FrameStepDirection) =
                FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)

            override suspend fun setSpeed(speed: Float) = true

            override fun setTimeStretching(enabled: Boolean) = true

            override fun setAudioDelay(delayUs: Long) = Unit

            override fun setSubtitleDelay(delayUs: Long) = Unit

            override fun setScale(mode: VideoScaleMode) = onScale(mode)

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
}
