package com.unscientificjszhai.justplayer.ui.player.controls

import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.EqualizerPreset
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.RecentPlaybackBrightness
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

/** 检查当前媒体播放选项的操作效果、设备回报与数据兼容性。 */
class SessionOptionsTest {
    @get:Rule
    val compose = createComposeRule()

    /** 新建播放会话恢复有效窗口亮度，调节及离开后记录新值。新的过期会话跟随未变化的系统亮度。 */
    @Test fun recentBrightnessRestoresAcrossSessionsWithoutWritingSystemBrightness() = runBlocking {
        val env = PlaybackTestEnvironment()
        val resolver = env.context.contentResolver
        val systemBefore = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        val expectedSystemBrightness = readSystemScreenBrightness(resolver)
        val now = System.currentTimeMillis()
        val engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
        withContext(Dispatchers.Main) {
            engine.use {
                PlaybackControlsFixture(env.context, engine, this).use { fixture ->
                    val playback = PlaybackSettings(recentBrightness = RecentPlaybackBrightness(.35f, now))
                    fixture.open(video("recent"), AppSettings(playback = playback))
                    assertEquals(.35f, fixture.controls.state.value.windowBrightness)
                    fixture.controls.dispatch(ControlAction.Brightness(.64f))
                    fixture.controls.onWindowInactive()
                    assertEquals(.64f, checkNotNull(fixture.recordedBrightness.single()).level)
                    assertEquals(systemBefore, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128))
                }
                PlaybackControlsFixture(env.context, engine, this).use { fixture ->
                    val playback = PlaybackSettings(recentBrightness = RecentPlaybackBrightness(.64f, now - 31 * 60_000L))
                    fixture.open(video("expired"), AppSettings(playback = playback))
                    assertEquals(null, fixture.controls.state.value.windowBrightness)
                    assertEquals(expectedSystemBrightness, checkNotNull(fixture.controls.state.value.brightness), 0.001f)
                }
            }
        }
    }

    /** 长按期间到达片尾，恢复临时变速前的倍率，媒体记忆仅保存显式选择。 */
    @Test fun temporarySpeedRestoresPreviousRateEvenAtPlaybackEnd() = runBlocking {
        val env = PlaybackTestEnvironment()
        val actual = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
        val playback = MutableStateFlow(PlaybackSessionState(PlaybackStatus.PLAYING))
        val engine = object : PlayerEngine by actual {
            override val state = playback
            override suspend fun setSpeed(speed: Float): Boolean = true
        }
        withContext(Dispatchers.Main) {
            actual.use {
                PlaybackControlsFixture(env.context, engine, this).use { fixture ->
                    val preferences = AppSettings(playback = PlaybackSettings(rememberPlaybackSpeedPerMedia = true))
                    fixture.open(video("hold"), preferences)
                    val controls = fixture.controls
                    controls.dispatch(ControlAction.Speed(1.37f))
                    withTimeout(5_000.milliseconds) { controls.state.first { it.speed == 1.37f } }
                    controls.dispatch(ControlAction.HoldDoubleSpeed(true))
                    withTimeout(5_000.milliseconds) { controls.state.first { it.speed == 2f && it.holdingDoubleSpeed } }
                    playback.value = PlaybackSessionState(PlaybackStatus.COMPLETED)
                    controls.onPlayback(playback.value)
                    controls.dispatch(ControlAction.HoldDoubleSpeed(false))
                    withTimeout(5_000.milliseconds) { controls.state.first { it.speed == 1.37f && !it.holdingDoubleSpeed } }
                    assertEquals(listOf(1.37f), fixture.recordedSpeeds)
                }
            }
        }
    }

    /** 接入真实控制层循环点击睡眠定时按钮，验证关闭→首次开启并展开倒计时→切换更长档位→循环回到关闭并收起为仅图标。 */
    @Test fun timerQuickControlCyclesAndRestartsEachDuration() {
        val env = PlaybackTestEnvironment()
        val engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
        var fixture: PlaybackControlsFixture? = null
        try {
            compose.setContent {
                val scope = rememberCoroutineScope()
                val holder = remember { PlaybackControlsFixture(env.context, engine, scope).also { fixture = it } }
                val control by holder.controls.state.collectAsState()
                PlayerScreen(
                    PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PAUSED)),
                    control,
                    false,
                    {},
                    { intent ->
                        if (intent is PlayerIntent.Control) holder.controls.dispatch(intent.action)
                    },
                ) {}
            }
            val timer = compose.onNodeWithTag("player-sleep-timer")
            val iconWidth = timer.fetchSemanticsNode().boundsInWindow.width
            assertEquals("定时关闭", timer.fetchSemanticsNode().config[SemanticsProperties.StateDescription])

            // 首次点击开启定时并展开时钟倒计时。
            timer.performClick()
            val firstNode = timer.fetchSemanticsNode()
            val firstStatus = firstNode.config[SemanticsProperties.StateDescription]
            val firstMinutes = checkNotNull(fixture).controls.state.value.sleepMinutes
            assertTrue("首次点击应启用大于 0 分钟的定时", firstMinutes > 0)
            assertTrue("应只显示时钟格式的倒计时，实际为 $firstStatus", firstStatus.matches(Regex("(?:\\d+:)?\\d{2}:\\d{2}")))
            assertTrue(firstNode.boundsInWindow.width > iconWidth)

            // 再次点击切换至更长档位并保持倒计时展开。
            timer.performClick()
            val secondNode = timer.fetchSemanticsNode()
            val secondStatus = secondNode.config[SemanticsProperties.StateDescription]
            val secondMinutes = checkNotNull(fixture).controls.state.value.sleepMinutes
            assertTrue("再次点击应切换至更长定时档位", secondMinutes > firstMinutes)
            assertTrue("应只显示时钟格式的倒计时，实际为 $secondStatus", secondStatus.matches(Regex("(?:\\d+:)?\\d{2}:\\d{2}")))
            assertTrue(secondNode.boundsInWindow.width > iconWidth)

            // 继续循环点击直至回到关闭状态并收起为仅图标按钮。
            var steps = 0
            while (checkNotNull(fixture).controls.state.value.sleepMinutes != 0 && steps < 20) {
                timer.performClick()
                steps++
            }
            val closedNode = timer.fetchSemanticsNode()
            assertEquals(0, checkNotNull(fixture).controls.state.value.sleepMinutes)
            assertEquals("定时关闭", closedNode.config[SemanticsProperties.StateDescription])
            assertEquals(iconWidth, closedNode.boundsInWindow.width, 1f)
        } finally {
            compose.runOnUiThread {
                fixture?.close()
                engine.close()
            }
        }
    }

    /** 打开 A–B 循环面板后验证不撑高底部渐变阴影、面板位于进度行上方，且已设端点带清除无障碍描述并可触发设置/清除动作。 */
    @Test fun abLoopPanelKeepsBothPointActionsTogetherAboveLeftEdgeOfProgress() {
        val actions = mutableListOf<ControlAction.LoopMarker>()
        compose.setContent {
            PlayerScreen(
                PlayerUiState(playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, seekable = true, durationMs = 60_000)),
                ControlState(b = 6_000),
                false,
                {},
                { intent -> ((intent as? PlayerIntent.Control)?.action as? ControlAction.LoopMarker)?.let(actions::add) },
            ) {}
        }
        val scrimBefore = compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        compose.onNodeWithContentDescription("A–B 循环").performClick()
        val scrimAfter = compose.onNodeWithTag("player-bottom-scrim").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        assertEquals("展开 A–B 循环面板不应改变底部渐变阴影高度", scrimBefore.height, scrimAfter.height, 1f)
        val panel = compose.onNodeWithTag("player-ab-loop-panel").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val progress = compose.onNodeWithTag("player-progress-row").fetchSemanticsNode().boundsInWindow
        assertTrue("A–B 循环面板应位于进度行上方", panel.bottom <= progress.top)
        compose.onNodeWithText("设置 A 点").performClick()
        compose.onNodeWithContentDescription("B · 00:06.000（清除）").assertExists()
        compose.onNodeWithText("00:06.000").performClick()
        compose.runOnIdle { assertEquals(listOf(LoopPoint.A, LoopPoint.B), actions.map { it.point }) }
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
            compose.onNodeWithText("定位与同步").performScrollTo().performClick()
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

    /** 在重新布局的更多操作中切换保持音调，再从同名原生与用户预设分别选取并核对实际曲线。 */
    @Test fun timingAndSameNameEqualizerEntriesDispatchDistinctActions() {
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
            )
        }
        compose.onNodeWithText("定位与同步").performClick()
        compose.onNodeWithText("倍速播放时保持音调").performScrollTo().performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("均衡器").performScrollTo().performClick()
        for (label in listOf("Rock（内置）", "Rock（自定义）")) {
            compose.onNodeWithText("均衡器预设").performScrollTo().performClick()
            compose.onNodeWithText(label).performClick()
        }
        compose.runOnIdle {
            assertEquals(
                listOf(
                    ControlAction.TimeStretch(false),
                    ControlAction.Equalize(native.curve, native),
                    ControlAction.Equalize(custom.curve, custom),
                ),
                clicks,
            )
        }
    }

    private fun video(name: String) = MediaSource.LanVideo("test", name, name, ContentSignature(128, 1_000))
}
