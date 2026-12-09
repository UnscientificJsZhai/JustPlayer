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
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.MissingExternalSubtitle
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Inject
import kotlin.coroutines.CoroutineContext

/** 兼容同包调用方的字幕体积异常别名。 */
internal typealias SubtitleTooLarge = com.unscientificjszhai.justplayer.domain.model.SubtitleTooLarge

/**
 * 扫描视频同目录的外挂字幕，并将选定文件转码为播放器可用的字幕缓存。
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

        private fun canListPhysicalDirectory(dir: File): Boolean {
            if (isAppPrivateDirectory(dir)) return true
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Environment.isExternalStorageManager()
            } else {
                context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
            }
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
         * 读取指定字幕，校验格式并将 UTF-8 文本按内容摘要写入应用缓存，同时保留原始文件名。
         *
         * @param key 本地字幕的 content URI 或编码后的局域网文件键。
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
                val lanKey = LanMediaKey.parse(key)
                val (name, bytes) =
                    if (lanKey != null) {
                        val parent = lanKey.relativePath.substringBeforeLast('/', "")
                        val file =
                            remote.list(lanKey.serverId, parent).firstOrNull { !it.directory && it.relativePath == lanKey.relativePath }
                                ?: throw MissingExternalSubtitle()
                        if (file.sizeBytes > MAX_BYTES) throw SubtitleTooLarge()
                        remote.open(lanKey.serverId, file).use { stream -> file.name to stream.openAt(0).use { it.readBounded(loading) } }
                    } else {
                        readLocalSubtitle(key, displayName, loading)
                    }
                val extension = name.substringAfterLast('.', "").lowercase()
                val text = SubtitleEncodingConverter.decode(bytes, extension, encoding).toByteArray()
                val cache = File(context.cacheDir, "subtitles")
                if (!cache.isDirectory && !cache.mkdirs()) throw IOException("无法打开字幕缓存")
                val hash = MessageDigest.getInstance("SHA-256").digest(text).joinToString("") { "%02x".format(it) }
                val target = File(cache, "$hash.$extension")
                if (!target.exists()) {
                    val tmp = File.createTempFile("subtitle", ".tmp", cache)
                    try {
                        tmp.writeBytes(text)
                        if (!tmp.renameTo(target) && !target.exists()) throw IOException("无法写入字幕缓存")
                    } finally {
                        tmp.delete()
                    }
                }
                LoadedExternalSubtitle(file = target, displayName = name)
            }

        private fun readLocalSubtitle(key: String, displayName: String?, loading: CoroutineContext): Pair<String, ByteArray> {
            val uri = key.toUri()
            return when (uri.scheme) {
                ContentResolver.SCHEME_FILE -> {
                    val file = uri.path?.let(::File)?.takeIf(File::isFile) ?: throw MissingExternalSubtitle()
                    val bytes = file.inputStream().use { it.readBounded(loading) }
                    (file.name.takeIf(String::isNotBlank) ?: displayName ?: "subtitle") to bytes
                }

                ContentResolver.SCHEME_CONTENT -> readContentSubtitle(uri, displayName, loading)

                else -> {
                    throw IllegalArgumentException("所选字幕来源无效")
                }
            }
        }

        private fun readContentSubtitle(uri: Uri, displayName: String?, loading: CoroutineContext): Pair<String, ByteArray> {
            val resolver = context.contentResolver
            val actualName = querySubtitleName(uri) ?: displayName ?: throw IOException("无法识别所选字幕的文件名")
            val bytes =
                resolver.openInputStream(uri)?.use { it.readBounded(loading) } ?: throw FileNotFoundException("无法打开字幕")
            return actualName to bytes
        }

        private fun querySubtitleName(uri: Uri): String? =
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { rows ->
                if (!rows.moveToFirst()) throw MissingExternalSubtitle()
                rows.getString(0)
            }

        private fun InputStream.readBounded(loading: CoroutineContext): ByteArray {
            val buffer = ByteArray(32 * 1024)
            val data = ByteArrayOutputStream()
            while (true) {
                loading.ensureActive()
                val count = read(buffer)
                if (count < 0) return data.toByteArray()
                if (data.size() + count > MAX_BYTES) throw SubtitleTooLarge()
                data.write(buffer, 0, count)
            }
        }

        /** 定义单个外挂字幕允许读取的最大字节数。 */
        companion object {
            private const val MAX_BYTES = 16 * 1024 * 1024
        }
    }
