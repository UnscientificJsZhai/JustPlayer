package com.unscientificjszhai.justplayer.data.local.mediastore

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 在 Android 文档 URI 与游标上验证单个子目录失效时的扫描结果。 */
class SafDirectoryScannerTest {
    /** 在扫描后同路径覆盖和删除文档，打开时的查询分别返回替换后的签名和缺失。 */
    @Test
    fun openReadsChangedDocumentWithoutRescanningTree() =
        runBlocking {
            val authority = "fixture.documents"
            val provider = TreeProvider()
            provider.attachInfo(
                InstrumentationRegistry.getInstrumentation().targetContext,
                ProviderInfo().apply { this.authority = authority },
            )
            val resolver = ContentResolver.wrap(provider)
            val tree = DocumentsContract.buildTreeDocumentUri(authority, "root")
            val grant = AuthorizedDirectory(tree.toString(), "root", "root", 0)
            val indexed =
                SafDirectoryScanner(resolver)
                    .scanGranted(listOf(grant))
                    .videos
                    .first()
                    .video
            val uri = Uri.parse(indexed.playbackUri)
            assertEquals(ContentSignature(20, 30), indexed.signature)
            provider.firstSignature = ContentSignature(70, 90)
            assertEquals(provider.firstSignature, resolver.currentSignature(uri))
            provider.firstSignature = null
            assertNull(resolver.currentSignature(uri))
        }

    /** 枚举同时含有已撤权目录与可读目录的树，仍列出根和兄弟目录中的视频，另一个失效根被排除。 */
    @Test
    fun unreadableSubtree_keepsRootAndReadableSiblings() =
        runBlocking {
            val provider = TreeProvider()
            val authority = "fixture.documents"
            provider.attachInfo(
                InstrumentationRegistry.getInstrumentation().targetContext,
                ProviderInfo().apply {
                    this.authority =
                        authority
                },
            )
            val scanner = SafDirectoryScanner(ContentResolver.wrap(provider))
            val grants =
                listOf("root", "missing").map {
                    AuthorizedDirectory(DocumentsContract.buildTreeDocumentUri(authority, it).toString(), it, it, 0)
                }
            val result = scanner.scanGranted(grants)
            assertEquals(listOf("root"), result.roots.values.toList())
            assertEquals(
                mapOf("first.mp4" to "", "second.mp4" to "ok"),
                result.videos.associate {
                    it.video.displayName to
                        it.folder.relativePath
                },
            )
            assertTrue(LocalFolderId(treeUriFor("root"), "private") in result.nomediaFolders)
            assertTrue(LocalFolderId(treeUriFor("root"), "private/nested") !in result.discoveredFolders)
        }

    private fun treeUriFor(root: String): String = DocumentsContract.buildTreeDocumentUri("fixture.documents", root).toString()

    /** 提供可读子树、权限拒绝和已消失的根，用于执行真实 ContentResolver 查询。 */
    private class TreeProvider : ContentProvider() {
        var firstSignature: ContentSignature? = ContentSignature(20, 30)

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val id = DocumentsContract.getDocumentId(uri)
            val rows = MatrixCursor(requireNotNull(projection))
            if (uri.lastPathSegment != "children") {
                if (id == "root") rows.addRow(arrayOf<Any>(id))
                if (id == "first") firstSignature?.let { rows.addRow(arrayOf(it.sizeBytes, it.lastModifiedEpochMs)) }
                return rows
            }
            when (id) {
                "root" -> {
                    rows.addRow(arrayOf<Any>("first", "first.mp4", "video/mp4", 20, 30))
                    rows.addRow(arrayOf<Any>("blocked", "blocked", Document.MIME_TYPE_DIR, 0, 0))
                    rows.addRow(arrayOf<Any>("ok", "ok", Document.MIME_TYPE_DIR, 0, 0))
                    rows.addRow(arrayOf<Any>("private", "private", Document.MIME_TYPE_DIR, 0, 0))
                }

                "blocked" -> {
                    throw SecurityException("子目录权限已撤销")
                }

                "ok" -> {
                    rows.addRow(arrayOf<Any>("second", "second.mp4", "video/mp4", 10, 40))
                }

                "private" -> {
                    rows.addRow(arrayOf<Any>("secret", "secret.mp4", "video/mp4", 10, 40))
                    rows.addRow(arrayOf<Any>("nomedia", ".nomedia", "application/octet-stream", 0, 0))
                    rows.addRow(arrayOf<Any>("nested", "nested", Document.MIME_TYPE_DIR, 0, 0))
                }

                "nested" -> {
                    rows.addRow(arrayOf<Any>("deep", "deep.mp4", "video/mp4", 10, 40))
                }
            }
            return rows
        }

        override fun getType(uri: Uri): String? = null

        override fun insert(
            uri: Uri,
            values: ContentValues?,
        ): Uri = throw UnsupportedOperationException()

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = throw UnsupportedOperationException()

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = throw UnsupportedOperationException()
    }
}
