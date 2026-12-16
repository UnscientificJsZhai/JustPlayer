package com.unscientificjszhai.justplayer.ui.player

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.util.Rational
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.PlayerWindowEvents
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.BackgroundPlayAction
import com.unscientificjszhai.justplayer.domain.model.DefaultScreenOrientation
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.ui.player.controls.ControlAction
import com.unscientificjszhai.justplayer.ui.player.controls.ControlState
import com.unscientificjszhai.justplayer.ui.player.controls.SessionOrientation
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

private const val COMPACT_SCREEN_WIDTH_DP = 600
private const val ROTATION_RECHECK_DELAY_MS = 1_000L
private const val MODAL_FOCUS_CHECK_DELAY_MS = 48L

/**
 * 复制现有窗口属性后应用新的屏幕亮度覆写值，避免原地修改同一 [WindowManager.LayoutParams] 引用导致属性更新被忽略。
 *
 * @param window 要更新亮度属性的宿主窗口。
 * @param brightness 目标窗口亮度，`[0.01f, 1f]` 或 [WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE]。
 */
internal fun applyWindowScreenBrightness(
    window: Window,
    brightness: Float,
) {
    val current = window.attributes
    if (current.screenBrightness == brightness) return
    val updated =
        WindowManager.LayoutParams().apply {
            copyFrom(current)
            screenBrightness = brightness
        }
    window.attributes = updated
}

private fun hasAnyAppWindowFocus(activity: PlayerActivity): Boolean =
    activity.hasWindowFocus() ||
        runCatching { WindowInspector.getGlobalWindowViews().any { it.hasWindowFocus() } }.getOrDefault(false)

/**
 * 根据多窗口状态、系统版本和显示屏最小宽度判断方向控制能力。
 *
 * @param lockCurrent 是否请求锁定当前方向；大屏仍支持该请求。
 * @return 当前窗口允许这种方向请求时为真。
 */
@Composable
internal fun canRequestPlayerOrientation(lockCurrent: Boolean = false): Boolean {
    val configuration = LocalConfiguration.current
    val context = LocalContext.current
    val activity =
        generateSequence(context) {
            (it as? android.content.ContextWrapper)?.baseContext
        }.filterIsInstance<android.app.Activity>().firstOrNull()
    if (activity?.isInMultiWindowMode == true) return false
    if (lockCurrent || Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA || activity == null) return true
    val bounds = activity.windowManager.maximumWindowMetrics.bounds
    val smallestDp = minOf(bounds.width(), bounds.height()) / LocalDensity.current.density
    return configuration.smallestScreenWidthDp < COMPACT_SCREEN_WIDTH_DP && smallestDp < COMPACT_SCREEN_WIDTH_DP
}

/** 判断系统是否保持相反的显示方向，并将固定方向的播放器压缩到了兼容窗口。 */
private fun PlayerActivity.isWindowLetterboxedFor(orientation: Int): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || isInMultiWindowMode) return false
    val display = windowManager.maximumWindowMetrics.bounds
    val window = windowManager.currentWindowMetrics.bounds
    return when (orientation) {
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE -> display.height() > display.width() && window.width() > window.height()
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT -> display.width() > display.height() && window.height() > window.width()
        else -> false
    }
}

/**
 * 协调播放页与 Android 窗口生命周期、系统画中画和锁屏策略。
 *
 * @param activity 持有当前播放器窗口的 Activity。
 * @param model 接收后台策略、画中画状态及播放控制事件的视图模型。
 */
