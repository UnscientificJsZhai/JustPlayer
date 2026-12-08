package com.unscientificjszhai.justplayer.ui.browser

import android.app.Activity
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionGateway
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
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
import com.unscientificjszhai.justplayer.ui.home.HomeScreen
import com.unscientificjszhai.justplayer.ui.home.HomeState
import com.unscientificjszhai.justplayer.ui.lan.LanDirectoryState
import com.unscientificjszhai.justplayer.ui.lan.LanFolderGrid
import com.unscientificjszhai.justplayer.ui.navigation.LanFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.LocalFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** 验证本地目录、首页和局域网目录的长按菜单操作项、二次确认删除、重命名、媒体信息、播放列表添加及目标目录移动/复制交互。 */
class FileBrowserLongPressActionsTest {
    @get:Rule
    val compose = createComposeRule()

    /** 在本地目录页长按视频和文件夹，分别验证 6 项与 4 项操作菜单以及删除强制二次确认流程。 */
    @Test
    fun localFolder_longPressShowsExpectedMenusAndRequiresDeleteConfirmation() {
        val parentFolder = LocalFolderId("primary", "Movies")
        val subFolder = LocalFolderSummary(LocalFolderId("primary", "Movies/Action"), "Action", "1 个视频")
        val video = sampleLocalVideo("clip.mp4", "Movies")
        val fileManager = UiFakeFileManager()
        val model = createViewModel(fileManager = fileManager)
        val state =
            FolderState(
                title = "Movies",
                entries =
                    listOf(
                        BrowserEntry(
                            key = "folder/Movies/Action",
                            title = subFolder.title,
                            destination = LocalFolderRoute("primary", "Movies/Action", "Action"),
                            subtitle = subFolder.subtitle,
                            actionTarget = BrowserActionTarget.LocalFolderItem(subFolder),
                        ),
                        BrowserEntry(
                            key = video.mediaKey,
                            title = video.displayName,
                            destination = PlayerRoute(video.mediaKey),
                            video = video,
                            actionTarget = BrowserActionTarget.LocalVideoItem(video, parentFolder),
                        ),
                    ),
            )
        try {
            compose.setContent {
                val actionsState by model.uiState.collectAsState()
                FileBrowserActionsRenderer(actionsState, model::dispatch) { openMenu ->
                    FolderScreen(state = state, onLongPressEntry = openMenu, onIntent = {})
                }
            }

            compose.onNodeWithText("clip.mp4").performTouchInput { longClick() }
            compose.onNodeWithText("重命名").assertIsDisplayed()
            compose.onNodeWithText("移动").assertIsDisplayed()
            compose.onNodeWithText("复制").assertIsDisplayed()
            compose.onNodeWithText("添加到播放列表").assertIsDisplayed()
            compose.onNodeWithText("媒体信息").assertIsDisplayed()
            compose.onNodeWithText("删除文件").assertIsDisplayed()
            auditReadableActions("本地视频长按菜单")

            compose.onNodeWithText("删除文件").performClick()
            compose.onNodeWithText("确定从设备中永久删除“clip.mp4”吗？此操作无法撤销。").assertIsDisplayed()
            assertEquals("打开二次确认框时不应立即删除文件", 0, fileManager.deletedVideos.size)

            compose.onNodeWithText("取消").performClick()
            assertEquals("取消二次确认后不应删除文件", 0, fileManager.deletedVideos.size)

            compose.onNodeWithText("clip.mp4").performTouchInput { longClick() }
            compose.onNodeWithText("删除文件").performClick()
            compose.onNodeWithText("删除").performClick()
            compose.waitUntil(5_000) { fileManager.deletedVideos == listOf("clip.mp4") }

            compose.onNodeWithText("Action").performTouchInput { longClick() }
            compose.onNodeWithText("重命名").assertIsDisplayed()
            compose.onNodeWithText("移动").assertIsDisplayed()
            compose.onNodeWithText("复制").assertIsDisplayed()
            compose.onNodeWithText("删除文件夹").assertIsDisplayed()
            compose.onNodeWithText("媒体信息").assertDoesNotExist()
            compose.onNodeWithText("添加到播放列表").assertDoesNotExist()
        } finally {
            model.viewModelScope.cancel()
        }
    }

