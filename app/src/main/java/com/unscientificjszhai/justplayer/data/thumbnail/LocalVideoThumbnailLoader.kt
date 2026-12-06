package com.unscientificjszhai.justplayer.data.thumbnail

import android.app.ActivityManager
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.CancellationSignal
import android.util.LruCache
import android.util.Size
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

internal const val WEBP_THUMBNAIL_QUALITY = 80

/**
 * 按媒体标识与文件签名缓存本地视频缩略图。
 *
 * @param context 可读取视频 URI 的应用上下文。
 * @param io 执行缩略图读取的 I/O 调度器。
 */
@Singleton
class LocalVideoThumbnailLoader
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        @param:IoDispatcher private val io: CoroutineDispatcher,
    ) : LocalThumbnailRepository {
        private val limit = (context.getSystemService<ActivityManager>()?.memoryClass ?: 128) * 1024 / 16
        private val memory =
            object : LruCache<String, Bitmap>(limit) {
                override fun sizeOf(
                    key: String,
                    value: Bitmap,
                ): Int = (value.allocationByteCount / 1024).coerceAtLeast(1)
            }
        private val directory = File(context.cacheDir, "thumbnails/local")
        private val size = Size(384, 216)
        private val retrieverSemaphore = Semaphore(2)

        /**
         * 读取并缓存指定视频的缩略图。
         *
         * @param mediaKey 视频的稳定标识。
         * @param playbackUri 可读取视频的 URI。
         * @param lastModified 文件最后修改时间，参与缓存失效。
         * @param sizeBytes 文件大小，参与缓存失效。
         * @return 可显示的缩略图，无法获取时为空。
         */
        override suspend fun load(
            mediaKey: String,
            playbackUri: String,
            lastModified: Long,
            sizeBytes: Long,
        ): Bitmap? =
            withContext(io) {
                val key = "$mediaKey\u0000$lastModified\u0000$sizeBytes"
                memory.get(key)?.let { return@withContext it }
                val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
                val file = File(directory, digest.joinToString("") { "%02x".format(it) } + ".webp")
                val cached = if (file.exists()) BitmapFactory.decodeFile(file.path) else null
                val bitmap = cached ?: extract(playbackUri.toUri()) ?: return@withContext null
                currentCoroutineContext().ensureActive()
                memory.put(key, bitmap)
                if (cached == null) writeCache(file, bitmap)
                bitmap
            }

        private suspend fun extract(uri: Uri): Bitmap? {
            val thumbnail =
                suspendCancellableCoroutine { continuation ->
                    val signal = CancellationSignal()
                    continuation.invokeOnCancellation { signal.cancel() }
                    val loaded =
                        try {
                            if (uri.scheme == ContentResolver.SCHEME_FILE) {
                                val file = uri.path?.let(::File)
                                if (file != null && file.isFile) {
                                    ThumbnailUtils.createVideoThumbnail(file, size, signal)
                                } else {
                                    null
                                }
                            } else {
                                context.contentResolver.loadThumbnail(uri, size, signal)
                            }
                        } catch (_: IOException) {
                            null
                        } catch (_: RuntimeException) {
                            null
                        }
                    if (continuation.isActive) continuation.resume(loaded)
                }
            if (thumbnail != null) return thumbnail
            currentCoroutineContext().ensureActive()
            return retrieverSemaphore.withPermit {
                currentCoroutineContext().ensureActive()
                try {
                    MediaMetadataRetriever().use {
                        it.setDataSource(context, uri)
                        it.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, size.width, size.height)
                    }
                } catch (_: IOException) {
                    null
                } catch (_: RuntimeException) {
                    null
                }
            }
        }

        @Suppress("DEPRECATION")
        private fun writeCache(
            file: File,
            bitmap: Bitmap,
        ) {
            try {
                directory.mkdirs()
                val tmp = File.createTempFile("thumbnail-", ".part", directory)
                try {
                    if (tmp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.WEBP, WEBP_THUMBNAIL_QUALITY, it) }) {
                        tmp.renameTo(file)
                    }
                } finally {
                    tmp.delete()
                }
            } catch (_: IOException) {
                // 缓存空间不足时仍可显示本次提取的画面。
            }
        }
    }
