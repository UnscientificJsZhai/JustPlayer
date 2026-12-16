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
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 在内存假文档提供方上验证 [SafDirectoryScanner] 对失效根目录、撤权子目录与 `.nomedia` 目录的处理。 */
@RunWith(AndroidJUnit4::class)
class SafDirectoryScannerTest {
    /** 扫描同时包含有效根与不存在根的授权列表，确认失效根被排除而有效根保留。 */
    @Test
    fun scanGranted_missingRootDocument_excludesRootFromResults() =
        runTest {
            val scanner =
                scannerWith(
                    existingRoots = setOf("root"),
                    childrenByParent = mapOf("root" to listOf(videoRow("first", "first.mp4"))),
                )
            val grants = listOf(directoryGrant("root"), directoryGrant("missing"))

            val result = scanner.scanGranted(grants)

            assertEquals(listOf("root"), result.roots.values.toList())
        }

    /** 枚举包含已撤权子目录与可读兄弟目录的文档树，确认撤权子树被跳过而根目录与兄弟目录视频正常列出。 */
    @Test
    fun scanGranted_revokedChildDirectory_skipsBlockedSubtreeAndScansReadableSiblings() =
        runTest {
            val scanner =
                scannerWith(
                    existingRoots = setOf("root"),
                    childrenByParent =
                        mapOf(
                            "root" to
                                listOf(
                                    videoRow("first", "first.mp4"),
                                    directoryRow("blocked", "blocked"),
                                    directoryRow("ok", "ok"),
                                ),
                            "ok" to listOf(videoRow("second", "second.mp4")),
                        ),
                    revokedParents = setOf("blocked"),
                )

            val result = scanner.scanGranted(listOf(directoryGrant("root")))

            assertEquals(
                mapOf("first.mp4" to "", "second.mp4" to "ok"),
                result.videos.associate { it.video.displayName to it.folder.relativePath },
            )
        }

    /** 扫描包含 `.nomedia` 文件的子目录，确认该目录被记录到 `nomediaFolders` 且内部视频与嵌套子目录均被跳过。 */
    @Test
    fun scanGranted_directoryWithNomediaFile_recordsNomediaFolderAndSkipsNestedChildren() =
        runTest {
            val scanner =
                scannerWith(
                    existingRoots = setOf("root"),
                    childrenByParent =
                        mapOf(
                            "root" to listOf(directoryRow("private", "private")),
                            "private" to
                                listOf(
                                    videoRow("secret", "secret.mp4"),
                                    FakeDocumentRow("nomedia", ".nomedia", "application/octet-stream", 0L, 0L),
                                    directoryRow("nested", "nested"),
                                ),
                            "nested" to listOf(videoRow("deep", "deep.mp4")),
                        ),
                )

            val result = scanner.scanGranted(listOf(directoryGrant("root")))

            assertTrue(result.videos.isEmpty())
            assertTrue(LocalFolderId(treeUriFor("root"), "private") in result.nomediaFolders)
            assertTrue(LocalFolderId(treeUriFor("root"), "private/nested") !in result.discoveredFolders)
        }

    private fun scannerWith(
        existingRoots: Set<String>,
        childrenByParent: Map<String, List<FakeDocumentRow>>,
        revokedParents: Set<String> = emptySet(),
    ): SafDirectoryScanner {
        val provider = FakeDocumentsProvider(existingRoots, childrenByParent, revokedParents)
        provider.attachInfo(
            InstrumentationRegistry.getInstrumentation().targetContext,
            ProviderInfo().apply { authority = AUTHORITY },
        )
        return SafDirectoryScanner(ContentResolver.wrap(provider))
    }

    private fun directoryGrant(rootId: String): AuthorizedDirectory =
        AuthorizedDirectory(treeUriFor(rootId), rootId, rootId, 0L)

    private fun treeUriFor(rootId: String): String =
        DocumentsContract.buildTreeDocumentUri(AUTHORITY, rootId).toString()

    private fun videoRow(
        id: String,
        name: String,
    ): FakeDocumentRow = FakeDocumentRow(id, name, "video/mp4", 20L, 30L)

    private fun directoryRow(
        id: String,
        name: String,
    ): FakeDocumentRow = FakeDocumentRow(id, name, Document.MIME_TYPE_DIR, 0L, 0L)

    /**
     * 描述假文档提供方返回的一条子文档记录。
     *
     * @property id 文档唯一标识。
     * @property name 文档显示名称。
     * @property mime 文档 MIME 类型。
     * @property size 文件大小，单位为字节。
     * @property modified 最后修改时间，单位为毫秒。
     */
    private data class FakeDocumentRow(
        val id: String,
        val name: String,
        val mime: String,
        val size: Long,
        val modified: Long,
    )

    /**
     * 基于内存映射模拟 SAF 文档查询，支持配置存在根目录、子项列表及撤权异常目录。
     *
     * @param existingRoots 视为存在的根目录文档 ID 集合。
     * @param childrenByParent 按父目录文档 ID 索引的子文档列表。
     * @param revokedParents 查询子项时抛出 [SecurityException] 的目录 ID 集合。
     */
    private class FakeDocumentsProvider(
        private val existingRoots: Set<String>,
        private val childrenByParent: Map<String, List<FakeDocumentRow>>,
        private val revokedParents: Set<String>,
    ) : ContentProvider() {
        override fun onCreate(): Boolean = true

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
                if (id in existingRoots) rows.addRow(arrayOf<Any>(id))
                return rows
            }
            if (id in revokedParents) throw SecurityException("子目录权限已撤销")
            childrenByParent[id].orEmpty().forEach { row ->
                rows.addRow(arrayOf<Any>(row.id, row.name, row.mime, row.size, row.modified))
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

    /** 存放假文档提供方使用的固定 authority 常量。 */
    private companion object {
        private const val AUTHORITY = "fixture.documents"
    }
}