    /** 验证重命名、查看媒体信息、添加到播放列表以及弹出目录选择面板完成复制的全流程交互与可读语义。 */
    @Test
    fun localVideo_renameMediaInfoPlaylistAndCopyFolderPickerFlow() {
        val rootId = LocalFolderId("primary", "")
        val moviesId = LocalFolderId("primary", "Movies")
        val targetDirId = LocalFolderId("primary", "Backup")
        val video = sampleLocalVideo("demo.mkv", "Movies")
        val fileManager =
            UiFakeFileManager(
                roots = listOf(LocalDirectoryNode(rootId, "内置存储")),
                children =
                    mutableMapOf(
                        rootId to listOf(LocalDirectoryNode(moviesId, "Movies"), LocalDirectoryNode(targetDirId, "Backup")),
                        moviesId to emptyList(),
                        targetDirId to emptyList(),
                    ),
            )
        val playlists = UiFakePlaylistRepository(listOf(PlaylistSummary(1L, "最爱", 1L)))
        val model = createViewModel(fileManager = fileManager, playlists = playlists)
        val state =
            FolderState(
                title = "Movies",
                entries =
                    listOf(
                        BrowserEntry(
                            key = video.mediaKey,
                            title = video.displayName,
                            destination = PlayerRoute(video.mediaKey),
                            video = video,
                            actionTarget = BrowserActionTarget.LocalVideoItem(video, moviesId),
                        ),
                    ),
            )
        try {
            compose.setContent {
                val actionsState by model.uiState.collectAsState()
                FileBrowserActionsRenderer(actionsState, model::dispatch) { openMenu ->
                    FolderScreen(state = state, onLongPressEntry = openMenu, onIntent = {})
                }
            }

            compose.onNodeWithText("demo.mkv").performTouchInput { longClick() }
            compose.onNodeWithText("重命名").performClick()
            compose.onNode(hasSetTextAction()).performTextReplacement("renamed.mkv")
            compose.onNodeWithText("保存").performClick()
            compose.waitUntil(5_000) { fileManager.renamedVideos == listOf("renamed.mkv") }

            compose.onNodeWithText("demo.mkv").performTouchInput { longClick() }
            compose.onNodeWithText("媒体信息").performClick()
            compose.waitUntil(5_000) {
                runCatching { compose.onNodeWithText("容器格式：Matroska / WebM").assertExists() }.isSuccess
            }
            compose.onNodeWithText("视频轨：HEVC · 1920×1080 · 24 fps").assertIsDisplayed()
            compose.onNodeWithText("关闭").performClick()

            compose.onNodeWithText("demo.mkv").performTouchInput { longClick() }
            compose.onNodeWithText("添加到播放列表").performClick()
            compose.onNodeWithText("最爱").performClick()
            compose.waitUntil(5_000) { playlists.addedItems == listOf(1L to video.mediaKey) }

            compose.onNodeWithText("demo.mkv").performTouchInput { longClick() }
            compose.onNodeWithText("添加到播放列表").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("新列表")
            compose.onNodeWithText("新建列表并加入").performClick()
            compose.waitUntil(5_000) { playlists.createdPlaylists == listOf("新列表" to video.mediaKey) }

            compose.onNodeWithText("demo.mkv").performTouchInput { longClick() }
            compose.onNodeWithText("移动").performClick()
            compose.onNodeWithText("移动到此处").assertIsNotEnabled()
            compose.onNodeWithContentDescription("返回上一级").performClick()
            compose.onNodeWithText("Backup").performClick()
            compose.onNodeWithText("移动到此处").assertIsEnabled().performClick()
            compose.waitUntil(5_000) {
                fileManager.transferredVideos == listOf(Triple("demo.mkv", targetDirId, FileTransferMode.MOVE))
            }
        } finally {
            model.viewModelScope.cancel()
        }
    }

