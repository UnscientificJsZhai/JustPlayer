package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.player.ffmpeg.LibassSystemFontConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

/** 验证 [SharedLibassSession] 在锁外预热期间发生关闭或重置时的生命周期防护语义。 */
class SharedLibassSessionTest {
    /** 每个测试独立的临时目录，结束后自动清理。 */
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val systemFonts =
        LibassSystemFontConfig(fontsDir = "/fonts", defaultFontPath = "/fonts/default.ttf", defaultFamily = "sans-serif")

    /**
     * 在 `prewarm` 锁外磁盘读取完成、即将二次加锁提交前触发 `close()`，
     * 验证滞后的预热提交被拒绝，绝不会在关闭后重新调用 `createSession` 或灌入轨道数据造成原生泄漏。
     */
    @Test
    fun prewarm_whenClosedDuringDiskLoad_rejectsStaleCommitWithoutRecreatingSession() {
        val ops = RecordingOps()
        val session = SharedLibassSession({ systemFonts }, ops)
        val doc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = AssFileIndexer.index(createAssFile("close_race.ass")))

        session.prewarm(
            document = doc,
            fonts = emptyList(),
            fontsGen = 0L,
            timeMs = 0L,
            onAfterDiskLoad = { session.close() },
        )

        assertTrue("关闭后滞后 prewarm 绝不得重新创建原生会话", ops.createdCount == 0)
        assertTrue("关闭后滞后 prewarm 绝不得提交任何字体或轨道操作", ops.events.isEmpty())
    }

    /**
     * 会话已预热轨道 A 后发起轨道 B 预热，并在锁外磁盘读取结束前触发 `resetTrackAndFonts()`，
     * 验证轨道 B 的过期预热批次被丢弃，不会在重置后将旧数据重新写入会话。
     */
    @Test
    fun prewarm_whenResetDuringDiskLoad_dropsStaleCommitWithoutPollutingResetSession() {
        val ops = RecordingOps()
        val session = SharedLibassSession({ systemFonts }, ops)
        val docA = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = AssFileIndexer.index(createAssFile("track_a.ass")))
        val docB = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = AssFileIndexer.index(createAssFile("track_b.ass")))

        session.prewarm(docA, emptyList(), fontsGen = 0L, timeMs = 0L)
        assertEquals(1, ops.createdCount)
        assertTrue(ops.events.contains("init"))
        ops.events.clear()

        session.prewarm(
            document = docB,
            fonts = emptyList(),
            fontsGen = 0L,
            timeMs = 10_000L,
            onAfterDiskLoad = { session.resetTrackAndFonts() },
        )

        assertEquals("重置后仅应记录 clearFonts，过期 prewarm 提交必须被丢弃", listOf("clearFonts"), ops.events)
        assertTrue("重置后下次查询应重新需要预热", session.needsPrewarm(docB, 10_000L))
    }

    /**
     * 对已关闭的 [SharedLibassSession] 重复调用 `close()`、`needsPrewarm` 与 `prewarm`，
     * 验证均安全短路返回且不会重复释放或重建原生会话。
     */
    @Test
    fun closedSession_rejectsSubsequentNeedsPrewarmPrewarmAndDuplicateClose() {
        val ops = RecordingOps()
        val session = SharedLibassSession({ systemFonts }, ops)
        val doc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = AssFileIndexer.index(createAssFile("closed.ass")))

        session.prewarm(doc, emptyList(), fontsGen = 0L, timeMs = 0L)
        session.close()
        session.close()
        ops.events.clear()

        assertFalse(session.needsPrewarm(doc, 0L))
        assertFalse(session.prewarm(doc, emptyList(), fontsGen = 0L, timeMs = 5_000L))

        assertEquals(1, ops.createdCount)
        assertEquals(1, ops.releasedCount)
        assertTrue(ops.events.isEmpty())
    }

    /**
     * 未预热磁盘索引 ASS 窗口时以 `allowDiskIo = false` 调用 `renderReusable`，即使底层文件已删除也必须
     * 零磁盘访问直接返回 `RENDER_EMPTY`；协作取消的 `prewarm` 返回假且不提交任何原生调用；
     * 正常预热后删除底层文件再检查该覆盖区间，确认窗口已就绪无需二次触盘。
     */
    @Test
    fun renderReusable_withAllowDiskIoFalse_neverReadsDiskOnUnprewarmedWindowAndRespectsCooperativeCancel() {
        val ops = RecordingOps()
        val session = SharedLibassSession({ systemFonts }, ops)
        val file = createAssFile("no_main_disk_io.ass")
        val doc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = AssFileIndexer.index(file))

        // 1. 未预热时 allowDiskIo = false：零原生调用、零磁盘读取、立即返回 RENDER_EMPTY 清空旧残影。
        val unprewarmed =
            session.renderReusable(
                document = doc,
                fonts = emptyList(),
                fontsGen = 0L,
                timeMs = 10_000L,
                frameW = 640,
                frameH = 360,
                storageW = 640,
                storageH = 360,
                forceRedraw = false,
                allowDiskIo = false,
            )
        assertEquals(com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge.RENDER_EMPTY, unprewarmed.status)
        assertTrue("主线程未预热渲染不得触发任何原生加载或磁盘读取", ops.events.isEmpty())

        // 2. 协作取消的 prewarm 直接返回 false 且不向原生会话提交数据。
        val cancelledCommit =
            session.prewarm(
                document = doc,
                fonts = emptyList(),
                fontsGen = 0L,
                timeMs = 10_000L,
                isCancelled = { true },
            )
        assertFalse("被取消的 prewarm 必须返回 false", cancelledCommit)
        assertTrue(ops.events.isEmpty())

        // 3. 后台正常预热提交后返回 true，删除磁盘文件后窗口内仍无需再预热。
        val committed = session.prewarm(doc, emptyList(), fontsGen = 0L, timeMs = 10_000L)
        assertTrue(committed)
        assertTrue(file.delete())
        assertFalse("预热窗口内无需再触盘预热", session.needsPrewarm(doc, 10_000L))

        // 4. 越界到未预热时刻 90s 且底层文件已删除：allowDiskIo = false 仍安全返回 RENDER_EMPTY 不抛异常。
        ops.events.clear()
        val outOfWindow =
            session.renderReusable(
                document = doc,
                fonts = emptyList(),
                fontsGen = 0L,
                timeMs = 90_000L,
                frameW = 640,
                frameH = 360,
                storageW = 640,
                storageH = 360,
                forceRedraw = false,
                allowDiskIo = false,
            )
        assertEquals(com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge.RENDER_EMPTY, outOfWindow.status)
        assertTrue("越界未预热且 allowDiskIo=false 时不得执行任何原生事件同步", ops.events.isEmpty())
    }

    /**
     * 在共享会话完成 `fontsGen = 0L` 预热后模拟容器字体晚到升级为 `fontsGen = 1L`，
     * 验证 `needsPrewarm(..., fontsGen = 1L)` 为真、后台 `prewarm(..., fontsGen = 1L)` 锁外重解码脚本 `[Fonts]` 并注入新容器字体与轨道，
     * 完成后 `needsPrewarm(..., fontsGen = 1L)` 归假。
     */
    @Test
    fun lateContainerFonts_onSharedSession_redecodesScriptFontsOffLockAndReloadsTrack() {
        val ops = RecordingOps()
        val session = SharedLibassSession({ systemFonts }, ops)
        val file = tempFolder.newFile("late_fonts_shared.ass")
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n")
            writer.append("[Fonts]\nfontname: embedded_script.ttf\n!!!!####\n")
            writer.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            writer.append("Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,SMALL_LINE\n")
        }
        val doc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = AssFileIndexer.index(file))

        // 1. fontsGen = 0L 完成首次预热。
        assertTrue(session.prewarm(doc, emptyList(), fontsGen = 0L, timeMs = 1_000L))
        assertFalse(session.needsPrewarm(doc, timeMs = 1_000L, fontsGen = 0L))

        // 2. 容器字体晚到升级 fontsGen = 1L：needsPrewarm 立即变真，再次 prewarm 须重注入容器字体与脚本字体并重装轨道。
        assertTrue(session.needsPrewarm(doc, timeMs = 1_000L, fontsGen = 1L))
        ops.events.clear()
        val lateFont = EmbeddedFontAttachment("container_late.ttf", byteArrayOf(1, 2, 3))
        assertTrue(session.prewarm(doc, listOf(lateFont), fontsGen = 1L, timeMs = 1_000L))
        assertTrue(ops.events.contains("addFont:container_late.ttf"))
        assertTrue(ops.events.contains("addFont:embedded_script.ttf"))
        assertTrue(ops.events.any { it.startsWith("batch:") })
        assertFalse(session.needsPrewarm(doc, timeMs = 1_000L, fontsGen = 1L))
    }

    private fun createAssFile(name: String): File {
        val file = tempFolder.newFile(name)
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n")
            writer.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            for (i in 0 until 2_600) {
                val startMs = i * 40
                writer.append("Dialogue: 0,${formatAssMs(startMs)},${formatAssMs(startMs + 30)},Default,,0,0,0,,LINE_$i\n")
            }
        }
        return file
    }

    private fun formatAssMs(ms: Int): String {
        val cs = ms / 10
        val sec = cs / 100
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", sec / 3600, (sec / 60) % 60, sec % 60, cs % 100)
    }

    /** 记录原生会话生命周期与轨道提交事件的轻量测试替身。 */
    private class RecordingOps : LibassSessionOps {
        var createdCount = 0
        var releasedCount = 0
        val events = mutableListOf<String>()

        override fun createSession(systemFonts: LibassSystemFontConfig): Long {
            createdCount++
            return createdCount.toLong()
        }

        override fun releaseSession(handle: Long) {
            releasedCount++
        }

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
        ): Boolean {
            events += "load"
            return true
        }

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
        ) {
            events += "chunk"
        }

        override fun processChunksBatch(
            handle: Long,
            batch: AssChunkBatch,
        ) {
            events += "batch:${batch.count}"
        }

        override fun processDialogue(
            handle: Long,
            lineUtf8: ByteArray,
        ) {
            events += "dialogue"
        }

        override fun pruneEvents(
            handle: Long,
            deadlineMs: Long,
        ) {
            events += "prune:$deadlineMs"
        }

        override fun flushEvents(handle: Long) {
            events += "flushEvents"
        }
    }
}
