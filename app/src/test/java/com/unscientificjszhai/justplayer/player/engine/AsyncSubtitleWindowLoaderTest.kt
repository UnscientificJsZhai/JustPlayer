package com.unscientificjszhai.justplayer.player.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

/** 验证 [AsyncSubtitleWindowLoader] 的单飞去重、Seek 协作取消接力及 `cancelAll` 丢弃过期回调语义。 */
@OptIn(ExperimentalCoroutinesApi::class)
class AsyncSubtitleWindowLoaderTest {
    private val sampleDoc = SubtitleDocument(SubtitleFormatKind.ASS_SSA)

    /**
     * 在途窗口加载覆盖 `[0, 30_000)` 时连续收到同一轨道安全区内的多个推进请求，
     * 验证调度器直接复用在途任务、仅执行一次 IO 预热并触发一次主线程刷新回调。
     */
    @Test
    fun request_withinInFlightSafeZone_deduplicatesSingleFlightWithoutDuplicatePrewarm() =
        runTest {
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            val executedTargets = mutableListOf<Long>()
            val committedCallbacks = mutableListOf<Pair<String, Int>>()
            var prewarmed = false
            lateinit var loader: AsyncSubtitleWindowLoader

            loader =
                AsyncSubtitleWindowLoader(
                    scope = this,
                    ioDispatcher = ioDispatcher,
                    prewarmExecutor = { _, targetMs, _ ->
                        executedTargets += targetMs
                        // 在途读盘期间持续收到同一覆盖窗口 [1s, 31s) 安全区内的推进请求，均应复用当前在途任务。
                        loader.request("ext:1", sampleDoc, sampleTimeMs = 2_000L, sessionGeneration = 1, isSeek = false)
                        loader.request("ext:1", sampleDoc, sampleTimeMs = 5_000L, sessionGeneration = 1, isSeek = false)
                        prewarmed = true
                        true
                    },
                    targetCoveragePlanner = { _, targetMs -> IndexedWindowBounds(targetMs.toInt(), (targetMs + 30_000L).toInt()) },
                    needsPrewarmChecker = { _, _ -> !prewarmed },
                    onWindowCommittedOnMain = { trackId, gen -> committedCallbacks += trackId to gen },
                )

            loader.request("ext:1", sampleDoc, sampleTimeMs = 1_000L, sessionGeneration = 1, isSeek = false)
            advanceUntilIdle()

            assertEquals("同一安全区内的多次在途请求应复用单一在途任务", listOf(1_000L), executedTargets)
            assertEquals(listOf("ext:1" to 1), committedCallbacks)
        }

    /**
     * 首个预热在读盘中途（确定性回调点）收到大跨度 Seek 请求，
     * 验证调度器立即置位旧任务的 `isCancelled` 协作取消标记、接力执行最新 Seek 目标并仅对最新目标触发主线程刷新回调。
     */
    @Test
    fun request_onLargeSeek_cancelsInFlightAndRelaysToLatestTargetWithMainCallback() =
        runTest {
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            var firstSawCancel = false
            val executedTargets = mutableListOf<Long>()
            val committedCallbacks = mutableListOf<Pair<String, Int>>()
            var lastCommittedMs = -1L
            lateinit var loader: AsyncSubtitleWindowLoader

            loader =
                AsyncSubtitleWindowLoader(
                    scope = this,
                    ioDispatcher = ioDispatcher,
                    prewarmExecutor = { _, targetMs, isCancelled ->
                        executedTargets += targetMs
                        if (targetMs == 1_000L) {
                            // 模拟在途读盘中途主线程发起大跨度 Seek 至 120s。
                            loader.request("ext:1", sampleDoc, sampleTimeMs = 120_000L, sessionGeneration = 3, isSeek = true)
                            firstSawCancel = isCancelled()
                            !firstSawCancel
                        } else {
                            lastCommittedMs = targetMs
                            true
                        }
                    },
                    targetCoveragePlanner = { _, targetMs -> IndexedWindowBounds(targetMs.toInt(), (targetMs + 20_000L).toInt()) },
                    needsPrewarmChecker = { _, targetMs -> targetMs != lastCommittedMs },
                    onWindowCommittedOnMain = { trackId, gen -> committedCallbacks += trackId to gen },
                )

            loader.request("ext:1", sampleDoc, sampleTimeMs = 1_000L, sessionGeneration = 3, isSeek = false)
            advanceUntilIdle()

            assertEquals(listOf(1_000L, 120_000L), executedTargets)
            assertTrue("大跨度 Seek 必须立即协作取消正在读盘的旧任务", firstSawCancel)
            assertEquals("仅最新 Seek 目标应触发主线程刷新回调", listOf("ext:1" to 3), committedCallbacks)
            assertEquals(120_000L, lastCommittedMs)
        }