    /** 在局域网目录页长按远程视频仅展示媒体信息和添加到播放列表，长按远程子目录不展开任何菜单。 */
    @Test
    fun lanFolder_longPressShowsReadOnlyActionsForVideosOnly() {
        val node = LanRemoteNode("Share/remote.mp4", "remote.mp4", directory = false, sizeBytes = 4_096L, lastModifiedEpochMs = 5_000L)
        val lanVideo = MediaSource.LanVideo("srv-1", node.relativePath, node.name, ContentSignature(4_096L, 5_000L))
        val model = createViewModel()
        val lanState =
            LanDirectoryState(
                folder =
                    FolderState(
                        title = "共享目录",
                        entries =
                            listOf(
                                BrowserEntry("dir", "RemoteSub", LanFolderRoute("srv-1", "RemoteSub", "RemoteSub"), actionTarget = null),
                                BrowserEntry(
                                    key = lanVideo.mediaKey,
                                    title = lanVideo.displayName,
                                    destination = PlayerRoute(lanVideo.mediaKey),
                                    actionTarget = BrowserActionTarget.LanVideoItem(lanVideo, node),
                                ),
                            ),
                    ),
                files = mapOf(lanVideo.mediaKey to node),
            )
        try {
            compose.setContent {
                val actionsState by model.uiState.collectAsState()
                FileBrowserActionsRenderer(actionsState, model::dispatch) { openMenu ->
                    LanFolderGrid(
                        state = lanState,
                        listState = rememberLazyListState(),
                        thumbnail = { _, _ -> null },
                        onIntent = {},
                        onLongPressEntry = openMenu,
                    )
                }
            }

            compose.onNodeWithText("RemoteSub").performTouchInput { longClick() }
            compose.onNodeWithText("媒体信息").assertDoesNotExist()
            compose.onNodeWithText("重命名").assertDoesNotExist()

            compose.onNodeWithText("remote.mp4").performTouchInput { longClick() }
            compose.onNodeWithText("媒体信息").assertIsDisplayed()
            compose.onNodeWithText("添加到播放列表").assertIsDisplayed()
            compose.onNodeWithText("重命名").assertDoesNotExist()
            compose.onNodeWithText("删除文件").assertDoesNotExist()
            compose.onNodeWithText("移动").assertDoesNotExist()
            compose.onNodeWithText("复制").assertDoesNotExist()
        } finally {
            model.viewModelScope.cancel()
        }
    }

    /** 在首页验证可管理本地子目录与直属视频支持长按，挂载卷根目录（空相对路径）长按不弹出管理菜单。 */
    @Test
    fun homeScreen_longPressSupportsManageableLocalEntriesAndSkipsVolumeRoots() {
        val movies = LocalFolderSummary(LocalFolderId("primary", "Movies"), "Movies", "1 个视频")
        val sdRoot = LocalFolderSummary(LocalFolderId("sd01", ""), "外部存储（SD01）", "2 个视频")
        val rootVideo = sampleLocalVideo("root.mp4", "")
        val model = createViewModel()
        try {
            compose.setContent {
                val actionsState by model.uiState.collectAsState()
                FileBrowserActionsRenderer(actionsState, model::dispatch) { openMenu ->
                    HomeScreen(
                        state =
                            HomeState(
                                folders = listOf(movies, sdRoot),
                                videos = listOf(rootVideo),
                                permission = MediaPermissionState.ALL_FILES,
                                loading = false,
                            ),
                        onIntent = {},
                        refreshing = false,
                        onRefresh = {},
                        onLongPressLocalTarget = openMenu,
                    )
                }
            }

            compose.onNodeWithText("外部存储（SD01）").performTouchInput { longClick() }
            compose.onNodeWithText("删除文件夹").assertDoesNotExist()

            compose.onNodeWithText("Movies").performTouchInput { longClick() }
            compose.onNodeWithText("删除文件夹").assertIsDisplayed()
            compose.onNodeWithText("重命名").assertIsDisplayed()
            model.dispatch(BrowserActionsIntent.Dismiss)

            compose.onNodeWithText("root.mp4").performTouchInput { longClick() }
            compose.onNodeWithText("删除文件").assertIsDisplayed()
            compose.onNodeWithText("添加到播放列表").assertIsDisplayed()
        } finally {
            model.viewModelScope.cancel()
        }
    }

