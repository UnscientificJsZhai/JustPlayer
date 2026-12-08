package com.unscientificjszhai.justplayer.ui.browser

import android.graphics.Bitmap
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.domain.model.FileSorter
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.repository.WatchHistoryRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResolveResumeActionUseCase
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.LocalFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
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
 * 订阅本地媒体索引，按路由中的来源、相对路径与全局排序设置筛选并排列子目录与视频卡片。
 *
 * @param savedState 保存当前目录的路由参数。
 * @param repository 提供索引快照并接受刷新请求。
 * @param thumbnails 负责读取或生成本地视频预览的加载器。
 * @param settings 读写全局文件列表排序偏好的设置仓库。
 * @param watchHistory 实时提供当前文件观看进度的历史仓库。
 */
@HiltViewModel
class LocalFolderViewModel internal constructor(
    savedState: SavedStateHandle,
    private val repository: LocalMediaRepository,
    private val thumbnails: LocalThumbnailRepository,
    private val settings: SettingsRepository = SettingsRepository.inMemory(),
    private val watchHistory: WatchHistoryRepository = WatchHistoryRepository.inMemory(),
) : MviViewModel<FolderState, FolderIntent, FolderEffect>(
        FolderState(savedState.toRoute<LocalFolderRoute>().title, loading = true),
    ) {
    private var persistenceScope: CoroutineScope? = null
    private var emissions = 0L
    private var refreshJob: Job? = null

    /**
     * 供 Hilt 注入真实仓库与应用级持久化作用域的构造入口。
     *
     * @param savedState 保存当前目录的路由参数。
     * @param repository 提供索引快照并接受刷新请求。
     * @param thumbnails 负责读取或生成本地视频预览的加载器。
     * @param settings 读写全局文件列表排序偏好的设置仓库。
     * @param watchHistory 实时提供当前文件观看进度的历史仓库。
     * @param appScope 用于保存排序偏好的应用级作用域，避免离开目录时取消落盘。
     */
    @Inject
    constructor(
        savedState: SavedStateHandle,
        repository: LocalMediaRepository,
        thumbnails: LocalThumbnailRepository,
        settings: SettingsRepository,
        watchHistory: WatchHistoryRepository,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(savedState, repository, thumbnails, settings, watchHistory) {
        persistenceScope = appScope
    }

    init {
        val route = savedState.toRoute<LocalFolderRoute>()
        val folderId = LocalFolderId(route.bucketKey, route.currentRelativePath)
        val sortFlow = settings.settings.map { it.appearance.fileSort }.distinctUntilChanged()
        viewModelScope.launch {
            combine(
                repository.library.onEach { emissions += 1 },
                sortFlow,
                watchHistory.activeProgress,
            ) { library, sort, progress -> Triple(library, sort, progress) }
                .collect { (library, sort, progress) ->
                    val contents = library.contents(folderId)
                    val sortedFolders = FileSorter.sortFolders(contents.folders, sort)
                    val sortedVideos = FileSorter.sortLocalVideos(contents.videos, sort)
                    val entries =
                        sortedFolders.map { folder ->
                            val child = LocalFolderRoute(folder.id.bucketKey, folder.id.relativePath, folder.title)
                            val target =
                                if (folder.id.relativePath.isNotEmpty()) {
                                    BrowserActionTarget.LocalFolderItem(folder)
                                } else {
                                    null
                                }
                            BrowserEntry(
                                key = "folder/" + folder.id.relativePath,
                                title = folder.title,
                                destination = child,
                                subtitle = folder.subtitle,
                                actionTarget = target,
                            )
                        } +
                            sortedVideos.map { video ->
                                BrowserEntry(
                                    key = video.mediaKey,
                                    title = video.displayName,
                                    destination = PlayerRoute(video.mediaKey),
                                    video = video,
                                    actionTarget = BrowserActionTarget.LocalVideoItem(video, folderId),
                                    watchProgress =
                                        ResolveResumeActionUseCase.displayProgress(
                                            progress[video.mediaKey],
                                            video.signature,
                                            video.durationMs,
                                        ),
                                )
                            }
                    updateState {
                        it.copy(
                            entries = entries,
                            loading = false,
                            isNomedia = contents.isNomedia,
                            sortOption = sort,
                        )
                    }
                }
        }
    }

    /**
     * 刷新本地媒体索引、切换全局排序方式或发出相应的目录导航事件。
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

            is FolderIntent.ChangeSort -> {
                (persistenceScope ?: viewModelScope).launch {
                    settings.update { current ->
                        current.copy(appearance = current.appearance.copy(fileSort = intent.sort))
                    }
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
