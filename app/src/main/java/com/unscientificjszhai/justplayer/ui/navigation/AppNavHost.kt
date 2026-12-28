package com.unscientificjszhai.justplayer.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.ui.browser.FileBrowserActionsHost
import com.unscientificjszhai.justplayer.ui.browser.LocalFolderDestination
import com.unscientificjszhai.justplayer.ui.components.isWideWindow
import com.unscientificjszhai.justplayer.ui.home.HomeDestination
import com.unscientificjszhai.justplayer.ui.lan.LanFolderDestination
import com.unscientificjszhai.justplayer.ui.lan.LanServersHost
import com.unscientificjszhai.justplayer.ui.lan.LanServersManageScreen
import com.unscientificjszhai.justplayer.ui.playlist.PlaylistsDestination
import com.unscientificjszhai.justplayer.ui.settings.AboutScreen
import com.unscientificjszhai.justplayer.ui.settings.DecoderPluginsDestination
import com.unscientificjszhai.justplayer.ui.settings.LocalDirectoriesDestination
import com.unscientificjszhai.justplayer.ui.settings.OpenSourceLicensesScreen
import com.unscientificjszhai.justplayer.ui.settings.SettingsIntent
import com.unscientificjszhai.justplayer.ui.settings.SettingsScreen
import com.unscientificjszhai.justplayer.ui.settings.SettingsState
import com.unscientificjszhai.justplayer.ui.settings.SettingsViewModel
import com.unscientificjszhai.justplayer.ui.theme.JustPlayerTheme

private const val WIDE_SETTINGS_CATEGORY = "wideSettingsCategory"

/**
 * 读取全局外观设置，并在宿主窗口内打开指定的导航根页面。
 *
 * @param startDestination 从此窗口进入应用时显示的根页面。
 * @param onExit 从根页面返回时关闭宿主窗口的操作。
 */
@Composable
internal fun AppNavigation(startDestination: AppDestination = HomeRoute, onExit: () -> Unit) {
    val model: SettingsViewModel = hiltViewModel()
    val state by model.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    model.dispatch(SettingsIntent.RefreshPlugins)
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val settings = state.settings ?: return
    JustPlayerTheme(settings.appearance) {
        AppNavHost(rememberNavController(), startDestination, state, model::dispatch, onExit)
    }
}

@Composable
private fun AppNavHost(
    navController: NavHostController,
    startDestination: AppDestination,
    settingsState: SettingsState,
    onSettingsIntent: (SettingsIntent) -> Unit,
    onExit: () -> Unit,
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
    val back: () -> Unit = {
        if (navController.previousBackStackEntry == null) onExit() else navController.popBackStack()
    }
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
        startDestination = startDestination,
    ) {
        page<HomeRoute> {
            FileBrowserActionsHost { openMenu ->
                HomeDestination(open, onLongPressLocalTarget = openMenu)
            }
        }
        page<LocalFolderRoute> {
            FileBrowserActionsHost { openMenu ->
                LocalFolderDestination(open, back, onLongPressEntry = openMenu)
            }
        }
        page<LanFolderRoute> {
            FileBrowserActionsHost { openMenu ->
                LanFolderDestination(open, back, onLongPressEntry = openMenu)
            }
        }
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
        page<DecoderPluginsRoute> { DecoderPluginsDestination(back) }
        page<AboutRoute> { AboutScreen(back) }
        page<OpenSourceLicensesRoute> { OpenSourceLicensesScreen(back) }
    }
}
