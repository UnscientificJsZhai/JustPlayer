package com.unscientificjszhai.justplayer.ui.browser

import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalBrowserContents
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.ui.ViewModelTestRule
import com.unscientificjszhai.justplayer.ui.navigation.LocalFolderRoute
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

/** 验证本地目录视图模型在已有缓存快照进入、权限变更及手动下拉时的刷新行为。 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocalFolderViewModelTest {
    private val mainDispatcher = UnconfinedTestDispatcher()

    @get:Rule
    val models = ViewModelTestRule(mainDispatcher)

    private val folderId = LocalFolderId("primary", "Movies")

    private fun createViewModel(repository: FakeLocalMediaRepository): LocalFolderViewModel =
        LocalFolderViewModel(
            LocalFolderRoute(folderId.bucketKey, folderId.relativePath, "影片"),
            repository,
            FakeThumbnails(),
        ).also(models::track)

    /** 仓库已缓存目标目录内容时，进入目录直接展示条目且 `EnsureLoaded` 不会触发二次重扫。 */
    @Test
    fun enterDirectory_displaysCachedLibraryEntriesWithoutRescanOnEnsureLoaded() =
        runTest(mainDispatcher) {
            val childFolder = LocalFolderSummary(LocalFolderId("primary", "Movies/SciFi"), "SciFi", "1 个视频")
            val video = sampleVideo("demo.mp4")
            val cached =
                LocalLibrary(
                    byFolder = mapOf(folderId to LocalBrowserContents(folders = listOf(childFolder), videos = listOf(video))),
                )
            val repository = FakeLocalMediaRepository(cached, initialPermission = MediaPermissionState.ALL_FILES)

            val model = createViewModel(repository)

            assertFalse(model.uiState.value.loading)
            assertFalse(model.uiState.value.refreshing)
            assertEquals(listOf("SciFi", "demo.mp4"), model.uiState.value.entries.map { it.title })

            model.dispatch(FolderIntent.EnsureLoaded)
            model.dispatch(FolderIntent.EnsureLoaded)

            assertEquals(0, repository.refreshCount)
            assertFalse(model.uiState.value.refreshing)
        }

    /** 权限状态在系统设置中发生变化后再次分发 `EnsureLoaded`，应精准触发一次重扫，后续不再重复触发。 */
    @Test
    fun ensureLoaded_afterPermissionChanged_refreshesOnce() =
        runTest(mainDispatcher) {
            val repository = FakeLocalMediaRepository(LocalLibrary(), initialPermission = MediaPermissionState.PARTIAL_MEDIA)
            val model = createViewModel(repository)

            model.dispatch(FolderIntent.EnsureLoaded)
            assertEquals(0, repository.refreshCount)

            repository.currentPermission = MediaPermissionState.ALL_FILES
            model.dispatch(FolderIntent.EnsureLoaded)
            assertEquals(1, repository.refreshCount)

            model.dispatch(FolderIntent.EnsureLoaded)
            assertEquals(1, repository.refreshCount)
        }

    /** 用户手动下拉刷新目录时，即使权限未发生变化也应立即触发本地仓库重扫。 */
    @Test
    fun manualRefresh_alwaysTriggersRepositoryRefresh() =
        runTest(mainDispatcher) {
            val repository = FakeLocalMediaRepository(LocalLibrary(), initialPermission = MediaPermissionState.ALL_FILES)
            val model = createViewModel(repository)

            model.dispatch(FolderIntent.Refresh)
            model.dispatch(FolderIntent.Refresh)

            assertEquals(2, repository.refreshCount)
        }

    private fun sampleVideo(name: String): MediaSource.LocalVideo {
        val identity = CanonicalFileIdentity(folderId.bucketKey, folderId.relativePath, name)
        return MediaSource.LocalVideo(
            mediaKey = identity.key(),
            displayName = name,
            signature = ContentSignature(sizeBytes = 1024L, lastModifiedEpochMs = 1_000L),
            playbackUri = "content://video/$name",
            canonicalIdentity = identity,
            safParentTreeUri = null,
            durationMs = 10_000L,
            createdAtEpochMs = 1_000L,
        )
    }

    /** 记录强制刷新与按权限变更刷新的本地媒体仓库测试替身。 */
    private class FakeLocalMediaRepository(
        initial: LocalLibrary,
        initialPermission: MediaPermissionState,
    ) : LocalMediaRepository {
        var currentPermission: MediaPermissionState = initialPermission
        var refreshCount = 0
        private var lastScannedPermission: MediaPermissionState = initialPermission
        override val library = MutableStateFlow(initial)
        override val scanning = MutableStateFlow(false)

        override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? = null

        override fun refresh() {
            lastScannedPermission = currentPermission
            refreshCount += 1
        }

        override fun refreshIfPermissionChanged() {
            val current = currentPermission
            if (lastScannedPermission != current) {
                lastScannedPermission = current
                refreshCount += 1
            }
        }
    }

    /** 始终返回空缩略图的本地缩略图仓库测试替身。 */
    private class FakeThumbnails : LocalThumbnailRepository {
        override suspend fun load(
            mediaKey: String,
            playbackUri: String,
            lastModified: Long,
            sizeBytes: Long,
        ) = null
    }
}
