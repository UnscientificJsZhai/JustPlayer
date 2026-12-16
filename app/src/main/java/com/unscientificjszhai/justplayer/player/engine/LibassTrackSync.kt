package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassSystemFontConfig

/**
 * 同步原生 `libass` 会话所需的最小操作集合，渲染帧本身不在其中。
 *
 * 生产实现为 [NativeLibassSessionOps]；单元测试可用记录调用的替身验证 [LibassTrackSync] 的同步策略。
 */
internal interface LibassSessionOps {
    /**
     * 创建原生会话。
     *
     * @param systemFonts 系统字体目录与默认回退字体配置。
     * @return 会话句柄；创建失败时为 `0L`。
     */
    fun createSession(systemFonts: LibassSystemFontConfig): Long

    /**
     * 释放原生会话。
     *
     * @param handle 会话句柄。
     */
    fun releaseSession(handle: Long)

    /**
     * 清空会话中注入的内存字体。
     *
     * @param handle 会话句柄。
     */
    fun clearFonts(handle: Long)

    /**
     * 注入一份内存字体。
     *
     * @param handle 会话句柄。
     * @param name 字体文件名或标识名称。
     * @param data 原始字体字节。
     */
    fun addFont(
        handle: Long,
        name: String,
        data: ByteArray,
    )

    /**
     * 批量注入字体后刷新字体选择器。
     *
     * @param handle 会话句柄。
     */
    fun refreshFonts(handle: Long)

    /**
     * 加载完整 ASS/SSA 脚本到当前轨道。
     *
     * @param handle 会话句柄。
     * @param scriptUtf8 脚本 UTF-8 字节。
     * @return 加载成功时返回真。
     */
    fun loadScript(
        handle: Long,
        scriptUtf8: ByteArray,
    ): Boolean

    /**
     * 用容器头初始化流式轨道。
     *
     * @param handle 会话句柄。
     * @param codecPrivateUtf8 脚本头 UTF-8 字节。
     * @return 初始化成功时返回真。
     */
    fun initStreamTrack(
        handle: Long,
        codecPrivateUtf8: ByteArray,
    ): Boolean

    /**
     * 推送一条 Matroska 原始对白块。
     *
     * @param handle 会话句柄。
     * @param chunkUtf8 对白块 UTF-8 字节。
     * @param startMs 开始时间，单位毫秒。
     * @param durationMs 持续时间，单位毫秒。
     */
    fun processChunk(
        handle: Long,
        chunkUtf8: ByteArray,
        startMs: Long,
        durationMs: Long,
    )

    /**
     * 推送一条完整的 `Dialogue:` 行。
     *
     * @param handle 会话句柄。
     * @param lineUtf8 对白行 UTF-8 字节。
     */
    fun processDialogue(
        handle: Long,
        lineUtf8: ByteArray,
    )

    /**
     * 清空流式轨道中已推送的对白事件。
     *
     * @param handle 会话句柄。
     */
    fun flushEvents(handle: Long)
}

/** 直接委托给 [LibassBridge] JNI 桥接的会话操作实现。 */
internal object NativeLibassSessionOps : LibassSessionOps {
    override fun createSession(systemFonts: LibassSystemFontConfig): Long = LibassBridge.createSession(systemFonts)

    override fun releaseSession(handle: Long) = LibassBridge.releaseSession(handle)

    override fun clearFonts(handle: Long) = LibassBridge.clearFonts(handle)

    override fun addFont(
        handle: Long,
        name: String,
        data: ByteArray,
    ) = LibassBridge.addFont(handle, name, data)

    override fun refreshFonts(handle: Long) = LibassBridge.refreshFonts(handle)

    override fun loadScript(
        handle: Long,
        scriptUtf8: ByteArray,
    ): Boolean = LibassBridge.loadScript(handle, scriptUtf8)

    override fun initStreamTrack(
        handle: Long,
        codecPrivateUtf8: ByteArray,
    ): Boolean = LibassBridge.initStreamTrack(handle, codecPrivateUtf8)

    override fun processChunk(
        handle: Long,
        chunkUtf8: ByteArray,
        startMs: Long,
        durationMs: Long,
    ) = LibassBridge.processChunk(handle, chunkUtf8, startMs, durationMs)

    override fun processDialogue(
        handle: Long,
        lineUtf8: ByteArray,
    ) = LibassBridge.processDialogue(handle, lineUtf8)

    override fun flushEvents(handle: Long) = LibassBridge.flushEvents(handle)
}

/**
 * 一次同步完成、可直接渲染的 `libass` 会话。
 *
 * @property handle 原生会话句柄。
 * @property forceRedraw 本次刚重新加载字体，渲染时必须忽略帧未变更优化。
 */
internal data class LibassPreparedTrack(
    val handle: Long,
    val forceRedraw: Boolean,
)

/**
 * 管理单个原生 `libass` 会话的懒创建、内封字体同步与轨道增量同步，不持有任何位图。
 *
 * 字体代数变化时整体重载字体并强制重载轨道；完整脚本仅在文本变化时重载；
 * 流式轨道按清空代数与已推送包数增量推送。本类不加锁，由调用方保证串行访问。
 *
 * @param systemFonts 创建会话时获取系统字体配置。
 * @param ops 原生会话操作，测试时可替换为替身。
 */
