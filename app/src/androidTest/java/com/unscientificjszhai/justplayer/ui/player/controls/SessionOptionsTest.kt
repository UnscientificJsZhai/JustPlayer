package com.unscientificjszhai.justplayer.ui.player.controls

import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.EqualizerPreset
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.RecentPlaybackBrightness
import com.unscientificjszhai.justplayer.player.engine.EngineTrack
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.player.PlayerIntent
import com.unscientificjszhai.justplayer.ui.player.PlayerScreen
import com.unscientificjszhai.justplayer.ui.player.PlayerUiState
import com.unscientificjszhai.justplayer.ui.player.playbackTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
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

    private val appContext: Context
        get() = ApplicationProvider.getApplicationContext()

    /** 新建播放会话恢复有效窗口亮度，调节及离开后记录新值。新的过期会话跟随未变化的系统亮度。 */
    @Test fun recentBrightnessRestoresAcrossSessionsWithoutWritingSystemBrightness() =
        runBlocking {
            val resolver = appContext.contentResolver
            val systemBefore = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            val expectedSystemBrightness = readSystemScreenBrightness(resolver)
            val now = System.currentTimeMillis()
            val engine = StubPlayerEngine()
            withContext(Dispatchers.Main) {
                PlaybackControlsFixture(appContext, engine, this).use { fixture ->
                    val playback = PlaybackSettings(recentBrightness = RecentPlaybackBrightness(.35f, now))
                    fixture.open(video("recent"), AppSettings(playback = playback))
                    assertEquals(.35f, fixture.controls.state.value.windowBrightness)
                    fixture.controls.dispatch(ControlAction.Brightness(.64f))
                    fixture.controls.onWindowInactive()
                    assertEquals(.64f, checkNotNull(fixture.recordedBrightness.single()).level)
                    assertEquals(systemBefore, Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128))
                }
                PlaybackControlsFixture(appContext, engine, this).use { fixture ->
                    val playback = PlaybackSettings(recentBrightness = RecentPlaybackBrightness(.64f, now - 31 * 60_000L))
                    fixture.open(video("expired"), AppSettings(playback = playback))
                    assertEquals(null, fixture.controls.state.value.windowBrightness)
                    assertEquals(expectedSystemBrightness, checkNotNull(fixture.controls.state.value.brightness), 0.001f)
                }
            }
        }

    /** 长按期间到达片尾，恢复临时变速前的倍率，媒体记忆仅保存显式选择。 */
    @Test fun temporarySpeedRestoresPreviousRateEvenAtPlaybackEnd() =
        runBlocking {
            val playback = MutableStateFlow(PlaybackSessionState(PlaybackStatus.PLAYING))
            val appliedSpeeds = mutableListOf<Float>()
            val engine =
                object : StubPlayerEngine(playback) {
                    override suspend fun setSpeed(speed: Float): Boolean = appliedSpeeds.add(speed)
                }
            withContext(Dispatchers.Main) {
                PlaybackControlsFixture(appContext, engine, this).use { fixture ->
                    val controls = fixture.controls
                    fixture.open(video("sample"), AppSettings(playback = PlaybackSettings(rememberPlaybackSpeedPerMedia = true)))
                    controls.onPlayback(playback.value)
                    controls.dispatch(ControlAction.Speed(1.37f))
                    withTimeout(5_000.milliseconds) { controls.state.first { it.speed == 1.37f } }
                    controls.dispatch(ControlAction.HoldDoubleSpeed(true))
                    withTimeout(5_000.milliseconds) { controls.state.first { it.speed == 2f && it.holdingDoubleSpeed } }
                    playback.value = PlaybackSessionState(PlaybackStatus.COMPLETED)
                    controls.onPlayback(playback.value)
                    withTimeout(5_000.milliseconds) { controls.state.first { it.speed == 1.37f && !it.holdingDoubleSpeed } }
                    val expected = listOf(1.37f, 2f, 1.37f)
                    assertEquals(expected, appliedSpeeds)
                    controls.dispatch(ControlAction.HoldDoubleSpeed(false))
                    yield()
                    assertEquals("松手不应重复恢复原速", expected, appliedSpeeds)
                    assertEquals(listOf(1.37f), fixture.recordedSpeeds)
                }
            }
        }

    /** 接入真实控制层循环点击睡眠定时按钮，验证关闭→首次开启并按单调时钟递减→切换更长档位→循环回到关闭并收起为仅图标。 */
    @Test fun timerQuickControlCyclesAndRestartsEachDuration() {
        val engine = StubPlayerEngine()
        var fixture: PlaybackControlsFixture? = null
        var elapsedMs = 0L
        val clock = { elapsedMs }
        try {
            compose.setContent {
                val scope = rememberCoroutineScope()
                val holder = remember { PlaybackControlsFixture(appContext, engine, scope, clock).also { fixture = it } }
                val control by holder.controls.state.collectAsState()
                CompositionLocalProvider(LocalSleepTimerClock provides clock) {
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
            }
            val timer = compose.onNodeWithTag("player-sleep-timer")
            val iconWidth = timer.fetchSemanticsNode().boundsInWindow.width
            assertEquals("定时关闭", timer.fetchSemanticsNode().config[SemanticsProperties.StateDescription])

            // 首次点击开启定时，无障碍描述与控制层选中的分钟数对齐并随单调时钟递减。
            timer.performClick()
            val firstNode = timer.fetchSemanticsNode()
            val firstStatus = firstNode.config[SemanticsProperties.StateDescription]
            val controls = checkNotNull(fixture).controls
            val firstMinutes = controls.state.value.sleepMinutes
            assertTrue(firstMinutes > 0)
            assertEquals(playbackTime(firstMinutes * 60_000L), firstStatus)
            assertTrue(firstNode.boundsInWindow.width > iconWidth)
            compose.runOnIdle { elapsedMs += 1_000L }
            compose.mainClock.advanceTimeBy(350L)
            val countdown = timer.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            assertEquals(playbackTime(firstMinutes * 60_000L - 1_000L), countdown)

            // 再次点击切换至更长档位并重置倒计时显示。
            timer.performClick()
            val secondNode = timer.fetchSemanticsNode()
            val secondStatus = secondNode.config[SemanticsProperties.StateDescription]
            val secondMinutes = controls.state.value.sleepMinutes
            assertTrue(secondMinutes > firstMinutes)
            assertEquals(playbackTime(secondMinutes * 60_000L), secondStatus)
            assertTrue(secondNode.boundsInWindow.width > iconWidth)

            // 继续循环点击直至回到关闭状态并收起为仅图标按钮。
            var steps = 0
            while (controls.state.value.sleepMinutes != 0 && steps < 20) {
                timer.performClick()
                steps++
            }
            val closedNode = timer.fetchSemanticsNode()
            assertEquals(0, controls.state.value.sleepMinutes)
            assertEquals("定时关闭", closedNode.config[SemanticsProperties.StateDescription])
            assertEquals(iconWidth, closedNode.boundsInWindow.width, 1f)
        } finally {
            compose.runOnUiThread { fixture?.close() }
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

    /** 从两个延迟面板按实际先后顺序打点，结合受控单调时钟验证音轨延后、字幕提前并准确叠加原有偏移及倍速。 */
    @Test fun calibrationUsesTheObservedOrderPlaybackSpeedAndExistingDelay() {
        val changes = mutableListOf<ControlAction>()
        var elapsedMs = 1_000L
        val clock = { elapsedMs }
        compose.setContent {
            CompositionLocalProvider(LocalSleepTimerClock provides clock) {
                PlayerScreen(
                    PlayerUiState(
                        playback = PlaybackSessionState(PlaybackStatus.PLAYING, audioTracks = listOf(EngineTrack("1", "音轨", true))),
                    ),
                    ControlState(speed = 2f, audioDelayUs = 100_000L, subtitleDelayUs = -200_000L),
                    false,
                    {},
                    { if (it is PlayerIntent.Control) changes += it.action },
                ) {}
            }
        }

        fun calibrate(
            track: String,
            first: String,
            second: String,
            deltaMs: Long,
        ) {
            compose.onNodeWithContentDescription("更多操作").performClick()
            compose.onNodeWithText("定位与同步").performScrollTo().performClick()
            compose.onNodeWithContentDescription(track).performScrollTo().performClick()
            compose.onNodeWithText(first).performClick()
            compose.runOnIdle { elapsedMs += deltaMs }
            compose.onNodeWithText(second).performClick()
            compose.onNodeWithText("结束校准").performClick()
        }

        calibrate("音轨打点校准", "听到声音", "看到对应画面", deltaMs = 60L)
        calibrate("字幕打点校准", "听到台词", "看到对应字幕", deltaMs = 60L)
        compose.runOnIdle {
            assertEquals(
                listOf(
                    ControlAction.AudioDelay(220_000L),
                    ControlAction.SubtitleDelay(-320_000L),
                ),
                changes,
            )
        }
    }

    /** 对已打开的控制层提交连续倍率并模拟引擎拒绝下一次变速，只有已接受的倍率会更新到界面及记忆。 */
    @Test fun speedFollowsConfirmedEngineRateAndOnlyRemembersSuccessfulChanges() =
        runBlocking {
            val engine =
                object : StubPlayerEngine() {
                    override suspend fun setSpeed(speed: Float) = speed < 2f
                }
            withContext(Dispatchers.Main) {
                PlaybackControlsFixture(appContext, engine, this).use { fixture ->
                    fixture.open(video("first"), AppSettings(playback = PlaybackSettings(rememberPlaybackSpeedPerMedia = true)))
                    fixture.controls.dispatch(ControlAction.Speed(1.37f))
                    withTimeout(5_000.milliseconds) { fixture.controls.state.first { it.speed == 1.37f } }
                    fixture.controls.dispatch(ControlAction.Speed(2.5f))
                    withTimeout(5_000.milliseconds) { fixture.controls.state.first { it.message == R.string.rate_unavailable } }
                    assertEquals(1.37f, fixture.controls.state.value.speed)
                    assertEquals(listOf(1.37f), fixture.recordedSpeeds)
                }
            }
        }

    /** 在真实的双项目队列设置单片循环及片尾停止，确认片尾停止生效；取消或重新设置分钟倒计时后恢复普通换片规则。 */
    @Test fun endOfVideoTimerPrecedesRepeatAndQueueAndCanBeCancelled() =
        runBlocking {
            withContext(Dispatchers.Main) {
                PlaybackControlsFixture(appContext, StubPlayerEngine(), this).use { fixture ->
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
            }
        }

    /** 未绑定播放列表时按同目录媒体切换上下项且片尾不自动续播，绑定队列后优先使用队列。 */
    @Test fun siblingNavigation_movesBetweenAdjacentMediaWhilePlaylistTakesPrecedence() =
        runBlocking {
            withContext(Dispatchers.Main) {
                PlaybackControlsFixture(appContext, StubPlayerEngine(), this).use { fixture ->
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
        // 直接按条目容器的实际像素宽度核对 480 dp 双列阈值，排除对话框外边距与挖孔内边距的干扰。
        val entriesWidthPx = compose.onNodeWithTag("player-options-entries").fetchSemanticsNode().size.width
        val twoColumnMinWidthPx = with(compose.density) { 480.dp.roundToPx() }
        val picture = compose.onNodeWithText("画面、亮度与音量").getUnclippedBoundsInRoot()
        val equalizer = compose.onNodeWithText("均衡器").getUnclippedBoundsInRoot()
        if (entriesWidthPx >= twoColumnMinWidthPx) {
            assertEquals(picture.top.value, equalizer.top.value, 1f)
            assertTrue(picture.right <= equalizer.left)
        } else {
            assertTrue(picture.bottom <= equalizer.top)
            assertEquals(picture.left.value, equalizer.left.value, 1f)
        }
        compose.onNodeWithText("定位与同步").performScrollTo().performClick()
        compose.onNodeWithText("倍速播放时保持音调").performScrollTo().performClick()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("均衡器").performScrollTo().performClick()
        for (label in listOf("Rock（内置）", "Rock（自定义）")) {
            compose.onNodeWithText("均衡器预设").performScrollTo().performClick()
            compose.onNodeWithText(label).performScrollTo().performClick()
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
