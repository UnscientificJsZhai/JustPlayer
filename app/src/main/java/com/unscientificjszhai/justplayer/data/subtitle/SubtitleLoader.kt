package com.unscientificjszhai.justplayer.data.subtitle

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.system.Os
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.data.local.mediastore.MediaDeduplicator
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.ExternalSubtitle
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.MAX_EXTERNAL_SUBTITLE_BYTES
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.MissingExternalSubtitle
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.model.SubtitleScan
import com.unscientificjszhai.justplayer.domain.repository.ExternalSubtitleRepository
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LoadedExternalSubtitle
import com.unscientificjszhai.justplayer.domain.usecase.MatchExternalSubtitlesUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext

/** 兼容同包调用方的字幕体积异常别名。 */
internal typealias SubtitleTooLarge = com.unscientificjszhai.justplayer.domain.model.SubtitleTooLarge

private const val STREAM_COPY_BUFFER_BYTES = 64 * 1024

/**
 * 扫描视频同目录的外挂字幕，并将选定文件以流式 O(1) 内存转码为播放器可用的 UTF-8 字幕缓存。
 *
 * @param context 提供内容解析器、持久目录授权和缓存目录的应用上下文。
 * @param remote 列出和读取局域网字幕文件的仓库。
 * @param io 执行文件和网络读写的协程调度器。
 */
