package com.unscientificjszhai.justplayer.player.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal const val BUFFERING_COMPLETE_PERCENT = 100f
private const val FRAME_CLOCK_TOLERANCE_US = 1_500L
private const val MICROS_PER_MILLISECOND = 1_000L

/**
 * 保护播放中发起的时间定位，在引擎完成缓冲重置并真正输出新位置画面前屏蔽在途旧时钟与旧缓冲残帧，避免进度条跳回起点后再跳回目标点。
 */
internal class ActiveSeekGuard {
    /** 当前定位保护是否处于激活状态。 */
    var isActive: Boolean = false
        private set

    /** 本次定位请求的目标位置，单位为毫秒。 */
    var targetMs: Long = 0L
        private set

    /** 本次定位请求是否已收到引擎 `Buffering(100%)` 确认输入缓冲重置完成。 */
    val isBufferingCompleted: Boolean
        get() = sawBufferingComplete

    /** 本次定位保护对应的起跳前原始播放位置，单位为毫秒；供连续快进快退期间保留真实起跳点。 */
    val currentOriginMs: Long
        get() = originMs

    private var originMs: Long = 0L
    private var precise: Boolean = false
    private var monotonicFromTarget: Boolean = false
    private var sawBuffering: Boolean = false
    private var sawBufferingComplete: Boolean = false
    private var startedElapsedMs: Long = 0L
    private var deadlineElapsedMs: Long = 0L

    /**
     * 启动一次新的播放态定位保护。
     *
     * @param targetMs 目标播放位置，单位为毫秒。
     * @param originMs 发起定位前的原播放位置，单位为毫秒。
     * @param precise 本次是否为精确定位。
     * @param nowElapsedMs 当前系统单调时钟，单位为毫秒。
     * @param monotonicFromTarget 为真时要求新位置首帧落地前不显示早于 [targetMs] 的时间，消除逐帧恢复跨整秒闪烁。
     * @param timeoutMs 保护的最长持续时长，单位为毫秒，超时后自动释放。
     */
    fun start(
        targetMs: Long,
        originMs: Long,
        precise: Boolean,
        nowElapsedMs: Long,
        monotonicFromTarget: Boolean = false,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ) {
        this.isActive = true
        this.targetMs = targetMs
        this.originMs = originMs
        this.precise = precise
        this.monotonicFromTarget = monotonicFromTarget
        this.sawBuffering = false
        this.sawBufferingComplete = false
        this.startedElapsedMs = nowElapsedMs
        this.deadlineElapsedMs = nowElapsedMs + timeoutMs
    }

    /** 清除当前定位保护状态。 */
    fun clear() {
        isActive = false
        targetMs = 0L
        originMs = 0L
        precise = false
        monotonicFromTarget = false
        sawBuffering = false
        sawBufferingComplete = false
        startedElapsedMs = 0L
        deadlineElapsedMs = 0L
    }

    /**
     * 记录在定位过渡期间收到的引擎缓冲进度，用于区分旧解码缓冲残帧与新定位周期的输出。
     *
     * @param percent 引擎报告的缓冲百分比，范围 0 至 100。
     */
    fun onBuffering(percent: Float) {
        if (!isActive) return
        sawBuffering = true
        if (percent >= BUFFERING_COMPLETE_PERCENT) sawBufferingComplete = true
    }

    /**
     * 判断当前是否已越过旧缓冲残帧阶段，可以开始采信底层新的帧/音频输出统计。
     *
     * @param nowElapsedMs 当前系统单调时钟，单位为毫秒。
     * @return 已完成本次定位缓冲重置，或超时未触发缓冲事件时为真。
     */
    fun isReadyForOutputConfirmation(nowElapsedMs: Long): Boolean =
        !isActive || sawBufferingComplete || (!sawBuffering && nowElapsedMs - startedElapsedMs >= NO_BUFFERING_FALLBACK_MS)

    /**
     * 根据引擎新上报的时间与缓冲后的媒体输出确认状态，计算界面应展示的稳定进度并决定是否结束保护。
     *
     * @param reportedMs 引擎本次上报的媒体时间，单位为毫秒。
     * @param hasPostBufferOutput 在确认越过旧缓冲残帧阶段后是否观察到新的视频或音频输出。
     * @param nowElapsedMs 当前系统单调时钟，单位为毫秒。
     * @return 本次应呈现给界面的稳定播放位置，单位为毫秒。
     */
    fun resolveTimeChanged(
        reportedMs: Long,
        hasPostBufferOutput: Boolean,
        nowElapsedMs: Long,
    ): Long {
        if (!isActive) return reportedMs
        if (nowElapsedMs >= deadlineElapsedMs) {
            clear()
            return reportedMs
        }
        if (!isReadyForOutputConfirmation(nowElapsedMs) || !hasPostBufferOutput) return targetMs
        val landed = if (precise) preciseLanding(reportedMs) else leftOldPosition(reportedMs)
        if (!landed) return targetMs
        clear()
        return reportedMs
    }

