package com.unscientificjszhai.justplayer.ui.browser

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.FileTransferMode
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val BYTES_PER_KIB = 1024.0
private const val DISABLED_ITEM_ALPHA = 0.45f
private const val MILLIS_PER_SECOND = 1_000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private val DateTimeFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

/**
 * 以底部操作面板形式展示长按条目对应的全部可用管理操作。
 *
 * @param dialog 当前长按菜单状态及目标条目。
 * @param onIntent 接收用户选择的菜单动作或关闭操作。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserActionMenuSheet(
    dialog: BrowserActiveDialog.ActionMenu,
    onIntent: (BrowserActionsIntent) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val target = dialog.target
    val isFolder = target is BrowserActionTarget.LocalFolderItem
    ModalBottomSheet(
        onDismissRequest = { onIntent(BrowserActionsIntent.Dismiss) },
        sheetState = sheetState,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp)
                    .semantics { paneTitle = target.displayName },
        ) {
            Text(
                text = target.displayName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp).semantics { heading() },
            )
            HorizontalDivider()
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
            ) {
                target.availableActions().forEach { action ->
                    val isDestructive = action == BrowserMenuAction.DELETE
                    val tint = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                    ListItem(
                        headlineContent = { Text(stringResource(menuActionLabel(action, isFolder)), color = tint) },
                        leadingContent = {
                            Icon(
                                painter = painterResource(menuActionIcon(action)),
                                contentDescription = null,
                                tint = tint,
                            )
                        },
                        modifier =
                            Modifier.clickable {
                                onIntent(BrowserActionsIntent.SelectMenuAction(action))
                            },
                    )
                }
            }
        }
    }
}

/**
 * 渲染重命名文件或文件夹的输入对话框。
 *
 * @param dialog 重命名对话框状态，包含当前输入与校验错误信息。
 * @param onIntent 接收文本修改、保存提交或取消操作。
 */
