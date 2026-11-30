package com.unscientificjszhai.justplayer.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.browser.LocalFolderDestination
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.home.HomeDestination
import com.unscientificjszhai.justplayer.ui.lan.LanFolderDestination
import com.unscientificjszhai.justplayer.ui.lan.LanServersHost
import com.unscientificjszhai.justplayer.ui.lan.LanServersManageScreen
import com.unscientificjszhai.justplayer.ui.player.PlayerDestination
import com.unscientificjszhai.justplayer.ui.settings.LocalDirectoriesDestination
import com.unscientificjszhai.justplayer.ui.settings.SettingsIntent
import com.unscientificjszhai.justplayer.ui.settings.SettingsScreen
import com.unscientificjszhai.justplayer.ui.settings.SettingsState

/**
 * 注册首页、媒体浏览、播放器和设置等目的地，并管理页面间的返回栈。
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
    val open: (AppDestination) -> Unit = { navController.navigate(it) }
    val back: () -> Unit = { navController.popBackStack() }
    NavHost(navController = navController, startDestination = HomeRoute) {
        composable<HomeRoute> { HomeDestination(open) }
        composable<LocalFolderRoute> { LocalFolderDestination(open, back) }
        composable<LanFolderRoute> { LanFolderDestination(open, back) }
        playerDestination(navController)
        composable<SettingsRoute> { entry ->
            SettingsScreen(settingsState, entry.toRoute<SettingsRoute>().initialCategory, onSettingsIntent, open, back)
        }
        composable<LocalDirectoriesManageRoute> { LocalDirectoriesDestination(back) }
        composable<LanServersManageRoute> { LanServersHost(open) { state, dispatch -> LanServersManageScreen(state, dispatch, back) } }
        composable<OpenSourceLicensesRoute> { EmptyPage(R.string.licenses, R.string.no_licenses, back) }
    }
}

/**
 * 向导航图注册播放目的地及其返回行为。
 *
 * @param navController 管理播放器返回栈的控制器。
 */
fun NavGraphBuilder.playerDestination(navController: NavHostController) {
    composable<PlayerRoute> {
        PlayerDestination(onBack = { navController.popBackStack() })
    }
}

@Composable
private fun EmptyPage(
    @StringRes title: Int,
    @StringRes description: Int,
    onBack: () -> Unit,
) {
    AppPage(stringResource(title), onBack = onBack) {
        Text(stringResource(description), Modifier.padding(16.dp))
    }
}
