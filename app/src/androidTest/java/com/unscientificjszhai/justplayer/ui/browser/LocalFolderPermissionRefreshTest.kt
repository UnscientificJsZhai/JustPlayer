package com.unscientificjszhai.justplayer.ui.browser

import androidx.activity.ComponentActivity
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

    /** 模拟离开目录修改部分授权后直接返回，原目录移除应用已看不到的视频。 */
    @Test fun returningToOpenFolderRefreshesLimitedSelection() {
        val folder = LocalFolderId("primary", "Movies")
        val video = MediaSource.LocalVideo("key", "video.mp4", ContentSignature(20, 42), "content://test/1", null, null, null)
        var available = ScanLocalFoldersUseCase.build(listOf(LocatedVideo(video, folder)), emptyMap())
        val repository =
            object : LocalMediaRepository {
                override val library = MutableStateFlow(available)

                override suspend fun resolveVideo(mediaKey: String) = library.value.video(mediaKey)

                override fun refresh() {
                    library.value = available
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
        try {
            compose.setContent { LocalFolderDestination({}, {}, model) }
            compose.onNodeWithText(video.displayName).assertExists()
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.onActivity { available = LocalLibrary() }
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithText(video.displayName).assertDoesNotExist()
        } finally {
            model.viewModelScope.cancel()
        }
    }
}