    private fun auditReadableActions(screen: String) {
        val action = hasClickAction() or SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)
        val nodes = compose.onAllNodes(action).fetchSemanticsNodes()
        assertTrue("$screen 缺少可操作节点", nodes.isNotEmpty())
        for (node in nodes) {
            val values = node.config
            val text = values.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.isNotBlank() }
            val description = values.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.isNotBlank() }
            assertTrue("$screen 存在未命名的可操作节点，id=${node.id}", text || description)
        }
    }

    private fun createViewModel(
        fileManager: LocalFileManagementRepository = UiFakeFileManager(),
        playlists: PlaylistRepository = UiFakePlaylistRepository(),
    ): FileBrowserActionsViewModel {
        val mediaInfo =
            object : MediaInfoRepository {
                override suspend fun inspect(
                    source: MediaSource,
                    locationHint: String?,
                ): MediaDetailsInfo =
                    MediaDetailsInfo(
                        displayName = source.displayName,
                        location = locationHint ?: "内置存储/Movies/${source.displayName}",
                        sizeBytes = source.signature.sizeBytes,
                        lastModifiedEpochMs = source.signature.lastModifiedEpochMs,
                        durationMs = 125_000L,
                        containerFormat = "Matroska / WebM",
                        videoTracks = listOf("HEVC · 1920×1080 · 24 fps"),
                        audioTracks = listOf("中文 · AAC · 立体声 (2 声道) · 48 kHz"),
                    )
            }
        val permissions =
            object : MediaPermissionGateway {
                override fun supportsSpecialAllFilesAccess(): Boolean = true

                override fun currentState(): MediaPermissionState = MediaPermissionState.ALL_FILES

                override fun hasWriteFilesAccess(): Boolean = true

                override fun usesLegacyWritePermission(): Boolean = false

                override fun requestedPermissions(): Array<String> = emptyArray()

                override fun hasRequestedBefore(): Boolean = false

                override fun markRequested() = Unit

                override fun canRequestDialog(activity: Activity?): Boolean = true
            }
        return FileBrowserActionsViewModel(fileManager, mediaInfo, playlists, permissions) { "测试 NAS" }
    }

    private fun sampleLocalVideo(
        name: String,
        dir: String,
    ): MediaSource.LocalVideo {
        val id = CanonicalFileIdentity("primary", dir, name)
        return MediaSource.LocalVideo(
            mediaKey = id.key(),
            displayName = name,
            signature = ContentSignature(10_485_760L, 1_700_000_000_000L),
            playbackUri = "content://video/$name",
            canonicalIdentity = id,
            safParentTreeUri = null,
            durationMs = 125_000L,
        )
    }

    /** 供界面测试记录文件重命名、删除和目录传输的内存仓库替身。 */
    private class UiFakeFileManager(
        private val roots: List<LocalDirectoryNode> = listOf(LocalDirectoryNode(LocalFolderId("primary", ""), "内置存储")),
        private val children: MutableMap<LocalFolderId, List<LocalDirectoryNode>> = mutableMapOf(),
    ) : LocalFileManagementRepository {
        val deletedVideos = mutableListOf<String>()
        val renamedVideos = mutableListOf<String>()
        val transferredVideos = mutableListOf<Triple<String, LocalFolderId, FileTransferMode>>()

        override suspend fun canWriteInto(directory: LocalFolderId): Boolean = true

        override suspend fun canModifyFolder(folder: LocalFolderId): Boolean = folder.relativePath.isNotEmpty()

        override suspend fun listWritableRoots(): List<LocalDirectoryNode> = roots

        override suspend fun listSubdirectories(parent: LocalFolderId): List<LocalDirectoryNode> = children[parent].orEmpty()

        override suspend fun createDirectory(
            parent: LocalFolderId,
            name: String,
        ): FileOperationResult = FileOperationResult.Success

        override suspend fun renameVideo(
            video: MediaSource.LocalVideo,
            parentFolder: LocalFolderId,
            newName: String,
        ): FileOperationResult {
            renamedVideos += newName
            return FileOperationResult.Success
        }

        override suspend fun renameFolder(
            folder: LocalFolderId,
            newName: String,
        ): FileOperationResult = FileOperationResult.Success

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

    /** 供界面测试验证添加到已有播放列表和新建播放列表的内存仓库替身。 */
    private class UiFakePlaylistRepository(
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
            return 2L
        }

        override suspend fun add(
            playlistId: Long,
            source: MediaSource,
        ): Long {
            addedItems += playlistId to source.mediaKey
            return 3L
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
