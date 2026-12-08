package com.unscientificjszhai.justplayer.data.lan.bridge

import com.unscientificjszhai.justplayer.domain.model.AuthenticationRequired
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 验证分块双层缓存的首尾常驻、后台超前预读、单飞合并、匿名磁盘落盘淘汰与错误恢复。 */
class SegmentedRemoteStreamCacheTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun buildFixture(sizeBytes: Int): ByteArray =
        ByteArray(sizeBytes) { index -> ((index * 31 + (index ushr 8)) and 0xff).toByte() }

    private fun readFullyAt(
        stream: RandomAccessRemoteStream,
        offset: Long,
        count: Int,
    ): ByteArray =
        stream.openAt(offset).use { input ->
            ByteArray(count).also { DataInputStream(input).readFully(it) }
        }

    /** 读取首尾容器元数据区及中间区间后再次快退与重读，确认字节完全一致且不再触发底层远端拉取。 */
    @Test fun pinnedHeadTailAndCachedRange_hitWithoutExtraUpstreamReads() {
        val sample = buildFixture(6 * 1024 * 1024 + 137)
        val rangeCalls = AtomicInteger()
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream =
                    sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt())

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray {
                    rangeCalls.incrementAndGet()
                    return sample.copyOfRange(byteOffset.toInt(), byteOffset.toInt() + count)
                }
            }
        SegmentedRemoteStreamCache(
            upstream = upstream,
            cacheDirectory = temp.root,
            maxMemoryBytes = 4L * 1024 * 1024,
            maxDiskBytes = 4L * 1024 * 1024,
            prefetchAheadBytes = 0L,
        ).use { cache ->
            val headOffset = 0L
            val tailOffset = sample.size.toLong() - 128 * 1024L
            val midOffset = 3L * 1024 * 1024 + 4096L

            assertArrayEquals(sample.copyOfRange(0, 128 * 1024), readFullyAt(cache, headOffset, 128 * 1024))
            assertArrayEquals(
                sample.copyOfRange(tailOffset.toInt(), sample.size),
                readFullyAt(cache, tailOffset, 128 * 1024),
            )
            assertArrayEquals(
                sample.copyOfRange(midOffset.toInt(), midOffset.toInt() + 300 * 1024),
                readFullyAt(cache, midOffset, 300 * 1024),
            )

            val callsAfterWarmup = rangeCalls.get()
            assertTrue(callsAfterWarmup >= 3)

            // 再次读取已缓存的首部、尾部和中部区间应全部命中本地缓存，底层请求次数为零增长。
            assertArrayEquals(sample.copyOfRange(0, 128 * 1024), readFullyAt(cache, headOffset, 128 * 1024))
            assertArrayEquals(
                sample.copyOfRange(tailOffset.toInt(), sample.size),
                cache.readRange(tailOffset, 128 * 1024),
            )
            assertArrayEquals(
                sample.copyOfRange(midOffset.toInt(), midOffset.toInt() + 300 * 1024),
                readFullyAt(cache, midOffset, 300 * 1024),
            )
            assertEquals(callsAfterWarmup, rangeCalls.get())
        }
    }

    /** 触发首部读取后等待后台预读器拉取完整前向窗口，再发起远距跳转验证预读立即转向新锚点且零额外远端请求命中缓存。 */
    @Test fun backgroundPrefetcher_warmsForwardWindowAndRedirectsOnFarSeek() {
        val sample = buildFixture(12 * 1024 * 1024)
        val blockSize = SegmentedRemoteStreamCache.BLOCK_BYTES
        val fetchedBlocks = ConcurrentHashMap.newKeySet<Int>()
        val rangeCalls = AtomicInteger()
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream =
                    sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt())

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray {
                    rangeCalls.incrementAndGet()
                    val firstBlock = (byteOffset / blockSize).toInt()
                    val lastBlock = ((byteOffset + count - 1) / blockSize).toInt()
                    for (block in firstBlock..lastBlock) {
                        fetchedBlocks += block
                    }
                    return sample.copyOfRange(byteOffset.toInt(), byteOffset.toInt() + count)
                }
            }
        SegmentedRemoteStreamCache(
            upstream = upstream,
            cacheDirectory = temp.root,
            maxMemoryBytes = 16L * 1024 * 1024,
            maxDiskBytes = 0L,
            prefetchAheadBytes = 4L * 1024 * 1024,
            deferInitialZeroPrefetch = false,
        ).use { cache ->
            assertArrayEquals(sample.copyOfRange(0, 4096), readFullyAt(cache, 0L, 4096))

            val initialWindow = (0..15).toList()
            val forwardDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!fetchedBlocks.containsAll(initialWindow) && System.nanoTime() < forwardDeadline) {
                Thread.sleep(15L)
            }
            assertTrue("后台预读应完成初始窗口块 0..15，实际已拉取 $fetchedBlocks", fetchedBlocks.containsAll(initialWindow))

            val callsBeforeForwardHit = rangeCalls.get()
            val forwardPos = 2L * 1024 * 1024
            assertArrayEquals(
                sample.copyOfRange(forwardPos.toInt(), forwardPos.toInt() + 64 * 1024),
                cache.readRange(forwardPos, 64 * 1024),
            )
            // 落入已预读区间且不推进锚点的 readRange 应零额外远端请求直接命中。
            assertEquals(callsBeforeForwardHit, rangeCalls.get())

            // 远距跳转至 8MB，验证后台预读重定向并拉取完整的 [8MB, 12MB) 窗口（块 32..47）。
            val farPos = 8L * 1024 * 1024
            assertArrayEquals(
                sample.copyOfRange(farPos.toInt(), farPos.toInt() + 4096),
                readFullyAt(cache, farPos, 4096),
            )
            val farWindow = (32..47).toList()
            val farDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!fetchedBlocks.containsAll(farWindow) && System.nanoTime() < farDeadline) {
                Thread.sleep(15L)
            }
            assertTrue("远距跳转后预读应完成块 32..47，实际已拉取 $fetchedBlocks", fetchedBlocks.containsAll(farWindow))
            val callsAtFarWarm = rangeCalls.get()
            val checkPos = 10L * 1024 * 1024
            assertArrayEquals(
                sample.copyOfRange(checkPos.toInt(), checkPos.toInt() + 64 * 1024),
                cache.readRange(checkPos, 64 * 1024),
            )
            assertEquals(callsAtFarWarm, rangeCalls.get())
        }
    }

    /** 四个线程同时请求落入同一未缓存块的交叠区间，确认 Single-Flight 合并仅触发一次远端拉取且全部返回一致数据。 */
    @Test fun concurrentReadersOnSameBlock_coalesceIntoSingleUpstreamFetch() {
        val sample = buildFixture(8 * 1024 * 1024)
        val blockStart = 10L * SegmentedRemoteStreamCache.BLOCK_BYTES
        val callsForTargetBlock = AtomicInteger()
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream =
                    sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt())

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray {
                    if (byteOffset <= blockStart && byteOffset + count > blockStart) {
                        callsForTargetBlock.incrementAndGet()
                        Thread.sleep(120L)
                    }
                    return sample.copyOfRange(byteOffset.toInt(), byteOffset.toInt() + count)
                }
            }
        SegmentedRemoteStreamCache(
            upstream = upstream,
            cacheDirectory = null,
            maxMemoryBytes = 8L * 1024 * 1024,
            maxDiskBytes = 0L,
            prefetchAheadBytes = 0L,
        ).use { cache ->
            val barrier = CyclicBarrier(4)
            val pool = Executors.newFixedThreadPool(4)
            try {
                val tasks =
                    (0 until 4).map { idx ->
                        Callable {
                            val offset = blockStart + idx * 4096L
                            barrier.await(5, TimeUnit.SECONDS)
                            val actual = cache.readRange(offset, 16 * 1024)
                            assertArrayEquals(sample.copyOfRange(offset.toInt(), offset.toInt() + 16 * 1024), actual)
                        }
                    }
                pool.invokeAll(tasks).forEach { it.get() }
                assertEquals(1, callsForTargetBlock.get())
            } finally {
                pool.shutdownNow()
            }
        }
    }

    /** 令热内存溢出并落盘至匿名磁盘槽位池，验证回退命中磁盘零远端请求、磁盘目录无残留文件，以及零磁盘预算纯内存回退。 */
    @Test fun tierOneSpillToDiskSlotPool_preservesDataAndLeavesNoOrphanFiles() {
        val sample = buildFixture(10 * 1024 * 1024)
        val blockSize = SegmentedRemoteStreamCache.BLOCK_BYTES
        val calls = AtomicInteger()
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream =
                    sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt())

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray {
                    calls.incrementAndGet()
                    return sample.copyOfRange(byteOffset.toInt(), byteOffset.toInt() + count)
                }
            }
        val cacheDir = temp.newFolder("disk-tier")
        SegmentedRemoteStreamCache(
            upstream = upstream,
            cacheDirectory = cacheDir,
            maxMemoryBytes = 4L * 1024 * 1024,
            maxDiskBytes = 2L * 1024 * 1024,
            prefetchAheadBytes = 0L,
        ).use { cache ->
            // 读取非首尾常驻的 20 个连续块（块 8..27），超出 16 块内存上限后，较早的块 8..11 应落入匿名磁盘槽位池。
            for (block in 8..27) {
                val offset = block.toLong() * blockSize
                val data = cache.readRange(offset, 8192)
                assertArrayEquals(sample.copyOfRange(offset.toInt(), offset.toInt() + 8192), data)
            }
            assertEquals("匿名临时缓存文件打开后应立即 unlink 不在目录留痕", 0, cacheDir.listFiles()?.size ?: 0)

            val callsAfterFill = calls.get()
            val spilledOffset = 8L * blockSize
            assertArrayEquals(
                sample.copyOfRange(spilledOffset.toInt(), spilledOffset.toInt() + blockSize),
                cache.readRange(spilledOffset, blockSize),
            )
            assertEquals("命中二级磁盘槽位不应触发新的远端请求", callsAfterFill, calls.get())
        }

        // 验证无磁盘配额时内存超出上限仍能安全淘汰旧块并正常工作。
        SegmentedRemoteStreamCache(
            upstream = upstream,
            cacheDirectory = cacheDir,
            maxMemoryBytes = 4L * 1024 * 1024,
            maxDiskBytes = 0L,
            prefetchAheadBytes = 0L,
        ).use { ramOnly ->
            for (block in 8..27) {
                val offset = block.toLong() * blockSize
                assertArrayEquals(
                    sample.copyOfRange(offset.toInt(), offset.toInt() + 4096),
                    ramOnly.readRange(offset, 4096),
                )
            }
            val evictedOffset = 8L * blockSize
            val callsBeforeReload = calls.get()
            assertArrayEquals(
                sample.copyOfRange(evictedOffset.toInt(), evictedOffset.toInt() + 4096),
                ramOnly.readRange(evictedOffset, 4096),
            )
            assertTrue("无磁盘配额被淘汰的块重新读取应回源而非损坏", calls.get() > callsBeforeReload)
        }
    }

    /** 验证底层抛出认证异常时原样透传且允许后续重试恢复，并确认 cancelActiveReads 立即唤醒阻塞等待线程。 */
    @Test fun errorsUnwrapOriginalException_retryRecoversAndCancelUnblocksWaiters() {
        val sample = buildFixture(2 * 1024 * 1024)
        val shouldFailAuth = AtomicBoolean(true)
        val stallReads = AtomicBoolean(false)
        val enteredStall = CountDownLatch(1)
        val releaseStall = CountDownLatch(1)
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream =
                    sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt())

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray {
                    if (shouldFailAuth.get()) throw AuthenticationRequired()
                    if (stallReads.get()) {
                        enteredStall.countDown()
                        releaseStall.await(5, TimeUnit.SECONDS)
                    }
                    return sample.copyOfRange(byteOffset.toInt(), byteOffset.toInt() + count)
                }
            }
        SegmentedRemoteStreamCache(
            upstream = upstream,
            cacheDirectory = null,
            maxMemoryBytes = 4L * 1024 * 1024,
            maxDiskBytes = 0L,
            prefetchAheadBytes = 0L,
        ).use { cache ->
            // 认证异常不能被 ExecutionException 包装吞掉。
            assertThrows(AuthenticationRequired::class.java) {
                cache.readRange(0L, 4096)
            }
            // 凭据恢复后同一块重试应成功并缓存。
            shouldFailAuth.set(false)
            assertArrayEquals(sample.copyOfRange(0, 4096), cache.readRange(0L, 4096))

            // 模拟慢网络阻塞后调用 cancelActiveReads，等待同一块的并发读者应立即收到 IOException 退出。
            stallReads.set(true)
            val targetOffset = 3L * SegmentedRemoteStreamCache.BLOCK_BYTES
            val pool = Executors.newFixedThreadPool(2)
            try {
                val first = pool.submit(Callable { cache.readRange(targetOffset, 4096) })
                assertTrue(enteredStall.await(3, TimeUnit.SECONDS))
                val secondThread = AtomicReference<Thread>()
                val second =
                    pool.submit(
                        Callable {
                            secondThread.set(Thread.currentThread())
                            runCatching { cache.readRange(targetOffset + 1024, 4096) }.exceptionOrNull()
                        },
                    )
                val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (
                    !second.isDone &&
                    secondThread.get()?.state !in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) &&
                    System.nanoTime() < waitDeadline
                ) {
                    Thread.sleep(5L)
                }
                assertFalse("并发等待者在取消前不应提前结束", second.isDone)
                assertTrue(
                    "并发等待者应先阻塞在 inFlight future 上，实际状态 ${secondThread.get()?.state}",
                    secondThread.get()?.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING),
                )
                cache.cancelActiveReads()
                val secondError = second.get(2, TimeUnit.SECONDS)
                assertTrue("取消后等待者应立即以 IOException 退出，实际 $secondError", secondError is IOException)
                releaseStall.countDown()
                runCatching { first.get(2, TimeUnit.SECONDS) }
            } finally {
                releaseStall.countDown()
                pool.shutdownNow()
            }
        }
    }
}
