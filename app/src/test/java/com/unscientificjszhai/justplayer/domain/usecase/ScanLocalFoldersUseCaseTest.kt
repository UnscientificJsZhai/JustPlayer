package com.unscientificjszhai.justplayer.domain.usecase

import com.unscientificjszhai.justplayer.data.local.db.AuthorizedDirectoryEntity
import com.unscientificjszhai.justplayer.data.local.mediastore.LocatedVideo
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证本地目录索引如何呈现同名目录、嵌套目录及授权的空目录。 */
class ScanLocalFoldersUseCaseTest {
    /** 扫描分属不同路径的同名目录和嵌套视频，检查首页展示区分路径，浏览时仅列出当前层级的子目录和视频。 */
    @Test
    fun sameNames_includePathAndOnlyExposeImmediateChildrenInBrowser() {
        val first = video("Movies/DemoFolder", "a.mp4")
        val second = video("Download/DemoFolder", "a.mp4")
        val nested = video("Movies/DemoFolder/Clips/Short", "b.mkv")
        val library = ScanLocalFoldersUseCase.build(listOf(first, second, nested), emptyMap())
        assertEquals(3, library.homeFolders.size)
        listOf(first, second).forEach { file ->
            assertTrue(
                library.homeFolders
                    .single { it.id == file.folder }
                    .subtitle
                    .contains(file.folder.relativePath),
            )
            assertEquals(file.video, library.contents(file.folder).videos.single())
            assertEquals(file.video, library.video(file.video.mediaKey))
        }
        assertEquals(
            "Clips",
            library
                .contents(first.folder)
                .folders
                .single()
                .title,
        )
        assertEquals(
            "Short",
            library
                .contents(LocalFolderId("primary", "Movies/DemoFolder/Clips"))
                .folders
                .single()
                .title,
        )
    }

    /** 比较授权前后的空媒体库，确认授权空目录会作为首页入口保留，打开后视频列表为空。 */
    @Test
    fun emptyFolder_onlyAppearsWhenUserAuthorizedItAsAnEntrypoint() {
        val empty = LocalFolderId("primary", "Movies/Empty")
        assertTrue(ScanLocalFoldersUseCase.build(emptyList(), emptyMap()).homeFolders.isEmpty())
        val library = ScanLocalFoldersUseCase.build(emptyList(), mapOf(empty to "Empty"))
        assertEquals(empty, library.homeFolders.single().id)
        assertTrue(library.contents(empty).videos.isEmpty())
    }

    /** 授权同服务商及不同服务商的三个同名目录，验证首页和已有授权记录都能区分各来源。 */
    @Test
    fun documentRoots_showProviderAndDecodedLocationForExistingGrants() {
        val trees = listOf("content://cloud.one/tree/A%2FDemo", "content://cloud.one/tree/B%2FDemo", "content://cloud.two/tree/A%2FDemo")
        val library = ScanLocalFoldersUseCase.build(emptyList(), trees.associate { LocalFolderId(it, "") to "Demo" })
        for ((tree, location) in trees.zip(listOf("cloud.one · A/Demo", "cloud.one · B/Demo", "cloud.two · A/Demo"))) {
            val folder = library.homeFolders.single { it.id.bucketKey == tree }
            assertEquals("Demo", folder.title)
            assertTrue(folder.subtitle.contains(location))
            assertEquals(location, AuthorizedDirectoryEntity(tree, "Demo", "Demo", 0).toDomain().displayPathHint)
        }
    }

    private fun video(
        dir: String,
        name: String,
    ): LocatedVideo {
        val id = CanonicalFileIdentity("primary", dir, name)
        val media = MediaSource.LocalVideo(id.key(), name, ContentSignature(1, 2), "content://video/${id.key()}", id, null, 13)
        return LocatedVideo(media, LocalFolderId("primary", dir))
    }
}
