package com.unscientificjszhai.justplayer.ui.home

import android.app.Activity
import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionGateway
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.domain.model.FileSortOption
import com.unscientificjszhai.justplayer.domain.model.FileSorter
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.repository.WatchHistoryRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResolveResumeActionUseCase
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 描述首页根列表的本地目录、直属视频、排序偏好、加载刷新态及其四级文件与媒体授权范围。
 *
 * @property folders 首页本地根层级展示的目录摘要。
 * @property videos 首页内置存储根目录直属的视频列表。
 * @property permission 系统当前授予的文件或视频访问级别。
 * @property supportsSpecialAllFilesAccess 当前设备是否通过系统特殊权限页授予所有文件访问权限（Android 11+）。
 * @property canRequestDialog 系统是否仍允许弹出运行时媒体/存储授权窗口（或调整部分授权范围）。
 * @property hasRequestedPermission 应用此前是否已经请求过运行时媒体或存储权限。
 * @property showAllFilesRationaleDialog 是否展示首次引导开启「所有文件访问权限」的应用内对话框。
 * @property loading 首次媒体索引结果尚未到达时为真。
 * @property refreshing 本地媒体索引正在扫描时为真，包括自动和手动触发的扫描。
 * @property sortOption 当前生效的文件列表排序字段与方向。
 * @property watchProgress 首页直属视频按媒体键索引的归一化观看进度比例，未观看或已播完的条目不包含在内。
 */
@Immutable
data class HomeState(
    val folders: List<LocalFolderSummary> = emptyList(),
    val videos: List<MediaSource.LocalVideo> = emptyList(),
    val permission: MediaPermissionState,
    val supportsSpecialAllFilesAccess: Boolean = true,
    val canRequestDialog: Boolean = true,
    val hasRequestedPermission: Boolean = false,
    val showAllFilesRationaleDialog: Boolean = false,
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val sortOption: FileSortOption = FileSortOption(),
    val watchProgress: Map<String, Float> = emptyMap(),
) : UiState

/** 表示首页发起的本地媒体刷新、排序、分级授权或导航操作。 */
sealed interface HomeIntent : UiIntent {
    /**
     * 启动或回到页面时同步权限状态、按需触发一次启动权限引导，并在权限发生变化时刷新本地索引。
     *
     * @property canRequestDialog 宿主 Activity 当前是否允许拉起系统运行时权限弹窗。
     */
    data class EnsureLoaded(
        val canRequestDialog: Boolean = true,
    ) : HomeIntent

    /**
     * 系统运行时存储或媒体权限弹窗返回后同步权限状态，并在授权变更或部分媒体重选后刷新本地索引。
     *
     * @property canRequestDialog 宿主 Activity 当前是否允许继续拉起系统运行时权限弹窗。
     */
    data class MediaPermissionReturned(
        val canRequestDialog: Boolean = true,
    ) : HomeIntent

    /** 用户手动下拉刷新，重新读取权限并触发本地索引扫描。 */
    data object Refresh : HomeIntent

    /**
     * 更新全局文件列表排序方式。
     *
     * @property sort 用户新选择的排序字段与方向。
     */
    data class ChangeSort(
        val sort: FileSortOption,
    ) : HomeIntent

    /**
     * 请求跳转系统「所有文件访问权限」设置页。
     *
     * @property fallbackToMediaOnReturn 未开启所有文件权限返回且仍为未授权时，是否自动降级申请运行时媒体权限。
     */
    data class RequestAllFilesAccess(
        val fallbackToMediaOnReturn: Boolean = true,
    ) : HomeIntent

    /** 在首次引导弹窗中确认前往开启「所有文件访问权限」（未开启返回后自动降级申请媒体权限）。 */
    data object ConfirmAllFilesAccess : HomeIntent

    /** 在首次引导弹窗中选择暂不开启所有文件权限，直接降级申请运行时媒体访问权限。 */
    data object FallbackToMediaPermission : HomeIntent

    /** 关闭首次「所有文件访问权限」引导弹窗，保留底栏供用户随时授权。 */
    data object DismissAllFilesDialog : HomeIntent

