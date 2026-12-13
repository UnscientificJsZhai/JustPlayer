package com.unscientificjszhai.justplayer.player.engine

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.provider.MediaStore
import android.view.Gravity
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

/** 从系统合成画面检查暂停逐帧时的字幕和画幅。 */
class PausedVideoOutputTest {
    /** 用错扩展名打开 MP4，启用 GLES 与 ASS 后步进，并在暂停时切画幅、关闭字幕，验证实际容器、字幕像素及黑边。 */
    @Test fun pausedFramePreservesCaptionsAndRespondsToScale() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix"))
        val clip = runBlocking { env.source("local/frame_step_cfr_gop30.mp4") }
        val renamed =
            when (clip) {
                is MediaSource.LocalVideo -> clip.copy(displayName = "假扩展名.mkv")
                is MediaSource.LanVideo -> clip.copy(displayName = "假扩展名.mkv")
            }
        val evidence = File(env.context.filesDir, "acceptance/paused-output").apply { mkdirs() }
        val ass = File(evidence, "pause.ass")
        ass.writeText(
            """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 640
            PlayResY: 360
            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,sans-serif,48,&H00F123AF,&H00F123AF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:00.50,0:00:08.00,Default,,0,0,0,,{\an7\pos(180,170)\p1}m 0 0 l 180 0 180 40 0 40
            """.trimIndent(),
        )
        env.launchHost().use { activity ->
            var testMedia: Uri? = null
            lateinit var engine: ExoFfmpegPlayerEngine
            lateinit var video: SurfaceView
            activity.onActivity { host ->
                val root = FrameLayout(host)
                video = SurfaceView(host)
                val captions = SurfaceView(host)
                listOf(video, captions).forEach { root.addView(it, FrameLayout.LayoutParams(480, 360, Gravity.CENTER)) }
                host.setContentView(root)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, captions)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) {
                        engine.openForTest(
                            renamed,
                            AppSettings(
                                playback = PlaybackSettings(hardwareAcceleration = HardwareAccelerationMode.DISABLED),
                                advanced = AdvancedPlaybackSettings(videoRenderer = VideoRendererOption.OPENGL_ES2),
                            ),
                            positionMs = 1000,
                        )
                    }
                    withTimeout(12_000.milliseconds) {
                        engine.state.first {
                            it.status == PlaybackStatus.PLAYING && it.seekable && (it.confirmedPositionMs ?: 0) in 1000L..6000L
                        }
                    }
                    val assId =
                        withContext(Dispatchers.Main) {
                            assertTrue(engine.mediaInfo(), engine.mediaInfo().contains("video/mp4"))
                            checkNotNull(engine.addSubtitle(Uri.fromFile(ass)))
                        }
                    awaitFrame(video, evidence, engine, "normal-caption") { captionPixels(it) > 600 }.recycle()
                    withContext(Dispatchers.Main) { engine.pause() }
                    withTimeout(12_000.milliseconds) { engine.state.first { it.status == PlaybackStatus.PAUSED } }
                    val stepped = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
                    assertTrue(stepped.toString(), stepped is FrameStepResult.Success)
                    val frameTime = (stepped as FrameStepResult.Success).presentedPtsUs
                    assertTrue("本次逐帧位置应在 ASS 字幕事件内，实际为 $frameTime µs", frameTime in 500_000L until 8_000_000L)
                    val fit = awaitFrame(video, evidence, engine, "fit-caption", frameTime) { captionPixels(it) > 600 }
                    val fitTop = topLightPixels(fit)
                    for (cueMs in listOf(490L, 510L, 7990L, 8010L)) {
                        val visible = cueMs in 500L until 8000L
                        if (!visible) {
                            redrawSubtitleAt(engine, assId, frameTime, cueMs)
                        } else {
                            withContext(Dispatchers.Main) { engine.setSubtitleDelay(frameTime - cueMs * 1000L) }
                        }
                        val frame =
                            awaitFrame(video, evidence, engine, "ass-${cueMs}ms", frameTime) {
                                val matchingVideo = sameVideoOutsideCaption(it, fit)
                                matchingVideo && if (visible) captionPixels(it) > 600 else captionPixels(it) < 100
                            }
                        frame.recycle()
                    }
                    fit.recycle()
                    withContext(Dispatchers.Main) {
                        engine.setSubtitleDelay(0)
                        engine.setScale(VideoScaleMode.RATIO_4_3)
                    }
                    val wide =
                        awaitFrame(video, evidence, engine, "four-three-caption", frameTime) {
                            topLightPixels(it) > fitTop + 1000 && captionPixels(it) > 600
                        }
                    withContext(Dispatchers.Main) { engine.selectSubtitle(null) }
                    val off =
                        awaitFrame(video, evidence, engine, "four-three-off", frameTime) {
                            sameVideoOutsideCaption(it, wide) && captionPixels(it) < 100
                        }
                    assertTrue("同画幅关闭字幕后，矩形色块应消失", captionPixels(wide) > captionPixels(off) + 600)
                    off.recycle()
                    wide.recycle()

