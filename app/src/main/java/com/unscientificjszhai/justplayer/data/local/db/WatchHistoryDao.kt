package com.unscientificjszhai.justplayer.data.local.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.PerMediaMemory
import com.unscientificjszhai.justplayer.domain.model.SavedPosition
import com.unscientificjszhai.justplayer.domain.model.StoredWatchProgress
import kotlinx.coroutines.flow.Flow

/**
 * 记录一项媒体的续播位置、文件签名和完成状态。
 *
 * @property mediaKey 标识该媒体的稳定键，也是记录的主键。
 * @property sourceType 媒体来源类型，区分本地与局域网文件。
 * @property positionMs 保存的播放位置，单位为毫秒。
 * @property durationMs 最近一次有效的媒体时长，单位为毫秒。
 * @property fileSizeBytes 保存进度时已知的文件字节数。
 * @property lastModifiedEpochMs 文件最后修改时间的 Unix 毫秒时间戳。
 * @property isCompleted 是否已播放至结尾。
 * @property updatedAtEpochMs 最近一次写入进度的 Unix 毫秒时间戳。
 */
@Entity(tableName = "watch_progress")
data class WatchProgressEntity(
    @PrimaryKey val mediaKey: String,
    val sourceType: String,
    val positionMs: Long,
    val durationMs: Long,
    val fileSizeBytes: Long,
    val lastModifiedEpochMs: Long,
    val isCompleted: Boolean,
    val updatedAtEpochMs: Long,
) {
    /**
     * 提取续播判定所需的位置、签名和完成状态。
     *
     * @return 供续播规则比较的已保存进度。
     */
    fun saved(): SavedPosition = SavedPosition(positionMs, ContentSignature(fileSizeBytes, lastModifiedEpochMs), isCompleted)

    /**
     * 提取文件列表展示进度条所需的位置、总时长、文件签名和完成状态。
     *
     * @return 供文件列表校验签名并计算观看比例的存储进度快照。
     */
    fun storedProgress(): StoredWatchProgress =
        StoredWatchProgress(
            positionMs = positionMs,
            durationMs = durationMs,
            signature = ContentSignature(fileSizeBytes, lastModifiedEpochMs),
            completed = isCompleted,
        )
}

/**
 * 以媒体键为主键保存该文件的播放设置。
 *
 * @property mediaKey 设置所属媒体的稳定标识。
 * @property audioDelayUs 该媒体保存的音频延迟，单位为微秒，空值表示未设置。
 * @property playbackSpeed 该媒体保存的播放倍率，空值表示未设置。
 * @property explicitSubtitleChoice 用户为该媒体明确选择的字幕标识，空值表示未选择。
 */
@Entity(tableName = "per_media_memories")
data class PerMediaMemoryEntity(
    @PrimaryKey val mediaKey: String,
    val audioDelayUs: Long?,
    val playbackSpeed: Float?,
    val explicitSubtitleChoice: String?,
) {
    /**
     * 从数据库记录中提取该媒体保存的播放设置。
     *
     * @return 含音频延迟、倍速和字幕选择的逐媒体设置。
     */
    fun memory(): PerMediaMemory = PerMediaMemory(audioDelayUs, playbackSpeed, explicitSubtitleChoice)
}

/** 按媒体键读写 Room 中的观看进度和逐媒体设置。 */
@Dao
interface WatchHistoryDao {
    /**
     * 按媒体键查询已保存的观看进度。
     *
     * @param key 目标媒体的稳定键。
     * @return 观看进度行，尚无记录时为 null。
     */
    @Query("SELECT * FROM watch_progress WHERE mediaKey = :key")
    suspend fun progress(key: String): WatchProgressEntity?

    /**
     * 实时观察所有处于观看中途（位置大于零且未播完）的媒体观看进度行。
     *
     * @return 随数据库观看进度表变更自动刷新的未播完进度列表流。
     */
    @Query("SELECT * FROM watch_progress WHERE isCompleted = 0 AND positionMs > 0")
    fun observeActiveProgress(): Flow<List<WatchProgressEntity>>

    /**
     * 按媒体键查询上次保存的播放设置。
     *
     * @param key 目标媒体的稳定键。
     * @return 逐媒体设置行，尚无记录时为 null。
     */
    @Query("SELECT * FROM per_media_memories WHERE mediaKey = :key")
    suspend fun memory(key: String): PerMediaMemoryEntity?

    /**
     * 按主键插入或更新观看进度。
     *
     * @param row 包含位置、文件签名和完成标记的进度记录。
     */
    @Upsert
    suspend fun save(row: WatchProgressEntity)

    /**
     * 按主键插入或更新逐媒体设置。
     *
     * @param row 待保存的音频延迟、倍速和字幕选择记录。
     */
    @Upsert
    suspend fun saveMemory(row: PerMediaMemoryEntity)

    /**
     * 删除指定媒体的音频延迟、倍速和字幕选择记录。
     *
     * @param key 需要清除设置的媒体键。
     */
    @Query("DELETE FROM per_media_memories WHERE mediaKey = :key")
    suspend fun forgetMedia(key: String)

    /** 删除未关联逐媒体设置的观看记录。 */
    @Query("DELETE FROM watch_progress WHERE mediaKey NOT IN (SELECT mediaKey FROM per_media_memories)")
    suspend fun deleteWithoutMemory()

    /** 擦除观看信息，保留判断逐媒体设置是否失效所需的文件签名。 */
    @Query("UPDATE watch_progress SET positionMs = 0, durationMs = 0, isCompleted = 0, updatedAtEpochMs = 0")
    suspend fun resetPositions()
}
