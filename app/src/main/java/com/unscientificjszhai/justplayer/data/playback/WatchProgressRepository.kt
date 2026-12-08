package com.unscientificjszhai.justplayer.data.playback

import androidx.room.withTransaction
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.data.local.db.PerMediaMemoryEntity
import com.unscientificjszhai.justplayer.data.local.db.WatchProgressEntity
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PerMediaMemory
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.StoredWatchProgress
import com.unscientificjszhai.justplayer.domain.repository.PlaybackSessionRecord
import com.unscientificjszhai.justplayer.domain.repository.WatchHistoryRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResolveResumeActionUseCase
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 关联一次打开媒体取得的续播决定、播放设置和进度写入记录。
 *
 * @param source 本次打开的媒体来源。
 * @param decision 根据已保存进度和续播策略得到的起播决定。
 * @param memory 打开时读取的该媒体专属设置。
 * @param row 本次会话最近使用的数据库进度行。
 */
class PlaybackRecord internal constructor(
    override val source: MediaSource,
    override val decision: ResumeDecision,
    override val memory: PerMediaMemory,
    internal var row: WatchProgressEntity,
) : PlaybackSessionRecord {
    internal var ended = false
}

/**
 * 按媒体管理观看进度和专属设置，并拒绝已被新会话取代的写入。
 *
 * @param db 存储观看进度和逐媒体设置的 Room 数据库。
 */
@Singleton
class WatchProgressRepository
    @Inject
    constructor(
        private val db: JustPlayerDatabase,
    ) : WatchHistoryRepository {
        private val dao = db.watchHistory()
        private val mutex = Mutex()
        private val current = mutableMapOf<String, WeakReference<PlaybackRecord>>()

        override val activeProgress: Flow<Map<String, StoredWatchProgress>> =
            dao
                .observeActiveProgress()
                .map { rows -> rows.associate { row -> row.mediaKey to row.storedProgress() } }
                .distinctUntilChanged()

        /**
         * 比较文件签名并读取续播决定和逐媒体设置，文件已替换时重置旧记录。
         *
         * @param source 本次打开的媒体及其当前签名。
         * @param policy 用户设置的续播策略。
         * @return 供本次会话读取和写入历史的播放记录。
         */
        override suspend fun open(
            source: MediaSource,
            policy: ResumePolicy,
        ): PlaybackRecord =
            mutex.withLock {
                db
                    .withTransaction {
                        val key = source.mediaKey
                        val previous = dao.progress(key)
                        val saved = previous?.saved()
                        val changed = saved != null && ResolveResumeActionUseCase.replaced(saved.signature, source.signature)
                        if (changed) dao.forgetMedia(key)
                        val row =
                            if (previous == null || changed) {
                                WatchProgressEntity(
                                    key,
                                    if (source is MediaSource.LanVideo) "LAN" else "LOCAL",
                                    0,
                                    0,
                                    source.signature.sizeBytes,
                                    source.signature.lastModifiedEpochMs,
                                    false,
                                    System.currentTimeMillis(),
                                ).also { dao.save(it) }
                            } else {
                                // 两个已知时间不兼容时已走替换分支；同一秒保留更精细的时间戳。
                                previous
                                    .copy(
                                        fileSizeBytes = source.signature.sizeBytes.takeIf { it > 0 } ?: previous.fileSizeBytes,
                                        lastModifiedEpochMs = maxOf(previous.lastModifiedEpochMs, source.signature.lastModifiedEpochMs),
                                    ).also { if (it != previous) dao.save(it) }
                            }
                        val decision = ResolveResumeActionUseCase.decide(saved, source.signature, policy)
                        val signature = row.saved().signature
                        val currentSource =
                            when (source) {
                                is MediaSource.LocalVideo -> source.copy(signature = signature)
                                is MediaSource.LanVideo -> source.copy(signature = signature)
                            }
                        PlaybackRecord(currentSource, decision, dao.memory(key)?.memory() ?: PerMediaMemory(), row)
                    }.also { record ->
                        current.entries.removeAll { it.value.get() == null }
                        current[source.mediaKey] = WeakReference(record)
                    }
            }

        /**
         * 保存当前会话的播放进度，播放完成时将续播位置清零并结束该记录。
         *
         * @param record 打开该媒体时返回的会话记录。
         * @param positionMs 已确认的非负播放位置，单位为毫秒。
         * @param durationMs 已知的总时长，非正数沿用原时长，单位为毫秒。
         * @param completed 是否已正常播放至结尾。
         */
        override suspend fun save(
            record: PlaybackSessionRecord,
            positionMs: Long,
            durationMs: Long,
            completed: Boolean,
        ) {
            val session = record as? PlaybackRecord ?: return
            mutex.withLock {
                if (current[session.source.mediaKey]?.get() !== session || session.ended || positionMs < 0) return
                val row =
                    session.row.copy(
                        positionMs = if (completed) 0 else positionMs,
                        durationMs = durationMs.takeIf { it > 0 } ?: session.row.durationMs,
                        isCompleted = completed,
                        updatedAtEpochMs = System.currentTimeMillis(),
                    )
                dao.save(row)
                session.row = row
                session.ended = completed
            }
        }

        /**
         * 在事务中读取并更新当前会话对应的逐媒体设置。
         *
         * @param record 设置所属媒体的当前会话。
         * @param transform 接收已有设置并返回要保存的新设置。
         */
        override suspend fun remember(
            record: PlaybackSessionRecord,
            transform: (PerMediaMemory) -> PerMediaMemory,
        ) {
            val session = record as? PlaybackRecord ?: return
            mutex.withLock {
                val key = session.source.mediaKey
                if (current[key]?.get() !== session) return
                db.withTransaction {
                    val memory = transform(dao.memory(key)?.memory() ?: PerMediaMemory())
                    dao.saveMemory(PerMediaMemoryEntity(key, memory.audioDelayUs, memory.playbackSpeed, memory.explicitSubtitleChoice))
                }
            }
        }

        /** 清空所有媒体的观看进度，保留各媒体的播放设置。 */
        override suspend fun clearProgress() {
            mutex.withLock {
                db.withTransaction {
                    dao.deleteWithoutMemory()
                    dao.resetPositions()
                }
            }
        }
    }
