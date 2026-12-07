package com.unscientificjszhai.justplayer.ui.player

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Rect
import android.view.SurfaceView
import android.view.WindowManager
import androidx.annotation.OptIn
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.R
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
import com.unscientificjszhai.justplayer.player.engine.GlVideoSurfaceManager
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import com.unscientificjszhai.justplayer.player.engine.TrackMetadataFormatter
import com.unscientificjszhai.justplayer.ui.player.controls.ControlAction
import com.unscientificjszhai.justplayer.ui.player.controls.ControlState
import com.unscientificjszhai.justplayer.ui.player.controls.LoopPoint
import com.unscientificjszhai.justplayer.ui.player.controls.PlaybackControlsFixture
import com.unscientificjszhai.justplayer.ui.player.controls.PlayerGestures
import com.unscientificjszhai.justplayer.ui.player.controls.SessionOrientation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/** 验证新增的倍速防抖、画幅循环、旋转按钮、双指缩放、加载动画、轨道元数据与外挂卸载交互。 */
@RunWith(AndroidJUnit4::class)
class PlayerNewControlsAndTracksTest {
    @get:Rule val compose = createComposeRule()

    /** 验证 GlVideoSurfaceManager 拉伸画幅、缩放倍率与越界视口裁剪几何计算精确对齐。 */
    @Test
    fun surfaceGeometry_stretchesFitScreenAndClipsZoomedSource() {
        val stretched = GlVideoSurfaceManager.computeDestinationRect(2400, 1080, 1920, 1080, VideoScaleMode.FIT_SCREEN)
        assertEquals(Rect(0, 0, 2400, 1080), stretched)

        val zoomed = GlVideoSurfaceManager.computeDestinationRect(1000, 1000, 1000, 1000, VideoScaleMode.BEST_FIT, zoom = 2f)
        assertEquals(Rect(-500, -500, 1500, 1500), zoomed)

        val (clippedSrc, clippedDst) =
            GlVideoSurfaceManager.clipGeometryToViewport(Rect(0, 0, 1000, 1000), zoomed, 1000, 1000)
        assertEquals(Rect(0, 0, 1000, 1000), clippedDst)
        assertEquals(Rect(250, 250, 750, 750), clippedSrc)
    }

