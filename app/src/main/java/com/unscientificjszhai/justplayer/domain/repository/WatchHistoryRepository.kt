package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PerMediaMemory
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.SavedPosition
import com.unscientificjszhai.justplayer.domain.model.StoredWatchProgress
import com.unscientificjszhai.justplayer.domain.usecase.ResolveResumeActionUseCase
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update

/** 关联一次打开媒体取得的续播决定与逐媒体偏好。 */
interface PlaybackSessionRecord {
    val source: MediaSource
    val decision: ResumeDecision
    val memory: PerMediaMemory
}

/** 按媒体管理观看进度和专属设置，并拒绝已被新会话取代的写入。 */
interface WatchHistoryRepository {
    /** 实时发布所有处于观看中途媒体的存储进度，按 `mediaKey` 索引。 */
    val activeProgress: Flow<Map<String, StoredWatchProgress>>
        get() = flowOf(emptyMap())

    /**
     * 比较文件签名并读取续播决定和逐媒体设置，文件已替换时重置旧记录。
     *
     * @param source 本次打开的媒体及其当前签名。
     * @param policy 用户设置的续播策略。
     * @return 供本次会话读取和写入历史的播放记录。
     */
    suspend fun open(
        source: MediaSource,
        policy: ResumePolicy,
    ): PlaybackSessionRecord

    /**
     * 保存当前会话的播放进度，播放完成时将续播位置清零并结束该记录。
     *
     * @param record 打开该媒体时返回的会话记录。
     * @param positionMs 已确认的非负播放位置，单位为毫秒。
     * @param durationMs 已知的总时长，非正数沿用原时长，单位为毫秒。
     * @param completed 是否已正常播放至结尾。
     */
    suspend fun save(
        record: PlaybackSessionRecord,
        positionMs: Long,
        durationMs: Long,
        completed: Boolean = false,
    )

    /**
     * 在事务中读取并更新当前会话对应的逐媒体设置。
     *
     * @param record 设置所属媒体的当前会话。
     * @param transform 接收已有设置并返回要保存的新设置。
     */
    suspend fun remember(
        record: PlaybackSessionRecord,
        transform: (PerMediaMemory) -> PerMediaMemory,
    )

    /** 清空所有媒体的观看进度，保留各媒体的播放设置。 */
    suspend fun clearProgress()

    /** 提供便于测试或默认构造使用的内存观看历史仓库工厂。 */
    companion object {
        /**
         * 创建仅驻留在内存中的观看历史仓库，便于视图模型默认参数与单元测试注入初始观看进度。
         *
         * @param initialProgress 初始的按 `mediaKey` 索引的观看进度快照。
         * @return 支持实时读取观看进度流的内存仓库实现。
         */
        fun inMemory(initialProgress: Map<String, StoredWatchProgress> = emptyMap()): WatchHistoryRepository =
            InMemoryWatchHistoryRepository(initialProgress)
    }
}

/**
 * 驻留内存的观看历史仓库实现，供视图模型默认参数与测试夹具模拟进度读写及实时订阅。
 *
 * @param initialProgress 初始的观看进度快照映射。
 */
private class InMemoryWatchHistoryRepository(
    initialProgress: Map<String, StoredWatchProgress>,
) : WatchHistoryRepository {
    private val entries = MutableStateFlow(initialProgress)
    private val memories = mutableMapOf<String, PerMediaMemory>()
    private val active =
        MutableStateFlow(
            initialProgress.filterValues { !it.completed && it.positionMs > 0L },
        )

    override val activeProgress: Flow<Map<String, StoredWatchProgress>> = active.asStateFlow()

    override suspend fun open(
        source: MediaSource,
        policy: ResumePolicy,
    ): PlaybackSessionRecord {
        val key = source.mediaKey
        val previous = entries.value[key]
        val saved = previous?.let { SavedPosition(it.positionMs, it.signature, it.completed) }
        if (saved != null && ResolveResumeActionUseCase.replaced(saved.signature, source.signature)) {
            memories.remove(key)
            updateEntry(key, StoredWatchProgress(0L, 0L, source.signature, completed = false))
        }
        val decision = ResolveResumeActionUseCase.decide(saved, source.signature, policy)
        val memory = memories[key] ?: PerMediaMemory()
        return InMemoryPlaybackSessionRecord(source, decision, memory)
    }

    override suspend fun save(
        record: PlaybackSessionRecord,
        positionMs: Long,
        durationMs: Long,
        completed: Boolean,
    ) {
        if (positionMs < 0L) return
        val key = record.source.mediaKey
        val previousDuration = entries.value[key]?.durationMs ?: 0L
        val effectiveDuration = durationMs.takeIf { it > 0L } ?: previousDuration
        val next =
            StoredWatchProgress(
                positionMs = if (completed) 0L else positionMs,
                durationMs = effectiveDuration,
                signature = record.source.signature,
                completed = completed,
            )
        updateEntry(key, next)
    }

    override suspend fun remember(
        record: PlaybackSessionRecord,
        transform: (PerMediaMemory) -> PerMediaMemory,
    ) {
        val key = record.source.mediaKey
        memories[key] = transform(memories[key] ?: PerMediaMemory())
    }

    override suspend fun clearProgress() {
        entries.value = emptyMap()
        active.value = emptyMap()
    }

    private fun updateEntry(
        key: String,
        value: StoredWatchProgress,
    ) {
        entries.update { it + (key to value) }
        active.update { current ->
            if (!value.completed && value.positionMs > 0L) {
                current + (key to value)
            } else {
                current - key
            }
        }
    }
}

/**
 * 内存观看历史仓库打开媒体时返回的轻量会话记录。
 *
 * @property source 本次打开的媒体来源。
 * @property decision 本次会话计算出的起播决定。
 * @property memory 打开时读取到的逐媒体播放偏好。
 */
private data class InMemoryPlaybackSessionRecord(
    override val source: MediaSource,
    override val decision: ResumeDecision,
    override val memory: PerMediaMemory,
) : PlaybackSessionRecord
