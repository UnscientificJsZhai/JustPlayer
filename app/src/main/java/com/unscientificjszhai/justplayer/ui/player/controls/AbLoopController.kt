package com.unscientificjszhai.justplayer.ui.player.controls

/** 维护一次播放会话的 A–B 循环边界，避免同一次越界重复发起回跳。 */
class AbLoopController {
    var start: Long? = null
        private set
    var end: Long? = null
        private set
    private var seeking = false

    /**
     * 依次记录起点 A 和晚于 A 的终点 B。
     *
     * @param position 用户标记时的媒体时间，单位为毫秒。
     * @return 本次标记成功时为真，已有完整区间或终点无效时为假。
     */
    fun mark(position: Long): Boolean {
        val first = start
        if (first == null) {
            start = position
        } else if (end == null && position > first) {
            end = position
        } else {
            return false
        }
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
        val boundary = end ?: return null
        if (position < boundary) seeking = false
        if (seeking || position < boundary) return null
        seeking = true
        return start
    }
}
