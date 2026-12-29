package com.unscientificjszhai.justplayer.ui.browser

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalBrowserContents
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.ui.navigation.LocalFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态 [FolderScreen] 上验证自动加载延迟指示器、手动下拉刷新与空目录提示。 */
@RunWith(AndroidJUnit4::class)
class LocalFolderPermissionRefreshTest {
    @get:Rule
    val compose = createComposeRule()

    private val sampleEntry = BrowserEntry("key", "video.mp4", PlayerRoute("key"))

    /** 自动加载在半秒以内时应继续展示现有条目而不显示刷新指示器。 */
    @Test
    fun folderScreen_autoLoadingUnderHalfSecond_hidesRefreshIndicator() {
        val state = FolderState(title = "影片", entries = listOf(sampleEntry), loading = true)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { FolderScreen(state = state, onIntent = {}) }
            compose.mainClock.advanceTimeBy(448L)

            compose.onNodeWithText("video.mp4").assertIsDisplayed()
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 自动加载超过半秒后应展示不定进度刷新指示器。 */
    @Test
    fun folderScreen_autoLoadingOverHalfSecond_showsRefreshIndicator() {
        val state = FolderState(title = "影片", entries = listOf(sampleEntry), loading = true)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { FolderScreen(state = state, onIntent = {}) }
            compose.mainClock.advanceTimeBy(576L)

            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 手动下拉目录列表时应立即展示刷新指示器并分发 `FolderIntent.Refresh`。 */
    @Test
    fun folderScreen_pullToRefresh_showsIndicatorImmediatelyAndDispatchesRefresh() {
        val intents = mutableListOf<FolderIntent>()
        val state = FolderState(title = "影片", entries = listOf(sampleEntry), loading = false)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { FolderScreen(state = state, onIntent = intents::add) }
            compose.mainClock.advanceTimeByFrame()

            compose.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 96L) }
            compose.mainClock.advanceTimeBy(96L)

            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
            compose.runOnIdle { assertEquals(listOf(FolderIntent.Refresh), intents) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 已完成加载且条目为空时，页面应展示空目录占位提示。 */
    @Test
    fun folderScreen_emptyEntriesWhenNotLoading_showsEmptyDirectoryText() {
        val state = FolderState(title = "影片", entries = emptyList(), loading = false)
        compose.setContent { FolderScreen(state = state, onIntent = {}) }

        compose.onNodeWithText("目录为空").assertIsDisplayed()
    }

    /** 已有缓存索引进入 `LocalFolderDestination` 时，页面恢复后不应触发重扫，也不应展示刷新指示器。 */
    @Test
    fun localFolderDestination_withCachedEntries_doesNotShowRefreshIndicatorAfterResume() {
        val folderId = LocalFolderId("primary", "Movies")
        val identity = CanonicalFileIdentity(folderId.bucketKey, folderId.relativePath, "cached.mp4")
        val video =
            MediaSource.LocalVideo(
                mediaKey = identity.key(),
                displayName = "cached.mp4",
                signature = ContentSignature(sizeBytes = 2048L, lastModifiedEpochMs = 1_000L),
                playbackUri = "content://video/cached.mp4",
                canonicalIdentity = identity,
                safParentTreeUri = null,
                durationMs = 5_000L,
            )
        val repository =
            CachedLocalMediaRepository(
                LocalLibrary(byFolder = mapOf(folderId to LocalBrowserContents(videos = listOf(video)))),
            )
        val model =
            LocalFolderViewModel(
                LocalFolderRoute(folderId.bucketKey, folderId.relativePath, "影片"),
                repository,
                NullLocalThumbnails,
            )
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent { LocalFolderDestination(onOpen = {}, onBack = {}, model = model) }
            compose.mainClock.advanceTimeBy(1_200L)

            compose.onNodeWithText("cached.mp4").assertIsDisplayed()
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
            compose.runOnIdle { assertEquals(0, repository.refreshCount) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 页面在手动下拉或自动加载中途卸载并重新挂载后，应清除旧手动挂起态且新一轮自动加载仍完整保留半秒延迟。 */
    @Test
    fun rememberFileListRefresh_leftCompositionAndReentered_resetsPendingAndPreservesDelay() {
        var visible by mutableStateOf(true)
        var loading by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                val stateHolder = rememberSaveableStateHolder()
                if (visible) {
                    stateHolder.SaveableStateProvider("folder-page") {
                        FolderScreen(
                            state = FolderState(title = "影片", entries = listOf(sampleEntry), loading = loading),
                            onIntent = {},
                        )
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()

            compose.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 96L) }
            compose.mainClock.advanceTimeBy(96L)
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()

            // 模拟手动刷新尚未完成时导航进入子目录（当前页面离开组合树但状态容器保持存活）。
            compose.runOnUiThread { visible = false }
            compose.mainClock.advanceTimeBy(1_000L)

            // 返回原页面且当前未在加载时，不应残留旧的 manualPending 导致刷新指示器空转。
            compose.runOnUiThread {
                loading = false
                visible = true
            }
            compose.mainClock.advanceTimeBy(64L)
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()

            // 模拟自动加载未满半秒时离开页面，超过半秒后返回并进入新一轮自动加载，仍需完整等待半秒才显示指示器。
            compose.runOnUiThread { loading = true }
            compose.mainClock.advanceTimeBy(128L)
            compose.runOnUiThread { visible = false }
            compose.mainClock.advanceTimeBy(1_000L)
            compose.runOnUiThread { visible = true }
            compose.mainClock.advanceTimeBy(320L)

            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(256L)
            compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 预置缓存索引并在收到强制刷新时保持扫描状态的本地媒体仓库测试替身。 */
    private class CachedLocalMediaRepository(
        initial: LocalLibrary,
    ) : LocalMediaRepository {
        var refreshCount = 0
        override val library = MutableStateFlow(initial)
        override val scanning = MutableStateFlow(false)

        override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? = null

        override fun refresh() {
            refreshCount += 1
            scanning.value = true
        }
    }

    /** 始终返回空缩略图的测试替身。 */
    private object NullLocalThumbnails : LocalThumbnailRepository {
        override suspend fun load(
            mediaKey: String,
            playbackUri: String,
            lastModified: Long,
            sizeBytes: Long,
        ) = null
    }
}