class SubtitleLoader
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val remote: LanFileBrowserRepository,
        @param:IoDispatcher private val io: CoroutineDispatcher,
    ) : ExternalSubtitleRepository {
        /**
         * 枚举当前视频所在目录的字幕并按文件名和首选语言匹配。
         *
         * @param source 用于确定目录和文件名的本地或局域网视频。
         * @param preferredLanguageTag 优先匹配的字幕语言标签。
         * @return 含排序后的候选、目录中的全部字幕及授权需求的扫描结果。
         */
        override suspend fun scan(
            source: MediaSource,
            preferredLanguageTag: String,
        ): SubtitleScan =
            withContext(io) {
                val all =
                    when (source) {
                        is MediaSource.LanVideo -> {
                            remote.list(source.serverId, source.relativePath.substringBeforeLast('/', "")).mapNotNull {
                                if (it.directory || !MatchExternalSubtitlesUseCase.supported(it.name)) return@mapNotNull null
                                ExternalSubtitle(LanMediaKey(source.serverId, it.relativePath).encode(), it.name)
                            }
                        }

                        is MediaSource.LocalVideo -> {
                            val access = localDirectory(source)
                            if (access != null) {
                                try {
                                    localChildren(access.first, access.second)
                                } catch (_: SecurityException) {
                                    return@withContext SubtitleScan(needsDirectoryPermission = true)
                                }
                            } else {
                                localFileChildren(source) ?: return@withContext SubtitleScan(needsDirectoryPermission = true)
                            }
                        }
                    }
                SubtitleScan(MatchExternalSubtitlesUseCase.match(source.displayName, all, preferredLanguageTag), all)
            }

        /**
         * 从持久读取授权中找到本地视频的父目录，优先使用来源记录的目录，否则按卷和相对路径匹配。
         *
         * @param source 需要扫描同目录字幕的本地视频。
         * @return 已授权的文档树 URI 与父文档 ID，无法匹配时为 null。
         */
        private fun localDirectory(source: MediaSource.LocalVideo): Pair<Uri, String>? {
            val trees =
                context.contentResolver.persistedUriPermissions
                    .filter {
                        it.isReadPermission && DocumentsContract.isTreeUri(it.uri)
                    }.map { it.uri }
            val supplied = trees.firstOrNull { it.toString() == source.safParentTreeUri }
            if (supplied != null && source.safParentDocumentId != null) return supplied to source.safParentDocumentId
            val identity = source.canonicalIdentity ?: return null
            val parent = identity.normalizedRelativeDir
            val selected =
                trees
                    .mapNotNull { tree ->
                        val rootId = DocumentsContract.getTreeDocumentId(tree)
                        val folder = MediaDeduplicator.externalFolder(tree.authority, rootId) ?: return@mapNotNull null
                        val path = folder.relativePath
                        if (folder.bucketKey != identity.normalizedVolumeId ||
                            !(path.isEmpty() || path == parent || parent.startsWith("$path/"))
                        ) {
                            return@mapNotNull null
                        }
                        Triple(tree, rootId.substringBefore(':'), path)
                    }.maxByOrNull { it.third.length } ?: return null
            return selected.first to "${selected.second}:$parent"
        }

        private fun localFileChildren(source: MediaSource.LocalVideo): List<ExternalSubtitle>? {
            val playback = source.playbackUri.toUri()
            val dir = resolveLocalParentDir(source, playback)?.takeIf { it.isDirectory && canListPhysicalDirectory(it) }
                ?: return null
            val files =
                try {
                    dir.listFiles()
                } catch (_: SecurityException) {
                    null
                } ?: return null
            return files.mapNotNull { file ->
                if (!file.isFile || !MatchExternalSubtitlesUseCase.supported(file.name)) return@mapNotNull null
                ExternalSubtitle(Uri.fromFile(file).toString(), file.name)
            }
        }

        private fun canListPhysicalDirectory(dir: File): Boolean =
            isAppPrivateDirectory(dir) || if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }

        private fun isAppPrivateDirectory(dir: File): Boolean {
            val target = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            val privateRoots =
                listOfNotNull(context.filesDir, context.cacheDir, context.externalCacheDir) +
                    context.getExternalFilesDirs(null).filterNotNull()
            return privateRoots.any { root ->
                val rootPath = runCatching { root.canonicalPath }.getOrDefault(root.absolutePath)
                target == rootPath || target.startsWith("$rootPath/")
            }
        }

        private fun resolveLocalParentDir(
            source: MediaSource.LocalVideo,
            playback: Uri,
        ): File? {
            if (playback.scheme == ContentResolver.SCHEME_FILE) {
                return playback.path?.let(::File)?.parentFile
            }
            val identity = source.canonicalIdentity
            if (identity != null) {
                val root = resolveVolumeRoot(identity.normalizedVolumeId)
                if (root != null) {
                    val rel = identity.normalizedRelativeDir
                    return if (rel.isEmpty()) root else File(root, rel)
                }
            }
            if (playback.scheme == ContentResolver.SCHEME_CONTENT) {
                val link =
                    runCatching {
                        context.contentResolver.openFileDescriptor(playback, "r")?.use { pfd ->
                            Os.readlink("/proc/self/fd/${pfd.fd}")
                        }
                    }.getOrNull()
                if (!link.isNullOrBlank()) {
                    val normalized =
                        if (link.startsWith("/mnt/user/")) {
                            "/storage/" + link.substringAfter("/mnt/user/").substringAfter('/', "")
                        } else {
                            link
                        }
                    return File(normalized).parentFile
                }
            }
            return null
        }

        private fun resolveVolumeRoot(volumeId: String): File? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val manager = context.getSystemService(StorageManager::class.java)
                val matched =
                    manager?.storageVolumes?.firstOrNull { volume ->
                        val id =
                            if (volume.isPrimary) {
                                "primary"
                            } else {
                                volume.mediaStoreVolumeName?.let(MediaDeduplicator::volumeId)
                            }
                        id == volumeId
                    }?.directory
                if (matched != null) return matched
            }
            if (volumeId == "primary") {
                @Suppress("DEPRECATION") // API 29 或 StorageManager 不可用时回退主外部存储根目录。
                return Environment.getExternalStorageDirectory()
            }
            return null
        }

        private suspend fun localChildren(
            tree: Uri,
            parentId: String,
        ): List<ExternalSubtitle> {
            val resolver = context.contentResolver
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
            val children = mutableListOf<ExternalSubtitle>()
            val cursor = resolver.query(uri, columns, null, null, null) ?: throw IOException("系统目录提供方未返回字幕列表")
            cursor.use { rows ->
                while (rows.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val name = rows.getString(1) ?: continue
                    if (rows.getString(2) != Document.MIME_TYPE_DIR && MatchExternalSubtitlesUseCase.supported(name)) {
                        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, rows.getString(0))
                        children += ExternalSubtitle(doc.toString(), name)
                    }
                }
            }
            return children
        }

        /**
         * 读取指定字幕，校验格式并将 UTF-8 文本以流式恒定内存按内容摘要写入应用缓存，同时保留原始文件名。
         *
         * @param key 本地字幕的 content/file URI 或编码后的局域网文件键。
         * @param displayName 内容提供者未返回文件名时使用的备用名称。
         * @param encoding UTF-8 解码失败时尝试的后备字符集。
         * @return 包含缓存文件与原始文件名的已加载字幕。
         */
        override suspend fun load(
            key: String,
            displayName: String?,
            encoding: String,
        ): LoadedExternalSubtitle =
            withContext(io) {
                val loading = currentCoroutineContext()
                val cache = File(context.cacheDir, "subtitles")
                if (!cache.isDirectory && !cache.mkdirs()) throw IOException("无法打开字幕缓存")
                val lanKey = LanMediaKey.parse(key)
                if (lanKey != null) {
                    loadLanSubtitle(lanKey, encoding, cache, loading)
                } else {
                    loadLocalSubtitle(key, displayName, encoding, cache, loading)
                }
            }

        private suspend fun loadLanSubtitle(
            lanKey: LanMediaKey,
            encoding: String,
            cache: File,
            loading: CoroutineContext,
        ): LoadedExternalSubtitle {
            val parent = lanKey.relativePath.substringBeforeLast('/', "")
            val file =
                remote.list(lanKey.serverId, parent).firstOrNull { !it.directory && it.relativePath == lanKey.relativePath }
                    ?: throw MissingExternalSubtitle()
            if (file.sizeBytes > MAX_EXTERNAL_SUBTITLE_BYTES) throw SubtitleTooLarge()
            val extension = file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val target =
                remote.open(lanKey.serverId, file).use { stream ->
                    withContext(io) {
                        transcodeLanStream(stream, extension, encoding, cache, loading)
                    }
                }
            return LoadedExternalSubtitle(file = target, displayName = file.name)
        }

        private fun transcodeLanStream(
            stream: RandomAccessRemoteStream,
            extension: String,
            encoding: String,
            cache: File,
            loading: CoroutineContext,
        ): File {
            if (stream.isExactSeekSupported) {
                return SubtitleEncodingConverter.transcodeToUtf8File(
                    streamOpener = { stream.openAt(0L) },
                    extension = extension,
                    fallbackEncoding = encoding,
                    cacheDir = cache,
                    maxInputBytes = MAX_EXTERNAL_SUBTITLE_BYTES,
                    checkCancelled = { loading.ensureActive() },
                )
            }
            val rawTmp = File.createTempFile("subtitle-raw-", ".tmp", cache)
            try {
                stream.openAt(0L).use { input -> copyBoundedToFile(input, rawTmp, loading) }
                return SubtitleEncodingConverter.transcodeToUtf8File(
                    streamOpener = { rawTmp.inputStream() },
                    extension = extension,
                    fallbackEncoding = encoding,
                    cacheDir = cache,
                    maxInputBytes = MAX_EXTERNAL_SUBTITLE_BYTES,
                    checkCancelled = { loading.ensureActive() },
                )
            } finally {
                rawTmp.delete()
            }
        }

        private fun loadLocalSubtitle(
            key: String,
            displayName: String?,
            encoding: String,
            cache: File,
            loading: CoroutineContext,
        ): LoadedExternalSubtitle {
            val uri = key.toUri()
            return when (uri.scheme) {
                ContentResolver.SCHEME_FILE -> loadFileSubtitle(uri, displayName, encoding, cache, loading)
                ContentResolver.SCHEME_CONTENT -> loadContentSubtitle(uri, displayName, encoding, cache, loading)
                else -> throw IllegalArgumentException("所选字幕来源无效")
            }
        }

        private fun loadFileSubtitle(
            uri: Uri,
            displayName: String?,
            encoding: String,
            cache: File,
            loading: CoroutineContext,
        ): LoadedExternalSubtitle {
            val file = uri.path?.let(::File)?.takeIf(File::isFile) ?: throw MissingExternalSubtitle()
            if (file.length() > MAX_EXTERNAL_SUBTITLE_BYTES) throw SubtitleTooLarge()
            val name = file.name.takeIf(String::isNotBlank) ?: displayName ?: "subtitle"
            val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val target =
                SubtitleEncodingConverter.transcodeToUtf8File(
                    streamOpener = { file.inputStream() },
                    extension = extension,
                    fallbackEncoding = encoding,
                    cacheDir = cache,
                    maxInputBytes = MAX_EXTERNAL_SUBTITLE_BYTES,
                    checkCancelled = { loading.ensureActive() },
                )
            return LoadedExternalSubtitle(file = target, displayName = name)
        }

        private fun loadContentSubtitle(
            uri: Uri,
            displayName: String?,
            encoding: String,
            cache: File,
            loading: CoroutineContext,
        ): LoadedExternalSubtitle {
            val (queriedName, queriedSize) = querySubtitleMetadata(uri)
            if (queriedSize != null && queriedSize > MAX_EXTERNAL_SUBTITLE_BYTES) throw SubtitleTooLarge()
            val actualName = queriedName ?: displayName ?: throw IOException("无法识别所选字幕的文件名")
            val extension = actualName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val target =
                SubtitleEncodingConverter.transcodeToUtf8File(
                    streamOpener = { openContentSubtitleStream(uri) },
                    extension = extension,
                    fallbackEncoding = encoding,
                    cacheDir = cache,
                    maxInputBytes = MAX_EXTERNAL_SUBTITLE_BYTES,
                    checkCancelled = { loading.ensureActive() },
                )
            return LoadedExternalSubtitle(file = target, displayName = actualName)
        }

        private fun openContentSubtitleStream(uri: Uri): InputStream =
            context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException("无法打开字幕")

        private fun querySubtitleMetadata(uri: Uri): Pair<String?, Long?> =
            context.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { rows ->
                    if (!rows.moveToFirst()) throw MissingExternalSubtitle()
                    val name = if (rows.isNull(0)) null else rows.getString(0)
                    val size = if (rows.isNull(1)) null else rows.getLong(1)
                    name to size
                } ?: (null to null)

        private fun copyBoundedToFile(
            input: InputStream,
            target: File,
            loading: CoroutineContext,
        ) {
            val buffer = ByteArray(STREAM_COPY_BUFFER_BYTES)
            var total = 0L
            FileOutputStream(target).use { fos ->
                var done = false
                while (!done) {
                    loading.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) {
                        done = true
                    } else if (count > 0) {
                        total += count.toLong()
                        if (total > MAX_EXTERNAL_SUBTITLE_BYTES) throw SubtitleTooLarge()
                        fos.write(buffer, 0, count)
                    }
                }
            }
        }
    }
