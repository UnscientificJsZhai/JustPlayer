package com.unscientificjszhai.justplayer.player.engine

import android.content.Intent
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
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
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.time.Duration.Companion.milliseconds

/** 验证前台起播等待视频输出，而纯音频模式能继续播放下一项并在重绑表面和局域网逐帧场景保持正常呈现。 */
class BackgroundAudioPlaybackTest {
    /** 模拟默认熄屏策略停止视频输出和销毁双表面，唤醒后在新表面显示原位置的暂停画面。 */
    @Test
    fun suspendingVideoForScreenOff_restoresPausedPositionAndPicture() {
        val env = PlaybackTestEnvironment()
        val sample = SyntheticMp4Fixture.create(env.context.cacheDir, "screen-off-resume.mp4")
        val source =
            MediaSource.LocalVideo(
                mediaKey = "test://synthetic/screen-off-resume",
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
                playbackUri = sample.toUri().toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = 6_000L,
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
                        withTimeout(12_000.milliseconds) {
                            while (true) {
                                if (withContext(Dispatchers.Main) { video.holder.surface.isValid }) {
                                    val restored = sampleVideoArea(video)
                                    if (restored.avgBlue > 100 && restored.avgBlue > restored.avgRed + 60) break
                                }
                                delay(80.milliseconds)
                            }
                        }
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

    /** 打开未绑定画面的样片，确认绑定后才开始推进；切到纯音频模式打开下一项，检查音轨和进度，恢复视频后时间继续推进。 */
    @Test
    fun nextItemOpensWithAudioWhileForegroundStartupWaitsForVideo() {
        val env = PlaybackTestEnvironment()
        assumeTrue(env.args.containsKey("matrix"))
        val first = runBlocking { env.source("local/frame_step_cfr_gop30.mp4") }
        val next = runBlocking { env.source("local/h264_1080p_multi_audio.mp4") }
        val hostIntent = Intent(env.context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_HOST_ONLY, true)
        ActivityScenario.launch<PlayerActivity>(hostIntent).use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            lateinit var video: SurfaceView
            lateinit var subtitles: SurfaceView
            activity.onActivity { host ->
                val root = FrameLayout(host)
                video = SurfaceView(host)
                subtitles = SurfaceView(host)
                root.addView(video)
                root.addView(subtitles)
                host.setContentView(root)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) { engine.open(first, AppSettings()) }
                    delay(300.milliseconds)
                    assertEquals(PlaybackStatus.OPENING, engine.state.value.status)
                    withContext(Dispatchers.Main) { engine.attach(video, subtitles) }
                    withTimeout(15_000.milliseconds) { engine.state.first { (it.confirmedPositionMs ?: 0L) > 0 } }
                    withContext(Dispatchers.Main) {
                        engine.setAudioOnly(true)
                        engine.open(next, AppSettings())
                    }
                    val audio =
                        withTimeout(15_000.milliseconds) {
                            engine.state.first { it.audioTracks.size >= 2 && (it.confirmedPositionMs ?: 0L) > 0 }
                        }
                    withContext(Dispatchers.Main) {
                        engine.setAudioOnly(false)
                        engine.attach(video, subtitles)
                    }
                    val audioTime = checkNotNull(audio.confirmedPositionMs)
                    withTimeout(15_000.milliseconds) {
                        engine.state.first { it.videoWidth > 0 && (it.confirmedPositionMs ?: 0L) > audioTime }
                    }
                }
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    /** 切入纯音频并销毁双表面后继续推进音频，在表面仍无效时抢先重绑再触发重建，确认恢复为非黑亮色视频画面。 */
    @Test
    fun returningFromAudioOnlyAfterSurfaceDestroyed_restoresNonBlackVideoFrames() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sampleFile = SyntheticMp4Fixture.create(context.cacheDir, "audio-only-resume.mp4")
        val source =
            MediaSource.LocalVideo(
                mediaKey = "test://synthetic/audio-only-resume",
                displayName = sampleFile.name,
                signature = ContentSignature(sampleFile.length(), sampleFile.lastModified()),
                playbackUri = sampleFile.toUri().toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = 6_000L,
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
                                if (initialLitRatio < 0.5f) delay(50.milliseconds)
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

    /** 在热态局域网回环流上以 1000 毫秒暂停起播并开启快速定位与跳帧，验证首次步进精确前进至第 31 帧而非第 1 帧。 */
    @Test
    fun warmedLanLoopback_openPausedAt1000ms_firstForwardStepReachesFrame31() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sampleFile = SyntheticMp4Fixture.create(context.cacheDir, "lan-paused-open.mp4")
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
                            val stream = sampleFile.inputStream()
                            var remaining = byteOffset
                            while (remaining > 0) {
                                val skipped = stream.skip(remaining)
                                if (skipped <= 0) {
                                    if (stream.read() < 0) break
                                    remaining--
                                } else {
                                    remaining -= skipped
                                }
                            }
                            return object : FilterInputStream(stream) {
                                private var delayed = false

                                override fun read(
                                    buffer: ByteArray,
                                    offset: Int,
                                    count: Int,
                                ): Int {
                                    if (!delayed) {
                                        delayed = true
                                        Thread.sleep(15)
                                    }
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
                        // 先正常打开播放一次预热进程内原生库与回环桥接线程。
                        withContext(Dispatchers.Main) { engine.open(lanSource, AppSettings()) }
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.status == PlaybackStatus.PLAYING && it.seekable && (it.confirmedPositionMs ?: 0L) > 500
                            }
                        }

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
     * 在较窄视口下以 Android Surface 直出模式播放 640×384 外红内白测试样片，
     * 验证 `SurfaceControl.Transaction.setGeometry` 按完整缓冲区源区域缩放到目标矩形，视口中央呈现亮白而非左上红角。
     */
    @Test
    fun directSurfaceRenderer_scalesHighResFrameSoCenterShowsCenterPattern() {
        val env = PlaybackTestEnvironment()
        val sample = SyntheticMp4Fixture.createCenterWhiteOnRed(env.context.cacheDir, "direct-scale-center-white.mp4")
        val source =
            MediaSource.LocalVideo(
                mediaKey = "test://synthetic/direct-scale-center-white",
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
                playbackUri = sample.toUri().toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = 3_000L,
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
                    // 使用小于视频原始 640×384 分辨率的 320×192 视口，缺失 sourceCrop 时中心会落入左上纯红区。
                    root.addView(video, FrameLayout.LayoutParams(320, 192, Gravity.CENTER))
                    root.addView(subtitles, FrameLayout.LayoutParams(320, 192, Gravity.CENTER))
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

    /** 模拟锁屏挂起后直接调用 `play()`（不先显式解除挂起），验证视频轨与输出表面自动恢复为非黑亮色画面并推进进度。 */
    @Test
    fun playingWhileVideoOutputSuspended_restoresNonBlackVideoFrames() {
        val env = PlaybackTestEnvironment()
        val sample = SyntheticMp4Fixture.create(env.context.cacheDir, "suspended-play-restore.mp4")
        val source =
            MediaSource.LocalVideo(
                mediaKey = "test://synthetic/suspended-play-restore",
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
                playbackUri = sample.toUri().toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = 6_000L,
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
                            engine.state.first { it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) >= 1_200L }
                        }
                        withContext(Dispatchers.Main) {
                            engine.setVideoOutputSuspended(true)
                            video.visibility = View.GONE
                            subtitles.visibility = View.GONE
                        }
                        withTimeout(5_000.milliseconds) {
                            while (withContext(Dispatchers.Main) { video.holder.surface.isValid }) delay(25.milliseconds)
                        }
                        val pausedPos = engine.state.value.positionMs
                        withContext(Dispatchers.Main) {
                            video.visibility = View.VISIBLE
                            subtitles.visibility = View.VISIBLE
                            engine.play()
                        }
                        var restored = VideoAreaSample(0f, 0, 0, 0)
                        val deadline = SystemClock.elapsedRealtime() + 10_000L
                        while (SystemClock.elapsedRealtime() < deadline) {
                            if (isVideoReadyForSampling(video)) {
                                restored = sampleVideoArea(video)
                                val confirmed = engine.state.value.confirmedPositionMs ?: 0L
                                if (restored.litRatio > 0.5f && confirmed > pausedPos + 200L) break
                            }
                            delay(80.milliseconds)
                        }
                        val finalConfirmed = engine.state.value.confirmedPositionMs ?: 0L
                        assertTrue(
                            "挂起态直接点播放应恢复亮色画面且推进进度：litRatio=${restored.litRatio}, confirmed=$finalConfirmed vs $pausedPos",
                            restored.litRatio > 0.5f && finalConfirmed > pausedPos + 200L,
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
        val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        return try {
            val left = (point[0] + size[0] / 4).coerceIn(0, screenshot.width - 1)
            val top = (point[1] + size[1] / 4).coerceIn(0, screenshot.height - 1)
            val right = (point[0] + size[0] * 3 / 4).coerceIn(left + 1, screenshot.width)
            val bottom = (point[1] + size[1] * 3 / 4).coerceIn(top + 1, screenshot.height)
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

    /** 使用系统编解码器与封装器在缓存目录动态生成带颜色分段的自包含 MP4 样片。 */
    private object SyntheticMp4Fixture {
        private const val WIDTH = 320
        private const val HEIGHT = 192
        private const val FPS = 30
        private const val TOTAL_FRAMES = 180
        private const val SAMPLE_RATE = 44_100
        private const val DURATION_SECONDS = 6

        /**
         * 保存单个编码后的媒体样本数据包与呈现时间戳，便于双轨分别编码后再写入封装器。
         *
         * @property data 编码后的负载字节。
         * @property info 样本时间戳与关键帧标志信息。
         */
        private class EncodedSample(
            val data: ByteArray,
            val info: MediaCodec.BufferInfo,
        )

        /**
         * 持有一条已完成编码轨道的格式与样本列表。
         *
         * @property format 编码器输出的最终媒体格式。
         * @property samples 按输出顺序收集的数据包列表。
         */
        private class EncodedTrack(
            val format: MediaFormat,
            val samples: List<EncodedSample>,
        )

        /**
         * 生成包含红（0..29 帧）、绿（第 30 帧关键帧）和青蓝（31..179 帧）的 H.264 + AAC 样片文件。
         *
         * @param cacheDir 测试可写的缓存目录。
         * @param fileName 目标 MP4 文件名。
         * @return 写入完成的临时 MP4 文件。
         */
        fun create(
            cacheDir: File,
            fileName: String,
        ): File {
            val output = File(cacheDir, fileName).apply { delete() }
            val video = encodeVideo()
            val audio = encodeAudio()
            val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val videoTrack = muxer.addTrack(video.format)
                val audioTrack = muxer.addTrack(audio.format)
                muxer.start()
                writeTrack(muxer, videoTrack, video.samples)
                writeTrack(muxer, audioTrack, audio.samples)
                muxer.stop()
            } finally {
                muxer.release()
            }
            return output
        }

        /**
         * 生成 640×384 外围纯红、中央亮白矩形的 H.264 MP4 样片，用于验证高分辨率缩放到小视口时不裁切偏角。
         *
         * @param cacheDir 测试可写的缓存目录。
         * @param fileName 目标 MP4 文件名。
         * @return 写入完成的临时 MP4 文件。
         */
        fun createCenterWhiteOnRed(
            cacheDir: File,
            fileName: String,
        ): File {
            val output = File(cacheDir, fileName).apply { delete() }
            val video = encodeCenterWhiteOnRedVideo(width = 640, height = 384, frameCount = 90)
            val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val videoTrack = muxer.addTrack(video.format)
                muxer.start()
                writeTrack(muxer, videoTrack, video.samples)
                muxer.stop()
            } finally {
                muxer.release()
            }
            return output
        }

        private fun encodeCenterWhiteOnRedVideo(
            width: Int,
            height: Int,
            frameCount: Int,
        ): EncodedTrack {
            val format =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                    setInteger(MediaFormat.KEY_BIT_RATE, 1_200_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val samples = mutableListOf<EncodedSample>()
            var outputFormat: MediaFormat? = null
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var frameIndex = 0
                var inputDone = false
                var outputDone = false
                while (!outputDone) {
                    val inIndex = if (inputDone) -1 else codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        if (frameIndex >= frameCount) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val size = fillCenterWhiteOnRedInput(codec, inIndex, width, height)
                            codec.queueInputBuffer(inIndex, 0, size, frameIndex * 1_000_000L / FPS, 0)
                            frameIndex++
                        }
                    }
                    val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        outputFormat = codec.outputFormat
                    } else if (outIndex >= 0) {
                        codec.copyFixtureSample(
                            outIndex,
                            info,
                        )?.let { (bytes, sampleInfo) -> samples += EncodedSample(bytes, sampleInfo) }
                        codec.releaseOutputBuffer(outIndex, false)
                        outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
            } finally {
                codec.stop()
                codec.release()
            }
            return EncodedTrack(checkNotNull(outputFormat), samples)
        }

        private fun fillCenterWhiteOnRedInput(
            codec: MediaCodec,
            index: Int,
            width: Int,
            height: Int,
        ): Int {
            val whiteLeft = width / 4
            val whiteRight = width * 3 / 4
            val whiteTop = height / 4
            val whiteBottom = height * 3 / 4
            val image = codec.getInputImage(index)
            image?.use { img ->
                val planes = img.planes
                val lumaRect = PatternRect(whiteLeft, whiteRight, whiteTop, whiteBottom, 76, 235)
                val chromaU = PatternRect(whiteLeft / 2, whiteRight / 2, whiteTop / 2, whiteBottom / 2, 85, 128)
                val chromaV = PatternRect(whiteLeft / 2, whiteRight / 2, whiteTop / 2, whiteBottom / 2, 255, 128)
                fillPatternPlane(planes[0].buffer, width, height, planes[0].rowStride, planes[0].pixelStride, lumaRect)
                fillPatternPlane(planes[1].buffer, width / 2, height / 2, planes[1].rowStride, planes[1].pixelStride, chromaU)
                fillPatternPlane(planes[2].buffer, width / 2, height / 2, planes[2].rowStride, planes[2].pixelStride, chromaV)
                return width * height * 3 / 2
            }
            val buf = checkNotNull(codec.getInputBuffer(index))
            buf.clear()
            for (y in 0 until height) {
                val inY = y in whiteTop until whiteBottom
                for (x in 0 until width) {
                    buf.put((if (inY && x in whiteLeft until whiteRight) 235 else 76).toByte())
                }
            }
            for (y in 0 until height / 2) {
                val inY = y in (whiteTop / 2) until (whiteBottom / 2)
                for (x in 0 until width / 2) {
                    buf.put((if (inY && x in (whiteLeft / 2) until (whiteRight / 2)) 128 else 85).toByte())
                }
            }
            for (y in 0 until height / 2) {
                val inY = y in (whiteTop / 2) until (whiteBottom / 2)
                for (x in 0 until width / 2) {
                    buf.put((if (inY && x in (whiteLeft / 2) until (whiteRight / 2)) 128 else 255).toByte())
                }
            }
            return width * height * 3 / 2
        }

        /**
         * 描述测试视频平面上的内外双色矩形填充参数。
         *
         * @property left 内部矩形左边界像素坐标（含）。
         * @property right 内部矩形右边界像素坐标（不含）。
         * @property top 内部矩形上边界像素坐标（含）。
         * @property bottom 内部矩形下边界像素坐标（不含）。
         * @property outerValue 外部区域填充值。
         * @property innerValue 内部矩形填充值。
         */
        private data class PatternRect(
            val left: Int,
            val right: Int,
            val top: Int,
            val bottom: Int,
            val outerValue: Int,
            val innerValue: Int,
        )

        private fun fillPatternPlane(
            buffer: ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
            rect: PatternRect,
        ) {
            val outer = rect.outerValue.toByte()
            val inner = rect.innerValue.toByte()
            for (row in 0 until height) {
                val rowBase = row * rowStride
                val inRow = row in rect.top until rect.bottom
                for (col in 0 until width) {
                    val value = if (inRow && col in rect.left until rect.right) inner else outer
                    buffer.put(rowBase + col * pixelStride, value)
                }
            }
        }

        private fun writeTrack(
            muxer: MediaMuxer,
            trackIndex: Int,
            samples: List<EncodedSample>,
        ) {
            for (sample in samples) {
                muxer.writeSampleData(trackIndex, ByteBuffer.wrap(sample.data), sample.info)
            }
        }

        private fun encodeVideo(): EncodedTrack {
            val format =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                    setInteger(MediaFormat.KEY_BIT_RATE, 600_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val samples = mutableListOf<EncodedSample>()
            var outputFormat: MediaFormat? = null
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var frameIndex = 0
                var inputDone = false
                var outputDone = false
                while (!outputDone) {
                    val inIndex = if (inputDone) -1 else codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        if (frameIndex >= TOTAL_FRAMES) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            queueColoredVideoFrame(codec, inIndex, frameIndex)
                            frameIndex++
                        }
                    }
                    val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        outputFormat = codec.outputFormat
                    } else if (outIndex >= 0) {
                        codec.copyFixtureSample(
                            outIndex,
                            info,
                        )?.let { (bytes, sampleInfo) -> samples += EncodedSample(bytes, sampleInfo) }
                        codec.releaseOutputBuffer(outIndex, false)
                        outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
            } finally {
                codec.stop()
                codec.release()
            }
            return EncodedTrack(checkNotNull(outputFormat), samples)
        }

        private fun queueColoredVideoFrame(codec: MediaCodec, index: Int, frameIndex: Int) {
            val (yVal, uVal, vVal) = frameYuvColor(frameIndex)
            if (frameIndex == 30) {
                codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            }
            val size = fillVideoInput(codec, index, yVal, uVal, vVal)
            val ptsUs = frameIndex * 1_000_000L / FPS
            codec.queueInputBuffer(index, 0, size, ptsUs, 0)
        }

        private fun frameYuvColor(frameIndex: Int): Triple<Int, Int, Int> =
            when {
                frameIndex < 30 -> Triple(76, 85, 255)

                // 亮红
                frameIndex == 30 -> Triple(150, 44, 21)

                // 亮绿
                else -> Triple(110, 215, 40) // 亮青蓝
            }

        private fun fillVideoInput(
            codec: MediaCodec,
            index: Int,
            yVal: Int,
            uVal: Int,
            vVal: Int,
        ): Int {
            val image = codec.getInputImage(index)
            image?.use { image ->
                val planes = image.planes
                fillPlane(planes[0].buffer, WIDTH, HEIGHT, planes[0].rowStride, planes[0].pixelStride, yVal.toByte())
                fillPlane(planes[1].buffer, WIDTH / 2, HEIGHT / 2, planes[1].rowStride, planes[1].pixelStride, uVal.toByte())
                fillPlane(planes[2].buffer, WIDTH / 2, HEIGHT / 2, planes[2].rowStride, planes[2].pixelStride, vVal.toByte())
                return WIDTH * HEIGHT * 3 / 2
            }
            val buf = checkNotNull(codec.getInputBuffer(index))
            buf.clear()
            val yBytes = WIDTH * HEIGHT
            val uvBytes = yBytes / 4
            val yRow = ByteArray(yBytes) { yVal.toByte() }
            val uRow = ByteArray(uvBytes) { uVal.toByte() }
            val vRow = ByteArray(uvBytes) { vVal.toByte() }
            buf.put(yRow)
            buf.put(uRow)
            buf.put(vRow)
            return yBytes + uvBytes * 2
        }

        private fun fillPlane(
            buffer: ByteBuffer,
            width: Int,
            height: Int,
            rowStride: Int,
            pixelStride: Int,
            value: Byte,
        ) {
            if (pixelStride == 1 && rowStride == width) {
                val block = ByteArray(width * height) { value }
                buffer.position(0)
                buffer.put(block)
                return
            }
            for (row in 0 until height) {
                val rowBase = row * rowStride
                for (col in 0 until width) {
                    buffer.put(rowBase + col * pixelStride, value)
                }
            }
        }

        private fun encodeAudio(): EncodedTrack {
            val format =
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val samples = mutableListOf<EncodedSample>()
            var outputFormat: MediaFormat? = null
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                val info = MediaCodec.BufferInfo()
                val totalSamples = SAMPLE_RATE * DURATION_SECONDS
                var sampleCursor = 0
                var inputDone = false
                var outputDone = false
                while (!outputDone) {
                    val inIndex = if (inputDone) -1 else codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        if (sampleCursor >= totalSamples) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val count = minOf(1024, totalSamples - sampleCursor)
                            codec.queueFixtureTone(inIndex, SAMPLE_RATE, sampleCursor, count)
                            sampleCursor += count
                        }
                    }
                    val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        outputFormat = codec.outputFormat
                    } else if (outIndex >= 0) {
                        codec.copyFixtureSample(
                            outIndex,
                            info,
                        )?.let { (bytes, sampleInfo) -> samples += EncodedSample(bytes, sampleInfo) }
                        codec.releaseOutputBuffer(outIndex, false)
                        outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    }
                }
            } finally {
                codec.stop()
                codec.release()
            }
            return EncodedTrack(checkNotNull(outputFormat), samples)
        }
    }
}
