package com.unscientificjszhai.justplayer.ui.player.controls

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.EqualizerPreset
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import com.unscientificjszhai.justplayer.player.engine.ActiveDecoderInfo
import com.unscientificjszhai.justplayer.player.engine.EngineTrack
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import com.unscientificjszhai.justplayer.ui.player.PlayerScreen
import com.unscientificjszhai.justplayer.ui.player.PlayerUiState
import com.unscientificjszhai.justplayer.ui.player.playbackTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态 [PlayerScreen] 与 [PlayerOptionsSheet] 上验证睡眠定时显示、A–B 面板布局、打点校准与均衡器预设分发。 */
@RunWith(AndroidJUnit4::class)
class SessionOptionsTest {
    @get:Rule
    val compose = createComposeRule()

    /** 启用睡眠定时并推进注入的单调时钟，确认定时按钮状态描述按剩余毫秒数准确递减。 */
    @Test
    fun sleepTimerButton_activeTimerWithInjectedClock_updatesCountdownStateDescription() {
        var elapsedMs = 0L
        val control = ControlState(sleepUntil = 900_000L, sleepMinutes = 15)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                CompositionLocalProvider(LocalSleepTimerClock provides { elapsedMs }) {
                    PlayerScreen(PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PAUSED)), control, false, {}, {}) {}
                }
            }
            compose.mainClock.advanceTimeByFrame()
            val timer = compose.onNodeWithTag("player-sleep-timer")
            assertEquals(playbackTime(900_000L), timer.fetchSemanticsNode().config[SemanticsProperties.StateDescription])

            elapsedMs = 1_000L
            compose.mainClock.advanceTimeBy(350L)

            assertEquals(playbackTime(899_000L), timer.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 睡眠定时处于关闭态时点击快捷按钮，确认分发首个预设档位的 `ControlAction.Sleep` 动作。 */
    @Test
    fun sleepTimerButton_whenOff_clickDispatchesFirstSleepDuration() {
        val actions = mutableListOf<ControlAction>()
        compose.setContent {
            PlayerScreen(
                PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PAUSED)),
                ControlState(sleepUntil = null, sleepMinutes = 0),
                false,
                {},
                { if (it is PlayerIntent.Control) actions += it.action },
            ) {}
        }

        val timer = compose.onNodeWithTag("player-sleep-timer")
        assertEquals("定时关闭", timer.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        timer.performClick()

        compose.runOnIdle {
            val sleep = actions.single() as ControlAction.Sleep
            assertTrue("开启睡眠定时应选择正整数分钟数", sleep.minutes > 0)
        }
    }

    /** 展开 A–B 循环面板时不改变底部渐变阴影高度，面板位于进度行上方，点击 A/B 端点可分别分发循环标记动作。 */
    @Test
    fun abLoopPanel_expandedWithBPoint_positionsAboveProgressRowAndDispatchesLoopMarkers() {
        val actions = mutableListOf<ControlAction.LoopMarker>()
        compose.setContent {
            PlayerScreen(
                PlayerUiState(playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, seekable = true, durationMs = 60_000L)),
                ControlState(b = 6_000L),
                false,
                {},
                { intent -> ((intent as? PlayerIntent.Control)?.action as? ControlAction.LoopMarker)?.let(actions::add) },
            ) {}
        }

        val scrimBefore = compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        compose.onNodeWithContentDescription("A–B 循环").performClick()
        val scrimAfter = compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val panel = compose.onNodeWithTag("player-ab-loop-panel").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val progress = compose.onNodeWithTag("player-progress-row").fetchSemanticsNode().boundsInWindow
        compose.onNodeWithText("设置 A 点").performClick()
        compose.onNodeWithContentDescription("B · 00:06.000（清除）").assertExists()
        compose.onNodeWithText("00:06.000").performClick()

        assertEquals("展开 A–B 循环面板不应改变底部渐变阴影高度", scrimBefore.height, scrimAfter.height, 1f)
        assertTrue("A–B 循环面板应位于进度行上方", panel.bottom <= progress.top)
        compose.runOnIdle { assertEquals(listOf(LoopPoint.A, LoopPoint.B), actions.map { it.point }) }
    }

    /** 在 2× 倍速和 +100 ms 既有音频延迟下依次点击“听到声音”和 60 ms 后的“看到对应画面”，确认音轨延后至 +220 ms。 */
    @Test
    fun audioCalibrationOverlay_soundBeforePicture_dispatchesScaledAudioDelay() {
        val actions = mutableListOf<ControlAction>()
        var elapsedMs = 1_000L
        compose.setContent {
            CompositionLocalProvider(LocalSleepTimerClock provides { elapsedMs }) {
                PlayerScreen(
                    PlayerUiState(
                        playback = PlaybackSessionState(PlaybackStatus.PLAYING, audioTracks = listOf(EngineTrack("1", "音轨", true))),
                    ),
                    ControlState(speed = 2f, audioDelayUs = 100_000L),
                    false,
                    {},
                    { if (it is PlayerIntent.Control) actions += it.action },
                ) {}
            }
        }

        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNodeWithText("定位与同步").performScrollTo().performClick()
        compose.onNodeWithContentDescription("音轨打点校准").performScrollTo().performClick()
        compose.onNodeWithText("听到声音").performClick()
        compose.runOnIdle { elapsedMs += 60L }
        compose.onNodeWithText("看到对应画面").performClick()
        compose.onNodeWithText("结束校准").performClick()

        compose.runOnIdle { assertEquals(listOf(ControlAction.AudioDelay(220_000L)), actions) }
    }

    /** 在 2× 倍速和 -200 ms 既有字幕延迟下依次点击“听到台词”和 60 ms 后的“看到对应字幕”，确认字幕提前至 -320 ms。 */
    @Test
    fun subtitleCalibrationOverlay_speechBeforeCaption_dispatchesScaledSubtitleDelay() {
        val actions = mutableListOf<ControlAction>()
        var elapsedMs = 1_000L
        compose.setContent {
            CompositionLocalProvider(LocalSleepTimerClock provides { elapsedMs }) {
                PlayerScreen(
                    PlayerUiState(
                        playback = PlaybackSessionState(PlaybackStatus.PLAYING, audioTracks = listOf(EngineTrack("1", "音轨", true))),
                    ),
                    ControlState(speed = 2f, subtitleDelayUs = -200_000L),
                    false,
                    {},
                    { if (it is PlayerIntent.Control) actions += it.action },
                ) {}
            }
        }

        compose.onNodeWithContentDescription("更多操作").performClick()
        compose.onNodeWithText("定位与同步").performScrollTo().performClick()
        compose.onNodeWithContentDescription("字幕打点校准").performScrollTo().performClick()
        compose.onNodeWithText("听到台词").performClick()
        compose.runOnIdle { elapsedMs += 60L }
        compose.onNodeWithText("看到对应字幕").performClick()
        compose.onNodeWithText("结束校准").performClick()

        compose.runOnIdle { assertEquals(listOf(ControlAction.SubtitleDelay(-320_000L)), actions) }
    }

    /** 在更多操作面板进入“定位与同步”并切换“倍速播放时保持音调”开关，确认分发 `TimeStretch(false)` 动作。 */
    @Test
    fun playerOptionsSheet_timingPanel_toggleTimeStretchDispatchesAction() {
        val state =
            PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, audioTracks = listOf(EngineTrack("1", "音轨", true))))
        val actions = mutableListOf<ControlAction>()
        compose.setContent {
            PlayerOptionsSheet(
                state = state,
                control = ControlState(timeStretching = true),
                dispatch = { if (it is PlayerIntent.Control) actions += it.action },
                close = {},
                calibrate = {},
            )
        }

        compose.onNodeWithText("定位与同步").performScrollTo().performClick()
        compose.onNodeWithText("倍速播放时保持音调").performScrollTo().performClick()

        compose.runOnIdle { assertEquals(listOf(ControlAction.TimeStretch(false)), actions) }
    }

    /** 均衡器存在同名内置与自定义预设时，分别选择两项应分发携带各自独立曲线的 `Equalize` 动作。 */
    @Test
    fun playerOptionsSheet_duplicatePresetNames_dispatchesDistinctBuiltInAndCustomEqualizerActions() {
        val native = EqualizerPreset("Rock", EqualizerCurve(-1f), builtIn = true)
        val custom = EqualizerPreset("Rock", EqualizerCurve(2f))
        val state =
            PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, audioTracks = listOf(EngineTrack("1", "音轨", true))))
        val actions = mutableListOf<ControlAction>()
        compose.setContent {
            PlayerOptionsSheet(
                state = state,
                control = ControlState(equalizer = EqualizerCurve(), presets = listOf(native, custom)),
                dispatch = { if (it is PlayerIntent.Control) actions += it.action },
                close = {},
                calibrate = {},
            )
        }

        compose.onNodeWithText("均衡器").performScrollTo().performClick()
        compose.onNodeWithText("均衡器预设").performScrollTo().performClick()
        compose.onNodeWithText("Rock（内置）").performClick()
        compose.onNodeWithText("均衡器预设").performScrollTo().performClick()
        compose.onNodeWithText("Rock（自定义）").performClick()

        compose.runOnIdle {
            assertEquals(listOf(ControlAction.Equalize(native.curve, native), ControlAction.Equalize(custom.curve, custom)), actions)
        }
    }

    /** 在更多操作一级面板展示实时解码器副标题，点击“解码模式（当前视频）”切换到软件解码后应分发单会话动作。 */
    @Test
    fun playerOptionsSheet_sessionDecodeMode_displaysRealtimeSummaryAndDispatchesSessionAction() {
        val state =
            PlayerUiState(
                playback =
                    PlaybackSessionState(
                        status = PlaybackStatus.PLAYING,
                        audioTracks = listOf(EngineTrack("1", "音轨", true)),
                        decoderInfo =
                            ActiveDecoderInfo(
                                effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                                videoDecoderName = "c2.qti.hevc.decoder",
                                videoIsHardware = true,
                                audioDecoderName = "FFmpeg (eac3)",
                                audioIsFfmpeg = true,
                            ),
                    ),
            )
        val actions = mutableListOf<ControlAction>()
        compose.setContent {
            PlayerOptionsSheet(
                state = state,
                control = ControlState(),
                dispatch = { if (it is PlayerIntent.Control) actions += it.action },
                close = {},
                calibrate = {},
            )
        }

        compose.onNodeWithText("解码模式（当前视频）").performScrollTo().assertIsDisplayed()
        compose
            .onNodeWithText("硬件优先 · 视频：硬件 (c2.qti.hevc.decoder) · 音频：FFmpeg (eac3)")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("解码模式（当前视频）").performClick()
        compose.onNodeWithText("硬件优先").assertIsSelected()
        compose.onNodeWithText("软件解码").assertIsNotSelected().performClick()

        compose.runOnIdle {
            assertEquals(listOf(ControlAction.SessionDecodeMode(VideoDecodeMode.SOFTWARE_ONLY)), actions)
        }
    }

    /** 停留在媒体信息子面板且 `decoderInfo` 更新时，应自动再次分发 `ControlAction.MediaInfo` 刷新解码管线详情。 */
    @Test
    fun playerOptionsSheet_mediaInfoPanel_decoderInfoUpdateRefreshesMediaInfo() {
        var uiState by mutableStateOf(
            PlayerUiState(
                playback =
                    PlaybackSessionState(
                        status = PlaybackStatus.PLAYING,
                        decoderInfo =
                            ActiveDecoderInfo(
                                effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                                autoFallbackTriggered = true,
                                videoDecoderName = "FFmpeg (libdav1d)",
                                videoIsHardware = false,
                                audioDecoderName = "c2.android.opus.decoder",
                                audioIsFfmpeg = false,
                            ),
                    ),
            ),
        )
        val actions = mutableListOf<ControlAction>()
        compose.setContent {
            PlayerOptionsSheet(
                state = uiState,
                control = ControlState(info = "当前解码管线：\n视频解码：FFmpeg (libdav1d)"),
                dispatch = { if (it is PlayerIntent.Control) actions += it.action },
                close = {},
                calibrate = {},
            )
        }

        compose
            .onNodeWithText("硬件优先 · 视频：FFmpeg (libdav1d) · 音频：系统 (c2.android.opus.decoder)")
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("媒体信息").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(1, actions.count { it == ControlAction.MediaInfo })
        }

        compose.runOnIdle {
            uiState =
                uiState.copy(
                    playback =
                        uiState.playback.copy(
                            decoderInfo =
                                ActiveDecoderInfo(
                                    effectiveMode = VideoDecodeMode.SOFTWARE_ONLY,
                                    isSessionOverridden = true,
                                    videoDecoderName = "FFmpeg (h264)",
                                    videoIsHardware = false,
                                    audioDecoderName = "FFmpeg (aac)",
                                    audioIsFfmpeg = true,
                                ),
                        ),
                )
        }
        compose.waitForIdle()

        compose.runOnIdle {
            assertEquals(2, actions.count { it == ControlAction.MediaInfo })
        }
    }

    /** 顺序流且播放位置大于零时，“解码模式（当前视频）”入口应展示受限说明并禁用点击，避免切换中断播放。 */
    @Test
    fun playerOptionsSheet_sequentialStreamAfterStart_disablesSessionDecodeModeSwitch() {
        val state =
            PlayerUiState(
                playback =
                    PlaybackSessionState(
                        status = PlaybackStatus.PLAYING,
                        positionMs = 5_000L,
                        canResume = false,
                        decoderInfo =
                            ActiveDecoderInfo(
                                effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                                videoDecoderName = "FFmpeg (h264)",
                                videoIsHardware = false,
                            ),
                    ),
            )
        val actions = mutableListOf<ControlAction>()
        compose.setContent {
            PlayerOptionsSheet(
                state = state,
                control = ControlState(),
                dispatch = { if (it is PlayerIntent.Control) actions += it.action },
                close = {},
                calibrate = {},
            )
        }

        compose
            .onNodeWithText("解码模式（当前视频）")
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsNotEnabled()
        compose
            .onNodeWithText("硬件优先 · 视频：FFmpeg (h264) · 顺序流播放中暂不支持切换")
            .performScrollTo()
            .assertIsDisplayed()

        compose.runOnIdle { assertTrue(actions.isEmpty()) }
    }
}
