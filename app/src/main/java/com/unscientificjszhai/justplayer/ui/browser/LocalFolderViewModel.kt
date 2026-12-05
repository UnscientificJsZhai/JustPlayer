package com.unscientificjszhai.justplayer.ui.browser

import android.graphics.Bitmap
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.LocalFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

/** 表示目录视图模型要求导航层执行的一次性跳转。 */
sealed interface FolderEffect : UiEffect {
    /** 要求导航层弹出当前目录。 */
    data object Back : FolderEffect

    /**
     * 要求导航层进入选定目录或播放器。
     *
     * @property destination 已解析的目标路由。
     */
    data class Open(
        val destination: AppDestination,
    ) : FolderEffect
}

/**
 * 订阅本地媒体索引，按路由中的来源和相对路径筛选子目录与视频卡片。
 *
 * @param savedState 保存当前目录的路由参数。
 * @param repository 提供索引快照并接受刷新请求。
 * @param thumbnails 负责读取或生成本地视频预览的加载器。
 */
@HiltViewModel
class LocalFolderViewModel
    @Inject
    constructor(
        savedState: SavedStateHandle,
        private val repository: LocalMediaRepository,
        private val thumbnails: LocalThumbnailRepository,
    ) : MviViewModel<FolderState, FolderIntent, FolderEffect>(
            FolderState(savedState.toRoute<LocalFolderRoute>().title, loading = true),
        ) {
        private var emissions = 0L
        private var refreshJob: Job? = null

        init {
            val route = savedState.toRoute<LocalFolderRoute>()
            val folderId = LocalFolderId(route.bucketKey, route.currentRelativePath)
            viewModelScope.launch {
                repository.library.collect { library ->
                    emissions += 1
                    val contents = library.contents(folderId)
                    val entries =
                        contents.folders.map { folder ->
                            val child = LocalFolderRoute(folder.id.bucketKey, folder.id.relativePath, folder.title)
                            BrowserEntry("folder/" + folder.id.relativePath, folder.title, child, folder.subtitle)
                        } +
                            contents.videos.map { video ->
                                BrowserEntry(video.mediaKey, video.displayName, PlayerRoute(video.mediaKey), video = video)
                            }
                    updateState { it.copy(entries = entries, loading = false, isNomedia = contents.isNomedia) }
                }
            }
        }

        /**
         * 刷新本地媒体索引或发出相应的目录导航事件。
         *
         * @param intent 当前目录收到的操作。
         */
        override fun dispatch(intent: FolderIntent) {
            when (intent) {
                FolderIntent.Back -> {
                    sendEffect(FolderEffect.Back)
                }

                FolderIntent.EnsureLoaded -> {
                    repository.refresh()
                }

                FolderIntent.Refresh -> {
                    refreshJob?.cancel()
                    refreshJob =
                        viewModelScope.launch {
                            val baseline = emissions
                            updateState { it.copy(refreshing = true) }
                            repository.refresh()
                            withTimeoutOrNull(5_000L.milliseconds) {
                                repository.scanning.first { it }
                                repository.scanning.first { !it }
                            } ?: withTimeoutOrNull(1_500L.milliseconds) {
                                repository.library.first { emissions > baseline }
                            }
                            updateState { it.copy(refreshing = false) }
                        }
                }

                is FolderIntent.Open -> {
                    sendEffect(FolderEffect.Open(intent.destination))
                }
            }
        }

        /**
         * 使用视频签名读取对应版本的缩略图。
         *
         * @param video 需要预览的本地视频。
         * @return 可显示的视频帧，无法生成预览时为空。
         */
        suspend fun thumbnail(video: MediaSource.LocalVideo): Bitmap? =
            thumbnails.load(video.mediaKey, video.playbackUri, video.signature.lastModifiedEpochMs, video.signature.sizeBytes)
    }
