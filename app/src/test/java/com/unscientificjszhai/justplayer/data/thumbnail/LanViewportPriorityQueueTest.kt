package com.unscientificjszhai.justplayer.data.thumbnail

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

/** 验证同一服务器的缩略图请求调度与不同服务器之间的并发隔离。 */
class LanViewportPriorityQueueTest {
    /** 占满一台服务器的工作槽并排入预取和可见项，取消一项后释放槽位，确认另一台服务器独立执行、最新可见项优先且取消项未执行。 */
    @Test fun visibleItemsPassWaitingPrefetchAndCancelledItemNeverRuns() =
        runTest {
            val queue = LanViewportPriorityQueue()
            val gate = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()
            val occupied = List(2) { CompletableDeferred<Unit>() }
            occupied.forEach { started ->
                launch {
                    queue.run("nas-a", false) {
                        started.complete(Unit)
                        gate.await()
                    }
                }
            }
            withTimeout(5_000L.milliseconds) { occupied.forEach { it.await() } }
            launch { queue.run("nas-a", false) { order += "prefetch" } }
            val cancelled = launch { queue.run("nas-a", true) { order += "cancelled" } }
            launch { queue.run("nas-a", true) { order += "visible" } }
            launch { queue.run("nas-a", true) { order += "latest" } }
            val independent = launch { queue.run("nas-b", true) { order += "independent" } }
            testScheduler.runCurrent()
            withTimeout(5_000L.milliseconds) { independent.join() }
            assertEquals(listOf("independent"), order)
            cancelled.cancelAndJoin()
            gate.complete(Unit)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("independent", "latest", "visible", "prefetch"), order)
        }
}
