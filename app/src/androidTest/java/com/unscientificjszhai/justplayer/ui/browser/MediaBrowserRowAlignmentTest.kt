package com.unscientificjszhai.justplayer.ui.browser

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.core.graphics.createBitmap
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.AuthStatus
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.ui.home.HomeScreen
import com.unscientificjszhai.justplayer.ui.home.HomeState
import com.unscientificjszhai.justplayer.ui.lan.ServersState
import com.unscientificjszhai.justplayer.ui.lan.lanServerItems
import com.unscientificjszhai.justplayer.ui.navigation.LocalFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** 验证文件列表视频缩略图尺寸与目录、服务器等小图标行文字左侧对齐。 */
class MediaBrowserRowAlignmentTest {
    @get:Rule
    val compose = createComposeRule()

    /** 同时渲染文件夹图标容器以及占位态和图像态的视频缩略图，验证其宽高均为 54dp 正方形。 */
    @Test fun leadingIconAndVideoThumbnail_matchSquareContainerSize() {
        var bitmap by mutableStateOf<Bitmap?>(null)
        compose.setContent {
            Row {
                Box(modifier = Modifier.testTag("folder_icon_box")) {
                    FolderIcon()
                }
                Box(modifier = Modifier.testTag("thumbnail_box")) {
                    VideoThumbnail(bitmap)
                }
            }
        }
        val folderBounds = compose.onNodeWithTag("folder_icon_box").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(54f, folderBounds.width.value, 0.5f)
        assertEquals(54f, folderBounds.height.value, 0.5f)

        val placeholderBounds = compose.onNodeWithTag("thumbnail_box").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(54f, placeholderBounds.width.value, 0.5f)
        assertEquals(54f, placeholderBounds.height.value, 0.5f)

        compose.runOnIdle {
            bitmap = createBitmap(32, 18)
        }
        val loadedBounds = compose.onNodeWithTag("thumbnail_box").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(54f, loadedBounds.width.value, 0.5f)
        assertEquals(54f, loadedBounds.height.value, 0.5f)
    }

    /** 先后在文件夹页与首页渲染目录、服务器与视频条目，验证所有行的文字左边缘严格对齐到 86dp。 */
    @Test fun folderAndHomeLists_alignVideoTextStartWithIconRows() {
        val sampleBitmap = createBitmap(32, 18)
        val placeholderVideo =
            MediaSource.LocalVideo("key-placeholder", "占位视频.mp4", ContentSignature(10, 1), "content://test/1", null, null, null)
        val loadedVideo =
            MediaSource.LocalVideo("key-loaded", "缩略图视频.mp4", ContentSignature(20, 2), "content://test/2", null, null, null)
        val folderState =
            FolderState(
                title = "影片",
                entries =
                    listOf(
                        BrowserEntry(
                            key = "dir:anime",
                            title = "动画",
                            destination = LocalFolderRoute("primary", "Movies/Anime", "动画"),
                            subtitle = "2 个视频",
                        ),
                        BrowserEntry(
                            key = "video:placeholder",
                            title = placeholderVideo.displayName,
                            destination = PlayerRoute(placeholderVideo.mediaKey),
                            video = placeholderVideo,
                        ),
                        BrowserEntry(
                            key = "video:loaded",
                            title = loadedVideo.displayName,
                            destination = PlayerRoute(loadedVideo.mediaKey),
                            video = loadedVideo,
                        ),
                    ),
            )
        val server =
            MonitoredServer(
                LanServerConfig(displayName = "家庭影音", protocol = LanProtocol.SMB, host = "fixture.invalid", shareOrBasePath = "media"),
                ProbeResult.Online(AuthStatus.AUTHENTICATED),
            )
        val homeState =
            HomeState(
                folders = listOf(LocalFolderSummary(LocalFolderId("primary", "Movies"), "电影", "3 个视频")),
                videos = listOf(loadedVideo),
                permission = MediaPermissionState.ALL_FILES,
                loading = false,
            )

        var showHome by mutableStateOf(false)
        compose.setContent {
            if (!showHome) {
                FolderScreen(
                    state = folderState,
                    leadingContent = { entry ->
                        when (entry.video?.mediaKey) {
                            null -> FolderIcon()
                            placeholderVideo.mediaKey -> VideoThumbnail(null)
                            else -> VideoThumbnail(sampleBitmap)
                        }
                    },
                    onIntent = {},
                )
            } else {
                HomeScreen(
                    state = homeState,
                    onIntent = {},
                    refreshing = false,
                    onRefresh = {},
                    hasServers = true,
                    videoThumbnail = { sampleBitmap },
                    serverItems = { expanded, toggle ->
                        lanServerItems(ServersState(LanPermissionState.GRANTED, listOf(server)), expanded, toggle) {}
                    },
                )
            }
        }

        val folderRowLeft =
            compose
                .onNodeWithText("动画")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .left
        val folderTitleLeft =
            compose
                .onNodeWithText("动画", useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .left
        val folderSubtitleLeft =
            compose
                .onNodeWithText("2 个视频", useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .left
        val placeholderTitleLeft =
            compose
                .onNodeWithText("占位视频.mp4", useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .left
        val loadedTitleLeft =
            compose
                .onNodeWithText("缩略图视频.mp4", useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .left

        assertEquals(86f, (folderTitleLeft - folderRowLeft).value, 0.5f)
        assertEquals(folderTitleLeft.value, folderSubtitleLeft.value, 0.5f)
        assertEquals(folderTitleLeft.value, placeholderTitleLeft.value, 0.5f)
        assertEquals(folderTitleLeft.value, loadedTitleLeft.value, 0.5f)

        compose.runOnIdle {
            showHome = true
        }

        val serverRowLeft =
            compose
                .onNodeWithText("家庭影音")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .left
        val serverTitleLeft =
            compose
                .onNodeWithText("家庭影音", useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .left
        val homeFolderTitleLeft =
            compose
                .onNodeWithText("电影", useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .left
        val homeFolderSubtitleLeft =
            compose
                .onNodeWithText("3 个视频", useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .left
        val homeVideoTitleLeft =
            compose
                .onNodeWithText("缩略图视频.mp4", useUnmergedTree = true)
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .left

        assertEquals(86f, (serverTitleLeft - serverRowLeft).value, 0.5f)
        assertEquals(serverTitleLeft.value, homeFolderTitleLeft.value, 0.5f)
        assertEquals(serverTitleLeft.value, homeFolderSubtitleLeft.value, 0.5f)
        assertEquals(serverTitleLeft.value, homeVideoTitleLeft.value, 0.5f)
    }
}
