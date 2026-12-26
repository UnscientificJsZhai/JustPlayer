package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

private const val IN_FLIGHT_REUSE_MARGIN_DIVISOR = 4
private const val MIN_IN_FLIGHT_REUSE_MARGIN_MS = 150
private const val LOADER_LOG_TAG = "AsyncSubtitleLoader"

/**
 * 协调外挂磁盘索引字幕（[IndexedAssTrack] 与 [IndexedTextTrack]）后台单飞（Single-flight）IO 预热的调度器。
 *
 * 实时主线程渲染路径严禁直接执行磁盘读取；本协调器负责：
 * - 同一会话、同一轨道、同一容器字体版本且目标时间已落在在途加载窗口安全区内时直接复用在途任务，杜绝重复读盘；
 * - 遇到大跨度 Seek、切轨或容器字体版本变更时通过 [AtomicBoolean] 协作取消在途磁盘读取并无缝接力最新目标；
 * - 所有阻塞 I/O 仅在 `withContext(ioDispatcher)` 内的非挂起函数执行，异常严格隔离并记录脱敏日志，
 *   对已失效文档熔断拦截避免 50ms 轮询无限重试，且在 `finally` 中清理全部在途状态。
 *
 * 本类的 [request]、[cancelAll] 与 [clearFailedDocuments] 须由主线程（或与 [scope] 同串行调度器）调用。
 *
 * @param scope 承载主线程状态机与回调的协程作用域。
 * @param ioDispatcher 执行阻塞磁盘读取与窗口打包的 IO 调度器。
 * @param prewarmExecutor 在 IO 线程执行的阻塞预热回调，入参为 `(document, sampleTimeMs, isCancelled)`，返回是否成功提交。
 * @param targetCoveragePlanner 规划目标时刻预计覆盖窗口 `[startMs, endMs)`，用于单飞在途复用判定。
 * @param needsPrewarmChecker 判断指定时刻是否需要触发后台预热。
 * @param onWindowCommittedOnMain 后台成功提交窗口后在主线程执行的刷新回调，入参为 `(trackId, sessionGeneration)`。
 * @param onWindowLoadFailedOnMain 后台读盘异常并熔断该文档后在主线程执行的回调，入参为 `(trackId, sessionGeneration)`。
 */
