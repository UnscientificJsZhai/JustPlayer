package com.unscientificjszhai.justplayer.player.engine

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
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
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

/** 用双视频、双音频、双字幕的 Matroska 样片验收视频和字幕选轨后的实际设备画面。 */
class MatroskaTrackOutputTest {
    /** 播放与暂停时分别换轨，用红蓝画面、字幕位置和不同帧率核对实际显示及逐帧。 */
    @Test fun switchingVideoAndSubtitlesUpdatesPlayingAndPausedOutput() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("multiTrack"))
        val evidence = File(env.context.filesDir, "acceptance/multitrack-output").apply { mkdirs() }
        val hostIntent = Intent(env.context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_HOST_ONLY, true)
        ActivityScenario.launch<PlayerActivity>(hostIntent).use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            lateinit var video: SurfaceView
            activity.onActivity { host ->
                host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val root = FrameLayout(host)
                video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                listOf(video, subtitles).forEach { root.addView(it, FrameLayout.LayoutParams(480, 360, Gravity.CENTER)) }
                host.setContentView(root)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    val source = env.source("multitrack/multi-track.mkv")
                    withContext(Dispatchers.Main) {
                        engine.open(
                            source,
                            AppSettings(
                                playback = PlaybackSettings(hardwareAcceleration = HardwareAccelerationMode.DISABLED),
                                advanced = AdvancedPlaybackSettings(videoRenderer = VideoRendererOption.OPENGL_ES2),
                            ),
                            positionMs = 3000,
                        )
                    }
                    val ready =
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.status == PlaybackStatus.PLAYING && it.seekable &&
                                    (it.confirmedPositionMs ?: 0L) >= 3000 &&
                                    it.videoTracks.size == 2 && it.videoTracks.count(EngineTrack::selected) == 1 &&
                                    it.audioTracks.size == 2 && it.subtitleTracks.size == 2
                            }
                        }
                    val red = ready.videoTracks.single(EngineTrack::selected)
                    val blue = ready.videoTracks.single { it.id != red.id }
                    val bottom = ready.subtitleTracks.single { it.language == "eng" || it.label.contains("English") }
                    val top = ready.subtitleTracks.single { it.id != bottom.id }

                    withContext(Dispatchers.Main) { engine.selectSubtitle(bottom.id) }
                    assertOutput(video, evidence, "01-playing-red-bottom", Picture.RED, Caption.BOTTOM)
                    withContext(Dispatchers.Main) { engine.selectSubtitle(top.id) }
                    assertOutput(video, evidence, "02-playing-red-top", Picture.RED, Caption.TOP)
                    withContext(Dispatchers.Main) { engine.selectVideo(blue.id) }
                    awaitVideo(engine, blue.id, PlaybackStatus.PLAYING)
                    assertOutput(video, evidence, "03-playing-blue-top", Picture.BLUE, Caption.TOP)
                    withContext(Dispatchers.Main) { engine.selectVideo(red.id) }
                    awaitVideo(engine, red.id, PlaybackStatus.PLAYING)
                    assertOutput(video, evidence, "04-playing-red-top", Picture.RED, Caption.TOP)

                    withContext(Dispatchers.Main) { engine.pause() }
                    val paused = awaitVideo(engine, red.id, PlaybackStatus.PAUSED)
                    val redBeforeSwitch = assertOutput(video, evidence, "05-paused-red-top", Picture.RED, Caption.TOP)
                    // 锁住当前画面的同时，经过下一个字幕周期后仍须显示同一暂停帧的字幕。
                    delay(1_100.milliseconds)
                    assertEquals(paused.confirmedPositionMs, engine.state.value.confirmedPositionMs)
                    assertOutput(video, evidence, "05b-paused-red-top-held", Picture.RED, Caption.TOP) { it == redBeforeSwitch.markerX }
                    withContext(Dispatchers.Main) {
                        engine.selectVideo(blue.id)
                        assertEquals(PlaybackStatus.PAUSED, engine.state.value.status)
                    }
                    val pausedBlue = awaitVideo(engine, blue.id, PlaybackStatus.PAUSED)
                    val blueStill = assertOutput(video, evidence, "06-paused-blue-top", Picture.BLUE, Caption.TOP)
                    delay(300.milliseconds)
                    val blueTime = checkNotNull(pausedBlue.confirmedPositionMs)
                    assertTrue(
                        "暂停换轨从 ${paused.confirmedPositionMs} 移到了 $blueTime ms",
                        abs(blueTime - checkNotNull(paused.confirmedPositionMs)) <= 42,
                    )
                    assertEquals(PlaybackStatus.PAUSED, engine.state.value.status)
                    assertEquals(blueTime, engine.state.value.confirmedPositionMs)

                    val blueForward = step(engine, FrameStepDirection.FORWARD)
                    assertOutput(video, evidence, "07-blue-forward", Picture.BLUE, Caption.TOP) { it != blueStill.markerX }
                    val blueBackward = step(engine, FrameStepDirection.BACKWARD)
                    assertOutput(video, evidence, "08-blue-backward", Picture.BLUE, Caption.TOP) { it == blueStill.markerX }
                    assertEquals(blueTime, blueBackward / 1000)
                    val blueInterval = blueForward - blueBackward
                    assertTrue("30 fps 轨实测帧间隔 $blueInterval µs", blueInterval in 33_000..34_000)

                    withContext(Dispatchers.Main) { engine.selectSubtitle(bottom.id) }
                    assertOutput(video, evidence, "09-paused-blue-bottom", Picture.BLUE, Caption.BOTTOM)
                    withContext(Dispatchers.Main) { engine.selectVideo(red.id) }
                    val pausedRed = awaitVideo(engine, red.id, PlaybackStatus.PAUSED)
                    val redStill = assertOutput(video, evidence, "10-paused-red-bottom", Picture.RED, Caption.BOTTOM)
                    val redForward = step(engine, FrameStepDirection.FORWARD)
                    assertOutput(video, evidence, "11-red-forward", Picture.RED, Caption.BOTTOM) { it != redStill.markerX }
                    val redBackward = step(engine, FrameStepDirection.BACKWARD)
                    assertEquals(checkNotNull(pausedRed.confirmedPositionMs), redBackward / 1000)
                    val redInterval = redForward - redBackward
                    assertTrue("24 fps 轨实测帧间隔 $redInterval µs", redInterval in 41_000..42_000)
                    assertOutput(video, evidence, "12-red-backward", Picture.RED, Caption.BOTTOM) { it == redStill.markerX }
                    Log.i("MatroskaTrackOutput", "实际帧间隔 24 fps $redInterval µs，30 fps $blueInterval µs")

                    // 两轨分别以 12.042 秒和 12.033 秒的帧覆盖同一暂停位置。
                    withContext(Dispatchers.Main) { engine.seek(12_050, precise = true) }
                    val anchorRed = awaitVideo(engine, red.id, PlaybackStatus.PAUSED)
                    assertEquals(12_042L, anchorRed.confirmedPositionMs)
                    val anchorMarker = assertOutput(video, evidence, "13-anchored-red", Picture.RED, Caption.BOTTOM) { it in 359..361 }
                    withContext(Dispatchers.Main) { engine.selectVideo(blue.id) }
                    val anchorBlue = awaitVideo(engine, blue.id, PlaybackStatus.PAUSED)
                    assertEquals(12_033L, anchorBlue.confirmedPositionMs)
                    val anchorBlueMarker = assertOutput(video, evidence, "14-anchored-blue", Picture.BLUE, Caption.BOTTOM)
                    withContext(Dispatchers.Main) { engine.selectVideo(red.id) }
                    val returnedRed = awaitVideo(engine, red.id, PlaybackStatus.PAUSED)
                    assertEquals(anchorRed.confirmedPositionMs, returnedRed.confirmedPositionMs)
                    assertOutput(video, evidence, "15-returned-red-anchor", Picture.RED, Caption.BOTTOM) { it == anchorMarker.markerX }
                    withContext(Dispatchers.Main) { engine.selectVideo(blue.id) }
                    val returnedBlue = awaitVideo(engine, blue.id, PlaybackStatus.PAUSED)
                    assertEquals(anchorBlue.confirmedPositionMs, returnedBlue.confirmedPositionMs)
                    assertOutput(
                        video,
                        evidence,
                        "16-returned-blue-anchor",
                        Picture.BLUE,
                        Caption.BOTTOM,
                    ) { it == anchorBlueMarker.markerX }

                    withContext(Dispatchers.Main) { engine.play() }
                    withTimeout(15_000.milliseconds) {
                        engine.state.first {
                            it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) > 12_450L
                        }
                    }
                    assertOutput(video, evidence, "17-resumed-blue-bottom", Picture.BLUE, Caption.BOTTOM)

                    withContext(Dispatchers.Main) { engine.pause() }
                    // 刚暂停就立即逐帧，不等待普通字幕恢复，仍须从当前原生画面建立锚点。
                    val steppedMs = (step(engine, FrameStepDirection.FORWARD) + 999) / 1000
                    withContext(Dispatchers.Main.immediate) {
                        withTimeout(15_000.milliseconds) {
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                engine.state.first {
                                    it.status == PlaybackStatus.PAUSED && it.preparingPausedFrame &&
                                        it.videoTracks.singleOrNull(EngineTrack::selected)?.id == red.id
                                }
                                engine.play()
                                assertEquals(PlaybackStatus.PLAYING, engine.state.value.status)
                                assertEquals(steppedMs, engine.state.value.positionMs)
                            }
                            engine.selectVideo(red.id)
                        }
                    }
                    withTimeout(15_000.milliseconds) {
                        engine.state.first { it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) > steppedMs + 400 }
                    }
                    assertOutput(video, evidence, "18-fast-resume-red-bottom", Picture.RED, Caption.BOTTOM)
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    private suspend fun awaitVideo(
        engine: ExoFfmpegPlayerEngine,
        id: String,
        status: PlaybackStatus,
    ): PlaybackSessionState =
        withTimeoutOrNull(15_000.milliseconds) {
            engine.state.first {
                it.status == status && !it.preparingPausedFrame && it.confirmedPositionMs != null &&
                    it.videoTracks.singleOrNull(EngineTrack::selected)?.id == id
            }
        } ?: throw AssertionError("等待视频轨 $id 进入 $status，实际为 ${engine.state.value}")

    private suspend fun step(
        engine: ExoFfmpegPlayerEngine,
        direction: FrameStepDirection,
    ): Long =
        withTimeout(15_000.milliseconds) {
            val result = withContext(Dispatchers.Main) { engine.step(direction) }
            assertTrue("逐帧 $direction 实际结果 $result", result is FrameStepResult.Success)
            assertEquals(PlaybackStatus.PAUSED, engine.state.value.status)
            Log.i("MatroskaTrackOutput", "逐帧 $direction 返回 $result")
            (result as FrameStepResult.Success).presentedPtsUs
        }

    private suspend fun assertOutput(
        view: SurfaceView,
        evidence: File,
        stage: String,
        picture: Picture,
        caption: Caption,
        matchesMarker: (Int) -> Boolean = { true },
    ): OutputPixels {
        val location = IntArray(2)
        val deadline = SystemClock.elapsedRealtime() + 12_000
        var last: OutputPixels? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            val ready =
                withContext(Dispatchers.Main) {
                    if (!view.holder.surface.isValid || view.width <= 0 || view.height <= 0) {
                        false
                    } else {
                        view.getLocationOnScreen(location)
                        true
                    }
                }
            if (!ready) {
                delay(100.milliseconds)
                continue
            }
            val full = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            val crop = Bitmap.createBitmap(full, location[0], location[1], view.width, view.height)
            try {
                val pixels = OutputPixels.read(crop, picture)
                last = pixels
                if (pixels.matches(picture, caption) && matchesMarker(pixels.markerX)) {
                    Log.i("MatroskaTrackOutput", "$stage $pixels")
                    File(evidence, "$stage.png").outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    return pixels
                }
            } finally {
                crop.recycle()
                full.recycle()
            }
            delay(100.milliseconds)
        }
        throw AssertionError("$stage 应显示 $picture 画面及 $caption 字幕，实际为 $last")
    }

    private enum class Picture { RED, BLUE }

    private enum class Caption { TOP, BOTTOM }

    private data class OutputPixels(
        val red: Int,
        val blue: Int,
        val top: Int,
        val bottom: Int,
        val area: Int,
        val markerX: Int,
    ) {
        fun matches(
            picture: Picture,
            caption: Caption,
        ): Boolean {
            val backdrop = if (picture == Picture.RED) red else blue
            val activeCaption = if (caption == Caption.TOP) top else bottom
            val inactiveCaption = if (caption == Caption.TOP) bottom else top
            return backdrop > area / 3 && activeCaption > 250 && inactiveCaption < 100 && markerX >= 0
        }

        companion object {
            fun read(
                bitmap: Bitmap,
                picture: Picture,
            ): OutputPixels {
                var red = 0
                var blue = 0
                var top = 0
                var bottom = 0
                var markerX = -1
                val row = IntArray(bitmap.width)
                for (y in 0 until bitmap.height) {
                    bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                    for ((x, pixel) in row.withIndex()) {
                        val r = Color.red(pixel)
                        val g = Color.green(pixel)
                        val b = Color.blue(pixel)
                        if (r - maxOf(g, b) > 70) red++
                        if (b - maxOf(g, r) > 70) blue++
                        val white = minOf(r, g, b) > 200
                        if (white) {
                            if (y < bitmap.height / 3) top++
                            if (y >= bitmap.height * 2 / 3) bottom++
                        }
                        if (y == bitmap.height / 2 && markerX == -1) {
                            val marker = if (picture == Picture.RED) white else r > 170 && g > 170 && b < 85
                            if (marker) markerX = x
                        }
                    }
                }
                return OutputPixels(red, blue, top, bottom, bitmap.width * bitmap.height, markerX)
            }
        }
    }
}
