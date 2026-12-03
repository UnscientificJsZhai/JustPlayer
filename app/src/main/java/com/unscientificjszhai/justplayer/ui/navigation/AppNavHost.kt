package com.unscientificjszhai.justplayer.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.toRoute
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.ui.browser.LocalFolderDestination
import com.unscientificjszhai.justplayer.ui.components.isWideWindow
import com.unscientificjszhai.justplayer.ui.home.HomeDestination
import com.unscientificjszhai.justplayer.ui.lan.LanFolderDestination
import com.unscientificjszhai.justplayer.ui.lan.LanServersHost
import com.unscientificjszhai.justplayer.ui.lan.LanServersManageScreen
import com.unscientificjszhai.justplayer.ui.playlist.PlaylistsDestination
import com.unscientificjszhai.justplayer.ui.settings.LocalDirectoriesDestination
import com.unscientificjszhai.justplayer.ui.settings.OpenSourceLicensesScreen
import com.unscientificjszhai.justplayer.ui.settings.SettingsIntent
import com.unscientificjszhai.justplayer.ui.settings.SettingsScreen
import com.unscientificjszhai.justplayer.ui.settings.SettingsState

private const val WIDE_SETTINGS_CATEGORY = "wideSettingsCategory"

/**
 * 注册首页、媒体浏览和设置等目的地，管理页面间的返回栈与预测返回，并将播放路由拉起至独立播放窗口。
 *
 * @param navController 管理当前页面和返回栈的导航控制器。
 * @param settingsState 设置页面使用的全局状态。
 * @param onSettingsIntent 处理设置页面发出的修改请求。
 */
@Composable
fun AppNavHost(
    navController: NavHostController,
    settingsState: SettingsState,
    onSettingsIntent: (SettingsIntent) -> Unit,
) {
    val context = LocalContext.current
    val currentSettings by rememberUpdatedState(settingsState)
    val dispatchSettings by rememberUpdatedState(onSettingsIntent)
    val wide = isWideWindow()
    val currentEntry by navController.currentBackStackEntryAsState()
    val open: (AppDestination) -> Unit = { destination ->
        when (destination) {
            is PlayerRoute -> context.startActivity(PlayerActivity.createIntent(context, destination))
            else -> navController.navigate(destination)
        }
    }
    val back: () -> Unit = { navController.popBackStack() }
    LaunchedEffect(wide, currentEntry) {
        val entry = currentEntry ?: return@LaunchedEffect
        if (entry != navController.currentBackStackEntry) return@LaunchedEffect
        when {
            wide && entry.destination.hasRoute<SettingsCategoryRoute>() -> {
                // 双栏设置共用分类列表路由，保留当前分类并将详情并入该路由。
                val settingsEntry = navController.previousBackStackEntry ?: return@LaunchedEffect
                settingsEntry.savedStateHandle[WIDE_SETTINGS_CATEGORY] = entry.toRoute<SettingsCategoryRoute>().category
                back()
            }

            !wide && entry.destination.hasRoute<SettingsRoute>() -> {
                val selected = entry.savedStateHandle.get<String>(WIDE_SETTINGS_CATEGORY) ?: return@LaunchedEffect
                entry.savedStateHandle[WIDE_SETTINGS_CATEGORY] = null
                open(SettingsCategoryRoute(selected))
            }
        }
    }
    PredictiveBackNavHost(
        navController = navController,
        startDestination = HomeRoute,
    ) {
        page<HomeRoute> { HomeDestination(open) }
        page<LocalFolderRoute> { LocalFolderDestination(open, back) }
        page<LanFolderRoute> { LanFolderDestination(open, back) }
        page<SettingsRoute> { entry ->
            val selected by entry.savedStateHandle.getStateFlow<String?>(WIDE_SETTINGS_CATEGORY, null).collectAsState()
            val wideSettings = isWideWindow()
            SettingsScreen(currentSettings, selected.takeIf { wideSettings }, dispatchSettings, open, back) { category ->
                if (wideSettings) {
                    entry.savedStateHandle[WIDE_SETTINGS_CATEGORY] = category.name
                } else {
                    open(SettingsCategoryRoute(category.name))
                }
            }
        }
        page<SettingsCategoryRoute> { entry ->
            SettingsScreen(currentSettings, entry.toRoute<SettingsCategoryRoute>().category, dispatchSettings, open, back) {}
        }
        page<LocalDirectoriesManageRoute> { LocalDirectoriesDestination(back) }
        page<LanServersManageRoute> {
            LanServersHost(open) { state, dispatch -> LanServersManageScreen(state, dispatch, back) }
        }
        page<PlaylistsRoute> { PlaylistsDestination(open, back) }
        page<OpenSourceLicensesRoute> { OpenSourceLicensesScreen(back) }
    }
}
