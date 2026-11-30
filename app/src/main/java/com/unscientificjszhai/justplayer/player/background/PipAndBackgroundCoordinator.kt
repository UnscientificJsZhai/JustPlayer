package com.unscientificjszhai.justplayer.player.background

import com.unscientificjszhai.justplayer.domain.model.BackgroundPlayAction

/** 表示播放器离开前台或画中画状态变化后应执行的动作。 */
enum class BackgroundDecision { PAUSE, REQUEST_PIP, CONTINUE_AUDIO, KEEP_PLAYING, END_SESSION }

/** 根据应用设置、锁定状态和画中画生命周期选择后台播放策略。 */
object PipAndBackgroundCoordinator {
    /**
     * 在播放页面离开前台时计算下一步动作。
     *
     * @param setting 用户选择的后台播放行为。
     * @param playing 媒体当前是否正在播放。
     * @param locked 系统锁屏是否已启用。
     * @param inPip 窗口当前是否处于画中画。
     * @param canEnterPip 当前设备和窗口能否进入画中画。
     * @return 暂停、继续播放、请求画中画或继续后台音频的决定。
     */
    fun leaving(
        setting: BackgroundPlayAction,
        playing: Boolean,
        locked: Boolean,
        inPip: Boolean,
        canEnterPip: Boolean,
    ): BackgroundDecision =
        when {
            inPip && !locked -> BackgroundDecision.KEEP_PLAYING
            !playing -> BackgroundDecision.PAUSE
            setting == BackgroundPlayAction.BACKGROUND_AUDIO -> BackgroundDecision.CONTINUE_AUDIO
            setting == BackgroundPlayAction.AUTO_PIP && !locked && canEnterPip -> BackgroundDecision.REQUEST_PIP
            else -> BackgroundDecision.PAUSE
        }

    /**
     * 根据画中画变化及宿主可见状态判断是否结束会话。
     *
     * @param inPip 变化后是否处于画中画。
     * @param started 宿主 Activity 是否仍处于已启动状态。
     * @return 离开画中画且宿主已停止时结束会话，其他情况继续播放。
     */
    fun pipChanged(
        inPip: Boolean,
        started: Boolean,
    ): BackgroundDecision = if (!inPip && !started) BackgroundDecision.END_SESSION else BackgroundDecision.KEEP_PLAYING
}
