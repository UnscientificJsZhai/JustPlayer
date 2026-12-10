package com.unscientificjszhai.justplayer.ui.browser

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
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
import org.junit.Rule
import org.junit.Test

/** 验证用户回到已打开的本地目录时，会按当前授权重新加载卡片。 */
class LocalFolderPermissionRefreshTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** 从权限设置返回已有内容的目录时，保留视频并显示扫描指示器，扫描结束后移除不再可见的视频和指示器。 */
    @Test fun returningToOpenFolderRefreshesLimitedSelection() {
        val folder = LocalFolderId("primary", "Movies")
        val video = MediaSource.LocalVideo("key", "video.mp4", ContentSignature(20, 42), "content://test/1", null, null, null)
        val cached = ScanLocalFoldersUseCase.build(listOf(LocatedVideo(video, folder)), emptyMap())
        val repository =
            object : LocalMediaRepository {
                override val library = MutableStateFlow(cached)
                override val scanning = MutableStateFlow(false)

                override suspend fun resolveVideo(mediaKey: String) = library.value.video(mediaKey)

                override fun refresh() {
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
            compose.setContent { LocalFolderDestination({}, {}, model) }
            compose.onNodeWithText(video.displayName).assertIsDisplayed()
            indicator.assertIsDisplayed()
            compose.runOnIdle { repository.scanning.value = false }
            indicator.assertDoesNotExist()
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithText(video.displayName).assertIsDisplayed()
            indicator.assertIsDisplayed()
            compose.runOnIdle {
                repository.library.value = LocalLibrary()
                repository.scanning.value = false
            }
            compose.onNodeWithText(video.displayName).assertDoesNotExist()
            compose.onNodeWithText("目录为空").assertIsDisplayed()
            indicator.assertDoesNotExist()
        } finally {
            model.viewModelScope.cancel()
        }
    }
}
