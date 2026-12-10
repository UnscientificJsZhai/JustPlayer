package com.unscientificjszhai.justplayer.player.engine

import android.util.Log
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.data.lan.bridge.CacheStats
import com.unscientificjszhai.justplayer.data.lan.bridge.SegmentedRemoteStreamCache
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

private const val BENCH_TAG = "JustPlayerSeekBench"
private const val NANOS_PER_MS = 1_000_000.0
private const val MICROS_PER_MS = 1_000L
private const val ANCHOR_CENTER_MS = 330_000L
private const val PREVIEW_TOLERANCE_MS = 1_500L
private const val PLAYING_SEEK_TOLERANCE_MS = 1_500L
private const val PAUSED_EXACT_TOLERANCE_MS = 120L

/**
 * 真机高分辨率拖动延迟、±5 分钟覆盖率与匿名磁盘峰值验收测试。
 *
 * 仅在传入 `-e seekBenchmark true` 时运行，不拖慢常规 CI；使用引擎侧 `VideoFrameMetadataListener`
 * 纳秒级帧提交时钟精确测量播放态（CLOSEST_SYNC）与暂停态（EXACT）下的横滑预览、横滑松手与进度条松手延迟。
 */
class SeekLatencyBenchmarkTest {
    /**
     * 描述单次拖动或定位操作的测量样本。
     *
     * @property category 操作类别（如 `playing_scrub_preview`、`playing_scrub_release`、`playing_slider_seek`）。
     * @property targetMs 目标媒体时间，单位毫秒。
     * @property renderedMs 观测到提交上屏的视频帧时间，单位毫秒。
     * @property latencyMs 从指令派发到目标帧提交上屏的耗时，单位毫秒。
     * @property cacheHit 本次操作是否完全命中本地缓存（无 `inFlight` 等待且无远端回源）。
     * @property deltaRamHits 本次操作新增内存命中块数。
     * @property deltaDiskHits 本次操作新增磁盘命中块数。
     * @property deltaInFlight 本次操作新增在途等待块数。
     * @property deltaRemoteMiss 本次操作新增远端回源块数。
     * @property flashBackDetected 松手后是否检测到进度向旧位置闪回。
     */
    private data class SeekSample(
        val category: String,
        val targetMs: Long,
        val renderedMs: Long,
        val latencyMs: Double,
        val cacheHit: Boolean,
        val deltaRamHits: Long,
        val deltaDiskHits: Long,
        val deltaInFlight: Long,
        val deltaRemoteMiss: Long,
        val flashBackDetected: Boolean = false,
    )

