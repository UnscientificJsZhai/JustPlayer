package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.MediaStore
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 查询系统视频集合并构造包含卷和目录信息的媒体源。
 *
 * @param context 用于查询 MediaStore 的应用上下文。
 */
internal class MediaStoreScanner(
    private val context: Context,
) {
    /**
     * 扫描应用有权读取的系统视频条目。
     *
     * @return 视频及其所在目录的列表。
     */
    suspend fun scan(): List<LocatedVideo> {
        val result = mutableListOf<LocatedVideo>()
        for (volume in MediaStore.getExternalVolumeNames(context)) {
            currentCoroutineContext().ensureActive()
            val collection = MediaStore.Video.Media.getContentUri(volume)
            val projection =
                arrayOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.RELATIVE_PATH,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DATE_MODIFIED,
                    MediaStore.Video.Media.DURATION,
                    MediaStore.Video.Media.DATE_ADDED,
                )
            try {
                context.contentResolver.query(collection, projection, null, null, null)?.use { rows ->
                    while (rows.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        readRow(collection, volume, rows)?.let(result::add)
                    }
                }
            } catch (_: SecurityException) {
                // 查询期间权限可被收回。丢弃此前读取的系统媒体记录，SAF 仍可独立工作。
                return emptyList()
            } catch (_: IllegalArgumentException) {
                // 查询期间存储卷可能被拔出。
            }
        }
        return result
    }

    private fun readRow(
        collection: Uri,
        volume: String,
        rows: Cursor,
    ): LocatedVideo? {
        val name = rows.getString(COL_DISPLAY_NAME) ?: return null
        val uri = ContentUris.withAppendedId(collection, rows.getLong(COL_ID)).toString()
        val folderPath = rows.getString(COL_RELATIVE_PATH)?.trim('/') ?: ""
        val identity = MediaDeduplicator.identity(volume, folderPath, name)
        val modifiedMs = rows.getLong(COL_DATE_MODIFIED) * MILLIS_PER_SECOND
        val addedSeconds = if (rows.isNull(COL_DATE_ADDED)) 0L else rows.getLong(COL_DATE_ADDED)
        val createdMs = if (addedSeconds > 0L) addedSeconds * MILLIS_PER_SECOND else modifiedMs
        val video =
            MediaSource.LocalVideo(
                mediaKey = identity.key(),
                displayName = name,
                signature = ContentSignature(rows.getLong(COL_SIZE), modifiedMs),
                playbackUri = uri,
                canonicalIdentity = identity,
                safParentTreeUri = null,
                durationMs = if (rows.isNull(COL_DURATION)) null else rows.getLong(COL_DURATION),
                createdAtEpochMs = createdMs,
            )
        return LocatedVideo(video, LocalFolderId(identity.normalizedVolumeId, folderPath))
    }

    /** 声明 MediaStore 查询列索引与秒转毫秒系数。 */
    private companion object {
        const val COL_ID = 0
        const val COL_DISPLAY_NAME = 1
        const val COL_RELATIVE_PATH = 2
        const val COL_SIZE = 3
        const val COL_DATE_MODIFIED = 4
        const val COL_DURATION = 5
        const val COL_DATE_ADDED = 6
        const val MILLIS_PER_SECOND = 1_000L
    }
}
