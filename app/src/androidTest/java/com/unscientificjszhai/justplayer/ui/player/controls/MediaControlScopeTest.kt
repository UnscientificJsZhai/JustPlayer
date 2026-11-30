package com.unscientificjszhai.justplayer.ui.player.controls

import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlaybackTestEnvironment
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import com.unscientificjszhai.justplayer.player.engine.VlcPlayerEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 在实际 VLC 会话与控制面板间验证当前媒体的控制作用域和循环回跳。 */
class MediaControlScopeTest {
    /** 为第一项加增益并锁定方向，重开时保留状态，换到下一项时再次读取播放器与面板的值。 */
    @Test
    fun retryKeepsGainAndOrientation_nextItemStartsWithDefaults() =
        withControls { env, engine, fixture ->
            val one = env.source("local/h264_1080p_multi_audio.mp4")
            val two = env.source("local/frame_step_cfr_gop30.mp4")
            for ((index, source) in listOf(one, one, two).withIndex()) {
                engine.open(source, AppSettings())
                withTimeout(15000) { engine.state.first { it.status == PlaybackStatus.PLAYING } }
                fixture.open(source)
                when (index) {
                    0 -> {
                        fixture.controls.dispatch(ControlAction.ToggleOrientation)
                        engine.setVolume(145)
                    }

                    1 -> {
                        assertTrue(fixture.controls.state.value.orientationLocked)
                        assertEquals(145, engine.softwareVolumePercent)
                    }

                    2 -> {
                        assertFalse(fixture.controls.state.value.orientationLocked)
                        assertEquals(100, engine.softwareVolumePercent)
                        assertTrue(fixture.controls.state.value.volume <= 100)
                    }
                }
            }
        }

    /** 开启快速定位后标记两个非关键帧时刻，检查循环使用精确模式，并核对 VLC 首次确认的回跳位置。 */
    @Test
    fun abLoopReturnsToMarkedTimeWithFastSeekEnabled() {
        val seeks = mutableListOf<Pair<Long, Boolean>>()
        withControls(onSeek = { ms, precise -> seeks.add(ms to precise) }) { env, engine, fixture ->
            val source = env.source("local/frame_step_cfr_gop30.mp4")
            val settings = AppSettings(playback = PlaybackSettings(fastSeekEnabled = true))
            engine.open(source, settings)
            fixture.open(source, settings)
            withTimeout(15000) { engine.state.first { it.seekable && (it.confirmedPositionMs ?: 0) > 1450 } }
            fixture.controls.dispatch(ControlAction.LoopMarker)
            val a = requireNotNull(fixture.controls.state.value.a)
            withTimeout(10000) { engine.state.first { (it.confirmedPositionMs ?: 0) > a + 1350 } }
            fixture.controls.dispatch(ControlAction.LoopMarker)
            val b = requireNotNull(fixture.controls.state.value.b)
            fixture.controls.onPlayback(engine.state.value)
            assertEquals(listOf(a to true), seeks)
            val landed =
                withTimeout(10000) {
                    engine.state.first { it.status == PlaybackStatus.PLAYING && it.confirmedPositionMs in 0L..(b - 400) }
                }
            assertTrue("A=$a, B=$b, 实际回跳=${landed.confirmedPositionMs}", landed.confirmedPositionMs in (a - 60)..(a + 370))
            android.util.Log.i("JustPlayerAcceptance", "A=$a B=$b firstConfirmed=${landed.confirmedPositionMs} precise=true")
        }
    }

    private fun withControls(
        onSeek: (Long, Boolean) -> Unit = { _, _ -> },
        test: suspend (PlaybackTestEnvironment, VlcPlayerEngine, PlaybackControlsFixture) -> Unit,
    ) {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix") && !env.args.containsKey("lanProtocol"))
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val engine = VlcPlayerEngine(env.context, Dispatchers.IO, env.remote)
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