                    val file = env.source("subtitles/影片.mkv")
                    val embedded =
                        if (file is MediaSource.LocalVideo) {
                            val values =
                                ContentValues().apply {
                                    put(MediaStore.MediaColumns.DISPLAY_NAME, "JustPlayer-${System.nanoTime()}.mkv")
                                    put(MediaStore.MediaColumns.MIME_TYPE, "video/x-matroska")
                                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                                }
                            val resolver = env.context.contentResolver
                            val uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values))
                            testMedia = uri
                            checkNotNull(resolver.openOutputStream(uri)).use { output ->
                                checkNotNull(resolver.openInputStream(Uri.parse(file.playbackUri))).use { it.copyTo(output) }
                            }
                            file.copy(playbackUri = uri.toString())
                        } else {
                            file
                        }
                    verifyEmbeddedCaptions(engine, embedded, video, evidence)
                }
            } finally {
                engine.closeForTest()
                testMedia?.let { env.context.contentResolver.delete(it, null, null) }
            }
        }
    }

    private suspend fun verifyEmbeddedCaptions(
        engine: ExoFfmpegPlayerEngine,
        embedded: MediaSource,
        video: SurfaceView,
        evidence: File,
    ) {
        withContext(Dispatchers.Main) { engine.openForTest(embedded, AppSettings(), positionMs = 1000) }
        val tracks =
            withTimeout(12_000.milliseconds) {
                engine.state.first {
                    it.seekable && it.status == PlaybackStatus.PLAYING &&
                        it.subtitleTracks.size >= 2 &&
                        (it.confirmedPositionMs ?: 0) >= 850
                }
            }
        val english = tracks.subtitleTracks.first { it.language == "eng" || it.label.contains("English", true) }
        withContext(Dispatchers.Main) {
            engine.selectSubtitle(null)
            engine.pause()
        }
        withTimeout(12_000.milliseconds) { engine.state.first { it.status == PlaybackStatus.PAUSED } }
        val advance = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
        assertTrue(advance.toString(), advance is FrameStepResult.Success)
        val targetUs = (advance as FrameStepResult.Success).presentedPtsUs
        assertTrue("第一条英文字幕基准帧 $targetUs µs", targetUs in 550_000L..4_450_000L)
        val hidden = awaitFrame(video, evidence, engine, "embedded-off", targetUs) { true }
        withContext(Dispatchers.Main) { engine.selectSubtitle(english.id) }
        val on =
            awaitFrame(video, evidence, engine, "embedded-on", targetUs) {
                val (lower, upper) = changedPixels(it, hidden)
                lower > 200 && upper < 100
            }

        // 样片中英文事件时间相同，必须看到另一条轨道在同一帧产生不同的字形。
        val chinese = tracks.subtitleTracks.single { it.id != english.id && !it.external }
        withContext(Dispatchers.Main) { engine.selectSubtitle(chinese.id) }
        val other =
            awaitFrame(video, evidence, engine, "embedded-zh", targetUs) {
                val (lower, upper) = changedPixels(it, hidden)
                lower > 200 && upper < 100 && changedPixels(it, on).first > 200
            }
        other.recycle()
        for (cueMs in listOf(550L, 450L, 4450L, 4550L)) {
            redrawSubtitleAt(engine, english.id, targetUs, cueMs)
            val visible = cueMs in 500L until 4500L
            val frame =
                awaitFrame(video, evidence, engine, "embedded-${cueMs}ms", targetUs) {
                    val (subtitle, background) = changedPixels(it, hidden)
                    val (unexpected, _) = changedPixels(it, if (visible) on else hidden)
                    background < 100 && unexpected < 100 && (if (visible) subtitle > 200 else subtitle < 100)
                }
            frame.recycle()
        }
        on.recycle()
        hidden.recycle()
    }

    private suspend fun redrawSubtitleAt(
        engine: ExoFfmpegPlayerEngine,
        trackId: String,
        targetUs: Long,
        cueMs: Long,
    ) {
        withTimeout(16_000.milliseconds) {
            withContext(Dispatchers.Main) {
                // 回到同一画面并等待原生字幕任务结束，避免在换延迟同步清层后、异步重绘前截图。
                engine.selectSubtitle(null)
                val back = engine.step(FrameStepDirection.BACKWARD)
                assertTrue("准备 $cueMs ms 基准帧：$back", back is FrameStepResult.Success && back.presentedPtsUs < targetUs)
                engine.awaitPausedCaptionForTest()
                engine.setSubtitleDelay(targetUs - cueMs * 1000)
                val shown = engine.step(FrameStepDirection.FORWARD)
                assertTrue("复现 $targetUs µs：$shown", shown is FrameStepResult.Success && shown.presentedPtsUs == targetUs)
                engine.selectSubtitle(trackId)
                engine.awaitPausedCaptionForTest()
            }
        }
    }

    private suspend fun awaitFrame(
        video: SurfaceView,
        evidence: File,
        engine: ExoFfmpegPlayerEngine,
        name: String,
        targetUs: Long? = null,
        matches: (Bitmap) -> Boolean,
    ): Bitmap {
        video.awaitViewport()
        var previous: Bitmap? = null
        val frame =
            withTimeoutOrNull(10_000.milliseconds) {
                var stable: Bitmap? = null
                while (stable == null) {
                    if (targetUs != null) {
                        engine.state.first {
                            it.status == PlaybackStatus.PAUSED && it.confirmedPositionMs == targetUs / 1000L && !it.preparingPausedFrame
                        }
                        engine.awaitPausedCaptionForTest()
                    }
                    val current = takeFrame(video)
                    val last = previous
                    if (current != null && hasPicture(current) && matches(current)) {
                        if (last != null && (targetUs == null || changedPixels(current, last).let { it.first + it.second < 100 })) {
                            stable = current
                        }
                        previous = current
                    } else {
                        current?.recycle()
                        previous = null
                    }
                    last?.recycle()
                    if (stable == null) delay(60.milliseconds)
                }
                stable
            }
        checkNotNull(frame) { "未连续取得符合条件的 $name 画面，当前状态 ${engine.state.value}" }
        File(evidence, "$name.png").outputStream().use { frame.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return frame
    }

    private suspend fun takeFrame(view: SurfaceView): Bitmap? {
        val bounds =
            withContext(Dispatchers.Main) {
                val xy = IntArray(2)
                view.getLocationOnScreen(xy)
                Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
            }
        val full = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return null
        if (bounds.isEmpty || !Rect(0, 0, full.width, full.height).contains(bounds)) {
            full.recycle()
            return null
        }
        val crop = Bitmap.createBitmap(full, bounds.left, bounds.top, bounds.width(), bounds.height())
        if (crop !== full) full.recycle()
        return crop
    }

    private fun hasPicture(frame: Bitmap): Boolean {
        val row = IntArray(frame.width)
        frame.getPixels(row, 0, row.size, 0, frame.height / 3, row.size, 1)
        return row.count { maxOf(Color.red(it), Color.green(it), Color.blue(it)) > 60 } > frame.width / 2
    }

    private fun sameVideoOutsideCaption(image: Bitmap, reference: Bitmap): Boolean {
        // 外挂 ASS 的矩形位于画面中部，核对上下区域可区分字幕消失、黑屏和错误视频帧。
        val (lower, upper) = changedPixels(image, reference, ignoreMiddle = true)
        return lower + upper < 100
    }

    private fun changedPixels(
        image: Bitmap,
        reference: Bitmap,
        ignoreMiddle: Boolean = false,
    ): Pair<Int, Int> {
        var lower = 0
        var upper = 0
        val row = IntArray(image.width)
        val baseline = IntArray(image.width)
        for (y in 0 until image.height) {
            if (ignoreMiddle && y in image.height / 3..image.height * 2 / 3) continue
            image.getPixels(row, 0, row.size, 0, y, row.size, 1)
            reference.getPixels(baseline, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices) {
                val a = row[x]
                val b = baseline[x]
                if (kotlin.math.abs(Color.red(a) - Color.red(b)) +
                    kotlin.math.abs(Color.green(a) - Color.green(b)) +
                    kotlin.math.abs(Color.blue(a) - Color.blue(b)) > 80
                ) {
                    if (y > image.height / 2) lower++ else upper++
                }
            }
        }
        return lower to upper
    }

    private fun captionPixels(image: Bitmap): Int =
        (0 until image.height).sumOf { y ->
            (0 until image.width).count { x ->
                val rgb = image.getPixel(x, y)
                Color.red(rgb) in 155..195 && Color.green(rgb) in 14..57 && Color.blue(rgb) > 214
            }
        }

    private fun topLightPixels(image: Bitmap): Int =
        (8..25).sumOf { y ->
            (0 until image.width).count { x ->
                val rgb = image.getPixel(x, y)
                maxOf(Color.red(rgb), Color.green(rgb), Color.blue(rgb)) > 60
            }
        }
}
