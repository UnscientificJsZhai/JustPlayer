package com.unscientificjszhai.justplayer.ui.lan

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.isVideoFileName
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LanThumbnailRepository
import com.unscientificjszhai.justplayer.ui.browser.BrowserEntry
import com.unscientificjszhai.justplayer.ui.browser.FolderEffect
import com.unscientificjszhai.justplayer.ui.browser.FolderIntent
import com.unscientificjszhai.justplayer.ui.browser.FolderState
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.navigation.LanFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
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
 * 依据路由和局域网权限列举共享目录，保留子目录及可播放视频。
 *
 * @param savedState 提供服务器、当前目录及标题的路由参数。
 * @param browser 读取指定共享目录的仓库。
 * @param permissions 检查应用的局域网访问权限。
 * @param thumbnails 生成或复用远程视频的预览帧。
 */
@HiltViewModel
class LanFolderViewModel
    @Inject
    constructor(
        savedState: SavedStateHandle,
        private val browser: LanFileBrowserRepository,
        private val permissions: LanPermissionManager,
        private val thumbnails: LanThumbnailRepository,
    ) : MviViewModel<LanDirectoryState, FolderIntent, FolderEffect>(
            LanDirectoryState(FolderState(savedState.toRoute<LanFolderRoute>().title, loading = true)),
        ) {
        val route = savedState.toRoute<LanFolderRoute>()
        private var listing: Job? = null
        private var loaded = false
        private var lastPermission: LanPermissionState? = null
        private val thumbnailTasks = ConcurrentHashMap<String, Deferred<Bitmap?>>()

        /**
         * 重新读取共享目录、首次进入按需加载或请求进入选定项目。
         *
         * @param intent 来自共享目录的刷新或导航操作。
         */
        override fun dispatch(intent: FolderIntent) {
            when (intent) {
                FolderIntent.Back -> sendEffect(FolderEffect.Back)
                is FolderIntent.Open -> sendEffect(FolderEffect.Open(intent.destination))
                FolderIntent.EnsureLoaded -> if (!loaded || lastPermission != permissions.currentState()) reload()
                FolderIntent.Refresh -> reload()
            }
        }

        private fun reload() {
            listing?.cancel()
            val permission = permissions.currentState()
            lastPermission = permission
            if (permission != LanPermissionState.GRANTED) {
                loaded = false
                updateState { LanDirectoryState(FolderState(route.title)) }
                return
            }
            thumbnailTasks.values.forEach { it.cancel() }
            thumbnailTasks.clear()
            listing =
                viewModelScope.launch {
                    updateState { it.copy(folder = it.folder.copy(loading = true), error = null) }
                    try {
                        val nodes = browser.list(route.serverId, route.remotePath)
                        val files = mutableMapOf<String, LanRemoteNode>()
                        val entries =
                            nodes
                                .filter { it.directory || isVideoFileName(it.name) }
                                .sortedWith(
                                    compareByDescending<LanRemoteNode> { it.directory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
                                ).map { node ->
                                    val key = LanMediaKey(route.serverId, node.relativePath).encode()
                                    val destination =
                                        if (node.directory) {
                                            LanFolderRoute(route.serverId, node.relativePath, node.name)
                                        } else {
                                            files[key] = node
                                            PlayerRoute(key)
                                        }
                                    BrowserEntry(key, node.name, destination)
                                }
                        loaded = true
                        updateState { LanDirectoryState(FolderState(route.title, entries), files) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        loaded = false
                        updateState { LanDirectoryState(FolderState(route.title), error = connectionError(error)) }
                    }
                }
        }

        /**
         * 为远程文件请求缩略图，并在同一文件元信息未变化时复用进行中或已完成的任务。
         *
         * @param node 当前共享目录中的视频节点。
         * @param visible 请求发起时该节点是否位于当前可见视口内。
         * @return 可显示的预览帧，所用协议或文件无法提供预览时为空。
         */
        suspend fun thumbnail(
            node: LanRemoteNode,
            visible: Boolean = true,
        ): Bitmap? = thumbnailTask(node, visible).await()

        /**
         * 预加载当前可视区域之后相邻远程视频的缩略图。
         *
         * @param nodes 需要提前触发加载的远程视频节点列表。
         */
        fun prefetch(nodes: List<LanRemoteNode>) {
            nodes.forEach { node -> thumbnailTask(node, visible = false) }
        }

        private fun thumbnailTask(
            node: LanRemoteNode,
            visible: Boolean,
        ): Deferred<Bitmap?> {
            val taskKey = "${node.relativePath}|${node.lastModifiedEpochMs}|${node.sizeBytes}"
            return thumbnailTasks.computeIfAbsent(taskKey) {
                viewModelScope.async {
                    try {
                        thumbnails.load(route.serverId, node, visible)
                    } catch (cancelled: CancellationException) {
                        thumbnailTasks.remove(taskKey)
                        throw cancelled
                    } catch (error: Exception) {
                        thumbnailTasks.remove(taskKey)
                        throw error
                    }
                }
            }
        }
    }
