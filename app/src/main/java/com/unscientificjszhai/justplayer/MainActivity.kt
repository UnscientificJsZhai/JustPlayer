package com.unscientificjszhai.justplayer

import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.rememberNavController
import com.unscientificjszhai.justplayer.ui.navigation.AppNavHost
import com.unscientificjszhai.justplayer.ui.settings.SettingsViewModel
import com.unscientificjszhai.justplayer.ui.theme.JustPlayerTheme
import dagger.hilt.android.AndroidEntryPoint

/** 承载 Compose 导航，并将持久化的外观设置应用于页面主题。 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    var playerWindow: PlayerWindowEvents? = null

    /** 将用户主动离开窗口的提示交给当前播放器处理，以便按设置切入画中画或后台音频。 */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        playerWindow?.onLeaveHint()
    }

    /**
     * 通知正在显示的播放器同步系统画中画状态。
     *
     * @param inPip 系统窗口当前是否处于画中画。
     * @param newConfig 切换窗口模式后 Android 提供的新配置。
     */
    override fun onPictureInPictureModeChanged(
        inPip: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        playerWindow?.onPipChanged(inPip)
    }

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

/** 供当前播放页面接收宿主 Activity 的用户离开及画中画事件。 */
interface PlayerWindowEvents {
    /** 接收用户即将主动离开 Activity 的提示。 */
    fun onLeaveHint()

    /**
     * 接收系统已完成的画中画模式切换。
     *
     * @param inPip 为真表示当前正在小窗中显示。
     */
    fun onPipChanged(inPip: Boolean)
}
