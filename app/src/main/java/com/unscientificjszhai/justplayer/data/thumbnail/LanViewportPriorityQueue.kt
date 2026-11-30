package com.unscientificjszhai.justplayer.data.thumbnail

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** 按服务器限制缩略图并发，优先分配当前可见项，任务取消时归还名额。 */
@Singleton
class LanViewportPriorityQueue
    @Inject
    constructor() {
        private val mutex = Mutex()
        private val servers = mutableMapOf<String, Waiting>()

        /** 保存一台服务器的可见项队列、预取队列与运行计数。 */
        private class Waiting {
            val visibleQueue = ArrayDeque<CompletableDeferred<Unit>>()
            val prefetchQueue = ArrayDeque<CompletableDeferred<Unit>>()
            var running = 0
        }

        /**
         * 取得对应服务器的执行名额后运行任务，并在结束或取消时释放名额。
         *
         * @param T 排队任务完成时产生的结果类型。
         * @param serverId 用于隔离并发名额的服务器标识。
         * @param visible 是否按当前视口内的任务排队。
         * @param block 取得名额后执行的挂起操作。
         * @return 任务执行结果。
         */
        suspend fun <T> run(
            serverId: String,
            visible: Boolean,
            block: suspend () -> T,
        ): T {
            val ticket = CompletableDeferred<Unit>()
            val waiting =
                mutex.withLock {
                    servers.getOrPut(serverId, ::Waiting).also {
                        (if (visible) it.visibleQueue else it.prefetchQueue).addLast(ticket)
                        it.schedule()
                    }
                }
            try {
                ticket.await()
                return block()
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    mutex.withLock {
                        if (!waiting.visibleQueue.remove(ticket) && !waiting.prefetchQueue.remove(ticket)) waiting.running--
                        waiting.schedule()
                        if (waiting.running == 0) servers.remove(serverId)
                    }
                }
            }
        }

        private fun Waiting.schedule() {
            while (running < 2) {
                val next = visibleQueue.removeLastOrNull() ?: prefetchQueue.removeFirstOrNull() ?: break
                running++
                next.complete(Unit)
            }
        }
    }
