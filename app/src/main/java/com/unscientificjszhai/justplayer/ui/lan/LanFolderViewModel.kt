package com.unscientificjszhai.justplayer.ui.lan

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.withOperationFailure
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.FileSortOption
import com.unscientificjszhai.justplayer.domain.model.FileSorter
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.StoredWatchProgress
import com.unscientificjszhai.justplayer.domain.model.isVideoFileName
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LanThumbnailRepository
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.repository.WatchHistoryRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResolveResumeActionUseCase
import com.unscientificjszhai.justplayer.ui.browser.BrowserActionTarget
import com.unscientificjszhai.justplayer.ui.browser.BrowserEntry
import com.unscientificjszhai.justplayer.ui.browser.FolderEffect
import com.unscientificjszhai.justplayer.ui.browser.FolderIntent
import com.unscientificjszhai.justplayer.ui.browser.FolderState
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.navigation.LanFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 将通用目录卡片与可生成缩略图的远程文件关联。
 *
 * @property folder 共享目录的标题、卡片及加载状态。
 * @property files 以卡片键索引的远程视频节点。
 * @property error 目录读取失败时的提示资源，成功时为空。
 */
@Immutable
data class LanDirectoryState(
    val folder: FolderState,
    val files: Map<String, LanRemoteNode> = emptyMap(),
    val error: Int? = null,
) : UiState

/**
 * 依据路由、局域网权限和全局排序设置列举共享目录，保留子目录及可播放视频。
 *
 * @param savedState 提供服务器、当前目录及标题的路由参数。
 * @param browser 读取指定共享目录的仓库。
 * @param permissions 检查应用的局域网访问权限。
 * @param thumbnails 生成或复用远程视频的预览帧。
 * @param settings 读写全局文件列表排序偏好的设置仓库。
 * @param watchHistory 实时提供当前远程文件观看进度的历史仓库。
 */
