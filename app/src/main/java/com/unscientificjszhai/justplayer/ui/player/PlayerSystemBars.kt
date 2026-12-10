package com.unscientificjszhai.justplayer.ui.player

import android.app.Activity
import android.content.ContextWrapper
import android.os.Build
import android.os.CancellationSignal
import android.view.ViewTreeObserver
import android.view.Window
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationControlListenerCompat
import androidx.core.view.WindowInsetsAnimationControllerCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/** 播放器浮层淡入时长，单位毫秒。 */
internal const val OVERLAY_ENTER_DURATION_MS = 220

/** 播放器浮层淡出时长，单位毫秒。 */
internal const val OVERLAY_EXIT_DURATION_MS = 180

/** 等待系统交出系统栏控制权的最长时间，单位毫秒，约为一次淡入时长的一半。 */
private const val PENDING_CONTROL_TIMEOUT_MS = 120L

/**
 * 构造播放器浮层与系统栏共用的淡入淡出规格。
 *
 * 显隐两个方向都使用减速曲线：首帧即产生可见的透明度变化，避免起始阶段长时间近乎透明，
 * 让点击后的反馈尽早出现；尾段缓慢收敛，过渡仍然柔和。
 *
 * @param visible 目标为显示时为真。
 * @param enterDurationMs 淡入时长，单位毫秒。
 * @param exitDurationMs 淡出时长，单位毫秒。
 * @return 对应方向的补间动画规格。
 */
internal fun overlayFadeSpec(
    visible: Boolean,
    enterDurationMs: Int = OVERLAY_ENTER_DURATION_MS,
    exitDurationMs: Int = OVERLAY_EXIT_DURATION_MS,
): TweenSpec<Float> = tween(durationMillis = if (visible) enterDurationMs else exitDurationMs, easing = LinearOutSlowInEasing)

/**
 * 让系统状态栏与导航栏跟随播放控制层一起淡入淡出。
 *
 * 透明度由与控制层相同规格的动画驱动，两者在同一帧开始，因而逐帧同步；离开播放页时恢复显示系统栏。
 *
 * @param visible 系统栏的目标显隐状态。
 */
@Composable
internal fun SyncPlayerSystemBars(visible: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val context = LocalContext.current
    val activity =
        remember(context) {
            generateSequence(context) { (it as? ContextWrapper)?.baseContext }
                .filterIsInstance<Activity>()
                .firstOrNull()
        } ?: return
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentVisible by rememberUpdatedState(visible)
    val fader = remember(activity) { PlayerSystemBarsFader(activity.window) }
    val alpha = remember(fader) { Animatable(if (visible) 1f else 0f) }
    LaunchedEffect(fader, visible) {
        val target = if (visible) 1f else 0f
        fader.start(visible, alpha.value)
        alpha.animateTo(target, overlayFadeSpec(visible)) { fader.update(value) }
        fader.finish(visible)
    }
    DisposableEffect(fader, lifecycleOwner, view) {
        val focusListener =
            ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                if (hasFocus && !currentVisible) fader.hideIfIdle()
            }
        val lifecycleObserver =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME && !currentVisible) fader.hideIfIdle()
            }
        view.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener)
            }
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            fader.release()
        }
    }
}

/**
 * 接管系统栏的显隐动画，使其透明度逐帧跟随调用方给出的值。
 *
 * Android 11 起通过 [WindowInsetsControllerCompat.controlWindowInsetsAnimation] 取得系统栏控制权，
 * 动画期间把系统栏固定在展开位置，只改变透明度，结束时再提交最终显隐状态。一次控制会话可在淡入与淡出之间折返，
 * 避免中途重新申请控制权使系统栏闪烁。Android 10、当前没有可控的系统栏，或系统拒绝交出控制权时（如多窗口、
 * 对话框窗口持有焦点），退回系统默认的显隐动画；系统既不交出也不取消时（如用户滑出临时系统栏），
 * 等待 [PENDING_CONTROL_TIMEOUT_MS] 后同样退回默认动画。
 *
 * 只申请状态栏与导航栏中当前可控的类型：Android 16 起若申请了没有控制源的类型（如手机上的标题栏），
 * 系统会一直等待而不回调。所有方法都必须在主线程调用。
 *
 * @param window 播放器所在的窗口。
 */
