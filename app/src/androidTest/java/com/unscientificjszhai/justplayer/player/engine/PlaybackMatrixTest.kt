package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import kotlin.time.Duration.Companion.milliseconds

/** 用设备上的 ExoPlayer + FFmpeg 引擎与实际输出画面验证指定媒体来源的起播、暂停和定位。样片可来自应用私有目录或插桩参数指定的只读共享。 */
class PlaybackMatrixTest {
    /** 准备期间暂停并等待起播，再于暂停状态定位到中点。检查界面先显示目标位置，解码输出确认后回报实际落点，恢复播放时进度继续推进。 */
    @Test fun pauseDuringPreparation_isRetainedAndSeekWaitsForDecoderOutput() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix"))
        val source = runBlocking { env.source("local/h264_1080p_multi_audio.mp4") }
        env.launchHost().use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            activity.onActivity { host ->
                val root = FrameLayout(host)
                val video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                root.addView(video)
                root.addView(subtitles)
                host.setContentView(root)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) {
                        launch(start = CoroutineStart.UNDISPATCHED) { engine.openForTest(source, AppSettings()) }
                        engine.pause()
                    }
                    withTimeout(15_000.milliseconds) { engine.state.first { it.status == PlaybackStatus.PAUSED } }
                    delay(400.milliseconds)
                    assertEquals(PlaybackStatus.PAUSED, engine.state.value.status)
                    withContext(Dispatchers.Main) { engine.play() }
                    val playing =
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                (it.confirmedPositionMs ?: 0L) > 400 &&
                                    it.seekable
                            }
                        }
                    withContext(Dispatchers.Main) { engine.pause() }
                    withTimeout(5000.milliseconds) { engine.state.first { it.status == PlaybackStatus.PAUSED } }
                    val target = playing.durationMs / 2
                    withContext(Dispatchers.Main) {
                        val confirmed = engine.state.value.confirmedPositionMs
                        engine.seek(target)
                        assertEquals(confirmed, engine.state.value.confirmedPositionMs)
                        assertEquals(target, engine.state.value.positionMs)
                    }
                    val landed =
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.status == PlaybackStatus.PAUSED && (it.confirmedPositionMs ?: -1L) in (target - 50)..target
                            }
                        }
                    assertEquals(landed.confirmedPositionMs, landed.positionMs)
                    withContext(Dispatchers.Main) { engine.play() }
                    val resumeFrom = checkNotNull(landed.confirmedPositionMs)
                    withTimeout(15_000.milliseconds) {
                        engine.state.first {
                            it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) >= resumeFrom + 250
                        }
                    }
                }
            } finally {
                engine.closeForTest()
            }
        }
    }

    private suspend fun verifyBackwardSeek(
        engine: ExoFfmpegPlayerEngine,
        path: String,
    ) {
        withContext(Dispatchers.Main) {
            val origin = checkNotNull(engine.state.value.confirmedPositionMs)
            val target = 650L
            val validRange = target - 120..target + 800
            assertTrue("$path 反向定位前的进度 $origin ms 过短", origin > validRange.last)
            val firstChanged =
                async(immediateCollector) {
                    engine.state.first {
                        it.status == PlaybackStatus.PLAYING && it.confirmedPositionMs != null && it.confirmedPositionMs != origin
                    }
                }
            engine.seek(target, precise = true)
            // ActiveSeekGuard 会暂时隐藏过早的进度，先独立核对播放器收到的目标，防止跳到零后自然播放蒙混过关。
            val requested = checkNotNull(engine.playerPositionForTest)
            assertTrue("$path 指定 $target ms，播放器收到 $requested ms", requested in target - 50..target + 50)
            val first = withTimeout(20_000.milliseconds) { firstChanged.await() }
            assertTrue(
                "$path 从 $origin 反向定位至 $target ms，首个新确认状态为 $first",
                checkNotNull(first.confirmedPositionMs) in validRange,
            )
        }
    }

    /** 从配置的来源逐一打开样片，检查起播进度、音轨或字幕轨、反向定位后的新帧输出以及系统合成画面的明暗变化。 */
    @Test fun fixtureVideos_renderAdvanceAndSeekOnSelectedTransport() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("matrix"))
        val env = PlaybackTestEnvironment()
        env.launchHost().use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            lateinit var video: SurfaceView
            activity.onActivity { host ->
                val frame = FrameLayout(host)
                video = SurfaceView(host)
                val sub = SurfaceView(host)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, sub)
                frame.addView(video)
                frame.addView(sub)
                host.setContentView(frame)
            }
            try {
                val paths =
                    args.getString("samples")?.split(",")
                        ?: listOf(
                            "local/h264_1080p_multi_audio.mp4",
                            "subtitles/影片.mkv",
                            "local/4k_hdr10_hevc_10bit.mkv",
                            "local/1080p_av1_sdr.mp4",
                            "local/4k_av1_sdr.mkv",
                        )
                runBlocking {
                    for (path in paths) {
                        val source = env.source(path)
                        android.util.Log.i("JustPlayerMatrix", "打开 $path")
                        withContext(Dispatchers.Main) { engine.openForTest(source, AppSettings()) }
                        val started =
                            withTimeout(30_000.milliseconds) {
                                engine.state.first {
                                    it.status == PlaybackStatus.ERROR ||
                                        (
                                            it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) >= 1_600 &&
                                                it.durationMs > 0 && it.seekable
                                        )
                                }
                            }
                        assertTrue("$path 起播失败：$started", started.status != PlaybackStatus.ERROR)
                        if (path.endsWith("multi_audio.mp4")) assertTrue(started.audioTracks.size >= 2)
                        if (path.endsWith("影片.mkv")) assertTrue(started.subtitleTracks.size >= 2)
                        args.getString("linearMs")?.toLong()?.let { requested ->
                            val remaining = started.durationMs - checkNotNull(started.confirmedPositionMs)
                            delay(minOf(requested, remaining - 500L).coerceAtLeast(0L).milliseconds)
                        }
                        verifyBackwardSeek(engine, path)
                        video.awaitViewport()
                        withTimeout(5_000.milliseconds) {
                            val baseline = withContext(Dispatchers.Main) { engine.videoFramesForTest }
                            while (withContext(Dispatchers.Main) { engine.videoFramesForTest <= baseline }) {
                                delay(16.milliseconds)
                            }
                        }
                        val diagnosticHold = args.getString("delayBeforeCopy")?.toLong() ?: 0
                        if (diagnosticHold > 0) delay(diagnosticHold.milliseconds)

                        assertRenderedLuminance(path, video)
                        val hold = args.getString("holdMs")?.toLong() ?: 0
                        if (hold > 0) delay(hold.milliseconds)
                    }
                }
            } finally {
                engine.closeForTest()
            }
        }
    }
}

