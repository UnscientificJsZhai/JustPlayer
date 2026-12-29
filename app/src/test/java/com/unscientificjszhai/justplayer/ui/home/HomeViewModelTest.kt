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
import com.unscientificjszhai.justplayer.domain.model.PerMediaMemory
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.StoredWatchProgress
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.domain.repository.PlaybackSessionRecord
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.repository.WatchHistoryRepository
import com.unscientificjszhai.justplayer.ui.ViewModelTestRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** 验证首页的分级权限引导、本地索引刷新及根目录内容。 */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val mainDispatcher = UnconfinedTestDispatcher()

    @get:Rule
    val models = ViewModelTestRule(mainDispatcher)

    private fun createViewModel(
        library: FakeLibrary,
        permissions: FakePermissions,
        settings: SettingsRepository = SettingsRepository.inMemory(),
        watchHistory: WatchHistoryRepository = WatchHistoryRepository.inMemory(),
    ): HomeViewModel {
        library.bindPermission(permissions::currentState)
        return HomeViewModel(library, permissions, FakeThumbnails(), settings, watchHistory).also(models::track)
    }

    /** 首页已有索引时，刷新状态完全跟随本地扫描：手动重扫较慢也不会超时清除，期间保留目录，扫描结束即清除。 */
    @Test
    fun rescanningCachedIndex_tracksScanUntilItFinishesWithoutNewResults() =
        runTest(mainDispatcher) {
            val folder = LocalFolderSummary(LocalFolderId("primary", "Movies"), "影片", "")
            val library = FakeLibrary(LocalLibrary(homeContents = LocalBrowserContents(folders = listOf(folder))))
            val model = createViewModel(library, FakePermissions(MediaPermissionState.ALL_FILES))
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
        runTest(mainDispatcher) {
            val mediaPerms = listOf("android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
            val permissions =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = true,
                    requested = mediaPerms,
                )
            val library = FakeLibrary()
            val model = createViewModel(library, permissions)
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertTrue(model.uiState.value.showAllFilesRationaleDialog)
            assertTrue(permissions.hasRequestedAllFilesBefore())
            assertTrue(effects.isEmpty())
            assertEquals(0, library.refreshCount)

            model.dispatch(HomeIntent.ConfirmAllFilesAccess)
            assertFalse(model.uiState.value.showAllFilesRationaleDialog)
            assertEquals(listOf(HomeEffect.OpenAllFilesAccessSettings), effects)

            model.dispatch(HomeIntent.AllFilesSettingsReturned(canRequestDialog = true))
            assertEquals(
                listOf(HomeEffect.OpenAllFilesAccessSettings, HomeEffect.RequestPermission(mediaPerms)),
                effects,
            )
            assertTrue(permissions.hasRequestedBefore())
            assertEquals(0, library.refreshCount)
            collector.cancel()
        }

    /** Android 11+ 从所有文件权限设置页开启权限返回后，同步为 ALL_FILES 且不再降级弹出媒体权限框。 */
    @Test
    fun allFilesSettingsReturned_skipsMediaFallbackWhenAllFilesGranted() =
        runTest(mainDispatcher) {
            val permissions =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = true,
                    requested = listOf("android.permission.READ_MEDIA_VIDEO"),
                )
            val library = FakeLibrary()
            val model = createViewModel(library, permissions)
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

    /** 从设置返回时已获部分媒体授权，虽然仍可弹窗调整授权范围，也不应自动再次请求权限。 */
    @Test
    fun allFilesSettingsReturned_skipsMediaFallbackWhenPartialMediaGranted() =
        runTest(mainDispatcher) {
            val permissions = FakePermissions(MediaPermissionState.DENIED, requested = listOf("android.permission.READ_MEDIA_VIDEO"))
            val model = createViewModel(FakeLibrary(), permissions)
            val effects = mutableListOf<HomeEffect>()
            backgroundScope.launch(mainDispatcher) { model.effect.collect { effects += it } }
            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            model.dispatch(HomeIntent.ConfirmAllFilesAccess)
            permissions.state = MediaPermissionState.PARTIAL_MEDIA
            model.dispatch(HomeIntent.AllFilesSettingsReturned(canRequestDialog = true))
            testScheduler.runCurrent()

            assertEquals(MediaPermissionState.PARTIAL_MEDIA, model.uiState.value.permission)
            assertTrue(model.uiState.value.canRequestDialog)
            assertFalse(permissions.hasRequestedBefore())
            assertEquals(listOf(HomeEffect.OpenAllFilesAccessSettings), effects)
        }

    /** Android 11+ 在引导框选择仅授权读取视频时，关闭引导框并立即降级拉起系统媒体权限弹窗。 */
    @Test
    fun rationaleFallbackButton_requestsMediaPermissionImmediately() =
        runTest(mainDispatcher) {
            val mediaPerms = listOf("android.permission.READ_MEDIA_VIDEO")
            val permissions =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = true,
                    requested = mediaPerms,
                )
            val model = createViewModel(FakeLibrary(), permissions)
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
        runTest(mainDispatcher) {
            val mediaPerms = listOf("android.permission.READ_MEDIA_VIDEO")
            val promptable =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = true,
                    requested = mediaPerms,
                    requestedAllFilesBefore = true,
                )
            val modelPromptable = createViewModel(FakeLibrary(), promptable)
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
            val modelBlocked = createViewModel(FakeLibrary(), blocked)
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
        runTest(mainDispatcher) {
            val storagePerms = listOf("android.permission.READ_EXTERNAL_STORAGE")
            val permissions =
                FakePermissions(
                    state = MediaPermissionState.DENIED,
                    supportsAllFiles = false,
                    requested = storagePerms,
                )
            val library = FakeLibrary()
            val model = createViewModel(library, permissions)
            val effects = mutableListOf<HomeEffect>()
            val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertFalse(model.uiState.value.showAllFilesRationaleDialog)
            assertFalse(model.uiState.value.supportsSpecialAllFilesAccess)
            assertEquals(listOf(HomeEffect.RequestPermission(storagePerms)), effects)
            assertEquals(0, library.refreshCount)

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertEquals(1, effects.size)
            assertEquals(0, library.refreshCount)
            collector.cancel()
        }

    /** 已处于 ALL_MEDIA 或 PARTIAL_MEDIA 时启动不自动弹窗，且从底栏升级所有文件权限未开启返回时不重复拉起媒体弹窗。 */
    @Test
    fun degradedMediaStates_doNotAutoPromptOnStartupOrRefallbackAfterUpgradeCancel() =
        runTest(mainDispatcher) {
            for (tier in listOf(MediaPermissionState.ALL_MEDIA, MediaPermissionState.PARTIAL_MEDIA)) {
                val permissions =
                    FakePermissions(
                        state = tier,
                        supportsAllFiles = true,
                        requested = listOf("android.permission.READ_MEDIA_VIDEO"),
                    )
                val library = FakeLibrary()
                val model = createViewModel(library, permissions)
                val effects = mutableListOf<HomeEffect>()
                val collector = launch(mainDispatcher) { model.effect.collect { effects += it } }

                model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
                assertTrue(effects.isEmpty())
                assertFalse(model.uiState.value.showAllFilesRationaleDialog)
                assertEquals(0, library.refreshCount)

                model.dispatch(HomeIntent.RequestAllFilesAccess(fallbackToMediaOnReturn = false))
                model.dispatch(HomeIntent.AllFilesSettingsReturned(canRequestDialog = true))
                assertEquals(listOf(HomeEffect.OpenAllFilesAccessSettings), effects)
                assertEquals(tier, model.uiState.value.permission)
                assertEquals(0, library.refreshCount)
                collector.cancel()
            }
        }

    /** 权限未发生变化时重复触发 `EnsureLoaded` 不应重扫本地库；当权限变更后再触发时仅精准刷新一次。 */
    @Test
    fun ensureLoaded_whenPermissionUnchanged_skipsRedundantRefreshUntilPermissionChanges() =
        runTest(mainDispatcher) {
            val permissions = FakePermissions(MediaPermissionState.PARTIAL_MEDIA)
            val library = FakeLibrary()
            val model = createViewModel(library, permissions)

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = true))
            assertEquals(0, library.refreshCount)

            permissions.state = MediaPermissionState.ALL_FILES
            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = false))
            assertEquals(MediaPermissionState.ALL_FILES, model.uiState.value.permission)
            assertEquals(1, library.refreshCount)

            model.dispatch(HomeIntent.EnsureLoaded(canRequestDialog = false))
            assertEquals(1, library.refreshCount)
        }

    /** 运行时权限回调返回 `PARTIAL_MEDIA` 时即使枚举未变也强制重扫以纳入新选视频；仍为 `DENIED` 时不触发无效重扫。 */
    @Test
    fun mediaPermissionReturned_partialMediaReselection_forcesRefresh() =
        runTest(mainDispatcher) {
            val deniedPermissions = FakePermissions(MediaPermissionState.DENIED)
            val deniedLibrary = FakeLibrary()
            val deniedModel = createViewModel(deniedLibrary, deniedPermissions)

            deniedModel.dispatch(HomeIntent.MediaPermissionReturned(canRequestDialog = true))
            assertEquals(0, deniedLibrary.refreshCount)

            deniedPermissions.state = MediaPermissionState.ALL_MEDIA
            deniedModel.dispatch(HomeIntent.MediaPermissionReturned(canRequestDialog = false))
            assertEquals(1, deniedLibrary.refreshCount)

            val partialPermissions = FakePermissions(MediaPermissionState.PARTIAL_MEDIA)
            val partialLibrary = FakeLibrary()
            val partialModel = createViewModel(partialLibrary, partialPermissions)

            partialModel.dispatch(HomeIntent.MediaPermissionReturned(canRequestDialog = true))
            assertEquals(MediaPermissionState.PARTIAL_MEDIA, partialModel.uiState.value.permission)
            assertEquals(1, partialLibrary.refreshCount)
        }

    /** 在首页切换排序方式后，全局设置同步更新，首页目录按规则重排（按大小时保持名称正序）且直属视频按所选字段与方向重排。 */
    @Test
    fun changeSort_updatesSettingsAndReordersHomeFoldersAndVideosWithoutRescanning() =
        runTest(mainDispatcher) {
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
            val model = createViewModel(library, FakePermissions(MediaPermissionState.ALL_FILES), settings)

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

    /** 验证首页直属视频实时同步观看中途进度，并在收到已完成标记、文件签名不匹配或清空映射时自动隐藏进度条。 */
    @Test
    fun watchProgress_tracksInProgressVideosAndHidesCompletedReplacedOrClearedEntries() =
        runTest(mainDispatcher) {
            val activeVideo = localVideo("active.mp4", size = 500L, created = 2_000L)
            val replacedVideo = localVideo("replaced.mp4", size = 800L, created = 3_000L)
            val unwatchedVideo = localVideo("unwatched.mp4", size = 300L, created = 1_000L)
            val library =
                FakeLibrary(
                    LocalLibrary(
                        homeContents = LocalBrowserContents(videos = listOf(activeVideo, replacedVideo, unwatchedVideo)),
                    ),
                )
            val activeProgressFlow =
                MutableStateFlow(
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
            val history =
                object : WatchHistoryRepository {
                    override val activeProgress = activeProgressFlow

                    override suspend fun open(
                        source: MediaSource,
                        policy: ResumePolicy,
                    ): PlaybackSessionRecord = throw AssertionError("首页不应打开播放记录")

                    override suspend fun save(
                        record: PlaybackSessionRecord,
                        positionMs: Long,
                        durationMs: Long,
                        completed: Boolean,
                    ): Unit = throw AssertionError("首页不应写入播放进度")

                    override suspend fun remember(
                        record: PlaybackSessionRecord,
                        transform: (PerMediaMemory) -> PerMediaMemory,
                    ): Unit = throw AssertionError("首页不应修改逐媒体记忆")

                    override suspend fun clearProgress(): Unit = throw AssertionError("首页不应主动清空历史")
                }
            val model = createViewModel(library, FakePermissions(MediaPermissionState.ALL_FILES), watchHistory = history)

            assertEquals(0.25f, model.uiState.value.watchProgress[activeVideo.mediaKey]!!, 0.0001f)
            assertFalse(replacedVideo.mediaKey in model.uiState.value.watchProgress)
            assertFalse(unwatchedVideo.mediaKey in model.uiState.value.watchProgress)

            activeProgressFlow.value =
                mapOf(
                    activeVideo.mediaKey to StoredWatchProgress(600L, 1_000L, activeVideo.signature, completed = false),
                    unwatchedVideo.mediaKey to StoredWatchProgress(500L, 1_000L, unwatchedVideo.signature, completed = false),
                )
            assertEquals(0.6f, model.uiState.value.watchProgress[activeVideo.mediaKey]!!, 0.0001f)
            assertEquals(0.5f, model.uiState.value.watchProgress[unwatchedVideo.mediaKey]!!, 0.0001f)

            // 直接向视图模型推送 completed = true 的进度项，验证视图模型自身过滤已完成条目。
            activeProgressFlow.value =
                mapOf(
                    activeVideo.mediaKey to StoredWatchProgress(900L, 1_000L, activeVideo.signature, completed = true),
                    unwatchedVideo.mediaKey to StoredWatchProgress(500L, 1_000L, unwatchedVideo.signature, completed = false),
                )
            assertFalse(activeVideo.mediaKey in model.uiState.value.watchProgress)
            assertEquals(0.5f, model.uiState.value.watchProgress[unwatchedVideo.mediaKey]!!, 0.0001f)

            activeProgressFlow.value = emptyMap()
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
        private var permissionProvider: () -> MediaPermissionState = { MediaPermissionState.ALL_FILES }
        private var lastScannedPermission: MediaPermissionState? = null
        override val library = MutableStateFlow(initial)
        override val scanning = MutableStateFlow(false)

        fun bindPermission(provider: () -> MediaPermissionState) {
            permissionProvider = provider
            lastScannedPermission = provider()
        }

        override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? = null

        override fun refresh() {
            lastScannedPermission = permissionProvider()
            refreshCount += 1
        }

        override fun refreshIfPermissionChanged() {
            val current = permissionProvider()
            val previous = lastScannedPermission
            lastScannedPermission = current
            if (previous != null && previous != current) {
                refreshCount += 1
            }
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
