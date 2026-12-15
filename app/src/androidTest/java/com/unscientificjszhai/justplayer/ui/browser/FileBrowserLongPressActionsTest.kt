package com.unscientificjszhai.justplayer.ui.browser

import android.app.Activity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionGateway
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.FileOperationResult
import com.unscientificjszhai.justplayer.domain.model.FileTransferMode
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
import com.unscientificjszhai.justplayer.ui.navigation.LocalFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** 验证本地目录与首页列表项的长按菜单挂载、无障碍可读性、二次确认删除弹窗及挂载卷根目录长按拦截。 */
class FileBrowserLongPressActionsTest {
    @get:Rule
    val compose = createComposeRule()

    /** 选择目标目录时滚动长列表到末尾，确认无需收起面板就能点击移动和取消操作。 */
    @Test
    fun folderPicker_longDirectoryKeepsActionsReachable() {
        val parent = LocalFolderId("primary", "Movies")
        val children = (1..30).map { LocalDirectoryNode(LocalFolderId("primary", "Archive/$it"), "目录 $it") }
        val dialog =
            BrowserActiveDialog.FolderPicker(
                target = BrowserActionTarget.LocalVideoItem(sampleLocalVideo("clip.mp4", "Movies"), parent),
                mode = FileTransferMode.MOVE,
                roots = emptyList(),
                currentFolder = LocalFolderId("primary", "Archive"),
                currentTitle = "Archive",
                subdirectories = children,
            )
        val actions = mutableListOf<BrowserActionsIntent>()
        compose.setContent { BrowserFolderPickerSheet(dialog, actions::add) }
        compose.onNode(hasScrollToNodeAction()).performScrollToIndex(children.lastIndex)
        compose.onNodeWithText("目录 30").assertIsDisplayed()
        compose.onNodeWithText("移动到此处").assertIsDisplayed().performTouchInput { click() }
        compose.onNodeWithText("取消").assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(BrowserActionsIntent.ConfirmTransfer, BrowserActionsIntent.Dismiss), actions) }
    }

    /** 在本地目录页长按视频和文件夹，分别验证 6 项与 4 项操作菜单、无障碍可读命名以及删除强制二次确认弹窗。 */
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
            compose.onNodeWithText("重命名").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("移动").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("复制").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("添加到播放列表").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("媒体信息").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("删除文件").performScrollTo().assertIsDisplayed()
            auditReadableActions("本地视频长按菜单")

            compose.onNodeWithText("删除文件").performScrollTo().performClick()
            compose.onNodeWithText("确定从设备中永久删除“clip.mp4”吗？此操作无法撤销。").assertIsDisplayed()
            assertEquals("打开二次确认框时不应立即删除文件", 0, fileManager.deletedVideos.size)

            compose.onNodeWithText("取消").performClick()
            assertEquals("取消二次确认后不应删除文件", 0, fileManager.deletedVideos.size)

            compose.onNodeWithText("clip.mp4").performTouchInput { longClick() }
            compose.onNodeWithText("删除文件").performScrollTo().performClick()
            compose.onNodeWithText("删除").performClick()
            compose.waitUntil(5_000) { fileManager.deletedVideos == listOf("clip.mp4") }

            compose.onNodeWithText("Action").performTouchInput { longClick() }
            compose.onNodeWithText("重命名").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("移动").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("复制").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("删除文件夹").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("媒体信息").assertDoesNotExist()
            compose.onNodeWithText("添加到播放列表").assertDoesNotExist()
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
                        onRefresh = {},
                        onLongPressLocalTarget = openMenu,
                    )
                }
            }

            compose.onNodeWithText("外部存储（SD01）").performTouchInput { longClick() }
            compose.onNodeWithText("删除文件夹").assertDoesNotExist()

            compose.onNodeWithText("Movies").performTouchInput { longClick() }
            compose.onNodeWithText("删除文件夹").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("重命名").performScrollTo().assertIsDisplayed()
            model.dispatch(BrowserActionsIntent.Dismiss)

            compose.onNodeWithText("root.mp4").performTouchInput { longClick() }
            compose.onNodeWithText("删除文件").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("添加到播放列表").performScrollTo().assertIsDisplayed()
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

    private fun createViewModel(fileManager: LocalFileManagementRepository = UiFakeFileManager()): FileBrowserActionsViewModel {
        val mediaInfo =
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
                    )
            }
        val playlists =
            object : PlaylistRepository {
                override val playlists: Flow<List<PlaylistSummary>> = emptyFlow()

                override fun items(playlistId: Long): Flow<List<PlaylistItem>> = emptyFlow()

                override suspend fun createAndAdd(
                    name: String,
                    source: MediaSource,
                ): Long = 1L

                override suspend fun add(
                    playlistId: Long,
                    source: MediaSource,
                ): Long = 1L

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

    /** 供界面测试记录文件删除结果的最小内存仓库替身。 */
    private class UiFakeFileManager : LocalFileManagementRepository {
        val deletedVideos = mutableListOf<String>()

        override suspend fun canWriteInto(directory: LocalFolderId): Boolean = true

        override suspend fun canModifyFolder(folder: LocalFolderId): Boolean = folder.relativePath.isNotEmpty()

        override suspend fun listWritableRoots(): List<LocalDirectoryNode> = emptyList()

        override suspend fun listSubdirectories(parent: LocalFolderId): List<LocalDirectoryNode> = emptyList()

        override suspend fun createDirectory(
            parent: LocalFolderId,
            name: String,
        ): FileOperationResult = FileOperationResult.Success

        override suspend fun renameVideo(
            video: MediaSource.LocalVideo,
            parentFolder: LocalFolderId,
            newName: String,
        ): FileOperationResult = FileOperationResult.Success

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
        ): FileOperationResult = FileOperationResult.Success

        override suspend fun transferFolder(
            sourceFolder: LocalFolderId,
            destinationParentFolder: LocalFolderId,
            mode: FileTransferMode,
        ): FileOperationResult = FileOperationResult.Success
    }
}
