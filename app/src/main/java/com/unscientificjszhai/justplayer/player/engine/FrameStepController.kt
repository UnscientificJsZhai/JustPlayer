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

/**
 * 唯一标识视频呈现序列中的一帧，区分极端重复时间戳媒体中时间戳相同但画面不同的相邻帧。
 *
 * @property ptsUs 帧呈现时间戳，单位为微秒。
 * @property occurrenceIndex 同一 [ptsUs] 按呈现顺序出现的 0 基次序；普通严格单调媒体固定为 `0`。
 */
data class FrameTimestampKey(
    val ptsUs: Long,
    val occurrenceIndex: Int = 0,
) : Comparable<FrameTimestampKey> {
    override fun compareTo(other: FrameTimestampKey): Int {
        val ptsCmp = ptsUs.compareTo(other.ptsUs)
        return if (ptsCmp != 0) ptsCmp else occurrenceIndex.compareTo(other.occurrenceIndex)
    }

    /** 提供将原始微秒时间戳序列构造成去歧义有序 [FrameTimestampKey] 列表的工具方法。 */
    companion object {
        /**
         * 按呈现顺序将原始微秒时间戳列表构造成去歧义的 [FrameTimestampKey] 列表。
         *
         * @param rawTimestampsUs 窗口内采集到的原始微秒时间戳列表（允许包含重复项）。
         * @return 按 `(ptsUs, occurrenceIndex)` 升序排列的稳定帧标识列表。
         */
        fun fromRawTimestamps(rawTimestampsUs: List<Long>): List<FrameTimestampKey> {
            if (rawTimestampsUs.isEmpty()) return emptyList()
            val sorted = rawTimestampsUs.sorted()
            val result = ArrayList<FrameTimestampKey>(sorted.size)
            var lastPts = Long.MIN_VALUE
            var nextOccurrence = 0
            for (pts in sorted) {
                if (pts == lastPts) {
                    nextOccurrence++
                } else {
                    lastPts = pts
                    nextOccurrence = 0
                }
                result.add(FrameTimestampKey(pts, nextOccurrence))
            }
            return result
        }
    }
}

