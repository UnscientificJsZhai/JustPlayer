package com.unscientificjszhai.justplayer.data.thumbnail

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.util.LruCache
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.core.withOperationFailure
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LanThumbnailRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

private const val LAN_FRAME_WIDTH = 384
private const val LAN_FRAME_HEIGHT = 216

/**
 * 通过可定位的共享文件流读取视频缩略图，并优先处理可见列表项。
 *
 * @param context 访问应用缩略图缓存的上下文。
 * @param browser 打开远端文件的浏览仓库。
 * @param queue 按服务器限制并发并优先处理可见项的队列。
 * @param io 读取和解码缩略图的调度器。
 */
@Singleton
class LanVideoThumbnailLoader
    @Inject
    constructor(
        @ApplicationContext context: Context,
        private val browser: LanFileBrowserRepository,
        private val queue: LanViewportPriorityQueue,
        @param:IoDispatcher private val io: CoroutineDispatcher,
    ) : LanThumbnailRepository {
        private val directory = File(context.cacheDir, "thumbnails/lan")
        private val cache =
            object : LruCache<String, Bitmap>(12 * 1024) {
                override fun sizeOf(
                    key: String,
                    value: Bitmap,
                ) = (value.allocationByteCount / 1024).coerceAtLeast(1)
            }

        /**
         * 为共享视频加载缩略图，按可见性排队并复用缓存。
         *
         * @param serverId 视频所在的服务器标识。
         * @param file 含路径与文件签名的远程视频节点。
         * @param visible 该项是否位于当前可见区域。
         * @return 解码或缓存的缩略图，无法生成时为空。
         */
        override suspend fun load(
            serverId: String,
            file: LanRemoteNode,
            visible: Boolean,
        ): Bitmap? {
            val key = listOf(serverId, file.relativePath, file.lastModifiedEpochMs, file.sizeBytes).joinToString("\u0000")
            cache.get(key)?.let { return it }
            return queue.run(serverId, visible) {
                withContext(io) {
                    val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
                    val cached = File(directory, "$digest.webp")
                    val disk = if (cached.isFile) BitmapFactory.decodeFile(cached.path) else null
                    val bitmap = disk ?: extract(serverId, file) ?: return@withContext null
                    currentCoroutineContext().ensureActive()
                    if (disk == null) persist(cached, bitmap)
                    cache.put(key, bitmap)
                    bitmap
                }
            }
        }

        private suspend fun extract(
            serverId: String,
            file: LanRemoteNode,
        ): Bitmap? =
            withOperationFailure(
                recover = { error ->
                    RedactingLogger.w("LanThumbnail", "无法提取共享视频缩略图", error)
                    null
                },
            ) {
                val job = currentCoroutineContext()
                browser.open(serverId, file).use { remote ->
                    RemoteDataSource(remote, io) { job.ensureActive() }.use { source ->
                        MediaMetadataRetriever().use { retriever ->
                            retriever.setDataSource(source)
                            retriever.getScaledFrameAtTime(
                                -1,
                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                LAN_FRAME_WIDTH,
                                LAN_FRAME_HEIGHT,
                            )
                        }
                    }
                }
            }

        @Suppress("DEPRECATION")
        private fun persist(
            target: File,
            bitmap: Bitmap,
        ) {
            try {
                if (!directory.isDirectory && !directory.mkdirs()) return
                val temp = File.createTempFile("thumb-", ".part", directory)
                try {
                    if (temp.outputStream().use {
                        bitmap.compress(
                            Bitmap.CompressFormat.WEBP,
                            WEBP_THUMBNAIL_QUALITY,
                            it,
                        )
                    }
                    ) {
                        temp.renameTo(target)
                    }
                } finally {
                    temp.delete()
                }
            } catch (_: IOException) {
                // 缓存写满时，当前画面仍可直接展示。
            }
        }

        /**
         * 把共享文件的按偏移读取适配为 Android 媒体元数据读取器的数据源。
         *
         * @param remote 可从指定偏移打开的远程文件。
         * @param io 执行底层读取的调度器。
         * @param checkActive 读取前检查请求是否仍有效的回调。
         */
        private class RemoteDataSource(
            private val remote: RandomAccessRemoteStream,
            private val io: CoroutineDispatcher,
            private val checkActive: () -> Unit,
        ) : MediaDataSource() {
            private val blocks = mutableMapOf<Long, ByteArray>()
            private var input: InputStream? = null
            private var nextOffset = -1L
            private var remaining = 8 * 1024 * 1024

            /**
             * 向元数据读取器报告媒体长度。
             *
             * @return 远程文件长度，单位为字节。
             */
            override fun getSize(): Long = remote.totalLengthBytes

            /**
             * 读取指定区间并写入媒体读取器提供的缓冲区。
             *
             * @param pos 目标文件中的字节偏移。
             * @param buffer 接收数据的数组。
             * @param offset 写入数组的起始下标。
             * @param size 请求的最大字节数。
             * @return 实际读取字节数，到达文件末尾时为负一。
             */
            @Synchronized
            override fun readAt(
                pos: Long,
                buffer: ByteArray,
                offset: Int,
                size: Int,
            ): Int {
                if (size == 0) return 0
                val total = getSize()
                if (pos < 0 || (total in 0..pos)) return -1
                // MediaDataSource 的 JNI/Binder 回调并非应用的 IO 线程；网络短读也不能被解复用器当作文件结尾。
                return runBlocking(io) {
                    var copied = 0
                    while (copied < size) {
                        checkActive()
                        val current = pos + copied
                        if (total in 0..current) break
                        val start = current / BLOCK_BYTES * BLOCK_BYTES
                        val block = blocks[start] ?: readBlock(start).also { blocks[start] = it }
                        val within = (current - start).toInt()
                        if (within >= block.size) break
                        val count = minOf(size - copied, block.size - within)
                        block.copyInto(buffer, offset + copied, within, within + count)
                        copied += count
                    }
                    if (copied == 0) -1 else copied
                }
            }

            private fun readBlock(start: Long): ByteArray {
                if (remaining <= 0) throw IOException("已达到缩略图局部读取上限")
                if (nextOffset != start || input == null) {
                    if (start != 0L && !remote.isExactSeekSupported) throw IOException("共享文件不支持随机定位")
                    input?.close()
                    input = remote.openAt(start)
                    nextOffset = start
                }
                val total = getSize()
                val wanted = if (total >= 0) minOf(BLOCK_BYTES.toLong(), total - start).toInt() else BLOCK_BYTES
                val block = ByteArray(minOf(remaining, wanted))
                var used = 0
                while (used < block.size) {
                    checkActive()
                    val n = checkNotNull(input).read(block, used, block.size - used)
                    if (n <= 0) break
                    used += n
                    nextOffset += n
                    remaining -= n
                }
                return if (used == block.size) block else block.copyOf(used)
            }

            /** 关闭该数据源当前打开的远程输入流。 */
            @Synchronized
            override fun close() {
                val opened = input ?: return
                input = null
                runBlocking(io) { opened.close() }
            }

            /** 定义远程缩略图数据按偏移读取和缓存时的分块大小。 */
            companion object {
                private const val BLOCK_BYTES = 128 * 1024
            }
        }
    }
