package com.unscientificjszhai.justplayer.ui.browser

import android.app.Activity
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionGateway
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.FileOperationError
import com.unscientificjszhai.justplayer.domain.model.FileOperationResult
import com.unscientificjszhai.justplayer.domain.model.FileTransferMode
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LocalDirectoryNode
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.MediaDetailsInfo
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.domain.repository.LocalFileManagementRepository
import com.unscientificjszhai.justplayer.domain.repository.MediaInfoRepository
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 验证文件浏览长按管理视图模型的菜单动作矩阵、权限拦截、二次确认删除、重命名、媒体信息、播放列表及目录选择状态机。 */
@OptIn(ExperimentalCoroutinesApi::class)
class FileBrowserActionsViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    /** 在每项测试前接管主协程调度器。 */
    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    /** 在每项测试后恢复主协程调度器。 */
    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** 验证本地视频、本地文件夹和局域网远程视频分别暴露符合产品范围的操作集合。 */
    @Test
    fun targets_exposeExpectedMenuActions() {
        val localVideo = BrowserActionTarget.LocalVideoItem(sampleLocalVideo(), LocalFolderId("primary", "Movies"))
        val localFolder = BrowserActionTarget.LocalFolderItem(sampleLocalFolder())
        val lanVideo = BrowserActionTarget.LanVideoItem(sampleLanVideo(), sampleLanNode())

        assertEquals(
            listOf(
                BrowserMenuAction.RENAME,
                BrowserMenuAction.MOVE,
                BrowserMenuAction.COPY,
                BrowserMenuAction.ADD_TO_PLAYLIST,
                BrowserMenuAction.MEDIA_INFO,
                BrowserMenuAction.DELETE,
            ),
            localVideo.availableActions(),
        )
        assertEquals(
            listOf(
                BrowserMenuAction.RENAME,
                BrowserMenuAction.MOVE,
                BrowserMenuAction.COPY,
                BrowserMenuAction.DELETE,
            ),
            localFolder.availableActions(),
        )
        assertEquals(
            listOf(
                BrowserMenuAction.MEDIA_INFO,
                BrowserMenuAction.ADD_TO_PLAYLIST,
            ),
            lanVideo.availableActions(),
        )
    }

    /** 验证点击删除只打开二次确认对话框且取消不删除，确认后才执行底层删除并关闭弹窗。 */
    @Test
    fun deleteAction_requiresConfirmationBeforeDeleting() =
        runTest(dispatcher) {
            val fileManager = FakeFileManager(writable = true)
            val model = createViewModel(fileManager = fileManager)
            val target = BrowserActionTarget.LocalVideoItem(sampleLocalVideo(), LocalFolderId("primary", "Movies"))

            model.dispatch(BrowserActionsIntent.OpenMenu(target))
            model.dispatch(BrowserActionsIntent.SelectMenuAction(BrowserMenuAction.DELETE))
            advanceUntilIdle()

            assertTrue(model.uiState.value.dialog is BrowserActiveDialog.ConfirmDelete)
            assertEquals(0, fileManager.deletedVideos.size)

            model.dispatch(BrowserActionsIntent.Dismiss)
            assertNull(model.uiState.value.dialog)
            assertEquals(0, fileManager.deletedVideos.size)

            model.dispatch(BrowserActionsIntent.OpenMenu(target))
            model.dispatch(BrowserActionsIntent.SelectMenuAction(BrowserMenuAction.DELETE))
            advanceUntilIdle()
            model.dispatch(BrowserActionsIntent.ConfirmDelete)
            advanceUntilIdle()

            assertEquals(listOf("movie.mp4"), fileManager.deletedVideos)
            assertNull(model.uiState.value.dialog)
        }

    /** 验证缺少写权限时点击重命名、删除、移动或复制会弹出文件管理权限引导对话框。 */
    @Test
    fun writeActions_withoutPermissionPromptWritePermissionDialog() =
        runTest(dispatcher) {
            val fileManager = FakeFileManager(writable = false, roots = emptyList())
            val model = createViewModel(fileManager = fileManager, legacyWrite = false)
            val target = BrowserActionTarget.LocalVideoItem(sampleLocalVideo(), LocalFolderId("primary", "Movies"))

            for (action in listOf(BrowserMenuAction.RENAME, BrowserMenuAction.DELETE, BrowserMenuAction.MOVE, BrowserMenuAction.COPY)) {
                model.dispatch(BrowserActionsIntent.OpenMenu(target))
                model.dispatch(BrowserActionsIntent.SelectMenuAction(action))
                advanceUntilIdle()
                assertEquals(BrowserActiveDialog.PermissionRequired(usesLegacyWritePermission = false), model.uiState.value.dialog)
            }
        }

    /** 验证重命名遇到同名冲突时保留对话框并提示错误，改为可用名后提交成功。 */
    @Test
    fun rename_keepsDialogOnConflictAndSucceedsAfterCorrection() =
        runTest(dispatcher) {
            val fileManager = FakeFileManager(writable = true)
            fileManager.renameResult = FileOperationResult.Failure(FileOperationError.AlreadyExists)
            val model = createViewModel(fileManager = fileManager)
            val target = BrowserActionTarget.LocalFolderItem(sampleLocalFolder())

            model.dispatch(BrowserActionsIntent.OpenMenu(target))
            model.dispatch(BrowserActionsIntent.SelectMenuAction(BrowserMenuAction.RENAME))
            advanceUntilIdle()

            model.dispatch(BrowserActionsIntent.UpdateRenameInput("Existing"))
            model.dispatch(BrowserActionsIntent.SubmitRename)
            advanceUntilIdle()

            val failedDialog = model.uiState.value.dialog as BrowserActiveDialog.Rename
            assertEquals(R.string.browser_error_already_exists, failedDialog.errorRes)
            assertFalse(failedDialog.submitting)

            fileManager.renameResult = FileOperationResult.Success
            model.dispatch(BrowserActionsIntent.UpdateRenameInput("Fresh"))
            model.dispatch(BrowserActionsIntent.SubmitRename)
            advanceUntilIdle()

            assertNull(model.uiState.value.dialog)
            assertEquals(listOf("Fresh"), fileManager.renamedFolders)
        }

    /** 验证局域网视频查看媒体信息时携带服务器展示名并异步加载轨道，且支持新建与加入已有播放列表。 */
    @Test
    fun lanVideo_inspectsMediaInfoAndAddsToPlaylists() =
        runTest(dispatcher) {
            val playlistRepo = FakePlaylistRepository(listOf(PlaylistSummary(1L, "收藏", 10L)))
            val mediaInfoRepo =
                object : MediaInfoRepository {
                    override suspend fun inspect(
                        source: MediaSource,
                        locationHint: String?,
                    ): MediaDetailsInfo =
                        MediaDetailsInfo(
                            displayName = source.displayName,
                            location = locationHint ?: source.displayName,
                            sizeBytes = source.signature.sizeBytes,
                            lastModifiedEpochMs = source.signature.lastModifiedEpochMs,
                            durationMs = 95_000L,
                            containerFormat = "Matroska / WebM",
                            videoTracks = listOf("HEVC · 1920×1080 · 24 fps"),
                            audioTracks = listOf("日语 · AAC · 立体声 (2 声道) · 48 kHz"),
                        )
                }
            val model =
                createViewModel(
                    mediaInfo = mediaInfoRepo,
                    playlists = playlistRepo,
                    serverNameProvider = { "客厅 NAS" },
                )
            val target = BrowserActionTarget.LanVideoItem(sampleLanVideo(), sampleLanNode())

            model.dispatch(BrowserActionsIntent.OpenMenu(target))
            model.dispatch(BrowserActionsIntent.SelectMenuAction(BrowserMenuAction.MEDIA_INFO))
            advanceUntilIdle()

            val infoDialog = model.uiState.value.dialog as BrowserActiveDialog.MediaInfo
            assertFalse(infoDialog.loadingTracks)
            assertEquals("客厅 NAS/Anime/ep01.mkv", infoDialog.details.location)
            assertEquals(listOf("HEVC · 1920×1080 · 24 fps"), infoDialog.details.videoTracks)

            model.dispatch(BrowserActionsIntent.OpenMenu(target))
            model.dispatch(BrowserActionsIntent.SelectMenuAction(BrowserMenuAction.ADD_TO_PLAYLIST))
            model.dispatch(BrowserActionsIntent.AddToExistingPlaylist(1L, "收藏"))
            advanceUntilIdle()
            assertEquals(listOf(1L to target.video.mediaKey), playlistRepo.addedItems)

            model.dispatch(BrowserActionsIntent.OpenMenu(target))
            model.dispatch(BrowserActionsIntent.SelectMenuAction(BrowserMenuAction.ADD_TO_PLAYLIST))
            model.dispatch(BrowserActionsIntent.CreatePlaylistAndAdd("周末片单"))
            advanceUntilIdle()
            assertEquals(listOf("周末片单" to target.video.mediaKey), playlistRepo.createdPlaylists)
        }

    /** 验证移动目标目录选择器支持初始定位、返回上级、新建文件夹、进入子目录并提交移动。 */
    @Test
    fun folderPicker_navigatesCreatesSubfolderAndConfirmsTransfer() =
        runTest(dispatcher) {
            val primaryRoot = LocalFolderId("primary", "")
            val moviesId = LocalFolderId("primary", "Movies")
            val archiveId = LocalFolderId("primary", "Archive")
            val fileManager =
                FakeFileManager(
                    writable = true,
                    roots = listOf(LocalDirectoryNode(primaryRoot, "内置存储")),
                    children =
                        mutableMapOf(
                            primaryRoot to listOf(LocalDirectoryNode(moviesId, "Movies")),
                            moviesId to emptyList(),
                        ),
                )
            val model = createViewModel(fileManager = fileManager)
            val target = BrowserActionTarget.LocalVideoItem(sampleLocalVideo(), moviesId)

            model.dispatch(BrowserActionsIntent.OpenMenu(target))
            model.dispatch(BrowserActionsIntent.SelectMenuAction(BrowserMenuAction.MOVE))
            advanceUntilIdle()

            val initialPicker = model.uiState.value.dialog as BrowserActiveDialog.FolderPicker
            assertEquals(moviesId, initialPicker.currentFolder)

            model.dispatch(BrowserActionsIntent.NavigatePickerUp)
            advanceUntilIdle()
            assertEquals(primaryRoot, (model.uiState.value.dialog as BrowserActiveDialog.FolderPicker).currentFolder)

            model.dispatch(BrowserActionsIntent.OpenCreateFolder)
            model.dispatch(BrowserActionsIntent.UpdateNewFolderInput("Archive"))
            model.dispatch(BrowserActionsIntent.SubmitCreateFolder)
            advanceUntilIdle()

            val afterCreate = model.uiState.value.dialog as BrowserActiveDialog.FolderPicker
            assertFalse(afterCreate.creatingFolder)
            assertTrue(afterCreate.subdirectories.any { it.id == archiveId })

            model.dispatch(BrowserActionsIntent.EnterPickerDirectory(LocalDirectoryNode(archiveId, "Archive")))
            advanceUntilIdle()
            model.dispatch(BrowserActionsIntent.ConfirmTransfer)
            advanceUntilIdle()

            assertNull(model.uiState.value.dialog)
            assertEquals(listOf(Triple("movie.mp4", archiveId, FileTransferMode.MOVE)), fileManager.transferredVideos)
        }

    private fun createViewModel(
        fileManager: LocalFileManagementRepository = FakeFileManager(writable = true),
        mediaInfo: MediaInfoRepository = FakeMediaInfoRepository(),
        playlists: PlaylistRepository = FakePlaylistRepository(),
        legacyWrite: Boolean = false,
        serverNameProvider: suspend (String) -> String? = { null },
    ): FileBrowserActionsViewModel {
        val permissions =
            object : MediaPermissionGateway {
                override fun supportsSpecialAllFilesAccess(): Boolean = !legacyWrite

                override fun currentState(): MediaPermissionState = MediaPermissionState.ALL_FILES

                override fun hasWriteFilesAccess(): Boolean = true

                override fun usesLegacyWritePermission(): Boolean = legacyWrite

                override fun requestedPermissions(): Array<String> = emptyArray()

                override fun hasRequestedBefore(): Boolean = false

                override fun markRequested() = Unit

                override fun canRequestDialog(activity: Activity?): Boolean = true
            }
        return FileBrowserActionsViewModel(fileManager, mediaInfo, playlists, permissions, serverNameProvider)
    }

    private fun sampleLocalVideo(): MediaSource.LocalVideo {
        val id = CanonicalFileIdentity("primary", "Movies", "movie.mp4")
        return MediaSource.LocalVideo(
            mediaKey = id.key(),
            displayName = "movie.mp4",
            signature = ContentSignature(1024L, 2_000L),
            playbackUri = "content://media/video/1",
            canonicalIdentity = id,
            safParentTreeUri = null,
            durationMs = 60_000L,
        )
    }

    private fun sampleLocalFolder(): LocalFolderSummary =
        LocalFolderSummary(
            id = LocalFolderId("primary", "Movies/Action"),
            title = "Action",
            subtitle = "2 个视频",
        )

    private fun sampleLanNode(): LanRemoteNode =
        LanRemoteNode(
            relativePath = "Anime/ep01.mkv",
            name = "ep01.mkv",
            directory = false,
            sizeBytes = 2_048L,
            lastModifiedEpochMs = 3_000L,
        )

    private fun sampleLanVideo(): MediaSource.LanVideo =
        MediaSource.LanVideo(
            serverId = "srv-1",
            relativePath = "Anime/ep01.mkv",
            displayName = "ep01.mkv",
            signature = ContentSignature(2_048L, 3_000L),
        )

    /** 记录文件管理调用并允许配置成功或失败结果的内存替身。 */
    private class FakeFileManager(
        private val writable: Boolean,
        private val roots: List<LocalDirectoryNode> = listOf(LocalDirectoryNode(LocalFolderId("primary", ""), "内置存储")),
        private val children: MutableMap<LocalFolderId, List<LocalDirectoryNode>> = mutableMapOf(),
    ) : LocalFileManagementRepository {
        var renameResult: FileOperationResult = FileOperationResult.Success
        val deletedVideos = mutableListOf<String>()
        val renamedFolders = mutableListOf<String>()
        val transferredVideos = mutableListOf<Triple<String, LocalFolderId, FileTransferMode>>()

        override suspend fun canWriteInto(directory: LocalFolderId): Boolean = writable

        override suspend fun canModifyFolder(folder: LocalFolderId): Boolean = writable && folder.relativePath.isNotEmpty()

        override suspend fun listWritableRoots(): List<LocalDirectoryNode> = if (writable) roots else emptyList()

        override suspend fun listSubdirectories(parent: LocalFolderId): List<LocalDirectoryNode> = children[parent].orEmpty()

        override suspend fun createDirectory(
            parent: LocalFolderId,
            name: String,
        ): FileOperationResult {
            val trimmed = name.trim()
            val rel = listOf(parent.relativePath, trimmed).filter(String::isNotEmpty).joinToString("/")
            val created = LocalDirectoryNode(parent.copy(relativePath = rel), trimmed)
            children[parent] = children[parent].orEmpty() + created
            return FileOperationResult.Success
        }

        override suspend fun renameVideo(
            video: MediaSource.LocalVideo,
            parentFolder: LocalFolderId,
            newName: String,
        ): FileOperationResult = renameResult

        override suspend fun renameFolder(
            folder: LocalFolderId,
            newName: String,
        ): FileOperationResult {
            if (renameResult is FileOperationResult.Success) renamedFolders += newName
            return renameResult
        }

        override suspend fun deleteVideo(
            video: MediaSource.LocalVideo,
            parentFolder: LocalFolderId,
        ): FileOperationResult {
            deletedVideos += video.displayName
            return FileOperationResult.Success
        }

        override suspend fun deleteFolder(folder: LocalFolderId): FileOperationResult = FileOperationResult.Success

        override suspend fun transferVideo(
            video: MediaSource.LocalVideo,
            sourceParent: LocalFolderId,
            destinationFolder: LocalFolderId,
            mode: FileTransferMode,
        ): FileOperationResult {
            transferredVideos += Triple(video.displayName, destinationFolder, mode)
            return FileOperationResult.Success
        }

        override suspend fun transferFolder(
            sourceFolder: LocalFolderId,
            destinationParentFolder: LocalFolderId,
            mode: FileTransferMode,
        ): FileOperationResult = FileOperationResult.Success
    }

    /** 提供静态媒体详情的轻量测试替身。 */
    private class FakeMediaInfoRepository : MediaInfoRepository {
        override suspend fun inspect(
            source: MediaSource,
            locationHint: String?,
        ): MediaDetailsInfo =
            MediaDetailsInfo(
                displayName = source.displayName,
                location = locationHint ?: source.displayName,
                sizeBytes = source.signature.sizeBytes,
                lastModifiedEpochMs = source.signature.lastModifiedEpochMs,
            )
    }

    /** 记录播放列表添加和创建行为的内存仓库替身。 */
    private class FakePlaylistRepository(
        initial: List<PlaylistSummary> = emptyList(),
    ) : PlaylistRepository {
        override val playlists: Flow<List<PlaylistSummary>> = MutableStateFlow(initial)
        val addedItems = mutableListOf<Pair<Long, String>>()
        val createdPlaylists = mutableListOf<Pair<String, String>>()

        override fun items(playlistId: Long): Flow<List<PlaylistItem>> = MutableStateFlow(emptyList())

        override suspend fun createAndAdd(
            name: String,
            source: MediaSource,
        ): Long {
            createdPlaylists += name to source.mediaKey
            return 99L
        }

        override suspend fun add(
            playlistId: Long,
            source: MediaSource,
        ): Long {
            addedItems += playlistId to source.mediaKey
            return 100L
        }

        override suspend fun rename(
            playlistId: Long,
            name: String,
        ) = Unit

        override suspend fun remove(playlistId: Long) = Unit

        override suspend fun removeItem(itemId: Long) = Unit

        override suspend fun moveItem(
            playlistId: Long,
            itemId: Long,
            newIndex: Int,
        ) = Unit
    }
}
