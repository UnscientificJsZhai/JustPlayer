package com.unscientificjszhai.justplayer.ui.navigation

import android.os.Build
import android.os.SystemClock
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.ComposeNavigatorDestinationBuilder
import androidx.navigation.compose.LocalOwnersProvider
import androidx.navigation.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos

/** 注册由预测返回宿主绘制的类型安全目的地及其内容。 */
internal class PredictiveBackGraphBuilder(
    private val graph: NavGraphBuilder,
) {
    private val contents = mutableMapOf<Int, @Composable (NavBackStackEntry) -> Unit>()

    /**
     * 添加由 [T] 标识的页面。
     *
     * @param content 使用该页面自己的生命周期和可保存状态绘制的内容。
     */
    inline fun <reified T : Any> page(noinline content: @Composable (NavBackStackEntry) -> Unit) {
        val destination = ComposeNavigatorDestinationBuilder(graph.provider[ComposeNavigator::class], T::class, emptyMap()) {}.build()
        graph.addDestination(destination)
        contents[destination.id] = content
    }

    /**
     * 绘制已注册的页面。
     *
     * @param entry 当前需要绘制的返回栈条目。
     */
    @Composable
    fun Content(entry: NavBackStackEntry) {
        contents.getValue(entry.destination.id)(entry)
    }
}

/** 当前预测返回手势的完成状态。 */
private enum class BackGestureEnd { CANCEL, COMMIT }

/**
 * 保存一次手势的两张页面、触点和结算动画状态。
 *
 * @param closing 正在退出的当前页面。
 * @param entering 正在预览的上一页。
 * @param firstEvent 系统传来的起手事件。
 */
private class BackGesture(
    val closing: NavBackStackEntry,
    val entering: NavBackStackEntry,
    firstEvent: BackEventCompat,
) {
    private val fromRight = firstEvent.swipeEdge == BackEventCompat.EDGE_RIGHT
    private val startTouchY = firstEvent.touchY
    private val velocityTracker = VelocityTracker()
    var progress by mutableFloatStateOf(0f)
    private var touchDeltaY by mutableFloatStateOf(0f)
    var end by mutableStateOf<BackGestureEnd?>(null)
    var commitFraction by mutableFloatStateOf(0f)
    val flingScale = Animatable(1f)

    val closingAlpha: Float
        get() = (1f - commitFraction * 5f).coerceAtLeast(0f)

    fun update(event: BackEventCompat) {
        progress = event.progress
        touchDeltaY = event.touchY - startTouchY
        velocityTracker.addPosition(SystemClock.uptimeMillis(), Offset(progress, 0f))
    }

    fun velocity(): Float = velocityTracker.calculateVelocity().x

    fun transform(
        motion: PredictiveBackMotion,
        isClosing: Boolean,
        emphasizedEasing: Easing,
    ): BackCardTransform {
        val preview = motion.preview(progress, fromRight, touchDeltaY, isClosing)
        if (end != BackGestureEnd.COMMIT) return preview
        return motion.commit(preview, emphasizedEasing.transform(commitFraction), flingScale.value, isClosing)
    }
}

/** Android ValueAnimator 默认的先加速后减速时间曲线。 */
private val CommitTiming = Easing { (1f - cos(PI * it).toFloat()) / 2f }

/**
 * 复用 Navigation 的类型安全返回栈、条目生命周期及保存状态，绘制普通转场和系统样式的预测返回。
 *
 * @param navController 应用导航控制器。
 * @param startDestination 返回栈根页面。
 * @param build 注册此宿主的所有页面。
 */
@Composable
internal fun PredictiveBackNavHost(
    navController: NavHostController,
    startDestination: Any,
    build: PredictiveBackGraphBuilder.() -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val viewModelStore = checkNotNull(LocalViewModelStoreOwner.current).viewModelStore
    val navigator = navController.navigatorProvider[ComposeNavigator::class]
    val (graph, pages) =
        remember(navController, startDestination) {
            val graphBuilder = NavGraphBuilder(navController.navigatorProvider, startDestination, null, emptyMap())
            val pages = PredictiveBackGraphBuilder(graphBuilder).apply(build)
            graphBuilder.build() to pages
        }
    navController.setViewModelStore(viewModelStore)
    navController.graph = graph
    DisposableEffect(navController, lifecycleOwner) {
        navController.setLifecycleOwner(lifecycleOwner)
        onDispose {}
    }

    val entries by navigator.backStack.collectAsState()
    val current = entries.lastOrNull() ?: return
    val transitionState = remember(navController) { SeekableTransitionState(current) }
    val transition = rememberTransition(transitionState, label = "Navigation")
    val saveableStateHolder = rememberSaveableStateHolder()
    val ordinary = rememberActivityRouteTransitions()
    val emphasizedEasing = rememberSystemEmphasizedEasing()
    val shape = rememberPredictiveBackShape()
    val background = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) MaterialTheme.colorScheme.background else Color.Black
    val maxScrim = if (isSystemInDarkTheme()) 0.8f else 0.2f
    val density = LocalDensity.current
    val enteringOffset = with(density) { 96.dp.toPx() }
    val margin = with(density) { 8.dp.toPx() }
    val zIndices = remember { mutableMapOf<String, Float>() }
    val gesture = remember { mutableStateOf<BackGesture?>(null) }

    TrackBackGesture(entries.size > 1, navigator, navController, gesture)
    val preview = gesture.value
    AnimateBackGesture(current, preview, transitionState, navigator, navController) { gesture.value = null }

    LaunchedEffect(current, transition.currentState, transition.targetState, preview) {
        if (preview == null && transition.currentState == current && transition.targetState == current) {
            navController.visibleEntries.value.forEach(navigator::onTransitionComplete)
            zIndices.keys.retainAll(setOf(current.id))
        }
    }

    transition.AnimatedContent(
        modifier =
            Modifier
                .fillMaxSize()
                .clipToBounds()
                .background(background)
                .blockInputDuringBackPreview(preview != null),
        transitionSpec = {
            val predictive = initialState == gesture.value?.closing && targetState == gesture.value?.entering
            val pop = predictive || initialState !in entries
            val z = (zIndices[initialState.id] ?: 0f) + if (pop) -1f else 1f
            zIndices[targetState.id] = z
            when {
                predictive -> EnterTransition.None togetherWith ExitTransition.KeepUntilTransitionsFinished
                pop -> ordinary.closeEnter togetherWith ordinary.closeExit
                else -> ordinary.openEnter togetherWith ordinary.openExit
            }.apply { targetContentZIndex = z }.using(null)
        },
        contentKey = { it.id },
    ) { entry ->
        val closing = preview?.closing == entry
        val entering = preview?.entering == entry
        Box(
            Modifier.fillMaxSize().drawBehind {
                if (closing) drawRect(Color.Black, alpha = maxScrim * (1f - preview.commitFraction))
            },
        ) {
            if (preview == null || !closing || preview.closingAlpha > 0f) {
                val card =
                    if (preview != null && (closing || entering)) {
                        Modifier
                            .graphicsLayer {
                                val transform =
                                    preview.transform(
                                        PredictiveBackMotion(size, enteringOffset, margin),
                                        closing,
                                        emphasizedEasing,
                                    )
                                scaleX = transform.scale
                                scaleY = transform.scale
                                translationX = transform.translation.x
                                translationY = transform.translation.y
                                alpha = if (closing) preview.closingAlpha else 1f
                                this.shape = shape
                                clip = true
                            }.semantics { hideFromAccessibility() }
                    } else {
                        Modifier
                    }
                Box(card.fillMaxSize()) {
                    entry.LocalOwnersProvider(saveableStateHolder) { pages.Content(entry) }
                }
            }
        }
    }
}

