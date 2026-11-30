package com.unscientificjszhai.justplayer.player.engine

import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/** 验证前台起播等待视频输出，而纯音频模式能继续播放下一项。 */
class BackgroundAudioPlaybackTest {
    /** 打开未绑定画面的样片，确认绑定后才开始推进；切到纯音频模式打开下一项，检查音轨和进度，恢复视频后时间继续推进。 */
    @Test
    fun nextItemOpensWithAudioWhileForegroundStartupWaitsForVideo() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix"))
        val first = runBlocking { env.source("local/frame_step_cfr_gop30.mp4") }
        val next = runBlocking { env.source("local/h264_1080p_multi_audio.mp4") }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: VlcPlayerEngine
            lateinit var video: SurfaceView
            lateinit var subtitles: SurfaceView
            activity.onActivity { host ->
                val root = FrameLayout(host)
                video = SurfaceView(host)
                subtitles = SurfaceView(host)
                root.addView(video)
                root.addView(subtitles)
                host.setContentView(root)
                engine = VlcPlayerEngine(env.context, Dispatchers.IO, env.remote)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) { engine.open(first, AppSettings()) }
                    delay(300)
                    assertEquals(PlaybackStatus.OPENING, engine.state.value.status)
                    withContext(Dispatchers.Main) { engine.attach(video, subtitles) }
                    withTimeout(15_000) { engine.state.first { (it.confirmedPositionMs ?: 0L) > 0 } }
                    withContext(Dispatchers.Main) {
                        engine.setAudioOnly(true)
                        engine.open(next, AppSettings())
                    }
                    val audio =
                        withTimeout(15_000) {
                            engine.state.first { it.audioTracks.size >= 2 && (it.confirmedPositionMs ?: 0L) > 0 }
                        }
                    withContext(Dispatchers.Main) {
                        engine.setAudioOnly(false)
                        engine.attach(video, subtitles)
                    }
                    val audioTime = checkNotNull(audio.confirmedPositionMs)
                    withTimeout(15_000) {
                        engine.state.first { it.videoWidth > 0 && (it.confirmedPositionMs ?: 0L) > audioTime }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }
}
