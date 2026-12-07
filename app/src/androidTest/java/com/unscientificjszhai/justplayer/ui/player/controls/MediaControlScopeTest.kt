package com.unscientificjszhai.justplayer.ui.player.controls

import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.player.engine.EngineTrack
import com.unscientificjszhai.justplayer.player.engine.ExoFfmpegPlayerEngine
import com.unscientificjszhai.justplayer.player.engine.FrameStepDirection
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlaybackTestEnvironment
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

/** 在实际播放引擎会话与控制面板间验证当前媒体的控制作用域和循环回跳。 */
class MediaControlScopeTest {
    /** 暂停换轨前后沿用真实控制层，确认原轨尾帧不会锁住新轨的前进一步。 */
    @Test
    fun pausedVideoSwitchClearsPreviousTrackFrame() =
        runBlocking {
            withContext(Dispatchers.Main) {
                val env = PlaybackTestEnvironment()
                val engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                val first = EngineTrack("video/1", "主画面", selected = true)
                val second = EngineTrack("video/2", "第二角度", selected = false)
                val playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, videoTracks = listOf(first, second))
                val lastFrame = FrameStepResult.Success(1_000_000, atFirstFrame = false, atLastFrame = true)
                val steppingEngine =
                    object : PlayerEngine by engine {
                        override val state = MutableStateFlow(playback)

                        override suspend fun step(direction: FrameStepDirection) = lastFrame
                    }
                try {
                    PlaybackControlsFixture(env.context, steppingEngine, scope).use { fixture ->
                        val control = fixture.controls
                        control.onPlayback(playback)
                        control.dispatch(ControlAction.Step(FrameStepDirection.FORWARD))
                        withTimeout(5000.milliseconds) { control.state.first { !it.stepping && it.frame == lastFrame } }

                        control.onPlayback(playback.copy(videoTracks = listOf(first.copy(selected = false), second)))
                        assertEquals(lastFrame, control.state.value.frame)

                        control.onPlayback(playback.copy(videoTracks = listOf(first.copy(selected = false), second.copy(selected = true))))
                        assertNull(control.state.value.frame)
                        assertFalse(control.state.value.stepping)
                    }
                } finally {
                    scope.cancel()
                    engine.close()
                }
            }
        }

    /** 同一会话重试保留增益和方向锁；从队列切到同文件的另一个条目时恢复默认。 */
    @Test
    fun retryKeepsGainAndOrientation_nextItemStartsWithDefaults() =
        withControls { env, engine, fixture ->
            val one = env.source("local/h264_1080p_multi_audio.mp4")
            val list = fixture.library.createAndAdd("重复视频", one)
            val duplicate = fixture.library.add(list, one)
            for (index in 0..2) {
                engine.open(one, AppSettings())
                withTimeout(15000.milliseconds) { engine.state.first { it.status == PlaybackStatus.PLAYING } }
                fixture.open(one)
                when (index) {
                    0 -> {
                        fixture.controls.dispatch(ControlAction.ToggleOrientation)
                        engine.setVolume(145)
                    }

                    1 -> {
                        assertTrue(fixture.controls.state.value.orientationLocked)
                        assertEquals(145, engine.softwareVolumePercent)
                        fixture.controls.dispatch(ControlAction.Queue(list))
                        withTimeout(5000.milliseconds) { fixture.controls.state.first { it.queue.size == 2 } }
                        fixture.controls.dispatch(ControlAction.Move(1))
                        assertEquals(duplicate, fixture.controls.state.value.itemId)
                        assertEquals(one, fixture.switchedMedia.single())
                        engine.stop()
                    }

                    2 -> {
                        assertFalse(fixture.controls.state.value.orientationLocked)
                        assertEquals(100, engine.softwareVolumePercent)
                        assertTrue(fixture.controls.state.value.volume <= 100)
                    }
                }
            }
        }

    /** 开启快速定位后标记两个非关键帧时刻，检查循环使用精确模式，并核对播放引擎首次确认的回跳位置。 */
    @Test
    fun abLoopReturnsToMarkedTimeWithFastSeekEnabled() {
        val seeks = mutableListOf<Pair<Long, Boolean>>()
        withControls(onSeek = { ms, precise -> seeks.add(ms to precise) }) { env, engine, fixture ->
            val source = env.source("local/frame_step_cfr_gop30.mp4")
            val settings = AppSettings(playback = PlaybackSettings(fastSeekEnabled = true))
            engine.open(source, settings)
            fixture.open(source, settings)
            withTimeout(15000.milliseconds) { engine.state.first { it.seekable && (it.confirmedPositionMs ?: 0) > 1450 } }
            fixture.controls.dispatch(ControlAction.LoopMarker(LoopPoint.A))
            val a = requireNotNull(fixture.controls.state.value.a)
            withTimeout(10000.milliseconds) { engine.state.first { (it.confirmedPositionMs ?: 0) > a + 1350 } }
            fixture.controls.dispatch(ControlAction.LoopMarker(LoopPoint.B))
            val b = requireNotNull(fixture.controls.state.value.b)
            fixture.controls.onPlayback(engine.state.value)
            assertEquals(listOf(a to true), seeks)
            val landed =
                withTimeout(10000.milliseconds) {
                    engine.state.first { it.status == PlaybackStatus.PLAYING && it.confirmedPositionMs in 0L..(b - 400) }
                }
            assertTrue("A=$a, B=$b, 实际回跳=${landed.confirmedPositionMs}", landed.confirmedPositionMs in (a - 60)..(a + 370))
            android.util.Log.i("JustPlayerAcceptance", "A=$a B=$b firstConfirmed=${landed.confirmedPositionMs} precise=true")
        }
    }

    private fun withControls(
        onSeek: (Long, Boolean) -> Unit = { _, _ -> },
        test: suspend (PlaybackTestEnvironment, ExoFfmpegPlayerEngine, PlaybackControlsFixture) -> Unit,
    ) {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix") && !env.args.containsKey("lanProtocol"))
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
            lateinit var fixture: PlaybackControlsFixture
            activity.onActivity { host ->
                val video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                val root = FrameLayout(host)
                root.addView(video)
                root.addView(subtitles)
                host.setContentView(root)
                engine.attach(video, subtitles)
                val observed =
                    object : PlayerEngine by engine {
                        override fun seek(
                            positionMs: Long,
                            precise: Boolean,
                        ) {
                            onSeek(positionMs, precise)
                            engine.seek(positionMs, precise)
                        }
                    }
                fixture = PlaybackControlsFixture(env.context, observed, scope)
            }
            try {
                runBlocking { withContext(Dispatchers.Main) { test(env, engine, fixture) } }
            } finally {
                activity.onActivity {
                    engine.close()
                    fixture.close()
                    scope.cancel()
                }
            }
        }
    }
}
