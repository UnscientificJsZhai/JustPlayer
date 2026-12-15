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
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LocalBrowserContents
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.StoredWatchProgress
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LanThumbnailRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.repository.WatchHistoryRepository
import com.unscientificjszhai.justplayer.ui.lan.LanFolderGrid
import com.unscientificjszhai.justplayer.ui.lan.LanFolderViewModel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** 验证本地目录与局域网目录中的观看进度和无障碍语义。 */
class VideoWatchProgressIndicatorTest {
    @get:Rule
    val compose = createComposeRule()

    private fun stateDescription(text: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)

    private fun assertWatched(title: String, percent: Int) {
        compose.onNode(hasText(title) and stateDescription("已观看 $percent%")).assertIsDisplayed()
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val track = bounds(VIDEO_THUMBNAIL_PROGRESS_TRACK_TAG)
        val fill = bounds(VIDEO_THUMBNAIL_PROGRESS_INDICATOR_TAG)
        assertEquals("$title 的已观看色条应填充轨道的 $percent%", track.width * percent / 100f, fill.width, 1f)
        assertEquals(track.height, fill.height, 1f)
    }

    private fun assertProgressCleared(title: String) {
        val row = hasText(title) and SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
        compose.waitUntil(5_000) { compose.onAllNodes(row).fetchSemanticsNodes().size == 1 }
        compose.onNode(row).assertIsDisplayed()
        compose.onNodeWithTag(VIDEO_THUMBNAIL_PROGRESS_TRACK_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    /** 在本地目录与局域网目录切换观看中途、播完与清空状态，验证进度条与无障碍语义实时同步且局域网不重拉目录。 */
    @Test
    fun localAndLanLists_showAndUpdateWatchProgressWithoutRefetchingLan() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        if (Build.VERSION.SDK_INT >= 37) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(
                context.packageName,
                LanPermissionManager.PERMISSION,
            )
        }
        val folderId = LocalFolderId("primary", "Movies")
        val localVideo = localVideo("episode.mp4", durationMs = 60_000L)
        val lanNode =
            LanRemoteNode(
                relativePath = "Share/remote.mkv",
                name = "remote.mkv",
                directory = false,
                sizeBytes = 2_048L,
                lastModifiedEpochMs = 5_000L,
            )
        val lanKey = LanMediaKey("srv-1", lanNode.relativePath).encode()
        val lanVideo =
            MediaSource.LanVideo(
                serverId = "srv-1",
                relativePath = lanNode.relativePath,
                displayName = lanNode.name,
                signature = ContentSignature(lanNode.sizeBytes, lanNode.lastModifiedEpochMs),
            )
        val history =
            WatchHistoryRepository.inMemory(
                mapOf(
                    localVideo.mediaKey to
                        StoredWatchProgress(
                            positionMs = 30_000L,
                            durationMs = 0L,
                            signature = localVideo.signature,
                        ),
                    lanKey to
                        StoredWatchProgress(
                            positionMs = 25_000L,
                            durationMs = 100_000L,
                            signature = lanVideo.signature,
                        ),
                ),
            )
        val localRepo =
            object : LocalMediaRepository {
                override val library =
                    MutableStateFlow(
                        LocalLibrary(
                            byFolder =
                                mapOf(
                                    folderId to
                                        LocalBrowserContents(
                                            folders =
                                                listOf(
                                                    LocalFolderSummary(LocalFolderId("primary", "Movies/Sub"), "Sub", "1 个视频"),
                                                ),
                                            videos = listOf(localVideo),
                                        ),
                                ),
                        ),
                    )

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
                SavedStateHandle(mapOf("bucketKey" to "primary", "currentRelativePath" to "Movies", "title" to "电影")),
                localRepo,
                localThumbnails,
                SettingsRepository.inMemory(),
                history,
            )

        var lanListCalls = 0
        val lanBrowser =
            object : LanFileBrowserRepository {
                override suspend fun list(
                    serverId: String,
                    relativePath: String,
                ): List<LanRemoteNode> {
                    lanListCalls += 1
                    return listOf(lanNode)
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
                SettingsRepository.inMemory(),
                history,
            )

        var activePage by mutableStateOf("local")
        try {
            compose.setContent {
                when (activePage) {
                    "local" -> {
                        LocalFolderDestination({}, {}, localModel)
                    }

                    else -> {
                        val lanState by lanModel.uiState.collectAsState()
                        LanFolderGrid(lanState, rememberLazyListState(), lanModel::thumbnail, lanModel::dispatch)
                    }
                }
            }

            assertWatched("episode.mp4", 50)

            runBlocking {
                val session = history.open(localVideo, ResumePolicy.DIRECT_RESUME)
                history.save(session, positionMs = 60_000L, durationMs = 60_000L, completed = true)
            }
            assertProgressCleared("episode.mp4")

            compose.runOnIdle {
                lanModel.dispatch(FolderIntent.EnsureLoaded)
                activePage = "lan"
            }
            compose.waitUntil(5_000) { lanModel.uiState.value.folder.entries.size == 1 }
            assertEquals(1, lanListCalls)
            assertWatched("remote.mkv", 25)

            runBlocking {
                history.clearProgress()
            }
            assertProgressCleared("remote.mkv")
            assertEquals("观看进度变化不应重新请求局域网目录", 1, lanListCalls)
        } finally {
            localModel.viewModelScope.cancel()
            lanModel.viewModelScope.cancel()
        }
    }

    private fun localVideo(
        name: String,
        durationMs: Long,
    ): MediaSource.LocalVideo {
        val identity = CanonicalFileIdentity("primary", "Movies", name)
        return MediaSource.LocalVideo(
            mediaKey = identity.key(),
            displayName = name,
            signature = ContentSignature(1_024L, 10_000L),
            playbackUri = "content://video/$name",
            canonicalIdentity = identity,
            safParentTreeUri = null,
            durationMs = durationMs,
        )
    }
}
