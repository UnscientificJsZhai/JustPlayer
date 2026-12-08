package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.isVideoFileName
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque

/**
 * 在具备文件权限的存储卷上遍历物理目录树，收集目录结构、视频文件并遵守 `.nomedia` 规则。
 *
 * @param uriOf 将本地文件转换为播放 URI 字符串的函数，默认使用 Android `Uri.fromFile`。
 */
internal class FileSystemScanner(
    private val uriOf: (File) -> String = { Uri.fromFile(it).toString() },
) {
    /**
     * 一次文件系统扫描的结果。
     *
     * @property videos 扫描到的本地视频及其所在目录。
     * @property discoveredFolders 已访问且未包含 `.nomedia` 的全部物理目录。
     * @property nomediaFolders 检测到存在 `.nomedia` 文件而被中止内部扫描的目录。
     * @property folderCreatedAt 已读取到的目录创建时间戳映射，单位为毫秒。
     */
    data class Result(
        val videos: List<LocatedVideo> = emptyList(),
        val discoveredFolders: Set<LocalFolderId> = emptySet(),
        val nomediaFolders: Set<LocalFolderId> = emptySet(),
        val folderCreatedAt: Map<LocalFolderId, Long> = emptyMap(),
    )

    /**
     * 扫描当前所有已挂载的可读存储卷。
     *
     * @param context 用于查询存储卷挂载信息的应用上下文。
     * @param collectVideos 是否同时构造本地视频列表；无全文件权限时可仅扫描可见目录结构与 `.nomedia`。
     * @return 所有已挂载卷汇总后的目录与视频结果。
     */
    suspend fun scanMountedVolumes(
        context: Context,
        collectVideos: Boolean,
    ): Result {
        val volumes = mountedVolumeRoots(context)
        if (volumes.isEmpty()) return Result()
        val videos = mutableListOf<LocatedVideo>()
        val discovered = linkedSetOf<LocalFolderId>()
        val nomedia = linkedSetOf<LocalFolderId>()
        val folderCreatedAt = linkedMapOf<LocalFolderId, Long>()
        for ((volumeId, rootDir) in volumes) {
            currentCoroutineContext().ensureActive()
            val part = scanVolume(volumeId, rootDir, collectVideos)
            videos += part.videos
            discovered += part.discoveredFolders
            nomedia += part.nomediaFolders
            folderCreatedAt += part.folderCreatedAt
        }
        return Result(videos, discovered, nomedia, folderCreatedAt)
    }

    /**
     * 遍历单个存储卷根目录，遇到 `.nomedia` 时立即跳过其内部文件与子目录。
     *
     * @param volumeId 规范化后的存储卷标识（主卷为 `primary`）。
     * @param rootDir 存储卷在文件系统中的根目录。
     * @param collectVideos 是否收集视频文件条目。
     * @return 本存储卷内发现的目录、`.nomedia` 目录及视频列表。
     */
    suspend fun scanVolume(
        volumeId: String,
        rootDir: File,
        collectVideos: Boolean,
    ): Result {
        if (!rootDir.isDirectory || !rootDir.canRead()) return Result()
        val videos = mutableListOf<LocatedVideo>()
        val discovered = linkedSetOf<LocalFolderId>()
        val nomedia = linkedSetOf<LocalFolderId>()
        val folderCreatedAt = linkedMapOf<LocalFolderId, Long>()
        val visitedDirs = mutableSetOf<String>()
        val queue = ArrayDeque<Pair<File, String>>()
        queue.add(rootDir to "")

        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (dir, relativePath) = queue.removeFirst()
            val children = listUnvisitedDirectory(dir, visitedDirs) ?: continue

            val folderId = LocalFolderId(volumeId, relativePath)
            val dirCreatedAt = dir.creationEpochMs()
            if (dirCreatedAt > 0L) {
                folderCreatedAt[folderId] = dirCreatedAt
            }
            if (children.any { !it.isDirectory && it.name.equals(NOMEDIA_FILE_NAME, ignoreCase = true) }) {
                nomedia += folderId
                continue
            }
            discovered += folderId

            for (child in children) {
                currentCoroutineContext().ensureActive()
                val childName = child.name
                if (child.isDirectory) {
                    if (isRestrictedDirectory(relativePath, childName)) continue
                    val childPath = if (relativePath.isEmpty()) childName else "$relativePath/$childName"
                    queue.add(child to childPath)
                } else if (collectVideos && child.isFile && isVideoFileName(childName)) {
                    val identity = CanonicalFileIdentity(volumeId, relativePath, childName)
                    val modified = child.lastModified()
                    val video =
                        MediaSource.LocalVideo(
                            mediaKey = identity.key(),
                            displayName = childName,
                            signature = ContentSignature(child.length(), modified),
                            playbackUri = uriOf(child),
                            canonicalIdentity = identity,
                            safParentTreeUri = null,
                            durationMs = null,
                            createdAtEpochMs = child.creationEpochMs(modified),
                        )
                    videos += LocatedVideo(video, folderId)
                }
            }
        }
        return Result(videos, discovered, nomedia, folderCreatedAt)
    }

    private fun listUnvisitedDirectory(
        dir: File,
        visited: MutableSet<String>,
    ): Array<File>? {
        val canonical =
            try {
                dir.canonicalPath
            } catch (_: IOException) {
                dir.absolutePath
            }
        if (!visited.add(canonical)) return null
        return try {
            dir.listFiles()
        } catch (_: SecurityException) {
            null
        }
    }

    private fun isRestrictedDirectory(
        parent: String,
        name: String,
    ): Boolean = parent == "Android" && (name.equals("data", ignoreCase = true) || name.equals("obb", ignoreCase = true))

    /**
     * 检查给定目录及其祖先目录中是否存在 `.nomedia`，用于过滤 MediaStore 残留缓存。
     *
     * @param context 用于定位已挂载存储卷根路径的上下文。
     * @param folders 待核验的目录集合。
     * @return 检测到的 `.nomedia` 目录集合。
     */
    fun findNomediaInAncestors(
        context: Context,
        folders: Set<LocalFolderId>,
    ): Set<LocalFolderId> {
        if (folders.isEmpty()) return emptySet()
        val roots = mountedVolumeRoots(context).toMap()
        if (roots.isEmpty()) return emptySet()
        val checked = mutableMapOf<LocalFolderId, Boolean>()
        val nomedia = linkedSetOf<LocalFolderId>()
        for (folder in folders) {
            val root = roots[folder.bucketKey] ?: continue
            var current: LocalFolderId? = folder
            while (current != null) {
                val hasNomedia =
                    checked.getOrPut(current) {
                        val dir = if (current.relativePath.isEmpty()) root else File(root, current.relativePath)
                        containsNomedia(dir)
                    }
                if (hasNomedia) nomedia += current
                current = current.parent
            }
        }
        return nomedia
    }

    /**
     * 尝试读取给定目录及其祖先目录在物理文件系统中的创建时间，不可读时安全忽略。
     *
     * @param context 用于定位已挂载存储卷根路径的上下文。
     * @param folders 待查询时间戳的目录集合。
     * @return 成功读取到的目录创建时间戳映射，单位为毫秒。
     */
    fun readFolderCreationTimes(
        context: Context,
        folders: Set<LocalFolderId>,
    ): Map<LocalFolderId, Long> {
        if (folders.isEmpty()) return emptyMap()
        val roots = mountedVolumeRoots(context).toMap()
        if (roots.isEmpty()) return emptyMap()
        val timestamps = linkedMapOf<LocalFolderId, Long>()
        for (folder in folders) {
            val root = roots[folder.bucketKey] ?: continue
            var current: LocalFolderId? = folder
            while (current != null && current !in timestamps) {
                val dir = if (current.relativePath.isEmpty()) root else File(root, current.relativePath)
                if (dir.isDirectory) {
                    val created = dir.creationEpochMs()
                    if (created > 0L) {
                        timestamps[current] = created
                    }
                }
                current = current.parent
            }
        }
        return timestamps
    }

    private fun File.creationEpochMs(fallbackModifiedMs: Long = lastModified()): Long {
        val created =
            try {
                Files.readAttributes(toPath(), BasicFileAttributes::class.java).creationTime().toMillis()
            } catch (_: IOException) {
                0L
            } catch (_: SecurityException) {
                0L
            }
        return if (created > 0L) created else fallbackModifiedMs.coerceAtLeast(0L)
    }

    private fun containsNomedia(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val exact = File(dir, NOMEDIA_FILE_NAME)
        if (exact.isFile) return true
        val children =
            try {
                dir.listFiles()
            } catch (_: SecurityException) {
                null
            } ?: return false
        return children.any { !it.isDirectory && it.name.equals(NOMEDIA_FILE_NAME, ignoreCase = true) }
    }

    private fun mountedVolumeRoots(context: Context): List<Pair<String, File>> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val manager = context.getSystemService(StorageManager::class.java)
            if (manager != null) {
                return manager.storageVolumes.mapNotNull { volume ->
                    val state = volume.state
                    if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) return@mapNotNull null
                    val dir = volume.directory ?: return@mapNotNull null
                    val id =
                        if (volume.isPrimary) {
                            "primary"
                        } else {
                            volume.mediaStoreVolumeName?.let(MediaDeduplicator::volumeId) ?: return@mapNotNull null
                        }
                    id to dir
                }
            }
        }
        @Suppress("DEPRECATION")
        val primary = Environment.getExternalStorageDirectory()
        return if (primary != null && primary.isDirectory) listOf("primary" to primary) else emptyList()
    }

    /** 声明 `.nomedia` 标记文件名。 */
    private companion object {
        const val NOMEDIA_FILE_NAME = ".nomedia"
    }
}
