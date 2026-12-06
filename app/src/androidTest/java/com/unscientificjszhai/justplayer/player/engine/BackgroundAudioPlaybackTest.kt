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
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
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
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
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
                lateinit var engine: VlcPlayerEngine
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
                    engine = VlcPlayerEngine(env.context, Dispatchers.IO, env.remote)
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
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: VlcPlayerEngine
            lateinit var video: SurfaceView
            lateinit var subtitles: SurfaceView
            activity.onActivity { host ->
                val root = FrameLayout(host)
                video = SurfaceView(host)
                subtitles = SurfaceView(host)
                root.addView(video)
                root.addView(subtitles)
                host.setContentView(root)
                engine = VlcPlayerEngine(env.context, Dispatchers.IO, env.remote)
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
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                lateinit var engine: VlcPlayerEngine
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
                    engine = VlcPlayerEngine(context, Dispatchers.IO, noRemote)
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
                                if (withContext(Dispatchers.Main) { video.holder.surface.isValid && video.width > 0 && video.height > 0 }) {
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
                            if (withContext(Dispatchers.Main) { video.holder.surface.isValid && video.width > 0 && video.height > 0 }) {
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
            ActivityScenario.launch(MainActivity::class.java).use { activity ->
                lateinit var engine: VlcPlayerEngine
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
                    engine = VlcPlayerEngine(context, Dispatchers.IO, remote)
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
                            if (withContext(Dispatchers.Main) { video.holder.surface.isValid && video.width > 0 && video.height > 0 }) {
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
                    if (!inputDone) {
                        val inIndex = codec.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            if (frameIndex >= TOTAL_FRAMES) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val (yVal, uVal, vVal) = frameYuvColor(frameIndex)
                                if (frameIndex == 30) {
                                    codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                                }
                                val size = fillVideoInput(codec, inIndex, yVal, uVal, vVal)
                                val ptsUs = frameIndex * 1_000_000L / FPS
                                codec.queueInputBuffer(inIndex, 0, size, ptsUs, 0)
                                frameIndex++
                            }
                        }
                    }
                    when (val outIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            outputFormat = codec.outputFormat
                        }

                        else -> {
                            if (outIndex >= 0) {
                                val buf = checkNotNull(codec.getOutputBuffer(outIndex))
                                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    val copy = ByteArray(info.size)
                                    buf.position(info.offset)
                                    buf.limit(info.offset + info.size)
                                    buf.get(copy)
                                    val copyInfo =
                                        MediaCodec.BufferInfo().apply {
                                            set(0, copy.size, info.presentationTimeUs, info.flags)
                                        }
                                    samples += EncodedSample(copy, copyInfo)
                                }
                                codec.releaseOutputBuffer(outIndex, false)
                                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                            }
                        }
                    }
                }
            } finally {
                codec.stop()
                codec.release()
            }
            return EncodedTrack(checkNotNull(outputFormat), samples)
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
                    if (!inputDone) {
                        val inIndex = codec.dequeueInputBuffer(10_000)
                        if (inIndex >= 0) {
                            if (sampleCursor >= totalSamples) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val count = minOf(1024, totalSamples - sampleCursor)
                                val buf = checkNotNull(codec.getInputBuffer(inIndex))
                                buf.clear()
                                buf.order(ByteOrder.LITTLE_ENDIAN)
                                for (i in 0 until count) {
                                    val t = (sampleCursor + i).toDouble() / SAMPLE_RATE
                                    val amp = (sin(2.0 * PI * 440.0 * t) * 12_000.0).toInt().toShort()
                                    buf.putShort(amp)
                                }
                                val ptsUs = sampleCursor * 1_000_000L / SAMPLE_RATE
                                codec.queueInputBuffer(inIndex, 0, count * 2, ptsUs, 0)
                                sampleCursor += count
                            }
                        }
                    }
                    when (val outIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            outputFormat = codec.outputFormat
                        }

                        else -> {
                            if (outIndex >= 0) {
                                val buf = checkNotNull(codec.getOutputBuffer(outIndex))
                                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    val copy = ByteArray(info.size)
                                    buf.position(info.offset)
                                    buf.limit(info.offset + info.size)
                                    buf.get(copy)
                                    val copyInfo =
                                        MediaCodec.BufferInfo().apply {
                                            set(0, copy.size, info.presentationTimeUs, info.flags)
                                        }
                                    samples += EncodedSample(copy, copyInfo)
                                }
                                codec.releaseOutputBuffer(outIndex, false)
                                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                            }
                        }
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
