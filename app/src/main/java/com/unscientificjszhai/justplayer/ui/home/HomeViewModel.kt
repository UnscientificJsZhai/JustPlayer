package com.unscientificjszhai.justplayer.ui.home

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.MediaPermissionState
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 描述首页可浏览的本地来源及其授权范围。
 *
 * @property folders 当前授权范围内的本地目录摘要。
 * @property permission 系统当前授予的视频访问范围。
 * @property loading 首次媒体索引结果尚未到达时为真。
 */
@Immutable
data class HomeState(
    val folders: List<LocalFolderSummary> = emptyList(),
    val permission: MediaPermissionState,
    val loading: Boolean = true,
) : UiState

/** 表示首页发起的本地媒体刷新、授权或导航操作。 */
sealed interface HomeIntent : UiIntent {
    /** 重新读取媒体授权范围并请求刷新本地索引。 */
    data object Refresh : HomeIntent

    /** 请求系统显示与当前 Android 版本相应的视频权限弹窗。 */
    data object RequestPermission : HomeIntent

    /** 要求前往系统应用详情页以调整媒体权限。 */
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
    /**
     * 启动系统媒体权限申请。
     *
     * @property permissions 本次交给系统申请的权限名称。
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
 * 订阅本地媒体目录并在权限或内容变化后更新首页。
 *
 * @param library 提供首页目录并刷新本地媒体索引。
 * @param permissions 查询系统授予的媒体范围并构造权限申请。
 */
@HiltViewModel
class HomeViewModel
    @Inject
    constructor(
        private val library: LocalMediaRepository,
        private val permissions: MediaPermissionManager,
    ) : MviViewModel<HomeState, HomeIntent, HomeEffect>(HomeState(permission = permissions.currentState())) {
        init {
            viewModelScope.launch {
                library.library.collect { snapshot -> updateState { it.copy(folders = snapshot.homeFolders, loading = false) } }
            }
        }

        /**
         * 执行首页刷新，或将需要系统及导航处理的操作转交给页面。
         *
         * @param intent 用户动作或前台刷新请求。
         */
        override fun dispatch(intent: HomeIntent) {
            when (intent) {
                HomeIntent.Refresh -> {
                    updateState { it.copy(permission = permissions.currentState()) }
                    library.refresh()
                }

                HomeIntent.RequestPermission -> {
                    sendEffect(HomeEffect.RequestPermission(permissions.requestedPermissions().toList()))
                }

                HomeIntent.OpenSystemSettings -> {
                    sendEffect(HomeEffect.OpenSystemSettings)
                }

                is HomeIntent.Open -> {
                    sendEffect(HomeEffect.Navigate(intent.destination))
                }
            }
        }
    }
