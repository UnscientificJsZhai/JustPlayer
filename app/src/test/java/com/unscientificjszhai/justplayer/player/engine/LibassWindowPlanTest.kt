package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.player.ffmpeg.LibassSystemFontConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

/**
 * 专项验证 [LibassTrackSync] 的磁盘窗口化边界不变量：
 * 包括容器字体晚到重载、突发密集截断零自激循环、持续高密度段提前预热、
 * 正向滑窗截断左边界回退不漏字以及修剪后存活保留长事件字节硬上限防护。
 */
class LibassWindowPlanTest {
    /** 每个测试独立的临时目录，结束后自动清理。 */
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val systemFonts =
        LibassSystemFontConfig(fontsDir = "/fonts", defaultFontPath = "/fonts/default.ttf", defaultFamily = "sans-serif")
    private val ops = WindowPlanRecordingOps()
    private val sync = LibassTrackSync({ systemFonts }, ops)

    /**
     * 先以 `fontsGen = 0L` 对小脚本（`loadedFullTrack == true`）及含 `[Fonts]` 大脚本完成预热并验证零 I/O 命中，
     * 随后模拟容器字体晚到升级为 `fontsGen = 1L`，验证实时零 I/O 返回空的同时 `needsPrewarm`、
     * `planIndexedWindowLoad` 与 `needsScriptFontDecode` 均立即返回真/非空，完成一次锁外预热后立即恢复零 I/O 渲染。
     */
    @Test
    fun lateContainerFonts_afterFullOrWindowPrewarm_triggersReloadAndRestoresZeroIoRender() {
        val smallFile = createWindowedAssFile(eventCount = 50, includeEmbeddedFont = false)
        val smallTrack = AssFileIndexer.index(smallFile)
        assertTrue(smallTrack.isSmallEnoughForFullLoad())
        val smallDoc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = smallTrack)

        val initialPlan = requireNotNull(sync.planIndexedWindowLoad(smallDoc, timeMs = 1_000L, fontsGen = 0L))
        val initialBatches = requireNotNull(smallTrack.loadChunksAsBatches(initialPlan.eventIds))
        assertNotNull(
            sync.prepare(
                document = smallDoc,
                fonts = emptyList(),
                fontsGen = 0L,
                timeMs = 1_000L,
                preloadedWindow = PreloadedAssWindow(initialPlan, initialBatches),
                allowDiskIo = false,
            ),
        )
        assertFalse(sync.needsPrewarm(smallDoc, timeMs = 1_000L, fontsGen = 0L))
        assertNotNull(sync.prepare(smallDoc, emptyList(), fontsGen = 0L, timeMs = 1_000L, allowDiskIo = false))

        // 容器字体晚到，fontsGen 升至 1L。
        val lateFonts = listOf(EmbeddedFontAttachment("late_container.ttf", byteArrayOf(1, 2, 3)))
        assertNull(sync.prepare(smallDoc, lateFonts, fontsGen = 1L, timeMs = 1_000L, allowDiskIo = false))
        assertTrue("容器字体晚到后小脚本 needsPrewarm 必须立即返回真", sync.needsPrewarm(smallDoc, timeMs = 1_000L, fontsGen = 1L))
        val reloadPlan = requireNotNull(sync.planIndexedWindowLoad(smallDoc, timeMs = 1_000L, fontsGen = 1L))
        assertEquals(IndexedWindowLoadMode.FULL, reloadPlan.mode)
        val reloadBatches = requireNotNull(smallTrack.loadChunksAsBatches(reloadPlan.eventIds))

        ops.clearRecorded()
        assertNotNull(
            sync.prepare(
                document = smallDoc,
                fonts = lateFonts,
                fontsGen = 1L,
                timeMs = 1_000L,
                preloadedWindow = PreloadedAssWindow(reloadPlan, reloadBatches),
                allowDiskIo = false,
            ),
        )
        assertTrue(ops.events.contains("addFont:late_container.ttf"))
        assertFalse(sync.needsPrewarm(smallDoc, timeMs = 1_000L, fontsGen = 1L))
        assertNotNull(
            "重载后实时零 I/O 渲染必须恢复正常",
            sync.prepare(smallDoc, lateFonts, fontsGen = 1L, timeMs = 1_000L, allowDiskIo = false),
        )

