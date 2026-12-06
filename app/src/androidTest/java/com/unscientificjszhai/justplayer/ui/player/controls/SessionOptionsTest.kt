package com.unscientificjszhai.justplayer.ui.player.controls

import android.os.SystemClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.EqualizerPreset
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.player.engine.EngineTrack
import com.unscientificjszhai.justplayer.player.engine.ExoFfmpegPlayerEngine
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlaybackTestEnvironment
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import com.unscientificjszhai.justplayer.ui.player.PlayerScreen
import com.unscientificjszhai.justplayer.ui.player.PlayerUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

/** 检查当前媒体播放选项的操作效果、设备回报与数据兼容性。 */
class SessionOptionsTest {
    @get:Rule
    val compose = createComposeRule()

    /** 单击滑块可在同一帧产生更新和完成回调，记忆亮度应使用触点对应的新亮度。 */
    @Test fun brightnessTapCommitsTheSameLevelAsItsPreview() {
        val changes = mutableListOf<ControlAction.Brightness>()
        compose.setContent {
            PlayerOptionsSheet(
                PlayerUiState(settings = AppSettings(playback = PlaybackSettings(rememberBrightness = true))),
                ControlState(brightness = .2f),
                { ((it as? PlayerIntent.Control)?.action as? ControlAction.Brightness)?.let(changes::add) },
                {},
                {},
                {},
            )
        }
        compose.onNodeWithContentDescription("画面、亮度与音量").performClick()
        compose
            .onNodeWithContentDescription("亮度 20%")
            .performScrollTo()
            .performTouchInput { click(Offset(width * .75f, centerY)) }
        compose.runOnIdle {
            val preview = changes.last { !it.persist }
            assertTrue(preview.value > .6f)
            assertEquals(preview.copy(persist = true), changes.single { it.persist })
        }
    }

