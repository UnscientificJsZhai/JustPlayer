package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.media.MediaExtractor
import androidx.core.graphics.scale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.util.TreeMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds

/**
 * 暂停逐帧查看的双向预载解码渲染器（阶段 5.1 已解耦为三类可插拔后端）。
 *
 * 保留有界 `Bitmap` 滑动窗口缓存、锚点像素校准、换向/连按/退出即刻取消旧预取（拒绝迟到结果覆盖新画面），
 * 底层依次驱动可插拔的 [PausedFrameDecoderBackend] 工厂链表（`插件暂停会话 | 离屏 MediaCodec | 内置 FFmpeg`）：
 * 缓存命中时直接通过 [PausedVideoLayer.drawFrame] 快速上屏，后台异步推进前向连续解码和后向跨关键帧批量预载；
 * 后端发生故障或暂停隔离进程死亡时自动切换至下一可用回退后端。
 *
 * @param layer 负责承载暂停画面、画幅比例与字幕覆盖层的图层控制器。
 * @param backendFactories 按优先级排列的暂停解码后端创建工厂列表（至少提供一个）。
 */
@Suppress("TooManyFunctions") // 集中管理暂停帧滑动窗口缓存、请求抢占取消、双向预载与多后端故障回退。
internal class PausedFrameRenderer(
    private val drawFrame: (Bitmap) -> Boolean,
    private val backendFactories: List<() -> PausedFrameDecoderBackend?>,
) : Closeable {
    /**
     * 生产环境构造器：将缓存命中或解码完成的暂停帧提交至 [layer]。
     *
     * @param layer 负责承载暂停画面、画幅比例与字幕覆盖层的图层控制器。
     * @param backendFactories 按优先级排列的暂停解码后端创建工厂列表（至少提供一个）。
     */
    constructor(
        layer: PausedVideoLayer,
        backendFactories: List<() -> PausedFrameDecoderBackend?>,
    ) : this(
        drawFrame = layer::drawFrame,
        backendFactories = backendFactories,
    )

    /**
     * 兼容既有调用与独立回归的便捷构造器：默认仅使用原生离屏 `MediaCodec` 暂停解码后端。
     *
     * @param layer 负责承载暂停画面、画幅比例与字幕覆盖层的图层控制器。
     * @param targetMaxEdgePx 缓存帧长边像素上限。
     * @param configureSource 为新建提取器绑定数据源并返回目标视频轨下标的回调。
     */
    constructor(
        layer: PausedVideoLayer,
        targetMaxEdgePx: Int,
        configureSource: (MediaExtractor) -> Int?,
    ) : this(
        layer = layer,
        backendFactories = listOf { MediaCodecPausedFrameBackend(targetMaxEdgePx, configureSource) },
    )

    @Volatile
    private var workerThread: Thread? = null
    private val worker =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "JustPlayer-FramePreload").apply {
                isDaemon = true
                workerThread = this
            }
        }
    private val cacheLock = Any()
    private val frameCache = TreeMap<FrameTimestampKey, Bitmap>()
    private val pendingWaiters = mutableMapOf<FrameTimestampKey, MutableList<CompletableDeferred<Boolean>>>()
    private val requestGeneration = AtomicLong(0L)
    private var knownFrames: List<FrameTimestampKey> = emptyList()
    private var anchorFrame: FrameTimestampKey? = null
    private var highPriorityTarget: FrameTimestampKey? = null
    private var highPriorityBatch: List<FrameTimestampKey> = emptyList()
    private var highPriorityGeneration: Long = 0L
    private var preloadScheduled = false

    private var activeBackendFactoryIndex = 0
    private var activeBackend: PausedFrameDecoderBackend? = null
    private var lastCacheWidth = DEFAULT_FALLBACK_WIDTH
    private var lastCacheHeight = DEFAULT_FALLBACK_HEIGHT

    /** 从当前活跃后端解析出的显示宽高（已计入旋转角度），未初始化或不可用时为空。 */
    @Volatile
    var decodedVideoSize: Pair<Int, Int>? = null
        private set

    /** 当前实际生效的暂停解码后端类型，尚未初始化时为空。 */
    @Volatile
    var activeBackendType: PausedFrameBackendType? = null
        private set

    /** 统计因换向/连按/退出被拒绝丢弃的迟到旧预取帧数（供状态机与测试核验）。 */
    @Volatile
    var stalePrefetchDiscardedCount: Long = 0L
        private set

    @Volatile
    private var closed = false

    /**
     * 更新已知样本时间序列并显示目标时间戳对应的帧。
     *
     * 换向或连按新目标时立即递增 [requestGeneration] 中止正在运行的旧预取，拒绝迟到结果覆盖当前目标画面。
     *
     * @param targetUs 目标帧的呈现时间戳，单位为微秒。
     * @param windowPtsUs 当前时间窗口内已排序的视频样本时间戳（允许含重复 PTS），单位为微秒。
     * @return 是否成功将目标帧提交至暂停图层。
     */
    suspend fun show(
        targetUs: Long,
        windowPtsUs: List<Long>,
    ): Boolean = show(FrameTimestampKey(targetUs, 0), windowPtsUs)

    /**
     * 更新已知样本时间序列并显示指定稳定帧标识（含同时间戳出现次序）对应的帧。
     *
     * @param target 目标帧的稳定标识。
     * @param windowPtsUs 当前时间窗口内已排序的视频样本时间戳（允许含重复 PTS），单位为微秒。
     * @return 是否成功将目标帧提交至暂停图层。
     */
    suspend fun show(
        target: FrameTimestampKey,
        windowPtsUs: List<Long>,
    ): Boolean {
        if (closed) return false
        val waiter: CompletableDeferred<Boolean>
        val myGen = requestGeneration.incrementAndGet()
        synchronized(cacheLock) {
            if (closed) return false
            mergeKnownFramesLocked(windowPtsUs, target)
            anchorFrame = target
            if (drawCachedFrameLocked(target)) return true
            val deferred = CompletableDeferred<Boolean>()
            pendingWaiters.getOrPut(target) { mutableListOf() }.add(deferred)
            highPriorityTarget = target
            highPriorityBatch = emptyList()
            highPriorityGeneration = myGen
            scheduleWorkerLocked()
            waiter = deferred
        }
        val ready = withTimeoutOrNull(DECODE_WAIT_TIMEOUT_MS.milliseconds) { waiter.await() } == true
        if (!ready || closed || requestGeneration.get() != myGen) return false
        return synchronized(cacheLock) {
            !closed && requestGeneration.get() == myGen && drawCachedFrameLocked(target)
        }
    }

    private fun drawCachedFrameLocked(target: FrameTimestampKey): Boolean {
        val cached = frameCache[target]?.takeUnless(Bitmap::isRecycled) ?: return false
        val drawn = drawFrame(cached)
        if (drawn) scheduleWorkerLocked()
        return drawn
    }

    /**
     * 预载锚点及其前后双向帧缓存而不向 [layer] 提交画面，用于刚启用逐帧查看时保持原生暂停画面零抖动。
     *
     * @param anchorUs 当前锚点帧的呈现时间戳，单位为微秒。
     * @param windowPtsUs 当前时间窗口内已排序的视频样本时间戳（允许含重复 PTS），单位为微秒。
     * @return 解码管线是否成功预载了锚点帧。
     */
    suspend fun prepareInitialPreload(
        anchorUs: Long,
        windowPtsUs: List<Long>,
    ): Boolean = prepareInitialPreload(FrameTimestampKey(anchorUs, 0), windowPtsUs)

    /**
     * 预载指定稳定锚点标识及其前后双向帧缓存而不向 [layer] 提交画面。
     *
     * @param anchor 当前锚点帧的稳定标识。
     * @param windowPtsUs 当前时间窗口内已排序的视频样本时间戳（允许含重复 PTS），单位为微秒。
     * @return 解码管线是否成功预载了锚点帧。
     */
    suspend fun prepareInitialPreload(
        anchor: FrameTimestampKey,
        windowPtsUs: List<Long>,
    ): Boolean {
        if (closed) return false
        val waiter: CompletableDeferred<Boolean>
        val myGen = requestGeneration.incrementAndGet()
        synchronized(cacheLock) {
            if (closed) return false
            mergeKnownFramesLocked(windowPtsUs, anchor)
            anchorFrame = anchor
            if (frameCache[anchor]?.isRecycled == false) {
                scheduleWorkerLocked()
                return true
            }
            val deferred = CompletableDeferred<Boolean>()
            pendingWaiters.getOrPut(anchor) { mutableListOf() }.add(deferred)
            highPriorityTarget = anchor
            highPriorityBatch = emptyList()
            highPriorityGeneration = myGen
            scheduleWorkerLocked()
            waiter = deferred
        }
        val ready = withTimeoutOrNull(DECODE_WAIT_TIMEOUT_MS.milliseconds) { waiter.await() } == true
        if (ready && !closed) {
            synchronized(cacheLock) {
                if (!closed) scheduleWorkerLocked()
            }
        }
        return ready
    }

    /**
     * 预载初始候选帧并在提供了当前屏幕缩略图时执行像素级锚点校准，避免启用逐帧查看时因音频时钟偏差导致画面跳变。
     *
     * @param candidatesUs 待比较的候选帧时间戳列表，单位为微秒。
     * @param defaultAnchorUs 依据时钟截断补偿算出的默认锚点时间戳，单位为微秒。
     * @param windowPtsUs 当前窗口内已排序去重的视频样本时间戳，单位为微秒。
     * @param screenThumb 进入逐帧查看前截取的屏幕视频区域缩略图，不可用时为空。
     * @return 经校准后的帧呈现时间戳，单位为微秒；无法校准时回退到 [defaultAnchorUs]。
     */
    suspend fun resolveInitialAnchor(
        candidatesUs: List<Long>,
        defaultAnchorUs: Long,
        windowPtsUs: List<Long>,
        screenThumb: Bitmap?,
    ): Long {
        if (closed || screenThumb == null) return defaultAnchorUs
        val orderedCandidates = candidatesUs.distinct().sorted()
        if (orderedCandidates.size <= 1) return defaultAnchorUs
        val dimensions = PixelDimensions(screenThumb.width, screenThumb.height)
        val screenPixels = copyCalibrationPixels(screenThumb, dimensions) ?: return defaultAnchorUs
        return matchCachedAnchor(
            orderedCandidates,
            defaultAnchorUs,
            windowPtsUs,
            screenPixels,
            dimensions,
        )
    }

    private fun copyCalibrationPixels(
        screenThumb: Bitmap,
        dimensions: PixelDimensions,
    ): IntArray? {
        val (thumbWidth, thumbHeight) = dimensions
        if (thumbWidth <= 0 || thumbHeight <= 0) return null
        val screenPixels = IntArray(thumbWidth * thumbHeight)
        screenThumb.getPixels(screenPixels, 0, thumbWidth, 0, 0, thumbWidth, thumbHeight)
        if (FrameAnchorCalibrator.isUniformPixels(screenPixels, thumbWidth, thumbHeight)) return null
        return screenPixels
    }

    private suspend fun matchCachedAnchor(
        orderedCandidates: List<Long>,
        defaultAnchorUs: Long,
        windowPtsUs: List<Long>,
        screenPixels: IntArray,
        dimensions: PixelDimensions,
    ): Long {
        val (thumbWidth, thumbHeight) = dimensions
        val candidateKeys = orderedCandidates.map { FrameTimestampKey(it, 0) }
        val defaultKey = FrameTimestampKey(defaultAnchorUs, 0)
        val lastCandidate = candidateKeys.last()
        val waiter: CompletableDeferred<Boolean>?
        val myGen = requestGeneration.incrementAndGet()
        synchronized(cacheLock) {
            if (closed) return defaultAnchorUs
            mergeKnownFramesLocked(windowPtsUs, defaultKey)
            anchorFrame = defaultKey
            val allCached = candidateKeys.all { key -> frameCache[key]?.isRecycled == false }
            if (allCached) {
                waiter = null
            } else {
                val deferred = CompletableDeferred<Boolean>()
                pendingWaiters.getOrPut(lastCandidate) { mutableListOf() }.add(deferred)
                highPriorityTarget = lastCandidate
                highPriorityBatch = candidateKeys
                highPriorityGeneration = myGen
                scheduleWorkerLocked()
                waiter = deferred
            }
        }
        if (waiter != null) {
            withTimeoutOrNull(INITIAL_CALIBRATION_TIMEOUT_MS.milliseconds) { waiter.await() }
        }
        val candidatePixels = copyCachedAnchorPixels(candidateKeys, thumbWidth, thumbHeight) ?: return defaultAnchorUs
        return FrameAnchorCalibrator.selectBestAnchorPtsUs(
            screenPixels = screenPixels,
            width = thumbWidth,
            height = thumbHeight,
            candidates = candidatePixels,
            defaultAnchorUs = defaultAnchorUs,
        )
    }

    private fun copyCachedAnchorPixels(
        orderedCandidates: List<FrameTimestampKey>,
        thumbWidth: Int,
        thumbHeight: Int,
    ): List<Pair<Long, IntArray>>? {
        if (closed) return null
        return synchronized(cacheLock) {
            if (closed) return null
            orderedCandidates.mapNotNull { frameKey ->
                val candidate = frameCache[frameKey]?.takeUnless(Bitmap::isRecycled) ?: return@mapNotNull null
                val scaled =
                    if (candidate.width == thumbWidth && candidate.height == thumbHeight) {
                        candidate
                    } else {
                        candidate.scale(thumbWidth, thumbHeight)
                    }
                try {
                    val pixels = IntArray(thumbWidth * thumbHeight)
                    scaled.getPixels(pixels, 0, thumbWidth, 0, 0, thumbWidth, thumbHeight)
                    frameKey.ptsUs to pixels
                } finally {
                    if (scaled !== candidate) scaled.recycle()
                }
            }
        }
    }

    /**
     * 更新已知样本时间窗口并唤醒后台预载线程补足前后帧缓存。
     *
     * @param anchorUs 当前锚点帧的呈现时间戳，单位为微秒。
     * @param windowPtsUs 最新的局部样本呈现时间戳列表，单位为微秒。
     */
    fun updatePreloadWindow(
        anchorUs: Long,
        windowPtsUs: List<Long>,
    ) {
        if (closed) return
        val anchorKey = FrameTimestampKey(anchorUs, 0)
        synchronized(cacheLock) {
            if (closed) return
            mergeKnownFramesLocked(windowPtsUs, anchorKey)
            anchorFrame = anchorKey
            scheduleWorkerLocked()
        }
    }

    /** 立即取消正在进行的预取任务（用于换向、退出或恢复播放前防止迟到预取继续占用后端）。 */
    fun cancelPendingPrefetch() {
        requestGeneration.incrementAndGet()
    }

    private fun mergeKnownFramesLocked(
        windowPtsUs: List<Long>,
        mustInclude: FrameTimestampKey,
    ) {
        if (windowPtsUs.isEmpty()) {
            if (mustInclude !in knownFrames) {
                knownFrames = (knownFrames + mustInclude).distinct().sorted()
            }
            return
        }
        val windowFrames = FrameTimestampKey.fromRawTimestamps(windowPtsUs)
        val merged =
            buildList {
                addAll(knownFrames)
                addAll(windowFrames)
                add(mustInclude)
            }.distinct().sorted()
        val anchor = anchorFrame ?: mustInclude
        val anchorIdx = merged.binarySearch(anchor).let { if (it >= 0) it else (-it - 1).coerceIn(0, merged.lastIndex) }
        val from = (anchorIdx - MAX_KNOWN_PTS_RADIUS).coerceAtLeast(0)
        val to = (anchorIdx + MAX_KNOWN_PTS_RADIUS).coerceAtMost(merged.lastIndex)
        knownFrames = merged.subList(from, to + 1)
    }

    private fun scheduleWorkerLocked() {
        if (closed || preloadScheduled) return
        preloadScheduled = true
        runCatching { worker.execute(::runDecodeLoop) }.onFailure { preloadScheduled = false }
    }

    private fun runDecodeLoop() {
        while (!closed) {
            val priorityTarget: FrameTimestampKey?
            val priorityBatch: List<FrameTimestampKey>
            val priorityGen: Long
            val currentAnchor: FrameTimestampKey?
            val framesSnapshot: List<FrameTimestampKey>
            synchronized(cacheLock) {
                priorityTarget = highPriorityTarget
                priorityBatch = highPriorityBatch
                priorityGen = highPriorityGeneration
                highPriorityTarget = null
                highPriorityBatch = emptyList()
                currentAnchor = anchorFrame
                framesSnapshot = knownFrames
            }

            if (priorityTarget != null) {
                val ok = handlePriorityTarget(priorityTarget, priorityBatch, priorityGen, framesSnapshot)
                completeWaiters(priorityTarget, ok)
                continue
            }

            if (currentAnchor != null && framesSnapshot.isNotEmpty()) {
                val bgGen = requestGeneration.get()
                val progressed = stepBackgroundPreload(currentAnchor, bgGen, framesSnapshot)
                if (progressed) continue
            }

            synchronized(cacheLock) {
                if (highPriorityTarget == null) {
                    preloadScheduled = false
                    return
                }
            }
        }
        synchronized(cacheLock) {
            preloadScheduled = false
        }
    }

    private fun handlePriorityTarget(
        target: FrameTimestampKey,
        explicitBatch: List<FrameTimestampKey>,
        targetGen: Long,
        framesSnapshot: List<FrameTimestampKey>,
    ): Boolean {
        if (requestGeneration.get() != targetGen) {
            stalePrefetchDiscardedCount++
            return false
        }
        val required =
            if (explicitBatch.isNotEmpty()) {
                explicitBatch.toSet() + target
            } else {
                val idx = framesSnapshot.indexOf(target)
                if (idx >= 0) {
                    val startIdx = (idx - BACKWARD_PRELOAD_COUNT).coerceAtLeast(0)
                    framesSnapshot.subList(startIdx, idx + 1).toSet()
                } else {
                    setOf(target)
                }
            }
        if (isAlreadyCached(target) && (explicitBatch.isEmpty() || explicitBatch.all(::isAlreadyCached))) {
            return true
        }
        val missing = required.filterNot(::isAlreadyCached).sorted()
        return missing.isEmpty() || decodePriorityTarget(target, missing, targetGen, framesSnapshot)
    }

    @Suppress("ReturnCount") // 按续读、同后端重置、同后端备选、切下一后端逐级降级解码。
    private fun decodePriorityTarget(
        target: FrameTimestampKey,
        missing: List<FrameTimestampKey>,
        targetGen: Long,
        framesSnapshot: List<FrameTimestampKey>,
    ): Boolean {
        val startUs = missing.first().ptsUs
        val endUs = missing.last().ptsUs
        val wanted = missing.toSet()
        val shouldCancel = { closed || requestGeneration.get() != targetGen }

        while (!shouldCancel()) {
            val backend = ensureBackend() ?: return false
            val canContinue = canContinueSequentially(backend, missing.first(), framesSnapshot)
            if (runBackendDecode(backend, startUs, endUs, wanted, canContinue, targetGen, shouldCancel)) {
                if (isAlreadyCached(target)) return true
            }
            if (shouldCancel()) return false
            // 首轮失败时重置当前后端再试一次（覆盖暂停隔离进程重启或流状态异常）
            backend.resetDecoderState()
            if (runBackendDecode(backend, startUs, endUs, wanted, continueSequentially = false, targetGen, shouldCancel)) {
                if (isAlreadyCached(target)) return true
            }
            if (shouldCancel()) return false
            // 尝试同后端内部备选（如离屏硬解切离屏软解）
            if (backend.advanceFallbackCandidate()) {
                if (runBackendDecode(backend, startUs, endUs, wanted, continueSequentially = false, targetGen, shouldCancel)) {
                    if (isAlreadyCached(target)) return true
                }
                if (shouldCancel()) return false
            }
            // 当前后端彻底失败（例如插件进程死亡），安全销毁并切换至下一优先级回退后端
            if (!switchToNextBackend()) return false
        }
        return false
    }

    private fun stepBackgroundPreload(
        anchor: FrameTimestampKey,
        bgGen: Long,
        framesSnapshot: List<FrameTimestampKey>,
    ): Boolean {
        val anchorIdx = framesSnapshot.indexOf(anchor)
        val backend = if (anchorIdx >= 0) ensureBackend() else null
        if (anchorIdx < 0 || backend == null) return false
        val shouldCancel = { closed || hasHighPriorityRequest() || requestGeneration.get() != bgGen }

        val forwardEnd = min(framesSnapshot.lastIndex, anchorIdx + FORWARD_PRELOAD_COUNT)
        val forwardTargets =
            if (anchorIdx < forwardEnd) {
                framesSnapshot.subList(anchorIdx + 1, forwardEnd + 1)
            } else {
                emptyList()
            }
        val missingForward = forwardTargets.filterNot(::isAlreadyCached)
        if (missingForward.isNotEmpty()) {
            val firstMissing = missingForward.first()
            val lastMissing = missingForward.last()
            val sequential = canContinueSequentially(backend, firstMissing, framesSnapshot)
            runBackendDecode(
                backend = backend,
                startUs = firstMissing.ptsUs,
                endUs = lastMissing.ptsUs,
                captureTargets = missingForward.toSet(),
                continueSequentially = sequential,
                expectedGen = bgGen,
                shouldCancel = shouldCancel,
            )
            return true
        }

        var consecutiveBackward = 0
        var scanIdx = anchorIdx - 1
        while (scanIdx >= 0 && consecutiveBackward < BACKWARD_PRELOAD_COUNT) {
            if (!isAlreadyCached(framesSnapshot[scanIdx])) break
            consecutiveBackward++
            scanIdx--
        }
        val needsBackwardRefill =
            scanIdx >= 0 &&
                (consecutiveBackward < BACKWARD_REFILL_THRESHOLD || consecutiveBackward < min(BACKWARD_PRELOAD_COUNT, anchorIdx))
        val backwardTargets =
            if (needsBackwardRefill) {
                val batchStartIdx = (scanIdx - BACKWARD_BATCH_SIZE + 1).coerceAtLeast(0)
                framesSnapshot.subList(batchStartIdx, scanIdx + 1).filterNot(::isAlreadyCached)
            } else {
                emptyList()
            }
        if (backwardTargets.isNotEmpty()) {
            runBackendDecode(
                backend = backend,
                startUs = backwardTargets.first().ptsUs,
                endUs = backwardTargets.last().ptsUs,
                captureTargets = backwardTargets.toSet(),
                continueSequentially = false,
                expectedGen = bgGen,
                shouldCancel = shouldCancel,
            )
            return true
        }
        return false
    }

    @Suppress("LongParameterList") // 直接转发单次解码批次并执行迟到结果代次过滤。
    private fun runBackendDecode(
        backend: PausedFrameDecoderBackend,
        startUs: Long,
        endUs: Long,
        captureTargets: Set<FrameTimestampKey>,
        continueSequentially: Boolean,
        expectedGen: Long,
        shouldCancel: () -> Boolean,
    ): Boolean {
        val ok =
            backend.decodeRange(
                startUs = startUs,
                endUs = endUs,
                captureTargets = captureTargets,
                continueSequentially = continueSequentially,
                shouldCancel = shouldCancel,
            ) { frameKey, bitmap ->
                if (closed || requestGeneration.get() != expectedGen) {
                    stalePrefetchDiscardedCount++
                    bitmap.recycle()
                } else {
                    putFrame(frameKey, bitmap)
                }
            }
        backend.decodedVideoSize?.let { decodedVideoSize = it }
        return ok
    }

    private fun canContinueSequentially(
        backend: PausedFrameDecoderBackend,
        firstNeeded: FrameTimestampKey,
        framesSnapshot: List<FrameTimestampKey>,
    ): Boolean {
        val lastDecoded = backend.lastDecodedFrameKey ?: return false
        if (!backend.isDecoderActive || backend.isOutputEnded) return false
        if (firstNeeded <= lastDecoded) return false
        val lastIdx = framesSnapshot.indexOf(lastDecoded)
        val neededIdx = framesSnapshot.indexOf(firstNeeded)
        return lastIdx >= 0 && neededIdx >= 0 && neededIdx - lastIdx <= MAX_SEQUENTIAL_SKIP_FRAMES
    }

    private fun ensureBackend(): PausedFrameDecoderBackend? {
        activeBackend?.let { return it }
        while (activeBackendFactoryIndex < backendFactories.size) {
            val created = runCatching { backendFactories[activeBackendFactoryIndex]() }.getOrNull()
            if (created != null) {
                activeBackend = created
                activeBackendType = created.backendType
                return created
            }
            activeBackendFactoryIndex++
        }
        return null
    }

    private fun switchToNextBackend(): Boolean {
        val old = activeBackend.also { activeBackend = null }
        runCatching { old?.close() }
        activeBackendFactoryIndex++
        activeBackendType = null
        return ensureBackend() != null
    }

    private fun putFrame(
        frameKey: FrameTimestampKey,
        bitmap: Bitmap,
    ) {
        synchronized(cacheLock) {
            if (closed) {
                bitmap.recycle()
                return
            }
            if (bitmap.width > 0 && bitmap.height > 0) {
                lastCacheWidth = bitmap.width
                lastCacheHeight = bitmap.height
            }
            val old = frameCache.put(frameKey, bitmap)
            if (old != null && old !== bitmap && !old.isRecycled) old.recycle()
            evictLocked()
        }
    }

    private fun evictLocked() {
        val frameBytes = max(1L, lastCacheWidth.toLong() * lastCacheHeight.toLong() * 4L)
        val capacity = (MAX_CACHE_BYTES / frameBytes).toInt().coerceIn(MIN_CACHED_FRAMES, MAX_CACHED_FRAMES)
        val anchor = anchorFrame ?: return
        while (frameCache.size > capacity) {
            val farthest =
                frameCache.keys.maxByOrNull { key ->
                    abs(key.ptsUs - anchor.ptsUs) + abs(key.occurrenceIndex - anchor.occurrenceIndex)
                } ?: break
            if (farthest == anchor) break
            val removed = frameCache.remove(farthest)
            if (removed != null && !removed.isRecycled) removed.recycle()
        }
    }

    private fun isAlreadyCached(frameKey: FrameTimestampKey): Boolean =
        synchronized(cacheLock) {
            frameCache[frameKey]?.isRecycled == false
        }

    private fun hasHighPriorityRequest(): Boolean =
        synchronized(cacheLock) {
            highPriorityTarget != null
        }

    private fun completeWaiters(
        target: FrameTimestampKey,
        success: Boolean,
    ) {
        val waiters = synchronized(cacheLock) { pendingWaiters.remove(target) } ?: return
        waiters.forEach { it.complete(success) }
    }

    private fun releaseWorkerResources() {
        val active = activeBackend.also { activeBackend = null }
        runCatching { active?.close() }
        activeBackendType = null
    }

    /** 释放解码后端、帧缓存位图与工作线程。 */
    override fun close() {
        if (closed) return
        closed = true
        requestGeneration.incrementAndGet()
        val waitersToFail: List<CompletableDeferred<Boolean>>
        synchronized(cacheLock) {
            waitersToFail = pendingWaiters.values.flatten()
            pendingWaiters.clear()
            frameCache.values.forEach { bitmap -> if (!bitmap.isRecycled) bitmap.recycle() }
            frameCache.clear()
            knownFrames = emptyList()
        }
        waitersToFail.forEach { it.complete(false) }
        runCatching { worker.execute(::releaseWorkerResources) }
        worker.shutdown()
        if (Thread.currentThread() !== workerThread) {
            runCatching {
                if (!worker.awaitTermination(CLOSE_AWAIT_MS, TimeUnit.MILLISECONDS)) {
                    worker.shutdownNow()
                }
            }
        }
    }

    /** 预载窗口半径、内存预算及解码等待超时常量。 */
    private companion object {
        const val DEFAULT_FALLBACK_WIDTH = 640
        const val DEFAULT_FALLBACK_HEIGHT = 360
        const val BACKWARD_PRELOAD_COUNT = 12
        const val FORWARD_PRELOAD_COUNT = 12
        const val BACKWARD_REFILL_THRESHOLD = 8
        const val BACKWARD_BATCH_SIZE = 16
        const val MIN_CACHED_FRAMES = 8
        const val MAX_CACHED_FRAMES = 28
        const val MAX_CACHE_BYTES = 96L * 1024L * 1024L
        const val MAX_KNOWN_PTS_RADIUS = 120
        const val MAX_SEQUENTIAL_SKIP_FRAMES = 6
        const val DECODE_WAIT_TIMEOUT_MS = 8_500L
        const val INITIAL_CALIBRATION_TIMEOUT_MS = 2_500L
        const val CLOSE_AWAIT_MS = 1_500L
    }
}
