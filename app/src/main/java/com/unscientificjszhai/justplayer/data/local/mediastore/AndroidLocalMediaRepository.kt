package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.FileSorter
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.usecase.ScanLocalFoldersUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds

private const val MILLIS_PER_SECOND = 1_000L
private const val NANOS_PER_MILLISECOND = 1_000_000L

/**
 * 合并系统视频库、文件系统与已授权文档树的扫描结果，生成可观察的本地目录索引。
 *
 * @param context 读取媒体库和监听存储变化的应用上下文。
 * @param directories 提供当前授权文档树的仓库。
 * @param settings 提供是否显示空目录等外观设置。
 * @param permissions 查询系统视频库访问范围的权限管理器。
 * @param dispatcher 执行扫描和文件元数据读取的调度器。
 * @param scope 共享媒体索引流的应用级作用域。
 */
@Singleton
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class AndroidLocalMediaRepository
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        directories: AuthorizedDirectoryRepository,
        private val settings: SettingsRepository,
        private val permissions: MediaPermissionManager,
        @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
        @ApplicationScope scope: CoroutineScope,
    ) : LocalMediaRepository {
        private val refreshGeneration = MutableStateFlow(0L)
        private val lastScannedPermission = AtomicReference<MediaPermissionState?>(null)
        private val externalUriGrants = ConcurrentHashMap<String, String>()
        private val _scanning = MutableStateFlow(false)
        override val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

        override val library: Flow<LocalLibrary> =
            combine(
                refreshGeneration.flatMapLatest {
                    flow {
                        emit(Unit)
                        emitAll(context.storageChanges().drop(1).debounce(300.milliseconds))
                    }
                },
                directories.directories,
                settings.settings.map { it.appearance.showAllFolders }.distinctUntilChanged(),
            ) { _, grants, showAllFolders -> grants to showAllFolders }
                .mapLatest { (grants, showAllFolders) ->
                    _scanning.value = true
                    try {
                        val permissionState = permissions.currentState()
                        lastScannedPermission.set(permissionState)
                        val fullFileAccess = permissions.hasAllFilesAccess()
                        val system =
                            if (permissionState == MediaPermissionState.DENIED) {
                                emptyList()
                            } else {
                                MediaStoreScanner(context).scan()
                            }
                        val fileSystemScanner = FileSystemScanner()
                        val scanVolumes = fullFileAccess || (permissionState == MediaPermissionState.ALL_MEDIA && showAllFolders)
                        val fsResult =
                            if (scanVolumes) {
                                fileSystemScanner.scanMountedVolumes(context, collectVideos = fullFileAccess)
                            } else {
                                FileSystemScanner.Result()
                            }
                        val saf = SafDirectoryScanner(context.contentResolver).scan(grants)
                        val systemFolders = system.mapTo(linkedSetOf(), LocatedVideo::folder)
                        val ancestorNomedia =
                            if (!scanVolumes && systemFolders.isNotEmpty()) {
                                fileSystemScanner.findNomediaInAncestors(context, systemFolders)
                            } else {
                                emptySet()
                            }
                        val mergedSystemAndFs = mergeSystemAndFileSystem(system, fsResult.videos)
                        val videos = MediaDeduplicator.merge(mergedSystemAndFs, saf.videos, ::fileNode)
                        val discoveredFolders = fsResult.discoveredFolders + saf.discoveredFolders
                        val nomediaFolders =
                            buildSet {
                                addAll(fsResult.nomediaFolders)
                                addAll(ancestorNomedia)
                                addAll(saf.nomediaFolders)
                            }
                        val folderTimestamps =
                            if (scanVolumes) {
                                saf.folderCreatedAt + fsResult.folderCreatedAt
                            } else {
                                saf.folderCreatedAt + fileSystemScanner.readFolderCreationTimes(context, systemFolders)
                            }
                        ScanLocalFoldersUseCase.build(
                            files = videos,
                            authorizedRoots = saf.roots,
                            discoveredFolders = discoveredFolders,
                            nomediaFolders = nomediaFolders,
                            showAllFolders = showAllFolders,
                            folderCreatedAt = folderTimestamps,
                        )
                    } finally {
                        _scanning.value = false
                    }
                }.flowOn(dispatcher)
                .shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000, replayExpirationMillis = 0), replay = 1)

        private fun mergeSystemAndFileSystem(
            system: List<LocatedVideo>,
            fileSystem: List<LocatedVideo>,
        ): List<LocatedVideo> {
            if (fileSystem.isEmpty()) return system
            if (system.isEmpty()) return fileSystem
            val merged = system.associateByTo(linkedMapOf()) { it.video.mediaKey }
            for (entry in fileSystem) {
                if (entry.video.mediaKey !in merged) {
                    merged[entry.video.mediaKey] = entry
                }
            }
            return merged.values.toList()
        }

        /** 推进刷新计数，触发重新扫描本地媒体。 */
        override fun refresh() {
            lastScannedPermission.set(permissions.currentState())
            refreshGeneration.update { it + 1 }
        }

        override fun refreshIfPermissionChanged() {
            val current = permissions.currentState()
            val previous = lastScannedPermission.getAndSet(current)
            if (previous != null && previous != current) {
                refreshGeneration.update { it + 1 }
            }
        }

        override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? {
            externalUriGrants[mediaKey]?.let { grantedUri ->
                resolveExternalUri(grantedUri)?.let { return it }
                externalUriGrants.remove(mediaKey, grantedUri)
            }
            val indexed = library.first().video(mediaKey)
            if (indexed != null) {
                return withContext(dispatcher) {
                    val signature = context.contentResolver.currentSignature(indexed.playbackUri.toUri())
                    signature?.let { indexed.copy(signature = it) }
                }
            }
            val scheme = mediaKey.toUri().scheme
            if (scheme == ContentResolver.SCHEME_CONTENT || scheme == ContentResolver.SCHEME_FILE) {
                return resolveExternalUri(mediaKey)
            }
            return null
        }

        override suspend fun siblingVideos(mediaKey: String): List<MediaSource.LocalVideo> {
            if (externalUriGrants.containsKey(mediaKey)) return emptyList()
            val scheme = mediaKey.toUri().scheme
            if (scheme == ContentResolver.SCHEME_CONTENT || scheme == ContentResolver.SCHEME_FILE) return emptyList()
            val sort = settings.settings.first().appearance.fileSort
            return FileSorter.sortLocalVideos(library.first().siblingsOf(mediaKey), sort)
        }

        private suspend fun resolveExternalUri(rawUri: String): MediaSource.LocalVideo? =
            withContext(dispatcher) {
                val uri = rawUri.toUri()
                val resolver = context.contentResolver
                val signature =
                    try {
                        resolver.openFileDescriptor(uri, "r")?.use { fd ->
                            val stat = Os.fstat(fd.fileDescriptor)
                            if (OsConstants.S_ISREG(stat.st_mode)) {
                                ContentSignature(
                                    stat.st_size,
                                    stat.st_mtim.tv_sec * MILLIS_PER_SECOND + stat.st_mtim.tv_nsec / NANOS_PER_MILLISECOND,
                                )
                            } else {
                                queryOpenableSignature(resolver, uri)
                            }
                        } ?: return@withContext null
                    } catch (_: Exception) {
                        return@withContext null
                    }
                val displayName = resolveDisplayName(resolver, uri, rawUri)
                val identity = resolveCanonicalIdentity(resolver, uri)
                val resolvedKey = identity?.key() ?: rawUri
                if (identity != null) {
                    externalUriGrants[resolvedKey] = rawUri
                }
                MediaSource.LocalVideo(
                    mediaKey = resolvedKey,
                    displayName = displayName,
                    signature = signature,
                    playbackUri = rawUri,
                    canonicalIdentity = identity,
                    safParentTreeUri = null,
                    durationMs = null,
                )
            }

        private fun queryOpenableSignature(
            resolver: ContentResolver,
            uri: Uri,
        ): ContentSignature {
            val size =
                runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { rows ->
                        if (rows.moveToFirst() && !rows.isNull(0)) rows.getLong(0) else -1L
                    }
                }.getOrNull() ?: -1L
            val modified =
                if (DocumentsContract.isDocumentUri(context, uri)) {
                    runCatching {
                        resolver
                            .query(
                                uri,
                                arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                                null,
                                null,
                                null,
                            )?.use { rows ->
                                if (rows.moveToFirst() && !rows.isNull(0)) rows.getLong(0) else 0L
                            }
                    }.getOrNull() ?: 0L
                } else {
                    0L
                }
            return ContentSignature(size, modified)
        }

        private fun resolveDisplayName(
            resolver: ContentResolver,
            uri: Uri,
            fallback: String,
        ): String {
            if (uri.scheme == ContentResolver.SCHEME_FILE) {
                uri.path
                    ?.let(::File)
                    ?.name
                    ?.takeIf(String::isNotBlank)
                    ?.let { return it }
            } else if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
                runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { rows ->
                        if (rows.moveToFirst() && !rows.isNull(0)) {
                            rows.getString(0)?.takeIf(String::isNotBlank)?.let { return it }
                        }
                    }
                }
            }
            return uri.lastPathSegment
                ?.substringAfterLast('/')
                ?.takeIf(String::isNotBlank)
                ?: fallback
        }

        private fun resolveCanonicalIdentity(
            resolver: ContentResolver,
            uri: Uri,
        ): CanonicalFileIdentity? {
            if (uri.scheme == ContentResolver.SCHEME_FILE) return identityFromFileUri(uri)
            if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null
            if (DocumentsContract.isDocumentUri(context, uri) && uri.authority == "com.android.externalstorage.documents") {
                val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
                val parsed = MediaDeduplicator.externalFolder(uri.authority, docId) ?: return null
                val fileName = parsed.relativePath.substringAfterLast('/')
                if (fileName.isEmpty()) return null
                val dir = parsed.relativePath.substringBeforeLast('/', "")
                return CanonicalFileIdentity(parsed.bucketKey, dir, fileName)
            }
            if (uri.authority == MediaStore.AUTHORITY) {
                val volume = runCatching { MediaStore.getVolumeName(uri) }.getOrNull() ?: return null
                return runCatching {
                    resolver
                        .query(
                            uri,
                            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH),
                            null,
                            null,
                            null,
                        )?.use { rows ->
                            if (!rows.moveToFirst() || rows.isNull(0) || rows.isNull(1)) return@use null
                            val name = rows.getString(0) ?: return@use null
                            val dir = rows.getString(1) ?: return@use null
                            MediaDeduplicator.identity(volume, dir, name)
                        }
                }.getOrNull()
            }
            return resolveIdentityFromFd(resolver, uri)
        }

        private fun resolveIdentityFromFd(
            resolver: ContentResolver,
            uri: Uri,
        ): CanonicalFileIdentity? =
            runCatching {
                resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    val link = Os.readlink("/proc/self/fd/${pfd.fd}")
                    identityFromFilePath(link)
                }
            }.getOrNull()

        private fun identityFromFileUri(uri: Uri): CanonicalFileIdentity? =
            uri.path?.let(::identityFromFilePath)

        private fun identityFromFilePath(rawPath: String): CanonicalFileIdentity? {
            val path = runCatching { File(rawPath).canonicalPath }.getOrDefault(rawPath)
            val roots = mountedVolumeRoots()
            for ((volumeId, rootDir) in roots) {
                val prefix = runCatching { rootDir.canonicalPath }.getOrDefault(rootDir.path).trimEnd('/') + "/"
                if (!path.startsWith(prefix)) continue
                val relative = path.removePrefix(prefix).trim('/')
                val fileName = relative.substringAfterLast('/')
                if (fileName.isEmpty()) return null
                val dir = relative.substringBeforeLast('/', "")
                return CanonicalFileIdentity(volumeId, dir, fileName)
            }
            return null
        }

        private fun mountedVolumeRoots(): List<Pair<String, File>> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val manager = context.getSystemService(StorageManager::class.java)
                if (manager != null) {
                    return manager.storageVolumes.mapNotNull { volume ->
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
            @Suppress("DEPRECATION") // API 29 没有 StorageVolume.directory。
            val primary = Environment.getExternalStorageDirectory()
            return if (primary != null && primary.isDirectory) listOf("primary" to primary) else emptyList()
        }

        private fun fileNode(uri: String): FileNode? =
            try {
                context.contentResolver.openFileDescriptor(uri.toUri(), "r")?.use { fd ->
                    val stat = Os.fstat(fd.fileDescriptor)
                    if (stat.st_ino != 0L && OsConstants.S_ISREG(stat.st_mode)) FileNode(stat.st_dev, stat.st_ino) else null
                }
            } catch (_: IOException) {
                null
            } catch (_: ErrnoException) {
                null
            } catch (_: SecurityException) {
                null
            }
    }

