package com.unscientificjszhai.justplayer.player.engine

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 指定按视频呈现顺序查找上一帧或下一帧。 */
enum class FrameStepDirection {
    FORWARD,
    BACKWARD,
}

/** 区分已到达帧边界、输入不可定位和解码受限。 */
enum class FrameStepUnavailableReason {
    AT_FIRST_FRAME, // 已到达首帧，无法继续向后退，但可向下一帧移动
    AT_LAST_FRAME, // 已到达尾帧，无法继续向前进，但可向上一帧移动
    STREAM_NOT_SEEKABLE, // 当前网络流不支持随机定位（如不支持 REST 的受限 FTP）
    ENGINE_DECODE_RESTRICTED, // 当前编码或解码管线受限
}

/** 记录一次逐帧操作实际呈现的画面或无法完成的原因。 */
sealed interface FrameStepResult {
    /**
     * 表示目标帧已呈现，并标记已知的时间轴边界。
     *
     * @property presentedPtsUs 已呈现帧的时间戳，单位为微秒。
     * @property atFirstFrame 是否已确认本帧为首帧。
     * @property atLastFrame 是否已确认本帧为尾帧。
     */
    data class Success(
        val presentedPtsUs: Long,
        val atFirstFrame: Boolean,
        val atLastFrame: Boolean,
    ) : FrameStepResult

    /**
     * 表示本次逐帧操作无法在指定方向继续。
     *
     * @property direction 本次请求的逐帧方向。
     * @property reason 无法继续的边界或能力限制。
     */
    data class Unavailable(
        val direction: FrameStepDirection,
        val reason: FrameStepUnavailableReason,
    ) : FrameStepResult
}

/** 为逐帧控制器提供样本时间戳查询和单帧显示。 */
internal interface FrameStepBackend {
    val canStep: Boolean
    val durationUs: Long

    /**
     * 读取指定时间区间的视频样本呈现时间戳。
     *
     * @param start 包含在查询中的起点，单位为微秒。
     * @param end 排他的区间终点，单位为微秒。
     * @return 区间内找到的视频样本时间戳，单位为微秒。
     */
    suspend fun samples(
        start: Long,
        end: Long,
    ): List<Long>

    /**
     * 请求后端呈现指定时间戳的画面。
     *
     * @param target 目标帧的呈现时间戳，单位为微秒。
     * @param next 已知的后一帧时间戳，单位为微秒；未知时为空。
     * @param fast 是否允许后端采用快速定位。
     * @return 后端是否成功呈现了目标帧。
     */
    suspend fun render(
        target: Long,
        next: Long?,
        fast: Boolean,
    ): Boolean
}

/**
 * 串行处理逐帧请求，根据样本时间戳定位相邻帧，支持可变帧率视频。
 *
 * @param backend 用于查询样本时间戳和呈现目标帧的后端。
 */
