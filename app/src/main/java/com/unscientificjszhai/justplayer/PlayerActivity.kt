package com.unscientificjszhai.justplayer

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.player.plugin.PluginRuntimeCoordinator
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import com.unscientificjszhai.justplayer.ui.player.PlayerDestination
import com.unscientificjszhai.justplayer.ui.player.PlayerViewModel
import com.unscientificjszhai.justplayer.ui.theme.JustPlayerTheme
import dagger.hilt.android.AndroidEntryPoint
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton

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

/**
 * 描述启动或复用播放窗口所需的媒体标识、队列上下文以及外部 URI。
 *
 * @property mediaKey 传给播放器的媒体键或外部 URI 字符串。
 * @property playlistId 关联的播放列表主键，独立打开时为负一。
 * @property playlistItemId 当前队列条目的主键，未知时为负一。
 * @property externalUri 来自外部应用打开请求的内容或文件 URI，应用内打开时为空。
 */
internal data class PlayerLaunchRequest(
    val mediaKey: String,
    val playlistId: Long = -1L,
    val playlistItemId: Long = -1L,
    val externalUri: Uri? = null,
)

/**
 * 在进程内登记当前活跃的播放窗口，确保跨任务栈启动新播放会话时先停止并关闭旧实例。
 */
@Singleton
class ActivePlayerRegistry
    @Inject
    constructor() {
        private var current: WeakReference<PlayerActivity>? = null

        /**
         * 将当前播放窗口设为唯一活跃实例；若存在另一旧实例，先停止其播放并关闭窗口。
         *
         * @param activity 当前正在进入激活状态的播放器实例。
         */
        fun activate(activity: PlayerActivity) {
            val previous = current?.get()
            if (previous != null && previous !== activity && !previous.isFinishing && !previous.isDestroyed) {
                previous.finishForReplacement()
            }
            current = WeakReference(activity)
        }

        /**
         * 在窗口真正销毁时注销登记，配置变更重建期间忽略。
         *
         * @param activity 正在结束的播放器实例。
         */
        fun release(activity: PlayerActivity) {
            if (current?.get() === activity) {
                current = null
            }
        }
    }

/**
 * 独立承载视频播放界面，支持从应用内列表及外部文件管理器的 `ACTION_VIEW` URI 唤起，并处理画中画回调。
 */
@AndroidEntryPoint
class PlayerActivity : ComponentActivity() {
    @Inject
    lateinit var registry: ActivePlayerRegistry

    @Inject
    internal lateinit var pluginCoordinator: PluginRuntimeCoordinator

    var playerWindow: PlayerWindowEvents? = null
    private var activeModel: PlayerViewModel? = null

    override fun onResume() {
        super.onResume()
        if (::pluginCoordinator.isInitialized) {
            pluginCoordinator.refreshInstalledPluginsAsync()
        }
    }

