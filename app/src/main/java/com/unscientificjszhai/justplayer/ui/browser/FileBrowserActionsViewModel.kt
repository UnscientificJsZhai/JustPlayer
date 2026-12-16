package com.unscientificjszhai.justplayer.ui.browser

import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionGateway
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionManager
import com.unscientificjszhai.justplayer.domain.model.FileOperationError
import com.unscientificjszhai.justplayer.domain.model.FileOperationResult
import com.unscientificjszhai.justplayer.domain.model.FileTransferMode
import com.unscientificjszhai.justplayer.domain.model.LocalDirectoryNode
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaDetailsInfo
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanServerRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalFileManagementRepository
import com.unscientificjszhai.justplayer.domain.repository.MediaInfoRepository
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 协调文件浏览长按菜单、重命名、二次确认删除、媒体信息探测、播放列表添加及目标目录选择移动/复制状态机。
 *
 * @param fileManager 执行本地文件与目录写操作和目录枚举的仓库。
 * @param mediaInfo 探测视频容器与轨道详情的仓库。
 * @param playlists 观察和写入播放列表的仓库。
 * @param permissions 判断当前系统写权限模型的权限网关。
 * @param serverNameProvider 按局域网服务器标识解析展示名称的挂起函数。
 */
@HiltViewModel
class FileBrowserActionsViewModel internal constructor(
    private val fileManager: LocalFileManagementRepository,
    private val mediaInfo: MediaInfoRepository,
    private val playlists: PlaylistRepository,
    private val permissions: MediaPermissionGateway,
    private val serverNameProvider: suspend (String) -> String?,
) : MviViewModel<BrowserActionsState, BrowserActionsIntent, BrowserActionsEffect>(BrowserActionsState()) {
    private var inspectJob: Job? = null
    private var pickerLoadJob: Job? = null
    private var activeOperationJob: Job? = null

    /**
     * 供 Hilt 注入真实本地文件管理、媒体信息、播放列表、权限管理器与服务器仓库的主构造入口。
     *
     * @param fileManager 本地文件管理仓库。
     * @param mediaInfo 媒体信息探测仓库。
     * @param playlists 播放列表仓库。
     * @param permissions 权限管理器。
     * @param servers 局域网服务器配置仓库。
     */
    @Inject
    constructor(
        fileManager: LocalFileManagementRepository,
        mediaInfo: MediaInfoRepository,
        playlists: PlaylistRepository,
        permissions: MediaPermissionManager,
        servers: LanServerRepository,
    ) : this(
        fileManager = fileManager,
        mediaInfo = mediaInfo,
        playlists = playlists,
        permissions = permissions as MediaPermissionGateway,
        serverNameProvider = { serverId -> resolveLanServerName(servers, serverId) },
    )

    init {
        viewModelScope.launch {
            playlists.playlists.collect { rows ->
                updateState { it.copy(playlists = rows) }
            }
        }
    }

    /**
     * 处理长按菜单展开、各操作分支切换、对话框输入与提交。
     *
     * @param intent 界面提交的长按管理操作意图。
     */
    override fun dispatch(intent: BrowserActionsIntent) {
        when (intent) {
            is BrowserActionsIntent.OpenMenu -> {
                cancelBackgroundQueries()
                updateState { it.copy(dialog = BrowserActiveDialog.ActionMenu(intent.target)) }
            }

            BrowserActionsIntent.Dismiss -> {
                if (isBusyOperationActive()) return
                cancelBackgroundQueries()
                updateState { it.copy(dialog = null) }
            }

            is BrowserActionsIntent.SelectMenuAction -> {
                handleMenuSelection(intent.action)
            }

            is BrowserActionsIntent.UpdateRenameInput -> {
                updateDialog<BrowserActiveDialog.Rename> { it.copy(input = intent.value, errorRes = null) }
            }

            BrowserActionsIntent.SubmitRename -> {
                submitRename()
            }

            BrowserActionsIntent.ConfirmDelete -> {
                submitDelete()
            }

            is BrowserActionsIntent.AddToExistingPlaylist -> {
                submitAddToPlaylist(intent.playlistId, intent.playlistName)
            }

            is BrowserActionsIntent.CreatePlaylistAndAdd -> {
                submitCreatePlaylistAndAdd(intent.name)
            }

            is BrowserActionsIntent.EnterPickerDirectory -> {
                enterPickerDirectory(intent.node)
            }

            BrowserActionsIntent.NavigatePickerUp -> {
                navigatePickerUp()
            }

            BrowserActionsIntent.OpenCreateFolder -> {
                updateDialog<BrowserActiveDialog.FolderPicker> {
                    it.copy(creatingFolder = true, newFolderInput = "", errorRes = null)
                }
            }

            BrowserActionsIntent.DismissCreateFolder -> {
                updateDialog<BrowserActiveDialog.FolderPicker> {
                    it.copy(creatingFolder = false, newFolderInput = "", errorRes = null)
                }
            }

            is BrowserActionsIntent.UpdateNewFolderInput -> {
                updateDialog<BrowserActiveDialog.FolderPicker> { it.copy(newFolderInput = intent.value, errorRes = null) }
            }

            BrowserActionsIntent.SubmitCreateFolder -> {
                submitCreateFolder()
            }

            BrowserActionsIntent.ConfirmTransfer -> {
                submitTransfer()
            }

            BrowserActionsIntent.RequestWritePermission -> {
                val legacy = permissions.usesLegacyWritePermission()
                updateState { it.copy(dialog = null) }
                sendEffect(
                    if (legacy) {
                        BrowserActionsEffect.RequestLegacyWritePermission
                    } else {
                        BrowserActionsEffect.RequestAllFilesAccess
                    },
                )
            }
        }
    }

    private fun handleMenuSelection(action: BrowserMenuAction) {
        val menu = uiState.value.dialog as? BrowserActiveDialog.ActionMenu ?: return
        val target = menu.target
        if (action !in target.availableActions()) return
        when (action) {
            BrowserMenuAction.MEDIA_INFO -> openMediaInfo(target)
            BrowserMenuAction.ADD_TO_PLAYLIST -> openAddToPlaylist(target)
            BrowserMenuAction.RENAME -> prepareWriteDialog(target) {
                BrowserActiveDialog.Rename(target = target, input = target.displayName)
            }

            BrowserMenuAction.DELETE -> prepareWriteDialog(target) {
                BrowserActiveDialog.ConfirmDelete(target = target)
            }

            BrowserMenuAction.MOVE -> openFolderPicker(target, FileTransferMode.MOVE)
            BrowserMenuAction.COPY -> openFolderPicker(target, FileTransferMode.COPY)
        }
    }

    private fun openMediaInfo(target: BrowserActionTarget) {
        val source: MediaSource =
            when (target) {
                is BrowserActionTarget.LocalVideoItem -> target.video
                is BrowserActionTarget.LanVideoItem -> target.video
                is BrowserActionTarget.LocalFolderItem -> return
            }
        val initialLocation =
            when (source) {
                is MediaSource.LocalVideo -> {
                    val id = source.canonicalIdentity
                    if (id != null) {
                        val volume = if (id.normalizedVolumeId == "primary") "内置存储" else id.normalizedVolumeId.uppercase()
                        listOf(volume, id.normalizedRelativeDir, id.fileName).filter(String::isNotEmpty).joinToString("/")
                    } else {
                        source.playbackUri
                    }
                }

                is MediaSource.LanVideo -> {
                    source.relativePath
                }
            }
        val initialDetails =
            MediaDetailsInfo(
                displayName = source.displayName,
                location = initialLocation,
                sizeBytes = source.signature.sizeBytes,
                lastModifiedEpochMs = source.signature.lastModifiedEpochMs,
                durationMs = (source as? MediaSource.LocalVideo)?.durationMs?.takeIf { it > 0L },
            )
        updateState { it.copy(dialog = BrowserActiveDialog.MediaInfo(initialDetails, loadingTracks = true)) }
        inspectJob?.cancel()
        inspectJob =
            viewModelScope.launch {
                val locationHint =
                    if (source is MediaSource.LanVideo) {
                        val serverName = serverNameProvider(source.serverId)
                        listOfNotNull(serverName, source.relativePath.takeIf(String::isNotEmpty)).joinToString("/")
                    } else {
                        null
                    }
                val details =
                    try {
                        mediaInfo.inspect(source, locationHint = locationHint)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        initialDetails.copy(location = locationHint ?: initialDetails.location)
                    }
                updateDialog<BrowserActiveDialog.MediaInfo> {
                    it.copy(details = details, loadingTracks = false)
                }
            }
    }

    private fun openAddToPlaylist(target: BrowserActionTarget) {
        val source: MediaSource =
            when (target) {
                is BrowserActionTarget.LocalVideoItem -> target.video
                is BrowserActionTarget.LanVideoItem -> target.video
                is BrowserActionTarget.LocalFolderItem -> return
            }
        updateState { it.copy(dialog = BrowserActiveDialog.AddToPlaylist(source = source)) }
    }

    private fun prepareWriteDialog(
        target: BrowserActionTarget,
        nextDialog: () -> BrowserActiveDialog,
    ) {
        viewModelScope.launch {
            val writable = canModifyTarget(target)
            updateState {
                it.copy(
                    dialog =
                        if (writable) {
                            nextDialog()
                        } else {
                            BrowserActiveDialog.PermissionRequired(permissions.usesLegacyWritePermission())
                        },
                )
            }
        }
    }

    private fun openFolderPicker(
        target: BrowserActionTarget,
        mode: FileTransferMode,
    ) {
        pickerLoadJob?.cancel()
        pickerLoadJob =
            viewModelScope.launch {
                val sourceAllowed = mode == FileTransferMode.COPY || canModifyTarget(target)
                val roots = fileManager.listWritableRoots()
                if (!sourceAllowed || roots.isEmpty()) {
                    updateState {
                        it.copy(dialog = BrowserActiveDialog.PermissionRequired(permissions.usesLegacyWritePermission()))
                    }
                    return@launch
                }
                val initialFolder = resolveInitialPickerFolder(target, roots)
                val initialTitle = folderTitle(initialFolder, roots)
                updateState {
                    it.copy(
                        dialog =
                            BrowserActiveDialog.FolderPicker(
                                target = target,
                                mode = mode,
                                roots = roots,
                                currentFolder = initialFolder,
                                currentTitle = initialTitle,
                                loading = initialFolder != null,
                            ),
                    )
                }
                if (initialFolder != null) {
                    val subdirs = fileManager.listSubdirectories(initialFolder)
                    updateDialog<BrowserActiveDialog.FolderPicker> { current ->
                        if (current.currentFolder == initialFolder) {
                            current.copy(subdirectories = subdirs, loading = false)
                        } else {
                            current
                        }
                    }
                }
            }
    }

    private fun enterPickerDirectory(node: LocalDirectoryNode) {
        val picker = uiState.value.dialog as? BrowserActiveDialog.FolderPicker ?: return
        if (picker.transferring) return
        val sourceFolder = (picker.target as? BrowserActionTarget.LocalFolderItem)?.folder?.id
        if (sourceFolder != null && node.id.isSelfOrDescendantOf(sourceFolder)) return
        loadPickerDirectory(node.id, node.displayName)
    }

    private fun navigatePickerUp() {
        val picker = uiState.value.dialog as? BrowserActiveDialog.FolderPicker ?: return
        if (picker.transferring) return
        val current = picker.currentFolder ?: return
        val root = picker.roots.firstOrNull { current.isSelfOrDescendantOf(it.id) }
        if (root != null && current == root.id) {
            if (picker.roots.size > 1) {
                pickerLoadJob?.cancel()
                updateDialog<BrowserActiveDialog.FolderPicker> {
                    it.copy(
                        currentFolder = null,
                        currentTitle = "",
                        subdirectories = emptyList(),
                        loading = false,
                        errorRes = null,
                    )
                }
            }
            return
        }
        val parent = current.parent
        if (parent != null && (root == null || parent.isSelfOrDescendantOf(root.id))) {
            loadPickerDirectory(parent, folderTitle(parent, picker.roots))
        } else if (picker.roots.size > 1) {
            pickerLoadJob?.cancel()
            updateDialog<BrowserActiveDialog.FolderPicker> {
                it.copy(
                    currentFolder = null,
                    currentTitle = "",
                    subdirectories = emptyList(),
                    loading = false,
                    errorRes = null,
                )
            }
        }
    }

    private fun loadPickerDirectory(
        folder: LocalFolderId,
        title: String,
    ) {
        pickerLoadJob?.cancel()
        updateDialog<BrowserActiveDialog.FolderPicker> {
            it.copy(
                currentFolder = folder,
                currentTitle = title,
                subdirectories = emptyList(),
                loading = true,
                errorRes = null,
            )
        }
        pickerLoadJob =
            viewModelScope.launch {
                val subdirs = fileManager.listSubdirectories(folder)
                updateDialog<BrowserActiveDialog.FolderPicker> { current ->
                    if (current.currentFolder == folder) {
                        current.copy(subdirectories = subdirs, loading = false)
                    } else {
                        current
                    }
                }
            }
    }

    private fun submitCreateFolder() {
        val picker = uiState.value.dialog as? BrowserActiveDialog.FolderPicker ?: return
        val parent = picker.currentFolder ?: return
        if (picker.transferring) return
        val name = picker.newFolderInput
        viewModelScope.launch {
            when (val result = fileManager.createDirectory(parent, name)) {
                FileOperationResult.Success -> {
                    val refreshed = fileManager.listSubdirectories(parent)
                    updateDialog<BrowserActiveDialog.FolderPicker> {
                        it.copy(
                            creatingFolder = false,
                            newFolderInput = "",
                            subdirectories = refreshed,
                            errorRes = null,
                        )
                    }
                }

                is FileOperationResult.Failure -> {
                    if (result.error == FileOperationError.PermissionRequired) {
                        updateState {
                            it.copy(dialog = BrowserActiveDialog.PermissionRequired(permissions.usesLegacyWritePermission()))
                        }
                    } else {
                        updateDialog<BrowserActiveDialog.FolderPicker> {
                            it.copy(errorRes = errorMessageRes(result.error))
                        }
                    }
                }
            }
        }
    }

    private fun submitRename() {
        val dialog = uiState.value.dialog as? BrowserActiveDialog.Rename ?: return
        if (dialog.submitting) return
        updateDialog<BrowserActiveDialog.Rename> { it.copy(submitting = true, errorRes = null) }
        activeOperationJob =
            viewModelScope.launch {
                val result =
                    when (val target = dialog.target) {
                        is BrowserActionTarget.LocalVideoItem -> fileManager.renameVideo(target.video, target.parentFolder, dialog.input)
                        is BrowserActionTarget.LocalFolderItem -> fileManager.renameFolder(target.folder.id, dialog.input)
                        is BrowserActionTarget.LanVideoItem -> FileOperationResult.Failure(FileOperationError.PermissionRequired)
                    }
                handleOperationOutcome(
                    result = result,
                    successToastRes = R.string.browser_rename_succeeded,
                    onFailure = { errorRes ->
                        updateDialog<BrowserActiveDialog.Rename> { it.copy(submitting = false, errorRes = errorRes) }
                    },
                )
            }
    }

    private fun submitDelete() {
        val dialog = uiState.value.dialog as? BrowserActiveDialog.ConfirmDelete ?: return
        if (dialog.submitting) return
        updateDialog<BrowserActiveDialog.ConfirmDelete> { it.copy(submitting = true, errorRes = null) }
        activeOperationJob =
            viewModelScope.launch {
                val result =
                    when (val target = dialog.target) {
                        is BrowserActionTarget.LocalVideoItem -> fileManager.deleteVideo(target.video, target.parentFolder)
                        is BrowserActionTarget.LocalFolderItem -> fileManager.deleteFolder(target.folder.id)
                        is BrowserActionTarget.LanVideoItem -> FileOperationResult.Failure(FileOperationError.PermissionRequired)
                    }
                handleOperationOutcome(
                    result = result,
                    successToastRes = R.string.browser_delete_succeeded,
                    onFailure = { errorRes ->
                        updateDialog<BrowserActiveDialog.ConfirmDelete> { it.copy(submitting = false, errorRes = errorRes) }
                    },
                )
            }
    }

    private fun submitTransfer() {
        val dialog = uiState.value.dialog as? BrowserActiveDialog.FolderPicker ?: return
        val destination = dialog.currentFolder ?: return
        if (dialog.transferring) return
        updateDialog<BrowserActiveDialog.FolderPicker> { it.copy(transferring = true, errorRes = null) }
        activeOperationJob =
            viewModelScope.launch {
                val result =
                    when (val target = dialog.target) {
                        is BrowserActionTarget.LocalVideoItem -> {
                            fileManager.transferVideo(target.video, target.parentFolder, destination, dialog.mode)
                        }

                        is BrowserActionTarget.LocalFolderItem -> {
                            fileManager.transferFolder(target.folder.id, destination, dialog.mode)
                        }

                        is BrowserActionTarget.LanVideoItem -> {
                            FileOperationResult.Failure(FileOperationError.PermissionRequired)
                        }
                    }
                val toastRes =
                    if (dialog.mode == FileTransferMode.MOVE) {
                        R.string.browser_move_succeeded
                    } else {
                        R.string.browser_copy_succeeded
                    }
                handleOperationOutcome(
                    result = result,
                    successToastRes = toastRes,
                    onFailure = { errorRes ->
                        updateDialog<BrowserActiveDialog.FolderPicker> { it.copy(transferring = false, errorRes = errorRes) }
                    },
                )
            }
    }

    private fun submitAddToPlaylist(
        playlistId: Long,
        playlistName: String,
    ) {
        val dialog = uiState.value.dialog as? BrowserActiveDialog.AddToPlaylist ?: return
        if (dialog.submitting) return
        updateDialog<BrowserActiveDialog.AddToPlaylist> { it.copy(submitting = true, errorRes = null) }
        viewModelScope.launch {
            try {
                playlists.add(playlistId, dialog.source)
                updateState { it.copy(dialog = null) }
                sendEffect(BrowserActionsEffect.ShowToastFormatted(R.string.browser_added_to_playlist, playlistName))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                updateDialog<BrowserActiveDialog.AddToPlaylist> {
                    it.copy(submitting = false, errorRes = R.string.player_operation_failed)
                }
            }
        }
    }

    private fun submitCreatePlaylistAndAdd(rawName: String) {
        val dialog = uiState.value.dialog as? BrowserActiveDialog.AddToPlaylist ?: return
        if (dialog.submitting) return
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return
        updateDialog<BrowserActiveDialog.AddToPlaylist> { it.copy(submitting = true, errorRes = null) }
        viewModelScope.launch {
            try {
                playlists.createAndAdd(trimmed, dialog.source)
                updateState { it.copy(dialog = null) }
                sendEffect(BrowserActionsEffect.ShowToastFormatted(R.string.browser_added_to_playlist, trimmed))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                updateDialog<BrowserActiveDialog.AddToPlaylist> {
                    it.copy(submitting = false, errorRes = R.string.player_operation_failed)
                }
            }
        }
    }

    private suspend fun canModifyTarget(target: BrowserActionTarget): Boolean =
        when (target) {
            is BrowserActionTarget.LocalVideoItem -> fileManager.canWriteInto(target.parentFolder)
            is BrowserActionTarget.LocalFolderItem -> fileManager.canModifyFolder(target.folder.id)
            is BrowserActionTarget.LanVideoItem -> false
        }

    private fun resolveInitialPickerFolder(
        target: BrowserActionTarget,
        roots: List<LocalDirectoryNode>,
    ): LocalFolderId? {
        val preferred =
            when (target) {
                is BrowserActionTarget.LocalVideoItem -> target.parentFolder
                is BrowserActionTarget.LocalFolderItem -> target.folder.id.parent
                is BrowserActionTarget.LanVideoItem -> null
            }
        if (preferred != null && roots.any { preferred.isSelfOrDescendantOf(it.id) }) {
            return preferred
        }
        return roots.singleOrNull()?.id
    }

    private fun folderTitle(
        folder: LocalFolderId?,
        roots: List<LocalDirectoryNode>,
    ): String {
        if (folder == null) return ""
        val matchingRoot = roots.firstOrNull { it.id == folder }
        if (matchingRoot != null) return matchingRoot.displayName
        return folder.name.ifEmpty {
            roots.firstOrNull { folder.isSelfOrDescendantOf(it.id) }?.displayName.orEmpty()
        }
    }

    private fun handleOperationOutcome(
        result: FileOperationResult,
        successToastRes: Int,
        onFailure: (Int) -> Unit,
    ) {
        when (result) {
            FileOperationResult.Success -> {
                updateState { it.copy(dialog = null) }
                sendEffect(BrowserActionsEffect.ShowToastRes(successToastRes))
            }

            is FileOperationResult.Failure -> {
                if (result.error == FileOperationError.PermissionRequired) {
                    updateState {
                        it.copy(dialog = BrowserActiveDialog.PermissionRequired(permissions.usesLegacyWritePermission()))
                    }
                } else {
                    onFailure(errorMessageRes(result.error))
                }
            }
        }
    }

    private fun errorMessageRes(error: FileOperationError): Int =
        when (error) {
            FileOperationError.PermissionRequired -> R.string.browser_write_permission_message
            FileOperationError.InvalidName -> R.string.browser_error_invalid_name
            FileOperationError.AlreadyExists -> R.string.browser_error_already_exists
            FileOperationError.SameDestination -> R.string.browser_error_same_destination
            FileOperationError.SubdirectoryConflict -> R.string.browser_error_subdirectory_conflict
            FileOperationError.SourceNotFound -> R.string.browser_error_source_not_found
            FileOperationError.IoFailed -> R.string.browser_error_io_failed
        }

    private fun isBusyOperationActive(): Boolean =
        when (val current = uiState.value.dialog) {
            is BrowserActiveDialog.Rename -> current.submitting
            is BrowserActiveDialog.ConfirmDelete -> current.submitting
            is BrowserActiveDialog.AddToPlaylist -> current.submitting
            is BrowserActiveDialog.FolderPicker -> current.transferring
            else -> false
        }

    private fun cancelBackgroundQueries() {
        inspectJob?.cancel()
        inspectJob = null
        pickerLoadJob?.cancel()
        pickerLoadJob = null
    }

    private inline fun <reified T : BrowserActiveDialog> updateDialog(crossinline transform: (T) -> T) {
        updateState { state ->
            val current = state.dialog as? T ?: return@updateState state
            state.copy(dialog = transform(current))
        }
    }
}

/**
 * 按服务器标识查询当前已保存局域网服务器的显示名称，保留协程取消信号并忽略普通读取异常。
 *
 * @param servers 局域网服务器配置仓库。
 * @param serverId 待查找的服务器唯一标识。
 * @return 匹配的服务器显示名称；未找到或读取失败时返回空。
 */
internal suspend fun resolveLanServerName(
    servers: LanServerRepository,
    serverId: String,
): String? =
    try {
        servers.servers.first().firstOrNull { it.serverId == serverId }?.displayName
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        null
    }
