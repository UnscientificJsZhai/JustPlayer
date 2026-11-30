package com.unscientificjszhai.justplayer.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Qualifier
import javax.inject.Singleton

/** 标记与应用进程同寿命的协程作用域。 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

/** 标记用于文件、数据库和网络等阻塞操作的调度器。 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class IoDispatcher

/** 提供应用共享的协程作用域及 I/O 调度器。 */
@Module
@InstallIn(SingletonComponent::class)
object CoroutinesModule {
    /**
     * 提供处理阻塞 I/O 的协程调度器。
     *
     * @return 应用注入的 I/O 调度器。
     */
    @Provides
    @IoDispatcher
    fun provideIoDispatcher(): CoroutineDispatcher = Dispatchers.IO

    /**
     * 创建共享的监督作用域，使一个子任务失败时其他任务仍可运行。
     *
     * @param dispatcher 应用级后台任务使用的调度器。
     * @return 与应用进程同寿命的协程作用域。
     */
    @Provides
    @Singleton
    @ApplicationScope
    fun provideApplicationScope(
        @IoDispatcher dispatcher: CoroutineDispatcher,
    ): CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher)
}
