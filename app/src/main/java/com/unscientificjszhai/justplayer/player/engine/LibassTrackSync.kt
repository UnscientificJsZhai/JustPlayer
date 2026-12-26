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
 * 描述供锁外磁盘预读执行的一次窗口加载计划（已完成双预算筛选与截断边界精确收缩）。
 *
 * @property track 目标磁盘索引化 ASS 轨道。
 * @property mode 本次窗口装载模式。
 * @property anchorTimeMs 规划时的锚点时刻，单位毫秒。
 * @property targetWindow 经预算截断收缩后实际无遗漏覆盖的目标窗口 `[startMs, endMs)`。
 * @property expectedWindow 规划时已装入窗口 `[startMs, endMs)`，用于提交前一致性核对。
 * @property pruneBeforeMs 正向滑窗需传给 `pruneEvents` 的截止时刻，无需修剪时为空。
 * @property reachesTrackEnd 实际装载窗口是否已无遗漏覆盖至轨道末尾。
 * @property capped 本次筛选是否因条数或字节硬上限丢弃了部分候选事件。
 * @property eventIds 需从磁盘读取的升序事件 ID 数组。
 */
@Suppress("LongParameterList") // 承载锁外预读与锁内提交所需的完整窗口计划元数据。
internal class IndexedWindowLoadPlan(
    val track: IndexedAssTrack,
    val mode: IndexedWindowLoadMode,
    val anchorTimeMs: Int,
    val targetWindow: IndexedWindowBounds,
    val expectedWindow: IndexedWindowBounds,
    val pruneBeforeMs: Int?,
    val reachesTrackEnd: Boolean,
    val capped: Boolean,
    val eventIds: IntArray,
)

/**
 * 保存已在锁外完成有界分批磁盘读取与 9 字段规范化的预加载窗口数据。
 *
 * @property plan 对应的窗口加载计划。
 * @property batches 严格受单批上限约束的 Matroska Chunk 批次列表。
 */
internal class PreloadedAssWindow(
    val plan: IndexedWindowLoadPlan,
    val batches: List<AssChunkBatch>,
)

/**
 * 管理单个原生 `libass` 会话的懒创建、内封字体同步与三种轨道模式（磁盘窗口化 [IndexedAssTrack]、
 * 完整脚本 `rawAssScript` 与流式内嵌 [EmbeddedAssStreamBuffer]）的增量同步，不持有任何位图。
 *
 * 本类不加锁，由调用方保证串行访问；磁盘预读可通过 [planIndexedWindowLoad] 在锁外分批完成再传入 [prepare] 提交，
 * 实时主线程路径可传 `allowDiskIo = false` 严格禁止同步读盘。
 *
 * @param systemFonts 创建会话时获取系统字体配置。
 * @param ops 原生会话操作，测试时可替换为替身。
 * @property windowBudget 窗口条数、字节与单批打包上限配置。
 */
