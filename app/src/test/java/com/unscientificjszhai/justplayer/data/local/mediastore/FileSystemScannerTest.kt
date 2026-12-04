package com.unscientificjszhai.justplayer.data.local.mediastore

import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 验证文件系统扫描器的目录遍历、`.nomedia` 剪枝及系统受限目录跳过逻辑。 */
class FileSystemScannerTest {
    @get:Rule
    val temp = TemporaryFolder()

    /** 创建包含视频、空目录、`.nomedia` 子树与 `Android/data` 的目录树，扫描后确认 `.nomedia` 内部及受限目录被跳过，普通空目录被记录。 */
    @Test
    fun scanVolume_respectsNomediaSkipsAndroidDataAndCollectsEmptyDirectories() =
        runTest {
            val root = temp.root
            File(root, "Movies/Sub").mkdirs()
            File(root, "Movies/clip.mp4").writeText("v")
            File(root, "EmptyDir").mkdirs()
            File(root, "HiddenDir/Nested").mkdirs()
            File(root, "HiddenDir/.nomedia").createNewFile()
            File(root, "HiddenDir/secret.mp4").writeText("s")
            File(root, "HiddenDir/Nested/deep.mkv").writeText("d")
            File(root, "Android/data/pkg").mkdirs()
            File(root, "Android/data/pkg/ignored.mp4").writeText("a")
            File(root, "Android/obb/pkg").mkdirs()
            File(root, "Android/obb/pkg/ignored.mp4").writeText("o")

            val result = FileSystemScanner { "file://${it.absolutePath}" }.scanVolume("primary", root, collectVideos = true)

            assertEquals(listOf("clip.mp4"), result.videos.map { it.video.displayName })
            assertTrue(LocalFolderId("primary", "EmptyDir") in result.discoveredFolders)
            assertTrue(LocalFolderId("primary", "Movies/Sub") in result.discoveredFolders)
            assertTrue(LocalFolderId("primary", "HiddenDir") in result.nomediaFolders)
            assertFalse(LocalFolderId("primary", "HiddenDir/Nested") in result.discoveredFolders)
            assertFalse(LocalFolderId("primary", "Android/data") in result.discoveredFolders)
            assertFalse(LocalFolderId("primary", "Android/obb") in result.discoveredFolders)
        }
}
