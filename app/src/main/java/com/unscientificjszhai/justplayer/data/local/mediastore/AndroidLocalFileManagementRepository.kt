package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionManager
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.FileOperationError
import com.unscientificjszhai.justplayer.domain.model.FileOperationResult
import com.unscientificjszhai.justplayer.domain.model.FileTransferMode
import com.unscientificjszhai.justplayer.domain.model.LocalDirectoryNode
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalFileManagementRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

private const val PRIMARY_VOLUME_ID = "primary"

/**
 * 协调物理存储卷与可写 SAF 文档树，实现本地视频文件及文件夹的重命名、删除、移动、复制与目录枚举。
 *
 * @param context 访问系统存储卷、内容解析器与 MediaScanner 的上下文，单元测试中可为空。
 * @param directories 提供已保存 SAF 授权目录的仓库。
 * @param localMedia 文件发生变更后用于刷新媒体库的仓库。
 * @param dispatcher 执行文件 I/O 操作的调度器。
 * @param volumeRootsProvider 解析当前已挂载可写存储卷根路径的函数。
 * @param hasFileSystemWriteAccess 判断当前是否持有物理文件系统写权限的函数。
 * @param onPhysicalPathsMutated 物理文件变更后的回调，默认通知系统 MediaScanner。
 */
