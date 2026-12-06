package com.unscientificjszhai.justplayer.player.engine

import android.net.Uri
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

/** 在真实播放引擎会话中验证内置和外挂字幕轨道的互斥选择。 */
class SubtitleTrackSelectionTest {
    /** 依次选择外挂 ASS、WebVTT、内置字幕和关闭字幕，检查每次的原生选轨状态，并在同一路径换片后检查旧外挂与静音均已清除。 */
    @Test
    fun externalAndEmbeddedChoicesSelectExactlyOneNativeTrack() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("captions"))
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            activity.onActivity { host ->
                val frame = FrameLayout(host)
                val video = SurfaceView(host)
                val captions = SurfaceView(host)
                frame.addView(video)
                frame.addView(captions)
                host.setContentView(frame)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, captions)
            }
            try {
                val legacySsa =
                    File(env.context.cacheDir, "legacy-v4-test.ssa").apply {
                        writeText(
                            """
                            [Script Info]
                            ScriptType: v4.00
                            PlayResX: 1920
                            PlayResY: 1080

                            [V4 Styles]
                            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, TertiaryColour, BackColour, Bold, Italic, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, AlphaLevel, Encoding
                            Style: Default,sans-serif,56,65535,16777215,0,-2147483648,-1,0,1,3,1,2,20,20,40,0,1

                            [Events]
                            Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                            Dialogue: Marked=0,0:00:00.50,0:00:04.50,Default,,0000,0000,0000,,经典 SubStation Alpha v4.00
                            """.trimIndent(),
                        )
                    }
                runBlocking {
                    val source = env.source("subtitles/影片.mkv")
                    withContext(Dispatchers.Main) {
                        engine.open(source, AppSettings())
                        val internal =
                            withTimeout(
                                15000.milliseconds,
                            ) { engine.state.first { it.subtitleTracks.size >= 2 } }.subtitleTracks.first()
                        val directory = File(env.context.filesDir, "acceptance/subtitles")

                        suspend fun chooseFile(file: File): String {
                            val id = engine.addSubtitle(Uri.fromFile(file))
                            assertNotNull("原生外挂轨道未选中，当前轨道 ${engine.state.value.subtitleTracks}", id)
                            val active =
                                engine.state.value.subtitleTracks
                                    .single { it.selected }
                            assertTrue(active.external)
                            assertEquals(id, active.id)
                            return active.id
                        }

                        suspend fun choose(name: String): String = chooseFile(File(directory, name))

                        val ass = choose("影片.zh-Hans.ass")
                        choose("影片.en.vtt")
                        chooseFile(legacySsa)
                        engine.selectSubtitle(internal.id)
                        withTimeout(5000.milliseconds) {
                            engine.state.first { state -> state.subtitleTracks.singleOrNull(EngineTrack::selected)?.id == internal.id }
                        }
                        engine.selectSubtitle(null)
                        withTimeout(5000.milliseconds) { engine.state.first { it.subtitleTracks.none(EngineTrack::selected) } }
                        assertEquals(ass, choose("影片.zh-Hans.ass"))
                        assertEquals(
                            3,
                            engine.state.value.subtitleTracks
                                .count(EngineTrack::external),
                        )
                        if (source is MediaSource.LocalVideo) {
                            engine.selectAudio("-1")
                            withTimeout(5000.milliseconds) { engine.state.first { it.audioTracks.none(EngineTrack::selected) } }
                            val replacement = env.source("local/h264_1080p_multi_audio.mp4") as MediaSource.LocalVideo
                            engine.open(replacement.copy(mediaKey = source.mediaKey), AppSettings())
                            val playing =
                                withTimeout(15000.milliseconds) {
                                    engine.state.first { it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0) > 500 }
                                }
                            assertTrue(playing.audioTracks.any(EngineTrack::selected))
                            assertTrue(playing.subtitleTracks.none(EngineTrack::external))
                        }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }
}