@Composable
internal fun BrowserRenameDialog(
    dialog: BrowserActiveDialog.Rename,
    onIntent: (BrowserActionsIntent) -> Unit,
) {
    val titleRes =
        if (dialog.target is BrowserActionTarget.LocalFolderItem) {
            R.string.browser_rename_folder_title
        } else {
            R.string.browser_rename_file_title
        }
    val canSubmit = dialog.input.trim().isNotEmpty() && !dialog.submitting
    AlertDialog(
        onDismissRequest = { onIntent(BrowserActionsIntent.Dismiss) },
        title = { Text(stringResource(titleRes)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = dialog.input,
                    onValueChange = { onIntent(BrowserActionsIntent.UpdateRenameInput(it)) },
                    singleLine = true,
                    enabled = !dialog.submitting,
                    isError = dialog.errorRes != null,
                    label = { Text(stringResource(R.string.browser_entry_name_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                dialog.errorRes?.let { error ->
                    Text(stringResource(error), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onIntent(BrowserActionsIntent.SubmitRename) },
                enabled = canSubmit,
            ) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(
                onClick = { onIntent(BrowserActionsIntent.Dismiss) },
                enabled = !dialog.submitting,
            ) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/**
 * 渲染删除文件或文件夹前的强制二次确认对话框。
 *
 * @param dialog 删除确认状态，包含目标条目与执行中标记。
 * @param onIntent 接收确认删除或取消操作。
 */
@Composable
internal fun BrowserDeleteConfirmDialog(
    dialog: BrowserActiveDialog.ConfirmDelete,
    onIntent: (BrowserActionsIntent) -> Unit,
) {
    val isFolder = dialog.target is BrowserActionTarget.LocalFolderItem
    val titleRes = if (isFolder) R.string.browser_action_delete_folder else R.string.browser_action_delete_file
    val messageRes =
        if (isFolder) {
            R.string.browser_delete_folder_confirm_message
        } else {
            R.string.browser_delete_file_confirm_message
        }
    AlertDialog(
        onDismissRequest = { onIntent(BrowserActionsIntent.Dismiss) },
        title = { Text(stringResource(titleRes)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(messageRes, dialog.target.displayName))
                if (dialog.submitting) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                dialog.errorRes?.let { error ->
                    Text(stringResource(error), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onIntent(BrowserActionsIntent.ConfirmDelete) },
                enabled = !dialog.submitting,
            ) {
                Text(stringResource(R.string.browser_confirm_delete_action), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(
                onClick = { onIntent(BrowserActionsIntent.Dismiss) },
                enabled = !dialog.submitting,
            ) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/**
 * 渲染视频文件基础属性与探测到的容器/轨道媒体信息对话框。
 *
 * @param dialog 媒体信息快照与轨道异步加载状态。
 * @param onIntent 接收关闭对话框操作。
 */
@Composable
internal fun BrowserMediaInfoDialog(
    dialog: BrowserActiveDialog.MediaInfo,
    onIntent: (BrowserActionsIntent) -> Unit,
) {
    val details = dialog.details
    val unknown = stringResource(R.string.browser_info_unknown)
    AlertDialog(
        onDismissRequest = { onIntent(BrowserActionsIntent.Dismiss) },
        title = { Text(stringResource(R.string.media_info)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(details.displayName, style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.browser_info_location, details.location), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.browser_info_size, formatByteSize(details.sizeBytes, unknown)),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    stringResource(R.string.browser_info_modified, formatEpochMillis(details.lastModifiedEpochMs, unknown)),
                    style = MaterialTheme.typography.bodyMedium,
                )
                details.durationMs?.takeIf { it > 0L }?.let { duration ->
                    Text(stringResource(R.string.duration_info, formatMediaDuration(duration)), style = MaterialTheme.typography.bodyMedium)
                }
                details.containerFormat?.takeIf(String::isNotBlank)?.let { container ->
                    Text(stringResource(R.string.browser_info_container, container), style = MaterialTheme.typography.bodyMedium)
                }
                if (dialog.loadingTracks) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        stringResource(R.string.browser_info_loading_tracks),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    MediaTrackLines(R.string.browser_info_video_track, details.videoTracks)
                    MediaTrackLines(R.string.browser_info_audio_track, details.audioTracks)
                    MediaTrackLines(R.string.browser_info_subtitle_track, details.subtitleTracks)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onIntent(BrowserActionsIntent.Dismiss) }) {
                Text(stringResource(R.string.browser_close))
            }
        },
    )
}

@Composable
private fun MediaTrackLines(
    @StringRes labelRes: Int,
    tracks: List<String>,
) {
    tracks.forEach { track ->
        Text(stringResource(labelRes, track), style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * 渲染将视频加入已有播放列表或新建播放列表的对话框。
 *
 * @param dialog 当前添加播放列表对话框状态。
 * @param playlists 已保存的播放列表摘要。
 * @param onIntent 接收新建加入、选择已有列表或取消操作。
 */
@Composable
internal fun BrowserAddToPlaylistDialog(
    dialog: BrowserActiveDialog.AddToPlaylist,
    playlists: List<PlaylistSummary>,
    onIntent: (BrowserActionsIntent) -> Unit,
) {
    var newPlaylistName by rememberSaveable(dialog.source.mediaKey) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { onIntent(BrowserActionsIntent.Dismiss) },
        title = { Text(stringResource(R.string.browser_action_add_to_playlist)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    dialog.source.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                OutlinedTextField(
                    value = newPlaylistName,
                    onValueChange = { newPlaylistName = it },
                    singleLine = true,
                    enabled = !dialog.submitting,
                    label = { Text(stringResource(R.string.playlist_name)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = { onIntent(BrowserActionsIntent.CreatePlaylistAndAdd(newPlaylistName)) },
                    enabled = newPlaylistName.trim().isNotEmpty() && !dialog.submitting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.create_and_add))
                }
                dialog.errorRes?.let { error ->
                    Text(stringResource(error), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                if (playlists.isEmpty()) {
                    Text(
                        stringResource(R.string.no_playlists),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                        items(playlists, key = { it.playlistId }) { playlist ->
                            ListItem(
                                headlineContent = { Text(playlist.name) },
                                leadingContent = { Icon(painterResource(R.drawable.ic_playlist), contentDescription = null) },
                                modifier =
                                    Modifier.clickable(enabled = !dialog.submitting) {
                                        onIntent(BrowserActionsIntent.AddToExistingPlaylist(playlist.playlistId, playlist.name))
                                    },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(
                onClick = { onIntent(BrowserActionsIntent.Dismiss) },
                enabled = !dialog.submitting,
            ) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/**
 * 渲染移动或复制的目标目录选择面板，支持多存储根切换、逐级进入目录、新建文件夹及环路防呆。
 *
 * @param dialog 目标目录选择器状态。
 * @param onIntent 接收目录切换、新建目录、确认传输或取消操作。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserFolderPickerSheet(
    dialog: BrowserActiveDialog.FolderPicker,
    onIntent: (BrowserActionsIntent) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val titlePrefix =
        stringResource(
            if (dialog.mode == FileTransferMode.MOVE) R.string.browser_move_to_title else R.string.browser_copy_to_title,
        )
    val confirmLabel =
        stringResource(
            if (dialog.mode == FileTransferMode.MOVE) R.string.browser_move_here else R.string.browser_copy_here,
        )
    val locationTitle =
        if (dialog.currentFolder == null) {
            stringResource(R.string.browser_storage_roots_title)
        } else {
            dialog.currentTitle.ifEmpty { stringResource(R.string.browser_storage_roots_title) }
        }
    val canNavigateUp = canNavigatePickerUp(dialog)
    val canConfirm = canConfirmPickerTransfer(dialog)
    ModalBottomSheet(
        onDismissRequest = { onIntent(BrowserActionsIntent.Dismiss) },
        sheetState = sheetState,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 24.dp)
                    .semantics { paneTitle = titlePrefix },
        ) {
            FolderPickerHeader(
                title = "$titlePrefix · $locationTitle",
                canNavigateUp = canNavigateUp,
                canCreateFolder = dialog.currentFolder != null && !dialog.transferring,
                onIntent = onIntent,
            )
            HorizontalDivider()
            if (dialog.loading || dialog.transferring) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                if (dialog.transferring) {
                    Text(
                        stringResource(R.string.browser_transferring),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
            }
            dialog.errorRes?.let { error ->
                Text(
                    stringResource(error),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }
            // 短横屏也先给底部操作栏留出空间，子目录只占剩余高度。
            FolderPickerList(dialog = dialog, onIntent = onIntent, modifier = Modifier.weight(1f, fill = false))
            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { onIntent(BrowserActionsIntent.Dismiss) },
                    enabled = !dialog.transferring,
                ) {
                    Text(stringResource(R.string.cancel))
                }
                Button(
                    onClick = { onIntent(BrowserActionsIntent.ConfirmTransfer) },
                    enabled = canConfirm,
                ) {
                    Text(confirmLabel)
                }
            }
        }
    }
    if (dialog.creatingFolder) {
        CreateSubfolderDialog(
            input = dialog.newFolderInput,
            errorRes = dialog.errorRes,
            onIntent = onIntent,
        )
    }
}

@Composable
private fun FolderPickerHeader(
    title: String,
    canNavigateUp: Boolean,
    canCreateFolder: Boolean,
    onIntent: (BrowserActionsIntent) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (canNavigateUp) {
            AccessibleIconButton(R.drawable.ic_back, R.string.browser_parent_folder) {
                onIntent(BrowserActionsIntent.NavigatePickerUp)
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
        )
        if (canCreateFolder) {
            AccessibleIconButton(R.drawable.ic_create_new_folder, R.string.browser_new_folder) {
                onIntent(BrowserActionsIntent.OpenCreateFolder)
            }
        }
    }
}

@Composable
private fun FolderPickerList(
    dialog: BrowserActiveDialog.FolderPicker,
    onIntent: (BrowserActionsIntent) -> Unit,
    modifier: Modifier,
) {
    val entries = if (dialog.currentFolder == null) dialog.roots else dialog.subdirectories
    val movingFolderId = (dialog.target as? BrowserActionTarget.LocalFolderItem)?.folder?.id
    if (entries.isEmpty() && !dialog.loading) {
        Text(
            text = stringResource(R.string.browser_no_subfolders),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.padding(horizontal = 24.dp, vertical = 20.dp),
        )
        return
    }
    LazyColumn(modifier = modifier.fillMaxWidth().heightIn(max = 320.dp)) {
        items(entries, key = { "${it.id.bucketKey}:${it.id.relativePath}" }) { node ->
            val blockedSelf = movingFolderId != null && node.id.isSelfOrDescendantOf(movingFolderId)
            val enabled = !blockedSelf && !dialog.transferring
            val supporting =
                when {
                    blockedSelf -> stringResource(R.string.browser_folder_self_disabled)
                    !node.subtitle.isNullOrBlank() -> node.subtitle
                    else -> null
                }
            ListItem(
                headlineContent = { Text(node.displayName) },
                supportingContent = supporting?.let { text -> { Text(text) } },
                leadingContent = { Icon(painterResource(R.drawable.ic_folder), contentDescription = null) },
                modifier =
                    Modifier
                        .alpha(if (enabled) 1f else DISABLED_ITEM_ALPHA)
                        .clickable(enabled = enabled) {
                            onIntent(BrowserActionsIntent.EnterPickerDirectory(node))
                        },
            )
        }
    }
}

@Composable
private fun CreateSubfolderDialog(
    input: String,
    @StringRes errorRes: Int?,
    onIntent: (BrowserActionsIntent) -> Unit,
) {
    AlertDialog(
        onDismissRequest = { onIntent(BrowserActionsIntent.DismissCreateFolder) },
        title = { Text(stringResource(R.string.browser_new_folder)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { onIntent(BrowserActionsIntent.UpdateNewFolderInput(it)) },
                    singleLine = true,
                    isError = errorRes != null,
                    label = { Text(stringResource(R.string.browser_entry_name_label)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                errorRes?.let { error ->
                    Text(stringResource(error), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onIntent(BrowserActionsIntent.SubmitCreateFolder) },
                enabled = input.trim().isNotEmpty(),
            ) {
                Text(stringResource(R.string.browser_create_folder_action))
            }
        },
        dismissButton = {
            TextButton(onClick = { onIntent(BrowserActionsIntent.DismissCreateFolder) }) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

/**
 * 渲染缺少本地文件写入权限时的引导授权对话框。
 *
 * @param dialog 权限引导对话框状态。
 * @param onIntent 接收跳转授权或取消操作。
 */
@Composable
internal fun BrowserWritePermissionDialog(
    dialog: BrowserActiveDialog.PermissionRequired,
    onIntent: (BrowserActionsIntent) -> Unit,
) {
    val messageRes =
        if (dialog.usesLegacyWritePermission) {
            R.string.browser_write_permission_legacy_message
        } else {
            R.string.browser_write_permission_message
        }
    AlertDialog(
        onDismissRequest = { onIntent(BrowserActionsIntent.Dismiss) },
        title = { Text(stringResource(R.string.browser_write_permission_title)) },
        text = { Text(stringResource(messageRes)) },
        confirmButton = {
            TextButton(onClick = { onIntent(BrowserActionsIntent.RequestWritePermission) }) {
                Text(stringResource(R.string.browser_grant_write_permission_action))
            }
        },
        dismissButton = {
            TextButton(onClick = { onIntent(BrowserActionsIntent.Dismiss) }) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

private fun canNavigatePickerUp(dialog: BrowserActiveDialog.FolderPicker): Boolean {
    val current = dialog.currentFolder ?: return false
    val matchingRoot = dialog.roots.firstOrNull { current.isSelfOrDescendantOf(it.id) }
    return if (matchingRoot != null && current == matchingRoot.id) {
        dialog.roots.size > 1
    } else {
        current.parent != null || dialog.roots.size > 1
    }
}

private fun canConfirmPickerTransfer(dialog: BrowserActiveDialog.FolderPicker): Boolean {
    val current = dialog.currentFolder ?: return false
    if (dialog.transferring) return false
    val sourceFolder = (dialog.target as? BrowserActionTarget.LocalFolderItem)?.folder?.id
    if (sourceFolder != null && current.isSelfOrDescendantOf(sourceFolder)) return false
    if (dialog.mode == FileTransferMode.MOVE) {
        val sourceParent =
            when (val target = dialog.target) {
                is BrowserActionTarget.LocalVideoItem -> target.parentFolder
                is BrowserActionTarget.LocalFolderItem -> target.folder.id.parent
                is BrowserActionTarget.LanVideoItem -> null
            }
        if (sourceParent == current) return false
    }
    return true
}

@StringRes
private fun menuActionLabel(
    action: BrowserMenuAction,
    isFolder: Boolean,
): Int =
    when (action) {
        BrowserMenuAction.RENAME -> R.string.browser_action_rename
        BrowserMenuAction.MOVE -> R.string.browser_action_move
        BrowserMenuAction.COPY -> R.string.browser_action_copy
        BrowserMenuAction.ADD_TO_PLAYLIST -> R.string.browser_action_add_to_playlist
        BrowserMenuAction.MEDIA_INFO -> R.string.media_info
        BrowserMenuAction.DELETE -> if (isFolder) R.string.browser_action_delete_folder else R.string.browser_action_delete_file
    }

@DrawableRes
private fun menuActionIcon(action: BrowserMenuAction): Int =
    when (action) {
        BrowserMenuAction.RENAME -> R.drawable.ic_edit
        BrowserMenuAction.MOVE -> R.drawable.ic_drive_file_move
        BrowserMenuAction.COPY -> R.drawable.ic_content_copy
        BrowserMenuAction.ADD_TO_PLAYLIST -> R.drawable.ic_playlist_add
        BrowserMenuAction.MEDIA_INFO -> R.drawable.ic_info
        BrowserMenuAction.DELETE -> R.drawable.ic_delete
    }

/**
 * 将字节数格式化为易读的存储容量文本。
 *
 * @param bytes 文件字节数，非正数时返回 [unknown]。
 * @param unknown 未知大小时的占位文本。
 * @return 格式化后的大小字符串。
 */
internal fun formatByteSize(
    bytes: Long,
    unknown: String,
): String {
    if (bytes < 0L) return unknown
    if (bytes < BYTES_PER_KIB) return "$bytes B"
    val units = arrayOf("KiB", "MiB", "GiB", "TiB")
    var value = bytes / BYTES_PER_KIB
    var unitIndex = 0
    while (value >= BYTES_PER_KIB && unitIndex < units.lastIndex) {
        value /= BYTES_PER_KIB
        unitIndex++
    }
    return String.format(Locale.ROOT, "%.2f %s", value, units[unitIndex])
}

/**
 * 将毫秒时间戳格式化为本地时区的日期时间字符串。
 *
 * @param epochMs Unix 毫秒时间戳，非正数时返回 [unknown]。
 * @param unknown 未知时间时的占位文本。
 * @return 格式化后的日期时间文本。
 */
internal fun formatEpochMillis(
    epochMs: Long,
    unknown: String,
): String {
    if (epochMs <= 0L) return unknown
    return DateTimeFormat.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))
}

/**
 * 将媒体时长毫秒值格式化为 `HH:mm:ss` 或 `mm:ss`。
 *
 * @param durationMs 媒体总时长，单位为毫秒。
 * @return 可读时长文本。
 */
internal fun formatMediaDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / MILLIS_PER_SECOND).coerceAtLeast(0L)
    val hours = totalSeconds / SECONDS_PER_HOUR
    val minutes = (totalSeconds % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE
    val seconds = totalSeconds % SECONDS_PER_MINUTE
    return if (hours > 0L) {
        String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }
}