internal class LibassTrackSync(
    private val systemFonts: () -> LibassSystemFontConfig,
    private val ops: LibassSessionOps = NativeLibassSessionOps,
    val windowBudget: AssWindowBudget = AssWindowBudget.DEFAULT,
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
    private var loadedWindowAnchorMs: Int = Int.MIN_VALUE
    private var loadedWindowLookaheadMs: Int = 0
    private var loadedFullTrack: Boolean = false
    private var loadedWindowReachedEnd: Boolean = false
    private var windowCapped: Boolean = false
    private val reusableBatch = AssChunkBatch(maxBytes = windowBudget.maxBatchBytes, maxEvents = windowBudget.maxBatchEvents)

    /**
     * 按需创建会话，并把容器与脚本内封字体以及当前时刻所需轨道数据同步至原生 `libass`。
     *
     * 当 [allowDiskIo] 为假（实时主线程 `renderToSurface` 路径）且所需脚本内封字体或磁盘窗口尚未在内存中就绪时，
     * 直接返回 `null` 而不执行任何磁盘读取。
     *
     * @param document 待渲染的 ASS/SSA 字幕文档。
     * @param fonts 容器内封字体附件。
     * @param fontsGen 容器字体列表的版本号，变化时才重新注入字体。
     * @param timeMs 当前媒体采样时刻，单位毫秒，供磁盘窗口化轨道与内嵌流定位。
     * @param preloadedWindow 可选的已在锁外读取好的有界分批预热窗口数据。
     * @param preloadedScriptFonts 可选的已在锁外解码好的脚本 `[Fonts]` 内封字体。
     * @param allowDiskIo 是否允许同步读取磁盘；主线程实时渲染传 `false`，离屏暂停截图或单测传 `true`。
     * @return 可渲染的会话；会话创建失败、文档无可用轨道、未就绪且禁读盘或轨道加载失败时为空。
     */
    @Suppress("LongParameterList") // 聚合单次会话同步所需的文档、字体、时间戳、预加载结果与 IO 策略参数。
    fun prepare(
        document: SubtitleDocument,
        fonts: List<EmbeddedFontAttachment>,
        fontsGen: Long,
        timeMs: Long = 0L,
        preloadedWindow: PreloadedAssWindow? = null,
        preloadedScriptFonts: List<EmbeddedFontAttachment>? = null,
        allowDiskIo: Boolean = true,
    ): LibassPreparedTrack? {
        if (!allowDiskIo && !canServeWithoutDiskIo(document, fontsGen, timeMs, preloadedWindow, preloadedScriptFonts)) {
            return null
        }
        val sessionHandle = ensureSession()
        if (sessionHandle == 0L) return null
        val fontsUpdated = syncFonts(sessionHandle, document, fonts, fontsGen, preloadedScriptFonts)
        val synced =
            syncTrack(
                sessionHandle = sessionHandle,
                document = document,
                timeMs = timeMs,
                forceReload = fontsUpdated,
                preloadedWindow = preloadedWindow,
                allowDiskIo = allowDiskIo,
            )
        if (!synced) {
            return null
        }
        return LibassPreparedTrack(sessionHandle, forceRedraw = fontsUpdated)
    }

    /**
     * 判断磁盘索引化 ASS 轨道在 [timeMs] 与容器字体版本 [fontsGen] 下是否需要后台提前预热或重载窗口。
     *
     * 与 [planIndexedWindowLoad] 共享同一字体版本与窗口规划判定，彻底消除二者分歧引起的空转或漏加载。
     *
     * @param document 当前激活的字幕文档。
     * @param timeMs 当前采样时刻，单位毫秒。
     * @param fontsGen 当前容器字体版本号。
     * @return 需要触发后台预热或重载时返回真。
     */
    fun needsPrewarm(
        document: SubtitleDocument,
        timeMs: Long,
        fontsGen: Long = 0L,
    ): Boolean {
        if (document.indexedAssTrack == null) return false
        if (needsFontResync(document, fontsGen)) return true
        return planIndexedWindowLoad(document, timeMs, fontsGen) != null
    }

    /**
     * 预测目标时刻计划装载的窗口覆盖范围，供后台单飞协调器判断是否可复用在途任务。
     *
     * @param document 当前激活的字幕文档。
     * @param timeMs 目标采样时刻，单位毫秒。
     * @param fontsGen 当前容器字体版本号。
     * @return 预计覆盖窗口范围；无需加载或非索引轨道时返回空。
     */
    fun planTargetCoverageBounds(
        document: SubtitleDocument,
        timeMs: Long,
        fontsGen: Long = 0L,
    ): IndexedWindowBounds? = planIndexedWindowLoad(document, timeMs, fontsGen)?.targetWindow

    /**
     * 在不执行任何磁盘读取或 JNI 操作的前提下，基于当前窗口状态、容器字体版本与双预算策略规划锁外预读任务。
     *
     * @param document 当前激活的字幕文档。
     * @param timeMs 目标采样时刻，单位毫秒。
     * @param fontsGen 当前容器字体版本号。
     * @return 需要磁盘加载时返回加载计划；已命中安全区或非索引轨道时返回空。
     */
    fun planIndexedWindowLoad(
        document: SubtitleDocument,
        timeMs: Long,
        fontsGen: Long = 0L,
    ): IndexedWindowLoadPlan? {
        val track = document.indexedAssTrack ?: return null
        val tMs = timeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val sameTrack = loadedIndexedTrack === track && !needsFontResync(document, fontsGen)
        if (sameTrack && loadedFullTrack) return null
        return buildIndexedWindowPlan(
            track = track,
            tMs = tMs,
            sameTrack = sameTrack,
            usePrewarmMargin = true,
        )
    }

    /**
     * 判断指定文档的脚本内封 `[Fonts]` 是否尚未注入当前会话（或因容器字体版本变化需要重新注入），
     * 供预热阶段在锁外提前 UUdecode，避免锁内磁盘 I/O。
     *
     * @param document 待检查的字幕文档。
     * @param fontsGen 当前容器字体版本号。
     * @return 需要解码该文档的内封 `[Fonts]` 时返回真。
     */
    fun needsScriptFontDecode(
        document: SubtitleDocument,
        fontsGen: Long = 0L,
    ): Boolean {
        val owner = document.indexedAssTrack?.takeIf { it.hasEmbeddedFonts } ?: return false
        return loadedScriptFontOwner !== owner || loadedFontsGen != fontsGen
    }

    private fun needsFontResync(
        document: SubtitleDocument,
        fontsGen: Long,
    ): Boolean {
        val scriptFontOwner = document.indexedAssTrack?.takeIf { it.hasEmbeddedFonts }
        return loadedFontsGen != fontsGen || loadedScriptFontOwner !== scriptFontOwner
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

    private fun canServeWithoutDiskIo(
        document: SubtitleDocument,
        fontsGen: Long,
        timeMs: Long,
        preloadedWindow: PreloadedAssWindow?,
        preloadedScriptFonts: List<EmbeddedFontAttachment>?,
    ): Boolean {
        val indexedTrack = document.indexedAssTrack ?: return true
        val scriptFontOwner = indexedTrack.takeIf { it.hasEmbeddedFonts }
        val fontsNeedSync = loadedFontsGen != fontsGen || loadedScriptFontOwner !== scriptFontOwner
        if (fontsNeedSync && scriptFontOwner != null && preloadedScriptFonts == null) return false
        if (fontsNeedSync && preloadedWindow == null) return false
        if (preloadedWindow != null) return true
        val tMs = timeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        return isTimeCoveredForRender(indexedTrack, tMs)
    }

    private fun isTimeCoveredForRender(
        track: IndexedAssTrack,
        tMs: Int,
    ): Boolean {
        if (loadedIndexedTrack !== track) return false
        if (loadedFullTrack) return true
        if (loadedWindowEndMs <= loadedWindowStartMs || tMs < loadedWindowStartMs) return false
        return tMs < loadedWindowEndMs || (loadedWindowReachedEnd && !windowCapped)
    }

    private fun isTimeInSafeZone(
        track: IndexedAssTrack,
        tMs: Int,
        marginMs: Int,
    ): Boolean {
        if (!isTimeCoveredForRender(track, tMs)) return false
        if (loadedFullTrack || (loadedWindowReachedEnd && !windowCapped)) return true
        // 单毫秒饱和窗口在同一毫秒内视为安全命中防死循环重装，推进 +1ms 立即触发下一窗口加载。
        if (windowCapped && loadedWindowEndMs - loadedWindowStartMs == 1) {
            return tMs == loadedWindowStartMs
        }
        return tMs <= maxOf(loadedWindowStartMs, loadedWindowEndMs - marginMs)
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
        loadedWindowAnchorMs = Int.MIN_VALUE
        loadedWindowLookaheadMs = 0
        loadedFullTrack = false
        loadedWindowReachedEnd = false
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

    @Suppress("LongParameterList") // 按轨道形态分发字体与事件同步并传递预加载与磁盘策略。
    private fun syncTrack(
        sessionHandle: Long,
        document: SubtitleDocument,
        timeMs: Long,
        forceReload: Boolean,
        preloadedWindow: PreloadedAssWindow?,
        allowDiskIo: Boolean,
    ): Boolean {
        val indexedTrack = document.indexedAssTrack
        if (indexedTrack != null) {
            return syncIndexedTrack(sessionHandle, indexedTrack, timeMs, forceReload, preloadedWindow, allowDiskIo)
        }
        val rawScript = document.rawAssScript
        if (rawScript != null) return syncRawScript(sessionHandle, rawScript, forceReload)
        val streamBuffer = document.assStreamBuffer ?: return false
        return syncStreamBuffer(sessionHandle, streamBuffer, timeMs, forceReload)
    }

    @Suppress("LongParameterList") // 维护磁盘索引化 ASS 轨道的初始化、预热提交与零 I/O 实时命中逻辑。
    private fun syncIndexedTrack(
        sessionHandle: Long,
        track: IndexedAssTrack,
        timeMs: Long,
        forceReload: Boolean,
        preloadedWindow: PreloadedAssWindow?,
        allowDiskIo: Boolean,
    ): Boolean {
        val needsInit = loadedIndexedTrack !== track || forceReload
        if (needsInit && !initIndexedNativeTrack(sessionHandle, track, preloadedWindow, allowDiskIo)) {
            return false
        }
        val tMs = timeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        return when {
            preloadedWindow != null && canApplyPreloadedWindow(track, preloadedWindow) -> {
                commitPreloadedWindow(sessionHandle, preloadedWindow)
                true
            }

            !allowDiskIo -> isTimeCoveredForRender(track, tMs)

            else -> {
                val plan =
                    buildIndexedWindowPlan(
                        track = track,
                        tMs = tMs,
                        sameTrack = true,
                        usePrewarmMargin = false,
                    )
                if (plan != null) {
                    commitPlanWithStreamingBatches(sessionHandle, plan)
                }
                true
            }
        }
    }

    private fun initIndexedNativeTrack(
        sessionHandle: Long,
        track: IndexedAssTrack,
        preloadedWindow: PreloadedAssWindow?,
        allowDiskIo: Boolean,
    ): Boolean {
        if (!allowDiskIo && preloadedWindow == null) return false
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

    private fun commitPreloadedWindow(
        sessionHandle: Long,
        preloaded: PreloadedAssWindow,
    ) {
        val plan = preloaded.plan
        prepareNativeWindowForCommit(sessionHandle, plan)
        for (batch in preloaded.batches) {
            if (batch.count > 0) {
                ops.processChunksBatch(sessionHandle, batch)
            }
        }
        recordCommittedWindowState(plan)
    }

    private fun commitPlanWithStreamingBatches(
        sessionHandle: Long,
        plan: IndexedWindowLoadPlan,
    ) {
        prepareNativeWindowForCommit(sessionHandle, plan)
        plan.track.streamChunksInBatches(plan.eventIds, reusableBatch) { batch ->
            if (batch.count > 0) {
                ops.processChunksBatch(sessionHandle, batch)
            }
        }
        recordCommittedWindowState(plan)
    }

    private fun prepareNativeWindowForCommit(
        sessionHandle: Long,
        plan: IndexedWindowLoadPlan,
    ) {
        when (plan.mode) {
            IndexedWindowLoadMode.FULL -> Unit
            IndexedWindowLoadMode.FORWARD_SLIDE -> {
                plan.pruneBeforeMs?.let { ops.pruneEvents(sessionHandle, it.toLong()) }
            }

            IndexedWindowLoadMode.FLUSH_RELOAD -> {
                val hadLoadedEvents = loadedWindowEndMs > loadedWindowStartMs
                if (hadLoadedEvents) {
                    ops.flushEvents(sessionHandle)
                }
            }
        }
    }

    private fun recordCommittedWindowState(plan: IndexedWindowLoadPlan) {
        loadedWindowStartMs = plan.targetWindow.startMs
        loadedWindowEndMs = plan.targetWindow.endMs
        loadedWindowAnchorMs = plan.anchorTimeMs
        loadedWindowLookaheadMs = (plan.targetWindow.endMs - plan.anchorTimeMs).coerceAtLeast(MIN_LOOKAHEAD_MS)
        loadedWindowReachedEnd = plan.reachesTrackEnd
        when (plan.mode) {
            IndexedWindowLoadMode.FULL -> {
                loadedFullTrack = true
                windowCapped = false
            }

            IndexedWindowLoadMode.FORWARD_SLIDE -> {
                if (plan.capped) windowCapped = true
            }

            IndexedWindowLoadMode.FLUSH_RELOAD -> {
                windowCapped = plan.capped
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
            return buildFullLoadPlan(track, tMs, sameTrack)
        }
        val curStart = if (sameTrack) loadedWindowStartMs else 0
        val curEnd = if (sameTrack) loadedWindowEndMs else 0
        val curLookahead = if (sameTrack) loadedWindowLookaheadMs else 0
        val margin = computeSafeZoneMargin(curStart, curEnd, curLookahead, usePrewarmMargin)
        val covered = sameTrack && isTimeCoveredForRender(track, tMs)
        if (sameTrack && shouldSkipPlanInCurrentWindow(track, tMs, margin, covered)) return null

        val plannedRange = track.timelineIndex.planElasticWindow(tMs, targetBytes = windowBudget.targetBytes)
        val plannedEnd = (plannedRange.last.toLong() + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (covered && !loadedWindowReachedEnd && plannedEnd <= curEnd) return null

        val expected = IndexedWindowBounds(curStart, curEnd)
        val slidePlan =
            if (sameTrack && curEnd > curStart) {
                tryBuildForwardSlidePlan(track, tMs, curStart, curEnd, curLookahead, margin, plannedRange, plannedEnd, expected)
            } else {
                null
            }
        val candidate = slidePlan ?: buildFlushReloadPlan(track, tMs, plannedRange.first, plannedEnd, expected)
        return if (isNoCoverageProgress(covered, curStart, curEnd, candidate)) null else candidate
    }

    private fun shouldSkipPlanInCurrentWindow(
        track: IndexedAssTrack,
        tMs: Int,
        margin: Int,
        covered: Boolean,
    ): Boolean {
        if (isTimeInSafeZone(track, tMs, margin)) return true
        // 截断窗口内锚点未前移时直接短路，杜绝同采样时刻自激循环，同时允许持续高密度段在后段提前预热。
        return windowCapped && covered && loadedWindowAnchorMs != Int.MIN_VALUE && tMs <= loadedWindowAnchorMs
    }

    private fun isNoCoverageProgress(
        covered: Boolean,
        curStart: Int,
        curEnd: Int,
        candidate: IndexedWindowLoadPlan,
    ): Boolean = covered && candidate.targetWindow.startMs >= curStart && candidate.targetWindow.endMs <= curEnd

    private fun computeSafeZoneMargin(
        curStart: Int,
        curEnd: Int,
        curLookahead: Int,
        usePrewarmMargin: Boolean,
    ): Int {
        if (windowCapped && loadedWindowAnchorMs != Int.MIN_VALUE) {
            val actualAhead = (curEnd - maxOf(curStart, loadedWindowAnchorMs)).coerceAtLeast(1)
            return if (usePrewarmMargin) actualAhead / PREWARM_MARGIN_DIVISOR else actualAhead / TRIGGER_MARGIN_DIVISOR
        }
        return if (usePrewarmMargin) {
            (curLookahead / PREWARM_MARGIN_DIVISOR).coerceAtLeast(MIN_PREWARM_MARGIN_MS)
        } else {
            (curLookahead / TRIGGER_MARGIN_DIVISOR).coerceAtLeast(MIN_TRIGGER_MARGIN_MS)
        }
    }

    @Suppress("LongParameterList") // 核算正向滑窗准入条件、存活保留事件预算与零截断增量计划。
    private fun tryBuildForwardSlidePlan(
        track: IndexedAssTrack,
        tMs: Int,
        curStart: Int,
        curEnd: Int,
        curLookahead: Int,
        margin: Int,
        plannedRange: IntRange,
        plannedEnd: Int,
        expected: IndexedWindowBounds,
    ): IndexedWindowLoadPlan? {
        val slideBridge = curLookahead.coerceAtLeast(MIN_SLIDE_BRIDGE_MS)
        val canForwardSlide =
            !windowCapped &&
                tMs > curEnd - margin &&
                tMs <= curEnd + slideBridge &&
                plannedEnd > curEnd
        if (!canForwardSlide) return null
        val effectiveNewStart = maxOf(plannedRange.first, curStart)
        val pruneBefore = effectiveNewStart.takeIf { it > curStart }
        val retained = track.measureRetainedEventsAfterPrune(curStart, curEnd, pruneBefore)
        val deltaIds = track.timelineIndex.queryRange(effectiveNewStart, plannedEnd, minStartMs = curEnd)
        var deltaBytes = 0L
        for (id in deltaIds) {
            deltaBytes += track.byteLengthOf(id).toLong()
        }
        val fitsHardBudget =
            retained.eventCount + deltaIds.size <= windowBudget.hardCapEvents &&
                retained.totalBytes + deltaBytes <= windowBudget.hardCapBytes
        if (!fitsHardBudget) return null
        return IndexedWindowLoadPlan(
            track = track,
            mode = IndexedWindowLoadMode.FORWARD_SLIDE,
            anchorTimeMs = tMs,
            targetWindow = IndexedWindowBounds(effectiveNewStart, plannedEnd),
            expectedWindow = expected,
            pruneBeforeMs = pruneBefore,
            reachesTrackEnd = plannedEnd > track.maxEndMs,
            capped = false,
            eventIds = deltaIds,
        )
    }

    private fun buildFullLoadPlan(
        track: IndexedAssTrack,
        tMs: Int,
        sameTrack: Boolean,
    ): IndexedWindowLoadPlan? {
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
            reachesTrackEnd = true,
            capped = false,
            eventIds = IntArray(track.eventCount) { it },
        )
    }

    private fun buildFlushReloadPlan(
        track: IndexedAssTrack,
        tMs: Int,
        plannedStart: Int,
        plannedEnd: Int,
        expected: IndexedWindowBounds,
    ): IndexedWindowLoadPlan {
        val allIds = track.timelineIndex.queryRange(plannedStart, plannedEnd, minStartMs = Int.MIN_VALUE)
        val selection =
            track.selectWindowEvents(
                candidateIds = allIds,
                plannedWindow = IndexedWindowBounds(plannedStart, plannedEnd),
                anchorTimeMs = tMs,
                budget = windowBudget,
            )
        return IndexedWindowLoadPlan(
            track = track,
            mode = IndexedWindowLoadMode.FLUSH_RELOAD,
            anchorTimeMs = tMs,
            targetWindow = selection.actualWindow,
            expectedWindow = expected,
            pruneBeforeMs = null,
            reachesTrackEnd = selection.reachesTrackEnd,
            capped = selection.capped,
            eventIds = selection.selectedEventIds,
        )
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
        timeMs: Long,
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
        streamBuffer.advanceSampleTime(timeMs)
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
            dispatchStreamPacket(sessionHandle, packet)
            lastSyncedPacketId = packet.id
        }
        return true
    }

    private fun dispatchStreamPacket(
        sessionHandle: Long,
        packet: AssStreamPacket,
    ) {
        val bytes = packet.payload.toByteArray(Charsets.UTF_8)
        if (packet.isMatroskaChunk) {
            ops.processChunk(sessionHandle, bytes, packet.startMs, packet.durationMs)
        } else {
            ops.processDialogue(sessionHandle, bytes)
        }
    }

    /** 存放表示尚未同步的代数哨兵值。 */
    private companion object {
        private const val UNSYNCED = -1L
    }
}
