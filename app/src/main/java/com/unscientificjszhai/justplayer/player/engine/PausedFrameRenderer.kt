package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import androidx.core.graphics.scale
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.util.TreeMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

private const val FALLBACK_CAPTURE_WIDTH = 640
private const val FALLBACK_CAPTURE_HEIGHT = 360

/**
 * 暂停逐帧查看的双向预载解码渲染器。
 *
 * 在专用工作线程上复用离屏 `MediaCodec` 与 [OffscreenFrameCapturer]，围绕当前锚点帧建立前后双向内存位图滑动窗口：
 * 缓存命中时直接通过 [PausedVideoLayer.drawFrame] 快速上屏，后台异步推进前向连续解码和后向跨关键帧批量预载。
 *
 * @param layer 负责承载暂停画面、画幅比例与字幕覆盖层的图层控制器。
 * @param targetMaxEdgePx 缓存帧长边像素上限，用于平衡清晰度与内存占用。
 * @param configureSource 为新建提取器绑定数据源并返回目标视频轨下标的回调。
 */
internal class PausedFrameRenderer(
    private val layer: PausedVideoLayer,
    private val targetMaxEdgePx: Int,
    private val configureSource: (MediaExtractor) -> Int?,
) : Closeable {
    private val worker =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "JustPlayer-FramePreload").apply { isDaemon = true }
        }
    private val cacheLock = Any()
    private val frameCache = TreeMap<Long, Bitmap>()
    private val pendingWaiters = mutableMapOf<Long, MutableList<CompletableDeferred<Boolean>>>()
    private var knownPtsUs: List<Long> = emptyList()
    private var anchorPtsUs: Long? = null
    private var highPriorityTargetUs: Long? = null
    private var highPriorityBatch: List<Long> = emptyList()
    private var preloadScheduled = false

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var capturer: OffscreenFrameCapturer? = null
    private var format: MediaFormat? = null
    private var codecCandidates: List<String> = emptyList()
    private var activeCodecIndex = 0
    private var cacheWidth = 0
    private var cacheHeight = 0
    private var decoderLastPtsUs: Long? = null
    private var decoderInputEnded = false
    private var decoderOutputEnded = false

    /** 从提取器视频轨格式解析出的显示宽高（已计入旋转角度），未初始化或不可用时为空。 */
    @Volatile
    var decodedVideoSize: Pair<Int, Int>? = null
        private set

    @Volatile
    private var closed = false

    /**
     * 更新已知样本时间序列并显示目标时间戳对应的帧。
     *
     * 目标帧已命中预载缓存时直接提交至 [layer] 并异步补足前后窗口；未命中时以高优先级抢占解码线程，
     * 顺路缓存沿途邻近帧后立即上屏。
     *
     * @param targetUs 目标帧的呈现时间戳，单位为微秒。
     * @param windowPtsUs 当前时间窗口内已排序去重的视频样本时间戳，单位为微秒。
     * @return 是否成功将目标帧提交至暂停图层。
     */
    suspend fun show(
        targetUs: Long,
        windowPtsUs: List<Long>,
    ): Boolean {
        if (closed) return false
        val waiter: CompletableDeferred<Boolean>
        synchronized(cacheLock) {
            if (closed) return false
            mergeKnownPtsLocked(windowPtsUs, targetUs)
            anchorPtsUs = targetUs
            if (drawCachedFrameLocked(targetUs)) return true
            val deferred = CompletableDeferred<Boolean>()
            pendingWaiters.getOrPut(targetUs) { mutableListOf() }.add(deferred)
            highPriorityTargetUs = targetUs
            highPriorityBatch = emptyList()
            scheduleWorkerLocked()
            waiter = deferred
        }
        val ready = withTimeoutOrNull(DECODE_WAIT_TIMEOUT_MS.milliseconds) { waiter.await() } == true
        if (!ready || closed) return false
        return synchronized(cacheLock) { !closed && drawCachedFrameLocked(targetUs) }
    }

    private fun drawCachedFrameLocked(targetUs: Long): Boolean {
        val cached = frameCache[targetUs]?.takeUnless(Bitmap::isRecycled) ?: return false
        val drawn = layer.drawFrame(cached)
        if (drawn) scheduleWorkerLocked()
        return drawn
    }

    /**
     * 预载锚点及其前后双向帧缓存而不向 [layer] 提交画面，用于刚启用逐帧查看时保持原生暂停画面零抖动。
     *
     * @param anchorUs 当前锚点帧的呈现时间戳，单位为微秒。
     * @param windowPtsUs 当前时间窗口内已排序去重的视频样本时间戳，单位为微秒。
     * @return 解码管线是否成功预载了锚点帧。
     */
    suspend fun prepareInitialPreload(
        anchorUs: Long,
        windowPtsUs: List<Long>,
    ): Boolean {
        if (closed) return false
        val waiter: CompletableDeferred<Boolean>
        synchronized(cacheLock) {
            if (closed) return false
            mergeKnownPtsLocked(windowPtsUs, anchorUs)
            anchorPtsUs = anchorUs
            if (frameCache[anchorUs]?.isRecycled == false) {
                scheduleWorkerLocked()
                return true
            }
            val deferred = CompletableDeferred<Boolean>()
            pendingWaiters.getOrPut(anchorUs) { mutableListOf() }.add(deferred)
            highPriorityTargetUs = anchorUs
            highPriorityBatch = emptyList()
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
     * @param candidatesUs 待比较的候选帧时间戳列表（通常覆盖默认锚点前后各 2 帧），单位为微秒。
     * @param defaultAnchorUs 依据时钟截断补偿算出的默认锚点时间戳，单位为微秒。
     * @param windowPtsUs 当前窗口内已排序去重的视频样本时间戳，单位为微秒。
     * @param screenThumb 进入逐帧查看前截取的屏幕视频区域缩略图，不可用时为空。
     * @param requirePixelMatch 无法校准时是否拒绝回退到时钟锚点。
     * @return 经校准后的帧呈现时间戳，单位为微秒。要求像素匹配却无法确认时为空。
     */
    suspend fun resolveInitialAnchor(
        candidatesUs: List<Long>,
        defaultAnchorUs: Long,
        windowPtsUs: List<Long>,
        screenThumb: Bitmap?,
        requirePixelMatch: Boolean,
    ): Long? {
        val fallback = defaultAnchorUs.takeUnless { requirePixelMatch }
        if (closed || screenThumb == null) return fallback
        val orderedCandidates = candidatesUs.distinct().sorted()
        if (orderedCandidates.size <= 1) return fallback
        val dimensions = PixelDimensions(screenThumb.width, screenThumb.height)
        val screenPixels = copyCalibrationPixels(screenThumb, dimensions) ?: return fallback
        return matchCachedAnchor(
            orderedCandidates,
            defaultAnchorUs,
            windowPtsUs,
            screenPixels,
            dimensions,
            requirePixelMatch,
        )
    }

    private fun copyCalibrationPixels(screenThumb: Bitmap, dimensions: PixelDimensions): IntArray? {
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
        requirePixelMatch: Boolean,
    ): Long? {
        val fallback = defaultAnchorUs.takeUnless { requirePixelMatch }
        val (thumbWidth, thumbHeight) = dimensions
        val lastCandidate = orderedCandidates.last()
        val waiter: CompletableDeferred<Boolean>?
        synchronized(cacheLock) {
            if (closed) return fallback
            mergeKnownPtsLocked(windowPtsUs, defaultAnchorUs)
            anchorPtsUs = defaultAnchorUs
            val allCached = orderedCandidates.all { pts -> frameCache[pts]?.isRecycled == false }
            if (allCached) {
                waiter = null
            } else {
                val deferred = CompletableDeferred<Boolean>()
                pendingWaiters.getOrPut(lastCandidate) { mutableListOf() }.add(deferred)
                highPriorityTargetUs = lastCandidate
                highPriorityBatch = orderedCandidates
                scheduleWorkerLocked()
                waiter = deferred
            }
        }
        if (waiter != null) {
            withTimeoutOrNull(INITIAL_CALIBRATION_TIMEOUT_MS.milliseconds) { waiter.await() }
        }
        val candidatePixels = copyCachedAnchorPixels(orderedCandidates, thumbWidth, thumbHeight) ?: return fallback
        if (requirePixelMatch && candidatePixels.size != orderedCandidates.size) return null
        return FrameAnchorCalibrator.selectBestAnchorPtsUs(
            screenPixels = screenPixels,
            width = thumbWidth,
            height = thumbHeight,
            candidates = candidatePixels,
            defaultAnchorUs = defaultAnchorUs,
            requirePixelMatch = requirePixelMatch,
        )
    }

    private fun copyCachedAnchorPixels(orderedCandidates: List<Long>, thumbWidth: Int, thumbHeight: Int): List<Pair<Long, IntArray>>? {
        if (closed) return null
        return synchronized(cacheLock) {
                if (closed) return null
                orderedCandidates.mapNotNull { pts ->
                    val candidate = frameCache[pts]?.takeUnless(Bitmap::isRecycled) ?: return@mapNotNull null
                    val scaled =
                        if (candidate.width == thumbWidth && candidate.height == thumbHeight) {
                            candidate
                        } else {
                            candidate.scale(thumbWidth, thumbHeight)
                        }
                    try {
                        val pixels = IntArray(thumbWidth * thumbHeight)
                        scaled.getPixels(pixels, 0, thumbWidth, 0, 0, thumbWidth, thumbHeight)
                        pts to pixels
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
        synchronized(cacheLock) {
            if (closed) return
            mergeKnownPtsLocked(windowPtsUs, anchorUs)
            anchorPtsUs = anchorUs
            scheduleWorkerLocked()
        }
    }

    private fun mergeKnownPtsLocked(
        windowPtsUs: List<Long>,
        mustIncludeUs: Long,
    ) {
        if (windowPtsUs.isEmpty()) {
            if (mustIncludeUs !in knownPtsUs) {
                knownPtsUs = (knownPtsUs + mustIncludeUs).distinct().sorted()
            }
            return
        }
        val merged = (knownPtsUs + windowPtsUs + mustIncludeUs).distinct().sorted()
        // 仅保留锚点周围较宽的样本时间表，避免超长视频无限增长。
        val anchor = anchorPtsUs ?: mustIncludeUs
        val anchorIdx = merged.binarySearch(anchor).let { if (it >= 0) it else (-it - 1).coerceIn(0, merged.lastIndex) }
        val from = (anchorIdx - MAX_KNOWN_PTS_RADIUS).coerceAtLeast(0)
        val to = (anchorIdx + MAX_KNOWN_PTS_RADIUS).coerceAtMost(merged.lastIndex)
        knownPtsUs = merged.subList(from, to + 1)
    }

    private fun scheduleWorkerLocked() {
        if (closed || preloadScheduled) return
        preloadScheduled = true
        runCatching { worker.execute(::runDecodeLoop) }.onFailure { preloadScheduled = false }
    }

    private fun runDecodeLoop() {
        while (!closed) {
            val priorityTarget: Long?
            val priorityBatch: List<Long>
            val currentAnchor: Long?
            val ptsSnapshot: List<Long>
            synchronized(cacheLock) {
                priorityTarget = highPriorityTargetUs
                priorityBatch = highPriorityBatch
                highPriorityTargetUs = null
                highPriorityBatch = emptyList()
                currentAnchor = anchorPtsUs
                ptsSnapshot = knownPtsUs
            }

            if (priorityTarget != null) {
                val ok = handlePriorityTarget(priorityTarget, priorityBatch, ptsSnapshot)
                completeWaiters(priorityTarget, ok)
                continue
            }

            if (currentAnchor != null && ptsSnapshot.isNotEmpty()) {
                val progressed = stepBackgroundPreload(currentAnchor, ptsSnapshot)
                if (progressed) continue
            }

            synchronized(cacheLock) {
                if (highPriorityTargetUs == null) {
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
        targetUs: Long,
        explicitBatch: List<Long>,
        ptsSnapshot: List<Long>,
    ): Boolean {
        val required =
            if (explicitBatch.isNotEmpty()) {
                explicitBatch.toSet() + targetUs
            } else {
                val idx = ptsSnapshot.indexOf(targetUs)
                if (idx >= 0) {
                    val startIdx = (idx - BACKWARD_PRELOAD_COUNT).coerceAtLeast(0)
                    ptsSnapshot.subList(startIdx, idx + 1).toSet()
                } else {
                    setOf(targetUs)
                }
            }
        if (isAlreadyCached(targetUs) && (explicitBatch.isEmpty() || explicitBatch.all(::isAlreadyCached))) {
            return true
        }
        val missing = required.filterNot(::isAlreadyCached).sorted()
        if (missing.isEmpty()) return true
        return decodePriorityTarget(targetUs, missing, ptsSnapshot)
    }

    private fun decodePriorityTarget(targetUs: Long, missing: List<Long>, ptsSnapshot: List<Long>): Boolean {
        val startUs = missing.first()
        val endUs = missing.last()
        val wanted = missing.toSet()
        val canContinue = canContinueSequentially(startUs, ptsSnapshot)
        if (decodeRange(startUs, endUs, wanted, continueSequentially = canContinue, stopOnHighPriority = false)) {
            if (isAlreadyCached(targetUs)) return true
        }
        // 首轮失败或被前一次流状态干扰时，重置解码资源后再尝试一次。
        releaseDecoderOnly()
        if (decodeRange(startUs, endUs, wanted, continueSequentially = false, stopOnHighPriority = false)) {
            if (isAlreadyCached(targetUs)) return true
        }
        // 若硬件解码器异常，尝试切换至备选软件解码器。
        if (activeCodecIndex + 1 < codecCandidates.size) {
            activeCodecIndex++
            releaseDecoderOnly()
            return decodeRange(startUs, endUs, wanted, continueSequentially = false, stopOnHighPriority = false) &&
                isAlreadyCached(targetUs)
        }
        return false
    }

    private fun stepBackgroundPreload(
        anchorUs: Long,
        ptsSnapshot: List<Long>,
    ): Boolean {
        val anchorIdx = ptsSnapshot.indexOf(anchorUs)
        if (anchorIdx < 0) return false

        // 1. 优先补齐前向预载窗口（常驻解码器连续推进零 Seek）。
        val forwardEnd = min(ptsSnapshot.lastIndex, anchorIdx + FORWARD_PRELOAD_COUNT)
        val forwardTargets =
            if (anchorIdx < forwardEnd) {
                ptsSnapshot.subList(anchorIdx + 1, forwardEnd + 1)
            } else {
                emptyList()
            }
        val missingForward = forwardTargets.filterNot(::isAlreadyCached)
        if (missingForward.isNotEmpty()) {
            val firstMissing = missingForward.first()
            val lastMissing = missingForward.last()
            val sequential = canContinueSequentially(firstMissing, ptsSnapshot)
            decodeRange(
                startUs = firstMissing,
                endUs = lastMissing,
                captureTargets = missingForward.toSet(),
                continueSequentially = sequential,
                stopOnHighPriority = true,
            )
            return true
        }

        // 2. 检查后向预载窗口：当锚点左侧连续已缓存帧少于阈值且未触达首帧时，批量预载前驱帧。
        var consecutiveBackward = 0
        var scanIdx = anchorIdx - 1
        while (scanIdx >= 0 && consecutiveBackward < BACKWARD_PRELOAD_COUNT) {
            if (!isAlreadyCached(ptsSnapshot[scanIdx])) break
            consecutiveBackward++
            scanIdx--
        }
        val needsBackwardRefill =
            scanIdx >= 0 &&
                (consecutiveBackward < BACKWARD_REFILL_THRESHOLD || consecutiveBackward < min(BACKWARD_PRELOAD_COUNT, anchorIdx))
        if (needsBackwardRefill) {
            val batchEndIdx = scanIdx
            val batchStartIdx = (batchEndIdx - BACKWARD_BATCH_SIZE + 1).coerceAtLeast(0)
            val backwardTargets = ptsSnapshot.subList(batchStartIdx, batchEndIdx + 1).filterNot(::isAlreadyCached)
            if (backwardTargets.isNotEmpty()) {
                decodeRange(
                    startUs = backwardTargets.first(),
                    endUs = backwardTargets.last(),
                    captureTargets = backwardTargets.toSet(),
                    continueSequentially = false,
                    stopOnHighPriority = true,
                )
                return true
            }
        }
        return false
    }

    private fun canContinueSequentially(
        firstNeededUs: Long,
        ptsSnapshot: List<Long>,
    ): Boolean {
        val lastDecoded = decoderLastPtsUs ?: return false
        if (codec == null || extractor == null || decoderOutputEnded) return false
        if (firstNeededUs <= lastDecoded) return false
        val lastIdx = ptsSnapshot.indexOf(lastDecoded)
        val neededIdx = ptsSnapshot.indexOf(firstNeededUs)
        return lastIdx >= 0 && neededIdx >= 0 && neededIdx - lastIdx <= MAX_SEQUENTIAL_SKIP_FRAMES
    }

    @Suppress("TooGenericExceptionCaught") // 专用线程需将数据源和解码器异常转换为失败结果，交还预载队列处理。
    private fun decodeRange(
        startUs: Long,
        endUs: Long,
        captureTargets: Set<Long>,
        continueSequentially: Boolean,
        stopOnHighPriority: Boolean,
    ): Boolean {
        if (closed || captureTargets.isEmpty()) return false
        return try {
            ensureInitialized()
            val source = checkNotNull(extractor)
            val frameCapturer = checkNotNull(capturer)
            val decoder = ensureDecoder(frameCapturer)
            if (!continueSequentially) restartDecode(source, decoder, frameCapturer, startUs)
            val activeDecoder = checkNotNull(codec)
            val remaining = captureTargets.toMutableSet()
            val info = MediaCodec.BufferInfo()
            val deadline = SystemClock.elapsedRealtime() + DECODE_BATCH_TIMEOUT_MS
            var trailingInputPackets = 0
            var stopFeeding = false

            while (!closed && remaining.isNotEmpty() && SystemClock.elapsedRealtime() < deadline) {
                if (stopOnHighPriority && hasHighPriorityRequest()) return false
                if (!decoderInputEnded && !stopFeeding) {
                    val sampleTime = feedPacket(source, activeDecoder)
                    if (sampleTime != null && sampleTime > endUs) {
                        // 超出尾目标后继续喂入足以排空 B-pyramid 重排深度的包。
                        stopFeeding = ++trailingInputPackets >= B_FRAME_REORDER_MARGIN
                    }
                }
                val outputIndex = activeDecoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                if (outputIndex >= 0) {
                    if (readDecodedFrame(activeDecoder, frameCapturer, outputIndex, info, remaining)) break
                } else if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER && stopFeeding && !decoderInputEnded) {
                    // 若重排池还留有目标帧，再送入一个包驱动输出。
                    stopFeeding = false
                    trailingInputPackets = B_FRAME_REORDER_MARGIN - 2
                }
            }
            remaining.isEmpty()
        } catch (failure: Exception) {
            RedactingLogger.w("FrameStep", "暂停预载解码失败：" + failure.javaClass.simpleName)
            releaseDecoderOnly()
            false
        }
    }

    private fun restartDecode(
        source: MediaExtractor,
        decoder: MediaCodec,
        capturer: OffscreenFrameCapturer,
        startUs: Long,
    ) {
        runCatching { decoder.flush() }.onFailure {
            releaseDecoderOnly()
            ensureDecoder(capturer)
        }
        decoderInputEnded = false
        decoderOutputEnded = false
        decoderLastPtsUs = null
        source.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    }

    private fun feedPacket(
        source: MediaExtractor,
        decoder: MediaCodec,
    ): Long? {
        val index = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        if (index < 0) return null
        val buffer = checkNotNull(decoder.getInputBuffer(index))
        val size = source.readSampleData(buffer, 0)
        if (size < 0) {
            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            decoderInputEnded = true
            return null
        }
        val pts = source.sampleTime
        decoder.queueInputBuffer(index, 0, size, pts, 0)
        source.advance()
        return pts
    }

    private fun readDecodedFrame(
        decoder: MediaCodec,
        capturer: OffscreenFrameCapturer,
        index: Int,
        info: MediaCodec.BufferInfo,
        remaining: MutableSet<Long>,
    ): Boolean {
        val pts = info.presentationTimeUs
        val capture = info.size > 0 && pts in remaining && !closed
        if (capture) capturer.resetPendingFrame()
        decoder.releaseOutputBuffer(index, capture)
        if (capture) {
            capturer.captureRenderedFrame()?.let { bitmap ->
                putFrame(pts, bitmap)
                remaining.remove(pts)
            }
        }
        if (info.size > 0) decoderLastPtsUs = max(decoderLastPtsUs ?: Long.MIN_VALUE, pts)
        val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        if (ended) decoderOutputEnded = true
        return ended
    }

    private fun MediaFormat.intOrZero(key: String): Int = if (containsKey(key)) getInteger(key) else 0

    private fun ensureInitialized() {
        if (extractor != null && capturer != null) return
        val source = MediaExtractor()
        extractor = source
        val videoTrack = checkNotNull(configureSource(source)) { "无法匹配当前视频轨" }
        source.selectTrack(videoTrack)
        val trackFormat = source.getTrackFormat(videoTrack)
        format = trackFormat
        val rawWidth = trackFormat.intOrZero(MediaFormat.KEY_WIDTH)
        val rawHeight = trackFormat.intOrZero(MediaFormat.KEY_HEIGHT)
        val rotation = trackFormat.intOrZero(MediaFormat.KEY_ROTATION)
        val rotated = rotation == 90 || rotation == 270
        val displayW = if (rotated) rawHeight else rawWidth
        val displayH = if (rotated) rawWidth else rawHeight
        if (displayW > 0 && displayH > 0) {
            decodedVideoSize = displayW to displayH
            val boundedEdge = targetMaxEdgePx.coerceIn(MIN_CACHE_EDGE_PX, MAX_CACHE_EDGE_PX)
            val maxDim = max(displayW, displayH)
            val scale = if (maxDim > boundedEdge) boundedEdge.toDouble() / maxDim else 1.0
            cacheWidth = ((displayW * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
            cacheHeight = ((displayH * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
        } else {
            cacheWidth = FALLBACK_CAPTURE_WIDTH
            cacheHeight = FALLBACK_CAPTURE_HEIGHT
        }

        val mime = checkNotNull(trackFormat.getString(MediaFormat.KEY_MIME))
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val softwareCodecs =
            codecs.codecInfos
                .filter { info ->
                    !info.isEncoder && info.isSoftwareOnly &&
                        info.supportedTypes.any { it.equals(mime, true) } &&
                        info.getCapabilitiesForType(mime).isFormatSupported(trackFormat)
                }.map { it.name }
        val hardwareCodecs =
            codecs.codecInfos
                .filter { info ->
                    !info.isEncoder && info.isHardwareAccelerated &&
                        !info.name.contains("goldfish", true) && !info.name.contains("ranchu", true) &&
                        info.supportedTypes.any { it.equals(mime, true) } &&
                        info.getCapabilitiesForType(mime).isFormatSupported(trackFormat)
                }.map { it.name }
        val isUhd = displayW.toLong() * displayH.toLong() > 1920L * 1088L
        val ordered =
            if (isUhd) {
                hardwareCodecs + softwareCodecs
            } else {
                softwareCodecs + hardwareCodecs
            }.distinct()
        codecCandidates = ordered.ifEmpty { listOfNotNull(codecs.findDecoderForFormat(trackFormat)) }
        check(codecCandidates.isNotEmpty()) { "没有可用的视频解码器：$mime" }
        activeCodecIndex = 0
        capturer = OffscreenFrameCapturer(cacheWidth, cacheHeight)
    }

    private fun ensureDecoder(frameCapturer: OffscreenFrameCapturer): MediaCodec {
        codec?.let { return it }
        val codecName = codecCandidates[activeCodecIndex.coerceIn(0, codecCandidates.lastIndex)]
        val decoder = MediaCodec.createByCodecName(codecName)
        decoder.configure(checkNotNull(format), frameCapturer.surface, null, 0)
        decoder.start()
        codec = decoder
        decoderLastPtsUs = null
        decoderInputEnded = false
        decoderOutputEnded = false
        return decoder
    }

    private fun putFrame(
        ptsUs: Long,
        bitmap: Bitmap,
    ) {
        synchronized(cacheLock) {
            if (closed) {
                bitmap.recycle()
                return
            }
            val old = frameCache.put(ptsUs, bitmap)
            if (old != null && old !== bitmap && !old.isRecycled) old.recycle()
            evictLocked()
        }
    }

    private fun evictLocked() {
        val frameBytes = max(1L, cacheWidth.toLong() * cacheHeight.toLong() * 4L)
        val capacity = (MAX_CACHE_BYTES / frameBytes).toInt().coerceIn(MIN_CACHED_FRAMES, MAX_CACHED_FRAMES)
        val anchor = anchorPtsUs ?: return
        while (frameCache.size > capacity) {
            val farthest = frameCache.keys.maxByOrNull { abs(it - anchor) } ?: break
            if (farthest == anchor) break
            val removed = frameCache.remove(farthest)
            if (removed != null && !removed.isRecycled) removed.recycle()
        }
    }

    private fun isAlreadyCached(ptsUs: Long): Boolean =
        synchronized(cacheLock) {
            frameCache[ptsUs]?.isRecycled == false
        }

    private fun hasHighPriorityRequest(): Boolean =
        synchronized(cacheLock) {
            highPriorityTargetUs != null
        }

    private fun completeWaiters(
        targetUs: Long,
        success: Boolean,
    ) {
        val waiters = synchronized(cacheLock) { pendingWaiters.remove(targetUs) } ?: return
        waiters.forEach { it.complete(success) }
    }

    private fun releaseDecoderOnly() {
        val active = codec
        codec = null
        decoderLastPtsUs = null
        decoderInputEnded = false
        decoderOutputEnded = false
        runCatching { active?.release() }
    }

    private fun releaseWorkerResources() {
        releaseDecoderOnly()
        runCatching { capturer?.close() }
        capturer = null
        runCatching { extractor?.release() }
        extractor = null
    }

    /** 释放解码器、离屏 EGL 资源、帧缓存位图与工作线程。 */
    override fun close() {
        if (closed) return
        closed = true
        val waitersToFail: List<CompletableDeferred<Boolean>>
        synchronized(cacheLock) {
            waitersToFail = pendingWaiters.values.flatten()
            pendingWaiters.clear()
            frameCache.values.forEach { bitmap -> if (!bitmap.isRecycled) bitmap.recycle() }
            frameCache.clear()
            knownPtsUs = emptyList()
        }
        waitersToFail.forEach { it.complete(false) }
        runCatching { worker.execute(::releaseWorkerResources) }
        worker.shutdown()
    }

    /** 预载窗口半径、内存预算及解码等待超时常量。 */
    private companion object {
        const val BACKWARD_PRELOAD_COUNT = 12
        const val FORWARD_PRELOAD_COUNT = 12
        const val BACKWARD_REFILL_THRESHOLD = 8
        const val BACKWARD_BATCH_SIZE = 16
        const val MIN_CACHED_FRAMES = 8
        const val MAX_CACHED_FRAMES = 28
        const val MAX_CACHE_BYTES = 96L * 1024L * 1024L
        const val MIN_CACHE_EDGE_PX = 640
        const val MAX_CACHE_EDGE_PX = 1600
        const val MAX_KNOWN_PTS_RADIUS = 120
        const val MAX_SEQUENTIAL_SKIP_FRAMES = 6
        const val B_FRAME_REORDER_MARGIN = 20
        const val DEQUEUE_TIMEOUT_US = 4_000L
        const val DECODE_BATCH_TIMEOUT_MS = 8_000L
        const val DECODE_WAIT_TIMEOUT_MS = 8_500L
        const val INITIAL_CALIBRATION_TIMEOUT_MS = 2_500L
    }
}
