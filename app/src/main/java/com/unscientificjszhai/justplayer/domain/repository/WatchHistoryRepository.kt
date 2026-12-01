package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PerMediaMemory
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision

/** 关联一次打开媒体取得的续播决定与逐媒体偏好。 */
interface PlaybackSessionRecord {
    val source: MediaSource
    val decision: ResumeDecision
    val memory: PerMediaMemory
}

/** 按媒体管理观看进度和专属设置，并拒绝已被新会话取代的写入。 */
interface WatchHistoryRepository {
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
}