@HiltViewModel
class LanFolderViewModel internal constructor(
    savedState: SavedStateHandle,
    private val browser: LanFileBrowserRepository,
    private val permissions: LanPermissionManager,
    private val thumbnails: LanThumbnailRepository,
    private val settings: SettingsRepository = SettingsRepository.inMemory(),
    private val watchHistory: WatchHistoryRepository = WatchHistoryRepository.inMemory(),
) : MviViewModel<LanDirectoryState, FolderIntent, FolderEffect>(
        LanDirectoryState(FolderState(savedState.toRoute<LanFolderRoute>().title, loading = true)),
    ) {
    val route = savedState.toRoute<LanFolderRoute>()
    private var persistenceScope: CoroutineScope? = null
    private var listing: Job? = null
    private var loaded = false
    private var lastPermission: LanPermissionState? = null
    private var rawNodes: List<LanRemoteNode> = emptyList()
    private var currentSort: FileSortOption = FileSortOption()
    private var currentProgress: Map<String, StoredWatchProgress> = emptyMap()

    /**
     * 供 Hilt 注入真实仓库与应用级持久化作用域的构造入口。
     *
     * @param savedState 提供服务器、当前目录及标题的路由参数。
     * @param browser 读取指定共享目录的仓库。
     * @param permissions 检查应用的局域网访问权限。
     * @param thumbnails 生成或复用远程视频的预览帧。
     * @param settings 读写全局文件列表排序偏好的设置仓库。
     * @param watchHistory 实时提供当前远程文件观看进度的历史仓库。
     * @param appScope 用于保存排序偏好的应用级作用域，避免离开目录时取消落盘。
     */
    @Inject
    constructor(
        savedState: SavedStateHandle,
        browser: LanFileBrowserRepository,
        permissions: LanPermissionManager,
        thumbnails: LanThumbnailRepository,
        settings: SettingsRepository,
        watchHistory: WatchHistoryRepository,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(savedState, browser, permissions, thumbnails, settings, watchHistory) {
        persistenceScope = appScope
    }

    init {
        val sortFlow = settings.settings.map { it.appearance.fileSort }.distinctUntilChanged()
        viewModelScope.launch {
            combine(sortFlow, watchHistory.activeProgress) { sort, progress -> sort to progress }
                .collect { (sort, progress) ->
                    currentSort = sort
                    currentProgress = progress
                    if (loaded) {
                        val (entries, files) = buildEntries(rawNodes, sort, progress)
                        updateState {
                            it.copy(
                                folder = it.folder.copy(entries = entries, sortOption = sort),
                                files = files,
                            )
                        }
                    } else {
                        updateState { it.copy(folder = it.folder.copy(sortOption = sort)) }
                    }
                }
        }
    }

    /**
     * 重新读取共享目录、首次进入按需加载、切换全局排序或请求进入选定项目。
     *
     * @param intent 来自共享目录的刷新、排序或导航操作。
     */
    override fun dispatch(intent: FolderIntent) {
        when (intent) {
            FolderIntent.Back -> {
                sendEffect(FolderEffect.Back)
            }

            is FolderIntent.Open -> {
                sendEffect(FolderEffect.Open(intent.destination))
            }

            FolderIntent.EnsureLoaded -> {
                if (!loaded || lastPermission != permissions.currentState()) reload(showRefreshing = false)
            }

            FolderIntent.Refresh -> {
                reload(showRefreshing = true)
            }

            is FolderIntent.ChangeSort -> {
                (persistenceScope ?: viewModelScope).launch {
                    settings.update { current ->
                        current.copy(appearance = current.appearance.copy(fileSort = intent.sort))
                    }
                }
            }
        }
    }

    private fun reload(showRefreshing: Boolean) {
        listing?.cancel()
        val permission = permissions.currentState()
        lastPermission = permission
        if (permission != LanPermissionState.GRANTED) {
            loaded = false
            rawNodes = emptyList()
            updateState { LanDirectoryState(FolderState(route.title, sortOption = currentSort)) }
            return
        }
        listing =
            viewModelScope.launch {
                updateState {
                    it.copy(
                        folder =
                            it.folder.copy(
                                loading = it.folder.entries.isEmpty(),
                                refreshing = showRefreshing,
                                sortOption = currentSort,
                            ),
                        error = null,
                    )
                }
                withOperationFailure(
                    recover = { error ->
                        ensureActive()
                        loaded = false
                        rawNodes = emptyList()
                        updateState {
                            LanDirectoryState(
                                FolderState(route.title, sortOption = currentSort),
                                error = connectionError(error),
                            )
                        }
                    },
                ) {
                    val nodes = browser.list(route.serverId, route.remotePath)
                    ensureActive()
                    rawNodes = nodes
                    val (entries, files) = buildEntries(nodes, currentSort, currentProgress)
                    loaded = true
                    updateState {
                        LanDirectoryState(FolderState(route.title, entries, sortOption = currentSort), files)
                    }
                }
            }
    }

    private fun buildEntries(
        nodes: List<LanRemoteNode>,
        sort: FileSortOption,
        progress: Map<String, StoredWatchProgress>,
    ): Pair<List<BrowserEntry>, Map<String, LanRemoteNode>> {
        val files = mutableMapOf<String, LanRemoteNode>()
        val entries =
            FileSorter
                .sortLanNodes(
                    nodes.filter { it.directory || isVideoFileName(it.name) },
                    sort,
                ).map { node ->
                    val key = LanMediaKey(route.serverId, node.relativePath).encode()
                    val destination =
                        if (node.directory) {
                            LanFolderRoute(route.serverId, node.relativePath, node.name)
                        } else {
                            files[key] = node
                            PlayerRoute(key)
                        }
                    val signature = ContentSignature(node.sizeBytes, node.lastModifiedEpochMs)
                    val actionTarget =
                        if (node.directory) {
                            null
                        } else {
                            val lanVideo =
                                MediaSource.LanVideo(
                                    serverId = route.serverId,
                                    relativePath = node.relativePath,
                                    displayName = node.name,
                                    signature = signature,
                                    createdAtEpochMs = node.createdAtEpochMs,
                                )
                            BrowserActionTarget.LanVideoItem(lanVideo, node)
                        }
                    val watchProgress =
                        if (node.directory) {
                            null
                        } else {
                            ResolveResumeActionUseCase.displayProgress(progress[key], signature)
                        }
                    BrowserEntry(key, node.name, destination, actionTarget = actionTarget, watchProgress = watchProgress)
                }
        return entries to files
    }

    /**
     * 按视口优先级向缩略图仓库请求当前版本的预览，跟随调用方的生命周期取消。
     *
     * @param node 当前共享目录中的视频节点。
     * @param visible 请求发起时该节点是否位于当前可见视口内。
     * @return 可显示的预览帧，所用协议或文件无法提供预览时为空。
     */
    suspend fun thumbnail(
        node: LanRemoteNode,
        visible: Boolean = true,
    ): Bitmap? = thumbnails.load(route.serverId, node, visible)
}
