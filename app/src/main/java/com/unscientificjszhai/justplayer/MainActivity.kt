package com.unscientificjszhai.justplayer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.rememberNavController
import com.unscientificjszhai.justplayer.ui.navigation.AppNavHost
import com.unscientificjszhai.justplayer.ui.settings.SettingsViewModel
import com.unscientificjszhai.justplayer.ui.theme.JustPlayerTheme
import dagger.hilt.android.AndroidEntryPoint

/** 承载媒体浏览与设置的 Compose 导航，并将持久化的外观设置应用于页面主题。 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    /**
     * 启用边到边布局，在读到外观设置后显示应用导航。
     *
     * @param savedInstanceState 系统保存的 Activity 状态，首次创建时为空。
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val settingsModel: SettingsViewModel = hiltViewModel()
            val state by settingsModel.uiState.collectAsStateWithLifecycle()
            state.settings?.let { settings ->
                JustPlayerTheme(settings.appearance) {
                    AppNavHost(rememberNavController(), state, settingsModel::dispatch)
                }
            }
        }
    }
}