@Suppress("LongParameterList") // 注入协程域、调度器、规划/执行回调与主线程成功/失败回调以保持完全可测。
internal class AsyncSubtitleWindowLoader(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val prewarmExecutor: (SubtitleDocument, Long, () -> Boolean) -> Boolean,
    private val targetCoveragePlanner: (SubtitleDocument, Long) -> IndexedWindowBounds?,
    private val needsPrewarmChecker: (SubtitleDocument, Long) -> Boolean,
    private val onWindowCommittedOnMain: (trackId: String, sessionGeneration: Int) -> Unit,
    private val onWindowLoadFailedOnMain: (trackId: String, sessionGeneration: Int) -> Unit = { _, _ -> },
) {
    /**
     * 封装一次待执行或在途的窗口预热请求。
     *
     * @property trackId 当前激活的外挂字幕轨标识。
     * @property document 对应的字幕文档实例。
     * @property sampleTimeMs 扣除字幕延迟后的采样时刻，单位毫秒。
     * @property sessionGeneration 发起请求时的播放会话代数。
     * @property fontsGeneration 发起请求时的容器字体版本号。
     */
    private data class LoadRequest(
        val trackId: String,
        val document: SubtitleDocument,
        val sampleTimeMs: Long,
        val sessionGeneration: Int,
        val fontsGeneration: Long,
    )

    private var workerJob: Job? = null
    private var inFlightRequest: LoadRequest? = null
    private var inFlightCoverage: IndexedWindowBounds? = null
    private var inFlightCancelFlag: AtomicBoolean? = null
    private var pendingRequest: LoadRequest? = null
    private var activeEpoch: Long = 0L
    private var dispatchingCommitCallback: Boolean = false
    private var lastCommittedRequest: LoadRequest? = null
    private val failedDocuments: MutableSet<SubtitleDocument> = Collections.newSetFromMap(IdentityHashMap())

    /**
     * 请求为 [trackId] 对应的 [document] 异步预热覆盖 [sampleTimeMs] 的磁盘窗口。
     *
     * @param trackId 外挂字幕轨标识。
     * @param document 目标字幕文档。
     * @param sampleTimeMs 扣除用户延迟后的采样时刻，单位毫秒。
     * @param sessionGeneration 当前播放会话代数。
     * @param isSeek 本次请求是否由 Seek 或容器字体重载触发；为真且超出在途覆盖范围时会协作中止在途读盘。
     * @param fontsGeneration 当前容器字体版本号，变化时强制中止旧版本在途任务并接力重载。
     */
    @Suppress("LongParameterList") // 集中接收轨道、文档、采样时刻、会话代数、Seek 标志与容器字体版本。
    fun request(
        trackId: String,
        document: SubtitleDocument,
        sampleTimeMs: Long,
        sessionGeneration: Int,
        isSeek: Boolean = false,
        fontsGeneration: Long = 0L,
    ) {
        if (document in failedDocuments) return
        val clampedMs = sampleTimeMs.coerceAtLeast(0L)
        val next = LoadRequest(trackId, document, clampedMs, sessionGeneration, fontsGeneration)
        if (isSameCommitReentrant(next, isSeek)) return
        if (!needsPrewarmChecker(document, clampedMs)) return
        if (isSeek || lastCommittedRequest?.let { !isSameTarget(it, next) } == true) {
            lastCommittedRequest = null
        }
        if (workerJob?.isActive == true) {
            enqueueWhileActive(next, isSeek)
            return
        }
        pendingRequest = next
        val job = scope.launch { drainLoop() }
        workerJob = job
        job.invokeOnCompletion { if (workerJob === job) workerJob = null }
    }

    /** 取消在途与排队中的全部窗口预热任务，并递增代数确保陈旧提交不会再触发主线程回调。 */
    fun cancelAll() {
        activeEpoch++
        pendingRequest = null
        lastCommittedRequest = null
        inFlightCancelFlag?.set(true)
        inFlightRequest = null
        inFlightCoverage = null
        inFlightCancelFlag = null
        workerJob?.cancel()
        workerJob = null
    }

    /** 清空已熔断的失效文档记录（应在会话关闭、停止或切换媒体时调用）。 */
    fun clearFailedDocuments() {
        failedDocuments.clear()
        lastCommittedRequest = null
    }

    private fun enqueueWhileActive(
        next: LoadRequest,
        isSeek: Boolean,
    ) {
        if (isCoveredByInFlight(next, isSeek)) return
        pendingRequest = next
        val current = inFlightRequest
        val switchedTarget = current != null && !isSameTarget(current, next)
        if (isSeek || switchedTarget) {
            inFlightCancelFlag?.set(true)
        }
    }

    private fun isSameCommitReentrant(
        next: LoadRequest,
        isSeek: Boolean,
    ): Boolean {
        if (!dispatchingCommitCallback || isSeek) return false
        val last = lastCommittedRequest ?: return false
        return isSameTarget(last, next) && last.sampleTimeMs == next.sampleTimeMs
    }

    private fun isSameTarget(
        a: LoadRequest,
        b: LoadRequest,
    ): Boolean =
        a.sessionGeneration == b.sessionGeneration &&
            a.trackId == b.trackId &&
            a.document === b.document &&
            a.fontsGeneration == b.fontsGeneration

    private suspend fun drainLoop() {
        while (true) {
            val req = pendingRequest ?: break
            pendingRequest = null
            if (req.document in failedDocuments || !needsPrewarmChecker(req.document, req.sampleTimeMs)) continue
            processSingleRequest(req)
        }
    }

    @Suppress("TooGenericExceptionCaught") // 后台读盘异常须在隔离边界内统一捕获熔断，严禁逃逸取消会话兄弟协程。
    private suspend fun processSingleRequest(req: LoadRequest) {
        val epoch = activeEpoch
        val cancelFlag = AtomicBoolean(false)
        inFlightRequest = req
        inFlightCoverage = targetCoveragePlanner(req.document, req.sampleTimeMs)
        inFlightCancelFlag = cancelFlag
        var committed = false
        var failed = false
        try {
            committed =
                withContext(ioDispatcher) {
                    executePrewarmBlocking(req.document, req.sampleTimeMs, cancelFlag)
                }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            RedactingLogger.w(
                LOADER_LOG_TAG,
                "后台预热外挂字幕窗口失败（track=${req.trackId}，error=${e.javaClass.simpleName}），已隔离该字幕文档",
            )
            failed = true
        } finally {
            inFlightRequest = null
            inFlightCoverage = null
            inFlightCancelFlag = null
        }
        if (failed && !cancelFlag.get()) {
            failedDocuments.add(req.document)
            if (activeEpoch == epoch) {
                onWindowLoadFailedOnMain(req.trackId, req.sessionGeneration)
            }
        } else if (committed && activeEpoch == epoch && !cancelFlag.get()) {
            dispatchCommitCallback(req)
        }
    }

    private fun dispatchCommitCallback(req: LoadRequest) {
        lastCommittedRequest = req
        dispatchingCommitCallback = true
        try {
            onWindowCommittedOnMain(req.trackId, req.sessionGeneration)
        } finally {
            dispatchingCommitCallback = false
        }
    }

    private fun executePrewarmBlocking(
        document: SubtitleDocument,
        sampleTimeMs: Long,
        cancelFlag: AtomicBoolean,
    ): Boolean = prewarmExecutor(document, sampleTimeMs) { cancelFlag.get() }

    private fun isCoveredByInFlight(
        next: LoadRequest,
        isSeek: Boolean,
    ): Boolean {
        val current = inFlightRequest ?: return false
        if (!isSameTarget(current, next)) return false
        val cov = inFlightCoverage ?: return false
        val tMs = next.sampleTimeMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        if (tMs !in cov.startMs..<cov.endMs) return false
        if (isSeek) return true
        val span = (cov.endMs - cov.startMs).coerceAtLeast(1)
        val margin = (span / IN_FLIGHT_REUSE_MARGIN_DIVISOR).coerceAtLeast(MIN_IN_FLIGHT_REUSE_MARGIN_MS)
        return tMs <= maxOf(cov.startMs, cov.endMs - margin)
    }
}
