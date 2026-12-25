package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.player.ffmpeg.LibassSystemFontConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

/** 用记录调用的原生会话替身验证 [LibassTrackSync] 的会话懒创建、字体同步、磁盘窗口滑窗与流式增量同步策略。 */
class LibassTrackSyncTest {
    /** 每个测试独立的临时目录，结束后自动清理。 */
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val systemFonts =
        LibassSystemFontConfig(fontsDir = "/fonts", defaultFontPath = "/fonts/default.ttf", defaultFamily = "sans-serif")
    private val ops = RecordingSessionOps()
    private val sync = LibassTrackSync({ systemFonts }, ops)

    /** 连续两次准备渲染时，只用系统字体配置创建一次原生会话。 */
    @Test
    fun prepare_calledTwice_createsSessionOnceWithSystemFonts() {
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        assertEquals(listOf(systemFonts), ops.createdWith)
    }

    /** 原生会话创建失败时返回空，且不加载任何轨道。 */
    @Test
    fun prepare_sessionCreationFails_returnsNullWithoutLoadingTrack() {
        ops.nextHandle = 0L

        val prepared = sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        assertNull(prepared)
        assertTrue(ops.events.none { it.startsWith("load") })
    }

    /** 首次准备时会同步字体，因此要求强制重绘。 */
    @Test
    fun prepare_firstCall_requestsForceRedraw() {
        val prepared = sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        assertEquals(LibassPreparedTrack(handle = SESSION, forceRedraw = true), prepared)
    }

    /** 脚本与字体代数均未变化时，第二次准备不重新加载脚本。 */
    @Test
    fun prepare_unchangedScriptAndFonts_doesNotReloadScript() {
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        assertEquals(listOf("load:A"), ops.events.filter { it.startsWith("load") })
    }

    /** 脚本与字体代数均未变化时，第二次准备不要求强制重绘。 */
    @Test
    fun prepare_unchangedScriptAndFonts_returnsNoForceRedraw() {
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        val prepared = sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        assertFalse(checkNotNull(prepared).forceRedraw)
    }

    /** 脚本文本变化时重新加载新脚本。 */
    @Test
    fun prepare_changedScriptText_loadsNewScript() {
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        sync.prepare(scriptDocument("B"), emptyList(), fontsGen = 0L)

        assertEquals(listOf("load:A", "load:B"), ops.events.filter { it.startsWith("load") })
    }

    /** 字体代数变化时，先清空再逐个注入内封字体，最后刷新字体选择器。 */
    @Test
    fun prepare_newFontsGen_reinjectsAllFontsThenRefreshes() {
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)
        ops.events.clear()

        sync.prepare(scriptDocument("A"), listOf(font("a.ttf"), font("b.otf")), fontsGen = 1L)

