package com.unscientificjszhai.justplayer.ui.home

import android.app.Activity
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionGateway
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.FileSortDirection
import com.unscientificjszhai.justplayer.domain.model.FileSortField
import com.unscientificjszhai.justplayer.domain.model.FileSortOption
import com.unscientificjszhai.justplayer.domain.model.LocalBrowserContents
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.StoredWatchProgress
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.repository.WatchHistoryRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 验证首页视图模型在启动时自动尝试弹窗请求权限及不可弹窗时不主动跳转设置的策略。 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val mainDispatcher = UnconfinedTestDispatcher()

    /** 将主协程调度器替换为即时测试调度器以便同步收集状态与一次性副作用。 */
    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    /** 测试结束后恢复默认主协程调度器。 */
    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /** 处于未授权且系统允许弹窗状态时，首次进入首页自动发出一次权限申请，同会话再次刷新不再重复申请。 */
    @Test
    fun startupEnsureLoaded_requestsPermissionOnceWhenDeniedAndDialogAllowed() =
        runTest {
            val permissions =
                FakePermissions(state = MediaPermissionState.DENIED, requested = listOf("android.permission.READ_MEDIA_VIDEO"))
            val library = FakeLibrary()
            val model = HomeViewModel(library, permissions, FakeThumbnails())
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertEquals(listOf(HomeEffect.RequestPermission(listOf("android.permission.READ_MEDIA_VIDEO"))), effects)
            assertTrue(permissions.hasRequestedBefore())
            assertEquals(1, library.refreshCount)

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertEquals(1, effects.size)
            assertEquals(2, library.refreshCount)
            collector.cancel()
        }

    /** 处于未授权但系统限制无法弹窗时，首次进入首页不请求权限也不主动打开系统设置，并更新底部提醒状态。 */
    @Test
    fun startupEnsureLoaded_doesNotOpenSettingsWhenDialogBlocked() =
        runTest {
            val permissions =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    legacyStorage = true,
                    requestedBefore = true,
                )
            val model = HomeViewModel(FakeLibrary(), permissions, FakeThumbnails())
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = false))

            assertTrue(effects.isEmpty())
            assertFalse(model.uiState.value.canRequestDialog)
            assertTrue(model.uiState.value.usesLegacyStoragePermission)
            collector.cancel()
        }

    /** 处于部分授权状态时，启动仅刷新本地索引，不主动打扰用户弹出授权窗口。 */
    @Test
    fun startupEnsureLoaded_skipsAutoPromptWhenPartiallyGranted() =
        runTest {
            val permissions = FakePermissions(state = MediaPermissionState.PARTIAL)
            val library = FakeLibrary()
            val model = HomeViewModel(library, permissions, FakeThumbnails())
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))

            assertTrue(effects.isEmpty())
            assertEquals(1, library.refreshCount)
            collector.cancel()
        }

    /** 在首页切换排序方式后，全局设置同步更新，首页目录按规则重排（按大小时保持名称正序）且直属视频按所选字段与方向重排。 */
    @Test
    fun changeSort_updatesSettingsAndReordersHomeFoldersAndVideosWithoutRescanning() =
        runTest {
            val folders =
                listOf(
                    LocalFolderSummary(LocalFolderId("primary", "Alpha"), "Alpha", "1 个视频", createdAtEpochMs = 100L),
                    LocalFolderSummary(LocalFolderId("primary", "Zulu"), "Zulu", "2 个视频", createdAtEpochMs = 300L),
                )
            val videos =
                listOf(
                    localVideo("a.mp4", size = 100L, created = 300L),
                    localVideo("z.mp4", size = 500L, created = 100L),
                )
            val library = FakeLibrary(LocalLibrary(homeContents = LocalBrowserContents(folders = folders, videos = videos)))
            val settings = SettingsRepository.inMemory()
            val model = HomeViewModel(library, FakePermissions(MediaPermissionState.FULL), FakeThumbnails(), settings)

            assertEquals(listOf("Alpha", "Zulu"), model.uiState.value.folders.map { it.title })
            assertEquals(listOf("a.mp4", "z.mp4"), model.uiState.value.videos.map { it.displayName })

            val bySizeDesc = FileSortOption(FileSortField.SIZE, FileSortDirection.DESCENDING)
            model.dispatch(HomeIntent.ChangeSort(bySizeDesc))
            assertEquals(bySizeDesc, settings.settings.first().appearance.fileSort)
            assertEquals(bySizeDesc, model.uiState.value.sortOption)
            assertEquals(listOf("Alpha", "Zulu"), model.uiState.value.folders.map { it.title })
            assertEquals(listOf("z.mp4", "a.mp4"), model.uiState.value.videos.map { it.displayName })
            assertEquals(0, library.refreshCount)

            val byCreatedDesc = FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.DESCENDING)
            model.dispatch(HomeIntent.ChangeSort(byCreatedDesc))
            assertEquals(listOf("Zulu", "Alpha"), model.uiState.value.folders.map { it.title })
            assertEquals(listOf("a.mp4", "z.mp4"), model.uiState.value.videos.map { it.displayName })
        }

    /** 验证首页直属视频实时同步观看中途进度，并在播完、文件签名被替换及清空观看历史后自动隐藏进度条。 */
    @Test
    fun watchProgress_tracksInProgressVideosAndHidesCompletedReplacedOrClearedEntries() =
        runTest {
            val activeVideo = localVideo("active.mp4", size = 500L, created = 2_000L)
            val replacedVideo = localVideo("replaced.mp4", size = 800L, created = 3_000L)
            val unwatchedVideo = localVideo("unwatched.mp4", size = 300L, created = 1_000L)
            val library =
                FakeLibrary(
                    LocalLibrary(
                        homeContents = LocalBrowserContents(videos = listOf(activeVideo, replacedVideo, unwatchedVideo)),
                    ),
                )
            val history =
                WatchHistoryRepository.inMemory(
                    mapOf(
                        activeVideo.mediaKey to
                            StoredWatchProgress(
                                positionMs = 250L,
                                durationMs = 1_000L,
                                signature = activeVideo.signature,
                            ),
                        replacedVideo.mediaKey to
                            StoredWatchProgress(
                                positionMs = 400L,
                                durationMs = 1_000L,
                                signature = replacedVideo.signature.copy(sizeBytes = 999L),
                            ),
                    ),
                )
            val model = HomeViewModel(library, FakePermissions(MediaPermissionState.FULL), FakeThumbnails(), watchHistory = history)

            assertEquals(0.25f, model.uiState.value.watchProgress[activeVideo.mediaKey]!!, 0.0001f)
            assertFalse(replacedVideo.mediaKey in model.uiState.value.watchProgress)
            assertFalse(unwatchedVideo.mediaKey in model.uiState.value.watchProgress)

            val activeSession = history.open(activeVideo, ResumePolicy.DIRECT_RESUME)
            history.save(activeSession, positionMs = 600L, durationMs = 1_000L)
            assertEquals(0.6f, model.uiState.value.watchProgress[activeVideo.mediaKey]!!, 0.0001f)

            history.save(activeSession, positionMs = 1_000L, durationMs = 1_000L, completed = true)
            assertFalse(activeVideo.mediaKey in model.uiState.value.watchProgress)

            val unwatchedSession = history.open(unwatchedVideo, ResumePolicy.DIRECT_RESUME)
            history.save(unwatchedSession, positionMs = 500L, durationMs = 1_000L)
            assertEquals(0.5f, model.uiState.value.watchProgress[unwatchedVideo.mediaKey]!!, 0.0001f)

            history.clearProgress()
            assertTrue(model.uiState.value.watchProgress.isEmpty())
        }

    private fun localVideo(
        name: String,
        size: Long,
        created: Long,
    ): MediaSource.LocalVideo {
        val identity = CanonicalFileIdentity("primary", "", name)
        return MediaSource.LocalVideo(
            mediaKey = identity.key(),
            displayName = name,
            signature = ContentSignature(size, created),
            playbackUri = "content://video/$name",
            canonicalIdentity = identity,
            safParentTreeUri = null,
            durationMs = 1_000L,
            createdAtEpochMs = created,
        )
    }

    /** 模拟媒体权限网关的测试替身。 */
    private class FakePermissions(
        private var state: MediaPermissionState,
        private val legacyStorage: Boolean = false,
        private val requested: List<String> = emptyList(),
        private var requestedBefore: Boolean = false,
    ) : MediaPermissionGateway {
        override fun usesLegacyStoragePermission(): Boolean = legacyStorage

        override fun currentState(): MediaPermissionState = state

        override fun requestedPermissions(): Array<String> = requested.toTypedArray()

        override fun hasRequestedBefore(): Boolean = requestedBefore

        override fun markRequested() {
            requestedBefore = true
        }

        override fun canRequestDialog(activity: Activity?): Boolean = !requestedBefore
    }

    /** 模拟本地媒体仓库并统计刷新次数的测试替身。 */
    private class FakeLibrary(
        initial: LocalLibrary = LocalLibrary(),
    ) : LocalMediaRepository {
        var refreshCount = 0
        override val library = MutableStateFlow(initial)

        override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? = null

        override fun refresh() {
            refreshCount += 1
        }
    }

    /** 始终返回空缩略图的测试替身。 */
    private class FakeThumbnails : LocalThumbnailRepository {
        override suspend fun load(
            mediaKey: String,
            playbackUri: String,
            lastModified: Long,
            sizeBytes: Long,
        ) = null
    }
}