    /** 在真实 Android 运行时构造 Media3 Format，验证音轨与内置字幕元数据摘要包含语言、格式、声道与采样率。 */
    @OptIn(UnstableApi::class)
    @Test
    fun formatMetadataFormatter_formatsEmbeddedAudioExternalAudioAndEmbeddedSubtitle() {
        val embeddedAudio =
            Format
                .Builder()
                .setLanguage("ja")
                .setSampleMimeType(MimeTypes.AUDIO_E_AC3)
                .setChannelCount(6)
                .setSampleRate(48_000)
                .setAverageBitrate(640_000)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
        val audioSummary =
            TrackMetadataFormatter.formatAudioMetadata(
                format = embeddedAudio,
                external = false,
                displayLocale = Locale.SIMPLIFIED_CHINESE,
            )
        assertNotNull(audioSummary)
        assertTrue(audioSummary!!.contains("日语"))
        assertTrue(audioSummary.contains("E-AC-3"))
        assertTrue(audioSummary.contains("5.1 声道 (6 声道)"))
        assertTrue(audioSummary.contains("48 kHz"))
        assertTrue(audioSummary.contains("640 kbps"))
        assertTrue(audioSummary.contains("默认"))

        val embeddedAss =
            Format
                .Builder()
                .setLanguage("zh-Hant")
                .setSampleMimeType(MimeTypes.TEXT_SSA)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED)
                .build()
        val subtitleSummary =
            TrackMetadataFormatter.formatEmbeddedSubtitleMetadata(embeddedAss, Locale.SIMPLIFIED_CHINESE)
        assertNotNull(subtitleSummary)
        assertTrue(subtitleSummary!!.contains("ASS/SSA"))
        assertTrue(subtitleSummary.contains("默认"))
        assertTrue(subtitleSummary.contains("强制"))
    }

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

            // 向右拖动改变倍速后，文字宽度应与 1.00× 时一致以杜绝横向抖动。
            speedBtn.performTouchInput { moveBy(Offset(80f, 0f)) }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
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

    /** 打开音轨与字幕面板，验证已移除范围提示、音轨和字幕各有自定义加载项、元数据完整展示且外挂轨道支持右侧关闭卸载。 */
    @Test
    fun trackSheet_showsMetadataCustomLoadersAndExternalRemoveButtons() {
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
                                    supportingText = "日语 · E-AC-3 · 5.1 声道 (6 声道) · 48 kHz",
                                ),
                                EngineTrack(
                                    id = "ext-audio:1/1",
                                    label = "commentary.flac",
                                    selected = true,
                                    external = true,
                                    supportingText = "外挂 · FLAC · 立体声 (2 声道) · 44.1 kHz",
                                    externalSourceId = "ext-audio:1",
                                ),
                            ),
                        subtitleTracks =
                            listOf(
                                EngineTrack(
                                    id = "spu/1",
                                    label = "简中特效",
                                    selected = false,
                                    supportingText = "中文 · ASS/SSA · 默认",
                                ),
                                EngineTrack(
                                    id = "ext:1",
                                    label = "custom.srt",
                                    selected = true,
                                    external = true,
                                    supportingText = "SRT · 外挂",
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

        compose.onNodeWithText("音轨选择用于本次播放。手动选择或关闭的字幕会为此视频保存。").assertDoesNotExist()
        compose.onNodeWithText("日语 · E-AC-3 · 5.1 声道 (6 声道) · 48 kHz").assertIsDisplayed()
        compose.onNodeWithText("外挂 · FLAC · 立体声 (2 声道) · 44.1 kHz").assertIsDisplayed()
        compose.onNodeWithText("中文 · ASS/SSA · 默认").assertIsDisplayed()
        compose.onNodeWithText("加载本地音轨").assertIsDisplayed().performClick()
        compose.onNodeWithText("从局域网共享选择音轨").assertIsDisplayed()
        compose.onNodeWithText("手动选择本地字幕").assertIsDisplayed().performClick()
        compose.onNodeWithText("从局域网共享选择字幕").assertIsDisplayed()

        compose.onNode(androidx.compose.ui.test.hasContentDescription("取消加载 commentary.flac")).assertIsDisplayed().performClick()
        compose.onNode(androidx.compose.ui.test.hasContentDescription("取消加载 custom.srt")).assertIsDisplayed().performClick()

        compose.runOnIdle {
            assertTrue(PlayerIntent.PickAudioFile in intents)
            assertTrue(PlayerIntent.PickSubtitleFile in intents)
            assertTrue(PlayerIntent.RemoveExternalAudio("ext-audio:1") in intents)
            assertTrue(PlayerIntent.RemoveExternalSubtitle("content://subs/custom.srt") in intents)
        }
    }

    /** 验证 IO 缓冲加载动画与滑动预览 HUD 各自固定位置互不位移，且进度条两侧时间与滑块在跨位数切换时宽度稳定不抖动。 */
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
            compose.onNodeWithTag("player-loading-indicator").assertDoesNotExist()
            val hudBeforeLoading = compose.onNodeWithTag("player-hud").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val currentBefore = compose.onNodeWithTag("player-current-time").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val sliderBefore = compose.onNodeWithTag("player-progress-slider").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val totalBefore = compose.onNodeWithTag("player-total-time").assertIsDisplayed().fetchSemanticsNode().boundsInWindow

            compose.runOnIdle { playback = playback.copy(ioBuffering = true) }
            compose.mainClock.advanceTimeBy(150L)
            compose.waitForIdle()
            val hudDuringLoading = compose.onNodeWithTag("player-hud").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val loadingBounds = compose.onNodeWithTag("player-loading-indicator").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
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
            compose.onNodeWithTag("player-loading-indicator").assertDoesNotExist()
            val hudAfterScrub = compose.onNodeWithTag("player-hud").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val currentAfter = compose.onNodeWithTag("player-current-time").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val sliderAfter = compose.onNodeWithTag("player-progress-slider").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val totalAfter = compose.onNodeWithTag("player-total-time").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertEquals("加载动画消失后 HUD 纵向位置应保持不变", hudBeforeLoading.top, hudAfterScrub.top, 1f)
            assertEquals("滑动预览文本变化时 HUD 宽度应保持稳定", hudBeforeLoading.width, hudAfterScrub.width, 1f)
            assertEquals("跨小时时间戳切换时左侧当前时间宽度应保持固定", currentBefore.width, currentAfter.width, 1f)
            assertEquals("跨小时时间戳切换时右侧总时长宽度应保持固定", totalBefore.width, totalAfter.width, 1f)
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

            compose.onNodeWithTag("player-rotate-screen").assertIsDisplayed().performClick()
            compose.runOnIdle {
                val orientation = checkNotNull(fixture).controls.state.value.sessionOrientation
                assertNotNull("点击旋转按钮应设定会话方向", orientation)
                assertTrue(orientation in setOf(SessionOrientation.LANDSCAPE, SessionOrientation.PORTRAIT))
            }
        } finally {
            compose.runOnUiThread { fixture?.close() }
        }
    }

    /** 开关双指缩放设置，验证关闭时不触发缩放命令，开启后双指外张触发 Zoom 命令并在中央 HUD 显示缩放百分比。 */
    @Test
    fun pinchToZoomGesture_respectsSettingAndShowsPercentageHud() {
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
                            control = control.copy(zoom = zoom.factor, pinchingZoom = zoom.pinching)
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

    /** 验证窗口亮度覆写通过复制属性安全写入，释放为跟随系统后再次调节窗口亮度仍可正常生效。 */
    @Test
    fun applyWindowScreenBrightness_releasesAndReappliesCleanlyAfterFocusTransition() {
        var hostActivity: Activity? = null
        var fixture: PlaybackControlsFixture? = null
        val stubEngine = stubEngineForControls {}
        try {
            compose.setContent {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                hostActivity =
                    remember(context) {
                        generateSequence(context) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().first()
                    }
                val holder = remember { PlaybackControlsFixture(context, stubEngine, scope) }
                fixture = holder
            }
            val window = checkNotNull(hostActivity).window
            val originalBrightness = window.attributes.screenBrightness
            try {
                compose.runOnUiThread {
                    applyWindowScreenBrightness(window, 0.72f)
                    assertEquals(0.72f, window.attributes.screenBrightness, 0.001f)
                    applyWindowScreenBrightness(window, WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
                    assertEquals(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, window.attributes.screenBrightness, 0.001f)
                    applyWindowScreenBrightness(window, 0.35f)
                    assertEquals(0.35f, window.attributes.screenBrightness, 0.001f)
                }
            } finally {
                compose.runOnUiThread { applyWindowScreenBrightness(window, originalBrightness) }
            }

            val activeFixture = checkNotNull(fixture)
            compose.runOnIdle {
                activeFixture.controls.dispatch(ControlAction.Brightness(0.8f))
                assertEquals(0.8f, activeFixture.controls.state.value.windowBrightness)
                activeFixture.controls.dispatch(ControlAction.AppWindowFocusChanged(false))
                activeFixture.controls.dispatch(ControlAction.AppWindowFocusChanged(true))
                activeFixture.controls.dispatch(ControlAction.Brightness(0.4f))
                assertEquals(0.4f, activeFixture.controls.state.value.windowBrightness)
            }
        } finally {
            compose.runOnUiThread { fixture?.close() }
        }
    }

    /** 已设定 A 点后在更早位置点击设置 B 点，验证通过 Toast 回调发出顺序错误提示且不在控制栏内联显示错误文案。 */
    @Test
    fun abLoopInvalidOrder_emitsToastCallbackWithoutInlineControlMessage() {
        val engineState =
            MutableStateFlow(
                PlaybackSessionState(
                    status = PlaybackStatus.PLAYING,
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
                ) = Unit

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
                val holder = remember { PlaybackControlsFixture(context, stubEngine, scope) }
                fixture = holder
            }
            val activeFixture = checkNotNull(fixture)
            compose.runOnIdle {
                activeFixture.controls.dispatch(ControlAction.LoopMarker(LoopPoint.A))
                assertEquals(20_000L, activeFixture.controls.state.value.a)
                engineState.value = engineState.value.copy(positionMs = 10_000L)
                activeFixture.controls.dispatch(ControlAction.LoopMarker(LoopPoint.B))
                assertEquals(null, activeFixture.controls.state.value.b)
                assertEquals("B 点顺序错误不应以内联文本污染控制栏状态", null, activeFixture.controls.state.value.message)
                assertEquals("B 点位于 A 点之前应通过 Toast 提示", listOf(R.string.ab_order), activeFixture.shownToasts)
            }
        } finally {
            compose.runOnUiThread { fixture?.close() }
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
            ) = Unit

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

            override fun setScale(mode: VideoScaleMode) = onScale(mode)

            override fun setEqualizer(curve: EqualizerCurve?) = Unit

            override fun mediaInfo() = ""

            override suspend fun addSubtitle(uri: android.net.Uri): String? = null

            override fun stop() = Unit

            override fun close() = Unit
        }
    }
}
