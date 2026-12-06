package com.unscientificjszhai.justplayer.player.engine

import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

class MatroskaAudioOutputTest {
    /** 录制两条音轨的双向切换和静音恢复，并核对重建暂停会话仍保持音轨关闭。 */
    @Test
    fun switchesTracksAndSilencesOutputWithoutStoppingVideo() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.getString("multiTrack") == "true")
        val source = runBlocking { env.source("multitrack/multi-track.mkv") }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            activity.onActivity { host ->
                val frame = FrameLayout(host)
                val video = SurfaceView(host)
                val captions = SurfaceView(host)
                frame.addView(video)
                frame.addView(captions)
                host.setContentView(frame)
                engine = ExoFfmpegPlayerEngine(host, Dispatchers.IO, env.remote)
                engine.attach(video, captions)
            }
            try {
                runBlocking(Dispatchers.Main) {
                    engine.open(source, AppSettings())
                    val ready =
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.audioTracks.size == 2 && (it.confirmedPositionMs ?: 0) >= 400
                            }
                        }
                    val first = ready.audioTracks.single { "440 Hz" in it.label }.id
                    val second = ready.audioTracks.single { "880 Hz" in it.label }.id
                    val choices = listOf(first to "440 Hz", second to "880 Hz", first to "切回 440 Hz", "-1" to "静音", first to "恢复 440 Hz")
                    for ((index, choice) in choices.withIndex()) {
                        val (track, marker) = choice
                        val switchedAt = SystemClock.elapsedRealtime()
                        engine.selectAudio(track)
                        val start =
                            withTimeout(5_000.milliseconds) {
                                engine.state.first { state ->
                                    val selected = state.audioTracks.filter(EngineTrack::selected).map(EngineTrack::id)
                                    if (track == "-1") selected.isEmpty() else selected == listOf(track)
                                }
                            }.positionMs
                        Log.i("JustPlayerTrackAudio", "录音阶段 $marker，播放位置 ${start}ms")
                        val remainingMs =
                            if (index > 0 && track != "-1") {
                                val baselineBuffers = checkNotNull(engine.playedAudioBuffersForTest())
                                withTimeout(3_000.milliseconds) {
                                    while ((engine.playedAudioBuffersForTest() ?: baselineBuffers) < baselineBuffers + 3) {
                                        delay(15.milliseconds)
                                    }
                                }
                                val resumeGapMs = SystemClock.elapsedRealtime() - switchedAt
                                Log.i("JustPlayerTrackAudio", "音轨 $marker 输出恢复耗时 ${resumeGapMs}ms")
                                assertTrue("$marker 音轨恢复耗时过长：${resumeGapMs}ms", resumeGapMs < 750)
                                (3_000L - resumeGapMs).coerceAtLeast(500L)
                            } else {
                                3_000L
                            }
                        delay(remainingMs.milliseconds)
                        val position = engine.state.value.positionMs
                        assertTrue("$marker 阶段视频应持续播放：$start → $position", position - start >= 1_500)
                    }
                    Log.i("JustPlayerTrackAudio", "录音阶段结束")

                    engine.selectAudio("-1")
                    engine.open(source, AppSettings(), startPaused = true)
                    val reopened =
                        withTimeout(10_000.milliseconds) {
                            engine.state.first { it.status == PlaybackStatus.PAUSED && it.audioTracks.size == 2 }
                        }
                    assertTrue("重建暂停会话后应保持音轨关闭", reopened.audioTracks.none(EngineTrack::selected))
                    engine.selectAudio(second)
                    withTimeout(5_000.milliseconds) {
                        engine.state.first {
                            it.status == PlaybackStatus.PAUSED &&
                                it.audioTracks.singleOrNull(EngineTrack::selected)?.id == second
                        }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }
}
