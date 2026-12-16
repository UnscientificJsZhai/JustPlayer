package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.model.FileOperationError
import com.unscientificjszhai.justplayer.domain.model.FileOperationResult
import com.unscientificjszhai.justplayer.domain.model.LocalDirectoryNode
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import java.io.IOException
import java.io.InputStream
import java.net.URLConnection

private const val COPY_BUFFER_BYTES = 64 * 1024

/**
 * 描述一个已持久获得读写授权的 SAF 文档树根位置。
 *
 * @property treeUri 授权文档树的 URI 字符串。
 * @property rootFolder 该文档树映射后的逻辑目录标识。
 * @property displayName 显示给用户的授权目录名称。
 * @property pathHint 供区分同名目录的路径提示。
 */
internal data class WritableSafTree(
    val treeUri: String,
    val rootFolder: LocalFolderId,
    val displayName: String,
    val pathHint: String,
)

/**
 * 定位到 SAF 文档树中的单个文档或目录节点。
 *
 * @property treeUri 所属授权文档树的解析后 URI。
 * @property documentId 该节点在文档提供方中的唯一标识。
 * @property documentUri 可直接传给 `DocumentsContract` 或 `ContentResolver` 的树内文档 URI。
 */
internal data class SafDocumentRef(
    val treeUri: Uri,
    val documentId: String,
    val documentUri: Uri,
)

/**
 * 封装针对可写 SAF 文档树的目录枚举、定位、重命名、删除、建目录及流式读写操作。
 *
 * @param resolver 用于查询和修改文档提供方的内容解析器。
 */
