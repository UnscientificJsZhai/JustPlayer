package com.unscientificjszhai.justplayer.player.engine

import android.net.Uri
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
import kotlinx.coroutines.cancelAndJoin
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
import kotlin.time.Duration.Companion.milliseconds

/** 使用预编码轻量本地视频端到端验证播放中滑动定位不回跳、逐帧查看正反向步进精确往返及恢复播放无进度抖动。 */
@RunWith(AndroidJUnit4::class)
class FrameStepPreloadAndSeekTest {
    /** 播放中从起播位置定位至 4.2 秒目标点，采集过渡期间全部状态快照，确认进度不再回跳至起播旧时间。 */
    @Test fun playingSeek_keepsTargetPositionWithoutBouncingBackToOrigin() {
        val env = PlaybackTestEnvironment()
        val sample = TestMediaAssets.copyTo(TestMediaAssets.CYAN_CFR30_12S, env.context.cacheDir, "seek-no-bounce.mp4")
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
            lateinit var engine: ExoFfmpegPlayerEngine
            activity.onActivity { host ->
                val root = FrameLayout(host)
                val video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                listOf(video, subtitles).forEach { root.addView(it, FrameLayout.LayoutParams(480, 270, Gravity.CENTER)) }
                host.setContentView(root)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
            }
            try {
                runBlocking {
                    withContext(Dispatchers.Main) { engine.open(source, AppSettings()) }
                    withTimeout(15_000.milliseconds) {
                        engine.state.first {
                            it.status == PlaybackStatus.PLAYING && it.seekable && (it.confirmedPositionMs ?: 0L) >= 350L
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
                        collector.cancelAndJoin()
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

    /** 普通暂停不触发逐帧重绘，显式启用逐帧查看后连续正反向步进时间戳严格单调且精确往返，且恢复播放不出现进度回跳。 */
    @Test fun frameStepMode_stepsBidirectionallyAndResumesWithoutBounce() {
        val env = PlaybackTestEnvironment()
        val sample = TestMediaAssets.copyTo(TestMediaAssets.CYAN_CFR30_12S, env.context.cacheDir, "frame-step-preload.mp4")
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
            lateinit var engine: ExoFfmpegPlayerEngine
            activity.onActivity { host ->
                val root = FrameLayout(host)
                val video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                listOf(video, subtitles).forEach { root.addView(it, FrameLayout.LayoutParams(480, 270, Gravity.CENTER)) }
                host.setContentView(root)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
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

                    // 1. 普通暂停不自动进入逐帧准备状态，且已确认位置与暂停时钟一致。
                    withContext(Dispatchers.Main) {
                        engine.pause()
                        assertEquals(PlaybackStatus.PAUSED, engine.state.value.status)
                        assertFalse("普通暂停不应默认启动逐帧覆盖层", engine.state.value.preparingPausedFrame)
                        assertEquals(engine.state.value.positionMs, engine.state.value.confirmedPositionMs)
                    }

                    // 2. 显式启用逐帧查看并完成初始锚点锁定。
                    val entered = withContext(Dispatchers.Main) { engine.enterFrameStepMode() }
                    assertTrue("启用逐帧查看失败：$entered", entered is FrameStepResult.Success)
                    val anchorPts = (entered as FrameStepResult.Success).presentedPtsUs

                    // 3. 连续正向 10 帧与反向 10 帧步进，验证时间戳严格单调递增且反向精确回到同一帧序列。
                    val forwardPts = mutableListOf(anchorPts)
                    repeat(10) {
                        val next = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.FORWARD) }
                        assertTrue("正向步进失败：$next", next is FrameStepResult.Success)
                        val pts = (next as FrameStepResult.Success).presentedPtsUs
                        assertTrue("正向步进应严格递增：$pts <= ${forwardPts.last()}", pts > forwardPts.last())
                        forwardPts += pts
                    }

                    for (expected in forwardPts.dropLast(1).reversed()) {
                        val prev = withContext(Dispatchers.Main) { engine.step(FrameStepDirection.BACKWARD) }
                        assertTrue("反向步进失败：$prev", prev is FrameStepResult.Success)
                        assertEquals(expected, (prev as FrameStepResult.Success).presentedPtsUs)
                    }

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
                        collector.cancelAndJoin()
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
}
