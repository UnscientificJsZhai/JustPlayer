package com.unscientificjszhai.justplayer.player.engine

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import android.view.Gravity
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.MainActivity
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
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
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
                        engine.open(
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
                    delay(600.milliseconds)
                    val normal = takeFrame(video, evidence, "normal-caption")
                    android.util.Log.i("PausedOutputTest", "正常字幕 " + captionPixels(normal))
                    withContext(Dispatchers.Main) {
                        engine.pause()
                    }
                    withTimeout(12_000.milliseconds) { engine.state.first { it.status == PlaybackStatus.PAUSED } }
                    val stepped = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
                    assertTrue(stepped.toString(), stepped is FrameStepResult.Success)
                    engine.awaitPausedCaptionForTest()
                    delay(150.milliseconds)
                    val fit = takeFrame(video, evidence, "fit-caption")
                    val fitCaption = captionPixels(fit)
                    val fitTop = topLightPixels(fit)
                    val frameTime = (stepped as FrameStepResult.Success).presentedPtsUs
                    assertTrue("本次逐帧位置应在 ASS 字幕事件内，实际为 $frameTime µs", frameTime in 500_000L until 8_000_000L)
                    redrawSubtitleAt(engine, assId, frameTime, 490L)
                    delay(100.milliseconds)
                    val beforeCue = captionPixels(takeFrame(video, evidence, "before-cue"))
                    assertTrue("暂停时停在字幕开始前 10 毫秒，实际字幕像素 $beforeCue", beforeCue < 100)
                    withContext(Dispatchers.Main) {
                        engine.setSubtitleDelay(0)
                        engine.setSubtitleDelay(frameTime - 510_000L)
                    }
                    withTimeout(10_000.milliseconds) {
                        engine.awaitPausedCaptionForTest()
                        do {
                            delay(120.milliseconds)
                        } while (captionPixels(takeFrame(video, evidence, "after-cue")) < 600)
                    }
                    withContext(Dispatchers.Main) { engine.setSubtitleDelay(frameTime - 7_990_000L) }
                    withTimeout(10_000.milliseconds) {
                        engine.awaitPausedCaptionForTest()
                        do {
                            delay(120.milliseconds)
                        } while (captionPixels(takeFrame(video, evidence, "before-cue-end")) < 600)
                    }
                    redrawSubtitleAt(engine, assId, frameTime, 8010L)
                    delay(100.milliseconds)
                    val afterEnd = captionPixels(takeFrame(video, evidence, "after-cue-end"))
                    assertTrue("暂停时停在字幕结束后 10 毫秒，实际字幕像素 $afterEnd", afterEnd < 100)
                    withContext(Dispatchers.Main) { engine.setSubtitleDelay(0) }
                    withContext(Dispatchers.Main) { engine.setScale(VideoScaleMode.RATIO_4_3) }
                    delay(1600.milliseconds)
                    val wide = takeFrame(video, evidence, "four-three-caption")
                    val wideTop = topLightPixels(wide)
                    assertTrue("恢复字幕延迟并切换画幅后应有字幕", captionPixels(wide) > 600)
                    withContext(Dispatchers.Main) {
                        engine.setSubtitleDelay(0)
                        engine.selectSubtitle(null)
                    }
                    delay(800.milliseconds)
                    val off = takeFrame(video, evidence, "four-three-off")
                    val offCaption = captionPixels(off)
                    assertTrue("字幕色像素：开启 $fitCaption，关闭 $offCaption", fitCaption > offCaption + 600)
                    assertTrue("顶部视频像素：适配 $fitTop，4:3 $wideTop", wideTop > fitTop + 1000)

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
                    withContext(Dispatchers.Main) { engine.open(embedded, AppSettings(), positionMs = 1000) }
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
                        engine.selectSubtitle(english.id)
                        engine.pause()
                    }
                    withTimeout(12_000.milliseconds) { engine.state.first { it.status == PlaybackStatus.PAUSED } }
                    val advance = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
                    assertTrue(advance.toString(), advance is FrameStepResult.Success)
                    engine.awaitPausedCaptionForTest()
                    delay(150.milliseconds)
                    val on = takeFrame(video, evidence, "embedded-on")
                    withContext(Dispatchers.Main) { engine.selectSubtitle(null) }
                    delay(180.milliseconds)
                    val hidden = takeFrame(video, evidence, "embedded-off")
                    val (lower, upper) = changedPixels(on, hidden)
                    android.util.Log.i(
                        "PausedOutputTest",
                        "ASS $fitCaption/$offCaption；字幕前后 $beforeCue/$afterEnd；顶部 $fitTop/$wideTop；内置字幕像素下 $lower 上 $upper",
                    )
                    assertTrue("内置英文字幕开关像素差：下半 $lower，上半 $upper", lower > 200 && upper < 100)
                    val targetUs = (advance as FrameStepResult.Success).presentedPtsUs
                    assertTrue("第一条英文字幕基准帧 $targetUs µs", targetUs in 550_000L..4_450_000L)
                    for (cueMs in listOf(550L, 450L, 4450L, 4550L)) {
                        // 样片为 24 fps，边界各取 50 毫秒。每次回到同一帧，并等待原生字幕采样和提交完成。
                        withTimeout(16_000.milliseconds) {
                            redrawSubtitleAt(engine, english.id, targetUs, cueMs)
                            // step 已等待当前目标的字幕任务；跨两次系统合成取样，防止把换轨时短暂清空的图层当成无字幕。
                            val visible = cueMs in 500L until 4500L
                            repeat(2) {
                                delay(100.milliseconds)
                                val shot = takeFrame(video, evidence, "embedded-${cueMs}ms")
                                try {
                                    val (subtitle, background) = changedPixels(shot, hidden)
                                    val (unexpected, _) = changedPixels(shot, if (visible) on else hidden)
                                    android.util.Log.i("PausedOutputTest", "内置英文 ${cueMs}ms 第${it + 1}张：下 $subtitle 上 $background")
                                    assertTrue(
                                        "内置英文 ${cueMs}ms：下半 $subtitle，上半 $background，与期望字幕图相差 $unexpected 像素",
                                        background < 100 && unexpected < 100 && (if (visible) subtitle > 200 else subtitle < 100),
                                    )
                                } finally {
                                    shot.recycle()
                                }
                            }
                        }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
                testMedia?.let { env.context.contentResolver.delete(it, null, null) }
            }
        }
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

    private suspend fun takeFrame(
        view: SurfaceView,
        evidence: File,
        name: String,
    ): Bitmap {
        val xy = IntArray(2)
        withContext(Dispatchers.Main) { view.getLocationOnScreen(xy) }
        val full = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        return Bitmap.createBitmap(full, xy[0], xy[1], view.width, view.height).also { crop ->
            File(evidence, "$name.png").outputStream().use { crop.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun changedPixels(
        image: Bitmap,
        reference: Bitmap,
    ): Pair<Int, Int> {
        var lower = 0
        var upper = 0
        val row = IntArray(image.width)
        val baseline = IntArray(image.width)
        for (y in 0 until image.height) {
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
