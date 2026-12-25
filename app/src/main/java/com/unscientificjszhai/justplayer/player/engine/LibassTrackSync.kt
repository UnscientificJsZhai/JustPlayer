package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassSystemFontConfig

private const val TRIGGER_MARGIN_DIVISOR = 4
private const val PREWARM_MARGIN_DIVISOR = 2
private const val MIN_TRIGGER_MARGIN_MS = 150
private const val MIN_PREWARM_MARGIN_MS = 250
private const val MIN_LOOKAHEAD_MS = 400
private const val MIN_SLIDE_BRIDGE_MS = 1_000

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
     * 批量推送多条规范化 9 字段 Matroska 对白块。
     *
     * @param handle 会话句柄。
     * @param batch 打包好的批次对白块缓冲。
     */
    fun processChunksBatch(
        handle: Long,
        batch: AssChunkBatch,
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
     * 原地修剪结束时刻早于 [deadlineMs] 的过期事件，保留未过期的常驻事件。
     *
     * @param handle 会话句柄。
     * @param deadlineMs 修剪截止时刻，单位毫秒。
     */
    fun pruneEvents(
        handle: Long,
        deadlineMs: Long,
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

    override fun processChunksBatch(
        handle: Long,
        batch: AssChunkBatch,
    ) = LibassBridge.processChunksBatch(
        handle = handle,
        utf8Bytes = batch.utf8Bytes,
        offsetsAndLengths = batch.offsetsAndLengths,
        startAndDurationsMs = batch.startAndDurationsMs,
        count = batch.count,
    )

    override fun processDialogue(
        handle: Long,
        lineUtf8: ByteArray,
    ) = LibassBridge.processDialogue(handle, lineUtf8)

    override fun pruneEvents(
        handle: Long,
        deadlineMs: Long,
    ) = LibassBridge.pruneEvents(handle, deadlineMs)

    override fun flushEvents(handle: Long) = LibassBridge.flushEvents(handle)
}

/**
 * 一次同步完成、可直接渲染的 `libass` 会话。
 *
 * @property handle 原生会话句柄。
 * @property forceRedraw 本次刚重新加载字体或轨道，渲染时必须忽略帧未变更优化。
 */
internal data class LibassPreparedTrack(
    val handle: Long,
    val forceRedraw: Boolean,
)

/** 描述磁盘索引化 ASS 轨道的窗口加载模式。 */
internal enum class IndexedWindowLoadMode {
    /** 小脚本一次性全量装载。 */
    FULL,

    /** 正向平滑滑窗：`pruneEvents` 修剪过期段并增量灌入新进入事件。 */
    FORWARD_SLIDE,

    /** 首次装填、Seek、反向越界或截断后全量重装当前弹性窗口。 */
    FLUSH_RELOAD,
}

/**
 * 描述窗口时间范围（半开区间 `[startMs, endMs)`）。
 *
 * @property startMs 窗口起点（含），单位毫秒。
 * @property endMs 窗口终点（不含），单位毫秒。
 */
internal data class IndexedWindowBounds(
    val startMs: Int,
    val endMs: Int,
)

/**
 * 描述供锁外磁盘预读执行的一次窗口加载计划。
 *
 * @property track 目标磁盘索引化 ASS 轨道。
 * @property mode 本次窗口装载模式。
 * @property anchorTimeMs 规划时的锚点时刻，单位毫秒。
 * @property targetWindow 目标装载窗口 `[startMs, endMs)`。
 * @property expectedWindow 规划时已装入窗口 `[startMs, endMs)`，用于提交前一致性核对。
 * @property pruneBeforeMs 正向滑窗需传给 `pruneEvents` 的截止时刻，无需修剪时为空。
 * @property eventIds 需从磁盘读取的升序事件 ID 数组。
 */
internal class IndexedWindowLoadPlan(
    val track: IndexedAssTrack,
    val mode: IndexedWindowLoadMode,
    val anchorTimeMs: Int,
    val targetWindow: IndexedWindowBounds,
    val expectedWindow: IndexedWindowBounds,
    val pruneBeforeMs: Int?,
    val eventIds: IntArray,
)

/**
 * 保存已在锁外完成磁盘读取与 9 字段规范化的预加载窗口批次。
 *
 * @property plan 对应的窗口加载计划。
 * @property batch 已打包好的 Matroska Chunk 批次。
 * @property capped 加载过程中是否触发了 32,000 条单窗口硬上限截断。
 */
internal class PreloadedAssWindow(
    val plan: IndexedWindowLoadPlan,
    val batch: AssChunkBatch,
    val capped: Boolean,
)

/**
 * 管理单个原生 `libass` 会话的懒创建、内封字体同步与三种轨道模式（磁盘窗口化 [IndexedAssTrack]、
 * 完整脚本 `rawAssScript` 与流式内嵌 [EmbeddedAssStreamBuffer]）的增量同步，不持有任何位图。
 *
 * 本类不加锁，由调用方保证串行访问；磁盘预读可通过 [planIndexedWindowLoad] 在锁外完成，再传入 [prepare] 提交。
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
    private var loadedScriptFontOwner: IndexedAssTrack? = null
    private var loadedScriptText: String? = null
    private var loadedStreamBuffer: EmbeddedAssStreamBuffer? = null
    private var syncedFlushGen: Long = UNSYNCED
    private var lastSyncedPacketId: Long = 0L
    private var lastPrunedBeforeMs: Long = 0L

    private var loadedIndexedTrack: IndexedAssTrack? = null
    private var loadedWindowStartMs: Int = 0
    private var loadedWindowEndMs: Int = 0
    private var loadedWindowLookaheadMs: Int = 0
    private var loadedFullTrack: Boolean = false
    private var windowCapped: Boolean = false
    private val reusableBatch = AssChunkBatch()

    /**
     * 按需创建会话，并把容器与脚本内封字体以及当前时刻所需轨道数据同步至原生 `libass`。
     *
     * @param document 待渲染的 ASS/SSA 字幕文档。
     * @param fonts 容器内封字体附件。
     * @param fontsGen 容器字体列表的版本号，变化时才重新注入字体。
     * @param timeMs 当前媒体采样时刻，单位毫秒，供磁盘窗口化轨道定位时间窗口。
     * @param preloadedWindow 可选的已在锁外读取好的预热窗口数据。
     * @param preloadedScriptFonts 可选的已在锁外解码好的脚本 `[Fonts]` 内封字体。
     * @return 可渲染的会话；会话创建失败、文档无可用轨道或轨道加载失败时为空。
     */
    fun prepare(
        document: SubtitleDocument,
        fonts: List<EmbeddedFontAttachment>,
        fontsGen: Long,
        timeMs: Long = 0L,
        preloadedWindow: PreloadedAssWindow? = null,
        preloadedScriptFonts: List<EmbeddedFontAttachment>? = null,
    ): LibassPreparedTrack? {
        val sessionHandle = ensureSession()
        if (sessionHandle == 0L) return null
        val fontsUpdated = syncFonts(sessionHandle, document, fonts, fontsGen, preloadedScriptFonts)
        if (!syncTrack(sessionHandle, document, timeMs, forceReload = fontsUpdated, preloadedWindow = preloadedWindow)) {
            return null
        }
        return LibassPreparedTrack(sessionHandle, forceRedraw = fontsUpdated)
    }

    /**
     * 判断磁盘索引化 ASS 轨道在 [timeMs] 处是否需要后台提前预热或滑动窗口。
     *
     * @param document 当前激活的字幕文档。
     * @param timeMs 当前采样时刻，单位毫秒。
     * @return 需要触发后台预热时返回真。
     */
    fun needsPrewarm(
        document: SubtitleDocument,
        timeMs: Long,
    ): Boolean {
        val track = document.indexedAssTrack ?: return false
        if (loadedIndexedTrack !== track) return true
        if (loadedFullTrack) return false
        if (loadedWindowEndMs <= loadedWindowStartMs) return true
        val tMs = timeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        if (tMs < loadedWindowStartMs) return true
        val prewarmMargin = (loadedWindowLookaheadMs / PREWARM_MARGIN_DIVISOR).coerceAtLeast(MIN_PREWARM_MARGIN_MS)
        return tMs > loadedWindowEndMs - prewarmMargin && loadedWindowEndMs <= track.maxEndMs
    }

    /**
     * 在不执行任何磁盘读取或 JNI 操作的前提下，基于当前窗口状态规划锁外预读任务。
     *
     * @param document 当前激活的字幕文档。
     * @param timeMs 目标采样时刻，单位毫秒。
     * @return 需要磁盘加载时返回加载计划；已命中当前窗口或非索引轨道时返回空。
     */
    fun planIndexedWindowLoad(
        document: SubtitleDocument,
        timeMs: Long,
    ): IndexedWindowLoadPlan? {
        val track = document.indexedAssTrack ?: return null
        val tMs = timeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val sameTrack = loadedIndexedTrack === track
        if (sameTrack && loadedFullTrack) return null
        return buildIndexedWindowPlan(
            track = track,
            tMs = tMs,
            sameTrack = sameTrack,
            usePrewarmMargin = true,
        )
    }

    /**
     * 判断指定文档的脚本内封 `[Fonts]` 是否尚未注入当前会话，供预热阶段在锁外提前 UUdecode。
     *
     * @param document 待检查的字幕文档。
     * @return 需要解码该文档的内封 `[Fonts]` 时返回真。
     */
    fun needsScriptFontDecode(document: SubtitleDocument): Boolean {
        val owner = document.indexedAssTrack?.takeIf { it.hasEmbeddedFonts } ?: return false
        return loadedScriptFontOwner !== owner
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
        lastSyncedPacketId = 0L
        lastPrunedBeforeMs = 0L
        clearIndexedTrackState()
        loadedFontsGen = UNSYNCED
        loadedScriptFontOwner = null
    }

    private fun clearIndexedTrackState() {
        loadedIndexedTrack = null
        loadedWindowStartMs = 0
        loadedWindowEndMs = 0
        loadedWindowLookaheadMs = 0
        loadedFullTrack = false
        windowCapped = false
    }

    private fun ensureSession(): Long {
        if (handle == 0L) handle = ops.createSession(systemFonts())
        return handle
    }

    private fun syncFonts(
        sessionHandle: Long,
        document: SubtitleDocument,
        fonts: List<EmbeddedFontAttachment>,
        fontsGen: Long,
        preloadedScriptFonts: List<EmbeddedFontAttachment>?,
    ): Boolean {
        // 仅当轨道实际包含 [Fonts] 时才绑定脚本字体所有权，避免无内封字体的临时文档误触发 clearFonts 重建渲染器。
        val scriptFontOwner = document.indexedAssTrack?.takeIf { it.hasEmbeddedFonts }
        if (loadedFontsGen == fontsGen && loadedScriptFontOwner === scriptFontOwner) return false
        ops.clearFonts(sessionHandle)
        val scriptFonts =
            if (scriptFontOwner != null) {
                preloadedScriptFonts ?: scriptFontOwner.decodeEmbeddedFonts()
            } else {
                emptyList()
            }
        val combinedCount = fonts.size + scriptFonts.size
        for ((name, data) in fonts) {
            ops.addFont(sessionHandle, name, data)
        }
        for ((name, data) in scriptFonts) {
            ops.addFont(sessionHandle, name, data)
        }
        if (combinedCount > 0) ops.refreshFonts(sessionHandle)
        loadedFontsGen = fontsGen
        loadedScriptFontOwner = scriptFontOwner
        return true
    }

    private fun syncTrack(
        sessionHandle: Long,
        document: SubtitleDocument,
        timeMs: Long,
        forceReload: Boolean,
        preloadedWindow: PreloadedAssWindow?,
    ): Boolean {
        val indexedTrack = document.indexedAssTrack
        if (indexedTrack != null) {
            return syncIndexedTrack(sessionHandle, indexedTrack, timeMs, forceReload, preloadedWindow)
        }
        val rawScript = document.rawAssScript
        if (rawScript != null) return syncRawScript(sessionHandle, rawScript, forceReload)
        val streamBuffer = document.assStreamBuffer ?: return false
        return syncStreamBuffer(sessionHandle, streamBuffer, forceReload)
    }

    private fun syncIndexedTrack(
        sessionHandle: Long,
        track: IndexedAssTrack,
        timeMs: Long,
        forceReload: Boolean,
        preloadedWindow: PreloadedAssWindow?,
    ): Boolean {
        if (loadedIndexedTrack !== track || forceReload) {
            loadedScriptText = null
            loadedStreamBuffer = null
            syncedFlushGen = UNSYNCED
            lastSyncedPacketId = 0L
            lastPrunedBeforeMs = 0L
            clearIndexedTrackState()
            if (!ops.initStreamTrack(sessionHandle, track.codecPrivateUtf8)) {
                return false
            }
            loadedIndexedTrack = track
        }
        val tMs = timeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        if (preloadedWindow != null && canApplyPreloadedWindow(track, preloadedWindow)) {
            commitIndexedWindow(sessionHandle, preloadedWindow.plan, preloadedWindow.batch, preloadedWindow.capped)
            return true
        }
        val plan =
            buildIndexedWindowPlan(
                track = track,
                tMs = tMs,
                sameTrack = true,
                usePrewarmMargin = false,
            ) ?: return true
        val capped = track.loadChunksIntoBatch(plan.eventIds, reusableBatch, anchorTimeMs = plan.anchorTimeMs)
        commitIndexedWindow(sessionHandle, plan, reusableBatch, capped)
        return true
    }

    private fun canApplyPreloadedWindow(
        track: IndexedAssTrack,
        preloaded: PreloadedAssWindow,
    ): Boolean {
        val plan = preloaded.plan
        if (plan.track !== track) return false
        if (loadedFullTrack) return false
        return loadedWindowStartMs == plan.expectedWindow.startMs &&
            loadedWindowEndMs == plan.expectedWindow.endMs &&
            !(windowCapped && plan.mode == IndexedWindowLoadMode.FORWARD_SLIDE)
    }

    private fun commitIndexedWindow(
        sessionHandle: Long,
        plan: IndexedWindowLoadPlan,
        batch: AssChunkBatch,
        capped: Boolean,
    ) {
        when (plan.mode) {
            IndexedWindowLoadMode.FULL -> {
                if (batch.count > 0) {
                    ops.processChunksBatch(sessionHandle, batch)
                }
                loadedWindowStartMs = plan.targetWindow.startMs
                loadedWindowEndMs = plan.targetWindow.endMs
                loadedWindowLookaheadMs = (plan.targetWindow.endMs - plan.anchorTimeMs).coerceAtLeast(MIN_LOOKAHEAD_MS)
                loadedFullTrack = true
                windowCapped = false
            }

            IndexedWindowLoadMode.FORWARD_SLIDE -> {
                plan.pruneBeforeMs?.let { ops.pruneEvents(sessionHandle, it.toLong()) }
                if (batch.count > 0) {
                    ops.processChunksBatch(sessionHandle, batch)
                }
                loadedWindowStartMs = plan.targetWindow.startMs
                loadedWindowEndMs = plan.targetWindow.endMs
                loadedWindowLookaheadMs = (plan.targetWindow.endMs - plan.anchorTimeMs).coerceAtLeast(MIN_LOOKAHEAD_MS)
                if (capped) windowCapped = true
            }

            IndexedWindowLoadMode.FLUSH_RELOAD -> {
                val hadLoadedEvents = loadedWindowEndMs > loadedWindowStartMs
                if (hadLoadedEvents) {
                    ops.flushEvents(sessionHandle)
                }
                if (batch.count > 0) {
                    ops.processChunksBatch(sessionHandle, batch)
                }
                loadedWindowStartMs = plan.targetWindow.startMs
                loadedWindowEndMs = plan.targetWindow.endMs
                loadedWindowLookaheadMs = (plan.targetWindow.endMs - plan.anchorTimeMs).coerceAtLeast(MIN_LOOKAHEAD_MS)
                windowCapped = capped
            }
        }
    }

    private fun buildIndexedWindowPlan(
        track: IndexedAssTrack,
        tMs: Int,
        sameTrack: Boolean,
        usePrewarmMargin: Boolean,
    ): IndexedWindowLoadPlan? {
        if (track.isSmallEnoughForFullLoad()) {
            if (sameTrack && loadedFullTrack) return null
            val fullEnd = (track.maxEndMs.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val expected = if (sameTrack) IndexedWindowBounds(loadedWindowStartMs, loadedWindowEndMs) else IndexedWindowBounds(0, 0)
            return IndexedWindowLoadPlan(
                track = track,
                mode = IndexedWindowLoadMode.FULL,
                anchorTimeMs = tMs,
                targetWindow = IndexedWindowBounds(0, fullEnd.coerceAtLeast(1)),
                expectedWindow = expected,
                pruneBeforeMs = null,
                eventIds = IntArray(track.eventCount) { it },
            )
        }
        val curStart = if (sameTrack) loadedWindowStartMs else 0
        val curEnd = if (sameTrack) loadedWindowEndMs else 0
        val hasWindow = sameTrack && curEnd > curStart
        val curLookahead = if (sameTrack) loadedWindowLookaheadMs else 0
        val margin =
            if (usePrewarmMargin) {
                (curLookahead / PREWARM_MARGIN_DIVISOR).coerceAtLeast(MIN_PREWARM_MARGIN_MS)
            } else {
                (curLookahead / TRIGGER_MARGIN_DIVISOR).coerceAtLeast(MIN_TRIGGER_MARGIN_MS)
            }

        // Hit：当前时刻完全处于滞回安全区内，零磁盘 I/O。
        val inSafeZone = hasWindow && tMs >= curStart && (tMs <= curEnd - margin || curEnd > track.maxEndMs)
        if (inSafeZone) return null

        val plannedRange = track.timelineIndex.planElasticWindow(tMs)
        val plannedEnd = (plannedRange.last.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val slideBridge = curLookahead.coerceAtLeast(MIN_SLIDE_BRIDGE_MS)
        val canForwardSlide =
            hasWindow &&
                !windowCapped &&
                tMs > curEnd - margin &&
                tMs <= curEnd + slideBridge &&
                plannedEnd > curEnd

        val expected = IndexedWindowBounds(curStart, curEnd)
        return if (canForwardSlide) {
            // 维持滑窗左边界单调不减，防止密度降低时窗口左扩覆盖未加载历史区间。
            val effectiveNewStart = maxOf(plannedRange.first, curStart)
            val deltaIds = track.timelineIndex.queryRange(effectiveNewStart, plannedEnd, minStartMs = curEnd)
            IndexedWindowLoadPlan(
                track = track,
                mode = IndexedWindowLoadMode.FORWARD_SLIDE,
                anchorTimeMs = tMs,
                targetWindow = IndexedWindowBounds(effectiveNewStart, plannedEnd),
                expectedWindow = expected,
                pruneBeforeMs = effectiveNewStart.takeIf { it > curStart },
                eventIds = deltaIds,
            )
        } else {
            val allIds = track.timelineIndex.queryRange(plannedRange.first, plannedEnd, minStartMs = Int.MIN_VALUE)
            IndexedWindowLoadPlan(
                track = track,
                mode = IndexedWindowLoadMode.FLUSH_RELOAD,
                anchorTimeMs = tMs,
                targetWindow = IndexedWindowBounds(plannedRange.first, plannedEnd),
                expectedWindow = expected,
                pruneBeforeMs = null,
                eventIds = allIds,
            )
        }
    }

    private fun syncRawScript(
        sessionHandle: Long,
        rawScript: String,
        forceReload: Boolean,
    ): Boolean {
        val sameScript = loadedScriptText == rawScript && loadedStreamBuffer == null && loadedIndexedTrack == null && !forceReload
        if (sameScript) return true
        loadedStreamBuffer = null
        syncedFlushGen = UNSYNCED
        lastSyncedPacketId = 0L
        lastPrunedBeforeMs = 0L
        clearIndexedTrackState()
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
            clearIndexedTrackState()
            if (!ops.initStreamTrack(sessionHandle, streamBuffer.codecPrivate.toByteArray(Charsets.UTF_8))) {
                loadedStreamBuffer = null
                return false
            }
            loadedStreamBuffer = streamBuffer
            syncedFlushGen = streamBuffer.flushGeneration
            lastSyncedPacketId = 0L
            lastPrunedBeforeMs = 0L
        }
        var delta = streamBuffer.snapshotSince(lastSyncedPacketId)
        if (delta.flushGeneration != syncedFlushGen) {
            ops.flushEvents(sessionHandle)
            syncedFlushGen = delta.flushGeneration
            lastSyncedPacketId = 0L
            lastPrunedBeforeMs = 0L
            delta = streamBuffer.snapshotSince(0L)
        } else if (delta.prunedBeforeMs > lastPrunedBeforeMs) {
            ops.pruneEvents(sessionHandle, delta.prunedBeforeMs)
            lastPrunedBeforeMs = delta.prunedBeforeMs
        }
        for (packet in delta.newPackets) {
            val bytes = packet.payload.toByteArray(Charsets.UTF_8)
            if (packet.isMatroskaChunk) {
                ops.processChunk(sessionHandle, bytes, packet.startMs, packet.durationMs)
            } else {
                ops.processDialogue(sessionHandle, bytes)
            }
            lastSyncedPacketId = packet.id
        }
        return true
    }

    /** 存放表示尚未同步的代数哨兵值。 */
    private companion object {
        private const val UNSYNCED = -1L
    }
}
