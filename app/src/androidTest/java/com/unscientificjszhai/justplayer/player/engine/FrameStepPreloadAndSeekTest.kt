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
import com.unscientificjszhai.justplayer.data.lan.bridge.SegmentedRemoteStreamCache
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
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
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.sin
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

    /** 模拟带真实网络往返延迟的多块局域网音视频，验证双层缓存加速快进快退命中本地缓存，且逐帧查看正反向步进、退出与恢复播放零回退。 */
    @Test fun lanVideo_fastForwardRewindHitsCacheAndFrameStepRemainsExact() {
        val env = PlaybackTestEnvironment()
        val sample =
            createDistinctFrameMp4(
                cacheDir = env.context.cacheDir,
                fileName = "lan-cache-frame-step.mp4",
                totalFrames = 240,
                width = 480,
                height = 272,
                bitRate = 2_800_000,
                includeAudio = true,
                textured = true,
            )
        val payload = sample.readBytes()
        assertTrue("局域网多块样片体积应超过 512 KB，实际=${payload.size}", payload.size > SegmentedRemoteStreamCache.BLOCK_BYTES * 2)
        val upstreamReadCount = AtomicInteger()
        val upstreamBytesRead = AtomicLong()
        val fakeRemote =
            object : LanFileBrowserRepository by env.remote {
                override suspend fun open(
                    serverId: String,
                    file: LanRemoteNode,
                ): RandomAccessRemoteStream =
                    object : RandomAccessRemoteStream {
                        override val totalLengthBytes = payload.size.toLong()
                        override val isExactSeekSupported = true

                        override fun openAt(byteOffset: Long): InputStream {
                            upstreamReadCount.incrementAndGet()
                            Thread.sleep(15L)
                            val raw = payload.inputStream(byteOffset.toInt(), payload.size - byteOffset.toInt())
                            return object : FilterInputStream(raw) {
                                override fun read(): Int =
                                    super.read().also { value ->
                                        if (value >= 0) upstreamBytesRead.incrementAndGet()
                                    }

                                override fun read(
                                    b: ByteArray,
                                    off: Int,
                                    len: Int,
                                ): Int =
                                    super.read(b, off, len).also { count ->
                                        if (count > 0) upstreamBytesRead.addAndGet(count.toLong())
                                    }
                            }
                        }

                        override fun readRange(
                            byteOffset: Long,
                            count: Int,
                        ): ByteArray {
                            upstreamReadCount.incrementAndGet()
                            Thread.sleep(15L)
                            upstreamBytesRead.addAndGet(count.toLong())
                            return payload.copyOfRange(byteOffset.toInt(), byteOffset.toInt() + count)
                        }
                    }
            }
        val source =
            MediaSource.LanVideo(
                serverId = "mock-lan-cache",
                relativePath = sample.name,
                displayName = sample.name,
                signature = ContentSignature(sample.length(), sample.lastModified()),
            )
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: VlcPlayerEngine
            activity.onActivity { host ->
                val root = FrameLayout(host)
                val video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                listOf(video, subtitles).forEach { root.addView(it, FrameLayout.LayoutParams(480, 272, Gravity.CENTER)) }
                host.setContentView(root)
                engine = VlcPlayerEngine(env.context, Dispatchers.IO, fakeRemote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) { engine.open(source, AppSettings()) }
                    val observedStartup = mutableListOf<String>()
                    val started =
                        withTimeoutOrNull(15_000.milliseconds) {
                            engine.state.first {
                                observedStartup +=
                                    "${it.status}(seek=${it.seekable},pos=${it.positionMs},conf=${it.confirmedPositionMs},buf=${it.buffering})"
                                it.status == PlaybackStatus.PLAYING && it.seekable && (it.confirmedPositionMs ?: 0L) in 350L..2_500L
                            }
                        }
                    assertTrue(
                        "局域网起播等待超时，最后状态=${engine.state.value}，远端读次数=${upstreamReadCount.get()}，状态轨迹=$observedStartup",
                        started != null,
                    )
                    // 确定性等待后台预读线程把全部 256 KB 分块拉入本地缓存，避免预读竞态干扰后续零远端读断言。
                    withTimeout(5_000.milliseconds) {
                        while (upstreamBytesRead.get() < payload.size.toLong()) {
                            delay(25.milliseconds)
                        }
                    }
                    delay(50.milliseconds)
                    val readsAfterWarmup = upstreamReadCount.get()
                    assertTrue("起播与后台预读应至少触发一次远端读取", readsAfterWarmup >= 1)

                    // 1. 连续快进与快退定位验证：不回跳、响应迅速且零额外远端请求。
                    val forwardTargetMs = 5_000L
                    val observedForward = mutableListOf<Long>()
                    val forwardCollector = launch(Dispatchers.Main.immediate) { engine.state.collect { observedForward += it.positionMs } }
                    try {
                        withContext(Dispatchers.Main) {
                            observedForward.clear()
                            engine.seek(forwardTargetMs)
                        }
                        val landedForward =
                            withTimeoutOrNull(15_000.milliseconds) {
                                engine.state.first {
                                    it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) >= forwardTargetMs - 400L
                                }
                            }
                        assertTrue("局域网快进超时，最后状态=${engine.state.value}", landedForward != null)
                    } finally {
                        forwardCollector.cancel()
                    }
                    assertTrue("局域网快进不应回跳至起播点：$observedForward", observedForward.none { it < 2_500L })

                    val rewindTargetMs = 2_000L
                    withContext(Dispatchers.Main) { engine.seek(rewindTargetMs) }
                    val landedRewind =
                        withTimeoutOrNull(15_000.milliseconds) {
                            engine.state.first {
                                it.status == PlaybackStatus.PLAYING &&
                                    (it.confirmedPositionMs ?: 0L) in (rewindTargetMs - 400L)..(rewindTargetMs + 1_200L)
                            }
                        }
                    assertTrue("局域网快退超时，最后状态=${engine.state.value}", landedRewind != null)
                    assertEquals("已预读覆盖的局域网快进快退不应触发额外远端拉取", readsAfterWarmup, upstreamReadCount.get())

                    // 2. 暂停并显式进入逐帧查看，验证正反向各 10 帧（跨关键帧）精确步进、速率 >= 5 fps 且退出/恢复无抖动。
                    withContext(Dispatchers.Main) {
                        engine.pause()
                        assertEquals(PlaybackStatus.PAUSED, engine.state.value.status)
                        assertFalse(engine.state.value.preparingPausedFrame)
                    }
                    val entered = withContext(Dispatchers.Main) { engine.enterFrameStepMode() }
                    assertTrue("局域网启用逐帧查看失败：$entered", entered is FrameStepResult.Success)
                    val anchorPts = (entered as FrameStepResult.Success).presentedPtsUs

                    val forwardPts = mutableListOf(anchorPts)
                    val forwardStart = SystemClock.elapsedRealtime()
                    repeat(10) {
                        val next = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
                        assertTrue("局域网正向逐帧失败：$next", next is FrameStepResult.Success)
                        val pts = (next as FrameStepResult.Success).presentedPtsUs
                        assertTrue("正向逐帧 PTS 应严格递增：$pts <= ${forwardPts.last()}", pts > forwardPts.last())
                        forwardPts += pts
                    }
                    val forwardElapsedMs = SystemClock.elapsedRealtime() - forwardStart

                    val backwardStart = SystemClock.elapsedRealtime()
                    for (expected in forwardPts.dropLast(1).reversed()) {
                        val prev = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.BACKWARD) }
                        assertTrue("局域网反向逐帧失败：$prev", prev is FrameStepResult.Success)
                        assertEquals(expected, (prev as FrameStepResult.Success).presentedPtsUs)
                    }
                    val backwardElapsedMs = SystemClock.elapsedRealtime() - backwardStart
                    val avgStepMs = (forwardElapsedMs + backwardElapsedMs) / 20.0
                    assertTrue(
                        "局域网双向逐帧平均单步耗时 ${avgStepMs}ms 超过 200ms (5fps) 目标（正向 ${forwardElapsedMs}ms，反向 ${backwardElapsedMs}ms）",
                        avgStepMs <= 200.0,
                    )
                    assertEquals("逐帧查看已缓存 GOP 不应额外访问远端网络", readsAfterWarmup, upstreamReadCount.get())

                    // 3. 前进 4 帧后恢复播放，确认恢复期间单调前进无回跳。
                    var resumeTargetUs = anchorPts
                    repeat(4) {
                        val next = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
                        assertTrue(next is FrameStepResult.Success)
                        resumeTargetUs = (next as FrameStepResult.Success).presentedPtsUs
                    }
                    val resumeTargetMs = resumeTargetUs / 1_000L
                    val resumeObserved = mutableListOf<Long>()
                    val resumeCollector = launch(Dispatchers.Main.immediate) { engine.state.collect { resumeObserved += it.positionMs } }
                    try {
                        withContext(Dispatchers.Main) {
                            resumeObserved.clear()
                            engine.play()
                        }
                        withTimeout(15_000.milliseconds) {
                            engine.state.first {
                                it.status == PlaybackStatus.PLAYING && (it.confirmedPositionMs ?: 0L) >= resumeTargetMs + 250L
                            }
                        }
                    } finally {
                        resumeCollector.cancel()
                    }
                    assertTrue(
                        "局域网逐帧恢复播放不应回跳（目标 $resumeTargetMs ms，实际序列 $resumeObserved）",
                        resumeObserved.none { it < resumeTargetMs - 150L },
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
        width: Int = 320,
        height: Int = 192,
        bitRate: Int = 600_000,
        includeAudio: Boolean = false,
        textured: Boolean = false,
    ): File {
        val fps = 30
        val output = File(cacheDir, fileName).apply { delete() }
        val format =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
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
                            val size = writePatternYuvFrame(codec, inIndex, width, height, frame, textured)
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
        val audioTrackData = if (includeAudio) encodeAacAudioTrack((totalFrames + fps - 1) / fps) else null
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val videoTrack = muxer.addTrack(checkNotNull(outputFormat))
            val audioTrack = audioTrackData?.let { muxer.addTrack(it.first) }
            muxer.start()
            if (audioTrack != null) {
                val audioSamples = checkNotNull(audioTrackData).second
                var vIdx = 0
                var aIdx = 0
                while (vIdx < samples.size || aIdx < audioSamples.size) {
                    val writeVideo =
                        when {
                            aIdx >= audioSamples.size -> true
                            vIdx >= samples.size -> false
                            else -> samples[vIdx].second.presentationTimeUs <= audioSamples[aIdx].second.presentationTimeUs
                        }
                    if (writeVideo) {
                        val (bytes, sampleInfo) = samples[vIdx++]
                        muxer.writeSampleData(videoTrack, ByteBuffer.wrap(bytes), sampleInfo)
                    } else {
                        val (bytes, sampleInfo) = audioSamples[aIdx++]
                        muxer.writeSampleData(audioTrack, ByteBuffer.wrap(bytes), sampleInfo)
                    }
                }
            } else {
                for ((bytes, sampleInfo) in samples) {
                    muxer.writeSampleData(videoTrack, ByteBuffer.wrap(bytes), sampleInfo)
                }
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
        return output
    }

    private fun encodeAacAudioTrack(durationSeconds: Int): Pair<MediaFormat, List<Pair<ByteArray, MediaCodec.BufferInfo>>> {
        val sampleRate = 44_100
        val format =
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val samples = mutableListOf<Pair<ByteArray, MediaCodec.BufferInfo>>()
        var outputFormat: MediaFormat? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val totalSamples = sampleRate * durationSeconds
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
                                val t = (sampleCursor + i).toDouble() / sampleRate
                                val amp = (sin(2.0 * PI * 440.0 * t) * 12_000.0).toInt().toShort()
                                buf.putShort(amp)
                            }
                            val ptsUs = sampleCursor * 1_000_000L / sampleRate
                            codec.queueInputBuffer(inIndex, 0, count * 2, ptsUs, 0)
                            sampleCursor += count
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
        return checkNotNull(outputFormat) to samples
    }

    private fun writePatternYuvFrame(
        codec: MediaCodec,
        index: Int,
        width: Int,
        height: Int,
        frameIndex: Int,
        textured: Boolean,
    ): Int {
        val baseYInt = 40 + (frameIndex * 7) % 160
        val baseY = baseYInt.toByte()
        val barX = (frameIndex * 11) % (width - 24)
        val uVal = (80 + (frameIndex * 5) % 120).toByte()
        val vVal = (190 - (frameIndex * 3) % 120).toByte()
        val image = codec.getInputImage(index)
        if (image != null) {
            image.use {
                val planes = it.planes
                fillLumaWithMovingBar(
                    buffer = planes[0].buffer,
                    width = width,
                    height = height,
                    rowStride = planes[0].rowStride,
                    pixelStride = planes[0].pixelStride,
                    baseValue = baseY,
                    barX = barX,
                    frameIndex = frameIndex,
                    textured = textured,
                )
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
        val barEnd = (barX + 24).coerceAtMost(width)
        for (row in 0 until height) {
            val rowOffset = row * width
            val rowMix = row * 73 + frameIndex * 97
            if (textured) {
                for (col in 0 until width) {
                    yBytes[rowOffset + col] =
                        if (col in barX until barEnd) {
                            235.toByte()
                        } else {
                            val delta = ((rowMix xor (col * 131 + frameIndex * 53)) and 31) - 16
                            (baseYInt + delta).coerceIn(16, 230).toByte()
                        }
                }
            } else {
                for (col in barX until barEnd) {
                    yBytes[rowOffset + col] = 235.toByte()
                }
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
        frameIndex: Int,
        textured: Boolean,
    ) {
        val barEnd = (barX + 24).coerceAtMost(width)
        val baseInt = baseValue.toInt() and 0xff
        for (row in 0 until height) {
            val base = row * rowStride
            val rowMix = row * 73 + frameIndex * 97
            for (col in 0 until width) {
                val value =
                    when {
                        col in barX until barEnd -> {
                            235.toByte()
                        }

                        textured -> {
                            val delta = ((rowMix xor (col * 131 + frameIndex * 53)) and 31) - 16
                            (baseInt + delta).coerceIn(16, 230).toByte()
                        }

                        else -> {
                            baseValue
                        }
                    }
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
