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
         * 持久保留文档树的读权限并保存目录元数据。
         *
         * @param treeUri 文档选择器返回的树 URI。
         */
        override suspend fun add(treeUri: String) {
            val tree = treeUri.toUri()
            require(DocumentsContract.isTreeUri(tree))
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            changes.withLock {
                withContext(dispatcher + NonCancellable) {
                    val previouslyHeld = resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
                    resolver.takePersistableUriPermission(tree, flags)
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
                        if (!saved && !previouslyHeld) resolver.releasePersistableUriPermission(tree, flags)
                    }
                }
            }
        }

        /**
         * 移除授权目录记录并释放相应持久读取权限。
         *
         * @param treeUri 待移除目录的树 URI。
         */
        override suspend fun remove(treeUri: String) {
            val tree = treeUri.toUri()
            changes.withLock {
                withContext(dispatcher + NonCancellable) {
                    if (resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }) {
                        resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    dao.delete(treeUri)
                }
            }
        }
    }
