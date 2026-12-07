package com.unscientificjszhai.justplayer

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.unscientificjszhai.justplayer.ui.navigation.AppNavigation
import com.unscientificjszhai.justplayer.ui.navigation.SettingsRoute
import dagger.hilt.android.AndroidEntryPoint

/** 从播放窗口打开全局设置，退出设置根页面后交还原播放窗口。 */
@AndroidEntryPoint
class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { AppNavigation(startDestination = SettingsRoute, onExit = ::finish) }
    }
}
