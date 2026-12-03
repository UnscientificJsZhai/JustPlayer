package com.unscientificjszhai.justplayer.ui.navigation

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import com.unscientificjszhai.justplayer.ui.browser.LocalFolderDestination
import com.unscientificjszhai.justplayer.ui.home.HomeDestination
import com.unscientificjszhai.justplayer.ui.lan.LanFolderDestination
import com.unscientificjszhai.justplayer.ui.lan.LanServersHost
import com.unscientificjszhai.justplayer.ui.lan.LanServersManageScreen
import com.unscientificjszhai.justplayer.ui.player.PlayerDestination
import com.unscientificjszhai.justplayer.ui.playlist.PlaylistsDestination
import com.unscientificjszhai.justplayer.ui.settings.LocalDirectoriesDestination
import com.unscientificjszhai.justplayer.ui.settings.OpenSourceLicensesScreen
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
    val transitions = rememberActivityRouteTransitions()
    NavHost(
        navController = navController,
        startDestination = HomeRoute,
        modifier =
            Modifier.background(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) MaterialTheme.colorScheme.background else Color.Black,
            ),
        enterTransition = { transitions.openEnter },
        exitTransition = { transitions.openExit },
        popEnterTransition = { transitions.closeEnter },
        popExitTransition = { transitions.closeExit },
    ) {
        composable<HomeRoute> { HomeDestination(open) }
        composable<LocalFolderRoute> { LocalFolderDestination(open, back) }
        composable<LanFolderRoute> { LanFolderDestination(open, back) }
        playerDestination(navController)
        composable<SettingsRoute> { entry ->
            SettingsScreen(settingsState, entry.toRoute<SettingsRoute>().initialCategory, onSettingsIntent, open, back)
        }
        composable<LocalDirectoriesManageRoute> { LocalDirectoriesDestination(back) }
        composable<LanServersManageRoute> { LanServersHost(open) { state, dispatch -> LanServersManageScreen(state, dispatch, back) } }
        composable<PlaylistsRoute> { PlaylistsDestination(open, back) }
        composable<OpenSourceLicensesRoute> { OpenSourceLicensesScreen(back) }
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
