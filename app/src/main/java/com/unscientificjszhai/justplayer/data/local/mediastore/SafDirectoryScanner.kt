package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.ContentResolver
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.isVideoFileName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.FileNotFoundException
import java.util.ArrayDeque

/**
 * 遍历已授权文档树并为可识别的视频构造媒体源。
 *
 * @param resolver 查询文档提供方及其子目录的内容解析器。
 */
internal class SafDirectoryScanner(
    private val resolver: ContentResolver,
) {
    /**
     * 一次 SAF 扫描得到的视频与授权根目录。
     *
     * @property videos 按所在目录记录的文档树视频。
     * @property roots 授权根目录标识及其显示名称。
     */
    data class Result(
        val videos: List<LocatedVideo>,
        val roots: Map<LocalFolderId, String>,
    )

    /**
     * 遍历可读的授权目录，收集视频并保留授权根入口。
     *
     * @param directories 已保存的文档树授权列表。
     * @return 文档树视频及授权根目录映射。
     */
    suspend fun scan(directories: List<AuthorizedDirectory>): Result {
        val grants =
            resolver.persistedUriPermissions
                .filter { it.isReadPermission }
                .map { it.uri.toString() }
                .toSet()
        return scanGranted(directories.filter { it.treeUri in grants })
    }

    /**
     * 枚举当前仍持有读权限的文档树。目录失效时继续访问同一树的兄弟目录。
     *
     * @param directories 已与当前持久权限取交集的目录。
     * @return 仍能访问的根目录和实际读到的视频。
     */
    internal suspend fun scanGranted(directories: List<AuthorizedDirectory>): Result {
        val files = mutableListOf<LocatedVideo>()
        val roots = mutableMapOf<LocalFolderId, String>()
        for ((treeUri, displayName) in directories) {
            val tree = treeUri.toUri()
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val rootFolder =
                MediaDeduplicator.externalFolder(tree.authority, rootId) ?: LocalFolderId(treeUri, "")
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
            val exists =
                readDirectory {
                    resolver.query(root, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() }
                }
            if (exists != true) continue
            val queue = ArrayDeque<Pair<String, LocalFolderId>>()
            val visited = mutableSetOf<String>()
            queue.add(rootId to rootFolder)
            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (parentId, folder) = queue.removeFirst()
                if (!visited.add(parentId)) continue
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
                readDirectory {
                    resolver.query(children, projection, null, null, null)?.use { rows ->
                        if (parentId == rootId) roots[rootFolder] = displayName
                        while (rows.moveToNext()) {
                            currentCoroutineContext().ensureActive()
                            val id = rows.getString(0) ?: continue
                            val name = rows.getString(1) ?: continue
                            val mime = rows.getString(2).orEmpty()
                            if (mime == Document.MIME_TYPE_DIR) {
                                val path = listOf(folder.relativePath, name).filter(String::isNotEmpty).joinToString("/")
                                queue.add(id to folder.copy(relativePath = path))
                            } else if (mime.startsWith("video/") || isVideoFileName(name)) {
                                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()
                                val external = MediaDeduplicator.externalFolder(tree.authority, id)
                                val identity =
                                    external?.let {
                                        CanonicalFileIdentity(it.bucketKey, it.relativePath.substringBeforeLast('/', ""), it.name)
                                    }
                                val video =
                                    MediaSource.LocalVideo(
                                        mediaKey = identity?.key() ?: uri,
                                        displayName = name,
                                        signature = ContentSignature(rows.getLong(3), rows.getLong(4)),
                                        playbackUri = uri,
                                        canonicalIdentity = identity,
                                        safParentTreeUri = treeUri,
                                        durationMs = null,
                                        safParentDocumentId = parentId,
                                    )
                                files += LocatedVideo(video, folder)
                            }
                        }
                    }
                }
            }
        }
        return Result(files, roots)
    }

    private inline fun <T> readDirectory(read: () -> T?): T? =
        try {
            read()
        } catch (_: SecurityException) {
            null
        } catch (_: FileNotFoundException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

    /** 集中声明枚举 SAF 子文档时查询的元数据列。 */
    companion object {
        private val projection =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
            )
    }
}