class PlayerWindow(
    private val activity: PlayerActivity,
    private val model: PlayerViewModel,
) : PlayerWindowEvents {
    private var pendingPip = false
    private var inPipSession = false
    private var awaitingPipExitResolution = false
    val pipAvailable: Boolean get() = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun isScreenLocked(): Boolean =
        !activity.getSystemService(PowerManager::class.java).isInteractive ||
            activity.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    /**
     * 判断当前播放会话与系统权限是否满足进入画中画的条件。
     *
     * @param playback 当前播放状态快照。
     * @return 视频尺寸有效且系统允许画中画时为真。
     */
    fun canEnterPip(playback: PlaybackSessionState = model.uiState.value.playback): Boolean {
        if (!pipAvailable || playback.videoWidth <= 0 || playback.videoHeight <= 0) return false
        val ops = activity.getSystemService(AppOpsManager::class.java)
        val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_PICTURE_IN_PICTURE, Process.myUid(), activity.packageName)
        return mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT
    }

    /**
     * 按当前视频宽高比、播放状态和自动画中画偏好构造系统画中画参数。
     *
     * @param state 当前界面及播放设置快照。
     * @param controls 用于确定可切换的相邻队列条目。
     * @return 附带播放和队列操作的画中画配置，视频不可用时为空。
     */
    internal fun buildPipParams(
        state: PlayerUiState = model.uiState.value,
        controls: ControlState = model.controlState.value,
    ): PictureInPictureParams? {
        val playback = state.playback
        if (!pipAvailable || playback.videoWidth <= 0 || playback.videoHeight <= 0) return null
        val ratio = (playback.videoWidth.toFloat() / playback.videoHeight).coerceIn(0.42f, 2.38f)
        val playing = playback.status == PlaybackStatus.PLAYING || playback.status == PlaybackStatus.BUFFERING
        val actions =
            buildList {
                if (state.askResumeMs != null) {
                    add(pipAction(ACTION_PIP_RESUME, R.string.continue_video, R.drawable.ic_play))
                    add(pipAction(ACTION_PIP_RESTART, R.string.restart_video, R.drawable.ic_restart))
                    return@buildList
                }
                if (!controls.locked && controls.adjacentMedia(-1) != null) {
                    add(pipAction(ACTION_PIP_PREVIOUS, R.string.previous_video, R.drawable.ic_skip_previous))
                }
                add(
                    pipAction(
                        ACTION_PIP_TOGGLE,
                        if (playing) R.string.pause_video else R.string.play_video,
                        if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                    ),
                )
                if (!controls.locked && controls.adjacentMedia(1) != null) {
                    add(pipAction(ACTION_PIP_NEXT, R.string.next_video, R.drawable.ic_skip_next))
                }
            }
        val builder =
            PictureInPictureParams
                .Builder()
                .setAspectRatio(Rational((ratio * 1000).toInt(), 1000))
                .setActions(actions)
        val visible = android.graphics.Rect()
        if (activity.window.decorView.getGlobalVisibleRect(visible) && !visible.isEmpty) {
            builder.setSourceRectHint(visible)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val autoEnter =
                state.settings.playback.backgroundAction == BackgroundPlayAction.AUTO_PIP &&
                    playing &&
                    canEnterPip(playback)
            builder.setAutoEnterEnabled(autoEnter)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun pipAction(
        action: String,
        label: Int,
        icon: Int,
    ): RemoteAction {
        val intent =
            PendingIntent.getBroadcast(
                activity,
                0,
                Intent(action).setPackage(activity.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val title = activity.getString(label)
        return RemoteAction(Icon.createWithResource(activity, icon), title, title, intent)
    }

    /**
     * 将最新播放状态与画中画策略同步到宿主 Activity。
     *
     * @param state 当前界面及播放设置快照。
     * @param controls 当前队列与控制层锁定状态。
     */
    internal fun syncPipParams(
        state: PlayerUiState,
        controls: ControlState,
    ) {
        if (!pipAvailable) return
        val params = buildPipParams(state, controls)
        if (params != null) {
            runCatching { activity.setPictureInPictureParams(params) }
        } else {
            clearPipParams()
        }
    }

    /** 在没有可播放视频或返回目录时撤销宿主 Activity 上的画中画动作与自动进入标志。 */
    internal fun clearPipParams() {
        if (!pipAvailable) return
        val builder = PictureInPictureParams.Builder().setActions(emptyList())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(false)
        runCatching { activity.setPictureInPictureParams(builder.build()) }
    }

    /**
     * 检查系统支持及权限，并用当前视频宽高比及远程控制动作请求进入画中画。
     *
     * @return 系统接受本次小窗请求时为真，条件不足或调用失败时为假。
     */
    fun enterPip(): Boolean {
        val state = model.uiState.value
        if (!canEnterPip(state.playback)) return false
        val params = buildPipParams(state) ?: return false
        return try {
            activity.enterPictureInPictureMode(params).also { accepted -> pendingPip = accepted }
        } catch (_: IllegalStateException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** 在页面恢复交互时清除未决的画中画退出标记并恢复前台输出。 */
    fun onResume() {
        awaitingPipExitResolution = false
        restoreInteractiveOutput()
    }

    /** 回到可操作的窗口时恢复前台输出，等待系统锁屏解除后再重新挂载视频。 */
    internal fun restoreInteractiveOutput() {
        if (!isScreenLocked()) model.dispatch(PlayerIntent.Foreground)
    }

    /** 熄屏或锁屏时，在 Surface 销毁前应用后台策略。 */
    internal fun onScreenOff() {
        if (!isScreenLocked() || activity.isChangingConfigurations || activity.isFinishing) return
        model.dispatch(PlayerIntent.Background)
        model.background(
            locked = true,
            inPip = activity.isInPictureInPictureMode || pendingPip || inPipSession,
            allowPip = false,
            enter = ::enterPip,
        )
    }

    /** 熄屏可能只触发 ON_PAUSE，先处理此时系统已进入的非交互状态。 */
    internal fun onPause() {
        if (isScreenLocked()) onScreenOff()
    }

    /** 在非配置变更导致的窗口停止时，根据锁屏与画中画状态应用后台策略。 */
    fun onStop() {
        if (activity.isChangingConfigurations) return
        if (awaitingPipExitResolution) {
            awaitingPipExitResolution = false
            model.dispatch(PlayerIntent.Background)
            model.pipChanged(active = false, started = false)
            return
        }
        val locked = isScreenLocked()
        model.dispatch(PlayerIntent.Background)
        model.background(locked, activity.isInPictureInPictureMode || pendingPip || inPipSession, false, ::enterPip)
    }

    /** 响应用户主动离开窗口，视当前偏好尝试画中画或延续后台音频。 */
    override fun onLeaveHint() {
        val locked = isScreenLocked()
        model.background(locked, activity.isInPictureInPictureMode, canEnterPip(), ::enterPip)
    }

    /**
     * 将系统确认的小窗状态及页面可见性报告给播放会话。
     *
     * @param inPip 切换后是否位于画中画。
     */
    override fun onPipChanged(inPip: Boolean) {
        pendingPip = false
        if (inPip) {
            inPipSession = true
            awaitingPipExitResolution = false
            model.pipChanged(true, activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            return
        }
        inPipSession = false
        val lifecycleState = activity.lifecycle.currentState
        when {
            !lifecycleState.isAtLeast(Lifecycle.State.STARTED) -> {
                awaitingPipExitResolution = false
                model.pipChanged(false, started = false)
            }

            lifecycleState.isAtLeast(Lifecycle.State.RESUMED) -> {
                awaitingPipExitResolution = false
                model.pipChanged(false, started = true)
            }

            else -> {
                awaitingPipExitResolution = true
                model.pipChanged(false, started = true)
            }
        }
    }

    /** 定义画中画广播控制动作常量。 */
    companion object {
        internal const val ACTION_PIP_TOGGLE = "com.unscientificjszhai.justplayer.action.PIP_TOGGLE"
        internal const val ACTION_PIP_PREVIOUS = "com.unscientificjszhai.justplayer.action.PIP_PREVIOUS"
        internal const val ACTION_PIP_NEXT = "com.unscientificjszhai.justplayer.action.PIP_NEXT"
        internal const val ACTION_PIP_RESUME = "com.unscientificjszhai.justplayer.action.PIP_RESUME"
        internal const val ACTION_PIP_RESTART = "com.unscientificjszhai.justplayer.action.PIP_RESTART"
    }
}

/**
 * 为当前播放页绑定窗口事件，应用亮度、方向及常亮设置，并在离开时恢复。
 *
 * @param activity 正在承载播放器的 Activity。
 * @param model 处理播放生命周期的视图模型。
 * @param state 提供应用于窗口的播放与全局设置。
 * @param controls 提供会话亮度、方向锁和小窗状态。
 * @return 与当前 Activity 和视图模型关联的窗口协调对象。
 */
@Composable
fun rememberPlayerWindow(
    activity: PlayerActivity,
    model: PlayerViewModel,
    state: PlayerUiState,
    controls: ControlState,
): PlayerWindow {
    val window = remember(activity, model) { PlayerWindow(activity, model) }
    var appWindowFocused by remember(activity) { mutableStateOf(true) }
    DisposableEffect(activity, model) {
        val previousOrientation = activity.requestedOrientation
        val previousBrightness = activity.window.attributes.screenBrightness
        val cleanupObservers =
            bindWindowObservers(activity, model, window) { focused ->
                appWindowFocused = focused
                model.dispatch(PlayerIntent.Control(ControlAction.AppWindowFocusChanged(focused)))
            }
        activity.playerWindow = window
        onDispose {
            cleanupObservers()
            if (activity.playerWindow === window) {
                window.clearPipParams()
                activity.playerWindow = null
            }
            activity.requestedOrientation = previousOrientation
            applyWindowScreenBrightness(activity.window, previousBrightness)
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    LaunchedEffect(
        state.playback.status,
        state.playback.videoWidth,
        state.playback.videoHeight,
        state.settings.playback.backgroundAction,
        state.askResumeMs,
        controls.queue,
        controls.itemId,
        controls.siblings,
        controls.currentMediaKey,
        controls.locked,
    ) {
        window.syncPipParams(state, controls)
    }
    val desiredOrientation = resolvePlayerOrientation(state, controls)
    LaunchedEffect(activity, controls.windowBrightness, appWindowFocused) {
        if (!appWindowFocused && hasAnyAppWindowFocus(activity)) {
            appWindowFocused = true
            model.dispatch(PlayerIntent.Control(ControlAction.AppWindowFocusChanged(true)))
        }
        val target =
            if (appWindowFocused) {
                controls.windowBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            } else {
                WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        applyWindowScreenBrightness(activity.window, target)
    }
    val windowSize = LocalWindowInfo.current.containerDpSize
    var yieldsToDisplay by remember(
        activity,
        desiredOrientation,
        controls.currentMediaKey,
        controls.sessionOrientation,
    ) { mutableStateOf(false) }
    LaunchedEffect(
        activity,
        desiredOrientation,
        controls.inPip,
        windowSize,
        yieldsToDisplay,
    ) {
        if (activity.isInPictureInPictureMode || desiredOrientation == null) return@LaunchedEffect
        val requestedOrientation = if (yieldsToDisplay) ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED else desiredOrientation
        if (activity.requestedOrientation != requestedOrientation) activity.requestedOrientation = requestedOrientation
        if (activity.isWindowLetterboxedFor(requestedOrientation)) {
            // 正常旋转会短暂改变窗口边界，等尺寸稳定后再向系统方向让步。
            delay(ROTATION_RECHECK_DELAY_MS.milliseconds)
            if (activity.isWindowLetterboxedFor(requestedOrientation)) {
                yieldsToDisplay = true
            }
        }
    }
    LaunchedEffect(state.playback.status) {
        if (model.isPlaying) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    return window
}

@Composable
private fun resolvePlayerOrientation(state: PlayerUiState, controls: ControlState): Int? {
    val allowOrientation = canRequestPlayerOrientation()
    val allowLock = canRequestPlayerOrientation(lockCurrent = true)
    val orientation = state.settings.playback.defaultOrientation
    return when {
            controls.orientationLocked && allowLock -> {
                ActivityInfo.SCREEN_ORIENTATION_LOCKED
            }

            controls.sessionOrientation != null && allowLock -> {
                when (controls.sessionOrientation) {
                    SessionOrientation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    SessionOrientation.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                }
            }

            !allowOrientation && (!allowLock || orientation != DefaultScreenOrientation.SENSOR_AUTO) -> {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }

            else -> {
                when (orientation) {
                    DefaultScreenOrientation.PORTRAIT -> {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    }

                    DefaultScreenOrientation.LANDSCAPE -> {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }

                    DefaultScreenOrientation.SENSOR_AUTO -> {
                        ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
                    }

                    DefaultScreenOrientation.MATCH_VIDEO -> {
                        // 换片时引擎可能提前上报尺寸。起播前保留窗口原有的请求，交还系统会导致短暂回到竖屏。
                        when {
                            state.awaitingPlaybackAfterSwitch -> null
                            state.playback.videoWidth <= 0 || state.playback.videoHeight <= 0 -> null
                            state.playback.videoWidth >= state.playback.videoHeight -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                        }
                    }
                }
            }
        }
}

private fun bindWindowObservers(
    activity: PlayerActivity,
    model: PlayerViewModel,
    window: PlayerWindow,
    onAppFocusChanged: (Boolean) -> Unit,
): () -> Unit {
    val observer =
        LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> window.onStop()
                Lifecycle.Event.ON_START -> window.restoreInteractiveOutput()
                Lifecycle.Event.ON_PAUSE -> window.onPause()
                Lifecycle.Event.ON_RESUME -> window.onResume()
                else -> Unit
            }
        }
    val pipReceiver = pipControlReceiver(model)
    ContextCompat.registerReceiver(
        activity,
        pipReceiver,
        IntentFilter(PlayerWindow.ACTION_PIP_TOGGLE).apply {
            addAction(PlayerWindow.ACTION_PIP_PREVIOUS)
            addAction(PlayerWindow.ACTION_PIP_NEXT)
            addAction(PlayerWindow.ACTION_PIP_RESUME)
            addAction(PlayerWindow.ACTION_PIP_RESTART)
        },
        ContextCompat.RECEIVER_NOT_EXPORTED,
    )
    // Android 14+ 上 ACTION_USER_PRESENT 由 SystemUI 发出，需以 RECEIVER_EXPORTED 接收。
    val screenReceiver = screenStateReceiver(activity, window)
    ContextCompat.registerReceiver(
        activity,
        screenReceiver,
        IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_USER_PRESENT)
        },
        ContextCompat.RECEIVER_EXPORTED,
    )
    val decorView = activity.window.decorView
    var pendingFocusLoss: Runnable? = null
    val focusListener =
        ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            pendingFocusLoss?.let(decorView::removeCallbacks)
            pendingFocusLoss = null
            if (hasFocus) {
                onAppFocusChanged(true)
                if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    window.restoreInteractiveOutput()
                }
                return@OnWindowFocusChangeListener
            }
            val windowCount = runCatching { WindowInspector.getGlobalWindowViews().size }.getOrDefault(1)
            if (windowCount <= 1) {
                // 焦点直接离开应用进程（如下拉系统通知栏），在主线程立即释放窗口亮度覆写，避免与通知栏亮度条冲突。
                applyWindowScreenBrightness(activity.window, WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
                onAppFocusChanged(false)
            } else {
                val check =
                    Runnable {
                        pendingFocusLoss = null
                        if (!hasAnyAppWindowFocus(activity)) {
                            applyWindowScreenBrightness(activity.window, WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
                            onAppFocusChanged(false)
                        }
                    }
                pendingFocusLoss = check
                decorView.postDelayed(check, MODAL_FOCUS_CHECK_DELAY_MS)
            }
        }
    decorView.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
    activity.lifecycle.addObserver(observer)
    return {
        pendingFocusLoss?.let(decorView::removeCallbacks)
        pendingFocusLoss = null
        activity.lifecycle.removeObserver(observer)
        runCatching { activity.unregisterReceiver(pipReceiver) }
        runCatching { activity.unregisterReceiver(screenReceiver) }
        val treeObserver = decorView.viewTreeObserver
        if (treeObserver.isAlive) {
            treeObserver.removeOnWindowFocusChangeListener(focusListener)
        }
    }
}

private fun screenStateReceiver(
    activity: PlayerActivity,
    window: PlayerWindow,
): BroadcastReceiver =
    object : BroadcastReceiver() {
        override fun onReceive(
            context: Context,
            intent: Intent,
        ) {
            if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> window.onScreenOff()
                Intent.ACTION_USER_PRESENT -> window.restoreInteractiveOutput()
            }
        }
    }

private fun pipControlReceiver(model: PlayerViewModel): BroadcastReceiver =
    object : BroadcastReceiver() {
        override fun onReceive(
            context: Context,
            intent: Intent,
        ) {
            model.uiState.value.askResumeMs?.let { saved ->
                when (intent.action) {
                    PlayerWindow.ACTION_PIP_RESUME -> model.dispatch(PlayerIntent.Resume(saved))
                    PlayerWindow.ACTION_PIP_RESTART -> model.dispatch(PlayerIntent.Resume(0L))
                }
                return
            }
            when (intent.action) {
                PlayerWindow.ACTION_PIP_TOGGLE -> model.dispatch(PlayerIntent.TogglePlay)
                PlayerWindow.ACTION_PIP_PREVIOUS -> model.dispatch(PlayerIntent.Control(ControlAction.Move(-1)))
                PlayerWindow.ACTION_PIP_NEXT -> model.dispatch(PlayerIntent.Control(ControlAction.Move(1)))
            }
        }
    }
