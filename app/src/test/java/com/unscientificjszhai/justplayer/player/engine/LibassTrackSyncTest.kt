package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.player.ffmpeg.LibassSystemFontConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用记录调用的原生会话替身验证 [LibassTrackSync] 的会话懒创建、字体同步与轨道增量同步策略。 */
class LibassTrackSyncTest {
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
     * @property events 句柄之外的调用记录，形如 `load:<脚本>` 或 `chunk:<载荷>@<开始毫秒>`。
     * @property createdWith 每次创建会话时传入的系统字体配置。
     * @property releasedHandles 被释放的会话句柄。
     */
    private class RecordingSessionOps : LibassSessionOps {
        var nextHandle = SESSION
        var loadSucceeds = true
        var initSucceeds = true
        val events = mutableListOf<String>()
        val createdWith = mutableListOf<LibassSystemFontConfig>()
        val releasedHandles = mutableListOf<Long>()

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

        override fun processDialogue(
            handle: Long,
            lineUtf8: ByteArray,
        ) {
            events += "dialogue:${lineUtf8.decodeToString()}"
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