private fun Modifier.blockInputDuringBackPreview(active: Boolean): Modifier =
    pointerInput(active) {
        if (active) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        }
    }

@Composable
private fun TrackBackGesture(
    enabled: Boolean,
    navigator: ComposeNavigator,
    navController: NavHostController,
    gesture: MutableState<BackGesture?>,
) {
    PredictiveBackHandler(enabled = enabled) { events ->
        val stack = navigator.backStack.value
        val previous = stack.getOrNull(stack.lastIndex - 1)
        if (previous == null || gesture.value?.end == BackGestureEnd.COMMIT) {
            events.collect { }
            return@PredictiveBackHandler
        }
        val closing = stack.last()
        var started: BackGesture? = null
        try {
            events.collect { event ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || navigator.backStack.value.lastOrNull() != closing) {
                    return@collect
                }
                val preview =
                    started ?: BackGesture(closing, previous, event).also {
                        navigator.prepareForTransition(closing)
                        navigator.prepareForTransition(previous)
                        started = it
                        gesture.value = it
                    }
                preview.update(event)
            }
            if (navigator.backStack.value.lastOrNull() == closing) {
                started?.let { it.end = BackGestureEnd.COMMIT } ?: navController.popBackStack()
            }
        } catch (cancelled: CancellationException) {
            started?.end = BackGestureEnd.CANCEL
            throw cancelled
        }
    }
}

@Composable
private fun AnimateBackGesture(
    current: NavBackStackEntry,
    preview: BackGesture?,
    transitionState: SeekableTransitionState<NavBackStackEntry>,
    navigator: ComposeNavigator,
    navController: NavHostController,
    onComplete: () -> Unit,
) {
    val needsSettling = preview?.closing == current && transitionState.currentState != current
    LaunchedEffect(current, preview, preview?.end, needsSettling) {
        when {
            preview == null -> {
                transitionState.animateTo(current)
            }

            preview.closing != current -> {
                transitionState.snapTo(current)
                navigator.onTransitionComplete(preview.closing)
                navigator.onTransitionComplete(preview.entering)
                onComplete()
            }

            needsSettling -> {
                // 等前进转场的内容完成一次重组，再以当前页作为新手势的起点。
                transitionState.snapTo(current)
            }

            else -> {
                // AnimatedContent 保持页面实例和状态，预览的绘制矩阵由手势直接驱动。
                transitionState.seekTo(0f, preview.entering)
                when (preview.end) {
                    null -> {}

                    BackGestureEnd.CANCEL -> {
                        animate(preview.progress, 0f, animationSpec = spring(stiffness = Spring.StiffnessMedium)) { value, _ ->
                            preview.progress = value
                        }
                        transitionState.snapTo(current)
                        navigator.onTransitionComplete(preview.closing)
                        navigator.onTransitionComplete(preview.entering)
                        onComplete()
                    }

                    BackGestureEnd.COMMIT -> {
                        coroutineScope {
                            val velocity = if (preview.progress < 0.1f) 1.2f else preview.velocity().coerceIn(0f, 10f)
                            val fling =
                                launch {
                                    preview.flingScale.animateTo(
                                        1f,
                                        animationSpec = spring(Spring.DampingRatioLowBouncy, Spring.StiffnessLow),
                                        initialVelocity = -velocity,
                                    )
                                }
                            animate(0f, 1f, animationSpec = tween(PREDICTIVE_BACK_COMMIT_MILLIS, easing = CommitTiming)) { value, _ ->
                                preview.commitFraction = value
                            }
                            fling.cancel()
                        }
                        transitionState.snapTo(preview.entering)
                        if (navigator.backStack.value.lastOrNull() == preview.closing) navController.popBackStack()
                        onComplete()
                    }
                }
            }
        }
    }
}