    /**
     * 在途预热完成前调用 `cancelAll()`（模拟切轨或停止播放），
     * 验证在途任务取消标记被立即置位，即使执行器忽略取消仍返回真，陈旧提交也被彻底拦截不触发主线程回调。
     */
    @Test
    fun cancelAll_dropsInFlightAndPendingCallbacksWithoutInvokingMainRefresh() =
        runTest {
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            var executed = false
            var sawCancel = false
            val committedCallbacks = mutableListOf<Pair<String, Int>>()
            lateinit var loader: AsyncSubtitleWindowLoader

            loader =
                AsyncSubtitleWindowLoader(
                    scope = this,
                    ioDispatcher = ioDispatcher,
                    prewarmExecutor = { _, _, isCancelled ->
                        executed = true
                        loader.cancelAll()
                        sawCancel = isCancelled()
                        true
                    },
                    targetCoveragePlanner = { _, targetMs -> IndexedWindowBounds(targetMs.toInt(), (targetMs + 20_000L).toInt()) },
                    needsPrewarmChecker = { _, _ -> true },
                    onWindowCommittedOnMain = { trackId, gen -> committedCallbacks += trackId to gen },
                )

            loader.request("ext:1", sampleDoc, sampleTimeMs = 5_000L, sessionGeneration = 7, isSeek = false)
            advanceUntilIdle()

            assertTrue("预热执行器应当被调度执行", executed)
            assertTrue("cancelAll 必须置位在途任务的取消标记", sawCancel)
            assertTrue("cancelAll 后陈旧提交绝不得触发主线程刷新回调", committedCallbacks.isEmpty())
        }

    /**
     * 在途预热执行 `fontsGeneration = 0L` 且目标时刻落于在途覆盖区间内时，容器字体晚到触发 `fontsGeneration = 1L` 请求，
     * 验证调度器绝不被 `isCoveredByInFlight` 吞掉，而是立即协作取消旧字体版本读盘并接力执行新版本重载与主线程回调。
     */
    @Test
    fun request_whenFontsGenerationChangesInFlight_cancelsOldPrewarmAndRelaysReload() =
        runTest {
            val ioDispatcher = StandardTestDispatcher(testScheduler)
            var currentFontsGen = 0L
            var committedFontsGen = -1L
            var oldCancelled = false
            val executedFontsGens = mutableListOf<Long>()
            val committedCallbacks = mutableListOf<Pair<String, Int>>()
            lateinit var loader: AsyncSubtitleWindowLoader

            loader =
                AsyncSubtitleWindowLoader(
                    scope = this,
                    ioDispatcher = ioDispatcher,
                    prewarmExecutor = { _, _, isCancelled ->
                        val activeGen = currentFontsGen
                        executedFontsGens += activeGen
                        if (activeGen == 0L) {
                            // 模拟在途读盘期间容器字体晚到，升级 fontsGeneration 并对同一时刻 1s 发起重载。
                            currentFontsGen = 1L
                            loader.request(
                                trackId = "ext:1",
                                document = sampleDoc,
                                sampleTimeMs = 1_000L,
                                sessionGeneration = 2,
                                isSeek = true,
                                fontsGeneration = 1L,
                            )
                            oldCancelled = isCancelled()
                            !oldCancelled
                        } else {
                            committedFontsGen = activeGen
                            true
                        }
                    },
                    targetCoveragePlanner = { _, targetMs -> IndexedWindowBounds(targetMs.toInt(), (targetMs + 20_000L).toInt()) },
                    needsPrewarmChecker = { _, _ -> committedFontsGen != currentFontsGen },
                    onWindowCommittedOnMain = { trackId, gen -> committedCallbacks += trackId to gen },
                )

            loader.request("ext:1", sampleDoc, sampleTimeMs = 1_000L, sessionGeneration = 2, isSeek = false, fontsGeneration = 0L)
            advanceUntilIdle()

            assertTrue("容器字体版本变化时必须立即协作取消旧版本在途预热", oldCancelled)
            assertEquals("必须接力执行 fontsGen=1 的重载预热", listOf(0L, 1L), executedFontsGens)
            assertEquals(1L, committedFontsGen)
            assertEquals(listOf("ext:1" to 2), committedCallbacks)
        }

