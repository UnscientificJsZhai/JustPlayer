package com.unscientificjszhai.justplayer.domain.usecase

import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.SavedPosition

private const val MILLIS_PER_SECOND = 1_000L

/** 表示打开媒体后应从头播放、直接续播或先询问用户。 */
sealed interface ResumeDecision {
    /** 指示从媒体开头播放。 */
    data object StartFromZero : ResumeDecision

    /**
     * 指示直接从历史位置开始播放。
     *
     * @property positionMs 自动续播的起点，单位为毫秒。
     */
    data class AutoResume(
        val positionMs: Long,
    ) : ResumeDecision

    /**
     * 指示先询问用户是否从历史位置续播。
     *
     * @property savedPositionMs 待用户确认的历史位置，单位为毫秒。
     */
    data class AskUser(
        val savedPositionMs: Long,
    ) : ResumeDecision
}

/** 结合文件签名、完成状态和用户策略决定起播位置。 */
object ResolveResumeActionUseCase {
    /**
     * 比较两次均已知的文件大小和修改时间，判断原路径上的内容是否已替换。
     *
     * @param saved 记录进度时的文件签名。
     * @param current 本次打开时的文件签名。
     * @return 任一双方已知的签名字段发生变化时为 true。
     */
    fun replaced(
        saved: ContentSignature,
        current: ContentSignature,
    ): Boolean {
        if (changed(saved.sizeBytes, current.sizeBytes)) return true
        val old = saved.lastModifiedEpochMs
        val new = current.lastModifiedEpochMs
        // MediaStore 只记录整秒。旧版记录未标注来源，按双方都有的精度比较。
        val differByWholeSeconds = old / MILLIS_PER_SECOND != new / MILLIS_PER_SECOND
        val bothHaveMilliseconds = old % MILLIS_PER_SECOND != 0L && new % MILLIS_PER_SECOND != 0L
        return changed(old, new) && (differByWholeSeconds || bothHaveMilliseconds)
    }

    /**
     * 根据可用历史、内容签名和续播策略给出打开媒体时的动作。
     *
     * @param saved 先前保存的播放位置及签名，首次打开时为 null。
     * @param current 本次打开时读取的文件签名。
     * @param policy 用户选择的续播方式。
     * @return 从头播放、自动续播或询问用户的决定。
     */
    fun decide(
        saved: SavedPosition?,
        current: ContentSignature,
        policy: ResumePolicy,
    ): ResumeDecision {
        if (saved == null || saved.completed || saved.positionMs <= 0 ||
            replaced(saved.signature, current)
        ) {
            return ResumeDecision.StartFromZero
        }
        return when (policy) {
            ResumePolicy.DIRECT_RESUME -> ResumeDecision.AutoResume(saved.positionMs)
            ResumePolicy.ASK_ON_OPEN -> ResumeDecision.AskUser(saved.positionMs)
            ResumePolicy.START_FROM_BEGINNING -> ResumeDecision.StartFromZero
        }
    }

    private fun changed(
        old: Long,
        new: Long,
    ): Boolean = old > 0 && new > 0 && old != new
}
