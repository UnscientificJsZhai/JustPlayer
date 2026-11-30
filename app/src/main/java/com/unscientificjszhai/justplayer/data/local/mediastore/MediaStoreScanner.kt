package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.ContentUris
import android.content.Context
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
                )
            try {
                context.contentResolver.query(collection, projection, null, null, null)?.use { rows ->
                    while (rows.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        val uri = ContentUris.withAppendedId(collection, rows.getLong(0)).toString()
                        val name = rows.getString(1) ?: continue
                        val folderPath = rows.getString(2)?.trim('/') ?: ""
                        val identity = MediaDeduplicator.identity(volume, folderPath, name)
                        val video =
                            MediaSource.LocalVideo(
                                mediaKey = identity.key(),
                                displayName = name,
                                signature = ContentSignature(rows.getLong(3), rows.getLong(4) * 1000),
                                playbackUri = uri,
                                canonicalIdentity = identity,
                                safParentTreeUri = null,
                                durationMs = if (rows.isNull(5)) null else rows.getLong(5),
                            )
                        result += LocatedVideo(video, LocalFolderId(identity.normalizedVolumeId, folderPath))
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
}