    /**
     * 在 `CoroutineScope(SupervisorJob() + StandardTestDispatcher)` 下并行运行常驻兄弟协程与 [AsyncSubtitleWindowLoader]，
     * 令后台预热抛出 [FileNotFoundException]（模拟缓存文件被外部删除），验证：
     * 1. 兄弟协程保持活跃不受异常连坐取消；
     * 2. 主线程收到一次失败回调，在途状态干净复位；
     * 3. 随后连续 10 次对同一文档的轮询请求被熔断（零重复读盘）；
     * 4. 切换新文档实例或调用 `clearFailedDocuments()` 后立即恢复正常预热。
     */
    @Test
    fun ioExceptionDuringPrewarm_doesNotCancelSiblingSupervisorJobs_andCircuitBreaksFailedDocument() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val supervisorJob = SupervisorJob()
            val supervisedScope = CoroutineScope(supervisorJob + dispatcher)
            val siblingJob =
                supervisedScope.launch {
                    delay(60_000L)
                }

            var prewarmAttempts = 0
            val failedCallbacks = mutableListOf<Pair<String, Int>>()
            val committedCallbacks = mutableListOf<Pair<String, Int>>()
            val brokenDoc = SubtitleDocument(SubtitleFormatKind.ASS_SSA)
            val healthyDoc = SubtitleDocument(SubtitleFormatKind.ASS_SSA)
            var shouldThrow = true

            val loader =
                AsyncSubtitleWindowLoader(
                    scope = supervisedScope,
                    ioDispatcher = dispatcher,
                    prewarmExecutor = { doc, _, _ ->
                        prewarmAttempts++
                        if (doc === brokenDoc && shouldThrow) {
                            throw FileNotFoundException("模拟外挂字幕缓存文件被外部清理")
                        }
                        true
                    },
                    targetCoveragePlanner = { _, targetMs -> IndexedWindowBounds(targetMs.toInt(), (targetMs + 20_000L).toInt()) },
                    needsPrewarmChecker = { _, _ -> true },
                    onWindowCommittedOnMain = { trackId, gen -> committedCallbacks += trackId to gen },
                    onWindowLoadFailedOnMain = { trackId, gen -> failedCallbacks += trackId to gen },
                )

            loader.request("ext:broken", brokenDoc, sampleTimeMs = 1_000L, sessionGeneration = 5)
            testScheduler.runCurrent()

            assertTrue("后台读盘异常绝不得连坐取消同作用域的兄弟协程", siblingJob.isActive)
            assertEquals("应仅执行一次读盘并捕获异常", 1, prewarmAttempts)
            assertEquals("主线程应收到一次加载失败回调", listOf("ext:broken" to 5), failedCallbacks)
            assertTrue(committedCallbacks.isEmpty())

            // 模拟 50ms 轮询连续 10 次请求同一失效文档：熔断生效，预热调用次数保持为 1。
            repeat(10) { idx ->
                loader.request("ext:broken", brokenDoc, sampleTimeMs = 1_000L + idx * 50L, sessionGeneration = 5)
            }
            testScheduler.runCurrent()
            assertEquals("失效文档被熔断后不得反复重试读盘", 1, prewarmAttempts)

            // 切换到新文档实例立即恢复正常加载。
            loader.request("ext:healthy", healthyDoc, sampleTimeMs = 2_000L, sessionGeneration = 5)
            testScheduler.runCurrent()
            assertEquals(2, prewarmAttempts)
            assertEquals(listOf("ext:healthy" to 5), committedCallbacks)

            // 调用 clearFailedDocuments 后允许重新加载。
            shouldThrow = false
            loader.clearFailedDocuments()
            loader.request("ext:broken", brokenDoc, sampleTimeMs = 3_000L, sessionGeneration = 5)
            testScheduler.runCurrent()
            assertEquals(3, prewarmAttempts)
            assertEquals(listOf("ext:healthy" to 5, "ext:broken" to 5), committedCallbacks)

            supervisorJob.cancel()
        }
}
