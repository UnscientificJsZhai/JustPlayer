package com.unscientificjszhai.justplayer.ui.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.LocatedVideo
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.domain.usecase.ScanLocalFoldersUseCase
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** 验证用户回到已打开的本地目录时，会按当前授权重新加载卡片。 */
class LocalFolderPermissionRefreshTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** 手动下拉会立即显示指示器，返回目录后的自动重扫超过半秒才显示，扫描结束后移除不再可见的视频。 */
    @Test fun returningToOpenFolderRefreshesLimitedSelection() {
        val folder = LocalFolderId("primary", "Movies")
        val video = MediaSource.LocalVideo("key", "video.mp4", ContentSignature(20, 42), "content://test/1", null, null, null)
        val cached = ScanLocalFoldersUseCase.build(listOf(LocatedVideo(video, folder)), emptyMap())
        var refreshes = 0
        val repository =
            object : LocalMediaRepository {
                override val library = MutableStateFlow(cached)
                override val scanning = MutableStateFlow(false)

                override suspend fun resolveVideo(mediaKey: String) = library.value.video(mediaKey)

                override fun refresh() {
                    refreshes++
                    scanning.value = true
                }
            }
        val thumbnails =
            object : LocalThumbnailRepository {
                override suspend fun load(
                    mediaKey: String,
                    playbackUri: String,
                    lastModified: Long,
                    sizeBytes: Long,
                ) = null
            }
        val saved = SavedStateHandle(mapOf("bucketKey" to folder.bucketKey, "currentRelativePath" to folder.relativePath, "title" to "影片"))
        val model = LocalFolderViewModel(saved, repository, thumbnails)
        val indicator = compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
        try {
            compose.mainClock.autoAdvance = false
            compose.setContent { LocalFolderDestination({}, {}, model) }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText(video.displayName).assertIsDisplayed()
            indicator.assertDoesNotExist()
            compose.onNode(hasScrollAction()).performTouchInput { swipeDown(durationMillis = 96) }
            compose.mainClock.advanceTimeBy(96)
            indicator.assertIsDisplayed()
            compose.mainClock.advanceTimeBy(600)
            indicator.assertIsDisplayed()
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { repository.scanning.value = false }
            indicator.assertDoesNotExist()
            val beforeResume = compose.runOnIdle { refreshes }
            compose.mainClock.autoAdvance = false
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.mainClock.advanceTimeBy(448)
            compose.runOnIdle { assertEquals(beforeResume + 1, refreshes) }
            indicator.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(128)
            indicator.assertIsDisplayed()
            compose.mainClock.autoAdvance = true
            compose.onNodeWithText(video.displayName).assertIsDisplayed()
            compose.runOnIdle {
                repository.library.value = LocalLibrary()
                repository.scanning.value = false
            }
            compose.onNodeWithText(video.displayName).assertDoesNotExist()
            compose.onNodeWithText("目录为空").assertIsDisplayed()
            indicator.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
            model.viewModelScope.cancel()
        }
    }
}
