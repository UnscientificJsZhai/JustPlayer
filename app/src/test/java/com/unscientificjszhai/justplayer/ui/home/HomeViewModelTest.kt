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

/** 验证首页的分级权限引导、本地索引刷新及根目录内容。 */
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

    /** 首页已有索引时，刷新状态完全跟随本地扫描：手动重扫较慢也不会超时清除，期间保留目录，扫描结束即清除。 */
    @Test
    fun rescanningCachedIndex_tracksScanUntilItFinishesWithoutNewResults() =
        runTest {
            val folder = LocalFolderSummary(LocalFolderId("primary", "Movies"), "影片", "")
            val library = FakeLibrary(LocalLibrary(homeContents = LocalBrowserContents(folders = listOf(folder))))
            val model = HomeViewModel(library, FakePermissions(MediaPermissionState.ALL_FILES), FakeThumbnails())
            assertFalse(model.uiState.value.refreshing)

            model.dispatch(HomeIntent.Refresh)
            assertEquals(1, library.refreshCount)
            library.scanning.value = true
            assertTrue(model.uiState.value.refreshing)
            testScheduler.advanceTimeBy(10_000)
            assertTrue(model.uiState.value.refreshing)
            assertEquals(listOf(folder), model.uiState.value.folders)
            library.scanning.value = false
            assertFalse(model.uiState.value.refreshing)
        }

    /** Android 11+ 首次未授权启动时先弹出应用内所有文件权限说明框，确认前往设置且未开启返回后自动降级请求媒体权限。 */
    @Test
    fun android11FirstLaunch_showsAllFilesRationaleAndFallsBackToMediaWhenNotGranted() =
        runTest {
            val mediaPerms = listOf("android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
            val permissions =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = true,
                    requested = mediaPerms,
                )
            val library = FakeLibrary()
            val model = HomeViewModel(library, permissions, FakeThumbnails())
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertTrue(model.uiState.value.showAllFilesRationaleDialog)
            assertTrue(permissions.hasRequestedAllFilesBefore())
            assertTrue(effects.isEmpty())
            assertEquals(1, library.refreshCount)

            model.dispatch(HomeIntent.ConfirmAllFilesAccess)
            assertFalse(model.uiState.value.showAllFilesRationaleDialog)
            assertEquals(listOf(HomeEffect.OpenAllFilesAccessSettings), effects)

            model.dispatch(HomeIntent.AllFilesSettingsReturned(canRequestDialog = true))
            assertEquals(
                listOf(HomeEffect.OpenAllFilesAccessSettings, HomeEffect.RequestPermission(mediaPerms)),
                effects,
            )
            assertTrue(permissions.hasRequestedBefore())
            assertEquals(2, library.refreshCount)
            collector.cancel()
        }

    /** Android 11+ 从所有文件权限设置页开启权限返回后，同步为 ALL_FILES 且不再降级弹出媒体权限框。 */
    @Test
    fun allFilesSettingsReturned_skipsMediaFallbackWhenAllFilesGranted() =
        runTest {
            val permissions =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = true,
                    requested = listOf("android.permission.READ_MEDIA_VIDEO"),
                )
            val library = FakeLibrary()
            val model = HomeViewModel(library, permissions, FakeThumbnails())
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.ConfirmAllFilesAccess)
            permissions.state = MediaPermissionState.ALL_FILES
            model.dispatch(HomeIntent.AllFilesSettingsReturned(canRequestDialog = false))

            assertEquals(MediaPermissionState.ALL_FILES, model.uiState.value.permission)
            assertEquals(listOf(HomeEffect.OpenAllFilesAccessSettings), effects)
            assertEquals(1, library.refreshCount)
            collector.cancel()
        }

    /** Android 11+ 在引导框选择仅授权读取视频时，关闭引导框并立即降级拉起系统媒体权限弹窗。 */
    @Test
    fun rationaleFallbackButton_requestsMediaPermissionImmediately() =
        runTest {
            val mediaPerms = listOf("android.permission.READ_MEDIA_VIDEO")
            val permissions =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = true,
                    requested = mediaPerms,
                )
            val model = HomeViewModel(FakeLibrary(), permissions, FakeThumbnails())
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertTrue(model.uiState.value.showAllFilesRationaleDialog)

            model.dispatch(HomeIntent.FallbackToMediaPermission)
            assertFalse(model.uiState.value.showAllFilesRationaleDialog)
            assertEquals(listOf(HomeEffect.RequestPermission(mediaPerms)), effects)
            collector.cancel()
        }

    /** Android 11+ 次回启动仍未授权且此前已引导过所有文件权限时，若允许弹窗则自动尝试一次运行时媒体权限，不可弹窗则保持静默。 */
    @Test
    fun subsequentDeniedLaunch_promptsRuntimeMediaOnlyWhenDialogAllowed() =
        runTest {
            val mediaPerms = listOf("android.permission.READ_MEDIA_VIDEO")
            val promptable =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = true,
                    requested = mediaPerms,
                    requestedAllFilesBefore = true,
                )
            val modelPromptable = HomeViewModel(FakeLibrary(), promptable, FakeThumbnails())
            val promptEffects = mutableListOf<HomeEffect>()
            val c1 = launch(mainDispatcher) { modelPromptable.effect.collect { promptEffects += it } }

            modelPromptable.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertFalse(modelPromptable.uiState.value.showAllFilesRationaleDialog)
            assertEquals(listOf(HomeEffect.RequestPermission(mediaPerms)), promptEffects)
            c1.cancel()

            val blocked =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = true,
                    requested = mediaPerms,
                    requestedAllFilesBefore = true,
                    requestedBefore = true,
                )
            val modelBlocked = HomeViewModel(FakeLibrary(), blocked, FakeThumbnails())
            val blockedEffects = mutableListOf<HomeEffect>()
            val c2 = launch(mainDispatcher) { modelBlocked.effect.collect { blockedEffects += it } }

            modelBlocked.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = false))
            assertTrue(blockedEffects.isEmpty())
            assertFalse(modelBlocked.uiState.value.canRequestDialog)
            assertFalse(modelBlocked.uiState.value.showAllFilesRationaleDialog)
            c2.cancel()
        }

    /** Android 10（不支持特殊所有文件权限页）首次未授权启动时直接拉起存储运行时权限弹窗，同会话再次刷新不再重复申请。 */
    @Test
    fun android10StartupEnsureLoaded_requestsLegacyStoragePermissionDirectlyOnce() =
        runTest {
            val storagePerms = listOf("android.permission.READ_EXTERNAL_STORAGE")
            val permissions =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = false,
                    requested = storagePerms,
                )
            val library = FakeLibrary()
            val model = HomeViewModel(library, permissions, FakeThumbnails())
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertFalse(model.uiState.value.showAllFilesRationaleDialog)
            assertFalse(model.uiState.value.supportsSpecialAllFilesAccess)
            assertEquals(listOf(HomeEffect.RequestPermission(storagePerms)), effects)
            assertEquals(1, library.refreshCount)

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertEquals(1, effects.size)
            assertEquals(2, library.refreshCount)
            collector.cancel()
        }

    /** 已处于 ALL_MEDIA 或 PARTIAL_MEDIA 时启动不自动弹窗，且从底栏升级所有文件权限未开启返回时不重复拉起媒体弹窗。 */
    @Test
    fun degradedMediaStates_doNotAutoPromptOnStartupOrRefallbackAfterUpgradeCancel() =
        runTest {
            for (tier in listOf(MediaPermissionState.ALL_MEDIA, MediaPermissionState.PARTIAL_MEDIA)) {
                val permissions =
                    FakePermissions(
                        state = tier,
                        supportsAllFiles = true,
                        requested = listOf("android.permission.READ_MEDIA_VIDEO"),
                    )
                val library = FakeLibrary()
                val model = HomeViewModel(library, permissions, FakeThumbnails())
                val effects = mutableListOf<HomeEffect>()
                val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

                model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
                assertTrue(effects.isEmpty())
                assertFalse(model.uiState.value.showAllFilesRationaleDialog)
                assertEquals(1, library.refreshCount)

                model.dispatch(HomeIntent.RequestAllFilesAccess(fallbackToMediaOnReturn = false))
                model.dispatch(HomeIntent.AllFilesSettingsReturned(canRequestDialog = true))
                assertEquals(listOf(HomeEffect.OpenAllFilesAccessSettings), effects)
                assertEquals(tier, model.uiState.value.permission)
                collector.cancel()
            }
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
            val model = HomeViewModel(library, FakePermissions(MediaPermissionState.ALL_FILES), FakeThumbnails(), settings)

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
            val model = HomeViewModel(library, FakePermissions(MediaPermissionState.ALL_FILES), FakeThumbnails(), watchHistory = history)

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
        var state: MediaPermissionState,
        private val supportsAllFiles: Boolean = true,
        private val requested: List<String> = emptyList(),
        private var requestedAllFilesBefore: Boolean = false,
        private var requestedBefore: Boolean = false,
    ) : MediaPermissionGateway {
        override fun supportsSpecialAllFilesAccess(): Boolean = supportsAllFiles

        override fun currentState(): MediaPermissionState = state

        override fun requestedPermissions(): Array<String> = requested.toTypedArray()

        override fun hasRequestedAllFilesBefore(): Boolean = requestedAllFilesBefore

        override fun markAllFilesRequested() {
            requestedAllFilesBefore = true
        }

        override fun hasRequestedBefore(): Boolean = requestedBefore

        override fun markRequested() {
            requestedBefore = true
        }

        override fun canRequestDialog(activity: Activity?): Boolean =
            when (state) {
                MediaPermissionState.PARTIAL_MEDIA -> true
                MediaPermissionState.ALL_FILES, MediaPermissionState.ALL_MEDIA -> false
                MediaPermissionState.DENIED -> !requestedBefore
            }
    }

    /** 模拟本地媒体仓库并统计刷新次数的测试替身。 */
    private class FakeLibrary(
        initial: LocalLibrary = LocalLibrary(),
    ) : LocalMediaRepository {
        var refreshCount = 0
        override val library = MutableStateFlow(initial)
        override val scanning = MutableStateFlow(false)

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