@Singleton
@Suppress("TooManyFunctions") // 实现 LocalFileManagementRepository 规定的全部本地文件管理契约。
class AndroidLocalFileManagementRepository internal constructor(
    private val context: Context?,
    private val directories: AuthorizedDirectoryRepository,
    private val localMedia: LocalMediaRepository,
    private val dispatcher: CoroutineDispatcher,
    private val volumeRootsProvider: () -> Map<String, File>,
    private val hasFileSystemWriteAccess: () -> Boolean,
    private val onPhysicalPathsMutated: (List<String>) -> Unit,
) : LocalFileManagementRepository {
    private val saf: SafDocumentOperations? = context?.let { SafDocumentOperations(it.contentResolver) }

    /**
     * 供 Hilt 注入真实 Android 运行时依赖的构造入口。
     *
     * @param context 应用上下文。
     * @param directories 已授权目录仓库。
     * @param localMedia 本地媒体索引仓库。
     * @param permissions 媒体与文件权限管理器。
     * @param dispatcher 文件 I/O 协程调度器。
     */
    @Inject
    constructor(
        @ApplicationContext context: Context,
        directories: AuthorizedDirectoryRepository,
        localMedia: LocalMediaRepository,
        permissions: MediaPermissionManager,
        @IoDispatcher dispatcher: CoroutineDispatcher,
    ) : this(
        context = context,
        directories = directories,
        localMedia = localMedia,
        dispatcher = dispatcher,
        volumeRootsProvider = { mountedWritableVolumeRoots(context) },
        hasFileSystemWriteAccess = { permissions.hasWriteFilesAccess() },
        onPhysicalPathsMutated = { paths ->
            if (paths.isNotEmpty()) {
                MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
            }
        },
    )

    override suspend fun canWriteInto(directory: LocalFolderId): Boolean =
        withContext(dispatcher) {
            if (resolvePhysicalFolder(directory) != null) return@withContext true
            val safOps = saf ?: return@withContext false
            safOps.writableTrees(directories.directories.first()).matchTree(directory) != null
        }

    override suspend fun canModifyFolder(folder: LocalFolderId): Boolean =
        withContext(dispatcher) {
            if (folder.relativePath.isEmpty()) return@withContext false
            if (resolvePhysicalFolder(folder) != null) return@withContext true
            val safOps = saf ?: return@withContext false
            safOps.writableTrees(directories.directories.first()).matchTree(folder, requireStrictDescendant = true) != null
        }

    override suspend fun listWritableRoots(): List<LocalDirectoryNode> =
        withContext(dispatcher) {
            val roots = linkedMapOf<LocalFolderId, LocalDirectoryNode>()
            if (hasFileSystemWriteAccess()) {
                volumeRootsProvider().forEach { (volumeId, dir) ->
                    if (dir.isDirectory && dir.canRead()) {
                        val id = LocalFolderId(volumeId, "")
                        val label = if (volumeId == PRIMARY_VOLUME_ID) "内置存储" else "外部存储（${volumeId.uppercase()}）"
                        roots[id] = LocalDirectoryNode(id, label)
                    }
                }
            }
            val safOps = saf
            if (safOps != null) {
                val physicalVolumes = if (hasFileSystemWriteAccess()) volumeRootsProvider().keys else emptySet()
                safOps.writableTrees(directories.directories.first()).forEach { tree ->
                    val coveredByPhysical = tree.rootFolder.bucketKey in physicalVolumes
                    if (!coveredByPhysical && tree.rootFolder !in roots) {
                        roots[tree.rootFolder] = LocalDirectoryNode(tree.rootFolder, tree.displayName, tree.pathHint)
                    }
                }
            }
            roots.values.toList()
        }

    override suspend fun listSubdirectories(parent: LocalFolderId): List<LocalDirectoryNode> =
        withContext(dispatcher) {
            resolvePhysicalFolder(parent)?.let { dir ->
                return@withContext PhysicalFileOperations.listSubdirectories(dir, parent)
            }
            val safOps = saf ?: return@withContext emptyList()
            val tree = safOps.writableTrees(directories.directories.first()).matchTree(parent) ?: return@withContext emptyList()
            val parentRef = safOps.resolveDirectory(tree, parent) ?: return@withContext emptyList()
            safOps.listSubdirectories(parentRef, parent)
        }

    override suspend fun createDirectory(
        parent: LocalFolderId,
        name: String,
    ): FileOperationResult =
        withContext(dispatcher) {
            val validName =
                PhysicalFileOperations.validateEntryName(name)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.InvalidName)
            resolvePhysicalFolder(parent)?.let { dir ->
                return@withContext PhysicalFileOperations.createDirectory(dir, validName).also { result ->
                    if (result is FileOperationResult.Success) {
                        notifyChanged(listOf(File(dir, validName).absolutePath))
                    }
                }
            }
            val safOps = saf ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val tree =
                safOps.writableTrees(directories.directories.first()).matchTree(parent)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val parentRef =
                safOps.resolveDirectory(tree, parent)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.SourceNotFound)
            safOps.createDirectory(parentRef, validName).also { result ->
                if (result is FileOperationResult.Success) notifyChanged(emptyList())
            }
        }

    override suspend fun renameVideo(
        video: MediaSource.LocalVideo,
        parentFolder: LocalFolderId,
        newName: String,
    ): FileOperationResult =
        withContext(dispatcher) {
            val validName =
                PhysicalFileOperations.validateEntryName(newName)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.InvalidName)
            resolvePhysicalVideo(video, parentFolder)?.let { file ->
                val (result, paths) = PhysicalFileOperations.rename(file, validName)
                if (result is FileOperationResult.Success) notifyChanged(paths)
                return@withContext result
            }
            val safOps = saf ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val tree =
                safOps.writableTrees(directories.directories.first()).matchTree(parentFolder)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val parentRef =
                safOps.resolveDirectory(tree, parentFolder)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.SourceNotFound)
            val targetRef =
                safOps.resolveChild(parentRef, video.displayName)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.SourceNotFound)
            safOps.rename(parentRef, targetRef, video.displayName, validName).also { result ->
                if (result is FileOperationResult.Success) notifyChanged(emptyList())
            }
        }

    override suspend fun renameFolder(
        folder: LocalFolderId,
        newName: String,
    ): FileOperationResult =
        withContext(dispatcher) {
            if (folder.relativePath.isEmpty()) return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val validName =
                PhysicalFileOperations.validateEntryName(newName)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.InvalidName)
            resolvePhysicalFolder(folder)?.let { dir ->
                val (result, paths) = PhysicalFileOperations.rename(dir, validName)
                if (result is FileOperationResult.Success) notifyChanged(paths)
                return@withContext result
            }
            val safOps = saf ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val tree =
                safOps.writableTrees(directories.directories.first()).matchTree(folder, requireStrictDescendant = true)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val parentFolder = folder.parent ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val parentRef =
                safOps.resolveDirectory(tree, parentFolder)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.SourceNotFound)
            val targetRef =
                safOps.resolveDirectory(tree, folder)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.SourceNotFound)
            safOps.rename(parentRef, targetRef, folder.name, validName).also { result ->
                if (result is FileOperationResult.Success) notifyChanged(emptyList())
            }
        }

    override suspend fun deleteVideo(
        video: MediaSource.LocalVideo,
        parentFolder: LocalFolderId,
    ): FileOperationResult =
        withContext(dispatcher) {
            resolvePhysicalVideo(video, parentFolder)?.let { file ->
                val (result, paths) = PhysicalFileOperations.delete(file)
                if (result is FileOperationResult.Success) notifyChanged(paths)
                return@withContext result
            }
            val safOps = saf ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val tree =
                safOps.writableTrees(directories.directories.first()).matchTree(parentFolder)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val parentRef =
                safOps.resolveDirectory(tree, parentFolder)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.SourceNotFound)
            val targetRef =
                safOps.resolveChild(parentRef, video.displayName)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.SourceNotFound)
            safOps.delete(targetRef).also { result ->
                if (result is FileOperationResult.Success) notifyChanged(emptyList())
            }
        }

    override suspend fun deleteFolder(folder: LocalFolderId): FileOperationResult =
        withContext(dispatcher) {
            if (folder.relativePath.isEmpty()) return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            resolvePhysicalFolder(folder)?.let { dir ->
                val (result, paths) = PhysicalFileOperations.delete(dir)
                if (result is FileOperationResult.Success) notifyChanged(paths)
                return@withContext result
            }
            val safOps = saf ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val tree =
                safOps.writableTrees(directories.directories.first()).matchTree(folder, requireStrictDescendant = true)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            val targetRef =
                safOps.resolveDirectory(tree, folder)
                    ?: return@withContext FileOperationResult.Failure(FileOperationError.SourceNotFound)
            safOps.delete(targetRef).also { result ->
                if (result is FileOperationResult.Success) notifyChanged(emptyList())
            }
        }

    override suspend fun transferVideo(
        video: MediaSource.LocalVideo,
        sourceParent: LocalFolderId,
        destinationFolder: LocalFolderId,
        mode: FileTransferMode,
    ): FileOperationResult =
        withContext(dispatcher) {
            if (mode == FileTransferMode.MOVE && sourceParent == destinationFolder) {
                return@withContext FileOperationResult.Failure(FileOperationError.SameDestination)
            }
            val physicalSource = resolvePhysicalVideo(video, sourceParent)
            val physicalDest = resolvePhysicalFolder(destinationFolder)
            if (physicalSource != null && physicalDest != null) {
                val (result, paths) =
                    PhysicalFileOperations.transfer(
                        physicalSource,
                        physicalDest,
                        mode,
                        checkActive = currentCoroutineContext()::ensureActive,
                    )
                if (result is FileOperationResult.Success) notifyChanged(paths)
                return@withContext result
            }
            transferVideoViaStreamsOrSaf(video, sourceParent, destinationFolder, physicalDest, mode)
        }

    override suspend fun transferFolder(
        sourceFolder: LocalFolderId,
        destinationParentFolder: LocalFolderId,
        mode: FileTransferMode,
    ): FileOperationResult =
        withContext(dispatcher) {
            if (sourceFolder.relativePath.isEmpty()) return@withContext FileOperationResult.Failure(FileOperationError.PermissionRequired)
            if (destinationParentFolder.isSelfOrDescendantOf(sourceFolder)) {
                return@withContext FileOperationResult.Failure(FileOperationError.SubdirectoryConflict)
            }
            if (mode == FileTransferMode.MOVE && sourceFolder.parent == destinationParentFolder) {
                return@withContext FileOperationResult.Failure(FileOperationError.SameDestination)
            }
            val physicalSource = resolvePhysicalFolder(sourceFolder)
            val physicalDestParent = resolvePhysicalFolder(destinationParentFolder)
            if (physicalSource != null && physicalDestParent != null) {
                val (result, paths) =
                    PhysicalFileOperations.transfer(
                        physicalSource,
                        physicalDestParent,
                        mode,
                        checkActive = currentCoroutineContext()::ensureActive,
                    )
                if (result is FileOperationResult.Success) notifyChanged(paths)
                return@withContext result
            }
            transferFolderViaSaf(sourceFolder, destinationParentFolder, mode)
        }

    private suspend fun transferVideoViaStreamsOrSaf(
        video: MediaSource.LocalVideo,
        sourceParent: LocalFolderId,
        destinationFolder: LocalFolderId,
        physicalDest: File?,
        mode: FileTransferMode,
    ): FileOperationResult {
        val safOps = saf ?: return FileOperationResult.Failure(FileOperationError.PermissionRequired)
        val trees = safOps.writableTrees(directories.directories.first())
        val destTree = if (physicalDest == null) trees.matchTree(destinationFolder) else null
        val sourceTree = if (mode == FileTransferMode.MOVE) trees.matchTree(sourceParent) else null
        val destMissing = physicalDest == null && destTree == null
        val sourceMissing = mode == FileTransferMode.MOVE && resolvePhysicalVideo(video, sourceParent) == null && sourceTree == null
        if (destMissing || sourceMissing) {
            return FileOperationResult.Failure(FileOperationError.PermissionRequired)
        }
        val nativeResult =
            if (mode == FileTransferMode.MOVE && sourceTree != null && destTree != null) {
                tryNativeSafVideoMove(safOps, sourceTree, destTree, sourceParent, destinationFolder, video.displayName)
            } else {
                null
            }
        if (nativeResult != null) {
            if (nativeResult is FileOperationResult.Success) notifyChanged(emptyList())
            return nativeResult
        }
        val copyResult = copyVideoStream(video, physicalDest, safOps, destTree, destinationFolder)
        return when {
            copyResult is FileOperationResult.Failure -> copyResult
            mode == FileTransferMode.MOVE -> deleteVideo(video, sourceParent)
            else -> FileOperationResult.Success.also { notifyChanged(emptyList()) }
        }
    }

    private fun tryNativeSafVideoMove(
        safOps: SafDocumentOperations,
        sourceTree: WritableSafTree,
        destTree: WritableSafTree,
        sourceParent: LocalFolderId,
        destinationFolder: LocalFolderId,
        fileName: String,
    ): FileOperationResult? {
        val srcParentRef = safOps.resolveDirectory(sourceTree, sourceParent) ?: return null
        val srcRef = safOps.resolveChild(srcParentRef, fileName) ?: return null
        val dstParentRef = safOps.resolveDirectory(destTree, destinationFolder) ?: return null
        if (safOps.resolveChild(dstParentRef, fileName) != null) {
            return FileOperationResult.Failure(FileOperationError.AlreadyExists)
        }
        return safOps.tryNativeMove(srcRef, srcParentRef, dstParentRef)
    }

    private suspend fun copyVideoStream(
        video: MediaSource.LocalVideo,
        physicalDest: File?,
        safOps: SafDocumentOperations,
        destTree: WritableSafTree?,
        destinationFolder: LocalFolderId,
    ): FileOperationResult {
        val resolver = context?.contentResolver ?: return FileOperationResult.Failure(FileOperationError.IoFailed)
        val input =
            runCatching { resolver.openInputStream(video.playbackUri.toUri()) }.getOrNull()
                ?: return FileOperationResult.Failure(FileOperationError.SourceNotFound)
        val checkActive = currentCoroutineContext()::ensureActive
        return input.use { stream ->
            if (physicalDest != null) {
                val (result, paths) = PhysicalFileOperations.copyStreamToFile(stream, physicalDest, video.displayName, checkActive)
                if (result is FileOperationResult.Success) notifyChanged(paths)
                result
            } else {
                val dstRef =
                    safOps.resolveDirectory(checkNotNull(destTree), destinationFolder)
                        ?: return@use FileOperationResult.Failure(FileOperationError.SourceNotFound)
                safOps.writeStreamToDocument(dstRef, video.displayName, stream, checkActive)
            }
        }
    }

    private suspend fun transferFolderViaSaf(
        sourceFolder: LocalFolderId,
        destinationParentFolder: LocalFolderId,
        mode: FileTransferMode,
    ): FileOperationResult {
        val safOps = saf ?: return FileOperationResult.Failure(FileOperationError.PermissionRequired)
        val trees = safOps.writableTrees(directories.directories.first())
        val sourceTree = trees.matchTree(sourceFolder, requireStrictDescendant = mode == FileTransferMode.MOVE)
        val destTree = trees.matchTree(destinationParentFolder)
        if (sourceTree == null || destTree == null) {
            return FileOperationResult.Failure(FileOperationError.PermissionRequired)
        }
        val sourceRef = safOps.resolveDirectory(sourceTree, sourceFolder)
        val destParentRef = safOps.resolveDirectory(destTree, destinationParentFolder)
        if (sourceRef == null || destParentRef == null) {
            return FileOperationResult.Failure(FileOperationError.SourceNotFound)
        }
        return executeSafFolderTransfer(safOps, sourceTree, sourceFolder, sourceRef, destParentRef, mode)
    }

    private suspend fun executeSafFolderTransfer(
        safOps: SafDocumentOperations,
        sourceTree: WritableSafTree,
        sourceFolder: LocalFolderId,
        sourceRef: SafDocumentRef,
        destParentRef: SafDocumentRef,
        mode: FileTransferMode,
    ): FileOperationResult {
        if (safOps.resolveChild(destParentRef, sourceFolder.name) != null) {
            return FileOperationResult.Failure(FileOperationError.AlreadyExists)
        }
        val nativeMoved =
            if (mode == FileTransferMode.MOVE) {
                sourceFolder.parent
                    ?.let { safOps.resolveDirectory(sourceTree, it) }
                    ?.let { srcParentRef -> safOps.tryNativeMove(sourceRef, srcParentRef, destParentRef) }
            } else {
                null
            }
        val finalResult =
            if (nativeMoved is FileOperationResult.Success) {
                nativeMoved
            } else {
                val copied =
                    safOps.copyDirectoryTree(
                        sourceRef,
                        sourceFolder.name,
                        destParentRef,
                        checkActive = currentCoroutineContext()::ensureActive,
                    )
                if (copied is FileOperationResult.Success && mode == FileTransferMode.MOVE) {
                    safOps.delete(sourceRef)
                } else {
                    copied
                }
            }
        if (finalResult is FileOperationResult.Success) notifyChanged(emptyList())
        return finalResult
    }

    private fun resolvePhysicalFolder(folder: LocalFolderId): File? {
        if (!hasFileSystemWriteAccess()) return null
        val root = volumeRootsProvider()[folder.bucketKey] ?: return null
        return if (folder.relativePath.isEmpty()) root else File(root, folder.relativePath)
    }

    private fun resolvePhysicalVideo(
        video: MediaSource.LocalVideo,
        parentFolder: LocalFolderId,
    ): File? {
        if (!hasFileSystemWriteAccess()) return null
        val canonical = video.canonicalIdentity
        if (canonical != null) {
            val root = volumeRootsProvider()[canonical.normalizedVolumeId]
            if (root != null) {
                val parent = if (canonical.normalizedRelativeDir.isEmpty()) root else File(root, canonical.normalizedRelativeDir)
                return File(parent, canonical.fileName)
            }
        }
        val folder = resolvePhysicalFolder(parentFolder) ?: return null
        return File(folder, video.displayName)
    }

    private fun notifyChanged(physicalPaths: List<String>) {
        if (physicalPaths.isNotEmpty()) {
            onPhysicalPathsMutated(physicalPaths)
        }
        localMedia.refresh()
    }
}

private fun mountedWritableVolumeRoots(context: Context): Map<String, File> {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val manager = context.getSystemService(StorageManager::class.java)
        if (manager != null) {
            return manager.storageVolumes
                .mapNotNull { volume ->
                    if (volume.state != Environment.MEDIA_MOUNTED) return@mapNotNull null
                    val dir = volume.directory ?: return@mapNotNull null
                    val id =
                        if (volume.isPrimary) {
                            PRIMARY_VOLUME_ID
                        } else {
                            volume.mediaStoreVolumeName?.let(MediaDeduplicator::volumeId) ?: return@mapNotNull null
                        }
                    id to dir
                }.toMap()
        }
    }
    @Suppress("DEPRECATION") // API 29 没有 StorageVolume.directory。
    val primary = Environment.getExternalStorageDirectory()
    return if (primary != null && primary.isDirectory) mapOf(PRIMARY_VOLUME_ID to primary) else emptyMap()
}
