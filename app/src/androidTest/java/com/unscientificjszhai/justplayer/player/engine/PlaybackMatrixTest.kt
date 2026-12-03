package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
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
import java.io.InputStream
import kotlin.time.Duration.Companion.milliseconds

/** 用设备上的 VLC 引擎与实际输出画面验证指定媒体来源的起播、暂停和定位。样片可来自应用私有目录或插桩参数指定的只读共享。 */
class PlaybackMatrixTest {
    /** 用只允许从零读取的共享打开已知长度 MP4 和漏报长度的 HDR MKV，验证首次确认的播放位置、HDR 元数据及逐帧降级。 */
    @Test fun sequentialFilesResumeAtSavedTime_andDetectHdrWithoutDeclaredLength() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix") && !env.args.containsKey("lanProtocol"))
        val directory = File(env.context.filesDir, "acceptance/local")
        val remote =
            object : LanFileBrowserRepository by env.remote {
                override suspend fun open(
                    serverId: String,
                    file: LanRemoteNode,
                ): RandomAccessRemoteStream {
                    val fixture = File(directory, file.name)
                    return object : RandomAccessRemoteStream {
                        override val totalLengthBytes = file.sizeBytes
                        override val isExactSeekSupported = false

                        override fun openAt(byteOffset: Long): InputStream {
                            check(byteOffset == 0L)
                            return fixture.inputStream()
                        }
                    }
                }
            }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: VlcPlayerEngine
            activity.onActivity { host ->
                val frame = FrameLayout(host)
                val video = SurfaceView(host)
                val captions = SurfaceView(host)
                frame.addView(video)
                frame.addView(captions)
                host.setContentView(frame)
                engine = VlcPlayerEngine(env.context, Dispatchers.IO, remote)
                engine.attach(video, captions)
            }
            try {
                runBlocking {
                    for (name in listOf("h264_1080p_multi_audio.mp4", "4k_hdr10_hevc_10bit.mkv")) {
                        val fixture = File(directory, name)
                        assertTrue("缺少顺序源样片 $name", fixture.isFile)
                        val hdr = name.endsWith(".mkv")
                        val source = MediaSource.LanVideo("sequential", name, name, ContentSignature(if (hdr) -1 else fixture.length(), 0))
                        withContext(Dispatchers.Main) { engine.open(source, AppSettings(), positionMs = 4000) }
                        val first =
                            withTimeout(20_000.milliseconds) {
                                engine.state.first {
                                    it.confirmedPositionMs != null ||
                                        it.status == PlaybackStatus.ERROR
                                }
                            }
                        assertTrue("$name 首个确认位置错误：$first", (first.confirmedPositionMs ?: -1L) in 3750..6500)
                        assertTrue(!first.seekable)
                        if (hdr) withContext(Dispatchers.Main) { assertTrue(engine.mediaInfo().contains("HDR")) }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    /** 准备期间暂停并等待起播，再于暂停状态定位到中点。检查界面先显示目标位置，解码输出确认后回报实际落点，恢复播放时进度继续推进。 */
    @Test fun pauseDuringPreparation_isRetainedAndSeekWaitsForDecoderOutput() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix"))
        val source = runBlocking { env.source("local/h264_1080p_multi_audio.mp4") }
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
                    withContext(Dispatchers.Main) {
                        launch(start = CoroutineStart.UNDISPATCHED) { engine.open(source, AppSettings()) }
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
                    withTimeout(15_000.milliseconds) { engine.state.first { (it.confirmedPositionMs ?: 0L) >= target } }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    /** 从配置的来源逐一打开样片，检查起播进度、音轨或字幕轨、定位到中点以及系统合成画面的明暗变化。 */
    @Test fun fixtureVideos_renderAdvanceAndSeekOnSelectedTransport() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("matrix"))
        val env = PlaybackTestEnvironment()
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: VlcPlayerEngine
            lateinit var video: SurfaceView
            activity.onActivity { host ->
                val frame = FrameLayout(host)
                video = SurfaceView(host)
                val sub = SurfaceView(host)
                engine = VlcPlayerEngine(env.context, Dispatchers.IO, env.remote)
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
                        withContext(Dispatchers.Main) { engine.open(source, AppSettings()) }
                        val started =
                            withTimeout(30_000.milliseconds) {
                                engine.state.first {
                                    it.status == PlaybackStatus.ERROR ||
                                        (it.positionMs > 400 && it.durationMs > 0 && it.seekable)
                                }
                            }
                        assertTrue("$path 起播失败：$started", started.status != PlaybackStatus.ERROR)
                        if (path.endsWith("multi_audio.mp4")) assertTrue(started.audioTracks.size >= 2)
                        if (path.endsWith("影片.mkv")) assertTrue(started.subtitleTracks.size >= 2)
                        args.getString("linearMs")?.toLong()?.let { delay(it.milliseconds) }
                        val target = started.durationMs / 2
                        withContext(Dispatchers.Main) { engine.seek(target) }
                        val reached =
                            kotlinx.coroutines.withTimeoutOrNull(20_000.milliseconds) {
                                engine.state.first { it.positionMs in target - 300..target + 2000 }
                            }
                        assertTrue("$path 定位 $target 毫秒失败，当前为 ${engine.state.value}", reached != null)
                        delay(300.milliseconds)
                        val diagnosticHold = args.getString("delayBeforeCopy")?.toLong() ?: 0
                        if (diagnosticHold > 0) delay(diagnosticHold.milliseconds)

                        // SurfaceControl 直出时 PixelCopy(video) 不能读取子图层，使用系统合成画面核对实际显示。
                        fun sampleLuminanceLevels(): Set<Int> {
                            val capture = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                            val bitmap = Bitmap.createScaledBitmap(capture, 120, 100, true)
                            return try {
                                buildSet {
                                    for (y in 30..70) {
                                        for (x in 10..110) {
                                            val pixel = bitmap.getPixel(x, y)
                                            add(Color.red(pixel) + Color.green(pixel) + Color.blue(pixel))
                                        }
                                    }
                                }
                            } finally {
                                if (bitmap !== capture) bitmap.recycle()
                                capture.recycle()
                            }
                        }

                        val observedLevels = mutableSetOf<Int>()
                        observedLevels += sampleLuminanceLevels()
                        val initialRange = if (observedLevels.isEmpty()) 0 else observedLevels.max() - observedLevels.min()
                        val multiColorCard = observedLevels.size >= 4 && initialRange > 45
                        if (!multiColorCard) {
                            val deadline = android.os.SystemClock.elapsedRealtime() + 1_500L
                            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                                val range = if (observedLevels.isEmpty()) 0 else observedLevels.max() - observedLevels.min()
                                if ((observedLevels.size >= 4 && range > 45) || (observedLevels.size >= 2 && range > 180)) {
                                    break
                                }
                                delay(80.milliseconds)
                                observedLevels += sampleLuminanceLevels()
                            }
                        }
                        val finalRange = if (observedLevels.isEmpty()) 0 else observedLevels.max() - observedLevels.min()
                        assertTrue(
                            "$path 渲染区域无有效明暗范围，亮度等级个数 ${observedLevels.size}，极差 $finalRange",
                            (observedLevels.size >= 4 && finalRange > 45) || (observedLevels.size >= 2 && finalRange > 180),
                        )
                        val hold = args.getString("holdMs")?.toLong() ?: 0
                        if (hold > 0) delay(hold.milliseconds)
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }
}