/**
 * 在打开视频时重新读取大小与修改时间，兼容文档的毫秒时间与系统媒体库的整秒时间。
 *
 * @param uri 扫描时定位到的视频地址。
 * @return 当前签名，提供方查无此文件时为空。
 */
internal fun ContentResolver.currentSignature(uri: Uri): ContentSignature? {
    val document = DocumentsContract.isTreeUri(uri)
    if (!document) {
        // 同路径覆盖后 MediaStore 的行可能尚未重扫。普通文件直接读取当前节点。
        try {
            openFileDescriptor(uri, "r")?.use {
                val stat = Os.fstat(it.fileDescriptor)
                if (OsConstants.S_ISREG(stat.st_mode)) {
                    return ContentSignature(
                        stat.st_size,
                        stat.st_mtim.tv_sec * MILLIS_PER_SECOND + stat.st_mtim.tv_nsec / NANOS_PER_MILLISECOND,
                    )
                }
            }
        } catch (_: FileNotFoundException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
    }
    val columns =
        if (document) {
            arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        } else {
            arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
        }
    return query(uri, columns, null, null, null)?.use { rows ->
        if (!rows.moveToFirst()) return@use null
        val size = if (rows.isNull(0)) -1 else rows.getLong(0)
        val modified = rows.getLong(1) * (if (document) 1 else 1000)
        ContentSignature(size, modified)
    }
}
