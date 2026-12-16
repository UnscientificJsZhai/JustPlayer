package com.unscientificjszhai.justplayer.data.lan.bridge

import com.unscientificjszhai.justplayer.domain.model.AuthenticationRequired
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** 验证分块双层缓存的首尾常驻、流式可中断预读、不补读跳过历史、单飞合并、异步落盘有序淘汰与统计口径。 */
class SegmentedRemoteStreamCacheTest {
    @get:Rule
    val temp = TemporaryFolder()

    // 固定种子让数据可重现，同时让整块错位、块内错位都能通过字节比较识别。
    private fun buildFixture(sizeBytes: Int): ByteArray = Random(42).nextBytes(sizeBytes)

    private fun readFullyAt(
        stream: RandomAccessRemoteStream,
        offset: Long,
        count: Int,
    ): ByteArray =
        stream.openAt(offset).use { input ->
            ByteArray(count).also { DataInputStream(input).readFully(it) }
        }

    private fun awaitCondition(
        timeoutSec: Long = 5L,
        condition: () -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec)
        while (!condition() && System.nanoTime() < deadline) {
            Thread.sleep(10L)
        }
        return condition()
    }

    /** 先验证首尾和中间区间的重复命中，再挤满热内存，确认只有普通块需要重新回源。 */
    @Test fun pinnedHeadTailAndCachedRange_hitWithoutExtraUpstreamReads() {
        val blockSize = SegmentedRemoteStreamCache.BLOCK_BYTES
        val sample = buildFixture(40 * blockSize + 137)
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
            maxMemoryBytes = 16L * blockSize,
            maxDiskBytes = 0L,
            prefetchAheadBytes = 0L,
        ).use { cache ->
            val headOffset = 0L
            val tailOffset = sample.size.toLong() - 128 * 1024L
            val midOffset = 8L * blockSize + 4096L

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
            assertTrue(cache.snapshotStats().ramHits >= 3L)

            // 以 18 个新的普通块冲刷容量为 16 块的热内存。
            for (block in 10..27) cache.readRange(block.toLong() * blockSize, 1)
            val callsAfterEviction = rangeCalls.get()
            assertArrayEquals(sample.copyOfRange(0, 4096), cache.readRange(headOffset, 4096))
            assertArrayEquals(sample.copyOfRange(tailOffset.toInt(), sample.size), cache.readRange(tailOffset, 128 * 1024))
            assertEquals(callsAfterEviction, rangeCalls.get())
            assertArrayEquals(sample.copyOfRange(midOffset.toInt(), midOffset.toInt() + 4096), cache.readRange(midOffset, 4096))
            assertTrue(rangeCalls.get() > callsAfterEviction)
        }
    }

    /** 验证流式预读在单条 openAt 连接内连续推进整个前向窗口，远跳时立即中断旧流转向新锚点且绝不回补跳过的历史。 */
    @Test fun streamingPrefetch_usesSingleConnectionRedirectsOnFarJumpAndNeverBackfillsSkippedHistory() {
        val sample = buildFixture(12 * 1024 * 1024) // 48 块
        val blockSize = SegmentedRemoteStreamCache.BLOCK_BYTES
        val dataStreams = AtomicInteger()
        val closedStreams = AtomicInteger()
        val rangeCalls = AtomicInteger()
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream {
                    val base = sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt())
                    return object : FilterInputStream(base) {
                        private val closedOnce = AtomicBoolean(false)
                        private val delivered = AtomicBoolean(false)

                        override fun read(
                            b: ByteArray,
                            off: Int,
                            len: Int,
                        ): Int =
                            super.read(b, off, len).also { count ->
                                if (count > 0 && delivered.compareAndSet(false, true)) dataStreams.incrementAndGet()
                            }

                        override fun close() {
                            if (closedOnce.compareAndSet(false, true)) {
                                closedStreams.incrementAndGet()
                            }
                            super.close()
                        }
                    }
                }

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
            maxMemoryBytes = 16L * 1024 * 1024,
            maxDiskBytes = 0L,
            prefetchAheadBytes = 4L * 1024 * 1024, // 16 块
            deferInitialZeroPrefetch = false,
        ).use { cache ->
            assertArrayEquals(sample.copyOfRange(0, 4096), readFullyAt(cache, 0L, 4096))

            // 初始窗口块 0..15 应通过流式预读全部驻留本地，且只由 1 条连续流交付数据。
            // 预读可能抢先于前台读取打开一条流，发现前台未命中后未读即让路，这类流不计入。
            assertTrue(
                "初始前向窗口块 0..15 应完成本地缓存",
                awaitCondition { (0..15).all(cache::isBlockLocallyCached) },
            )
            assertEquals("连续缺失区间应由单条流式连接交付", 1, dataStreams.get())

            val callsBeforeForwardHit = rangeCalls.get()
            val forwardPos = 2L * 1024 * 1024
            assertArrayEquals(
                sample.copyOfRange(forwardPos.toInt(), forwardPos.toInt() + 64 * 1024),
                cache.readRange(forwardPos, 64 * 1024),
            )
            assertEquals(callsBeforeForwardHit, rangeCalls.get())

            // 远跳至 8 MiB（块 32）：跳过块 16..31，后台应仅预读块 32..47，绝不回补跳过历史。
            val farPos = 8L * 1024 * 1024
            assertArrayEquals(
                sample.copyOfRange(farPos.toInt(), farPos.toInt() + 4096),
                readFullyAt(cache, farPos, 4096),
            )
            assertTrue(
                "远跳后前向窗口块 32..47 应完成本地缓存",
                awaitCondition { (32..47).all(cache::isBlockLocallyCached) },
            )
            for (skippedBlock in 16..31) {
                assertFalse("跳过的历史块 $skippedBlock 绝不能被后台补读", cache.isBlockLocallyCached(skippedBlock))
            }

            // 首次回退至从未读取的块 28：按需联网拉取，并计入 remoteMisses。
            val statsBeforeBackfill = cache.snapshotStats()
            val backOffset = 28L * blockSize
            assertArrayEquals(
                sample.copyOfRange(backOffset.toInt(), backOffset.toInt() + 16 * 1024),
                cache.readRange(backOffset, 16 * 1024),
            )
            assertTrue(cache.snapshotStats().remoteMisses > statsBeforeBackfill.remoteMisses)

            // 再次回到块 28：直接零回源命中本地缓存。
            val callsAfterFirstBack = rangeCalls.get()
            assertArrayEquals(
                sample.copyOfRange(backOffset.toInt(), backOffset.toInt() + 16 * 1024),
                cache.readRange(backOffset, 16 * 1024),
            )
            assertEquals(callsAfterFirstBack, rangeCalls.get())
            assertTrue(closedStreams.get() >= 1)
        }
    }

    /** 模拟底层无法靠线程中断解除的网络读取，在测试主动放行前，读取和关闭都保持阻塞。 */
    private class StalledStream : InputStream() {
        val enteredRead = CountDownLatch(1)
        val closingThread = CompletableFuture<Thread>()
        val release = CompletableFuture<Unit>()

        override fun read(): Int {
            enteredRead.countDown()
            release.join()
            return -1
        }

        override fun close() {
            closingThread.complete(Thread.currentThread())
            release.join()
        }
    }

    private fun withBlockedPrefetch(action: (SegmentedRemoteStreamCache, ByteArray) -> Unit) {
        val sample = buildFixture(10 * 1024 * 1024)
        val stream = StalledStream()
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream = stream

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray = sample.copyOfRange(byteOffset.toInt(), byteOffset.toInt() + count)
            }
        SegmentedRemoteStreamCache(
            upstream = upstream,
            cacheDirectory = null,
            maxMemoryBytes = 8L * 1024 * 1024,
            maxDiskBytes = 0L,
            prefetchAheadBytes = 4L * 1024 * 1024,
        ).use { cache ->
            val pool = Executors.newSingleThreadExecutor()
            try {
                // 先预热首块，避免前台未命中与启动预读争用同一块。
                cache.readRange(0L, 4096)
                cache.openAt(0L).use { it.read(ByteArray(4096)) }
                assertTrue("后台预读应进入阻塞读取", stream.enteredRead.await(5, TimeUnit.SECONDS))
                assertFalse(stream.closingThread.isDone)
                val caller =
                    pool.submit(
                        Callable {
                            action(cache, sample)
                            Thread.currentThread()
                        },
                    )
                val closer = stream.closingThread.get(5, TimeUnit.SECONDS)
                assertNotSame("调用方必须在关闭完成前返回，且不能同步关闭预读流", caller.get(5, TimeUnit.SECONDS), closer)
            } finally {
                stream.release.complete(Unit)
                pool.shutdownNow()
            }
        }
    }

    /** 后台预读阻塞在慢速网络读取中时，前台未命中应主动关闭预读流让路，并在关闭完成前返回正确字节。 */
    @Test fun streamingPrefetch_yieldsImmediatelyWhenForegroundMissOccurs() {
        withBlockedPrefetch { cache, sample ->
            val farOffset = 8 * 1024 * 1024
            val expected = sample.copyOfRange(farOffset, farOffset + 4096)
            assertArrayEquals(expected, cache.readRange(farOffset.toLong(), 4096))
        }
    }

    /** 四个线程同时请求落入同一未缓存块的交叠区间，验证单飞合并且在途等待计入 inFlightWaits 而非本地命中。 */
    @Test fun concurrentReadersOnSameBlock_coalesceAndTrackInFlightSeparateFromLocalHits() {
        val sample = buildFixture(8 * 1024 * 1024)
        val blockIndex = 10
        val blockStart = blockIndex.toLong() * SegmentedRemoteStreamCache.BLOCK_BYTES
        val callsForTargetBlock = AtomicInteger()
        val enteredFetch = CountDownLatch(1)
        val releaseFetch = CountDownLatch(1)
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
                        enteredFetch.countDown()
                        assertTrue("测试未放行回源读取", releaseFetch.await(15, TimeUnit.SECONDS))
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
                val futures =
                    (0 until 4).map { idx ->
                        pool.submit(
                            Callable {
                                val offset = blockStart + idx * 4096L
                                barrier.await(5, TimeUnit.SECONDS)
                                val actual = cache.readRange(offset, 16 * 1024)
                                assertArrayEquals(sample.copyOfRange(offset.toInt(), offset.toInt() + 16 * 1024), actual)
                            },
                        )
                    }
                assertTrue(enteredFetch.await(3, TimeUnit.SECONDS))
                // 仍在网络传输中的块不得判定为已本地驻留。
                assertFalse(cache.isBlockLocallyCached(blockIndex))
                // 等其他并发线程进入 inFlight 等待
                assertTrue(awaitCondition { cache.snapshotStats().inFlightWaits >= 3L })
                releaseFetch.countDown()
                futures.forEach { it.get(5, TimeUnit.SECONDS) }

                assertEquals(1, callsForTargetBlock.get())
                val stats = cache.snapshotStats()
                assertEquals(1L, stats.remoteMisses)
                assertEquals(3L, stats.inFlightWaits)
                assertEquals(0L, stats.ramHits)
                assertTrue(cache.isBlockLocallyCached(blockIndex))

                // 完成后再次读取应计入 ramHits。
                cache.readRange(blockStart, 4096)
                assertEquals(1L, cache.snapshotStats().ramHits)
            } finally {
                releaseFetch.countDown()
                pool.shutdownNow()
            }
        }
    }

    /** 令热内存异步落盘至匿名磁盘槽位池，验证磁盘命中零远端请求、高水位记录准确且目录零残留文件。 */
    @Test fun asyncDiskSpillAndDiskHit_preserveDataTrackPeakAndLeaveNoOrphanFiles() {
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
            maxMemoryBytes = 4L * 1024 * 1024, // 16 块
            maxDiskBytes = 2L * 1024 * 1024, // 8 槽
            prefetchAheadBytes = 0L,
        ).use { cache ->
            // 读取非首尾常驻的 20 个连续块（块 8..27），较早的块 8..11 异步落入匿名磁盘槽位池。
            for (block in 8..27) {
                val offset = block.toLong() * blockSize
                val data = cache.readRange(offset, 8192)
                assertArrayEquals(sample.copyOfRange(offset.toInt(), offset.toInt() + 8192), data)
            }
            // 分配槽位时就会更新峰值，只有待写内存也清空后才能验证磁盘读取。
            awaitFourCompletedSpills(cache)
            assertEquals("匿名临时缓存文件打开后应立即 unlink 不在目录留痕", 0, checkNotNull(cacheDir.listFiles()).size)

            val callsAfterFill = calls.get()
            val hitsBeforeRead = cache.snapshotStats().diskHits
            val spilledOffset = 8L * blockSize
            assertArrayEquals(
                sample.copyOfRange(spilledOffset.toInt(), spilledOffset.toInt() + blockSize),
                cache.readRange(spilledOffset, blockSize),
            )
            assertEquals("命中二级磁盘槽位不应触发新的远端请求", callsAfterFill, calls.get())
            val stats = cache.snapshotStats()
            assertEquals(hitsBeforeRead + 1L, stats.diskHits)
            assertTrue("磁盘槽位峰值应至少为 4", stats.peakUsedDiskSlots >= 4)
            assertTrue("逻辑磁盘峰值应与槽位峰值一致", stats.peakLogicalDiskBytes >= 4L * blockSize)
        }
    }

    private fun awaitFourCompletedSpills(cache: SegmentedRemoteStreamCache) {
        assertTrue(
            "4 个槽位应完成写盘，内存只剩 16 个热缓存块",
            awaitCondition {
                val stats = cache.snapshotStats()
                stats.activeDiskSlots == 4 && stats.cachedRamBlocks == 16
            },
        )
    }

    /** 磁盘槽位已满时，新溢出的块应依次复用窗口外最远的历史块槽位，较近的历史块保留。 */
    @Test fun diskEviction_reusesFarthestSlotsOutsideWindowFirst() {
        val totalBlocks = 40 // 10 MiB
        val sample = buildFixture(totalBlocks * SegmentedRemoteStreamCache.BLOCK_BYTES)
        val blockSize = SegmentedRemoteStreamCache.BLOCK_BYTES
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream =
                    sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt())

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray = sample.copyOfRange(byteOffset.toInt(), byteOffset.toInt() + count)
            }

        val cacheDir = temp.newFolder("evict-order")
        SegmentedRemoteStreamCache(
            upstream = upstream,
            cacheDirectory = cacheDir,
            maxMemoryBytes = 4L * 1024 * 1024, // 16 块热内存
            maxDiskBytes = 1L * 1024 * 1024, // 4 槽磁盘
            prefetchAheadBytes = 0L,
        ).use { cache ->
            // 绑定线性索引：40 块对应 40 分钟（1 块/分钟），双侧 5 分钟窗口覆盖 [anchor-5, anchor+5]。
            val mapper =
                object : SeekPositionMapper {
                    override val isSeekable: Boolean = true
                    override val durationUs: Long = totalBlocks.toLong() * 60_000_000L

                    override fun bytePositionAt(timeUs: Long): Long =
                        ((timeUs.coerceIn(0L, durationUs) / 60_000_000L) * blockSize.toLong())
                            .coerceAtMost(sample.size.toLong() - 1L)
                }
            assertTrue(cache.updateSeekIndex(mapper))
            // 将权威锚点设在第 20 分钟（块 20），窗口约 [15, 25]。
            cache.updatePlaybackPosition(20L * 60_000L)

            // 依次读取块 8..27（共 20 块），热内存只容纳 16 块，最早读取的块 8..11（窗口外）溢出到 4 个磁盘槽。
            for (b in 8..27) {
                cache.readRange(b.toLong() * blockSize, 4096)
            }
            awaitFourCompletedSpills(cache)

            // 再读取块 28、29，热内存依次淘汰块 12、13 入盘，应先后复用最远的块 8、9 的槽位。
            cache.readRange(28L * blockSize, 4096)
            cache.readRange(29L * blockSize, 4096)
            awaitFourCompletedSpills(cache)
            assertFalse(cache.isBlockLocallyCached(8))
            assertFalse(cache.isBlockLocallyCached(9))
            assertTrue((10..13).all(cache::isBlockLocallyCached))

            val before = cache.snapshotStats()
            val restored = cache.readRange(12L * blockSize, 2 * blockSize)
            assertArrayEquals(sample.copyOfRange(12 * blockSize, 14 * blockSize), restored)
            val after = cache.snapshotStats()
            assertEquals(before.diskHits + 2, after.diskHits)
            assertEquals(before.remoteMisses, after.remoteMisses)
            assertTrue("磁盘槽位峰值绝不超过预算上限 4", after.peakUsedDiskSlots <= 4)
        }
    }

    /** 验证 cachedTimeRangesAfter 仅返回当前播放进度之后的已缓存时间区间，忽略历史缓存并正确合并播放器缓冲终点。 */
    @Test fun cachedTimeRangesAfter_onlyReportsCachedSegmentsAfterCurrentPosition() {
        val totalBlocks = 40 // 10 MiB，按线性索引映射为 40 分钟（1 块/分钟）
        val blockSize = SegmentedRemoteStreamCache.BLOCK_BYTES
        val sample = buildFixture(totalBlocks * blockSize)
        val durationMs = totalBlocks.toLong() * 60_000L
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream =
                    sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt())

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray = sample.copyOfRange(byteOffset.toInt(), byteOffset.toInt() + count)
            }
        SegmentedRemoteStreamCache(
            upstream = upstream,
            cacheDirectory = null,
            maxMemoryBytes = 16L * 1024 * 1024,
            maxDiskBytes = 0L,
            prefetchAheadBytes = 0L,
        ).use { cache ->
            val mapper =
                object : SeekPositionMapper {
                    override val isSeekable: Boolean = true
                    override val durationUs: Long = durationMs * 1_000L

                    override fun bytePositionAt(timeUs: Long): Long =
                        ((timeUs.coerceIn(0L, durationUs) / 60_000_000L) * blockSize.toLong())
                            .coerceAtMost(sample.size.toLong() - 1L)
                }
            assertTrue(cache.updateSeekIndex(mapper))

            // 缓存历史块 8..11、当前播放位置（第 15 分钟）之后的近处块 15..18，以及远处不连续块 24..26。
            for (b in listOf(8, 9, 10, 11, 15, 16, 17, 18, 24, 25, 26)) {
                cache.readRange(b.toLong() * blockSize, 4096)
            }

            val currentPosMs = 15L * 60_000L
            val cachedOnly = cache.cachedTimeRangesAfter(currentPosMs, durationMs)
            assertEquals(currentPosMs..19L * 60_000L, cachedOnly.first())
            val ranges =
                cache.cachedTimeRangesAfter(
                    positionMs = currentPosMs,
                    durationMs = durationMs,
                    exoBufferedPositionMs = 20L * 60_000L,
                )
            // Exo 缓冲将近处的 15:00..19:00 延伸到 20:00，历史块 8..11 不应出现。
            // 前台未命中每次连拉 2 块，读取块 26 时会一并缓存块 27，远处区间因此是 24:00..28:00。
            assertEquals("应只有两段前向已缓存区间，实际 $ranges", 2, ranges.size)
            assertEquals(currentPosMs..20L * 60_000L, ranges[0])
            // 远处区间跨越 25:00 处的细粗采样分界，28:00 恰好落在粗采样桶边界上。
            assertEquals(24L * 60_000L..28L * 60_000L, ranges[1])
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
                        assertTrue("测试未放行在途读取", releaseStall.await(15, TimeUnit.SECONDS))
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
            assertThrows(AuthenticationRequired::class.java) {
                cache.readRange(0L, 4096)
            }
            shouldFailAuth.set(false)
            assertArrayEquals(sample.copyOfRange(0, 4096), cache.readRange(0L, 4096))

            stallReads.set(true)
            val targetOffset = 3L * SegmentedRemoteStreamCache.BLOCK_BYTES
            val pool = Executors.newFixedThreadPool(2)
            try {
                val first = pool.submit(Callable { assertThrows(IOException::class.java) { cache.readRange(targetOffset, 4096) } })
                assertTrue(enteredStall.await(5, TimeUnit.SECONDS))
                val waitsBefore = cache.snapshotStats().inFlightWaits
                val second =
                    pool.submit(
                        Callable {
                            assertThrows(IOException::class.java) { cache.readRange(targetOffset + 1024, 4096) }
                        },
                    )
                assertTrue(
                    "第二次读取应等待同一在途块",
                    awaitCondition(timeoutSec = 5L) { cache.snapshotStats().inFlightWaits == waitsBefore + 1 },
                )
                assertFalse("并发等待者在取消前不应提前结束", second.isDone)
                cache.cancelActiveReads()
                second.get(5, TimeUnit.SECONDS)
                releaseStall.countDown()
                first.get(5, TimeUnit.SECONDS)
            } finally {
                releaseStall.countDown()
                pool.shutdownNow()
            }
        }
    }

    /** 分别让远跳和取消打断正在阻塞的预读，验证两种操作都能在后台关闭完成前返回。 */
    @Test fun farJumpAndCancel_closeBlockedPrefetchStreamOffCallerThread() {
        withBlockedPrefetch { cache, _ ->
            // 40 分钟对应 40 块，定位到第 30 分钟会跳出初始的 16 块窗口。
            cache.updateDurationMs(40L * 60_000L)
            cache.updatePlaybackPosition(30L * 60_000L, isSeekTarget = true)
        }
        withBlockedPrefetch { cache, _ -> cache.cancelActiveReads() }
    }

    /**
     * 缺少可靠索引时，锚点只跟随主播放器上报的读取位置；显式定位后旧游标失效，按时间估算锚点，
     * 主播放器在新位置重新打开后恢复跟随游标，而从远处跳到文件尾部的索引探测不会移动锚点。
     */
    @Test fun withoutSeekIndex_anchorFollowsPrimaryCursorAndSeekTarget() {
        val mib = 1024L * 1024L
        val blockSize = SegmentedRemoteStreamCache.BLOCK_BYTES.toLong()
        val totalBytes = 100L * mib
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = totalBytes
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream = throw IOException("测试不应读取远端")

                override fun readRange(
                    byteOffset: Long,
                    count: Int,
                ): ByteArray = throw IOException("测试不应读取远端")
            }
        var nowNs = 1_000_000_000L
        SegmentedRemoteStreamCache(
            upstream = upstream,
            cacheDirectory = null,
            maxMemoryBytes = 16L * 1024 * 1024,
            maxDiskBytes = 0L,
            prefetchAheadBytes = 0L,
            nanoTime = { nowNs },
        ).use { cache ->
            cache.updateDurationMs(100L * 60_000L) // 平均 1 MiB/分钟

            cache.reportPrimaryRead(10L * mib, opened = true)
            cache.updatePlaybackPosition(9L * 60_000L)
            assertEquals((10L * mib / blockSize).toInt(), cache.currentWindowSnapshot().anchorBlock)

            // 定位到第 60 分钟：旧游标失效，按时长线性估算到 60 MiB。
            nowNs += 100_000_000L
            cache.updatePlaybackPosition(60L * 60_000L, isSeekTarget = true)
            assertEquals((60L * mib / blockSize).toInt(), cache.currentWindowSnapshot().anchorBlock)
            nowNs += 500_000_000L
            cache.updatePlaybackPosition(60L * 60_000L)
            assertEquals("主播放器重新打开前不应退回旧游标", (60L * mib / blockSize).toInt(), cache.currentWindowSnapshot().anchorBlock)

            // 主播放器在新位置重新打开后，锚点恢复跟随真实读取位置。
            cache.reportPrimaryRead(61L * mib, opened = true)
            cache.updatePlaybackPosition(60L * 60_000L + 1_000L)
            assertEquals((61L * mib / blockSize).toInt(), cache.currentWindowSnapshot().anchorBlock)

            // 从远处跳到文件尾部常驻区的读取视为索引探测，不移动锚点。
            cache.reportPrimaryRead(totalBytes - 1_000L, opened = true)
            cache.updatePlaybackPosition(60L * 60_000L + 2_000L)
            assertEquals((61L * mib / blockSize).toInt(), cache.currentWindowSnapshot().anchorBlock)
        }
    }
}