/** 记录一次逐帧操作实际呈现的画面或无法完成的原因。 */
sealed interface FrameStepResult {
    /**
     * 表示目标帧已呈现，并标记已知的时间轴边界。
     *
     * @property presentedPtsUs 已呈现帧的时间戳，单位为微秒。
     * @property atFirstFrame 是否已确认本帧为首帧。
     * @property atLastFrame 是否已确认本帧为尾帧。
     * @property occurrenceIndex 同一 [presentedPtsUs] 按呈现顺序出现的 0 基次序，默认为 `0`。
     */
    data class Success(
        val presentedPtsUs: Long,
        val atFirstFrame: Boolean,
        val atLastFrame: Boolean,
        val occurrenceIndex: Int = 0,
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

    /**
     * 请求后端呈现指定稳定帧标识（含同时间戳次序）对应的画面，默认委托至 [render]。
     *
     * @param target 目标帧的稳定标识。
     * @param next 已知的后一帧稳定标识；未知时为空。
     * @param fast 是否允许后端采用快速定位。
     * @return 后端是否成功呈现了目标帧。
     */
    suspend fun renderFrame(
        target: FrameTimestampKey,
        next: FrameTimestampKey?,
        fast: Boolean,
    ): Boolean = render(target.ptsUs, next?.ptsUs, fast)
}

/**
 * 串行处理逐帧请求，根据样本时间戳与稳定同时间戳次序定位相邻帧，支持可变帧率与极端重复 PTS 视频。
 *
 * @param backend 用于查询样本时间戳和呈现目标帧的后端。
 */
internal class FrameStepController(
    private val backend: FrameStepBackend,
) {
    private val mutex = Mutex()

    /** 当前已呈现帧的稳定标识（含同时间戳次序），尚未绑定锚点时为空。 */
    var presentedFrame: FrameTimestampKey? = null
        private set

    /** 当前已呈现帧的微秒呈现时间戳，尚未绑定锚点时为空。 */
    val presented: Long?
        get() = presentedFrame?.ptsUs

    /** 清除已呈现帧的锚点，等待下次暂停或定位重新确认画面。 */
    fun reset() {
        presentedFrame = null
    }

    /**
     * 显示覆盖指定时刻的画面；可变帧率视频中的长静帧可能早于目标时刻开始。
     *
     * @param positionUs 需要显示的媒体时刻，单位为微秒。
     * @param present 提交目标帧的操作，默认使用后端的标准逐帧输出。
     * @return 是否找到并成功呈现覆盖该时刻的画面。
     */
    suspend fun showAt(
        positionUs: Long,
        present: suspend (Long) -> Boolean = { backend.render(it, null, false) },
    ): Boolean =
        mutex.withLock {
            val duration = backend.durationUs
            if (!backend.canStep || duration <= 0) return@withLock false
            val position = positionUs.coerceIn(0, duration)
            var window = 500_000L
            while (true) {
                val start = (position - window).coerceAtLeast(0)
                val end = (position + window).coerceAtMost(duration + 1)
                val frames = FrameTimestampKey.fromRawTimestamps(backend.samples(start, end))
                val target =
                    frames.lastOrNull { it.ptsUs <= position }
                        ?: frames.firstOrNull()?.takeIf { start == 0L }
                if (target != null) {
                    val rendered = present(target.ptsUs)
                    if (rendered) presentedFrame = target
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
     * @param occurrenceIndex 同一 [targetUs] 的 0 基出现次序，默认为 `0`。
     * @return 带首尾帧标记的锚点结果，不支持逐帧时返回不可用原因。
     */
    suspend fun bindInitialAnchor(
        targetUs: Long,
        occurrenceIndex: Int = 0,
    ): FrameStepResult =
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
            val frames = FrameTimestampKey.fromRawTimestamps(backend.samples(start, end))
            val anchorKey = FrameTimestampKey(targetUs, occurrenceIndex.coerceAtLeast(0))
            presentedFrame = anchorKey
            val hasBefore = frames.any { it < anchorKey }
            val hasAfter = frames.any { it > anchorKey }
            val atFirst =
                !hasBefore && (start == 0L || !hasSampleInRange(0L, targetUs))
            val atLast =
                !hasAfter && (end > duration || !hasSampleInRange(targetUs + 1L, duration + 1L))
            FrameStepResult.Success(
                presentedPtsUs = targetUs,
                atFirstFrame = atFirst,
                atLastFrame = atLast,
                occurrenceIndex = anchorKey.occurrenceIndex,
            )
        }

    private suspend fun hasSampleInRange(
        start: Long,
        end: Long,
    ): Boolean = start < end && backend.samples(start, end).any { it in start until end }

    /**
     * 从已确认呈现的暂停帧出发，扩展搜索窗口并显示指定方向的相邻帧（支持同时间戳多帧按次序步进）。
     *
     * @param direction 相对于当前帧的移动方向。
     * @return 已显示帧的时间戳、同时间戳次序及边界信息，或无法移动的原因。
     */
    suspend fun step(direction: FrameStepDirection): FrameStepResult =
        mutex.withLock {
            if (!backend.canStep) return@withLock FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.STREAM_NOT_SEEKABLE)
            val duration = backend.durationUs
            val currentFrame = presentedFrame
            if (duration <= 0 || currentFrame == null) {
                return@withLock FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
            }
            val position = currentFrame.ptsUs
            var window = 500_000L
            while (true) {
                val start = (position - window).coerceAtLeast(0)
                val end = (position + window).coerceAtMost(duration + 1)
                val frames = FrameTimestampKey.fromRawTimestamps(backend.samples(start, end))
                if (frames.isEmpty() && start == 0L && end > duration) {
                    return@withLock FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
                }
                if (frames.isNotEmpty()) {
                    val index =
                        when (direction) {
                            FrameStepDirection.FORWARD -> frames.indexOfFirst { it > currentFrame }
                            FrameStepDirection.BACKWARD -> frames.indexOfLast { it < currentFrame }
                        }
                    if (index >= 0) {
                        val target = frames[index]
                        if (!backend.renderFrame(target, frames.getOrNull(index + 1), false)) {
                            return@withLock FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
                        }
                        presentedFrame = target
                        return@withLock FrameStepResult.Success(
                            presentedPtsUs = target.ptsUs,
                            atFirstFrame = start == 0L && index == 0,
                            atLastFrame = end > duration && index == frames.lastIndex,
                            occurrenceIndex = target.occurrenceIndex,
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