    /**
     * 从系统「所有文件访问权限」设置页返回（或设备无该页面立即回退）时同步状态并按需触发降级授权。
     *
     * @property canRequestDialog 宿主 Activity 当前是否允许拉起系统运行时媒体权限弹窗。
     */
    data class AllFilesSettingsReturned(
        val canRequestDialog: Boolean = true,
    ) : HomeIntent

    /** 请求系统显示运行时存储空间或视频权限弹窗（含 Android 14+ 部分授权调整）。 */
    data object RequestMediaPermission : HomeIntent

    /** 要求前往系统应用详情页以调整媒体或存储权限。 */
    data object OpenSystemSettings : HomeIntent

    /**
     * 请求导航至首页选中的入口。
     *
     * @property destination 待打开的目的地。
     */
    data class Open(
        val destination: AppDestination,
    ) : HomeIntent
}

/** 由首页执行的权限弹窗、系统设置或页面跳转。 */
sealed interface HomeEffect : UiEffect {
    /** 打开本应用在系统中的「所有文件访问权限」特殊授权页面。 */
    data object OpenAllFilesAccessSettings : HomeEffect

    /**
     * 启动系统运行时存储空间或媒体权限申请。
     *
     * @property permissions 本次交给系统申请的权限名称列表。
     */
    data class RequestPermission(
        val permissions: List<String>,
    ) : HomeEffect

    /** 打开本应用的 Android 详情设置页。 */
    data object OpenSystemSettings : HomeEffect

    /**
     * 执行首页操作产生的页面跳转。
     *
     * @property destination 已解析的导航目标。
     */
    data class Navigate(
        val destination: AppDestination,
    ) : HomeEffect
}

/**
 * 订阅本地媒体索引与全局排序偏好，并在权限或内容变化后更新首页，同时按「所有文件 -> 所有媒体 -> 部分媒体」顺序编排启动与降级授权流程。
 *
 * @param library 提供首页目录及直属视频并刷新本地媒体索引。
 * @param permissions 查询系统授予的文件或媒体层级、判断弹窗可行性并构造权限申请。
 * @param thumbnails 负责加载根目录直属视频缩略图的仓库。
 * @param settings 读写全局文件列表排序偏好的设置仓库。
 * @param watchHistory 实时提供当前文件观看进度的历史仓库。
 */
