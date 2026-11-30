package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** 将设备合成画面与 FFmpeg 参考帧逐一比对，验证步进、边界提示与恢复播放。 */
class FramePresentationTest {
    /** 暂停起播并在首次步进读取时间戳期间立即恢复播放，确认未完成的步进被取消，引擎继续播放并呈现后续画面。 */
    @Test fun resumeWhileFirstStepReadsSamples_keepsContinuousPlayback() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix"))
        val source = runBlocking { env.source("local/frame_step_cfr_gop30.mp4") }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: VlcPlayerEngine
            activity.onActivity { host ->
                val root = FrameLayout(host)
                val video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                root.addView(video)
                root.addView(subtitles)
                host.setContentView(root)
                engine = VlcPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) { engine.open(source, AppSettings(), startPaused = true) }
                    withTimeout(15_000) { engine.state.first { it.seekable && it.durationMs > 0 && it.status == PlaybackStatus.PAUSED } }
                    withContext(Dispatchers.Main) {
                        // 首次步进需切到 IO 读取 PTS；在主线程交还给该请求之前发出恢复播放。
                        val pending = launch(start = CoroutineStart.UNDISPATCHED) { engine.step(FrameStepDirection.FORWARD) }
                        engine.play()
                        pending.join()
                        assertTrue(pending.isCancelled)
                    }
                    withTimeout(15_000) {
                        engine.state.first { it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) > 500 }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    /** 开启快速定位和跳帧后双向步进，对照参考帧确认跨关键帧与变帧率处仍逐帧相邻，并验证短片首尾边界与恢复播放。 */
    @Test fun visibleFrames_matchDecodedSequenceAcrossGopRateChangeAndBothEnds() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix"))
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: VlcPlayerEngine
            lateinit var video: SurfaceView
            activity.onActivity { host ->
                val root = FrameLayout(host)
                video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                engine = VlcPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
                listOf(video, subtitles).forEach { layer ->
                    root.addView(layer, FrameLayout.LayoutParams(576, 324, Gravity.CENTER))
                }
                host.setContentView(root)
            }
            val files =
                env.args.getString("samples")?.split(",")
                    ?: listOf("frame_step_cfr_gop30.mp4", "frame_step_vfr.mkv", "frame_step_short_15frames.mp4")
            try {
                runBlocking {
                    for (name in files) {
                        val reference = File(env.context.filesDir, "acceptance/reference/$name.rgb").readBytes()
                        val short = "short" in name
                        val vfr = "vfr" in name
                        val start =
                            if (short) {
                                0
                            } else if (vfr) {
                                48
                            } else {
                                30
                            }
                        val startMs =
                            if (vfr) {
                                2000L
                            } else if (short) {
                                0L
                            } else {
                                1000L
                            }
                        val source = env.source("local/$name")
                        withContext(Dispatchers.Main) {
                            engine.open(
                                source,
                                AppSettings(
                                    playback = PlaybackSettings(fastSeekEnabled = true),
                                    advanced = AdvancedPlaybackSettings(frameSkipEnabled = true),
                                ),
                                startMs,
                                true,
                            )
                        }
                        withTimeout(15000) { engine.state.first { it.seekable && it.status == PlaybackStatus.PAUSED && it.durationMs > 0 } }
                        val sequence =
                            if (short) {
                                (1..14).toList() + (13 downTo 0).toList()
                            } else {
                                (start + 1..start + 3).toList() + (start + 2 downTo start - 4).toList() + (start - 3..start + 1).toList()
                            }
                        var index = start
                        if (short) {
                            assertEquals(
                                FrameStepResult.Unavailable(FrameStepDirection.BACKWARD, FrameStepUnavailableReason.AT_FIRST_FRAME),
                                withContext(Dispatchers.Main) { engine.step(FrameStepDirection.BACKWARD) },
                            )
                        }
                        for (next in sequence) {
                            val direction = if (next > index) FrameStepDirection.FORWARD else FrameStepDirection.BACKWARD
                            val result = withContext(Dispatchers.Main) { engine.step(direction) }
                            assertTrue("$name $index → $next 返回 $result", result is FrameStepResult.Success)
                            var actual = captureClosest(video, reference)
                            val deadline = android.os.SystemClock.elapsedRealtime() + 1000
                            while (actual != next && android.os.SystemClock.elapsedRealtime() < deadline) {
                                delay(32)
                                actual = captureClosest(video, reference)
                            }
                            assertEquals("$name 从 $index 步进，返回 $result，实际画面", next, actual)
                            if (short && next == 14) {
                                assertEquals(
                                    FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.AT_LAST_FRAME),
                                    withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) },
                                )
                            }
                            index = next
                        }
                        withContext(Dispatchers.Main) { engine.play() }
                        withTimeout(12000) { engine.state.first { it.status == PlaybackStatus.PLAYING && it.positionMs >= startMs + 100 } }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    private suspend fun captureClosest(
        video: SurfaceView,
        reference: ByteArray,
    ): Int {
        val point = IntArray(2)
        withContext(Dispatchers.Main) { video.getLocationOnScreen(point) }
        val screen = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        val crop = Bitmap.createBitmap(screen, point[0], point[1], video.width, video.height)
        val view = Bitmap.createScaledBitmap(crop, 96, 54, true)
        val width = 96
        val stride = width * 54 * 3
        return (0 until reference.size / stride).minBy { n ->
            var distance = 0L
            for (y in 2..51) {
                for (x in 2..93) {
                    val offset = n * stride + (y * width + x) * 3
                    val pix = view.getPixel(x, y)
                    distance += abs((reference[offset].toInt() and 255) - Color.red(pix)) +
                        abs((reference[offset + 1].toInt() and 255) - Color.green(pix)) +
                        abs((reference[offset + 2].toInt() and 255) - Color.blue(pix))
                }
            }
            distance
        }
    }
}
