package com.unscientificjszhai.justplayer.ui.browser

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.FileTransferMode
import com.unscientificjszhai.justplayer.domain.model.LocalDirectoryNode
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.ui.home.HomeScreen
import com.unscientificjszhai.justplayer.ui.home.HomeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 对无状态文件浏览操作弹窗、长按菜单与首页长按拦截进行单场景 UI 单元测试。 */
@RunWith(AndroidJUnit4::class)
class FileBrowserLongPressActionsTest {
    @get:Rule
    val compose = createComposeRule()

    /** 目标目录选择器包含长列表并滚动到底部后，仍可直接点击移动按钮提交传输确认意图。 */
    @Test
    fun folderPicker_longListScrolledToBottom_clickMoveDispatchesConfirmTransfer() {
        val children = (1..30).map { LocalDirectoryNode(LocalFolderId("primary", "Archive/$it"), "目录 $it") }
        val dialog = folderPickerDialog(children)
        val intents = mutableListOf<BrowserActionsIntent>()
        compose.setContent { BrowserFolderPickerSheet(dialog, intents::add) }

        compose.onNode(hasScrollToNodeAction()).performScrollToIndex(children.lastIndex)
        compose.onNodeWithText("目录 30").assertIsDisplayed()
        compose.onNodeWithText("移动到此处").assertIsDisplayed().performTouchInput { click() }

        compose.runOnIdle { assertEquals(listOf(BrowserActionsIntent.ConfirmTransfer), intents) }
    }

    /** 在目标目录选择器中点击取消按钮时，分发 `Dismiss` 意图。 */
    @Test
    fun folderPicker_clickCancel_dispatchesDismiss() {
        val dialog = folderPickerDialog(listOf(LocalDirectoryNode(LocalFolderId("primary", "Archive/1"), "目录 1")))
        val intents = mutableListOf<BrowserActionsIntent>()
        compose.setContent { BrowserFolderPickerSheet(dialog, intents::add) }

        compose.onNodeWithText("取消").assertIsDisplayed().performTouchInput { click() }

        compose.runOnIdle { assertEquals(listOf(BrowserActionsIntent.Dismiss), intents) }
    }

    /** 针对本地视频条目打开长按菜单时，完整展示 6 项视频管理操作。 */
    @Test
    fun actionMenuSheet_localVideoTarget_showsSixVideoManagementActions() {
        val target = BrowserActionTarget.LocalVideoItem(sampleLocalVideo("clip.mp4", "Movies"), LocalFolderId("primary", "Movies"))
        val state = BrowserActionsState(dialog = BrowserActiveDialog.ActionMenu(target))
        compose.setContent { FileBrowserActionsRenderer(state, {}) {} }

        compose.onNodeWithText("重命名").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("移动").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("复制").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("添加到播放列表").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("媒体信息").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("删除文件").performScrollTo().assertIsDisplayed()
    }

    /** 针对本地文件夹条目打开长按菜单时，仅展示 4 项文件夹操作且不出现视频专属选项。 */
    @Test
    fun actionMenuSheet_localFolderTarget_showsFourFolderActionsWithoutMediaOnlyItems() {
        val folder = LocalFolderSummary(LocalFolderId("primary", "Movies/Action"), "Action", "1 个视频")
        val target = BrowserActionTarget.LocalFolderItem(folder)
        val state = BrowserActionsState(dialog = BrowserActiveDialog.ActionMenu(target))
        compose.setContent { FileBrowserActionsRenderer(state, {}) {} }

        compose.onNodeWithText("重命名").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("移动").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("复制").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("删除文件夹").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("媒体信息").assertDoesNotExist()
        compose.onNodeWithText("添加到播放列表").assertDoesNotExist()
    }

