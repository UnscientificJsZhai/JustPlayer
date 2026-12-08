package com.unscientificjszhai.justplayer.domain.usecase

import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.SavedPosition
import com.unscientificjszhai.justplayer.domain.model.StoredWatchProgress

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

    /**
     * 根据已存储的观看记录、当前文件签名与可选回退时长计算列表缩略图应展示的观看进度比例。
     * 仅当存在记录、尚未播完、播放位置大于零、文件签名未被替换且能确定有效总时长时返回进度比例；
     * 未观看、已播完、文件已替换或总时长未知时均返回 null。
     *
     * @param saved 数据库中记录的观看进度快照，从未保存过时为 null。
     * @param current 当前文件列表中读取到的文件大小与修改时间签名。
     * @param fallbackDurationMs 记录中时长非正数时采用的媒体已知总时长，单位为毫秒，未知时为 null。
     * @return 归一化到 `(0f, 1f]` 区间的观看比例，不应显示进度条时返回 null。
     */
    fun displayProgress(
        saved: StoredWatchProgress?,
        current: ContentSignature,
        fallbackDurationMs: Long? = null,
    ): Float? {
        if (saved == null || saved.completed || saved.positionMs <= 0L || replaced(saved.signature, current)) {
            return null
        }
        val effectiveDuration =
            saved.durationMs.takeIf { it > 0L }
                ?: fallbackDurationMs?.takeIf { it > 0L }
                ?: return null
        return (saved.positionMs.toDouble() / effectiveDuration.toDouble())
            .toFloat()
            .coerceIn(0f, 1f)
            .takeIf { it > 0f }
    }

    private fun changed(
        old: Long,
        new: Long,
    ): Boolean = old > 0 && new > 0 && old != new
}
