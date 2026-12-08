package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.data.local.db.AuthorizedDirectoryDao
import com.unscientificjszhai.justplayer.data.local.db.AuthorizedDirectoryEntity
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 协调 SAF 持久读取权限和本地数据库中的目录记录。
 *
 * @param context 用于获取及释放 URI 授权的应用上下文。
 * @param dao 持久化授权目录元数据的 DAO。
 * @param dispatcher 执行文档查询和授权变更的调度器。
 */
@Singleton
class PersistedDirectoryRepository
    @Inject
    constructor(
        @ApplicationContext context: Context,
        private val dao: AuthorizedDirectoryDao,
        @param:IoDispatcher private val dispatcher: CoroutineDispatcher,
    ) : AuthorizedDirectoryRepository {
        private val resolver = context.contentResolver
        private val changes = Mutex()

        override val directories: Flow<List<AuthorizedDirectory>> =
            dao.observe().map { rows ->
                rows.map(
                    AuthorizedDirectoryEntity::toDomain,
                )
            }

        /**
         * 持久保留文档树的读写权限（提供方仅支持只读时回退读权限）并保存目录元数据。
         *
         * @param treeUri 文档选择器返回的树 URI。
         */
        override suspend fun add(treeUri: String) {
            val tree = treeUri.toUri()
            require(DocumentsContract.isTreeUri(tree))
            val readFlag = Intent.FLAG_GRANT_READ_URI_PERMISSION
            val writeFlag = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            changes.withLock {
                withContext(dispatcher + NonCancellable) {
                    val existing = resolver.persistedUriPermissions.firstOrNull { it.uri == tree }
                    val previouslyRead = existing?.isReadPermission == true
                    val previouslyWrite = existing?.isWritePermission == true
                    val acquiredWrite =
                        try {
                            resolver.takePersistableUriPermission(tree, readFlag or writeFlag)
                            true
                        } catch (_: SecurityException) {
                            resolver.takePersistableUriPermission(tree, readFlag)
                            false
                        }
                    var saved = false
                    try {
                        val id = DocumentsContract.getTreeDocumentId(tree)
                        val root = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        val label =
                            resolver.query(root, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                                if (it.moveToFirst()) it.getString(0) else null
                            } ?: throw IllegalArgumentException("无法读取所选目录")
                        val path = MediaDeduplicator.externalFolder(tree.authority, id)?.relativePath ?: label
                        dao.insert(AuthorizedDirectoryEntity(treeUri, label, path.ifEmpty { label }, System.currentTimeMillis()))
                        saved = true
                    } finally {
                        if (!saved) {
                            var rollbackFlags = 0
                            if (!previouslyRead) rollbackFlags = rollbackFlags or readFlag
                            if (acquiredWrite && !previouslyWrite) rollbackFlags = rollbackFlags or writeFlag
                            if (rollbackFlags != 0) {
                                runCatching { resolver.releasePersistableUriPermission(tree, rollbackFlags) }
                            }
                        }
                    }
                }
            }
        }

        /**
         * 移除授权目录记录并释放相应持久读写权限。
         *
         * @param treeUri 待移除目录的树 URI。
         */
        override suspend fun remove(treeUri: String) {
            val tree = treeUri.toUri()
            changes.withLock {
                withContext(dispatcher + NonCancellable) {
                    val held = resolver.persistedUriPermissions.firstOrNull { it.uri == tree }
                    var releaseFlags = 0
                    if (held?.isReadPermission == true) releaseFlags = releaseFlags or Intent.FLAG_GRANT_READ_URI_PERMISSION
                    if (held?.isWritePermission == true) releaseFlags = releaseFlags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    if (releaseFlags != 0) {
                        runCatching { resolver.releasePersistableUriPermission(tree, releaseFlags) }
                    }
                    dao.delete(treeUri)
                }
            }
        }
    }