internal class LibassTrackSync(
    private val systemFonts: () -> LibassSystemFontConfig,
    private val ops: LibassSessionOps = NativeLibassSessionOps,
) {
    private var handle: Long = 0L
    private var loadedFontsGen: Long = UNSYNCED
    private var loadedScriptText: String? = null
    private var loadedStreamBuffer: EmbeddedAssStreamBuffer? = null
    private var syncedFlushGen: Long = UNSYNCED
    private var syncedPacketCount: Int = 0

    /**
     * 按需创建会话，并把字体与轨道同步到 [document] 与 [fonts] 的当前状态。
     *
     * @param document 待渲染的 ASS/SSA 字幕文档。
     * @param fonts 容器内封字体附件。
     * @param fontsGen 字体列表的版本号，变化时才重新注入字体。
     * @return 可渲染的会话；会话创建失败、文档无可用轨道或轨道加载失败时为空。
     */
    fun prepare(
        document: SubtitleDocument,
        fonts: List<EmbeddedFontAttachment>,
        fontsGen: Long,
    ): LibassPreparedTrack? {
        val sessionHandle = ensureSession()
        if (sessionHandle == 0L) return null
        val fontsUpdated = syncFonts(sessionHandle, fonts, fontsGen)
        if (!syncTrack(sessionHandle, document, forceReload = fontsUpdated)) return null
        return LibassPreparedTrack(sessionHandle, forceRedraw = fontsUpdated)
    }

    /** 切换媒体时清空已注入字体并丢弃轨道同步状态，保留原生会话以便复用。 */
    fun reset() {
        clearSyncState()
        if (handle != 0L) ops.clearFonts(handle)
    }

    /** 释放原生会话并丢弃全部同步状态，之后再次 [prepare] 会创建新会话。 */
    fun release() {
        if (handle != 0L) {
            ops.releaseSession(handle)
            handle = 0L
        }
        clearSyncState()
    }

    private fun clearSyncState() {
        loadedScriptText = null
        loadedStreamBuffer = null
        syncedFlushGen = UNSYNCED
        syncedPacketCount = 0
        loadedFontsGen = UNSYNCED
    }

    private fun ensureSession(): Long {
        if (handle == 0L) handle = ops.createSession(systemFonts())
        return handle
    }

    private fun syncFonts(
        sessionHandle: Long,
        fonts: List<EmbeddedFontAttachment>,
        fontsGen: Long,
    ): Boolean {
        if (loadedFontsGen == fontsGen) return false
        ops.clearFonts(sessionHandle)
        for (font in fonts) {
            ops.addFont(sessionHandle, font.name, font.data)
        }
        if (fonts.isNotEmpty()) ops.refreshFonts(sessionHandle)
        loadedFontsGen = fontsGen
        return true
    }

    private fun syncTrack(
        sessionHandle: Long,
        document: SubtitleDocument,
        forceReload: Boolean,
    ): Boolean {
        val rawScript = document.rawAssScript
        if (rawScript != null) return syncRawScript(sessionHandle, rawScript, forceReload)
        val streamBuffer = document.assStreamBuffer ?: return false
        return syncStreamBuffer(sessionHandle, streamBuffer, forceReload)
    }

    private fun syncRawScript(
        sessionHandle: Long,
        rawScript: String,
        forceReload: Boolean,
    ): Boolean {
        val sameScript = loadedScriptText == rawScript && loadedStreamBuffer == null && !forceReload
        if (sameScript) return true
        loadedStreamBuffer = null
        syncedFlushGen = UNSYNCED
        syncedPacketCount = 0
        val ok = ops.loadScript(sessionHandle, rawScript.toByteArray(Charsets.UTF_8))
        loadedScriptText = if (ok) rawScript else null
        return ok
    }

    private fun syncStreamBuffer(
        sessionHandle: Long,
        streamBuffer: EmbeddedAssStreamBuffer,
        forceReload: Boolean,
    ): Boolean {
        if (loadedStreamBuffer !== streamBuffer || forceReload) {
            loadedScriptText = null
            if (!ops.initStreamTrack(sessionHandle, streamBuffer.codecPrivate.toByteArray(Charsets.UTF_8))) {
                loadedStreamBuffer = null
                return false
            }
            loadedStreamBuffer = streamBuffer
            syncedFlushGen = UNSYNCED
            syncedPacketCount = 0
        }
        val (flushGen, packets) = streamBuffer.snapshot()
        if (flushGen != syncedFlushGen || syncedPacketCount > packets.size) {
            ops.flushEvents(sessionHandle)
            syncedFlushGen = flushGen
            syncedPacketCount = 0
        }
        for (packet in packets.subList(syncedPacketCount, packets.size)) {
            val bytes = packet.payload.toByteArray(Charsets.UTF_8)
            if (packet.isMatroskaChunk) {
                ops.processChunk(sessionHandle, bytes, packet.startMs, packet.durationMs)
            } else {
                ops.processDialogue(sessionHandle, bytes)
            }
        }
        syncedPacketCount = packets.size
        return true
    }

    /** 存放表示尚未同步的代数哨兵值。 */
    private companion object {
        private const val UNSYNCED = -1L
    }
}
