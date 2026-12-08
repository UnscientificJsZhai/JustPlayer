package com.unscientificjszhai.justplayer.player.engine

import android.content.Intent
import android.graphics.Color
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.net.toUri
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import kotlin.time.Duration.Companion.milliseconds

/** 验证熄屏挂起恢复、纯音频切回重绑表面、局域网暂停逐帧及直出缩放呈现。 */
class BackgroundAudioPlaybackTest {
    /** 模拟默认熄屏策略停止视频输出和销毁双表面，唤醒后在新表面显示原位置的暂停画面。 */
    @Test
    fun suspendingVideoForScreenOff_restoresPausedPositionAndPicture() {
        val env = PlaybackTestEnvironment()
        val sample = TestMediaAssets.copyTo(TestMediaAssets.CYAN_CFR30_12S, env.context.cacheDir, "screen-off-resume.mp4")
        val source =
            MediaSource.LocalVideo(
                mediaKey = "test://asset/screen-off-resume",
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
                playbackUri = sample.toUri().toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = 12_000L,
            )
        try {
            val hostIntent = Intent(env.context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_HOST_ONLY, true)
            ActivityScenario.launch<PlayerActivity>(hostIntent).use { activity ->
                lateinit var engine: ExoFfmpegPlayerEngine
                lateinit var video: SurfaceView
                lateinit var subtitles: SurfaceView
                activity.onActivity { host ->
                    host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val root = FrameLayout(host)
                    video = SurfaceView(host)
                    subtitles = SurfaceView(host)
                    root.addView(video, FrameLayout.LayoutParams(640, 384, Gravity.CENTER))
                    root.addView(subtitles, FrameLayout.LayoutParams(640, 384, Gravity.CENTER))
                    host.setContentView(root)
                    engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                    engine.attach(video, subtitles)
                }
                try {
                    runBlocking {
                        withContext(Dispatchers.Main) { engine.open(source, AppSettings()) }
                        withTimeout(15_000.milliseconds) {
                            engine.state.first { it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) >= 1_300L }
                        }
                        withContext(Dispatchers.Main) {
                            engine.setVideoOutputSuspended(true)
                            video.visibility = View.GONE
                            subtitles.visibility = View.GONE
                        }
                        val paused = engine.state.value
                        assertEquals(PlaybackStatus.PAUSED, paused.status)
                        withTimeout(5_000.milliseconds) {
                            while (withContext(Dispatchers.Main) { video.holder.surface.isValid }) delay(25.milliseconds)
                        }
                        withContext(Dispatchers.Main) {
                            engine.setVideoOutputSuspended(false)
                            video.visibility = View.VISIBLE
                            subtitles.visibility = View.VISIBLE
                        }
                        var restoredSample = VideoAreaSample(0f, 0, 0, 0)
                        val deadline = SystemClock.elapsedRealtime() + 12_000L
                        while (SystemClock.elapsedRealtime() < deadline) {
                            if (isVideoReadyForSampling(video)) {
                                restoredSample = sampleVideoArea(video)
                                if (restoredSample.avgBlue > 100 && restoredSample.avgBlue > restoredSample.avgRed + 60) break
                            }
                            delay(80.milliseconds)
                        }
                        assertTrue(
                            "熄屏恢复后未呈现预期青蓝色暂停画面：litRatio=${restoredSample.litRatio}, " +
                                "rgb=(${restoredSample.avgRed},${restoredSample.avgGreen},${restoredSample.avgBlue}), " +
                                "state=${engine.state.value}",
                            restoredSample.avgBlue > 100 && restoredSample.avgBlue > restoredSample.avgRed + 60,
                        )
                        val restored = engine.state.value
                        assertEquals(PlaybackStatus.PAUSED, restored.status)
                        assertEquals(paused.positionMs.toDouble(), restored.positionMs.toDouble(), 250.0)
                    }
                } finally {
                    activity.onActivity { engine.close() }
                }
            }
        } finally {
            sample.delete()
        }
    }

    /** 切入纯音频并销毁双表面后继续推进音频，在表面仍无效时抢先重绑再触发重建，确认恢复为非黑亮色视频画面。 */
    @Test
    fun returningFromAudioOnlyAfterSurfaceDestroyed_restoresNonBlackVideoFrames() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sampleFile = TestMediaAssets.copyTo(TestMediaAssets.CYAN_CFR30_12S, context.cacheDir, "audio-only-resume.mp4")
        val source =
            MediaSource.LocalVideo(
                mediaKey = "test://asset/audio-only-resume",
                displayName = sampleFile.name,
                signature = ContentSignature(sampleFile.length(), sampleFile.lastModified()),
                playbackUri = sampleFile.toUri().toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = 12_000L,
            )
        val noRemote =
            object : LanFileBrowserRepository {
                override suspend fun list(
                    serverId: String,
                    relativePath: String,
                ): List<LanRemoteNode> = emptyList()

                override suspend fun open(
                    serverId: String,
                    file: LanRemoteNode,
                ): RandomAccessRemoteStream = error("本地测试未使用共享")
            }
        try {
            val hostIntent = Intent(context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_HOST_ONLY, true)
            ActivityScenario.launch<PlayerActivity>(hostIntent).use { activity ->
                lateinit var engine: ExoFfmpegPlayerEngine
                lateinit var video: SurfaceView
                lateinit var subtitles: SurfaceView
                activity.onActivity { host ->
                    host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val root = FrameLayout(host)
                    video = SurfaceView(host)
                    subtitles = SurfaceView(host)
                    val params = FrameLayout.LayoutParams(640, 384, Gravity.CENTER)
                    root.addView(video, params)
                    root.addView(subtitles, params)
                    host.setContentView(root)
                    engine = ExoFfmpegPlayerEngine(context, Dispatchers.IO, noRemote)
                    engine.attach(video, subtitles)
                }
                try {
                    runBlocking {
                        withContext(Dispatchers.Main) { engine.open(source, AppSettings()) }
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) > 150
                            }
                        }
                        var initialLitRatio = 0f
                        withTimeout(8_000.milliseconds) {
                            while (!withContext(Dispatchers.Main) { video.holder.surface.isValid } || initialLitRatio < 0.5f) {
                                if (isVideoReadyForSampling(video)) {
                                    initialLitRatio = sampleVideoArea(video).litRatio
                                }
                                delay(50.milliseconds)
                            }
                        }

                        withContext(Dispatchers.Main) {
                            engine.setAudioOnly(true)
                            video.visibility = View.GONE
                            subtitles.visibility = View.GONE
                        }
                        withTimeout(5_000.milliseconds) {
                            while (withContext(Dispatchers.Main) { video.holder.surface.isValid }) {
                                delay(25.milliseconds)
                            }
                        }
                        val beforeAudioMs = engine.state.value.confirmedPositionMs ?: 0L
                        val afterAudioState =
                            withTimeout(10_000.milliseconds) {
                                engine.state.first { (it.confirmedPositionMs ?: 0L) >= beforeAudioMs + 300 }
                            }
                        val audioTime = checkNotNull(afterAudioState.confirmedPositionMs)

                        // 模拟 ON_START 先于 Surface 重建到达，然后才恢复可见触发异步 surfaceCreated。
                        withContext(Dispatchers.Main) {
                            engine.setAudioOnly(false)
                            engine.attach(video, subtitles)
                            video.visibility = View.VISIBLE
                            subtitles.visibility = View.VISIBLE
                        }

                        var restored = VideoAreaSample(0f, 0, 0, 0)
                        val deadline = SystemClock.elapsedRealtime() + 8_000L
                        while (SystemClock.elapsedRealtime() < deadline) {
                            if (isVideoReadyForSampling(video)) {
                                restored = sampleVideoArea(video)
                                if (restored.litRatio > 0.5f && (engine.state.value.confirmedPositionMs ?: 0L) > audioTime) {
                                    break
                                }
                            }
                            delay(80.milliseconds)
                        }
                        assertTrue(
                            "后台音频返回后画面未恢复非黑输出：litRatio=${restored.litRatio}, " +
                                "rgb=(${restored.avgRed},${restored.avgGreen},${restored.avgBlue}), " +
                                "confirmed=${engine.state.value.confirmedPositionMs} vs $audioTime",
                            restored.litRatio > 0.5f && (engine.state.value.confirmedPositionMs ?: 0L) > audioTime,
                        )
                    }
                } finally {
                    activity.onActivity { engine.close() }
                }
            }
        } finally {
            sampleFile.delete()
        }
    }

    /** 在带首包延迟的局域网回环流上以 1000 毫秒暂停起播并开启快速定位与跳帧，验证首次步进精确前进至第 31 帧而非第 1 帧。 */
    @Test
    fun lanLoopback_openPausedAt1000ms_firstForwardStepReachesFrame31() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sampleFile = TestMediaAssets.copyTo(TestMediaAssets.CYAN_CFR30_12S, context.cacheDir, "lan-paused-open.mp4")
        val remote =
            object : LanFileBrowserRepository {
                override suspend fun list(
                    serverId: String,
                    relativePath: String,
                ): List<LanRemoteNode> = emptyList()

                override suspend fun open(
                    serverId: String,
                    file: LanRemoteNode,
                ): RandomAccessRemoteStream =
                    object : RandomAccessRemoteStream {
                        override val totalLengthBytes = sampleFile.length()
                        override val isExactSeekSupported = true

                        override fun openAt(byteOffset: Long): InputStream {
                            val stream = FileInputStream(sampleFile).apply { channel.position(byteOffset) }
                            return object : FilterInputStream(stream) {
                                private var delayed = false

                                private fun delayOnce() {
                                    if (!delayed) {
                                        delayed = true
                                        Thread.sleep(15)
                                    }
                                }

                                override fun read(): Int {
                                    delayOnce()
                                    return super.read()
                                }

                                override fun read(
                                    buffer: ByteArray,
                                    offset: Int,
                                    count: Int,
                                ): Int {
                                    delayOnce()
                                    return super.read(buffer, offset, count)
                                }
                            }
                        }
                    }
            }
        val lanSource =
            MediaSource.LanVideo(
                serverId = "loopback-fixture",
                relativePath = sampleFile.name,
                displayName = sampleFile.name,
                signature = ContentSignature(sampleFile.length(), sampleFile.lastModified()),
            )
        try {
            val hostIntent = Intent(context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_HOST_ONLY, true)
            ActivityScenario.launch<PlayerActivity>(hostIntent).use { activity ->
                lateinit var engine: ExoFfmpegPlayerEngine
                lateinit var video: SurfaceView
                activity.onActivity { host ->
                    host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val root = FrameLayout(host)
                    video = SurfaceView(host)
                    val subtitles = SurfaceView(host)
                    val params = FrameLayout.LayoutParams(640, 384, Gravity.CENTER)
                    root.addView(video, params)
                    root.addView(subtitles, params)
                    host.setContentView(root)
                    engine = ExoFfmpegPlayerEngine(context, Dispatchers.IO, remote)
                    engine.attach(video, subtitles)
                }
                try {
                    runBlocking {
                        val settings =
                            AppSettings(
                                playback = PlaybackSettings(fastSeekEnabled = true),
                                advanced = AdvancedPlaybackSettings(frameSkipEnabled = true),
                            )
                        withContext(Dispatchers.Main) {
                            engine.open(lanSource, settings, positionMs = 1_000L, startPaused = true)
                        }
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.seekable && it.status == PlaybackStatus.PAUSED && it.durationMs > 0
                            }
                        }

                        val result = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
                        assertTrue("期望步进成功，实际返回 $result", result is FrameStepResult.Success)
                        val success = result as FrameStepResult.Success
                        assertTrue(
                            "期望第 31 帧时间戳落在 1020000..1050000 µs，实际为 ${success.presentedPtsUs}",
                            success.presentedPtsUs in 1_020_000L..1_050_000L,
                        )

                        var sample = VideoAreaSample(0f, 0, 0, 0)
                        val deadline = SystemClock.elapsedRealtime() + 4_000L
                        while (SystemClock.elapsedRealtime() < deadline) {
                            if (isVideoReadyForSampling(video)) {
                                sample = sampleVideoArea(video)
                                if (sample.avgBlue > sample.avgRed + 60 && sample.avgBlue > 100) break
                            }
                            delay(50.milliseconds)
                        }
                        assertTrue(
                            "第 31 帧应呈现亮青蓝色画面，实际 rgb=(${sample.avgRed},${sample.avgGreen},${sample.avgBlue})",
                            sample.avgBlue > sample.avgRed + 60 && sample.avgBlue > 100,
                        )
                    }
                } finally {
                    activity.onActivity { engine.close() }
                }
            }
        } finally {
            sampleFile.delete()
        }
    }

    /**
     * 在较窄视口下以 Android Surface 直出模式播放 1280×720 外红内白测试样片，
     * 验证 `SurfaceControl.Transaction.setGeometry` 按完整缓冲区源区域缩放到目标矩形，视口中央呈现亮白而非左上红角。
     */
    @Test
    fun directSurfaceRenderer_scalesHighResFrameSoCenterShowsCenterPattern() {
        val env = PlaybackTestEnvironment()
        val sample =
            TestMediaAssets.copyTo(
                TestMediaAssets.CENTER_WHITE_ON_RED_720P,
                env.context.cacheDir,
                "direct-scale-center-white.mp4",
            )
        val source =
            MediaSource.LocalVideo(
                mediaKey = "test://asset/direct-scale-center-white",
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
                playbackUri = sample.toUri().toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = 2_000L,
            )
        val settings =
            AppSettings(
                advanced = AdvancedPlaybackSettings(videoRenderer = VideoRendererOption.ANDROID_SURFACE),
            )
        try {
            val hostIntent = Intent(env.context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_HOST_ONLY, true)
            ActivityScenario.launch<PlayerActivity>(hostIntent).use { activity ->
                lateinit var engine: ExoFfmpegPlayerEngine
                lateinit var video: SurfaceView
                activity.onActivity { host ->
                    host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val root = FrameLayout(host)
                    video = SurfaceView(host)
                    val subtitles = SurfaceView(host)
                    // 使用小于视频原始 1280×720 分辨率的 320×180 视口，缺失 sourceCrop 时中心会落入左上纯红区。
                    root.addView(video, FrameLayout.LayoutParams(320, 180, Gravity.CENTER))
                    root.addView(subtitles, FrameLayout.LayoutParams(320, 180, Gravity.CENTER))
                    host.setContentView(root)
                    engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                    engine.attach(video, subtitles)
                }
                try {
                    runBlocking {
                        withContext(Dispatchers.Main) { engine.open(source, settings) }
                        withTimeout(15_000.milliseconds) {
                            engine.state.first { it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) > 150L }
                        }
                        var center = VideoAreaSample(0f, 0, 0, 0)
                        val deadline = SystemClock.elapsedRealtime() + 8_000L
                        while (SystemClock.elapsedRealtime() < deadline) {
                            if (isVideoReadyForSampling(video)) {
                                center = sampleVideoArea(video)
                                if (center.avgRed > 160 && center.avgGreen > 160 && center.avgBlue > 160) break
                            }
                            delay(60.milliseconds)
                        }
                        assertTrue(
                            "Android Surface 直出缩放后中心应为亮白而非左上纯红，实际 rgb=(${center.avgRed},${center.avgGreen},${center.avgBlue})",
                            center.avgRed > 160 && center.avgGreen > 160 && center.avgBlue > 160,
                        )
                    }
                } finally {
                    activity.onActivity { engine.close() }
                }
            }
        } finally {
            sample.delete()
        }
    }

    /**
     * 记录视频显示区域中心采样统计信息。
     *
     * @property litRatio RGB 最大分量大于 80 的非黑像素占比。
     * @property avgRed 采样区域平均红色分量。
     * @property avgGreen 采样区域平均绿色分量。
     * @property avgBlue 采样区域平均蓝色分量。
     */
    private data class VideoAreaSample(
        val litRatio: Float,
        val avgRed: Int,
        val avgGreen: Int,
        val avgBlue: Int,
    )

    private suspend fun isVideoReadyForSampling(video: SurfaceView): Boolean =
        withContext(Dispatchers.Main) { video.holder.surface.isValid && video.width > 0 && video.height > 0 }

    private suspend fun sampleVideoArea(video: SurfaceView): VideoAreaSample {
        val point = IntArray(2)
        val size = IntArray(2)
        withContext(Dispatchers.Main) {
            video.getLocationOnScreen(point)
            size[0] = video.width
            size[1] = video.height
        }
        val screenshot =
            InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
                ?: return VideoAreaSample(0f, 0, 0, 0)
        return try {
            val left = (point[0] + size[0] * 3 / 8).coerceIn(0, screenshot.width - 1)
            val top = (point[1] + size[1] * 3 / 8).coerceIn(0, screenshot.height - 1)
            val right = (point[0] + size[0] * 5 / 8).coerceIn(left + 1, screenshot.width)
            val bottom = (point[1] + size[1] * 5 / 8).coerceIn(top + 1, screenshot.height)
            val stepX = ((right - left) / 16).coerceAtLeast(1)
            val stepY = ((bottom - top) / 16).coerceAtLeast(1)
            var total = 0
            var lit = 0
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            var y = top
            while (y < bottom) {
                var x = left
                while (x < right) {
                    val pixel = screenshot.getPixel(x, y)
                    val r = Color.red(pixel)
                    val g = Color.green(pixel)
                    val b = Color.blue(pixel)
                    total++
                    if (maxOf(r, g, b) > 80) lit++
                    sumR += r
                    sumG += g
                    sumB += b
                    x += stepX
                }
                y += stepY
            }
            if (total == 0) {
                VideoAreaSample(0f, 0, 0, 0)
            } else {
                VideoAreaSample(
                    litRatio = lit.toFloat() / total,
                    avgRed = (sumR / total).toInt(),
                    avgGreen = (sumG / total).toInt(),
                    avgBlue = (sumB / total).toInt(),
                )
            }
        } finally {
            screenshot.recycle()
        }
    }
}