    /** 删除二次确认弹窗点击取消时，仅分发 `Dismiss` 而不触发确认删除意图。 */
    @Test
    fun deleteConfirmDialog_clickCancel_dispatchesDismiss() {
        val target = BrowserActionTarget.LocalVideoItem(sampleLocalVideo("clip.mp4", "Movies"), LocalFolderId("primary", "Movies"))
        val state = BrowserActionsState(dialog = BrowserActiveDialog.ConfirmDelete(target))
        val intents = mutableListOf<BrowserActionsIntent>()
        compose.setContent { FileBrowserActionsRenderer(state, intents::add) {} }

        compose.onNodeWithText("确定从设备中永久删除“clip.mp4”吗？此操作无法撤销。").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()

        compose.runOnIdle { assertEquals(listOf(BrowserActionsIntent.Dismiss), intents) }
    }

    /** 删除二次确认弹窗点击确认删除时，分发 `ConfirmDelete` 意图。 */
    @Test
    fun deleteConfirmDialog_clickConfirm_dispatchesConfirmDelete() {
        val target = BrowserActionTarget.LocalVideoItem(sampleLocalVideo("clip.mp4", "Movies"), LocalFolderId("primary", "Movies"))
        val state = BrowserActionsState(dialog = BrowserActiveDialog.ConfirmDelete(target))
        val intents = mutableListOf<BrowserActionsIntent>()
        compose.setContent { FileBrowserActionsRenderer(state, intents::add) {} }

        compose.onNodeWithText("删除").performClick()

        compose.runOnIdle { assertEquals(listOf(BrowserActionsIntent.ConfirmDelete), intents) }
    }

    /** 首页长按挂载卷根目录（相对路径为空）时，不触发长按管理回调。 */
    @Test
    fun homeScreen_longPressVolumeRoot_doesNotTriggerLongPressCallback() {
        val sdRoot = LocalFolderSummary(LocalFolderId("sd01", ""), "外部存储（SD01）", "2 个视频")
        val pressedTargets = mutableListOf<BrowserActionTarget>()
        compose.setContent {
            HomeScreen(
                state = HomeState(folders = listOf(sdRoot), permission = MediaPermissionState.ALL_FILES, loading = false),
                onIntent = {},
                onRefresh = {},
                onLongPressLocalTarget = pressedTargets::add,
            )
        }

        compose.onNodeWithText("外部存储（SD01）").performTouchInput { longClick() }

        compose.runOnIdle { assertTrue(pressedTargets.isEmpty()) }
    }

    /** 首页长按可管理的本地子目录时，将对应文件夹目标传递给长按回调。 */
    @Test
    fun homeScreen_longPressSubfolder_triggersCallbackWithFolderTarget() {
        val movies = LocalFolderSummary(LocalFolderId("primary", "Movies"), "Movies", "1 个视频")
        val pressedTargets = mutableListOf<BrowserActionTarget>()
        compose.setContent {
            HomeScreen(
                state = HomeState(folders = listOf(movies), permission = MediaPermissionState.ALL_FILES, loading = false),
                onIntent = {},
                onRefresh = {},
                onLongPressLocalTarget = pressedTargets::add,
            )
        }

        compose.onNodeWithText("Movies").performTouchInput { longClick() }

        compose.runOnIdle { assertEquals(listOf(BrowserActionTarget.LocalFolderItem(movies)), pressedTargets) }
    }

    private fun folderPickerDialog(children: List<LocalDirectoryNode>): BrowserActiveDialog.FolderPicker =
        BrowserActiveDialog.FolderPicker(
            target = BrowserActionTarget.LocalVideoItem(sampleLocalVideo("clip.mp4", "Movies"), LocalFolderId("primary", "Movies")),
            mode = FileTransferMode.MOVE,
            roots = emptyList(),
            currentFolder = LocalFolderId("primary", "Archive"),
            currentTitle = "Archive",
            subdirectories = children,
        )

    private fun sampleLocalVideo(
        name: String,
        dir: String,
    ): MediaSource.LocalVideo {
        val id = CanonicalFileIdentity("primary", dir, name)
        return MediaSource.LocalVideo(
            mediaKey = id.key(),
            displayName = name,
            signature = ContentSignature(10_485_760L, 1_700_000_000_000L),
            playbackUri = "content://video/$name",
            canonicalIdentity = id,
            safParentTreeUri = null,
            durationMs = 125_000L,
        )
    }
}
