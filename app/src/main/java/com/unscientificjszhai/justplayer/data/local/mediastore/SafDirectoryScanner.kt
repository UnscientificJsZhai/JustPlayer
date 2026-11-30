package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource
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
        val files = mutableListOf<LocatedVideo>()
        val roots = mutableMapOf<LocalFolderId, String>()
        for (entry in directories.filter { it.treeUri in grants }) {
            val tree = Uri.parse(entry.treeUri)
            val rootId = DocumentsContract.getTreeDocumentId(tree)
            val rootFolder = MediaDeduplicator.externalFolder(tree.authority, rootId) ?: LocalFolderId(entry.treeUri, "")
            val queue = ArrayDeque<Pair<String, LocalFolderId>>()
            val visited = mutableSetOf<String>()
            queue.add(rootId to rootFolder)
            val found = mutableListOf<LocatedVideo>()
            try {
                val root = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
                val exists = resolver.query(root, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { it.moveToFirst() } == true
                if (!exists) continue
                while (queue.isNotEmpty()) {
                    currentCoroutineContext().ensureActive()
                    val (parentId, folder) = queue.removeFirst()
                    if (!visited.add(parentId)) continue
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
                    resolver.query(children, projection, null, null, null)?.use { rows ->
                        if (parentId == rootId) roots[rootFolder] = entry.displayName
                        while (rows.moveToNext()) {
                            currentCoroutineContext().ensureActive()
                            val id = rows.getString(0) ?: continue
                            val name = rows.getString(1) ?: continue
                            val mime = rows.getString(2).orEmpty()
                            if (mime == Document.MIME_TYPE_DIR) {
                                val path = listOf(folder.relativePath, name).filter(String::isNotEmpty).joinToString("/")
                                queue.add(id to folder.copy(relativePath = path))
                            } else if (mime.startsWith("video/") || name.substringAfterLast('.').lowercase() in videoExtensions) {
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
                                        safParentTreeUri = entry.treeUri,
                                        durationMs = null,
                                        safParentDocumentId = parentId,
                                    )
                                found += LocatedVideo(video, folder)
                            }
                        }
                    }
                }
                files.addAll(found)
            } catch (_: SecurityException) {
                roots.remove(rootFolder)
            } catch (_: FileNotFoundException) {
                roots.remove(rootFolder)
            } catch (_: IllegalArgumentException) {
                roots.remove(rootFolder)
            }
        }
        return Result(files, roots)
    }

    /** 集中声明枚举子文档所需的元数据列和用于识别视频的文件扩展名。 */
    companion object {
        private val projection =
            arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE,
                Document.COLUMN_LAST_MODIFIED,
            )
        private val videoExtensions =
            setOf(
                "mp4",
                "m4v",
                "mkv",
                "webm",
                "mov",
                "avi",
                "wmv",
                "flv",
                "mpeg",
                "mpg",
                "ts",
                "m2ts",
                "3gp",
                "ogv",
                "vob",
                "m2v",
                "asf",
                "mxf",
            )
    }
}
