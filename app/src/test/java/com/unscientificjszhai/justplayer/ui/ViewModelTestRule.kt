package com.unscientificjszhai.justplayer.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.ExternalResource

/**
 * 在测试期间接管主线程调度器，并在恢复前取消所有登记的 [ViewModel] 协程作用域。
 *
 * @param dispatcher 测试期间作为主线程使用的协程测试调度器。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelTestRule(
    private val dispatcher: TestDispatcher,
) : ExternalResource() {
    private val jobs = mutableListOf<Job>()

    override fun before() {
        Dispatchers.setMain(dispatcher)
    }

    /**
     * 登记本次测试创建的 [ViewModel]，即使后续断言失败也会在清理阶段取消其作用域。
     *
     * @param model 由当前测试管理生命周期的视图模型。
     */
    fun track(model: ViewModel) {
        jobs += model.viewModelScope.coroutineContext.job
    }

    override fun after() {
        try {
            jobs.forEach(Job::cancel)
            runCatching { dispatcher.scheduler.runCurrent() }
        } finally {
            jobs.clear()
            Dispatchers.resetMain()
        }
    }
}
