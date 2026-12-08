package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.view.SurfaceView
import android.view.WindowManager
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
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

/** 将设备合成画面与 FFmpeg 参考帧逐一比对，验证步进、边界提示与恢复播放。 */
class FramePresentationTest {
    /** 暂停起播并在首次步进读取时间戳期间立即恢复播放，确认未完成的步进被取消，引擎继续播放并呈现后续画面。 */
    @Test fun resumeWhileFirstStepReadsSamples_keepsContinuousPlayback() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix"))
        val source = runBlocking { env.source("local/frame_step_cfr_gop30.mp4") }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            lateinit var video: SurfaceView
            activity.onActivity { host ->
                host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val root = FrameLayout(host)
                video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                root.addView(video)
                root.addView(subtitles)
                host.setContentView(root)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) { engine.open(source, AppSettings(), startPaused = true) }
                    withTimeout(15_000.milliseconds) {
                        engine.state.first {
                            it.seekable && it.durationMs > 0 &&
                                it.status == PlaybackStatus.PAUSED
                        }
                    }
                    withTimeout(3_000.milliseconds) {
                        while (!withContext(Dispatchers.Main) { video.holder.surface.isValid }) {
                            delay(16.milliseconds)
                        }
                    }
                    withContext(Dispatchers.Main) {
                        // 首次步进会切到后台初始化逐帧会话与参考帧缓存；在主线程交还给该请求之前发出恢复播放。
                        val pending = launch(start = CoroutineStart.UNDISPATCHED) { engine.step(FrameStepDirection.FORWARD) }
                        engine.play()
                        pending.join()
                        assertTrue(pending.isCancelled)
                    }
                    val playing =
                        withTimeout(15_000.milliseconds) {
                            engine.state.first { it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) > 500 }
                        }
                    withContext(Dispatchers.Main) {
                        engine.pause()
                        assertEquals(PlaybackStatus.PAUSED, engine.state.value.status)
                        assertFalse(engine.state.value.preparingPausedFrame)
                        val entering = launch(start = CoroutineStart.UNDISPATCHED) { engine.enterFrameStepMode() }
                        assertTrue(engine.state.value.preparingPausedFrame)
                        engine.play()
                        entering.join()
                        assertTrue(entering.isCancelled)
                    }
                    withTimeout(15_000.milliseconds) {
                        engine.state.first {
                            it.status == PlaybackStatus.PLAYING && !it.preparingPausedFrame && it.positionMs > playing.positionMs + 250
                        }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    /** 先正常播放到片中再暂停，以系统截图识别暂停帧，分别检查第一次前进、后退确实呈现相邻帧。 */
    @Test fun firstStepAfterContinuousPlayback_matchesNeighborOfVisiblePausedFrame() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix"))
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            lateinit var video: SurfaceView
            activity.onActivity { host ->
                host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val root = FrameLayout(host)
                video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                listOf(video, subtitles).forEach { root.addView(it, FrameLayout.LayoutParams(576, 324, Gravity.CENTER)) }
                host.setContentView(root)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    for (name in listOf("frame_step_cfr_gop30.mp4", "frame_step_vfr.mkv")) {
                        val source = env.source("local/$name")
                        val reference = File(env.context.filesDir, "acceptance/reference/$name.rgb").readBytes()
                        for (direction in FrameStepDirection.entries) {
                            withContext(Dispatchers.Main) { engine.open(source, AppSettings()) }
                            withTimeout(15_000.milliseconds) {
                                engine.state.first {
                                    it.status == PlaybackStatus.PLAYING && it.seekable &&
                                        (it.confirmedPositionMs ?: 0) > 500
                                }
                            }
                            withContext(Dispatchers.Main) { engine.pause() }
                            val paused =
                                withTimeout(15_000.milliseconds) {
                                    engine.state.first { it.status == PlaybackStatus.PAUSED && !it.preparingPausedFrame }
                                }
                            val before = captureClosest(video, reference)
                            assertTrue("$name 暂停应位于片中，实际为第 $before 帧", before > 0)
                            val result = withContext(Dispatchers.Main) { engine.step(direction) }
                            assertTrue("$name 从 $before 首次 $direction 返回 $result", result is FrameStepResult.Success)
                            val expected = before + if (direction == FrameStepDirection.FORWARD) 1 else -1
                            val message = "$name 在 ${paused.positionMs} ms 暂停显示 $before，首次 $direction 返回 $result"
                            awaitExpectedFrame(video, reference, expected, message)
                        }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    /** 开启快速定位和跳帧后对照参考画面，验证长静帧中途首次步进、跨关键帧和变帧率处的相邻帧、首尾边界与恢复播放。 */
    @Test fun visibleFrames_matchDecodedSequenceAcrossGopRateChangeAndBothEnds() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix"))
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            lateinit var video: SurfaceView
            activity.onActivity { host ->
                host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val root = FrameLayout(host)
                video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
                listOf(video, subtitles).forEach { layer ->
                    root.addView(layer, FrameLayout.LayoutParams(576, 324, Gravity.CENTER))
                }
                host.setContentView(root)
            }
            val files =
                env.args.getString("samples")?.split(",")
                    ?: listOf("frame_step_cfr_gop30.mp4", "frame_step_vfr.mkv", "frame_step_short_15frames.mp4", "frame_step_long_hold.mkv")
            try {
                runBlocking {
                    for (name in files) {
                        val reference = File(env.context.filesDir, "acceptance/reference/$name.rgb").readBytes()
                        val short = "short" in name
                        val vfr = "vfr" in name
                        val longHold = "long_hold" in name
                        val start =
                            when {
                                short || longHold -> 0
                                vfr -> 48
                                else -> 30
                            }
                        val startMs =
                            when {
                                vfr -> 2000L
                                short -> 0L
                                longHold -> 900L
                                else -> 1000L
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
                        withTimeout(15000.milliseconds) {
                            engine.state.first {
                                it.seekable && it.status == PlaybackStatus.PAUSED &&
                                    it.durationMs > 0
                            }
                        }
                        val sequence =
                            when {
                                short -> {
                                    (1..14).toList() + (13 downTo 0).toList()
                                }

                                longHold -> {
                                    listOf(1, 2, 1, 0, 1)
                                }

                                else -> {
                                    (start + 1..start + 3).toList() + (start + 2 downTo start - 4).toList() +
                                        (start - 3..start + 1).toList()
                                }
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
                            awaitExpectedFrame(video, reference, next, "$name 从 $index 步进，返回 $result")
                            if (short && next == 14) {
                                assertEquals(
                                    FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.AT_LAST_FRAME),
                                    withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) },
                                )
                            }
                            index = next
                        }
                        withContext(Dispatchers.Main) { engine.play() }
                        if (longHold) {
                            // 稀疏视频可能在两次时钟事件之间播完，直接检查恢复后合成的画面。
                            val presented =
                                withTimeoutOrNull(5000.milliseconds) {
                                    var actual = captureClosest(video, reference)
                                    while (actual <= index) {
                                        delay(16.milliseconds)
                                        actual = captureClosest(video, reference)
                                    }
                                    actual
                                }
                            assertTrue("$name 恢复后未呈现后续帧，最后状态 ${engine.state.value}", presented != null)
                        } else {
                            withTimeout(12000.milliseconds) {
                                engine.state.first { it.status == PlaybackStatus.PLAYING && it.positionMs >= startMs + 100 }
                            }
                        }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    private suspend fun awaitExpectedFrame(
        video: SurfaceView,
        reference: ByteArray,
        expected: Int,
        message: String,
    ) {
        var actual = captureClosest(video, reference)
        val deadline = android.os.SystemClock.elapsedRealtime() + 1000
        while (actual != expected && android.os.SystemClock.elapsedRealtime() < deadline) {
            delay(32.milliseconds)
            actual = captureClosest(video, reference)
        }
        assertEquals(message, expected, actual)
    }

    private suspend fun captureClosest(
        video: SurfaceView,
        reference: ByteArray,
    ): Int {
        val point = IntArray(2)
        val size = IntArray(2)
        withContext(Dispatchers.Main) {
            video.getLocationOnScreen(point)
            size[0] = video.width
            size[1] = video.height
        }
        val videoWidth = size[0]
        val videoHeight = size[1]
        if (videoWidth <= 0 || videoHeight <= 0) return -1
        val screen = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return -1
        var crop: Bitmap? = null
        var view: Bitmap? = null
        return try {
            val left = point[0].coerceIn(0, screen.width - 1)
            val top = point[1].coerceIn(0, screen.height - 1)
            val cropWidth = videoWidth.coerceAtMost(screen.width - left)
            val cropHeight = videoHeight.coerceAtMost(screen.height - top)
            if (cropWidth <= 0 || cropHeight <= 0) return -1
            crop = Bitmap.createBitmap(screen, left, top, cropWidth, cropHeight)
            view = Bitmap.createScaledBitmap(crop, 96, 54, true)
            findBestMatchingFrameIndex(view, reference)
        } finally {
            if (view != null && view !== crop) view.recycle()
            if (crop != null && crop !== screen) crop.recycle()
            screen.recycle()
        }
    }

    private fun findBestMatchingFrameIndex(
        view: Bitmap,
        reference: ByteArray,
    ): Int {
        val width = 96
        val stride = width * 54 * 3
        val frameCount = reference.size / stride
        if (frameCount <= 0) return -1
        var maxChannel = 0
        for (y in 2..51) {
            for (x in 2..93) {
                val pix = view.getPixel(x, y)
                maxChannel = maxOf(maxChannel, Color.red(pix), Color.green(pix), Color.blue(pix))
            }
        }
        if (maxChannel < 20) return -1
        var bestIndex = -1
        var bestDistance = Long.MAX_VALUE
        for (n in 0 until frameCount) {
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
            if (distance < bestDistance) {
                bestDistance = distance
                bestIndex = n
            }
        }
        val sampledChannels = 50L * 92L * 3L
        return if (bestDistance <= sampledChannels * 45L) bestIndex else -1
    }
}
