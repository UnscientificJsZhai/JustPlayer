package com.unscientificjszhai.justplayer.ui.player.controls

/** A–B 循环区间中可独立设置或清除的端点。 */
enum class LoopPoint {
    A,
    B,
}

/** 维护一次播放会话的 A–B 循环边界，避免同一次越界重复发起回跳。 */
class AbLoopController {
    var start: Long? = null
        private set
    var end: Long? = null
        private set
    private var seeking = false

    /**
     * 设置指定端点，或清除该位置上已有的标记。
     *
     * @param point 要操作的区间端点。
     * @param position 用户标记时的媒体时间，单位为毫秒。
     * @return 设置或清除成功时为真，两个端点顺序无效时为假。
     */
    fun toggle(point: LoopPoint, position: Long): Boolean {
        when (point) {
            LoopPoint.A -> {
                if (start == null && end?.let { position >= it } == true) return false
                start = if (start == null) position else null
            }

            LoopPoint.B -> {
                if (end == null && start?.let { position <= it } == true) return false
                end = if (end == null) position else null
            }
        }
        seeking = false
        return true
    }

    /** 清除 A、B 标记和等待回跳的状态。 */
    fun clear() {
        start = null
        end = null
        seeking = false
    }

    /**
     * 在播放位置首次达到区间终点时给出回跳目标。
     *
     * @param position 引擎报告的当前媒体时间，单位为毫秒。
     * @return 应跳回的 A 点毫秒位置，区间尚未生效或回跳已发起时为空。
     */
    fun seekTarget(position: Long): Long? {
        val origin = start ?: return null
        val boundary = end ?: return null
        if (position < boundary) seeking = false
        if (seeking || position < boundary) return null
        seeking = true
        return origin
    }
}
