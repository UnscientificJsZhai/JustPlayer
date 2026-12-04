package com.unscientificjszhai.justplayer.domain.usecase

import com.unscientificjszhai.justplayer.data.local.db.AuthorizedDirectoryEntity
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocatedVideo
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证本地文件树展示、直接视频与含视频子目录计数、`showAllFolders` 及 `.nomedia` 处理。 */
class ScanLocalFoldersUseCaseTest {
    /** 构建多层目录与根目录直属视频，验证首页展开内置存储根、副标题仅统计直接视频与含视频直接子目录。 */
    @Test
    fun fileTree_countsDirectVideosAndNonEmptyDirectSubdirectoriesWithoutRollingUpDescendants() {
        val rootVideo = video("", "root.mp4")
        val moviesDirect = video("Movies", "a.mp4")
        val moviesSub1 = video("Movies/Action/2026", "b.mkv")
        val moviesSub2 = video("Movies/SciFi", "c.mp4")
        val emptySub = LocalFolderId("primary", "Movies/Empty")
        val emptyTop = LocalFolderId("primary", "EmptyTop")

        val library =
            ScanLocalFoldersUseCase.build(
                files = listOf(rootVideo, moviesDirect, moviesSub1, moviesSub2),
                authorizedRoots = emptyMap(),
                discoveredFolders = setOf(emptySub, emptyTop, LocalFolderId("primary", "Movies/Action")),
                showAllFolders = false,
            )

        assertEquals(listOf("Movies"), library.homeContents.folders.map { it.title })
        assertEquals(listOf(rootVideo.video), library.homeContents.videos)
        val moviesSummary = library.homeContents.folders.single()
        assertEquals("2 个子目录 · 1 个视频", moviesSummary.subtitle)

        val moviesContents = library.contents(LocalFolderId("primary", "Movies"))
        assertEquals(listOf("Action", "SciFi"), moviesContents.folders.map { it.title })
        assertEquals(listOf(moviesDirect.video), moviesContents.videos)
        assertEquals("1 个子目录", moviesContents.folders.first { it.title == "Action" }.subtitle)
        assertEquals("1 个视频", moviesContents.folders.first { it.title == "SciFi" }.subtitle)
        assertNull(library.contents(emptySub).folders.firstOrNull())
    }

    /** 切换 `showAllFolders` 开关，确认默认隐藏空目录与 `.nomedia` 目录，开启后空目录显示 `0 个视频` 且不影响父目录含视频子目录计数。 */
    @Test
    fun showAllFolders_revealsEmptyAndNomediaDirectoriesWhilePreservingVideoSubdirCount() {
        val moviesVideo = video("Movies/Clip", "a.mp4")
        val emptyTop = LocalFolderId("primary", "EmptyTop")
        val emptySub = LocalFolderId("primary", "Movies/EmptySub")
        val nomedia = LocalFolderId("primary", "Movies/Private")
        val nomediaChild = LocalFolderId("primary", "Movies/Private/Sub")
        val ignoredVideo = video("Movies/Private/Sub", "secret.mp4")

        val hidden =
            ScanLocalFoldersUseCase.build(
                files = listOf(moviesVideo, ignoredVideo),
                authorizedRoots = emptyMap(),
                discoveredFolders = setOf(emptyTop, emptySub),
                nomediaFolders = setOf(nomedia),
                showAllFolders = false,
            )
        assertEquals(listOf("Movies"), hidden.homeContents.folders.map { it.title })
        assertEquals(listOf("Clip"), hidden.contents(LocalFolderId("primary", "Movies")).folders.map { it.title })
        assertNull(hidden.video(ignoredVideo.video.mediaKey))

        val shown =
            ScanLocalFoldersUseCase.build(
                files = listOf(moviesVideo, ignoredVideo),
                authorizedRoots = emptyMap(),
                discoveredFolders = setOf(emptyTop, emptySub, nomediaChild),
                nomediaFolders = setOf(nomedia),
                showAllFolders = true,
            )
        assertEquals(listOf("EmptyTop", "Movies"), shown.homeContents.folders.map { it.title })
        assertEquals(
            "0 个视频",
            shown.homeContents.folders
                .first { it.title == "EmptyTop" }
                .subtitle,
        )
        assertEquals(
            "1 个子目录",
            shown.homeContents.folders
                .first { it.title == "Movies" }
                .subtitle,
        )

        val moviesFolders = shown.contents(LocalFolderId("primary", "Movies")).folders
        assertEquals(listOf("Clip", "EmptySub", "Private"), moviesFolders.map { it.title })
        val privateSummary = moviesFolders.first { it.title == "Private" }
        assertTrue(privateSummary.isNomedia)
        assertEquals("包含 .nomedia · 未扫描此目录", privateSummary.subtitle)
        val privateContents = shown.contents(nomedia)
        assertTrue(privateContents.isNomedia)
        assertTrue(privateContents.folders.isEmpty())
        assertTrue(privateContents.videos.isEmpty())
    }