    /** 从两个延迟面板按实际先后顺序打点，验证音轨应延后、字幕应提前，并叠加原有偏移及倍速。 */
    @Test fun calibrationUsesTheObservedOrderPlaybackSpeedAndExistingDelay() {
        val changes = mutableListOf<ControlAction>()
        compose.setContent {
            PlayerScreen(
                PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, audioTracks = listOf(EngineTrack("1", "音轨", true)))),
                ControlState(speed = 2f, audioDelayUs = 100_000L, subtitleDelayUs = -200_000L),
                false,
                {},
                { if (it is PlayerIntent.Control) changes += it.action },
            ) {}
        }

        fun measure(
            track: String,
            first: String,
            second: String,
        ): LongRange {
            compose.onNodeWithContentDescription("更多操作").performClick()
            compose.onNodeWithContentDescription("速度、定位与延迟").performScrollTo().performClick()
            compose.onNodeWithContentDescription(track).performScrollTo().performClick()
            val start = SystemClock.elapsedRealtime()
            compose.onNodeWithText(first).performClick()
            val afterFirst = SystemClock.elapsedRealtime()
            SystemClock.sleep(60)
            val beforeSecond = SystemClock.elapsedRealtime()
            compose.onNodeWithText(second).performClick()
            val end = SystemClock.elapsedRealtime()
            compose.onNodeWithText("结束校准").performClick()
            return (beforeSecond - afterFirst) * 2_000..(end - start) * 2_000
        }
        val audio = measure("音轨打点校准", "听到声音", "看到对应画面")
        val subtitle = measure("字幕打点校准", "听到台词", "看到对应字幕")
        compose.runOnIdle {
            assertTrue(changes.filterIsInstance<ControlAction.AudioDelay>().single().us - 100_000L in audio)
            assertTrue(-200_000L - changes.filterIsInstance<ControlAction.SubtitleDelay>().single().us in subtitle)
        }
    }

    /** 对已打开的控制层提交连续倍率并模拟引擎拒绝下一次变速，只有已接受的倍率会更新到界面及记忆。 */
    @Test fun speedFollowsConfirmedEngineRateAndOnlyRemembersSuccessfulChanges() =
        runBlocking {
            val env = PlaybackTestEnvironment()
            val actual = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
            val engine =
                object : PlayerEngine by actual {
                    override suspend fun setSpeed(speed: Float) = speed < 2f
                }
            withContext(Dispatchers.Main) {
                PlaybackControlsFixture(env.context, engine, this).use { fixture ->
                    fixture.open(video("first"), AppSettings(playback = PlaybackSettings(rememberPlaybackSpeedPerMedia = true)))
                    fixture.controls.dispatch(ControlAction.Speed(1.37f))
                    withTimeout(5_000.milliseconds) { fixture.controls.state.first { it.speed == 1.37f } }
                    fixture.controls.dispatch(ControlAction.Speed(2.5f))
                    withTimeout(5_000.milliseconds) { fixture.controls.state.first { it.message == R.string.rate_unavailable } }
                    assertEquals(1.37f, fixture.controls.state.value.speed)
                    assertEquals(listOf(1.37f), fixture.recordedSpeeds)
                }
                actual.close()
            }
        }

    /** 在真实的双项目队列设置单片循环及片尾停止，确认片尾停止生效；取消或重新设置分钟倒计时后恢复普通换片规则。 */
    @Test fun endOfVideoTimerPrecedesRepeatAndQueueAndCanBeCancelled() =
        runBlocking {
            val env = PlaybackTestEnvironment()
            val actual = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
            withContext(Dispatchers.Main) {
                PlaybackControlsFixture(env.context, actual, this).use { fixture ->
                    val first = video("first")
                    val next = video("next")
                    fixture.open(first)
                    val controls = fixture.controls
                    val id = fixture.library.createAndAdd("列表", first)
                    fixture.library.add(id, next)
                    controls.dispatch(ControlAction.Queue(id))
                    withTimeout(5_000.milliseconds) { controls.state.first { it.itemId != null && it.queue.size == 2 } }
                    controls.dispatch(ControlAction.ToggleLoop)
                    controls.dispatch(ControlAction.Sleep(5))
                    controls.dispatch(ControlAction.SleepAfterCurrent)
                    assertEquals(null, controls.state.value.sleepUntil)
                    assertFalse(controls.nextAtEnd())
                    assertFalse(controls.state.value.stopAfterCurrent)
                    assertTrue(fixture.switchedMedia.isEmpty())
                    controls.dispatch(ControlAction.SleepAfterCurrent)
                    controls.dispatch(ControlAction.Sleep(0))
                    assertTrue(controls.nextAtEnd())
                    assertEquals(1, fixture.loopReopens)
                    assertTrue(fixture.switchedMedia.isEmpty())
                    controls.dispatch(ControlAction.ToggleLoop)
                    controls.dispatch(ControlAction.SleepAfterCurrent)
                    controls.dispatch(ControlAction.Sleep(5))
                    assertTrue(controls.nextAtEnd())
                    assertEquals(listOf(next), fixture.switchedMedia)
                }
                actual.close()
            }
        }

    /** 未绑定播放列表时按同目录媒体切换上下项且片尾不自动续播，绑定队列后优先使用队列。 */
    @Test fun siblingNavigation_movesBetweenAdjacentMediaWhilePlaylistTakesPrecedence() =
        runBlocking {
            val env = PlaybackTestEnvironment()
            val actual = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
            withContext(Dispatchers.Main) {
                PlaybackControlsFixture(env.context, actual, this).use { fixture ->
                    val first = video("first")
                    val second = video("second")
                    val third = video("third")
                    val queueOther = video("queue-other")
                    val siblings = listOf(first, second, third)
                    fixture.open(first, siblings = siblings)

                    val controls = fixture.controls
                    assertEquals(null, controls.state.value.adjacentMedia(-1))
                    assertEquals(second, controls.state.value.adjacentMedia(1))
                    assertFalse(controls.nextAtEnd())
                    assertTrue(fixture.switchedMedia.isEmpty())

                    controls.dispatch(ControlAction.Move(-1))
                    assertTrue(fixture.switchedMedia.isEmpty())
                    controls.dispatch(ControlAction.Move(1))
                    assertEquals(listOf(second), fixture.switchedMedia)
                    fixture.open(second, siblings = siblings)
                    assertEquals(first, controls.state.value.adjacentMedia(-1))
                    assertEquals(third, controls.state.value.adjacentMedia(1))

                    val id = fixture.library.createAndAdd("队列", first)
                    fixture.library.add(id, queueOther)
                    fixture.switchedMedia.clear()
                    fixture.open(first, siblings = siblings)
                    controls.dispatch(ControlAction.Queue(id))
                    withTimeout(5_000.milliseconds) { controls.state.first { it.queue.size == 2 && it.itemId != null } }
                    assertEquals(queueOther, controls.state.value.adjacentMedia(1))
                    assertTrue(controls.nextAtEnd())
                    assertEquals(listOf(queueOther), fixture.switchedMedia)
                }
                actual.close()
            }
        }

    /** 从面板无障碍滑块选择非预设倍率，并从同名原生与用户预设中分别选取，检查传给控制层的实际曲线及音调开关。 */
    @Test fun timingSliderAndSameNameEqualizerEntriesDispatchDistinctActions() {
        val custom = EqualizerPreset("Rock", EqualizerCurve(2f))
        val native = EqualizerPreset("Rock", EqualizerCurve(-1f), builtIn = true)
        val state =
            PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PLAYING, audioTracks = listOf(EngineTrack("1", "音轨", true))))
        val clicks = mutableListOf<ControlAction>()
        compose.setContent {
            PlayerOptionsSheet(
                state,
                ControlState(equalizer = EqualizerCurve(), presets = listOf(native, custom)),
                { if (it is PlayerIntent.Control) clicks.add(it.action) },
                {},
                {},
                {},
            )
        }
        compose.onNodeWithContentDescription("速度、定位与延迟").performClick()
        compose
            .onNodeWithContentDescription(
                "播放速度 1.00×",
            ).performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(1.37f) }
        compose.onNodeWithText("倍速播放时保持音调").performScrollTo().performClick()
        compose.onNodeWithContentDescription("返回").performScrollTo().performClick()
        compose.onNodeWithContentDescription("均衡器").performScrollTo().performClick()
        for (label in listOf("Rock（内置）", "Rock（自定义）")) {
            compose.onNodeWithText("均衡器预设").performScrollTo().performClick()
            compose.onNodeWithText(label).performClick()
        }
        compose.runOnIdle {
            assertEquals(
                listOf(
                    ControlAction.Speed(1.37f),
                    ControlAction.TimeStretch(false),
                    ControlAction.Equalize(native.curve, native),
                    ControlAction.Equalize(custom.curve, custom),
                ),
                clicks,
            )
        }
    }

    /** 在真实 440 Hz 音轨上以 1.37 倍速依次保持、取消、恢复音调；每段持续到解码确认，供设备输出录音验证频率。 */
    @Test fun realEngineConfirmsFractionalSpeedAndResumesAfterPitchSwitch() =
        runBlocking {
            val env = PlaybackTestEnvironment()
            assumeTrue(env.args.containsKey("matrix"))
            val source = env.source("local/h264_1080p_multi_audio.mp4")
            val engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
            withContext(Dispatchers.Main) {
                engine.use { engine ->
                    engine.setAudioOnly(true)
                    engine.open(source, AppSettings())

                    suspend fun holdSegment(position: Long) =
                        withTimeout(15_000.milliseconds) {
                            engine.state.first { it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) >= position + 2_400 }
                        }.positionMs

                    val before = withTimeout(15_000.milliseconds) { engine.state.first { (it.confirmedPositionMs ?: 0L) > 500 } }
                    assertTrue(engine.setSpeed(1.37f))
                    val pitchHeld = holdSegment(before.positionMs)
                    assertTrue(engine.setTimeStretching(false))
                    val pitchRaised = holdSegment(pitchHeld)
                    assertTrue(engine.setTimeStretching(true))
                    holdSegment(pitchRaised)
                    assertTrue(engine.setSpeed(1f))
                }
            }
        }

    private fun video(name: String) = MediaSource.LanVideo("test", name, name, ContentSignature(128, 1_000))
}