    /** 在真机上执行单传输协议（本地 / SMB / FTP / WebDAV）的全场景拖动延迟、覆盖率与磁盘峰值采样并落盘 JSON 报告。 */
    @Test fun measureSeekLatencyAndCoverage_onConfiguredTransport() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("seekBenchmark"))
        val env = PlaybackTestEnvironment()
        val samplePath = args.getString("sample") ?: "seek/seek_12m_1080p_testsrc2.mp4"
        val label = args.getString("label") ?: (args.getString("lanProtocol") ?: "LOCAL")
        val warmupTimeoutMs = args.getString("warmupTimeoutMs")?.toLongOrNull() ?: 60_000L

        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            lateinit var engine: ExoFfmpegPlayerEngine
            activity.onActivity { host ->
                val root = FrameLayout(host)
                val video = SurfaceView(host)
                val subtitles = SurfaceView(host)
                root.addView(video)
                root.addView(subtitles)
                host.setContentView(root)
                engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                engine.attach(video, subtitles)
            }
            try {
                val report =
                    runBlocking {
                        runBenchmarkSession(
                            engine = engine,
                            env = env,
                            samplePath = samplePath,
                            label = label,
                            warmupTimeoutMs = warmupTimeoutMs,
                        )
                    }
                val outFile = File(env.context.cacheDir, "seek_bench_$label.json")
                outFile.writeText(report.toString(2))
                Log.i(BENCH_TAG, "BENCH_REPORT_FILE=${outFile.absolutePath}")
                Log.i(BENCH_TAG, "BENCH_SUMMARY=${report.getJSONObject("summary")}")
            } finally {
                activity.onActivity { engine.close() }
            }
        }
    }

    @Suppress("LongMethod")
    private suspend fun runBenchmarkSession(
        engine: ExoFfmpegPlayerEngine,
        env: PlaybackTestEnvironment,
        samplePath: String,
        label: String,
        warmupTimeoutMs: Long,
    ): JSONObject {
        val source = env.source(samplePath)
        withContext(Dispatchers.Main) { engine.open(source, AppSettings()) }
        val started =
            withTimeout(30_000.milliseconds) {
                engine.state.first {
                    it.status == PlaybackStatus.ERROR || (it.positionMs > 200L && it.durationMs > 0L && it.seekable)
                }
            }
        assertTrue("打开样片失败：$started", started.status != PlaybackStatus.ERROR)

        // 先顺序拉到 05:30 中心点（330s），覆盖前后各 5 分钟 [00:30, 10:30] 中的测试点。
        val isLan = engine.activeRemoteCache() != null
        val samples = mutableListOf<SeekSample>()
        var coverageReport = JSONObject()

        if (isLan) {
            val cache = checkNotNull(engine.activeRemoteCache())
            // 先从 00:30 附近开始预热至 05:30，再等待 05:30 -> 10:30 前向窗口流式预读完成。
            withContext(Dispatchers.Main) { engine.seek(30_000L) }
            waitForFrameNear(engine, 30_000L, PLAYING_SEEK_TOLERANCE_MS, 15_000L)
            awaitWindowWarmup(cache, warmupTimeoutMs / 2L)

            withContext(Dispatchers.Main) { engine.seek(ANCHOR_CENTER_MS) }
            waitForFrameNear(engine, ANCHOR_CENTER_MS, PLAYING_SEEK_TOLERANCE_MS, 15_000L)
            awaitWindowWarmup(cache, warmupTimeoutMs)
            coverageReport = measureCoverage(cache)
        } else {
            withContext(Dispatchers.Main) { engine.seek(ANCHOR_CENTER_MS) }
            waitForFrameNear(engine, ANCHOR_CENTER_MS, PLAYING_SEEK_TOLERANCE_MS, 15_000L)
            delay(300.milliseconds)
        }

        // 1. 播放态（CLOSEST_SYNC）横滑预览（±2 分钟范围内确定性轨迹）+ 横滑松手
        val scrubTrajectories =
            listOf(
                listOf(345_000L, 365_000L, 390_000L, 420_000L, 440_000L),
                listOf(410_000L, 375_000L, 340_000L, 300_000L, 260_000L),
                listOf(285_000L, 315_000L, 355_000L, 395_000L, 330_000L),
            )
        for (trajectory in scrubTrajectories) {
            for (target in trajectory) {
                samples += measureScrubPreview(engine, "playing_scrub_preview", target, PREVIEW_TOLERANCE_MS)
                delay(70.milliseconds)
            }
            val releaseTarget = trajectory.last() + 5_000L
            samples += measureSeekRelease(engine, "playing_scrub_release", releaseTarget, PLAYING_SEEK_TOLERANCE_MS)
            delay(250.milliseconds)
        }

        // 2. 播放态（CLOSEST_SYNC）底部进度条松手（覆盖完整 ±5 分钟窗口）
        val playingSliderTargets =
            listOf(270_000L, 390_000L, 210_000L, 450_000L, 120_000L, 540_000L, 60_000L, 600_000L)
        for (target in playingSliderTargets) {
            samples += measureSeekRelease(engine, "playing_slider_seek", target, PLAYING_SEEK_TOLERANCE_MS)
            delay(250.milliseconds)
        }

        // 3. 暂停态（EXACT）横滑预览 + 横滑松手 + 进度条松手
        withContext(Dispatchers.Main) { engine.pause() }
        withTimeout(5_000.milliseconds) { engine.state.first { it.status == PlaybackStatus.PAUSED } }
        delay(200.milliseconds)

        val pausedScrubTargets = listOf(350_000L, 380_000L, 415_000L, 305_000L, 275_000L, 335_000L)
        for (target in pausedScrubTargets) {
            samples += measureScrubPreview(engine, "paused_scrub_preview", target, PREVIEW_TOLERANCE_MS)
            delay(80.milliseconds)
        }
        samples += measureSeekRelease(engine, "paused_scrub_release", 342_500L, PAUSED_EXACT_TOLERANCE_MS)
        delay(250.milliseconds)
        samples += measureSeekRelease(engine, "paused_scrub_release", 292_500L, PAUSED_EXACT_TOLERANCE_MS)
        delay(250.milliseconds)

        val pausedSliderTargets = listOf(240_000L, 420_000L, 150_000L, 510_000L, 90_000L, 570_000L)
        for (target in pausedSliderTargets) {
            samples += measureSeekRelease(engine, "paused_slider_seek", target, PAUSED_EXACT_TOLERANCE_MS)
            delay(250.milliseconds)
        }

        val finalStats = engine.remoteCacheSnapshot()
        return buildReportJson(label, samplePath, started.durationMs, samples, coverageReport, finalStats)
    }

    private suspend fun awaitWindowWarmup(
        cache: SegmentedRemoteStreamCache,
        timeoutMs: Long,
    ) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            val win = cache.currentWindowSnapshot()
            val forwardBlocks = (win.anchorBlock..win.forwardEndBlock).toList()
            if (forwardBlocks.isNotEmpty() && forwardBlocks.all(cache::isBlockLocallyCached)) {
                return
            }
            delay(250.milliseconds)
        }
    }

    private fun measureCoverage(cache: SegmentedRemoteStreamCache): JSONObject {
        val win = cache.currentWindowSnapshot()
        val total = (win.forwardEndBlock - win.backwardStartBlock + 1).coerceAtLeast(1)
        var cachedCount = 0
        var forwardCached = 0
        val forwardTotal = (win.forwardEndBlock - win.anchorBlock + 1).coerceAtLeast(1)
        for (b in win.backwardStartBlock..win.forwardEndBlock) {
            if (cache.isBlockLocallyCached(b)) {
                cachedCount++
                if (b >= win.anchorBlock) forwardCached++
            }
        }
        return JSONObject()
            .put("usedSeekIndex", win.usedSeekIndex)
            .put("anchorBlock", win.anchorBlock)
            .put("backwardStartBlock", win.backwardStartBlock)
            .put("forwardEndBlock", win.forwardEndBlock)
            .put("windowTotalBlocks", total)
            .put("windowCachedBlocks", cachedCount)
            .put("windowCoverageRatio", cachedCount.toDouble() / total.toDouble())
            .put("forwardTotalBlocks", forwardTotal)
            .put("forwardCachedBlocks", forwardCached)
            .put("forwardCoverageRatio", forwardCached.toDouble() / forwardTotal.toDouble())
    }

    private suspend fun measureScrubPreview(
        engine: ExoFfmpegPlayerEngine,
        category: String,
        targetMs: Long,
        toleranceMs: Long,
    ): SeekSample {
        val beforeStats = engine.remoteCacheSnapshot()
        val dispatchNs = System.nanoTime()
        withContext(Dispatchers.Main) { engine.previewScrub(targetMs) }
        val (renderedMs, renderedNs) = waitForFrameNear(engine, targetMs, toleranceMs, 5_000L, minFrameNs = dispatchNs)
        val afterStats = engine.remoteCacheSnapshot()
        val latencyMs = (renderedNs - dispatchNs) / NANOS_PER_MS
        return buildSample(category, targetMs, renderedMs, latencyMs, beforeStats, afterStats)
    }

    private suspend fun measureSeekRelease(
        engine: ExoFfmpegPlayerEngine,
        category: String,
        targetMs: Long,
        toleranceMs: Long,
    ): SeekSample {
        val beforeStats = engine.remoteCacheSnapshot()
        val dispatchNs = System.nanoTime()
        withContext(Dispatchers.Main) { engine.seek(targetMs) }
        val (renderedMs, renderedNs) = waitForFrameNear(engine, targetMs, toleranceMs, 8_000L, minFrameNs = dispatchNs)
        val afterStats = engine.remoteCacheSnapshot()
        delay(60.milliseconds)
        val postPosMs = engine.state.value.positionMs
        val flashBack = abs(postPosMs - targetMs) > toleranceMs + 2_000L
        val latencyMs = (renderedNs - dispatchNs) / NANOS_PER_MS
        return buildSample(category, targetMs, renderedMs, latencyMs, beforeStats, afterStats, flashBack)
    }

    private suspend fun waitForFrameNear(
        engine: ExoFfmpegPlayerEngine,
        targetMs: Long,
        toleranceMs: Long,
        timeoutMs: Long,
        minFrameNs: Long = 0L,
    ): Pair<Long, Long> {
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadlineNs) {
            val frameUs = engine.lastRenderedFramePresentationUs
            val frameNs = engine.lastRenderedFrameMonotonicNs
            if (frameUs != C.TIME_UNSET && frameNs >= minFrameNs) {
                val frameMs = frameUs / MICROS_PER_MS
                if (abs(frameMs - targetMs) <= toleranceMs) {
                    return frameMs to System.nanoTime()
                }
            }
            delay(1.milliseconds)
        }
        val fallbackMs = engine.lastRenderedFramePresentationUs.takeIf { it != C.TIME_UNSET }?.div(MICROS_PER_MS) ?: -1L
        return fallbackMs to System.nanoTime()
    }

    private fun buildSample(
        category: String,
        targetMs: Long,
        renderedMs: Long,
        latencyMs: Double,
        before: CacheStats?,
        after: CacheStats?,
        flashBack: Boolean = false,
    ): SeekSample {
        val dRam = if (before != null && after != null) after.ramHits - before.ramHits else 0L
        val dDisk = if (before != null && after != null) after.diskHits - before.diskHits else 0L
        val dInFlight = if (before != null && after != null) after.inFlightWaits - before.inFlightWaits else 0L
        val dMiss = if (before != null && after != null) after.remoteMisses - before.remoteMisses else 0L
        val cacheHit = before == null || (dInFlight == 0L && dMiss == 0L)
        return SeekSample(
            category = category,
            targetMs = targetMs,
            renderedMs = renderedMs,
            latencyMs = latencyMs,
            cacheHit = cacheHit,
            deltaRamHits = dRam,
            deltaDiskHits = dDisk,
            deltaInFlight = dInFlight,
            deltaRemoteMiss = dMiss,
            flashBackDetected = flashBack,
        )
    }

    private fun buildReportJson(
        label: String,
        samplePath: String,
        durationMs: Long,
        samples: List<SeekSample>,
        coverage: JSONObject,
        stats: CacheStats?,
    ): JSONObject {
        val arr = JSONArray()
        for (s in samples) {
            arr.put(
                JSONObject()
                    .put("category", s.category)
                    .put("targetMs", s.targetMs)
                    .put("renderedMs", s.renderedMs)
                    .put("latencyMs", s.latencyMs)
                    .put("cacheHit", s.cacheHit)
                    .put("deltaRamHits", s.deltaRamHits)
                    .put("deltaDiskHits", s.deltaDiskHits)
                    .put("deltaInFlight", s.deltaInFlight)
                    .put("deltaRemoteMiss", s.deltaRemoteMiss)
                    .put("flashBackDetected", s.flashBackDetected),
            )
        }
        val statsJson =
            stats?.let {
                JSONObject()
                    .put("ramHits", it.ramHits)
                    .put("diskHits", it.diskHits)
                    .put("inFlightWaits", it.inFlightWaits)
                    .put("remoteMisses", it.remoteMisses)
                    .put("peakUsedDiskSlots", it.peakUsedDiskSlots)
                    .put("peakLogicalDiskBytes", it.peakLogicalDiskBytes)
                    .put("actualDiskAllocatedBytes", it.actualDiskAllocatedBytes)
                    .put("activeDiskSlots", it.activeDiskSlots)
                    .put("cachedRamBlocks", it.cachedRamBlocks)
            } ?: JSONObject()

        val summary =
            JSONObject()
                .put("label", label)
                .put("totalSamples", samples.size)
                .put("cacheHitSamples", samples.count { it.cacheHit })
                .put("flashBacks", samples.count { it.flashBackDetected })
                .put("peakLogicalDiskBytes", stats?.peakLogicalDiskBytes ?: 0L)
                .put("actualDiskAllocatedBytes", stats?.actualDiskAllocatedBytes ?: 0L)

        return JSONObject()
            .put("label", label)
            .put("samplePath", samplePath)
            .put("durationMs", durationMs)
            .put("coverage", coverage)
            .put("cacheStats", statsJson)
            .put("summary", summary)
            .put("samples", arr)
    }
}
