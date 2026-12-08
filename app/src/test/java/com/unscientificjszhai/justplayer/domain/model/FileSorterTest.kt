package com.unscientificjszhai.justplayer.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

/** 验证 [FileSorter] 在名称、大小、创建时间及正倒序组合下对本地目录、本地视频和局域网节点的排序行为。 */
class FileSorterTest {
    /** 对本地目录依次应用名称、创建时间与大小的正倒序，验证名称与创建时间跟随方向，按大小时目录固定按名称正序且主字段相同时按名称兜底。 */
    @Test
    fun sortFolders_followsNameAndCreatedTimeAndKeepsNameAscendingForSize() {
        val folders =
            listOf(
                LocalFolderSummary(LocalFolderId("primary", "Charlie"), "charlie", "1 个视频", createdAtEpochMs = 200L),
                LocalFolderSummary(LocalFolderId("primary", "Alpha"), "Alpha", "2 个视频", createdAtEpochMs = 300L),
                LocalFolderSummary(LocalFolderId("primary", "Bravo"), "bravo", "1 个视频", createdAtEpochMs = 100L),
                LocalFolderSummary(LocalFolderId("primary", "Delta"), "Delta", "1 个视频", createdAtEpochMs = 200L),
            )

        assertEquals(
            listOf("Alpha", "bravo", "charlie", "Delta"),
            FileSorter.sortFolders(folders, FileSortOption(FileSortField.NAME, FileSortDirection.ASCENDING)).map { it.title },
        )
        assertEquals(
            listOf("Delta", "charlie", "bravo", "Alpha"),
            FileSorter.sortFolders(folders, FileSortOption(FileSortField.NAME, FileSortDirection.DESCENDING)).map { it.title },
        )
        assertEquals(
            listOf("bravo", "charlie", "Delta", "Alpha"),
            FileSorter.sortFolders(folders, FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.ASCENDING)).map { it.title },
        )
        assertEquals(
            listOf("Alpha", "charlie", "Delta", "bravo"),
            FileSorter.sortFolders(folders, FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.DESCENDING)).map { it.title },
        )
        assertEquals(
            listOf("Alpha", "bravo", "charlie", "Delta"),
            FileSorter.sortFolders(folders, FileSortOption(FileSortField.SIZE, FileSortDirection.ASCENDING)).map { it.title },
        )
        assertEquals(
            listOf("Alpha", "bravo", "charlie", "Delta"),
            FileSorter.sortFolders(folders, FileSortOption(FileSortField.SIZE, FileSortDirection.DESCENDING)).map { it.title },
        )
    }

    /** 对本地视频应用六种排序组合，验证名称大小写不敏感、字节大小与创建时间正倒序及相等时的名称正序兜底。 */
    @Test
    fun sortLocalVideos_handlesAllFieldsDirectionsAndTieBreakers() {
        val videos =
            listOf(
                localVideo("b.mp4", size = 500L, created = 200L),
                localVideo("A.mp4", size = 100L, created = 300L),
                localVideo("c.mkv", size = 500L, created = 100L),
                localVideo("d.mp4", size = -1L, created = 200L),
            )

        assertEquals(
            listOf("A.mp4", "b.mp4", "c.mkv", "d.mp4"),
            FileSorter.sortLocalVideos(videos, FileSortOption(FileSortField.NAME, FileSortDirection.ASCENDING)).map { it.displayName },
        )
        assertEquals(
            listOf("d.mp4", "c.mkv", "b.mp4", "A.mp4"),
            FileSorter.sortLocalVideos(videos, FileSortOption(FileSortField.NAME, FileSortDirection.DESCENDING)).map { it.displayName },
        )
        assertEquals(
            listOf("d.mp4", "A.mp4", "b.mp4", "c.mkv"),
            FileSorter.sortLocalVideos(videos, FileSortOption(FileSortField.SIZE, FileSortDirection.ASCENDING)).map { it.displayName },
        )
        assertEquals(
            listOf("b.mp4", "c.mkv", "A.mp4", "d.mp4"),
            FileSorter.sortLocalVideos(videos, FileSortOption(FileSortField.SIZE, FileSortDirection.DESCENDING)).map { it.displayName },
        )
        assertEquals(
            listOf("c.mkv", "b.mp4", "d.mp4", "A.mp4"),
            FileSorter
                .sortLocalVideos(videos, FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.ASCENDING))
                .map { it.displayName },
        )
        assertEquals(
            listOf("A.mp4", "b.mp4", "d.mp4", "c.mkv"),
            FileSorter
                .sortLocalVideos(videos, FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.DESCENDING))
                .map { it.displayName },
        )
    }

    /** 对混含子目录与视频的局域网节点应用六种排序组合，验证子目录始终置顶、名称与创建时间同步正倒序且按大小时子目录保持名称正序。 */
    @Test
    fun sortLanNodes_keepsDirectoriesFirstAndAppliesRulesPerType() {
        val nodes =
            listOf(
                LanRemoteNode(
                    relativePath = "video-small.mp4",
                    name = "video-small.mp4",
                    directory = false,
                    sizeBytes = 10L,
                    lastModifiedEpochMs = 1L,
                    createdAtEpochMs = 300L,
                ),
                LanRemoteNode("dir-b", "dir-b", directory = true, sizeBytes = 0L, lastModifiedEpochMs = 1L, createdAtEpochMs = 100L),
                LanRemoteNode(
                    relativePath = "video-large.mp4",
                    name = "video-large.mp4",
                    directory = false,
                    sizeBytes = 900L,
                    lastModifiedEpochMs = 1L,
                    createdAtEpochMs = 100L,
                ),
                LanRemoteNode("dir-a", "dir-a", directory = true, sizeBytes = 0L, lastModifiedEpochMs = 1L, createdAtEpochMs = 200L),
            )

        assertEquals(
            listOf("dir-a", "dir-b", "video-large.mp4", "video-small.mp4"),
            FileSorter.sortLanNodes(nodes, FileSortOption(FileSortField.NAME, FileSortDirection.ASCENDING)).map { it.name },
        )
        assertEquals(
            listOf("dir-b", "dir-a", "video-small.mp4", "video-large.mp4"),
            FileSorter.sortLanNodes(nodes, FileSortOption(FileSortField.NAME, FileSortDirection.DESCENDING)).map { it.name },
        )
        assertEquals(
            listOf("dir-a", "dir-b", "video-small.mp4", "video-large.mp4"),
            FileSorter.sortLanNodes(nodes, FileSortOption(FileSortField.SIZE, FileSortDirection.ASCENDING)).map { it.name },
        )
        assertEquals(
            listOf("dir-a", "dir-b", "video-large.mp4", "video-small.mp4"),
            FileSorter.sortLanNodes(nodes, FileSortOption(FileSortField.SIZE, FileSortDirection.DESCENDING)).map { it.name },
        )
        assertEquals(
            listOf("dir-b", "dir-a", "video-large.mp4", "video-small.mp4"),
            FileSorter.sortLanNodes(nodes, FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.ASCENDING)).map { it.name },
        )
        assertEquals(
            listOf("dir-a", "dir-b", "video-small.mp4", "video-large.mp4"),
            FileSorter.sortLanNodes(nodes, FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.DESCENDING)).map { it.name },
        )
    }

    private fun localVideo(
        name: String,
        size: Long,
        created: Long,
    ): MediaSource.LocalVideo {
        val id = CanonicalFileIdentity("primary", "Movies", name)
        return MediaSource.LocalVideo(
            mediaKey = id.key(),
            displayName = name,
            signature = ContentSignature(size, created),
            playbackUri = "content://video/$name",
            canonicalIdentity = id,
            safParentTreeUri = null,
            durationMs = 10_000L,
            createdAtEpochMs = created,
        )
    }
}