        assertEquals(
            listOf("clearFonts", "addFont:a.ttf", "addFont:b.otf", "refreshFonts"),
            ops.events.takeWhile { !it.startsWith("load") },
        )
    }

    /** 字体代数变化时，即使脚本未变也重新加载脚本并要求强制重绘。 */
    @Test
    fun prepare_newFontsGenWithSameScript_reloadsScriptAndForcesRedraw() {
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)
        ops.events.clear()

        val prepared = sync.prepare(scriptDocument("A"), listOf(font("a.ttf")), fontsGen = 1L)

        assertTrue(checkNotNull(prepared).forceRedraw)
        assertEquals(listOf("load:A"), ops.events.filter { it.startsWith("load") })
    }

    /** 新字体代数对应空字体列表时，只清空字体而不刷新字体选择器。 */
    @Test
    fun prepare_emptyFontList_clearsFontsWithoutRefresh() {
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        assertEquals(listOf("clearFonts", "load:A"), ops.events)
    }

    /** 脚本加载失败时返回空，且下次准备会重试加载同一脚本。 */
    @Test
    fun prepare_scriptLoadFails_returnsNullAndRetriesOnNextCall() {
        ops.loadSucceeds = false
        val failed = sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)
        ops.loadSucceeds = true

        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        assertNull(failed)
        assertEquals(listOf("load:A", "load:A"), ops.events.filter { it.startsWith("load") })
    }

    /** 文档既无完整脚本也无流式缓冲时返回空。 */
    @Test
    fun prepare_documentWithoutAssTrack_returnsNull() {
        val prepared = sync.prepare(SubtitleDocument(SubtitleFormatKind.ASS_SSA), emptyList(), fontsGen = 0L)

        assertNull(prepared)
    }

    /** 流式轨道初始化失败时返回空，且不推送任何数据包。 */
    @Test
    fun prepare_streamTrackInitFails_returnsNullWithoutPushingPackets() {
        val buffer = streamBuffer().apply { appendChunk("1,0,Default,,0,0,0,,第一句", startMs = 1_000L) }
        ops.initSucceeds = false

        val prepared = sync.prepare(streamDocument(buffer), emptyList(), fontsGen = 0L)

        assertNull(prepared)
        assertTrue(ops.events.none { it.startsWith("chunk") })
    }

    /** 流式缓冲新增数据包后再次准备，只推送尚未推送过的新包。 */
    @Test
    fun prepare_streamBufferGrows_pushesOnlyNewPackets() {
        val buffer = streamBuffer().apply { appendChunk("1,0,Default,,0,0,0,,第一句", startMs = 1_000L) }
        sync.prepare(streamDocument(buffer), emptyList(), fontsGen = 0L)
        buffer.appendChunk("2,0,Default,,0,0,0,,第二句", startMs = 3_000L)

        sync.prepare(streamDocument(buffer), emptyList(), fontsGen = 0L)

        assertEquals(
            listOf("chunk:1,0,Default,,0,0,0,,第一句@1000", "chunk:2,0,Default,,0,0,0,,第二句@3000"),
            ops.events.filter { it.startsWith("chunk") },
        )
    }

    /** 完整 `Dialogue:` 行按对白行推送，Matroska 原始块按块推送。 */
    @Test
    fun prepare_mixedStreamPackets_dispatchesDialogueLinesAndChunksSeparately() {
        val dialogue = "Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,完整行"
        val buffer =
            streamBuffer().apply {
                appendPacket(dialogue, startUs = 1_000_000L, fallbackDurationUs = 1_000_000L)
                appendChunk("3,0,Default,,0,0,0,,原始块", startMs = 5_000L)
            }

        sync.prepare(streamDocument(buffer), emptyList(), fontsGen = 0L)

        assertEquals(
            listOf("dialogue:$dialogue", "chunk:3,0,Default,,0,0,0,,原始块@5000"),
            ops.events.filter { it.startsWith("dialogue") || it.startsWith("chunk") },
        )
    }

    /** 流式缓冲被清空（Seek）后再次准备，先清空原生事件再推送清空后收到的数据包。 */
    @Test
    fun prepare_streamBufferFlushed_flushesNativeEventsBeforeRepushing() {
        val buffer = streamBuffer().apply { appendChunk("1,0,Default,,0,0,0,,旧台词", startMs = 1_000L) }
        sync.prepare(streamDocument(buffer), emptyList(), fontsGen = 0L)
        buffer.flush()
        buffer.appendChunk("9,0,Default,,0,0,0,,新台词", startMs = 60_000L)
        ops.events.clear()

        sync.prepare(streamDocument(buffer), emptyList(), fontsGen = 0L)

        assertEquals(listOf("flushEvents", "chunk:9,0,Default,,0,0,0,,新台词@60000"), ops.events)
    }

    /**
     * 连续向 [EmbeddedAssStreamBuffer] 推送超过 4,096 的 9,000 条流式内嵌包及一条横跨全片的长跨度常驻包，
     * 分批调用 `prepare` 同步，验证每条新包（含第 4,097~9,000 条）零漏推、常驻长跨度包不被淘汰且联动调用 `pruneEvents`。
     */
    @Test
    fun prepare_embeddedAssStreamOver8192Packets_neverStallsPreservesLongSpanAndPrunes() {
        val buffer = streamBuffer()
        buffer.appendPacket("0,0,Default,,0,0,0,,FULL_PERSISTENT", startUs = 0L, fallbackDurationUs = 600_000_000L)
        val doc = streamDocument(buffer)
        sync.prepare(doc, emptyList(), fontsGen = 0L)

        var totalPushed = 1
        for (i in 1..9_000) {
            val startUs = i * 50_000L
            buffer.appendPacket("$i,0,Default,,0,0,0,,LINE_$i", startUs = startUs, fallbackDurationUs = 1_000_000L)
            if (i % 500 == 0) {
                ops.events.clear()
                sync.prepare(doc, emptyList(), fontsGen = 0L)
                val pushedThisBatch = ops.events.count { it.startsWith("chunk:") }
                assertEquals("第 $i 条批次不应漏推任何新包", 500, pushedThisBatch)
                totalPushed += pushedThisBatch
            }
        }
        assertEquals(9_001, totalPushed)
        assertTrue("超过缓冲区上限时应联动原生 pruneEvents 修剪过期事件", ops.pruneDeadlines.isNotEmpty())
        val activeAtEnd = buffer.activePacketsAt(450_000L)
        assertTrue(
            "全片常驻长跨度包在过期淘汰后必须仍保留在缓冲中",
            activeAtEnd.any { it.payload.contains("FULL_PERSISTENT") },
        )
    }

    /**
     * 对包含 3,000 条事件与全片常驻特效（`ReadOrder = 0`）的磁盘窗口化 [IndexedAssTrack] 依次执行起播、
     * 滞回区命中、正向滑窗、大跨度 Seek 与反向回退，验证命中零 I/O、正向滑窗 `pruneEvents` 零 flush、
     * Seek/反向越界 `flushEvents` 后 100% 重装常驻特效且所有批次严格按 `ReadOrder` 升序排列。
     */
    @Test
    fun prepare_indexedAssTrack_hysteresisHitForwardSlideAndSeekReloadPreservesLongSpanAndReadOrder() {
        val file = createLargeWindowedAssFile(eventCount = 3_000, includeEmbeddedFont = false)
        val track = AssFileIndexer.index(file)
        assertFalse(track.isSmallEnoughForFullLoad())
        val doc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = track)

        // 1. 起播加载首窗口
        sync.prepare(doc, emptyList(), fontsGen = 0L, timeMs = 0L)
        assertTrue(ops.events.contains("init"))
        assertTrue(ops.events.none { it == "flushEvents" })
        assertTrue("首窗口必须包含常驻特效 ReadOrder=0", ops.lastBatchReadOrders.firstOrNull() == 0)
        assertStrictlyAscending(ops.lastBatchReadOrders)

        // 2. 滞回安全区内命中：零 flush、零 prune、零 batch
        ops.clearRecorded()
        sync.prepare(doc, emptyList(), fontsGen = 0L, timeMs = 6_000L)
        assertTrue("滞回区命中不应产生任何原生事件操作，实际=${ops.events}", ops.events.isEmpty())

        // 3. 正向推进越过触发水位线：触发 pruneEvents + 增量灌包，零 flushEvents
        ops.clearRecorded()
        sync.prepare(doc, emptyList(), fontsGen = 0L, timeMs = 14_000L)
        assertTrue("正向滑窗不应触发 flushEvents", ops.events.none { it == "flushEvents" })
        assertTrue("正向滑窗应触发 pruneEvents", ops.pruneDeadlines.isNotEmpty())
        assertTrue("正向滑窗应增量灌入新事件", ops.lastBatchReadOrders.isNotEmpty())
        assertStrictlyAscending(ops.lastBatchReadOrders)

        // 4. 大跨度 Seek 至 90s：触发 flushEvents 并 100% 重装常驻特效 ReadOrder=0
        ops.clearRecorded()
        sync.prepare(doc, emptyList(), fontsGen = 0L, timeMs = 90_000L)
        assertEquals(listOf("flushEvents"), ops.events.filter { it == "flushEvents" })
        assertEquals("Seek 重装必须保活全片常驻特效 ReadOrder=0", 0, ops.lastBatchReadOrders.first())
        assertStrictlyAscending(ops.lastBatchReadOrders)

        // 5. 反向越过窗口左边界回退至 5s：触发 flushEvents 并保活常驻特效 ReadOrder=0
        ops.clearRecorded()
        sync.prepare(doc, emptyList(), fontsGen = 0L, timeMs = 5_000L)
        assertEquals(listOf("flushEvents"), ops.events.filter { it == "flushEvents" })
        assertEquals("反向越界重装必须保活全片常驻特效 ReadOrder=0", 0, ops.lastBatchReadOrders.first())
        assertStrictlyAscending(ops.lastBatchReadOrders)
    }

    /**
     * 验证包含 `[Fonts]` 的磁盘索引轨道在多次 Seek `flushEvents` 期间持续保留已注入字体不触发 `clearFonts`，
     * 切换至无内封字体轨道时正确清理，且在两个无内封字体文档之间切换时不误触发 `clearFonts`。
     */
    @Test
    fun prepare_indexedAssTrackEmbeddedFonts_surviveFlushAndAvoidSpuriousClearOnFontlessSwitch() {
        val withFontsFile = createLargeWindowedAssFile(eventCount = 3_000, includeEmbeddedFont = true)
        val withFontsDoc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = AssFileIndexer.index(withFontsFile))
        val noFontsFile = createLargeWindowedAssFile(eventCount = 3_000, includeEmbeddedFont = false)
        val noFontsDoc = SubtitleDocument(SubtitleFormatKind.ASS_SSA, indexedAssTrack = AssFileIndexer.index(noFontsFile))

        // 首次加载含 [Fonts] 的轨道：注入脚本字体并刷新
        sync.prepare(withFontsDoc, listOf(font("container.ttf")), fontsGen = 1L, timeMs = 0L)
        assertEquals(
            listOf("clearFonts", "addFont:container.ttf", "addFont:script_custom.ttf", "refreshFonts"),
            ops.events.take(4),
        )

        // 多次 Seek 触发 flushEvents，绝不调用 clearFonts
        ops.clearRecorded()
        sync.prepare(withFontsDoc, listOf(font("container.ttf")), fontsGen = 1L, timeMs = 80_000L)
        sync.prepare(withFontsDoc, listOf(font("container.ttf")), fontsGen = 1L, timeMs = 10_000L)
        assertTrue("同一轨道 Seek 不得清空字体", ops.events.none { it == "clearFonts" })

        // 切换到无 [Fonts] 轨道：执行一次 clearFonts，仅保留容器字体
        ops.clearRecorded()
        sync.prepare(noFontsDoc, listOf(font("container.ttf")), fontsGen = 1L, timeMs = 0L)
        assertEquals(
            listOf("clearFonts", "addFont:container.ttf", "refreshFonts"),
            ops.events.take(3),
        )

        // 无 [Fonts] 的窗口化轨道与暂停临时 rawAssScript 交替切换：绝不误触发 clearFonts
        ops.clearRecorded()
        sync.prepare(scriptDocument("PAUSED_SIDECAR"), listOf(font("container.ttf")), fontsGen = 1L, timeMs = 1_000L)
        assertTrue("无内封字体文档交替共享会话不得误触发 clearFonts", ops.events.none { it == "clearFonts" })
    }

    /** 重置已有会话时清空原生内封字体，不释放会话。 */
    @Test
    fun reset_existingSession_clearsNativeFontsWithoutRelease() {
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)
        ops.events.clear()

        sync.reset()

        assertEquals(listOf("clearFonts"), ops.events)
    }

    /** 重置后再次准备时复用原会话，但重新同步字体并重新加载脚本。 */
    @Test
    fun reset_thenPrepare_reusesSessionAndReloadsScript() {
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)
        sync.reset()
        ops.events.clear()

        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        assertEquals(1, ops.createdWith.size)
        assertEquals(listOf("clearFonts", "load:A"), ops.events)
    }

    /** 释放后再次准备时创建新的原生会话。 */
    @Test
    fun release_thenPrepare_releasesOldSessionAndCreatesNewOne() {
        sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)
        sync.release()
        ops.nextHandle = SESSION + 1

        val prepared = sync.prepare(scriptDocument("A"), emptyList(), fontsGen = 0L)

        assertEquals(listOf(SESSION), ops.releasedHandles)
        assertEquals(SESSION + 1, prepared?.handle)
    }

    /** 尚未创建会话时释放不调用原生释放。 */
    @Test
    fun release_withoutSession_doesNotCallNativeRelease() {
        sync.release()

        assertTrue(ops.releasedHandles.isEmpty())
    }

    private fun createLargeWindowedAssFile(
        eventCount: Int,
        includeEmbeddedFont: Boolean,
    ): File {
        val file = tempFolder.newFile("windowed_${eventCount}_$includeEmbeddedFont.ass")
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("[Script Info]\nScriptType: v4.00+\nPlayResX: 1280\nPlayResY: 720\n")
            if (includeEmbeddedFont) {
                writer.append("[Fonts]\nfontname: script_custom.ttf\n!!!!####\n")
            }
            writer.append(
                "[V4+ Styles]\n" +
                    "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, " +
                    "Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, " +
                    "Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n" +
                    "Style: Default,Sans,36,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,2,0,2,10,10,10,1\n",
            )
            writer.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            writer.append("Dialogue: 1,0:00:00.00,0:02:00.00,Default,,0,0,0,,PERSISTENT_BANNER\n")
            for (i in 1 until eventCount) {
                val startMs = (i * 120_000L / eventCount).toInt()
                val endMs = startMs + 500
                writer.append("Dialogue: 0,${formatAssMs(startMs)},${formatAssMs(endMs)},Default,,0,0,0,,EVENT_$i\n")
            }
        }
        return file
    }

    private fun formatAssMs(ms: Int): String {
        val cs = ms / 10
        val sec = cs / 100
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", sec / 3600, (sec / 60) % 60, sec % 60, cs % 100)
    }

    private fun assertStrictlyAscending(values: List<Int>) {
        for (i in 1 until values.size) {
            assertTrue("ReadOrder 必须严格递增：${values[i - 1]} vs ${values[i]}", values[i] > values[i - 1])
        }
    }

    private fun scriptDocument(script: String): SubtitleDocument = SubtitleDocument(SubtitleFormatKind.ASS_SSA, rawAssScript = script)

    private fun streamDocument(buffer: EmbeddedAssStreamBuffer): SubtitleDocument =
        SubtitleDocument(SubtitleFormatKind.ASS_SSA, assStreamBuffer = buffer)

    private fun streamBuffer(): EmbeddedAssStreamBuffer = EmbeddedAssStreamBuffer("[Script Info]")

    private fun EmbeddedAssStreamBuffer.appendChunk(
        chunk: String,
        startMs: Long,
    ) = appendPacket(chunk, startUs = startMs * 1_000L, fallbackDurationUs = 2_000_000L)

    private fun font(name: String): EmbeddedFontAttachment = EmbeddedFontAttachment(name, byteArrayOf(1, 2, 3))

    /**
     * 按调用顺序记录原生会话操作的替身，可配置会话句柄与加载结果。
     *
     * @property nextHandle 下一次创建会话返回的句柄，`0L` 表示创建失败。
     * @property loadSucceeds 加载完整脚本是否成功。
     * @property initSucceeds 初始化流式轨道是否成功。
     * @property events 句柄之外的调用记录，形如 `load:<脚本>`、`chunk:<载荷>@<开始毫秒>` 或 `batch:<数量>`。
     * @property pruneDeadlines 历次调用 `pruneEvents` 传入的截止毫秒数。
     * @property lastBatchReadOrders 最近一次 `processChunksBatch` 推送的全部对白 `ReadOrder` 列表。
     * @property createdWith 每次创建会话时传入的系统字体配置。
     * @property releasedHandles 被释放的会话句柄。
     */
    private class RecordingSessionOps : LibassSessionOps {
        var nextHandle = SESSION
        var loadSucceeds = true
        var initSucceeds = true
        val events = mutableListOf<String>()
        val pruneDeadlines = mutableListOf<Long>()
        var lastBatchReadOrders: List<Int> = emptyList()
        val createdWith = mutableListOf<LibassSystemFontConfig>()
        val releasedHandles = mutableListOf<Long>()

        fun clearRecorded() {
            events.clear()
            pruneDeadlines.clear()
            lastBatchReadOrders = emptyList()
        }

        override fun createSession(systemFonts: LibassSystemFontConfig): Long {
            createdWith += systemFonts
            return nextHandle
        }

        override fun releaseSession(handle: Long) {
            releasedHandles += handle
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
            events += "load:${scriptUtf8.decodeToString()}"
            return loadSucceeds
        }

        override fun initStreamTrack(
            handle: Long,
            codecPrivateUtf8: ByteArray,
        ): Boolean {
            events += "init"
            return initSucceeds
        }

        override fun processChunk(
            handle: Long,
            chunkUtf8: ByteArray,
            startMs: Long,
            durationMs: Long,
        ) {
            events += "chunk:${chunkUtf8.decodeToString()}@$startMs"
        }

        override fun processChunksBatch(
            handle: Long,
            batch: AssChunkBatch,
        ) {
            events += "batch:${batch.count}"
            val orders = ArrayList<Int>(batch.count)
            for (i in 0 until batch.count) {
                val off = batch.offsetsAndLengths[i * 2]
                val len = batch.offsetsAndLengths[i * 2 + 1]
                val chunk = String(batch.utf8Bytes, off, len, Charsets.UTF_8)
                orders += chunk.substringBefore(',').toInt()
            }
            lastBatchReadOrders = orders
        }

        override fun processDialogue(
            handle: Long,
            lineUtf8: ByteArray,
        ) {
            events += "dialogue:${lineUtf8.decodeToString()}"
        }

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

    /** 存放替身默认返回的会话句柄。 */
    private companion object {
        private const val SESSION = 7L
    }
}