    /** 检查默认模式下未有视频的授权目录不出现在首页，而开启显示所有目录时可展示该授权空目录并标明同名来源。 */
    @Test
    fun documentRoots_showProviderAndDecodedLocationForExistingGrants() {
        val trees = listOf("content://cloud.one/tree/A%2FDemo", "content://cloud.one/tree/B%2FDemo", "content://cloud.two/tree/A%2FDemo")
        val hidden = ScanLocalFoldersUseCase.build(emptyList(), trees.associate { LocalFolderId(it, "") to "Demo" })
        assertTrue(hidden.homeContents.folders.isEmpty())

        val shown =
            ScanLocalFoldersUseCase.build(
                files = emptyList(),
                authorizedRoots = trees.associate { LocalFolderId(it, "") to "Demo" },
                showAllFolders = true,
            )
        for ((tree, location) in trees.zip(listOf("cloud.one · A/Demo", "cloud.one · B/Demo", "cloud.two · A/Demo"))) {
            val folder = shown.homeContents.folders.single { it.id.bucketKey == tree }
            assertEquals("Demo", folder.title)
            assertTrue(folder.subtitle.contains(location))
            assertEquals(location, AuthorizedDirectoryEntity(tree, "Demo", "Demo", 0).toDomain().displayPathHint)
        }
    }

    /** 验证同名目录同级展示时附带路径消歧，外置存储根目录也并列于首页顶层。 */
    @Test
    fun externalVolumeAndDuplicateNames_appearAtHomeRootWithDisambiguation() {
        val internal = video("Demo", "a.mp4")
        val sdCard =
            LocatedVideo(
                MediaSource.LocalVideo(
                    "local://1a2b-3c4d/Film/b.mp4",
                    "b.mp4",
                    ContentSignature(1, 2),
                    "content://video/2",
                    CanonicalFileIdentity("1a2b-3c4d", "Film", "b.mp4"),
                    null,
                    20,
                ),
                LocalFolderId("1a2b-3c4d", "Film"),
            )
        val thirdParty =
            LocatedVideo(
                MediaSource.LocalVideo(
                    "content://cloud/1",
                    "c.mp4",
                    ContentSignature(1, 2),
                    "content://cloud/1",
                    null,
                    "content://cloud/tree/Demo",
                    20,
                ),
                LocalFolderId("content://cloud/tree/Demo", ""),
            )

        val library =
            ScanLocalFoldersUseCase.build(
                files = listOf(internal, sdCard, thirdParty),
                authorizedRoots = mapOf(LocalFolderId("content://cloud/tree/Demo", "") to "Demo"),
            )
        assertEquals(3, library.homeContents.folders.size)
        val demoInternal = library.homeContents.folders.first { it.id == LocalFolderId("primary", "Demo") }
        val demoCloud = library.homeContents.folders.first { it.id.bucketKey == "content://cloud/tree/Demo" }
        val sdRoot = library.homeContents.folders.first { it.id == LocalFolderId("1a2b-3c4d", "") }
        assertTrue(demoInternal.subtitle.contains("内置存储"))
        assertTrue(demoCloud.subtitle.contains("cloud"))
        assertEquals("外部存储（1A2B-3C4D）", sdRoot.title)
        assertFalse(sdRoot.subtitle.contains("外部存储"))
    }

    /** 验证首页直属视频和子目录视频均能检索到同目录有序列表，未知键返回空列表。 */
    @Test
    fun siblingsOf_returnsOrderedDirectoryOrHomeVideosAndEmptyForUnknown() {
        val homeA = video("", "a.mp4")
        val homeB = video("", "b.mp4")
        val sub1 = video("Movies", "first.mkv")
        val sub2 = video("Movies", "second.mkv")
        val library =
            ScanLocalFoldersUseCase.build(
                files = listOf(homeB, homeA, sub2, sub1),
                authorizedRoots = emptyMap(),
            )

        assertEquals(listOf(homeA.video, homeB.video), library.siblingsOf(homeA.video.mediaKey))
        assertEquals(listOf(sub1.video, sub2.video), library.siblingsOf(sub2.video.mediaKey))
        assertTrue(library.siblingsOf("local://primary/Movies/missing.mp4").isEmpty())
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
