package com.unscientificjszhai.justplayer.ui.browser

import android.content.Context
import android.os.Build
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.FileSortDirection
import com.unscientificjszhai.justplayer.domain.model.FileSortField
import com.unscientificjszhai.justplayer.domain.model.FileSortOption
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LocalBrowserContents
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LanThumbnailRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.ui.home.HomeIntent
import com.unscientificjszhai.justplayer.ui.home.HomeScreen
import com.unscientificjszhai.justplayer.ui.home.HomeState
import com.unscientificjszhai.justplayer.ui.lan.LanFolderGrid
import com.unscientificjszhai.justplayer.ui.lan.LanFolderViewModel
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** 验证顶栏排序菜单在本地目录、局域网目录和首页中的展示、选中态、跨页面同步与滚动归顶行为。 */
class FileSortMenuTest {
    @get:Rule
    val compose = createComposeRule()

    private fun stateDescription(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)

    /** 在本地目录切换排序后验证列表重排与无障碍状态更新，切换到共享同一设置仓库的局域网目录后再切换排序且不重复请求网络。 */
    @Test
    fun sortMenu_reordersLocalAndLanFoldersAndSharesGlobalSettingWithoutRefetching() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (Build.VERSION.SDK_INT >= 37) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                context.packageName,
                LanPermissionManager.PERMISSION,
            )
        }
        val settings = SettingsRepository.inMemory()
        val folderId = LocalFolderId("primary", "Movies")
        val localContents =
            LocalBrowserContents(
                folders =
                    listOf(
                        LocalFolderSummary(LocalFolderId("primary", "Movies/Beta"), "Beta", "1 个视频", createdAtEpochMs = 100L),
                        LocalFolderSummary(LocalFolderId("primary", "Movies/Alpha"), "Alpha", "1 个视频", createdAtEpochMs = 300L),
                    ),
                videos =
                    listOf(
                        localVideo("small.mp4", size = 100L, created = 300L),
                        localVideo("large.mp4", size = 900L, created = 100L),
                    ),
            )
        val localRepo =
            object : LocalMediaRepository {
                override val library = MutableStateFlow(LocalLibrary(byFolder = mapOf(folderId to localContents)))

                override suspend fun resolveVideo(mediaKey: String) = null

                override fun refresh() = Unit
            }
        val localThumbnails =
            object : LocalThumbnailRepository {
                override suspend fun load(
                    mediaKey: String,
                    playbackUri: String,
                    lastModified: Long,
                    sizeBytes: Long,
                ) = null
            }
        val localModel =
            LocalFolderViewModel(
                SavedStateHandle(mapOf("bucketKey" to "primary", "currentRelativePath" to "Movies", "title" to "本地电影")),
                localRepo,
                localThumbnails,
                settings,
            )

        var lanListCalls = 0
        val lanBrowser =
            object : LanFileBrowserRepository {
                override suspend fun list(
                    serverId: String,
                    relativePath: String,
                ): List<LanRemoteNode> {
                    lanListCalls += 1
                    return listOf(
                        LanRemoteNode("SubB", "SubB", directory = true, sizeBytes = 0L, lastModifiedEpochMs = 10L, createdAtEpochMs = 100L),
                        LanRemoteNode("SubA", "SubA", directory = true, sizeBytes = 0L, lastModifiedEpochMs = 20L, createdAtEpochMs = 300L),
                        LanRemoteNode(
                            relativePath = "lan-small.mp4",
                            name = "lan-small.mp4",
                            directory = false,
                            sizeBytes = 50L,
                            lastModifiedEpochMs = 10L,
                            createdAtEpochMs = 300L,
                        ),
                        LanRemoteNode(
                            relativePath = "lan-big.mp4",
                            name = "lan-big.mp4",
                            directory = false,
                            sizeBytes = 800L,
                            lastModifiedEpochMs = 20L,
                            createdAtEpochMs = 100L,
                        ),
                    )
                }

                override suspend fun open(
                    serverId: String,
                    file: LanRemoteNode,
                ) = error("本测试仅浏览目录")
            }
        val lanThumbnails =
            object : LanThumbnailRepository {
                override suspend fun load(
                    serverId: String,
                    file: LanRemoteNode,
                    visible: Boolean,
                ) = null
            }
        val lanModel =
            LanFolderViewModel(
                SavedStateHandle(mapOf("serverId" to "srv-1", "remotePath" to "", "title" to "共享电影")),
                lanBrowser,
                LanPermissionManager(context),
                lanThumbnails,
                settings,
            )

        var showLan by mutableStateOf(false)
        try {
            compose.setContent {
                if (!showLan) {
                    LocalFolderDestination({}, {}, localModel)
                } else {
                    val lanState by lanModel.uiState.collectAsState()
                    LanFolderGrid(lanState, rememberLazyListState(), lanModel::thumbnail, lanModel::dispatch)
                }
            }

            compose.onNode(hasContentDescription("排序方式") and stateDescription("名称，正序")).assertIsDisplayed().performClick()
            compose.onNode(hasText("名称")).assertIsDisplayed().assertIsSelected()
            compose.onNode(hasText("大小")).assertIsDisplayed().assertIsNotSelected()
            compose.onNode(hasText("创建时间")).assertIsDisplayed().assertIsNotSelected()
            compose.onNode(hasText("正序")).assertIsDisplayed().assertIsSelected()
            compose.onNode(hasText("倒序")).assertIsDisplayed().assertIsNotSelected()

            compose.onNodeWithText("大小").performClick()
            compose.onNode(hasContentDescription("排序方式") and stateDescription("大小，正序")).assertIsDisplayed().performClick()
            compose.onNodeWithText("倒序").performClick()
            compose.onNode(hasContentDescription("排序方式") and stateDescription("大小，倒序")).assertIsDisplayed()

            val alphaTop = compose.onNodeWithText("Alpha").getUnclippedBoundsInRoot().top
            val betaTop = compose.onNodeWithText("Beta").getUnclippedBoundsInRoot().top
            val largeTop = compose.onNodeWithText("large.mp4").getUnclippedBoundsInRoot().top
            val smallTop = compose.onNodeWithText("small.mp4").getUnclippedBoundsInRoot().top
            assertTrue("按大小倒序时文件夹仍保持名称正序", alphaTop < betaTop)
            assertTrue("文件夹应始终排在视频之前", betaTop < largeTop)
            assertTrue("视频应按大小倒序排列", largeTop < smallTop)

            compose.runOnIdle {
                lanModel.dispatch(FolderIntent.EnsureLoaded)
                showLan = true
            }
            compose.waitUntil(5_000) { lanModel.uiState.value.folder.entries.size == 4 }
            assertEquals(1, lanListCalls)
            assertEquals(
                listOf("SubA", "SubB", "lan-big.mp4", "lan-small.mp4"),
                lanModel.uiState.value.folder.entries.map { it.title },
            )

            compose.onNodeWithContentDescription("排序方式").performClick()
            compose.onNodeWithText("创建时间").performClick()
            compose.waitUntil(5_000) {
                lanModel.uiState.value.folder.sortOption == FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.DESCENDING)
            }
            assertEquals("切换排序不应重新拉取局域网目录", 1, lanListCalls)
            assertEquals(
                listOf("SubA", "SubB", "lan-small.mp4", "lan-big.mp4"),
                lanModel.uiState.value.folder.entries.map { it.title },
            )
        } finally {
            localModel.viewModelScope.cancel()
            lanModel.viewModelScope.cancel()
        }
    }

    /** 在首页顶栏点击排序菜单切换创建时间与倒序，验证发出正确的 [HomeIntent.ChangeSort] 且排序状态随之更新。 */
    @Test
    fun homeScreen_exposesSortMenuAndDispatchesChangeSortIntent() {
        var sortOption by mutableStateOf(FileSortOption())
        val received = mutableListOf<HomeIntent>()
        compose.setContent {
            HomeScreen(
                state =
                    HomeState(
                        folders = listOf(LocalFolderSummary(LocalFolderId("primary", "Movies"), "电影", "1 个视频")),
                        permission = MediaPermissionState.ALL_FILES,
                        loading = false,
                        sortOption = sortOption,
                    ),
                onIntent = { intent ->
                    received += intent
                    if (intent is HomeIntent.ChangeSort) {
                        sortOption = intent.sort
                    }
                },
                refreshing = false,
                onRefresh = {},
            )
        }

        compose.onNode(hasContentDescription("排序方式") and stateDescription("名称，正序")).assertIsDisplayed().performClick()
        compose.onNodeWithText("创建时间").performClick()
        compose.onNode(hasContentDescription("排序方式") and stateDescription("创建时间，正序")).assertIsDisplayed().performClick()
        compose.onNodeWithText("倒序").performClick()
        compose.onNode(hasContentDescription("排序方式") and stateDescription("创建时间，倒序")).assertIsDisplayed()

        assertEquals(
            listOf(
                HomeIntent.ChangeSort(FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.ASCENDING)),
                HomeIntent.ChangeSort(FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.DESCENDING)),
            ),
            received,
        )
    }

    /** 在长目录中滚动到中段后切换为倒序，验证列表自动滚回顶部展示倒序后的首项而非跟随旧首项跳至末尾。 */
    @Test
    fun folderScreen_changingSortScrollsBackToTopItem() {
        val ascendingEntries =
            (1..40).map { index ->
                val label = "视频 ${index.toString().padStart(2, '0')}"
                BrowserEntry("video-$index", label, PlayerRoute("local://primary/$index"))
            }
        var sortOption by mutableStateOf(FileSortOption(FileSortField.NAME, FileSortDirection.ASCENDING))
        compose.setContent {
            val entries =
                if (sortOption.direction == FileSortDirection.ASCENDING) {
                    ascendingEntries
                } else {
                    ascendingEntries.reversed()
                }
            FolderScreen(
                state = FolderState("影片", entries = entries, sortOption = sortOption),
                onIntent = { intent ->
                    if (intent is FolderIntent.ChangeSort) {
                        sortOption = intent.sort
                    }
                },
            )
        }

        compose.onNode(hasScrollAction()).performScrollToIndex(20)
        compose.onNodeWithContentDescription("排序方式").performClick()
        compose.onNodeWithText("倒序").performClick()
        compose.onNodeWithText("视频 40").assertIsDisplayed()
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
            durationMs = 1_000L,
            createdAtEpochMs = created,
        )
    }
}