internal class FrameStepController(
    private val backend: FrameStepBackend,
) {
    private val mutex = Mutex()
    var presented: Long? = null
        private set

    /** 清除已呈现帧的锚点，等待下次暂停或定位重新确认画面。 */
    fun reset() {
        presented = null
    }

    /**
     * 显示覆盖指定时刻的画面；可变帧率视频中的长静帧可能早于目标时刻开始。
     *
     * @param positionUs 需要显示的媒体时刻，单位为微秒。
     * @return 是否找到并成功呈现覆盖该时刻的画面。
     */
    suspend fun showAt(positionUs: Long): Boolean =
        mutex.withLock {
            val duration = backend.durationUs
            if (!backend.canStep || duration <= 0) return@withLock false
            val position = positionUs.coerceIn(0, duration)
            var window = 500_000L
            while (true) {
                val start = (position - window).coerceAtLeast(0)
                val end = (position + window).coerceAtMost(duration + 1)
                val samples = backend.samples(start, end)
                val target = samples.filter { it <= position }.maxOrNull() ?: samples.minOrNull()?.takeIf { start == 0L }
                if (target != null) {
                    val rendered = backend.render(target, null, false)
                    if (rendered) presented = target
                    return@withLock rendered
                }
                if (start == 0L && end > duration) return@withLock false
                window = (window * 2).coerceAtMost(duration + 1)
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

    /**
     * 仅绑定已校准的初始锚点帧并探测首尾帧边界，不触发向屏幕重绘覆盖当前暂停画面。
     *
     * @param targetUs 已确认覆盖当前暂停画面的容器帧呈现时间戳，单位为微秒。
     * @return 带首尾帧标记的锚点结果，不支持逐帧时返回不可用原因。
     */
    suspend fun bindInitialAnchor(targetUs: Long): FrameStepResult =
        mutex.withLock {
            if (!backend.canStep) {
                return@withLock FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.STREAM_NOT_SEEKABLE)
            }
            val duration = backend.durationUs
            if (duration <= 0L) {
                return@withLock FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
            }
            val start = (targetUs - 500_000L).coerceAtLeast(0L)
            val end = (targetUs + 500_000L).coerceAtMost(duration + 1L)
            val frames = backend.samples(start, end).distinct().sorted()
            presented = targetUs
            val hasBefore = frames.any { it < targetUs }
            val hasAfter = frames.any { it > targetUs }
            val atFirst =
                if (hasBefore) {
                    false
                } else if (start == 0L) {
                    true
                } else {
                    !hasSampleInRange(0L, targetUs)
                }
            val atLast =
                if (hasAfter) {
                    false
                } else if (end > duration) {
                    true
                } else {
                    !hasSampleInRange(targetUs + 1L, duration + 1L)
                }
            FrameStepResult.Success(targetUs, atFirstFrame = atFirst, atLastFrame = atLast)
        }

    /**
     * 直接将已校准的呈现时间戳作为当前逐帧会话锚点进行呈现，并探测首尾帧边界状态。
     *
     * @param targetUs 已确认的目标帧呈现时间戳，单位为微秒。
     * @return 成功时返回带首尾帧标记的结果，无法呈现时返回不可用原因。
     */
    suspend fun anchorAt(targetUs: Long): FrameStepResult =
        mutex.withLock {
            if (!backend.canStep) {
                return@withLock FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.STREAM_NOT_SEEKABLE)
            }
            val duration = backend.durationUs
            if (duration <= 0L) {
                return@withLock FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
            }
            val start = (targetUs - 500_000L).coerceAtLeast(0L)
            val end = (targetUs + 500_000L).coerceAtMost(duration + 1L)
            val frames = backend.samples(start, end).distinct().sorted()
            val index = frames.indexOf(targetUs)
            val nextPts = if (index >= 0) frames.getOrNull(index + 1) else frames.firstOrNull { it > targetUs }
            if (!backend.render(targetUs, nextPts, false)) {
                return@withLock FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
            }
            presented = targetUs
            val hasBefore = frames.any { it < targetUs }
            val hasAfter = frames.any { it > targetUs }
            val atFirst =
                if (hasBefore) {
                    false
                } else if (start == 0L) {
                    true
                } else {
                    !hasSampleInRange(0L, targetUs)
                }
            val atLast =
                if (hasAfter) {
                    false
                } else if (end > duration) {
                    true
                } else {
                    !hasSampleInRange(targetUs + 1L, duration + 1L)
                }
            FrameStepResult.Success(targetUs, atFirstFrame = atFirst, atLastFrame = atLast)
        }

    private suspend fun hasSampleInRange(
        start: Long,
        end: Long,
    ): Boolean {
        if (start >= end) return false
        return backend.samples(start, end).any { it in start until end }
    }

    /**
     * 从已确认呈现的暂停帧出发，扩展搜索窗口并显示指定方向的相邻帧。
     *
     * @param direction 相对于当前帧的移动方向。
     * @return 已显示帧的时间戳及边界信息，或无法移动的原因。
     */
    suspend fun step(direction: FrameStepDirection): FrameStepResult =
        mutex.withLock {
            if (!backend.canStep) return@withLock FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.STREAM_NOT_SEEKABLE)
            val duration = backend.durationUs
            val position = presented
            if (duration <= 0 || position == null) {
                return@withLock FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
            }
            var window = 500_000L
            while (true) {
                val start = (position - window).coerceAtLeast(0)
                val end = (position + window).coerceAtMost(duration + 1)
                val frames = backend.samples(start, end).distinct().sorted()
                if (frames.isEmpty() && start == 0L && end > duration) {
                    return@withLock FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
                }
                if (frames.isNotEmpty()) {
                    val index =
                        when (direction) {
                            FrameStepDirection.FORWARD -> frames.indexOfFirst { it > position }
                            FrameStepDirection.BACKWARD -> frames.indexOfLast { it < position }
                        }
                    if (index >= 0) {
                        val target = frames[index]
                        if (!backend.render(target, frames.getOrNull(index + 1), false)) {
                            return@withLock FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
                        }
                        presented = target
                        return@withLock FrameStepResult.Success(
                            target,
                            start == 0L && index == 0,
                            end > duration && index == frames.lastIndex,
                        )
                    }
                    if (direction == FrameStepDirection.FORWARD && end > duration) {
                        return@withLock FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.AT_LAST_FRAME)
                    }
                    if (direction == FrameStepDirection.BACKWARD && start == 0L) {
                        return@withLock FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.AT_FIRST_FRAME)
                    }
                }
                window = (window * 2).coerceAtMost(duration + 1)
            }
            @Suppress("UNREACHABLE_CODE")
            error("帧搜索已结束")
        }
}
