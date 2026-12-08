package com.unscientificjszhai.justplayer.data.playback

import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.AppearanceSettings
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.FileSortDirection
import com.unscientificjszhai.justplayer.domain.model.FileSortField
import com.unscientificjszhai.justplayer.domain.model.FileSortOption
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** 验证 [MediaResolver.resolveWithSiblings] 在本地与局域网来源下的同目录媒体解析及目录请求次数。 */
class MediaResolverSiblingsTest {
    /** 解析本地视频时返回目标来源及仓库提供的同目录有序列表。 */
    @Test
    fun resolveWithSiblings_returnsLocalSiblings() =
        runTest {
            val first = localVideo("a.mp4")
            val second = localVideo("b.mp4")
            val local =
                object : LocalMediaRepository {
                    override val library = emptyFlow<LocalLibrary>()

                    override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? =
                        listOf(first, second).firstOrNull { it.mediaKey == mediaKey }

                    override suspend fun siblingVideos(mediaKey: String): List<MediaSource.LocalVideo> = listOf(first, second)

                    override fun refresh() = Unit
                }
            val remote =
                object : LanFileBrowserRepository {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ): List<LanRemoteNode> = emptyList()

                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream = error("不应打开局域网文件")
                }

            val resolved = MediaResolver(local, remote).resolveWithSiblings(first.mediaKey)
            assertEquals(first, resolved.source)
            assertEquals(listOf(first, second), resolved.siblings)
        }

    /** 解析局域网视频时只列举一次共享目录，过滤子目录与非视频文件并按大小写不敏感文件名排序。 */
    @Test
    fun resolveWithSiblings_listsLanDirectoryOnceAndFiltersSortedVideos() =
        runTest {
            var listCalls = 0
            val local =
                object : LocalMediaRepository {
                    override val library = emptyFlow<LocalLibrary>()

                    override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? = null

                    override fun refresh() = Unit
                }
            val remote =
                object : LanFileBrowserRepository {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ): List<LanRemoteNode> {
                        listCalls++
                        return listOf(
                            LanRemoteNode("Movies/sub", "sub", directory = true, sizeBytes = 0, lastModifiedEpochMs = 0),
                            LanRemoteNode("Movies/b.srt", "b.srt", directory = false, sizeBytes = 12, lastModifiedEpochMs = 0),
                            LanRemoteNode("Movies/c.mkv", "c.mkv", directory = false, sizeBytes = 30, lastModifiedEpochMs = 3),
                            LanRemoteNode("Movies/A.mp4", "A.mp4", directory = false, sizeBytes = 10, lastModifiedEpochMs = 1),
                            LanRemoteNode("Movies/b.mp4", "b.mp4", directory = false, sizeBytes = 20, lastModifiedEpochMs = 2),
                        )
                    }

                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream = error("不应读取文件流")
                }

            val key = LanMediaKey("srv-1", "Movies/b.mp4").encode()
            val resolved = MediaResolver(local, remote).resolveWithSiblings(key)
            assertEquals(1, listCalls)
            assertEquals("b.mp4", resolved.source.displayName)
            assertEquals(listOf("A.mp4", "b.mp4", "c.mkv"), resolved.siblings.map { it.displayName })
        }

    /** 配置按大小倒序和按创建时间倒序时，解析局域网视频返回的同目录相邻视频顺序同步遵循全局排序偏好。 */
    @Test
    fun resolveWithSiblings_ordersLanSiblingsAccordingToGlobalFileSort() =
        runTest {
            val local =
                object : LocalMediaRepository {
                    override val library = emptyFlow<LocalLibrary>()

                    override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? = null

                    override fun refresh() = Unit
                }
            val remote =
                object : LanFileBrowserRepository {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ): List<LanRemoteNode> =
                        listOf(
                            LanRemoteNode(
                                relativePath = "Movies/a.mp4",
                                name = "a.mp4",
                                directory = false,
                                sizeBytes = 100L,
                                lastModifiedEpochMs = 10L,
                                createdAtEpochMs = 300L,
                            ),
                            LanRemoteNode(
                                relativePath = "Movies/b.mp4",
                                name = "b.mp4",
                                directory = false,
                                sizeBytes = 500L,
                                lastModifiedEpochMs = 20L,
                                createdAtEpochMs = 100L,
                            ),
                            LanRemoteNode(
                                relativePath = "Movies/c.mkv",
                                name = "c.mkv",
                                directory = false,
                                sizeBytes = 300L,
                                lastModifiedEpochMs = 30L,
                                createdAtEpochMs = 200L,
                            ),
                        )

                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream = error("不应读取文件流")
                }
            val settings =
                SettingsRepository.inMemory(
                    AppSettings(
                        appearance =
                            AppearanceSettings(
                                fileSort = FileSortOption(FileSortField.SIZE, FileSortDirection.DESCENDING),
                            ),
                    ),
                )
            val resolver = MediaResolver(local, remote, settings)
            val key = LanMediaKey("srv-1", "Movies/a.mp4").encode()

            assertEquals(
                listOf("b.mp4", "c.mkv", "a.mp4"),
                resolver.resolveWithSiblings(key).siblings.map { it.displayName },
            )

            settings.update { current ->
                current.copy(
                    appearance =
                        current.appearance.copy(
                            fileSort = FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.DESCENDING),
                        ),
                )
            }
            assertEquals(
                listOf("a.mp4", "c.mkv", "b.mp4"),
                resolver.resolveWithSiblings(key).siblings.map { it.displayName },
            )
        }

    private fun localVideo(name: String): MediaSource.LocalVideo {
        val identity = CanonicalFileIdentity("primary", "Movies", name)
        return MediaSource.LocalVideo(
            mediaKey = identity.key(),
            displayName = name,
            signature = ContentSignature(100, 1000),
            playbackUri = "content://video/$name",
            canonicalIdentity = identity,
            safParentTreeUri = null,
            durationMs = 10_000L,
        )
    }
}
