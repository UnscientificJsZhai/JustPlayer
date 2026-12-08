package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.ContentResolver
import android.net.Uri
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
     * 一次 SAF 扫描得到的视频、授权根目录、已发现目录、`.nomedia` 目录及目录时间戳。
     *
     * @property videos 按所在目录记录的文档树视频。
     * @property roots 授权根目录标识及其显示名称。
     * @property discoveredFolders 扫描到的未包含 `.nomedia` 的目录。
     * @property nomediaFolders 因包含 `.nomedia` 而跳过内部扫描的目录。
     * @property folderCreatedAt 扫描到的授权目录与子目录时间戳映射，单位为毫秒。
     */
    data class Result(
        val videos: List<LocatedVideo>,
        val roots: Map<LocalFolderId, String>,
        val discoveredFolders: Set<LocalFolderId> = emptySet(),
        val nomediaFolders: Set<LocalFolderId> = emptySet(),
        val folderCreatedAt: Map<LocalFolderId, Long> = emptyMap(),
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
     * 枚举当前仍持有读权限的文档树。目录失效时继续访问同一树的兄弟目录，并在遇到 `.nomedia` 时停止扫描该目录内部。
     *
     * @param directories 已与当前持久权限取交集的目录。
     * @return 仍能访问的根目录、目录集合、`.nomedia` 目录和实际读到的视频。
     */
    internal suspend fun scanGranted(directories: List<AuthorizedDirectory>): Result {
        val files = mutableListOf<LocatedVideo>()
        val roots = mutableMapOf<LocalFolderId, String>()
        val discovered = linkedSetOf<LocalFolderId>()
        val nomedia = linkedSetOf<LocalFolderId>()
        val folderCreatedAt = linkedMapOf<LocalFolderId, Long>()
        for (directory in directories) {
            val treeUri = directory.treeUri
            val displayName = directory.displayName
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
            if (directory.addedAtEpochMs > 0L) {
                folderCreatedAt[rootFolder] = directory.addedAtEpochMs
            }
            val queue = ArrayDeque<Pair<String, LocalFolderId>>()
            val visited = mutableSetOf<String>()
            queue.add(rootId to rootFolder)
            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (parentId, folder) = queue.removeFirst()
                val entries =
                    if (visited.add(parentId)) {
                        readChildren(tree, parentId) {
                            if (parentId == rootId) roots[rootFolder] = displayName
                        }
                    } else {
                        null
                    } ?: continue
                if (entries.any { it.mime != Document.MIME_TYPE_DIR && it.name.equals(NOMEDIA_FILE_NAME, ignoreCase = true) }) {
                    nomedia += folder
                    continue
                }
                discovered += folder
                collectChildEntries(entries, folder, queue, folderCreatedAt) { entry ->
                    files += LocatedVideo(entry.toVideo(tree, treeUri, parentId), folder)
                }
            }
        }
        return Result(files, roots, discovered, nomedia, folderCreatedAt)
    }

    private fun collectChildEntries(
        entries: List<ChildEntry>,
        folder: LocalFolderId,
        queue: ArrayDeque<Pair<String, LocalFolderId>>,
        folderCreatedAt: MutableMap<LocalFolderId, Long>,
        onVideo: (ChildEntry) -> Unit,
    ) {
        for (entry in entries) {
            if (entry.mime == Document.MIME_TYPE_DIR) {
                val path = listOf(folder.relativePath, entry.name).filter(String::isNotEmpty).joinToString("/")
                val childFolder = folder.copy(relativePath = path)
                if (entry.modified > 0L) {
                    folderCreatedAt[childFolder] = entry.modified
                }
                queue.add(entry.id to childFolder)
            } else if (entry.mime.startsWith("video/") || isVideoFileName(entry.name)) {
                onVideo(entry)
            }
        }
    }

    private suspend fun readChildren(
        tree: Uri,
        parentId: String,
        onOpen: () -> Unit,
    ): List<ChildEntry>? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        return readDirectory {
            resolver.query(children, projection, null, null, null)?.use { rows ->
                onOpen()
                buildList {
                    while (rows.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        val id = rows.getString(0) ?: continue
                        val name = rows.getString(1) ?: continue
                        val mime = rows.getString(2).orEmpty()
                        val size = rows.getLong(3)
                        val modified = rows.getLong(4)
                        add(ChildEntry(id, name, mime, size, modified))
                    }
                }
            }
        }
    }

    private fun ChildEntry.toVideo(
        tree: Uri,
        treeUri: String,
        parentId: String,
    ): MediaSource.LocalVideo {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id).toString()
        val identity =
            MediaDeduplicator.externalFolder(tree.authority, id)?.let {
                CanonicalFileIdentity(it.bucketKey, it.relativePath.substringBeforeLast('/', ""), it.name)
            }
        return MediaSource.LocalVideo(
            mediaKey = identity?.key() ?: uri,
            displayName = name,
            signature = ContentSignature(size, modified),
            playbackUri = uri,
            canonicalIdentity = identity,
            safParentTreeUri = treeUri,
            durationMs = null,
            safParentDocumentId = parentId,
        )
    }

    /**
     * 暂存单条 SAF 子文档查询记录，便于先判定 `.nomedia` 再收集内部条目。
     *
     * @property id 文档在提供方中的唯一标识。
     * @property name 文档显示名称。
     * @property mime 文档的 MIME 类型。
     * @property size 文件大小，单位为字节。
     * @property modified 最后修改时间，单位为毫秒时间戳。
     */
    private data class ChildEntry(
        val id: String,
        val name: String,
        val mime: String,
        val size: Long,
        val modified: Long,
    )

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

    /** 集中声明枚举 SAF 子文档时查询的元数据列及 `.nomedia` 文件名。 */
    companion object {
        private const val NOMEDIA_FILE_NAME = ".nomedia"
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
