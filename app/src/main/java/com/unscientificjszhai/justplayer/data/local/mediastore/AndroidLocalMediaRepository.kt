package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.usecase.ScanLocalFoldersUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds

/**
 * 合并系统视频库及已授权文档树的扫描结果，生成可观察的本地目录索引。
 *
 * @param context 读取媒体库和监听存储变化的应用上下文。
 * @param directories 提供当前授权文档树的仓库。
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
        private val permissions: MediaPermissionManager,
        @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
        @ApplicationScope scope: CoroutineScope,
    ) : LocalMediaRepository {
        private val refreshGeneration = MutableStateFlow(0L)

        override val library: Flow<LocalLibrary> =
            combine(
                refreshGeneration.flatMapLatest {
                    flow {
                        emit(Unit)
                        emitAll(context.storageChanges().drop(1).debounce(300.milliseconds))
                    }
                },
                directories.directories,
            ) { _, grants -> grants }
                .mapLatest { grants ->
                    val system =
                        if (permissions.currentState() == MediaPermissionState.DENIED) {
                            emptyList()
                        } else {
                            MediaStoreScanner(context).scan()
                        }
                    val saf = SafDirectoryScanner(context.contentResolver).scan(grants)
                    val videos = MediaDeduplicator.merge(system, saf.videos, ::fileNode)
                    ScanLocalFoldersUseCase.build(videos, saf.roots)
                }.flowOn(dispatcher)
                .shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000, replayExpirationMillis = 0), replay = 1)

        /** 推进刷新计数，触发重新扫描本地媒体。 */
        override fun refresh() = refreshGeneration.update { it + 1 }

        override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? {
            val indexed = library.first().video(mediaKey) ?: return null
            return withContext(dispatcher) {
                val signature = context.contentResolver.currentSignature(indexed.playbackUri.toUri())
                signature?.let { indexed.copy(signature = it) }
            }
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
        openFileDescriptor(uri, "r")?.use {
            val stat = Os.fstat(it.fileDescriptor)
            if (OsConstants.S_ISREG(stat.st_mode)) {
                return ContentSignature(stat.st_size, stat.st_mtim.tv_sec * 1000 + stat.st_mtim.tv_nsec / 1_000_000)
            }
        }
    }
    val columns =
        if (document) {
            arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
        } else {
            arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
        }
    return query(uri, columns, null, null, null)?.use { rows ->
        if (!rows.moveToFirst()) return null
        val size = if (rows.isNull(0)) -1 else rows.getLong(0)
        val modified = rows.getLong(1) * (if (document) 1 else 1000)
        ContentSignature(size, modified)
    }
}