    /** 将用户主动离开窗口的提示交给当前播放器处理，以便按设置切入画中画或后台音频。 */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        playerWindow?.onLeaveHint()
    }

    /**
     * 通知正在显示的播放器同步系统画中画状态。
     *
     * @param isInPictureInPictureMode 系统窗口当前是否处于画中画。
     * @param newConfig 切换窗口模式后 Android 提供的新配置。
     */
    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        playerWindow?.onPipChanged(isInPictureInPictureMode)
    }

    /**
     * 解析应用内路由参数或外部视频 URI，初始化播放界面与主题；缺少有效媒体请求时安全退出。
     *
     * @param savedInstanceState 系统保存的 Activity 状态，首次创建时为空。
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        val initialRequest = extractRequest(intent)
        if (savedInstanceState == null && initialRequest != null) {
            grantPersistableReadIfAvailable(intent, initialRequest.externalUri)
            intent.applyRequestExtras(initialRequest)
        }
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.R..Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            window.attributes =
                window.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            window.attributes =
                window.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
        }
        if (savedInstanceState == null && initialRequest == null) {
            finish()
            return
        }
        registry.activate(this)
        setContent {
            val model: PlayerViewModel = hiltViewModel()
            DisposableEffect(model) {
                activeModel = model
                onDispose {
                    if (activeModel === model) activeModel = null
                }
            }
            val state by model.uiState.collectAsStateWithLifecycle()
            JustPlayerTheme(state.settings.appearance) {
                PlayerDestination(onBack = ::finish, model = model)
            }
        }
    }

    /**
     * 处理 `singleTop` 复用场景下到达的新意图，包括从后台音频通知回到当前画面或切换为外部新视频。
     *
     * @param intent 系统重新分发到当前窗口的意图。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_RESUME_EXISTING, false)) return
        val request = extractRequest(intent) ?: return
        grantPersistableReadIfAvailable(intent, request.externalUri)
        intent.applyRequestExtras(request)
        activeModel?.openMedia(request.mediaKey, request.playlistId, request.playlistItemId)
    }

    /** 在非配置变更销毁时注销活跃播放窗口登记。 */
    override fun onDestroy() {
        if (!isChangingConfigurations && ::registry.isInitialized) {
            registry.release(this)
        }
        super.onDestroy()
    }

    internal fun finishForReplacement() {
        activeModel?.closeForReplacement()
        finish()
    }

    private fun grantPersistableReadIfAvailable(
        sourceIntent: Intent?,
        uri: Uri?,
    ) {
        if (sourceIntent == null || uri == null || uri.scheme != ContentResolver.SCHEME_CONTENT) return
        if ((sourceIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // 外部文件管理器多授予单次临时读取权限，无法持久化时仍可在当前会话读取。
        }
    }

    private fun Intent.applyRequestExtras(request: PlayerLaunchRequest) {
        putExtra(EXTRA_MEDIA_KEY, request.mediaKey)
        putExtra(EXTRA_QUEUE_ID, request.playlistId)
        putExtra(EXTRA_QUEUE_ITEM_ID, request.playlistItemId)
    }

    /** 构造播放器启动意图，并解析应用内参数或外部视频 URI。 */
    companion object {
        const val EXTRA_MEDIA_KEY = "activeMedia"
        const val EXTRA_QUEUE_ID = "activeQueueId"
        const val EXTRA_QUEUE_ITEM_ID = "activeQueueItemId"
        const val EXTRA_RESUME_EXISTING = "resumeExisting"

        /**
         * 为应用内路由生成打开独立播放窗口的显式 Intent。
         *
         * @param context 用于构造组件地址的上下文。
         * @param route 包含媒体键及可选队列信息的播放路由。
         * @return 可直接启动 [PlayerActivity] 的 Intent。
         */
        fun createIntent(
            context: Context,
            route: PlayerRoute,
        ): Intent =
            Intent(context, PlayerActivity::class.java)
                .putExtra(EXTRA_MEDIA_KEY, route.mediaKey)
                .putExtra(EXTRA_QUEUE_ID, route.playlistId)
                .putExtra(EXTRA_QUEUE_ITEM_ID, route.playlistItemId)

        internal fun extractRequest(intent: Intent?): PlayerLaunchRequest? {
            if (intent == null) return null
            val mediaKey = intent.getStringExtra(EXTRA_MEDIA_KEY)?.takeIf(String::isNotBlank)
            if (mediaKey != null) {
                return PlayerLaunchRequest(
                    mediaKey = mediaKey,
                    playlistId = intent.getLongExtra(EXTRA_QUEUE_ID, -1L),
                    playlistItemId = intent.getLongExtra(EXTRA_QUEUE_ITEM_ID, -1L),
                )
            }
            val uri =
                intent.data
                    ?: intent.clipData
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)
                        ?.uri
            if (uri != null && (uri.scheme == ContentResolver.SCHEME_CONTENT || uri.scheme == ContentResolver.SCHEME_FILE)) {
                return PlayerLaunchRequest(mediaKey = uri.toString(), externalUri = uri)
            }
            return null
        }
    }
}