private suspend fun assertRenderedLuminance(
    path: String,
    video: SurfaceView,
) {
    // SurfaceControl 直出时 PixelCopy(video) 不能读取子图层，使用系统合成画面按视频视口裁剪核对实际显示。
    var levels = emptySet<Int>()
    var range = 0
    val deadline = SystemClock.elapsedRealtime() + 1_500L
    while (true) {
        levels = sampleLuminanceLevels(video)
        range = if (levels.isEmpty()) 0 else levels.max() - levels.min()
        if ((levels.size >= 4 && range > 45) || (levels.size >= 2 && range > 180)) {
            return
        }
        if (SystemClock.elapsedRealtime() >= deadline) break
        delay(80.milliseconds)
    }
    assertTrue(
        "$path 渲染区域无有效明暗范围，亮度等级个数 ${levels.size}，极差 $range",
        (levels.size >= 4 && range > 45) || (levels.size >= 2 && range > 180),
    )
}

private suspend fun sampleLuminanceLevels(video: SurfaceView): Set<Int> {
    val point = IntArray(2)
    val size = IntArray(2)
    var ready = false
    withContext(Dispatchers.Main) {
        ready = video.holder.surface.isValid && video.width > 0 && video.height > 0
        if (ready) {
            video.getLocationOnScreen(point)
            size[0] = video.width
            size[1] = video.height
        }
    }
    if (!ready) return emptySet()
    val capture = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return emptySet()
    var crop: Bitmap? = null
    var bitmap: Bitmap? = null
    return try {
        val left = point[0].coerceIn(0, capture.width - 1)
        val top = point[1].coerceIn(0, capture.height - 1)
        val cropWidth = size[0].coerceAtMost(capture.width - left)
        val cropHeight = size[1].coerceAtMost(capture.height - top)
        if (cropWidth <= 0 || cropHeight <= 0) return emptySet()
        crop = Bitmap.createBitmap(capture, left, top, cropWidth, cropHeight)
        bitmap = Bitmap.createScaledBitmap(crop, 120, 100, true)
        buildSet {
            for (y in 30..70) {
                for (x in 10..110) {
                    val pixel = bitmap.getPixel(x, y)
                    add(Color.red(pixel) + Color.green(pixel) + Color.blue(pixel))
                }
            }
        }
    } finally {
        if (bitmap != null && bitmap !== crop) bitmap.recycle()
        if (crop != null && crop !== capture) crop.recycle()
        capture.recycle()
    }
}
