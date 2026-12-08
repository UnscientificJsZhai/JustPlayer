package com.unscientificjszhai.justplayer.domain.usecase

import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.SavedPosition
import com.unscientificjszhai.justplayer.domain.model.StoredWatchProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 验证续播策略如何结合已保存的位置、播完标记和文件签名决定起播位置。 */
class ResolveResumeActionUseCaseTest {
    private val signature = ContentSignature(8096, 1234)
    private val saved = SavedPosition(2408, signature, completed = false)

    /** 为同一已保存位置分别选择直接续播、打开时询问和从头开始，检查对应的决定与携带的位置。 */
    @Test
    fun directAskAndStartPolicies_applyToAnExistingPresentedPosition() {
        assertEquals(ResumeDecision.AutoResume(2408), ResolveResumeActionUseCase.decide(saved, signature, ResumePolicy.DIRECT_RESUME))
        assertEquals(ResumeDecision.AskUser(2408), ResolveResumeActionUseCase.decide(saved, signature, ResumePolicy.ASK_ON_OPEN))
        assertEquals(ResumeDecision.StartFromZero, ResolveResumeActionUseCase.decide(saved, signature, ResumePolicy.START_FROM_BEGINNING))
    }

    /** 在秒级 MediaStore 时间和毫秒级 SAF 时间间切换，保留同一秒的进度，并检测跨秒及精确时间变化。 */
    @Test
    fun switchingProviders_comparesSharedTimestampPrecision() {
        val coarse = ContentSignature(8096, 1720000000000)
        val fine = coarse.copy(lastModifiedEpochMs = coarse.lastModifiedEpochMs + 456)
        for ((before, after) in listOf(coarse to fine, fine to coarse)) {
            assertEquals(
                ResumeDecision.AutoResume(2408),
                ResolveResumeActionUseCase.decide(saved.copy(signature = before), after, ResumePolicy.DIRECT_RESUME),
            )
        }
        assertEquals(true, ResolveResumeActionUseCase.replaced(coarse, fine.copy(lastModifiedEpochMs = coarse.lastModifiedEpochMs + 1000)))
        assertEquals(true, ResolveResumeActionUseCase.replaced(fine, fine.copy(lastModifiedEpochMs = fine.lastModifiedEpochMs + 1)))
        assertEquals(true, ResolveResumeActionUseCase.replaced(coarse, fine.copy(sizeBytes = 9000)))
    }

    /** 检查首次播放、已播完、零进度以及文件大小或时间变化时从头开始，并确认未知文件元数据不会抹去已有进度。 */
    @Test
    fun freshCompletedZeroAndReplacedFiles_startOver() {
        for (entry in listOf(null, saved.copy(completed = true), saved.copy(positionMs = 0))) {
            assertEquals(ResumeDecision.StartFromZero, ResolveResumeActionUseCase.decide(entry, signature, ResumePolicy.DIRECT_RESUME))
        }
        for (new in listOf(signature.copy(sizeBytes = 678), signature.copy(lastModifiedEpochMs = 1235))) {
            assertEquals(ResumeDecision.StartFromZero, ResolveResumeActionUseCase.decide(saved, new, ResumePolicy.DIRECT_RESUME))
        }
        assertEquals(
            ResumeDecision.AutoResume(2408),
            ResolveResumeActionUseCase.decide(saved, ContentSignature(-1, 0), ResumePolicy.DIRECT_RESUME),
        )
    }

    /** 验证列表展示进度计算在观看中途返回准确比例、支持回退时长和上限钳制，并在未看、已播完、文件替换或时长未知时返回空。 */
    @Test
    fun displayProgress_handlesMidPlaybackFallbackClampingAndHiddenStates() {
        val midProgress = StoredWatchProgress(positionMs = 30_000L, durationMs = 120_000L, signature = signature)
        assertEquals(0.25f, ResolveResumeActionUseCase.displayProgress(midProgress, signature)!!, 0.0001f)

        val fallbackOnly = StoredWatchProgress(positionMs = 15_000L, durationMs = 0L, signature = signature)
        assertEquals(
            0.5f,
            ResolveResumeActionUseCase.displayProgress(fallbackOnly, signature, fallbackDurationMs = 30_000L)!!,
            0.0001f,
        )

        val beyondDuration = StoredWatchProgress(positionMs = 130_000L, durationMs = 120_000L, signature = signature)
        assertEquals(1f, ResolveResumeActionUseCase.displayProgress(beyondDuration, signature)!!, 0.0001f)

        val coarse = ContentSignature(8096, 1720000000000L)
        val fineSameSecond = coarse.copy(lastModifiedEpochMs = coarse.lastModifiedEpochMs + 456L)
        assertEquals(
            0.25f,
            ResolveResumeActionUseCase.displayProgress(midProgress.copy(signature = coarse), fineSameSecond)!!,
            0.0001f,
        )

        assertNull(ResolveResumeActionUseCase.displayProgress(null, signature))
        assertNull(ResolveResumeActionUseCase.displayProgress(midProgress.copy(positionMs = 0L), signature))
        assertNull(ResolveResumeActionUseCase.displayProgress(midProgress.copy(completed = true), signature))
        assertNull(ResolveResumeActionUseCase.displayProgress(midProgress, signature.copy(sizeBytes = 9999L)))
        assertNull(ResolveResumeActionUseCase.displayProgress(midProgress, signature.copy(lastModifiedEpochMs = 9999L)))
        assertNull(ResolveResumeActionUseCase.displayProgress(fallbackOnly, signature, fallbackDurationMs = null))
        assertNull(ResolveResumeActionUseCase.displayProgress(fallbackOnly, signature, fallbackDurationMs = 0L))
    }
}
