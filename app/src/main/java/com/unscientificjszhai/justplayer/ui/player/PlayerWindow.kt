package com.unscientificjszhai.justplayer.ui.player

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.util.Rational
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.PlayerWindowEvents
import com.unscientificjszhai.justplayer.domain.model.DefaultScreenOrientation
import com.unscientificjszhai.justplayer.ui.player.controls.ControlState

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
        }.filterIsInstance<MainActivity>().firstOrNull()
    if (activity?.isInMultiWindowMode == true) return false
    if (lockCurrent || Build.VERSION.SDK_INT < 36 || activity == null) return true
    val bounds = activity.windowManager.maximumWindowMetrics.bounds
    val smallestDp = minOf(bounds.width(), bounds.height()) / LocalDensity.current.density
    return configuration.smallestScreenWidthDp < 600 && smallestDp < 600
}

/**
 * 协调播放页与 Android 窗口生命周期、系统画中画和锁屏策略。
 *
 * @param activity 持有当前播放器窗口的 Activity。
 * @param model 接收后台策略、画中画状态及播放控制事件的视图模型。
 */
class PlayerWindow(
    private val activity: MainActivity,
    private val model: PlayerViewModel,
) : PlayerWindowEvents {
    private var pendingPip = false
    val pipAvailable: Boolean get() = activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    /**
     * 检查系统支持及权限，并用当前视频宽高比请求进入画中画。
     *
     * @return 系统接受本次小窗请求时为真，条件不足或调用失败时为假。
     */
    fun enterPip(): Boolean {
        val playback = model.uiState.value.playback
        if (!pipAvailable || playback.videoWidth <= 0 || playback.videoHeight <= 0) return false
        val ops = activity.getSystemService(AppOpsManager::class.java)
        val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_PICTURE_IN_PICTURE, Process.myUid(), activity.packageName)
        if (mode != AppOpsManager.MODE_ALLOWED && mode != AppOpsManager.MODE_DEFAULT) return false
        val ratio = (playback.videoWidth.toFloat() / playback.videoHeight).coerceIn(0.42f, 2.38f)
        return try {
            val visible = android.graphics.Rect()
            activity.window.decorView.getGlobalVisibleRect(visible)
            val params =
                PictureInPictureParams
                    .Builder()
                    .setAspectRatio(Rational((ratio * 1000).toInt(), 1000))
                    .setSourceRectHint(visible)
                    .build()
            activity.enterPictureInPictureMode(params).also { accepted -> pendingPip = accepted }
        } catch (_: IllegalStateException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** 在非配置变更导致的窗口停止时，根据锁屏与画中画状态应用后台策略。 */
    fun onStop() {
        if (activity.isChangingConfigurations) return
        val locked = activity.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        model.dispatch(PlayerIntent.Background)
        model.background(locked, activity.isInPictureInPictureMode || pendingPip, false, ::enterPip)
    }

    /** 响应用户主动离开窗口，视当前偏好尝试画中画或延续后台音频。 */
    override fun onLeaveHint() {
        val locked = activity.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        model.background(locked, activity.isInPictureInPictureMode, pipAvailable, ::enterPip)
    }

    /**
     * 将系统确认的小窗状态及页面可见性报告给播放会话。
     *
     * @param inPip 切换后是否位于画中画。
     */
    override fun onPipChanged(inPip: Boolean) {
        pendingPip = false
        model.pipChanged(inPip, activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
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
    activity: MainActivity,
    model: PlayerViewModel,
    state: PlayerUiState,
    controls: ControlState,
): PlayerWindow {
    val window = remember(activity, model) { PlayerWindow(activity, model) }
    DisposableEffect(activity, model) {
        val previousOrientation = activity.requestedOrientation
        val brightness = activity.window.attributes.screenBrightness
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_STOP -> window.onStop()
                    Lifecycle.Event.ON_START -> model.dispatch(PlayerIntent.Foreground)
                    else -> Unit
                }
            }
        activity.playerWindow = window
        activity.lifecycle.addObserver(observer)
        onDispose {
            activity.lifecycle.removeObserver(observer)
            if (activity.playerWindow === window) activity.playerWindow = null
            activity.requestedOrientation = previousOrientation
            activity.window.attributes = activity.window.attributes.apply { screenBrightness = brightness }
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    LaunchedEffect(controls.brightness) {
        controls.brightness?.let { level -> activity.window.attributes = activity.window.attributes.apply { screenBrightness = level } }
    }
    val allowOrientation = canRequestPlayerOrientation()
    val allowLock = canRequestPlayerOrientation(lockCurrent = true)
    val orientation = state.settings.playback.defaultOrientation
    LaunchedEffect(
        allowOrientation,
        allowLock,
        controls.orientationLocked,
        orientation,
        state.playback.videoWidth,
        state.playback.videoHeight,
    ) {
        if (!activity.isInPictureInPictureMode) {
            activity.requestedOrientation =
                when {
                    controls.orientationLocked && allowLock -> {
                        ActivityInfo.SCREEN_ORIENTATION_LOCKED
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
                                when {
                                    state.playback.videoWidth <= 0 || state.playback.videoHeight <= 0 -> {
                                        ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                                    }

                                    state.playback.videoWidth >= state.playback.videoHeight -> {
                                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                                    }

                                    else -> {
                                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                                    }
                                }
                            }
                        }
                    }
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