internal class SafDocumentOperations(
    private val resolver: ContentResolver,
) {
    /**
     * 过滤出当前仍同时持有持久读与写权限的授权目录树。
     *
     * @param directories 数据库记录的已授权目录列表。
     * @return 当前可执行写操作的文档树集合。
     */
    fun writableTrees(directories: List<AuthorizedDirectory>): List<WritableSafTree> {
        val writableUris =
            resolver.persistedUriPermissions
                .filter { it.isReadPermission && it.isWritePermission }
                .map { it.uri.toString() }
                .toSet()
        return directories.mapNotNull { dir ->
            if (dir.treeUri !in writableUris) return@mapNotNull null
            val tree = dir.treeUri.toUri()
            val rootId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return@mapNotNull null
            val rootFolder = MediaDeduplicator.externalFolder(tree.authority, rootId) ?: LocalFolderId(dir.treeUri, "")
            WritableSafTree(dir.treeUri, rootFolder, dir.displayName, dir.displayPathHint)
        }
    }

    /**
     * 根据逻辑目录标识定位其在指定 SAF 文档树中的文档引用。
     *
     * @param tree 覆盖该目录的文档树。
     * @param folder 目标目录标识。
     * @return 对应的文档引用，路径段不存在时为空。
     */
    fun resolveDirectory(
        tree: WritableSafTree,
        folder: LocalFolderId,
    ): SafDocumentRef? {
        val uri = tree.treeUri.toUri()
        val rootId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val subPath = relativeSubPath(tree.rootFolder, folder) ?: return null
        val segments = subPath.split('/').filter(String::isNotEmpty)
        var currentId = rootId
        for (segment in segments) {
            val child = findChild(uri, currentId, segment, directoriesOnly = true) ?: return null
            currentId = child.id
        }
        return SafDocumentRef(uri, currentId, DocumentsContract.buildDocumentUriUsingTree(uri, currentId))
    }

    /**
     * 定位指定父目录下具有给定名称的子文档（文件或目录）。
     *
     * @param parent 父目录的文档引用。
     * @param name 子项的显示名称。
     * @return 匹配的子文档引用，不存在时为空。
     */
    fun resolveChild(
        parent: SafDocumentRef,
        name: String,
    ): SafDocumentRef? {
        val child = findChild(parent.treeUri, parent.documentId, name, directoriesOnly = false) ?: return null
        return SafDocumentRef(parent.treeUri, child.id, DocumentsContract.buildDocumentUriUsingTree(parent.treeUri, child.id))
    }

    /**
     * 列举指定 SAF 目录下的直接子目录列表。
     *
     * @param parentRef 父目录文档引用。
     * @param parentFolder 父目录的逻辑标识。
     * @return 按名称正序排列的子目录节点列表。
     */
    fun listSubdirectories(
        parentRef: SafDocumentRef,
        parentFolder: LocalFolderId,
    ): List<LocalDirectoryNode> =
        listChildren(parentRef.treeUri, parentRef.documentId)
            .filter { it.mime == Document.MIME_TYPE_DIR }
            .sortedBy { it.name.lowercase() }
            .map { entry ->
                val rel = listOf(parentFolder.relativePath, entry.name).filter(String::isNotEmpty).joinToString("/")
                LocalDirectoryNode(parentFolder.copy(relativePath = rel), entry.name)
            }

    /**
     * 在指定 SAF 父目录下创建子目录，先检查同名冲突。
     *
     * @param parentRef 父目录文档引用。
     * @param name 已校验的新目录名。
     * @return 创建结果。
     */
    fun createDirectory(
        parentRef: SafDocumentRef,
        name: String,
    ): FileOperationResult {
        if (findChild(parentRef.treeUri, parentRef.documentId, name, directoriesOnly = false) != null) {
            return FileOperationResult.Failure(FileOperationError.AlreadyExists)
        }
        val created =
            runCatching {
                DocumentsContract.createDocument(resolver, parentRef.documentUri, Document.MIME_TYPE_DIR, name)
            }.getOrNull()
        return if (created != null) FileOperationResult.Success else FileOperationResult.Failure(FileOperationError.IoFailed)
    }

    /**
     * 重命名指定 SAF 文档或目录。
     *
     * @param parentRef 所在父目录文档引用。
     * @param targetRef 待重命名的文档引用。
     * @param currentName 当前名称。
     * @param newName 已校验的新名称。
     * @return 重命名结果。
     */
    fun rename(
        parentRef: SafDocumentRef,
        targetRef: SafDocumentRef,
        currentName: String,
        newName: String,
    ): FileOperationResult {
        if (currentName == newName) return FileOperationResult.Success
        val conflict = findChild(parentRef.treeUri, parentRef.documentId, newName, directoriesOnly = false)
        if (conflict != null && conflict.id != targetRef.documentId) {
            return FileOperationResult.Failure(FileOperationError.AlreadyExists)
        }
        val renamed =
            runCatching {
                DocumentsContract.renameDocument(resolver, targetRef.documentUri, newName)
            }.getOrNull()
        return if (renamed != null) FileOperationResult.Success else FileOperationResult.Failure(FileOperationError.IoFailed)
    }

    /**
     * 删除指定的 SAF 文件或目录。
     *
     * @param targetRef 待删除文档引用。
     * @return 删除结果。
     */
    fun delete(targetRef: SafDocumentRef): FileOperationResult {
        val deleted = runCatching { DocumentsContract.deleteDocument(resolver, targetRef.documentUri) }.getOrDefault(false)
        return if (deleted) FileOperationResult.Success else FileOperationResult.Failure(FileOperationError.IoFailed)
    }

    /**
     * 将输入流的内容写入指定 SAF 父目录下的新文档，失败或取消时清理残余文档。
     *
     * @param destinationParent 目标父目录文档引用。
     * @param fileName 目标文件名。
     * @param input 源文件内容输入流。
     * @param checkActive 在分块读写或目录遍历期间检查取消状态的回调。
     * @return 写入结果。
     */
    fun writeStreamToDocument(
        destinationParent: SafDocumentRef,
        fileName: String,
        input: InputStream,
        checkActive: () -> Unit = {},
    ): FileOperationResult {
        if (findChild(destinationParent.treeUri, destinationParent.documentId, fileName, directoriesOnly = false) != null) {
            return FileOperationResult.Failure(FileOperationError.AlreadyExists)
        }
        val mime = URLConnection.guessContentTypeFromName(fileName) ?: "application/octet-stream"
        val created =
            runCatching {
                DocumentsContract.createDocument(resolver, destinationParent.documentUri, mime, fileName)
            }.getOrNull() ?: return FileOperationResult.Failure(FileOperationError.IoFailed)
        var completed = false
        val result =
            try {
                val output = resolver.openOutputStream(created, "w")
                if (output == null) {
                    FileOperationResult.Failure(FileOperationError.IoFailed)
                } else {
                    copyStreamWithCancellation(input, output, checkActive)
                    completed = true
                    FileOperationResult.Success
                }
            } catch (_: IOException) {
                FileOperationResult.Failure(FileOperationError.IoFailed)
            } catch (_: SecurityException) {
                FileOperationResult.Failure(FileOperationError.PermissionRequired)
            } finally {
                if (!completed) {
                    runCatching { DocumentsContract.deleteDocument(resolver, created) }
                }
            }
        return result
    }

    private fun copyStreamWithCancellation(
        input: InputStream,
        output: java.io.OutputStream,
        checkActive: () -> Unit,
    ) {
        output.use { out ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                out.write(buffer, 0, count)
            }
            out.flush()
        }
    }

    /**
     * 在同一授权文档树内尝试原生移动文档，提供方不支持时返回空以便上层回退流式复制加删除。
     *
     * @param sourceRef 源文档引用。
     * @param sourceParentRef 源父目录引用。
     * @param destParentRef 目标父目录引用。
     * @return 成功或失败结果，提供方不支持原生移动时返回 null。
     */
    fun tryNativeMove(
        sourceRef: SafDocumentRef,
        sourceParentRef: SafDocumentRef,
        destParentRef: SafDocumentRef,
    ): FileOperationResult? {
        if (sourceRef.treeUri.authority != destParentRef.treeUri.authority) return null
        return try {
            val moved =
                DocumentsContract.moveDocument(
                    resolver,
                    sourceRef.documentUri,
                    sourceParentRef.documentUri,
                    destParentRef.documentUri,
                )
            if (moved != null) FileOperationResult.Success else null
        } catch (_: UnsupportedOperationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /**
     * 递归复制一个 SAF 目录到目标 SAF 父目录下，失败时清理半成品目录。
     *
     * @param sourceDirRef 源目录文档引用。
     * @param sourceName 源目录名。
     * @param destParentRef 目标父目录文档引用。
     * @param checkActive 在分块读写或目录遍历期间检查取消状态的回调。
     * @return 复制结果。
     */
    fun copyDirectoryTree(
        sourceDirRef: SafDocumentRef,
        sourceName: String,
        destParentRef: SafDocumentRef,
        checkActive: () -> Unit = {},
    ): FileOperationResult {
        if (findChild(destParentRef.treeUri, destParentRef.documentId, sourceName, directoriesOnly = false) != null) {
            return FileOperationResult.Failure(FileOperationError.AlreadyExists)
        }
        val createdUri =
            runCatching {
                DocumentsContract.createDocument(resolver, destParentRef.documentUri, Document.MIME_TYPE_DIR, sourceName)
            }.getOrNull() ?: return FileOperationResult.Failure(FileOperationError.IoFailed)
        val createdId = runCatching { DocumentsContract.getDocumentId(createdUri) }.getOrNull()
            ?: return FileOperationResult.Failure(FileOperationError.IoFailed)
        val createdRef = SafDocumentRef(destParentRef.treeUri, createdId, createdUri)
        var completed = false
        try {
            val result = copyChildrenRecursively(sourceDirRef, createdRef, checkActive)
            if (result is FileOperationResult.Success) completed = true
            return result
        } finally {
            if (!completed) {
                runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
            }
        }
    }

    private fun copyChildrenRecursively(
        sourceDirRef: SafDocumentRef,
        destDirRef: SafDocumentRef,
        checkActive: () -> Unit,
    ): FileOperationResult {
        val children = listChildren(sourceDirRef.treeUri, sourceDirRef.documentId)
        for (child in children) {
            checkActive()
            val childUri = DocumentsContract.buildDocumentUriUsingTree(sourceDirRef.treeUri, child.id)
            val childRef = SafDocumentRef(sourceDirRef.treeUri, child.id, childUri)
            val step =
                if (child.mime == Document.MIME_TYPE_DIR) {
                    copyDirectoryTree(childRef, child.name, destDirRef, checkActive)
                } else {
                    val input = resolver.openInputStream(childUri)
                        ?: return FileOperationResult.Failure(FileOperationError.IoFailed)
                    input.use { writeStreamToDocument(destDirRef, child.name, it, checkActive) }
                }
            if (step is FileOperationResult.Failure) return step
        }
        return FileOperationResult.Success
    }

    private fun relativeSubPath(
        root: LocalFolderId,
        target: LocalFolderId,
    ): String? {
        if (!target.isSelfOrDescendantOf(root)) return null
        if (root.relativePath.isEmpty()) return target.relativePath
        return target.relativePath.removePrefix(root.relativePath).trimStart('/')
    }

    private fun findChild(
        treeUri: Uri,
        parentDocId: String,
        name: String,
        directoriesOnly: Boolean,
    ): SafChild? =
        listChildren(treeUri, parentDocId).firstOrNull { entry ->
            (!directoriesOnly || entry.mime == Document.MIME_TYPE_DIR) && entry.name.equals(name, ignoreCase = false)
        } ?: listChildren(treeUri, parentDocId).firstOrNull { entry ->
            (!directoriesOnly || entry.mime == Document.MIME_TYPE_DIR) && entry.name.equals(name, ignoreCase = true)
        }

    private fun listChildren(
        treeUri: Uri,
        parentDocId: String,
    ): List<SafChild> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        return runCatching {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        val mime = cursor.getString(2).orEmpty()
                        add(SafChild(id, name, mime))
                    }
                }
            }.orEmpty()
        }.getOrDefault(emptyList())
    }

    /**
     * 暂存单条 SAF 子文档查询结果。
     *
     * @property id 文档唯一标识。
     * @property name 文档显示名称。
     * @property mime 文档 MIME 类型。
     */
    private data class SafChild(
        val id: String,
        val name: String,
        val mime: String,
    )
}

/**
 * 在已授权的可写文档树列表中寻找覆盖 [folder] 的最深祖先树。
 *
 * @param folder 目标逻辑目录标识。
 * @param requireStrictDescendant 为真时要求 [folder] 严格位于树根内部（用于修改目录本身）。
 * @return 匹配的文档树，无覆盖树时为空。
 */
internal fun List<WritableSafTree>.matchTree(
    folder: LocalFolderId,
    requireStrictDescendant: Boolean = false,
): WritableSafTree? =
    filter { tree ->
        if (requireStrictDescendant) {
            folder.isStrictDescendantOf(tree.rootFolder)
        } else {
            folder.isSelfOrDescendantOf(tree.rootFolder)
        }
    }.maxByOrNull { it.rootFolder.relativePath.length }
