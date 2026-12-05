package com.unscientificjszhai.justplayer.player.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import kotlin.time.Duration.Companion.milliseconds

/** 使用动态编码的本地视频端到端验证播放中滑动定位不回跳、逐帧查看双向预载 ≥ 5 fps 及恢复播放无进度抖动。 */
@RunWith(AndroidJUnit4::class)
class FrameStepPreloadAndSeekTest {
    /** 播放中从起播位置定位至 4 秒目标点，采集过渡期间全部状态快照，确认进度不再回跳至起播旧时间。 */
    @Test fun playingSeek_keepsTargetPositionWithoutBouncingBackToOrigin() {
        val env = PlaybackTestEnvironment()
        val sample = createDistinctFrameMp4(env.context.cacheDir, "seek-no-bounce.mp4", totalFrames = 210)
        val source =
            MediaSource.LocalVideo(
                mediaKey = "local://cache/${sample.name}",
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
                playbackUri = Uri.fromFile(sample).toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = null,
            )
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: VlcPlayerEngine
            activity.onActivity { host ->
                val root = FrameLayout(host)
                val video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                listOf(video, subtitles).forEach { root.addView(it, FrameLayout.LayoutParams(480, 270, Gravity.CENTER)) }
                host.setContentView(root)
                engine = VlcPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) { engine.open(source, AppSettings()) }
                    withTimeout(15_000.milliseconds) {
                        engine.state.first {
                            it.status == PlaybackStatus.PLAYING && it.seekable && (it.confirmedPositionMs ?: 0L) in 350L..2_000L
                        }
                    }
                    val observedPositions = mutableListOf<Long>()
                    val collector =
                        launch(Dispatchers.Main.immediate) {
                            engine.state.collect { observedPositions += it.positionMs }
                        }
                    try {
                        val targetMs = 4_200L
                        withContext(Dispatchers.Main) {
                            observedPositions.clear()
                            engine.seek(targetMs)
                            assertEquals(targetMs, engine.state.value.positionMs)
                        }
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) >= targetMs - 500L
                            }
                        }
                    } finally {
                        collector.cancel()
                    }
                    assertTrue(
                        "定位后不应跳回起点附近，观测到的位置序列：$observedPositions",
                        observedPositions.none { it < 2_500L },
                    )
                }
            } finally {
                activity.onActivity { engine.close() }
                sample.delete()
            }
        }
    }

    /** 普通暂停不触发逐帧重绘，显式启用逐帧查看后双向预载连续正反向切换达到 ≥ 5 fps，且恢复播放不出现进度回跳。 */
    @Test fun frameStepMode_preloadsBidirectionallyAtFiveFpsAndResumesWithoutBounce() {
        val env = PlaybackTestEnvironment()
        val sample = createDistinctFrameMp4(env.context.cacheDir, "frame-step-preload.mp4", totalFrames = 180)
        val source =
            MediaSource.LocalVideo(
                mediaKey = "local://cache/${sample.name}",
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
                playbackUri = Uri.fromFile(sample).toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = null,
            )
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: VlcPlayerEngine
            activity.onActivity { host ->
                val root = FrameLayout(host)
                val video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                listOf(video, subtitles).forEach { root.addView(it, FrameLayout.LayoutParams(480, 270, Gravity.CENTER)) }
                host.setContentView(root)
                engine = VlcPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) { engine.open(source, AppSettings(), positionMs = 2_000L) }
                    withTimeout(15_000.milliseconds) {
                        engine.state.first {
                            it.status == PlaybackStatus.PLAYING && it.seekable && (it.confirmedPositionMs ?: 0L) >= 1_800L
                        }
                    }

                    // 1. 普通暂停不自动进入逐帧准备状态。
                    withContext(Dispatchers.Main) {
                        engine.pause()
                        assertEquals(PlaybackStatus.PAUSED, engine.state.value.status)
                        assertFalse("普通暂停不应默认启动逐帧覆盖层", engine.state.value.preparingPausedFrame)
                    }

                    // 2. 显式启用逐帧查看并完成初始锚点锁定与前后帧预载。
                    val entered = withContext(Dispatchers.Main) { engine.enterFrameStepMode() }
                    assertTrue("启用逐帧查看失败：$entered", entered is FrameStepResult.Success)
                    val anchorPts = (entered as FrameStepResult.Success).presentedPtsUs

                    // 3. 连续正向 10 帧与反向 10 帧步进，验证呈现顺序与 ≥ 5 fps（平均单步 <= 200ms）。
                    val forwardPts = mutableListOf(anchorPts)
                    val forwardStart = SystemClock.elapsedRealtime()
                    repeat(10) {
                        val next = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
                        assertTrue("正向步进失败：$next", next is FrameStepResult.Success)
                        val pts = (next as FrameStepResult.Success).presentedPtsUs
                        assertTrue("正向步进应严格递增：$pts <= ${forwardPts.last()}", pts > forwardPts.last())
                        forwardPts += pts
                    }
                    val forwardElapsedMs = SystemClock.elapsedRealtime() - forwardStart

                    val backwardStart = SystemClock.elapsedRealtime()
                    for (expected in forwardPts.dropLast(1).reversed()) {
                        val prev = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.BACKWARD) }
                        assertTrue("反向步进失败：$prev", prev is FrameStepResult.Success)
                        assertEquals(expected, (prev as FrameStepResult.Success).presentedPtsUs)
                    }
                    val backwardElapsedMs = SystemClock.elapsedRealtime() - backwardStart

                    val avgStepMs = (forwardElapsedMs + backwardElapsedMs) / 20.0
                    assertTrue(
                        "双向逐帧平均单步耗时 ${avgStepMs}ms 超过 200ms (5fps) 目标（正向 ${forwardElapsedMs}ms，反向 ${backwardElapsedMs}ms）",
                        avgStepMs <= 200.0,
                    )

                    // 4. 先前进若干帧再恢复播放，确认恢复期间进度不回跳至旧暂停点并持续向前播放。
                    var resumedTargetUs = anchorPts
                    repeat(6) {
                        val next = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
                        assertTrue(next is FrameStepResult.Success)
                        resumedTargetUs = (next as FrameStepResult.Success).presentedPtsUs
                    }
                    val resumedTargetMs = resumedTargetUs / 1_000L
                    val resumePositions = mutableListOf<Long>()
                    val collector =
                        launch(Dispatchers.Main.immediate) {
                            engine.state.collect { resumePositions += it.positionMs }
                        }
                    try {
                        withContext(Dispatchers.Main) {
                            resumePositions.clear()
                            engine.play()
                        }
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) >= resumedTargetMs + 250L
                            }
                        }
                    } finally {
                        collector.cancel()
                    }
                    assertTrue(
                        "恢复播放期间不应大幅回跳至旧暂停点（目标 $resumedTargetMs ms，实际序列 $resumePositions）",
                        resumePositions.none { it < resumedTargetMs - 150L },
                    )
                }
            } finally {
                activity.onActivity { engine.close() }
                sample.delete()
            }
        }
    }

    /** 验证未步进进出逐帧、短距离前进 3 帧后关闭逐帧以及短距离后退 4 帧后恢复播放，全程进度均不发生任何回跳抖动。 */
    @Test fun enteringAndExitingFrameStepMode_keepsProgressCompletelySteady() {
        val env = PlaybackTestEnvironment()
        val sample = createDistinctFrameMp4(env.context.cacheDir, "frame-step-no-jitter.mp4", totalFrames = 180)
        val source =
            MediaSource.LocalVideo(
                mediaKey = "local://cache/${sample.name}",
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
                playbackUri = Uri.fromFile(sample).toString(),
                canonicalIdentity = null,
                safParentTreeUri = null,
                durationMs = null,
            )
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: VlcPlayerEngine
            activity.onActivity { host ->
                val root = FrameLayout(host)
                val video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                listOf(video, subtitles).forEach { root.addView(it, FrameLayout.LayoutParams(480, 270, Gravity.CENTER)) }
                host.setContentView(root)
                engine = VlcPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) { engine.open(source, AppSettings(), positionMs = 2_000L) }
                    withTimeout(15_000.milliseconds) {
                        engine.state.first {
                            it.status == PlaybackStatus.PLAYING && it.seekable && (it.confirmedPositionMs ?: 0L) >= 1_900L
                        }
                    }

                    // 1. 暂停后直接进出逐帧查看（未步进），全程进度应 0ms 波动。
                    val pausedMs =
                        withContext(Dispatchers.Main) {
                            engine.pause()
                            engine.state.value.positionMs
                        }
                    val noStepObserved = mutableListOf<Long>()
                    val collector1 = launch(Dispatchers.Main.immediate) { engine.state.collect { noStepObserved += it.positionMs } }
                    try {
                        val entered = withContext(Dispatchers.Main) { engine.enterFrameStepMode() }
                        assertTrue("进入逐帧查看失败：$entered", entered is FrameStepResult.Success)
                        withContext(Dispatchers.Main) { engine.exitFrameStepMode() }
                        delay(200.milliseconds)
                    } finally {
                        collector1.cancel()
                    }
                    assertTrue(
                        "未步进进出逐帧查看期间进度应保持 $pausedMs ms 不变，实际序列：$noStepObserved",
                        noStepObserved.all { it == pausedMs },
                    )

                    // 2. 再次进入逐帧查看并仅短距离前进 3 帧（约 +100ms），点击退出逐帧保持暂停，退出后 500ms 内进度应恒定不回跳。
                    assertTrue(withContext(Dispatchers.Main) { engine.enterFrameStepMode() } is FrameStepResult.Success)
                    var steppedUs = 0L
                    repeat(3) {
                        val next = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
                        assertTrue(next is FrameStepResult.Success)
                        steppedUs = (next as FrameStepResult.Success).presentedPtsUs
                    }
                    val steppedMs = steppedUs / 1_000L
                    val exitObserved = mutableListOf<Long>()
                    val collector2 = launch(Dispatchers.Main.immediate) { engine.state.collect { exitObserved += it.positionMs } }
                    try {
                        withContext(Dispatchers.Main) {
                            exitObserved.clear()
                            engine.exitFrameStepMode()
                        }
                        delay(500.milliseconds)
                    } finally {
                        collector2.cancel()
                    }
                    assertTrue(
                        "步进后退出逐帧查看进度应恒定保持在 $steppedMs ms，实际序列：$exitObserved",
                        exitObserved.all { it == steppedMs },
                    )

                    // 3. 再次进入逐帧查看并短距离后退 4 帧（约 -133ms），点击恢复播放，验证进度单调从目标帧向前推进而不跳回旧暂停点。
                    assertTrue(withContext(Dispatchers.Main) { engine.enterFrameStepMode() } is FrameStepResult.Success)
                    var backUs = steppedUs
                    repeat(4) {
                        val prev = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.BACKWARD) }
                        assertTrue(prev is FrameStepResult.Success)
                        backUs = (prev as FrameStepResult.Success).presentedPtsUs
                    }
                    val backMs = backUs / 1_000L
                    val resumeObserved = mutableListOf<Long>()
                    val collector3 = launch(Dispatchers.Main.immediate) { engine.state.collect { resumeObserved += it.positionMs } }
                    try {
                        withContext(Dispatchers.Main) {
                            resumeObserved.clear()
                            engine.play()
                        }
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) >= backMs + 250L
                            }
                        }
                    } finally {
                        collector3.cancel()
                    }
                    assertTrue(
                        "短距离后退后恢复播放进度应始终 >= $backMs ms，实际序列：$resumeObserved",
                        resumeObserved.all { it >= backMs },
                    )
                }
            } finally {
                activity.onActivity { engine.close() }
                sample.delete()
            }
        }
    }

    private fun createDistinctFrameMp4(
        cacheDir: File,
        fileName: String,
        totalFrames: Int,
    ): File {
        val width = 320
        val height = 192
        val fps = 30
        val output = File(cacheDir, fileName).apply { delete() }
        val format =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 600_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val samples = mutableListOf<Pair<ByteArray, MediaCodec.BufferInfo>>()
        var outputFormat: MediaFormat? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var frame = 0
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        if (frame >= totalFrames) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val size = writePatternYuvFrame(codec, inIndex, width, height, frame)
                            codec.queueInputBuffer(inIndex, 0, size, frame * 1_000_000L / fps, 0)
                            frame++
                        }
                    }
                }
                when (val outIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outputFormat = codec.outputFormat
                    }

                    MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        Unit
                    }

                    else -> {
                        if (outIndex >= 0) {
                            val buf = checkNotNull(codec.getOutputBuffer(outIndex))
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                val bytes = ByteArray(info.size)
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                buf.get(bytes)
                                val copyInfo =
                                    MediaCodec.BufferInfo().apply {
                                        set(0, bytes.size, info.presentationTimeUs, info.flags)
                                    }
                                samples += bytes to copyInfo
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
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val track = muxer.addTrack(checkNotNull(outputFormat))
            muxer.start()
            for ((bytes, sampleInfo) in samples) {
                muxer.writeSampleData(track, ByteBuffer.wrap(bytes), sampleInfo)
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
        return output
    }

    private fun writePatternYuvFrame(
        codec: MediaCodec,
        index: Int,
        width: Int,
        height: Int,
        frameIndex: Int,
    ): Int {
        val baseY = (40 + (frameIndex * 7) % 160).toByte()
        val barX = (frameIndex * 11) % (width - 24)
        val uVal = (80 + (frameIndex * 5) % 120).toByte()
        val vVal = (190 - (frameIndex * 3) % 120).toByte()
        val image = codec.getInputImage(index)
        if (image != null) {
            image.use {
                val planes = it.planes
                fillLumaWithMovingBar(planes[0].buffer, width, height, planes[0].rowStride, planes[0].pixelStride, baseY, barX)
                fillConstantPlane(planes[1].buffer, width / 2, height / 2, planes[1].rowStride, planes[1].pixelStride, uVal)
                fillConstantPlane(planes[2].buffer, width / 2, height / 2, planes[2].rowStride, planes[2].pixelStride, vVal)
            }
            return width * height * 3 / 2
        }
        val buffer = checkNotNull(codec.getInputBuffer(index))
        buffer.clear()
        val ySize = width * height
        val uvSize = ySize / 4
        val yBytes = ByteArray(ySize) { baseY }
        for (row in 0 until height) {
            val rowOffset = row * width
            for (col in barX until (barX + 24).coerceAtMost(width)) {
                yBytes[rowOffset + col] = 235.toByte()
            }
        }
        buffer.put(yBytes)
        buffer.put(ByteArray(uvSize) { uVal })
        buffer.put(ByteArray(uvSize) { vVal })
        return ySize + uvSize * 2
    }

    private fun fillLumaWithMovingBar(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        baseValue: Byte,
        barX: Int,
    ) {
        val barEnd = (barX + 24).coerceAtMost(width)
        for (row in 0 until height) {
            val base = row * rowStride
            for (col in 0 until width) {
                val value = if (col in barX until barEnd) 235.toByte() else baseValue
                buffer.put(base + col * pixelStride, value)
            }
        }
    }

    private fun fillConstantPlane(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        value: Byte,
    ) {
        if (pixelStride == 1 && rowStride == width) {
            buffer.position(0)
            buffer.put(ByteArray(width * height) { value })
            return
        }
        for (row in 0 until height) {
            val base = row * rowStride
            for (col in 0 until width) {
                buffer.put(base + col * pixelStride, value)
            }
        }
    }
}
