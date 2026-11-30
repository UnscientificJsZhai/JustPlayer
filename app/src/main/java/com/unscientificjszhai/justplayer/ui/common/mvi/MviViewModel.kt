package com.unscientificjszhai.justplayer.ui.common.mvi

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 标识页面可持续观察并重复渲染的状态快照。 */
interface UiState

/** 标识页面交给视图模型处理的用户或生命周期操作。 */
interface UiIntent

/** 标识由页面消费一次的导航或系统交互请求。 */
interface UiEffect

/**
 * 向页面公开只读状态流，并通过带缓冲的通道交付一次性事件。
 *
 * @param S 页面对外公开的状态类型。
 * @param I 页面可派发的操作类型。
 * @param E 页面消费的一次性事件类型。
 * @param initialState 创建视图模型时供页面首次渲染的状态。
 */
abstract class MviViewModel<S : UiState, I : UiIntent, E : UiEffect>(
    initialState: S,
) : ViewModel() {
    private val mutableState = MutableStateFlow(initialState)
    val uiState = mutableState.asStateFlow()
    private val effects = Channel<E>(Channel.BUFFERED)
    val effect = effects.receiveAsFlow()

    /**
     * 接收一次页面操作，由具体视图模型决定状态变化及后续事件。
     *
     * @param intent 用户或页面生命周期发出的操作。
     */
    abstract fun dispatch(intent: I)

    /**
     * 基于最新快照原子更新页面状态。
     *
     * @param reducer 从当前快照生成下一份状态的函数。
     */
    protected fun updateState(reducer: (S) -> S) = mutableState.update(reducer)

    /**
     * 在视图模型生命周期内将一次性事件发送给页面。
     *
     * @param effect 需由页面执行的操作。
     */
    protected fun sendEffect(effect: E) {
        viewModelScope.launch { effects.send(effect) }
    }
}
