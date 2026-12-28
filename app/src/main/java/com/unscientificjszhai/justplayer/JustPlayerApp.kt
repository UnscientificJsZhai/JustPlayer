package com.unscientificjszhai.justplayer

import android.app.Application
import com.unscientificjszhai.justplayer.player.plugin.PluginRuntimeCoordinator
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

/** 在应用进程启动时建立 Hilt 依赖容器，并启动解码器插件静态对账与系统包变更监听。 */
@HiltAndroidApp
class JustPlayerApp : Application() {
    @Inject
    internal lateinit var pluginCoordinator: PluginRuntimeCoordinator

    override fun onCreate() {
        super.onCreate()
        pluginCoordinator.startAsync()
    }
}