        // 含脚本内封 [Fonts] 的大脚本：容器字体版本再变化时 needsScriptFontDecode 必须重新返回真以便锁外解码。
        val largeWithFontsFile = createWindowedAssFile(eventCount = 3_000, includeEmbeddedFont = true)
        val largeTrack = AssFileIndexer.index(largeWithFontsFile)
        val largeDoc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = largeTrack)
        val p0 = requireNotNull(sync.planIndexedWindowLoad(largeDoc, timeMs = 0L, fontsGen = 1L))
        assertTrue(sync.needsScriptFontDecode(largeDoc, fontsGen = 1L))
        sync.prepare(
            document = largeDoc,
            fonts = lateFonts,
            fontsGen = 1L,
            timeMs = 0L,
            preloadedWindow = PreloadedAssWindow(p0, requireNotNull(largeTrack.loadChunksAsBatches(p0.eventIds))),
            preloadedScriptFonts = largeTrack.decodeEmbeddedFonts(),
            allowDiskIo = false,
        )
        assertFalse(sync.needsScriptFontDecode(largeDoc, fontsGen = 1L))
        assertTrue("容器字体再升至 fontsGen=2L 时脚本内封字体必须再次触发锁外解码", sync.needsScriptFontDecode(largeDoc, fontsGen = 2L))
        assertTrue(sync.needsPrewarm(largeDoc, timeMs = 1_000L, fontsGen = 2L))
        assertNotNull(sync.planIndexedWindowLoad(largeDoc, timeMs = 1_000L, fontsGen = 2L))
    }

    /**
     * 复现第 `10,000ms` 处集中超过窗口条数硬上限的密集事件，在 `9,950ms` 预热截断为 `[..., 10000)` 后，
     * 验证在同一采样时刻 `9,950ms` 及 `9,960ms` 处 `needsPrewarm` 与 `planIndexedWindowLoad` 均返回假/空（彻底终止自激循环），
     * 推进至 `10,000ms` 时立即恢复为真并成功加载后续窗口。
     */
    @Test
    fun cappedDenseAssAt10s_prewarmAt9950ms_doesNotSelfLoopAndRecoversAt10s() {
        val file = tempFolder.newFile("capped_self_loop.ass")
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n")
            writer.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            for (i in 0 until 20) {
                val startMs = 9_500 + i * 20
                writer.append("Dialogue: 0,${formatAssMs(startMs)},${formatAssMs(startMs + 20)},Default,,0,0,0,,LEAD_$i\n")
            }
            for (i in 0 until 3_000) {
                writer.append("Dialogue: 0,0:00:10.00,0:00:10.50,Default,,0,0,0,,SPIKE_$i\n")
            }
        }
        val track = AssFileIndexer.index(file)
        val doc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = track)
        val tightBudget =
            AssWindowBudget(
                targetBytes = 512 * 1024,
                hardCapBytes = 1024 * 1024,
                hardCapEvents = 64,
                maxBatchBytes = 256 * 1024,
                maxBatchEvents = 64,
            )
        val tightSync = LibassTrackSync({ systemFonts }, ops, tightBudget)

        val plan9950 = requireNotNull(tightSync.planIndexedWindowLoad(doc, timeMs = 9_950L))
        assertTrue("9.95s 规划计划应被 10s 处的密集特效截断", plan9950.capped)
        assertEquals(10_000, plan9950.targetWindow.endMs)
        tightSync.prepare(
            document = doc,
            fonts = emptyList(),
            fontsGen = 0L,
            timeMs = 9_950L,
            preloadedWindow = PreloadedAssWindow(plan9950, requireNotNull(track.loadChunksAsBatches(plan9950.eventIds, tightBudget))),
            allowDiskIo = false,
        )

        assertFalse("截断窗口覆盖 9,950ms 时绝不得自激重试预热", tightSync.needsPrewarm(doc, timeMs = 9_950L))
        assertNull(tightSync.planIndexedWindowLoad(doc, timeMs = 9_950L))
        assertFalse("停留在突发墙前 9,960ms 且无法扩展右边界时同样不得自激重试", tightSync.needsPrewarm(doc, timeMs = 9_960L))
        assertNotNull(tightSync.prepare(doc, emptyList(), fontsGen = 0L, timeMs = 9_950L, allowDiskIo = false))

        assertTrue("推进越过截断边界至 10,000ms 时必须立即恢复预热", tightSync.needsPrewarm(doc, timeMs = 10_000L))
        assertNotNull(tightSync.planIndexedWindowLoad(doc, timeMs = 10_000L))
    }

    /**
     * 构造持续均匀高密度特效段（`0..30s` 共 `3,000` 条每 `10ms` 一条，小硬上限使 `0s` 窗口截断为 `[0, ~2s)`），
     * 验证在同一锚点 `0ms` 不自激循环，且当播放推进至已覆盖区间后段（仍在 `[0, curEnd)` 内、零 I/O 渲染正常命中）时，
     * 能提前触发 `needsPrewarm == true` 并产出向右扩展 `targetWindow.endMs > curEnd` 的 `FLUSH_RELOAD` 预热计划，避免撞穿右边界闪断。
     */
    @Test
    fun sustainedDenseCappedAss_prewarmsAheadBeforeHittingTruncatedRightEdge() {
        val file = tempFolder.newFile("sustained_dense_capped.ass")
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n")
            writer.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            for (i in 0 until 3_000) {
                val startMs = i * 10
                writer.append("Dialogue: 0,${formatAssMs(startMs)},${formatAssMs(startMs + 10)},Default,,0,0,0,,SUSTAINED_$i\n")
            }
        }
        val track = AssFileIndexer.index(file)
        assertFalse(track.isSmallEnoughForFullLoad())
        val doc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = track)
        val tightBudget =
            AssWindowBudget(
                targetBytes = 512 * 1024,
                hardCapBytes = 1024 * 1024,
                hardCapEvents = 200,
                maxBatchBytes = 256 * 1024,
                maxBatchEvents = 200,
            )
        val tightSync = LibassTrackSync({ systemFonts }, ops, tightBudget)

        val plan0 = requireNotNull(tightSync.planIndexedWindowLoad(doc, timeMs = 0L))
        assertTrue(plan0.capped)
        val curEnd = plan0.targetWindow.endMs
        assertTrue("首窗口应在约 2s 处发生截断，实际=$curEnd", curEnd in 1_500..2_500)
        tightSync.prepare(
            document = doc,
            fonts = emptyList(),
            fontsGen = 0L,
            timeMs = 0L,
            preloadedWindow = PreloadedAssWindow(plan0, requireNotNull(track.loadChunksAsBatches(plan0.eventIds, tightBudget))),
            allowDiskIo = false,
        )

        assertFalse(tightSync.needsPrewarm(doc, timeMs = 0L))
        assertNull(tightSync.planIndexedWindowLoad(doc, timeMs = 0L))

        val lookaheadTimeMs = (curEnd - 400).toLong()
        assertNotNull(
            "触达右边界前实时零 I/O 渲染必须持续命中无闪断",
            tightSync.prepare(doc, emptyList(), fontsGen = 0L, timeMs = lookaheadTimeMs, allowDiskIo = false),
        )
        assertTrue("持续高密度段在已覆盖窗口后段必须提前触发预热", tightSync.needsPrewarm(doc, timeMs = lookaheadTimeMs))
        val aheadPlan = requireNotNull(tightSync.planIndexedWindowLoad(doc, timeMs = lookaheadTimeMs))
        assertEquals(IndexedWindowLoadMode.FLUSH_RELOAD, aheadPlan.mode)
        assertTrue(
            "提前预热计划的新右边界 ${aheadPlan.targetWindow.endMs} 必须严格扩展超过当前 $curEnd",
            aheadPlan.targetWindow.endMs > curEnd,
        )
    }

    /**
     * 复现 `0..5s` 片头对白、`20..21s` 关键对白与 `22..23s` 超硬上限密集特效，先在 `0s` 预热、再推进至 `22.5s` 触发重载，
     * 验证因超出预算自动回落 `FLUSH_RELOAD` 并将左边界精确收缩至 `>= 21,000ms`；
     * 随后回退至 `20.5s` 时 `needsPrewarm` 为真，重载后 `20..21s` 关键对白被完整装入原生会话不漏字。
     */
    @Test
    fun forwardAdvanceIntoDenseBurst_dropsLeftDialogueViaFlushReload_seekBackReloadsDialogue() {
        val file = tempFolder.newFile("forward_left_boundary.ass")
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n")
            writer.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            writer.append("Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,INTRO_LINE\n")
            writer.append("Dialogue: 0,0:00:20.00,0:00:21.00,Default,,0,0,0,,CRITICAL_20S_LINE\n")
            for (i in 0 until 2_600) {
                val startMs = 22_000 + (i * 1_000) / 2_600
                writer.append("Dialogue: 0,${formatAssMs(startMs)},${formatAssMs(startMs + 80)},Default,,0,0,0,,BURST_$i\n")
            }
        }
        val track = AssFileIndexer.index(file)
        val critical20sId = 1
        val doc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = track)
        val tightBudget =
            AssWindowBudget(
                targetBytes = 512 * 1024,
                hardCapBytes = 1024 * 1024,
                hardCapEvents = 120,
                maxBatchBytes = 256 * 1024,
                maxBatchEvents = 120,
            )
        val tightSync = LibassTrackSync({ systemFonts }, ops, tightBudget)

        tightSync.prepare(doc, emptyList(), fontsGen = 0L, timeMs = 0L)

        val planAt22500 = requireNotNull(tightSync.planIndexedWindowLoad(doc, timeMs = 22_500L))
        assertEquals(IndexedWindowLoadMode.FLUSH_RELOAD, planAt22500.mode)
        assertTrue(planAt22500.capped)
        assertTrue(
            "被丢弃的 20..21s 对白必须将左边界收缩至 >= 21,000ms，实际=${planAt22500.targetWindow.startMs}",
            planAt22500.targetWindow.startMs >= 21_000,
        )
        tightSync.prepare(
            document = doc,
            fonts = emptyList(),
            fontsGen = 0L,
            timeMs = 22_500L,
            preloadedWindow = PreloadedAssWindow(planAt22500, requireNotNull(track.loadChunksAsBatches(planAt22500.eventIds, tightBudget))),
            allowDiskIo = false,
        )

        assertNull(
            "20.5s 未覆盖时零 I/O 实时渲染不得误判已覆盖",
            tightSync.prepare(doc, emptyList(), fontsGen = 0L, timeMs = 20_500L, allowDiskIo = false),
        )
        assertTrue("回退至 20.5s 必须触发预热重装", tightSync.needsPrewarm(doc, timeMs = 20_500L))
        ops.clearRecorded()
        tightSync.prepare(doc, emptyList(), fontsGen = 0L, timeMs = 20_500L)
        assertTrue("回退重载必须完整灌入 20..21s 的关键对白", ops.allBatchReadOrders.contains(critical20sId))
    }

    /**
     * 复现每隔 `10s` 出现一条大字节常驻长事件（持续至 `120s`），依次在 `0s -> 10s -> 20s -> 30s` 正向推进预热，
     * 验证未超限时采用 `FORWARD_SLIDE`，当修剪后存活保留事件 + 新增事件突破 `hardCapBytes` 时自动放弃滑窗
     * 转走 `FLUSH_RELOAD`（调用 `flushEvents`），且每一步模拟原生轨道驻留事件总字节严格不超过 `hardCapBytes`。
     */
    @Test
    fun forwardSlide_accumulatedLongRetainedEventsExceedingByteCap_fallsBackToFlushReloadWithinCap() {
        val heavyPayload = "P".repeat(3_900)
        val file = tempFolder.newFile("forward_slide_retained_cap.ass")
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n")
            writer.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            for (idx in 0 until 5) {
                val startMs = idx * 10_000
                writer.append("Dialogue: 1,${formatAssMs(startMs)},0:02:00.00,Default,,0,0,0,,LONG_${idx}_$heavyPayload\n")
            }
            for (i in 0 until 2_600) {
                val startMs = 60_000 + (i * 55_000L / 2_600L).toInt()
                writer.append("Dialogue: 0,${formatAssMs(startMs)},${formatAssMs(startMs + 20)},Default,,0,0,0,,s\n")
            }
        }
        val track = AssFileIndexer.index(file)
        assertFalse(track.isSmallEnoughForFullLoad())
        val doc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = track)

        val budget =
            AssWindowBudget(
                targetBytes = 10_000L,
                hardCapBytes = 14_000L,
                hardCapEvents = 2_000,
                maxBatchBytes = 8_000,
                maxBatchEvents = 512,
            )
        val tightSync = LibassTrackSync({ systemFonts }, ops, budget)
        val nativeResidentIds = linkedSetOf<Int>()
        var observedForwardSlide = false
        var observedFlushFallback = false

        val timelineSteps = listOf(0L, 10_000L, 20_000L, 30_000L)
        for (tMs in timelineSteps) {
            val plan = tightSync.planIndexedWindowLoad(doc, timeMs = tMs) ?: continue
            if (plan.mode == IndexedWindowLoadMode.FORWARD_SLIDE) observedForwardSlide = true
            if (plan.mode == IndexedWindowLoadMode.FLUSH_RELOAD && tMs > 0L) observedFlushFallback = true

            ops.clearRecorded()
            tightSync.prepare(
                document = doc,
                fonts = emptyList(),
                fontsGen = 0L,
                timeMs = tMs,
                preloadedWindow = PreloadedAssWindow(plan, requireNotNull(track.loadChunksAsBatches(plan.eventIds, budget))),
                allowDiskIo = false,
            )
            if (ops.events.contains("flushEvents")) {
                nativeResidentIds.clear()
            }
            for (deadline in ops.pruneDeadlines) {
                nativeResidentIds.removeAll { id -> track.endMsOf(id).toLong() < deadline }
            }
            nativeResidentIds.addAll(ops.allBatchReadOrders)
            val residentBytes = nativeResidentIds.sumOf { id -> track.byteLengthOf(id).toLong() }
            assertTrue(
                "时刻 ${tMs}ms 提交后原生驻留总字节 $residentBytes 必须严格 <= hardCapBytes(${budget.hardCapBytes})",
                residentBytes <= budget.hardCapBytes,
            )
        }
        assertTrue("未超硬预算阶段应正常走零 flush 正向滑窗", observedForwardSlide)
        assertTrue("保留长事件累积突破字节硬上限时必须回落 FLUSH_RELOAD 整体裁剪", observedFlushFallback)
    }

    private fun createWindowedAssFile(
        eventCount: Int,
        includeEmbeddedFont: Boolean,
    ): File {
        val file = tempFolder.newFile("window_plan_${eventCount}_$includeEmbeddedFont.ass")
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n")
            if (includeEmbeddedFont) {
                writer.append("[Fonts]\nfontname: script_custom.ttf\n!!!!####\n")
            }
            writer.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            for (i in 0 until eventCount) {
                val startMs = (i * 120_000L / eventCount).toInt()
                writer.append("Dialogue: 0,${formatAssMs(startMs)},${formatAssMs(startMs + 500)},Default,,0,0,0,,E_$i\n")
            }
        }
        return file
    }

    private fun formatAssMs(ms: Int): String {
        val cs = ms / 10
        val sec = cs / 100
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", sec / 3600, (sec / 60) % 60, sec % 60, cs % 100)
    }

    /** 记录窗口规划与原生轨道提交事件的轻量测试替身。 */
    private class WindowPlanRecordingOps : LibassSessionOps {
        val events = mutableListOf<String>()
        val pruneDeadlines = mutableListOf<Long>()
        val allBatchReadOrders = mutableListOf<Int>()

        fun clearRecorded() {
            events.clear()
            pruneDeadlines.clear()
            allBatchReadOrders.clear()
        }

        override fun createSession(systemFonts: LibassSystemFontConfig): Long = 1L

        override fun releaseSession(handle: Long) = Unit

        override fun clearFonts(handle: Long) {
            events += "clearFonts"
        }

        override fun addFont(
            handle: Long,
            name: String,
            data: ByteArray,
        ) {
            events += "addFont:$name"
        }

        override fun refreshFonts(handle: Long) {
            events += "refreshFonts"
        }

        override fun loadScript(
            handle: Long,
            scriptUtf8: ByteArray,
        ): Boolean = true

        override fun initStreamTrack(
            handle: Long,
            codecPrivateUtf8: ByteArray,
        ): Boolean {
            events += "init"
            return true
        }

        override fun processChunk(
            handle: Long,
            chunkUtf8: ByteArray,
            startMs: Long,
            durationMs: Long,
        ) = Unit

        override fun processChunksBatch(
            handle: Long,
            batch: AssChunkBatch,
        ) {
            events += "batch:${batch.count}"
            for (i in 0 until batch.count) {
                val off = batch.offsetsAndLengths[i * 2]
                val len = batch.offsetsAndLengths[i * 2 + 1]
                val chunk = String(batch.utf8Bytes, off, len, Charsets.UTF_8)
                allBatchReadOrders += chunk.substringBefore(',').toInt()
            }
        }

        override fun processDialogue(
            handle: Long,
            lineUtf8: ByteArray,
        ) = Unit

        override fun pruneEvents(
            handle: Long,
            deadlineMs: Long,
        ) {
            pruneDeadlines += deadlineMs
            events += "prune:$deadlineMs"
        }

        override fun flushEvents(handle: Long) {
            events += "flushEvents"
        }
    }
}
