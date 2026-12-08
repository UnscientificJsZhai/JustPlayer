package com.unscientificjszhai.justplayer.ui.browser

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * 绑定文件浏览页面的长按菜单、重命名、二次确认删除、媒体信息、播放列表添加、目录选择与权限引导弹窗。
 *
 * @param model 管理长按操作流程的状态视图模型。
 * @param content 接收长按目标触发回调并绘制文件浏览主内容的组合项。
 */
@Composable
fun FileBrowserActionsHost(
    model: FileBrowserActionsViewModel = hiltViewModel(),
    content: @Composable (onLongPress: (BrowserActionTarget) -> Unit) -> Unit,
) {
    val state by model.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resources = LocalResources.current
    val allFilesLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            // 返回后由页面自身生命周期或下一次操作自动检查最新权限状态。
        }
    val legacyWriteLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            // 授权完成后用户可继续执行文件操作。
        }
    LaunchedEffect(model, context, resources) {
        model.effect.collect { effect ->
            when (effect) {
                BrowserActionsEffect.RequestAllFilesAccess -> {
                    launchAllFilesSettings(context, allFilesLauncher)
                }

                BrowserActionsEffect.RequestLegacyWritePermission -> {
                    legacyWriteLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }

                is BrowserActionsEffect.ShowToastRes -> {
                    Toast.makeText(context, resources.getString(effect.messageRes), Toast.LENGTH_SHORT).show()
                }

                is BrowserActionsEffect.ShowToastFormatted -> {
                    Toast.makeText(context, resources.getString(effect.messageRes, effect.arg), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    FileBrowserActionsRenderer(
        state = state,
        onIntent = model::dispatch,
        content = content,
    )
}

/**
 * 渲染文件浏览内容及当前激活的管理菜单或对话框，便于无 Hilt 依赖的界面测试直接驱动。
 *
 * @param state 当前弹窗状态与已保存播放列表摘要。
 * @param onIntent 接收用户发起的长按菜单与对话框交互操作。
 * @param content 接收长按回调并绘制底层浏览界面的组合项。
 */
@Composable
internal fun FileBrowserActionsRenderer(
    state: BrowserActionsState,
    onIntent: (BrowserActionsIntent) -> Unit,
    content: @Composable (onLongPress: (BrowserActionTarget) -> Unit) -> Unit,
) {
    content { target -> onIntent(BrowserActionsIntent.OpenMenu(target)) }
    when (val dialog = state.dialog) {
        null -> Unit
        is BrowserActiveDialog.ActionMenu -> BrowserActionMenuSheet(dialog, onIntent)
        is BrowserActiveDialog.Rename -> BrowserRenameDialog(dialog, onIntent)
        is BrowserActiveDialog.ConfirmDelete -> BrowserDeleteConfirmDialog(dialog, onIntent)
        is BrowserActiveDialog.MediaInfo -> BrowserMediaInfoDialog(dialog, onIntent)
        is BrowserActiveDialog.AddToPlaylist -> BrowserAddToPlaylistDialog(dialog, state.playlists, onIntent)
        is BrowserActiveDialog.FolderPicker -> BrowserFolderPickerSheet(dialog, onIntent)
        is BrowserActiveDialog.PermissionRequired -> BrowserWritePermissionDialog(dialog, onIntent)
    }
}

private fun launchAllFilesSettings(
    context: Context,
    launcher: ActivityResultLauncher<Intent>,
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
    val appIntent =
        Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.fromParts("package", context.packageName, null),
        )
    runCatching { launcher.launch(appIntent) }
        .onFailure {
            runCatching { launcher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
}
