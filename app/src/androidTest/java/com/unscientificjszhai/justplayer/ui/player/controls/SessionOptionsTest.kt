package com.unscientificjszhai.justplayer.ui.player.controls

import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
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
import com.unscientificjszhai.justplayer.ui.player.LocalPlayerSafeDrawingInsets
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
import org.junit.Assume.assumeTrue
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
                    assertEquals(systemBefore.coerceIn(1, 255) / 255f, fixture.controls.state.value.brightness)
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

    /** 在快捷区逐档切换睡眠时间，检查启用时显示倒计时，关闭时收回为仅图标按钮。 */
    @Test fun timerQuickControlCyclesAndRestartsEachDuration() {
        var control by mutableStateOf(ControlState())
        val durations = mutableListOf<Int>()
        compose.setContent {
            PlayerScreen(PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PAUSED)), control, false, {}, { intent ->
                val sleep = (intent as? PlayerIntent.Control)?.action as? ControlAction.Sleep
                if (sleep != null) {
                    durations.add(sleep.minutes)
                    control = control.copy(
                        sleepMinutes = sleep.minutes,
                        sleepUntil = sleep.minutes.takeIf { it > 0 }?.let { SystemClock.elapsedRealtime() + it * 60_000L },
                    )
                }
            }) {}
        }
        val timer = compose.onNodeWithTag("player-sleep-timer")
        val iconWidth = timer.fetchSemanticsNode().boundsInWindow.width
        val stages = listOf(5, 15, 30, 60, 120, 240, 0)
        for (minutes in stages) {
            timer.performClick()
            val node = timer.fetchSemanticsNode()
            val status = node.config[SemanticsProperties.StateDescription]
            if (minutes == 0) {
                assertEquals("定时关闭", status)
                assertEquals(iconWidth, node.boundsInWindow.width, 1f)
            } else {
                assertTrue("应只显示时钟格式的倒计时，实际为 $status", status.matches(Regex("(?:\\d+:)?\\d{2}:\\d{2}")))
                assertTrue(node.boundsInWindow.width > iconWidth)
            }
        }
        compose.runOnIdle { assertEquals(stages, durations) }
    }

    /** 打开 AB 面板后检查不撑高底部渐变阴影，两个端点位于进度条左上角，且已设端点仅展示时间文本并可清除。 */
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
        assertEquals("展开 A–B 循环面板不应增加底部渐变阴影高度", scrimBefore.top, scrimAfter.top, 1f)
        assertEquals("展开 A–B 循环面板不应改变底部渐变阴影尺寸", scrimBefore.height, scrimAfter.height, 1f)
        val panel = compose.onNodeWithTag("player-ab-loop-panel").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val progress = compose.onNodeWithTag("player-progress-row").fetchSemanticsNode().boundsInWindow
        // 面板位于进度行（含左侧当前时间、进度条与右侧总时长）的左上角。
        val leftGutter = with(compose.density) { 16.dp.toPx() }
        assertTrue(panel.left - progress.left in -1f..leftGutter)
        assertTrue(panel.right < progress.right)
        assertTrue(panel.bottom <= progress.top)
        compose.onNodeWithText("设置 A 点").performClick()
        compose.onNodeWithText("B · 00:06.000（清除）").assertDoesNotExist()
        compose.onNodeWithText("00:06.000").performClick()
        compose.runOnIdle { assertEquals(listOf(LoopPoint.A, LoopPoint.B), actions.map { it.point }) }
    }

    /** 从默认倍速横拖，验证按钮仅在非默认倍率时加宽、显示居中提示并在松手保存，也支持无障碍调速。 */
    @Test fun speedButtonDragPreviewsAndCommitsAndAllowsAccessibleRateSelection() {
        val rates = mutableListOf<ControlAction.Speed>()
        compose.setContent {
            PlayerScreen(PlayerUiState(playback = PlaybackSessionState(PlaybackStatus.PAUSED)), ControlState(), false, {}, { intent ->
                ((intent as? PlayerIntent.Control)?.action as? ControlAction.Speed)?.let(rates::add)
            }) {}
        }
        val speed = compose.onNodeWithTag("player-speed")
        val iconWidth = speed.fetchSemanticsNode().boundsInWindow.width
        speed.performTouchInput {
            down(center)
            moveBy(Offset(-width * .6f, 0f))
        }
        compose.onNodeWithTag("player-hud").assertIsDisplayed()
        val labelWidth = with(compose.density) { 12.dp.toPx() }
        assertTrue(speed.fetchSemanticsNode().boundsInWindow.width >= iconWidth + labelWidth)
        speed.performTouchInput { up() }
        assertEquals(iconWidth, speed.fetchSemanticsNode().boundsInWindow.width, 1f)
        compose.runOnIdle {
            val preview = rates.last { !it.persist }
            assertTrue(preview.value < 1f)
            assertEquals(preview.copy(persist = true), rates.single { it.persist })
            rates.clear()
        }
        speed.performSemanticsAction(SemanticsActions.SetProgress) { it(1.37f) }
        compose.runOnIdle { assertEquals(listOf(ControlAction.Speed(1.37f)), rates) }
    }

    /** 单击亮度滑块，检查直接提交触点对应的窗口亮度。 */
    @Test fun brightnessTapSendsTheRequestedWindowLevel() {
        val changes = mutableListOf<ControlAction.Brightness>()
        compose.setContent {
            PlayerOptionsSheet(
                PlayerUiState(),
                ControlState(brightness = .2f),
                { ((it as? PlayerIntent.Control)?.action as? ControlAction.Brightness)?.let(changes::add) },
                {},
                {},
            )
        }
        compose.onNodeWithText("画面、亮度与音量").performClick()
        compose
            .onNodeWithContentDescription("亮度 20%")
            .performScrollTo()
            .performTouchInput { click(Offset(width * .75f, centerY)) }
        compose.runOnIdle {
            assertTrue(changes.isNotEmpty())
            assertTrue(changes.last().value in 0.65f..0.85f)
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

    /** 打开每个更多菜单子页，核对标题与返回按钮的对齐方式，滚动均衡器时标题栏保留在原位。 */
    @Test fun optionsSubpagesAlignHeadingsAndKeepTheHeaderVisibleWhileScrolling() {
        val state = PlayerUiState(playback = PlaybackSessionState(audioTracks = listOf(EngineTrack("1", "音轨", true))))
        compose.setContent {
            PlayerOptionsSheet(state, ControlState(equalizer = EqualizerCurve()), {}, {}, {})
        }
        val pages = listOf("画面、亮度与音量", "定位与同步", "均衡器", "播放列表", "媒体信息")
        val back = compose.onNodeWithContentDescription("返回")
        var titleStart = 0f
        pages.forEachIndexed { index, page ->
            compose.onNodeWithText(page).performScrollTo().performClick()
            val title = compose.onNode(hasText(page) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            val titleBounds = title.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            val backBounds = back.assertIsDisplayed().fetchSemanticsNode().boundsInWindow
            assertEquals(backBounds.center.y, titleBounds.center.y, 1f)
            if (index == 0) titleStart = titleBounds.left - backBounds.right
            assertEquals(titleStart, titleBounds.left - backBounds.right)
            if (page == "均衡器") {
                compose.onNodeWithText("预设名称").performScrollTo().assertIsDisplayed()
                assertEquals(titleBounds, title.assertIsDisplayed().fetchSemanticsNode().boundsInWindow)
            }
            back.performClick()
        }
    }

    /** 注入系统状态栏高度后展开更多菜单并切入长内容的均衡器子页，验证展开帧间内容高度恒定且弹窗顶边严格停留在状态栏下方。 */
    @Test fun optionsSheetStaysBelowStatusBarAndKeepsStableHeightDuringExpansion() {
        val statusBarTop = 56.dp
        val minTopGap = 8.dp
        val state =
            PlayerUiState(
                playback = PlaybackSessionState(
                    status = PlaybackStatus.PAUSED,
                    audioTracks = listOf(EngineTrack("1", "音轨", true)),
                ),
            )
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                CompositionLocalProvider(LocalPlayerSafeDrawingInsets provides WindowInsets(top = statusBarTop, bottom = 24.dp)) {
                    PlayerScreen(state, ControlState(equalizer = EqualizerCurve()), false, {}, {}) {}
                }
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.onNodeWithContentDescription("更多操作").performClick()

            val panelMatcher = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "更多操作")
            val observedHeights = mutableListOf<Int>()
            repeat(60) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                val nodes = compose.onAllNodes(panelMatcher).fetchSemanticsNodes()
                val height = nodes.singleOrNull()?.size?.height ?: 0
                if (height > 0) observedHeights.add(height)
            }
            assertTrue("展开动画期间应测量到有效面板高度", observedHeights.size >= 5)
            val baselineHeight = observedHeights.first()
            assertTrue(
                "展开动画各帧面板测量高度应保持恒定，实际采样为 $observedHeights",
                observedHeights.all { it == baselineHeight },
            )

            compose.mainClock.autoAdvance = true
            compose.onNodeWithText("均衡器").performScrollTo().performClick()
            compose.onNodeWithText("预设名称").performScrollTo().assertIsDisplayed()

            val sheetSurfaceMatcher =
                SemanticsMatcher.expectValue(SemanticsProperties.TraversalIndex, 0f) and hasAnyDescendant(hasText("均衡器"))
            val surfaceTop = compose.onNode(sheetSurfaceMatcher).fetchSemanticsNode().boundsInWindow.top
            val minExpectedTop = with(compose.density) { (statusBarTop + minTopGap).toPx() }
            assertTrue(
                "弹窗顶边应严格位于系统状态栏与安全间距之下，预期 >= $minExpectedTop，实际为 $surfaceTop",
                surfaceTop >= minExpectedTop - 1f,
            )
        } finally {
            compose.mainClock.autoAdvance = true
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