    private fun preciseLanding(reportedMs: Long): Boolean {
        val tolerance = (targetMs - PRECISE_BACK_TOLERANCE_MS)..(targetMs + PRECISE_FORWARD_TOLERANCE_MS)
        return reportedMs in tolerance && (!monotonicFromTarget || reportedMs >= targetMs)
    }

    private fun leftOldPosition(reportedMs: Long): Boolean {
        val farFromOrigin = abs(targetMs - originMs) > ORIGIN_SEPARATION_MS
        val nearOrigin = reportedMs in (originMs - ORIGIN_BACK_TOLERANCE_MS)..(originMs + ORIGIN_FORWARD_TOLERANCE_MS)
        return !farFromOrigin || !nearOrigin
    }

    /** 定位保护使用的默认超时、缓冲回退阈值与精确落地容差常量。 */
    private companion object {
        const val DEFAULT_TIMEOUT_MS = 2_500L
        const val NO_BUFFERING_FALLBACK_MS = 300L
        const val ORIGIN_SEPARATION_MS = 1_200L
        const val ORIGIN_BACK_TOLERANCE_MS = 250L
        const val ORIGIN_FORWARD_TOLERANCE_MS = 750L
        const val PRECISE_BACK_TOLERANCE_MS = 120L
        const val PRECISE_FORWARD_TOLERANCE_MS = 800L
    }
}

/**
 * 计算传给毫秒级引擎定位接口的安全采样点，使定位时间严格落在目标帧区间 `[targetPtsUs, nextFramePtsUs)` 内，避免向下截断导致差一帧。
 *
 * @param targetPtsUs 目标帧的真实呈现时间戳，单位为微秒。
 * @param nextFramePtsUs 已知的下一帧呈现时间戳，单位为微秒；未知时为空。
 * @return 校准后的整数毫秒定位参数。
 */
internal fun calibratedFrameSeekMs(
    targetPtsUs: Long,
    nextFramePtsUs: Long?,
): Long {
    if (targetPtsUs <= 0L) return 0L
    val ceilMs = (targetPtsUs + 999L) / 1_000L
    if (nextFramePtsUs != null && nextFramePtsUs > targetPtsUs + FRAME_CLOCK_TOLERANCE_US) {
        val midUs = targetPtsUs + min(4_000L, (nextFramePtsUs - targetPtsUs) / 2L)
        val midMs = midUs / 1_000L
        val candidateMs = max(ceilMs, midMs)
        if (candidateMs * MICROS_PER_MILLISECOND < nextFramePtsUs) return candidateMs
        if (ceilMs * MICROS_PER_MILLISECOND < nextFramePtsUs) return ceilMs
    }
    return ceilMs
}

/**
 * 将引擎向下截断的整数毫秒暂停时刻吸附对齐至最准确的容器视频帧呈现时间戳，消除 24fps/30fps/60fps 非整毫秒帧因截断误退一帧的问题。
 *
 * @param samplesUs 局部时间窗口内按任意顺序扫描得到的视频样本呈现时间戳，单位为微秒。
 * @param reportedTimeMs 引擎上报的整数毫秒暂停位置。
 * @param durationUs 媒体总时长，单位为微秒。
 * @return 覆盖该暂停时刻的视频帧呈现时间戳，单位为微秒；窗口内无样本时为空。
 */
internal fun resolvePauseAnchorPtsUs(
    samplesUs: List<Long>,
    reportedTimeMs: Long,
    durationUs: Long,
): Long? {
    if (samplesUs.isEmpty()) return null
    val sorted = samplesUs.distinct().sorted()
    val clampedDuration = durationUs.coerceAtLeast(0L)
    val baseUs = (reportedTimeMs.coerceAtLeast(0L) * 1_000L).coerceAtMost(clampedDuration)
    val upperBoundUs = (baseUs + PAUSE_CLOCK_SNAP_TOLERANCE_US).coerceAtMost(clampedDuration)
    return sorted.lastOrNull { it <= upperBoundUs } ?: sorted.firstOrNull()
}

/**
 * 计算暂停瞬间应保留的已确认播放位置，避免播放态音频缓冲时钟与暂停时钟不一致导致换轨或保存进度回退。
 *
 * @param previousConfirmedMs 暂停前状态中的已确认播放位置，单位为毫秒；尚未确认输出时为空。
 * @param pausePositionMs 暂停时引擎返回的当前位置，单位为毫秒。
 * @param hasActiveUnconfirmedSeek 暂停瞬间是否存在尚未落地输出的在途定位目标。
 * @return 暂停态应使用的已确认播放位置，单位为毫秒；尚未确认或存在未落地定位时保持原值。
 */
internal fun resolvePausedConfirmedPositionMs(
    previousConfirmedMs: Long?,
    pausePositionMs: Long,
    hasActiveUnconfirmedSeek: Boolean,
): Long? = if (!hasActiveUnconfirmedSeek && previousConfirmedMs != null) pausePositionMs else previousConfirmedMs

private const val PAUSE_CLOCK_SNAP_TOLERANCE_US = 1_500L