@HiltViewModel
class HomeViewModel internal constructor(
    private val library: LocalMediaRepository,
    private val permissions: MediaPermissionGateway,
    private val thumbnails: LocalThumbnailRepository,
    private val settings: SettingsRepository = SettingsRepository.inMemory(),
    private val watchHistory: WatchHistoryRepository = WatchHistoryRepository.inMemory(),
) : MviViewModel<HomeState, HomeIntent, HomeEffect>(
        HomeState(
            permission = permissions.currentState(),
            supportsSpecialAllFilesAccess = permissions.supportsSpecialAllFilesAccess(),
            canRequestDialog = permissions.canRequestDialog(null),
            hasRequestedPermission = permissions.hasRequestedBefore(),
        ),
    ) {
    private var persistenceScope: CoroutineScope? = null

    /**
     * 供 Hilt 注入真实本地仓库、系统权限管理器及设置仓库的主构造入口。
     *
     * @param library 提供首页目录及直属视频并刷新本地媒体索引。
     * @param permissions 查询系统授予的文件或媒体层级、判断弹窗可行性并构造权限申请。
     * @param thumbnails 负责加载根目录直属视频缩略图的仓库。
     * @param settings 读写全局文件列表排序偏好的设置仓库。
     * @param watchHistory 实时提供当前文件观看进度的历史仓库。
     * @param appScope 用于保存排序偏好的应用级作用域，避免页面退出时取消落盘。
     */
    @Inject
    constructor(
        library: LocalMediaRepository,
        permissions: MediaPermissionManager,
        thumbnails: LocalThumbnailRepository,
        settings: SettingsRepository,
        watchHistory: WatchHistoryRepository,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(library, permissions as MediaPermissionGateway, thumbnails, settings, watchHistory) {
        persistenceScope = appScope
    }

    private var startupPermissionChecked = false
    private var pendingFallbackToMedia = false

    init {
        val sortFlow = settings.settings.map { it.appearance.fileSort }.distinctUntilChanged()
        viewModelScope.launch {
            library.scanning.collect { scanning -> updateState { it.copy(refreshing = scanning) } }
        }
        viewModelScope.launch {
            combine(
                library.library,
                sortFlow,
                watchHistory.activeProgress,
            ) { snapshot, sort, progress -> Triple(snapshot, sort, progress) }
                .collect { (snapshot, sort, progress) ->
                    val sortedVideos = FileSorter.sortLocalVideos(snapshot.homeContents.videos, sort)
                    val videoProgress =
                        buildMap {
                            for (video in sortedVideos) {
                                val fraction =
                                    ResolveResumeActionUseCase.displayProgress(
                                        progress[video.mediaKey],
                                        video.signature,
                                        video.durationMs,
                                    )
                                if (fraction != null) {
                                    put(video.mediaKey, fraction)
                                }
                            }
                        }
                    updateState {
                        it.copy(
                            folders = FileSorter.sortFolders(snapshot.homeContents.folders, sort),
                            videos = sortedVideos,
                            loading = false,
                            sortOption = sort,
                            watchProgress = videoProgress,
                        )
                    }
                }
        }
    }

    /**
     * 判断当前宿主窗口是否允许弹出系统运行时存储或媒体权限弹窗。
     *
     * @param activity 承载首页的宿主 Activity，未获取到时按请求历史估算。
     * @return 可弹出系统权限对话框时返回真，必须进系统设置或已具备全部媒体权限时返回假。
     */
    fun canRequestDialog(activity: Activity?): Boolean = permissions.canRequestDialog(activity)

    /**
     * 执行首页刷新、首次未授权优先引导及链式降级授权，或将系统与导航操作转交给页面。
     *
     * @param intent 用户动作或生命周期触发的刷新与授权请求。
     */
    override fun dispatch(intent: HomeIntent) {
        when (intent) {
            is HomeIntent.EnsureLoaded -> handleEnsureLoaded(intent)
            is HomeIntent.MediaPermissionReturned -> handleMediaPermissionReturned(intent)
            HomeIntent.Refresh -> handleRefresh()
            is HomeIntent.ChangeSort -> handleChangeSort(intent.sort)
            is HomeIntent.RequestAllFilesAccess -> handleRequestAllFilesAccess(intent.fallbackToMediaOnReturn)
            HomeIntent.ConfirmAllFilesAccess -> handleRequestAllFilesAccess(fallbackToMediaOnReturn = true)
            HomeIntent.FallbackToMediaPermission -> handleRequestMediaPermission()
            HomeIntent.DismissAllFilesDialog -> {
                pendingFallbackToMedia = false
                updateState { it.copy(showAllFilesRationaleDialog = false) }
            }
            is HomeIntent.AllFilesSettingsReturned -> handleAllFilesSettingsReturned(intent)
            HomeIntent.RequestMediaPermission -> handleRequestMediaPermission()
            HomeIntent.OpenSystemSettings -> sendEffect(HomeEffect.OpenSystemSettings)
            is HomeIntent.Open -> sendEffect(HomeEffect.Navigate(intent.destination))
        }
    }

    private fun handleEnsureLoaded(intent: HomeIntent.EnsureLoaded) {
        val currentPermission = permissions.currentState()
        val supportsAllFiles = permissions.supportsSpecialAllFilesAccess()
        var showRationale = uiState.value.showAllFilesRationaleDialog
        var autoRequestRuntime = false

        if (!startupPermissionChecked) {
            startupPermissionChecked = true
            if (currentPermission == MediaPermissionState.DENIED) {
                if (supportsAllFiles && !permissions.hasRequestedAllFilesBefore()) {
                    permissions.markAllFilesRequested()
                    showRationale = true
                } else if (intent.canRequestDialog) {
                    permissions.markRequested()
                    autoRequestRuntime = true
                }
            }
        } else if (currentPermission != MediaPermissionState.DENIED) {
            showRationale = false
        }

        updateState {
            it.copy(
                permission = currentPermission,
                supportsSpecialAllFilesAccess = supportsAllFiles,
                canRequestDialog = intent.canRequestDialog,
                hasRequestedPermission = permissions.hasRequestedBefore(),
                showAllFilesRationaleDialog = showRationale,
            )
        }
        library.refreshIfPermissionChanged()
        if (autoRequestRuntime) {
            sendEffect(HomeEffect.RequestPermission(permissions.requestedPermissions().toList()))
        }
    }

    private fun handleMediaPermissionReturned(intent: HomeIntent.MediaPermissionReturned) {
        val currentPermission = permissions.currentState()
        updateState {
            it.copy(
                permission = currentPermission,
                supportsSpecialAllFilesAccess = permissions.supportsSpecialAllFilesAccess(),
                canRequestDialog = intent.canRequestDialog,
                hasRequestedPermission = permissions.hasRequestedBefore(),
                showAllFilesRationaleDialog = it.showAllFilesRationaleDialog && currentPermission == MediaPermissionState.DENIED,
            )
        }
        if (currentPermission == MediaPermissionState.PARTIAL_MEDIA) {
            // Android 14+ 重新选择允许访问的视频后权限枚举仍为 PARTIAL_MEDIA，需强制重扫以纳入新选文件。
            library.refresh()
        } else {
            library.refreshIfPermissionChanged()
        }
    }

    private fun handleRefresh() {
        updateState {
            it.copy(
                permission = permissions.currentState(),
                supportsSpecialAllFilesAccess = permissions.supportsSpecialAllFilesAccess(),
                hasRequestedPermission = permissions.hasRequestedBefore(),
            )
        }
        library.refresh()
    }

    private fun handleRequestAllFilesAccess(fallbackToMediaOnReturn: Boolean) {
        permissions.markAllFilesRequested()
        pendingFallbackToMedia = fallbackToMediaOnReturn && permissions.currentState() == MediaPermissionState.DENIED
        updateState { it.copy(showAllFilesRationaleDialog = false) }
        sendEffect(HomeEffect.OpenAllFilesAccessSettings)
    }

    private fun handleChangeSort(sort: FileSortOption) {
        (persistenceScope ?: viewModelScope).launch {
            settings.update { current ->
                current.copy(appearance = current.appearance.copy(fileSort = sort))
            }
        }
    }

    private fun handleAllFilesSettingsReturned(intent: HomeIntent.AllFilesSettingsReturned) {
        val currentPermission = permissions.currentState()
        val shouldFallback =
            pendingFallbackToMedia &&
                currentPermission == MediaPermissionState.DENIED &&
                intent.canRequestDialog
        pendingFallbackToMedia = false
        if (shouldFallback) {
            permissions.markRequested()
        }
        updateState {
            it.copy(
                permission = currentPermission,
                supportsSpecialAllFilesAccess = permissions.supportsSpecialAllFilesAccess(),
                canRequestDialog = intent.canRequestDialog,
                hasRequestedPermission = permissions.hasRequestedBefore(),
                showAllFilesRationaleDialog = false,
            )
        }
        library.refreshIfPermissionChanged()
        if (shouldFallback) {
            sendEffect(HomeEffect.RequestPermission(permissions.requestedPermissions().toList()))
        }
    }

    private fun handleRequestMediaPermission() {
        pendingFallbackToMedia = false
        permissions.markAllFilesRequested()
        permissions.markRequested()
        updateState {
            it.copy(
                hasRequestedPermission = true,
                showAllFilesRationaleDialog = false,
            )
        }
        sendEffect(HomeEffect.RequestPermission(permissions.requestedPermissions().toList()))
    }

    /**
     * 按视频签名加载首页内置存储根目录直属视频的缩略图。
     *
     * @param video 需要预览的本地视频。
     * @return 可显示的视频帧，无法生成预览时为空。
     */
    suspend fun thumbnail(video: MediaSource.LocalVideo): Bitmap? =
        thumbnails.load(video.mediaKey, video.playbackUri, video.signature.lastModifiedEpochMs, video.signature.sizeBytes)
}
