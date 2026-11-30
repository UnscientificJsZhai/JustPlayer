package com.unscientificjszhai.justplayer

import android.app.Application
import dagger.hilt.android.HiltAndroidApp

/** 在应用进程启动时建立 Hilt 依赖容器。 */
@HiltAndroidApp
class JustPlayerApp : Application()
