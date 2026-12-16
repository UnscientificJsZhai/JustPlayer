package com.unscientificjszhai.justplayer.data.local.mediastore

import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.FileOperationError
import com.unscientificjszhai.justplayer.domain.model.FileOperationResult
import com.unscientificjszhai.justplayer.domain.model.FileTransferMode
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

/** 验证本地物理文件与文件夹的重命名、删除、移动、复制、冲突防护与目录列举行为。 */
class AndroidLocalFileManagementRepositoryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    /** 在重命名视频文件时验证正常改名、仅大小写改名、非法名称拒绝、同名冲突拦截以及刷新通知。 */
    @Test
    fun renameVideo_validatesNameHandlesCaseOnlyAndPreventsOverwrite() =
        runTest {
            val primary = tempFolder.newFolder("primary")
            val movies = File(primary, "Movies").apply { mkdirs() }
            val alpha = File(movies, "alpha.mp4").apply { writeText("alpha-data") }
            val beta = File(movies, "beta.mp4").apply { writeText("beta-data") }
            var refreshes = 0
            val repo = createRepository(mapOf("primary" to primary), onRefresh = { refreshes += 1 })
            val parentId = LocalFolderId("primary", "Movies")

            assertEquals(
                FileOperationResult.Failure(FileOperationError.InvalidName),
                repo.renameVideo(videoOf("Movies", "alpha.mp4", alpha), parentId, "bad/name.mp4"),
            )
            assertEquals(
                FileOperationResult.Failure(FileOperationError.InvalidName),
                repo.renameVideo(videoOf("Movies", "alpha.mp4", alpha), parentId, "   "),
            )
            assertEquals(
                FileOperationResult.Failure(FileOperationError.AlreadyExists),
                repo.renameVideo(videoOf("Movies", "alpha.mp4", alpha), parentId, "beta.mp4"),
            )
            assertEquals("beta-data", beta.readText())

            assertEquals(
                FileOperationResult.Success,
                repo.renameVideo(videoOf("Movies", "alpha.mp4", alpha), parentId, "Alpha.MP4"),
            )
            val renamedCase = File(movies, "Alpha.MP4")
            assertTrue(movies.list().orEmpty().contains("Alpha.MP4"))
            assertEquals("alpha-data", renamedCase.readText())

            assertEquals(
                FileOperationResult.Success,
                repo.renameVideo(videoOf("Movies", "Alpha.MP4", renamedCase), parentId, "gamma.mp4"),
            )
            assertFalse(File(movies, "Alpha.MP4").exists())
            assertEquals("alpha-data", File(movies, "gamma.mp4").readText())
            assertEquals(2, refreshes)
        }

    /** 在删除单个视频文件及含多层子文件的文件夹后，验证目标均被永久移除且媒体索引收到刷新通知。 */
    @Test
    fun deleteVideoAndFolder_removesSingleFileAndNestedDirectoryTree() =
        runTest {
            val primary = tempFolder.newFolder("primary")
            val movies = File(primary, "Movies").apply { mkdirs() }
            val clip = File(movies, "clip.mp4").apply { writeText("clip") }
            val nested = File(movies, "Series/Season1").apply { mkdirs() }
            File(nested, "ep01.mkv").apply { writeText("ep01") }
            var refreshes = 0
            val repo = createRepository(mapOf("primary" to primary), onRefresh = { refreshes += 1 })

            assertEquals(
                FileOperationResult.Success,
                repo.deleteVideo(videoOf("Movies", "clip.mp4", clip), LocalFolderId("primary", "Movies")),
            )
            assertFalse(clip.exists())

            assertEquals(
                FileOperationResult.Success,
                repo.deleteFolder(LocalFolderId("primary", "Movies/Series")),
            )
            assertFalse(File(movies, "Series").exists())
            assertEquals(2, refreshes)
        }

    /** 在移动和复制视频时验证同目录移动拒绝、同名冲突不覆盖、跨目录复制保留原文件以及不同存储卷根目录间的移动。 */
    @Test
    fun transferVideo_handlesMoveCopySameDirConflictAndVolumeMove() =
        runTest {
            val primary = tempFolder.newFolder("primary")
            val sdcard = tempFolder.newFolder("sdcard")
            val srcDir = File(primary, "Inbox").apply { mkdirs() }
            val dstDir = File(primary, "Archive").apply { mkdirs() }
            val sdDir = File(sdcard, "Backup").apply { mkdirs() }
            val sample = File(srcDir, "sample.mp4").apply { writeText("video-bytes") }
            val repo = createRepository(mapOf("primary" to primary, "sd01" to sdcard))
            val srcId = LocalFolderId("primary", "Inbox")
            val dstId = LocalFolderId("primary", "Archive")
            val sdId = LocalFolderId("sd01", "Backup")

            assertEquals(
                FileOperationResult.Failure(FileOperationError.SameDestination),
                repo.transferVideo(videoOf("Inbox", "sample.mp4", sample), srcId, srcId, FileTransferMode.MOVE),
            )
            assertEquals(
                FileOperationResult.Success,
                repo.transferVideo(videoOf("Inbox", "sample.mp4", sample), srcId, dstId, FileTransferMode.COPY),
            )
            assertTrue(sample.exists())
            val copied = File(dstDir, "sample.mp4")
            assertEquals("video-bytes", copied.readText())
            copied.writeText("existing-bytes")

            assertEquals(
                FileOperationResult.Failure(FileOperationError.AlreadyExists),
                repo.transferVideo(videoOf("Inbox", "sample.mp4", sample), srcId, dstId, FileTransferMode.COPY),
            )
            assertEquals("existing-bytes", copied.readText())
            assertEquals("video-bytes", sample.readText())

            assertEquals(
                FileOperationResult.Success,
                repo.transferVideo(videoOf("Inbox", "sample.mp4", sample), srcId, sdId, FileTransferMode.MOVE),
            )
            assertFalse(sample.exists())
            assertEquals("video-bytes", File(sdDir, "sample.mp4").readText())
        }

    /** 在移动和复制文件夹时验证对自身与子孙目录的环路拦截、重命名、新建目录、复制及移动成功。 */
    @Test
    fun transferAndRenameFolder_preventsSubdirectoryLoopAndSupportsCopyMoveCreate() =
        runTest {
            val primary = tempFolder.newFolder("primary")
            val source = File(primary, "Shows/Anime").apply { mkdirs() }
            val sub = File(source, "OVA").apply { mkdirs() }
            File(sub, "01.mkv").writeText("ova-1")
            val repo = createRepository(mapOf("primary" to primary))
            val showsId = LocalFolderId("primary", "Shows")
            val animeId = LocalFolderId("primary", "Shows/Anime")
            val ovaId = LocalFolderId("primary", "Shows/Anime/OVA")

            assertEquals(
                FileOperationResult.Failure(FileOperationError.SubdirectoryConflict),
                repo.transferFolder(animeId, animeId, FileTransferMode.MOVE),
            )
            assertEquals(
                FileOperationResult.Failure(FileOperationError.SubdirectoryConflict),
                repo.transferFolder(animeId, ovaId, FileTransferMode.COPY),
            )
            assertEquals(
                FileOperationResult.Failure(FileOperationError.SameDestination),
                repo.transferFolder(animeId, showsId, FileTransferMode.MOVE),
            )

            assertEquals(FileOperationResult.Success, repo.createDirectory(LocalFolderId("primary", ""), "Library"))
            val libraryId = LocalFolderId("primary", "Library")
            val listed = repo.listSubdirectories(LocalFolderId("primary", ""))
            assertEquals(listOf("Library", "Shows"), listed.map { it.displayName })

            assertEquals(
                FileOperationResult.Success,
                repo.transferFolder(animeId, libraryId, FileTransferMode.COPY),
            )
            assertEquals("ova-1", File(primary, "Library/Anime/OVA/01.mkv").readText())
            assertTrue(File(primary, "Shows/Anime/OVA/01.mkv").exists())

            assertEquals(FileOperationResult.Success, repo.renameFolder(animeId, "AnimeRenamed"))
            assertTrue(File(primary, "Shows/AnimeRenamed/OVA/01.mkv").exists())

            assertEquals(
                FileOperationResult.Success,
                repo.transferFolder(LocalFolderId("primary", "Shows/AnimeRenamed"), libraryId, FileTransferMode.MOVE),
            )
            assertFalse(File(primary, "Shows/AnimeRenamed").exists())
            assertEquals("ova-1", File(primary, "Library/AnimeRenamed/OVA/01.mkv").readText())
        }

    /** 在无物理文件系统写权限且无 SAF 写授权时，验证可写检查返回假且写操作返回缺少权限错误。 */
    @Test
    fun withoutWritePermission_reportsReadOnlyAndRejectsMutations() =
        runTest {
            val primary = tempFolder.newFolder("primary")
            val movies = File(primary, "Movies").apply { mkdirs() }
            val file = File(movies, "clip.mp4").apply { writeText("data") }
            val repo = createRepository(mapOf("primary" to primary), writable = false)
            val moviesId = LocalFolderId("primary", "Movies")

            assertFalse(repo.canWriteInto(moviesId))
            assertFalse(repo.canModifyFolder(moviesId))
            assertTrue(repo.listWritableRoots().isEmpty())
            assertEquals(
                FileOperationResult.Failure(FileOperationError.PermissionRequired),
                repo.deleteVideo(videoOf("Movies", "clip.mp4", file), moviesId),
            )
            assertTrue(file.exists())
        }

    /** 验证本地媒体仓库默认 scanning 属性复用同一只读状态流实例，且流式复制响应取消回调并清理临时文件。 */
    @Test
    fun defaultScanningReusesSingleFlow_andCopyStreamCancellationCleansTempFile() {
        val defaultRepo =
            object : LocalMediaRepository {
                override val library: Flow<LocalLibrary> = MutableStateFlow(LocalLibrary())

                override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? = null

                override fun refresh() = Unit
            }
        assertSame(defaultRepo.scanning, defaultRepo.scanning)
        assertFalse(defaultRepo.scanning.value)

        val destDir = tempFolder.newFolder("cancel-copy")
        var checks = 0
        try {
            PhysicalFileOperations.copyStreamToFile(
                input = ByteArrayInputStream(ByteArray(128 * 1024) { 1 }),
                destDir = destDir,
                fileName = "aborted.mp4",
                checkActive = {
                    if (++checks >= 2) throw CancellationException("cancelled")
                },
            )
            fail("取消回调抛出的 CancellationException 应向上传播")
        } catch (_: CancellationException) {
            // 预期行为
        }
        assertTrue(destDir.list().orEmpty().isEmpty())
    }

    private fun createRepository(
        roots: Map<String, File>,
        writable: Boolean = true,
        onRefresh: () -> Unit = {},
    ): AndroidLocalFileManagementRepository {
        val directoriesRepo =
            object : AuthorizedDirectoryRepository {
                override val directories: Flow<List<AuthorizedDirectory>> = MutableStateFlow(emptyList())

                override suspend fun add(treeUri: String) = Unit

                override suspend fun remove(treeUri: String) = Unit
            }
        val mediaRepo =
            object : LocalMediaRepository {
                override val library: Flow<LocalLibrary> = MutableStateFlow(LocalLibrary())

                override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? = null

                override fun refresh() = onRefresh()
            }
        return AndroidLocalFileManagementRepository(
            context = null,
            directories = directoriesRepo,
            localMedia = mediaRepo,
            dispatcher = Dispatchers.Unconfined,
            volumeRootsProvider = { roots },
            hasFileSystemWriteAccess = { writable },
            onPhysicalPathsMutated = {},
        )
    }

    private fun videoOf(
        relativeDir: String,
        name: String,
        file: File,
    ): MediaSource.LocalVideo {
        val id = CanonicalFileIdentity("primary", relativeDir, name)
        return MediaSource.LocalVideo(
            mediaKey = id.key(),
            displayName = name,
            signature = ContentSignature(file.length(), file.lastModified()),
            playbackUri = file.toURI().toString(),
            canonicalIdentity = id,
            safParentTreeUri = null,
            durationMs = null,
        )
    }
}