internal class PlayerSystemBarsFader(
    window: Window,
) {
    private val decorView = window.decorView
    private val types = WindowInsetsCompat.Type.systemBars()
    private val fadeTypes = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
    private val insetsController =
        WindowCompat.getInsetsController(window, decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

    /** 当前窗口可以接管动画的系统栏类型，由系统在注册监听时立即回报并随控制权变化更新。 */
    private var controllableTypes = 0
    private val controllableListener =
        WindowInsetsControllerCompat.OnControllableInsetsChangedListener { _, typeMask -> controllableTypes = typeMask }
    private val pendingTimeout = Runnable { abandonPendingRequest() }

    /** 最近一次向系统提交的显隐请求，系统未公开该值，只能自行记录。 */
    private var requestedShown =
        ViewCompat.getRootWindowInsets(window.decorView)?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true
    private var controller: WindowInsetsAnimationControllerCompat? = null
    private var pendingRequest: CancellationSignal? = null
    private var sessionShows = true
    private var target = requestedShown
    private var alpha = if (requestedShown) 1f else 0f
    private var fading = false

    init {
        insetsController.addOnControllableInsetsChangedListener(controllableListener)
    }

    /**
     * 开始或折返一次系统栏淡入淡出。
     *
     * @param show 目标为显示时为真。
     * @param currentAlpha 动画起点的透明度。
     */
    fun start(
        show: Boolean,
        currentAlpha: Float,
    ) {
        target = show
        alpha = currentAlpha
        fading = true
        if (controller != null || pendingRequest != null || requestedShown == show) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            applyDirectly(show)
        } else {
            requestControl(show)
        }
    }

    /**
     * 把系统栏透明度更新为动画的当前值。
     *
     * @param value 当前透明度，范围为 0 到 1。
     */
    fun update(value: Float) {
        alpha = value
        controller?.let(::applyAlpha)
    }

    /**
     * 在透明度动画到达终点后提交最终显隐状态并结束控制会话。
     *
     * @param show 最终是否显示系统栏。
     */
    fun finish(show: Boolean) {
        target = show
        fading = false
        val active = controller
        when {
            active != null -> finishSession(active)
            // 控制权尚未就绪时，由 onReady 立即提交最终状态。
            pendingRequest != null -> Unit
            else -> applyDirectly(show)
        }
    }

    /** 没有进行中的动画时直接隐藏系统栏，用于窗口重新获得焦点或页面恢复时校正系统栏状态。 */
    fun hideIfIdle() {
        if (controller == null && pendingRequest == null && !fading) applyDirectly(false)
    }

    /** 终止进行中的动画并恢复显示系统栏，离开播放页时调用。 */
    fun release() {
        fading = false
        target = true
        insetsController.removeOnControllableInsetsChangedListener(controllableListener)
        decorView.removeCallbacks(pendingTimeout)
        pendingRequest?.let { signal ->
            pendingRequest = null
            signal.cancel()
        }
        controller?.let { active ->
            controller = null
            if (active.isReady) active.finish(true)
        }
        applyDirectly(true)
    }

    private fun requestControl(show: Boolean) {
        val animatedTypes = fadeTypes and controllableTypes
        if (animatedTypes == 0) {
            applyDirectly(show)
            return
        }
        val signal = CancellationSignal()
        pendingRequest = signal
        sessionShows = show
        val listener =
            object : WindowInsetsAnimationControlListenerCompat {
                override fun onReady(
                    controller: WindowInsetsAnimationControllerCompat,
                    types: Int,
                ) {
                    if (pendingRequest !== signal) {
                        // 请求已被放弃，按当前目标结束这次迟到的控制。
                        controller.finish(target)
                        return
                    }
                    pendingRequest = null
                    decorView.removeCallbacks(pendingTimeout)
                    this@PlayerSystemBarsFader.controller = controller
                    if (fading) applyAlpha(controller) else finishSession(controller)
                }

                override fun onFinished(controller: WindowInsetsAnimationControllerCompat) {
                    if (this@PlayerSystemBarsFader.controller === controller) this@PlayerSystemBarsFader.controller = null
                }

                override fun onCancelled(controller: WindowInsetsAnimationControllerCompat?) {
                    val owner = this@PlayerSystemBarsFader
                    val wasPending = owner.pendingRequest === signal
                    val wasActive = controller != null && owner.controller === controller
                    if (wasPending) {
                        owner.pendingRequest = null
                        decorView.removeCallbacks(pendingTimeout)
                    }
                    if (wasActive) owner.controller = null
                    // 系统未交出或收回了控制权，退回系统默认动画以保证最终显隐状态正确。
                    if (wasPending || wasActive) applyDirectly(target)
                }
            }
        // 会话可能中途折返，时长未知，传入 -1。
        insetsController.controlWindowInsetsAnimation(animatedTypes, -1L, null, signal, listener)
        // 系统可能既不交出控制权也不回调取消，超时后放弃等待，避免系统栏停在旧状态。
        if (pendingRequest === signal) decorView.postDelayed(pendingTimeout, PENDING_CONTROL_TIMEOUT_MS)
    }

    private fun abandonPendingRequest() {
        val signal = pendingRequest ?: return
        pendingRequest = null
        signal.cancel()
        applyDirectly(target)
    }

    private fun applyAlpha(active: WindowInsetsAnimationControllerCompat) {
        if (!active.isReady) return
        val fraction = if (sessionShows) alpha else 1f - alpha
        // 固定在展开位置只改透明度，系统栏原地淡入淡出而不是滑入滑出。
        active.setInsetsAndAlpha(active.shownStateInsets, alpha, fraction.coerceIn(0f, 1f))
    }

    private fun finishSession(active: WindowInsetsAnimationControllerCompat) {
        controller = null
        requestedShown = target
        if (active.isReady) active.finish(target)
    }

    private fun applyDirectly(show: Boolean) {
        requestedShown = show
        insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (show) {
            insetsController.show(types)
        } else {
            insetsController.hide(types)
        }
    }
}
