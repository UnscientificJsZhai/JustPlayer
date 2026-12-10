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
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 验证分块双层缓存的首尾常驻、流式可中断预读、不补读跳过历史、单飞合并、异步落盘有序淘汰与统计口径。 */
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
        }
    }

    /** 验证流式预读在单条 openAt 连接内连续推进整个前向窗口，远跳时立即中断旧流转向新锚点且绝不回补跳过的历史。 */
    @Test fun streamingPrefetch_usesSingleConnectionRedirectsOnFarJumpAndNeverBackfillsSkippedHistory() {
        val sample = buildFixture(12 * 1024 * 1024) // 48 块
        val blockSize = SegmentedRemoteStreamCache.BLOCK_BYTES
        val openAtCount = AtomicInteger()
        val closedStreams = AtomicInteger()
        val rangeCalls = AtomicInteger()
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream {
                    openAtCount.incrementAndGet()
                    val base = sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt())
                    return object : FilterInputStream(base) {
                        private val closedOnce = AtomicBoolean(false)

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

            // 初始窗口块 0..15 应通过流式预读全部驻留本地，且仅使用 1 条连续 openAt 流。
            assertTrue(
                "初始前向窗口块 0..15 应完成本地缓存",
                awaitCondition { (0..15).all(cache::isBlockLocallyCached) },
            )
            assertEquals("连续缺失区间应复用单条流式 openAt 连接", 1, openAtCount.get())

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

    /** 慢速流式预读进行期间发生前台远跳未命中时，后台预读流应在单块边界或立即关闭让路。 */
    @Test fun streamingPrefetch_yieldsImmediatelyWhenForegroundMissOccurs() {
        val sample = buildFixture(10 * 1024 * 1024)
        val enteredPrefetch = CountDownLatch(1)
        val prefetchStreamClosed = CountDownLatch(1)
        val upstream =
            object : RandomAccessRemoteStream {
                override val totalLengthBytes = sample.size.toLong()
                override val isExactSeekSupported = true

                override fun openAt(byteOffset: Long): InputStream {
                    val base = sample.inputStream(byteOffset.toInt(), sample.size - byteOffset.toInt())
                    return object : FilterInputStream(base) {
                        override fun read(
                            b: ByteArray,
                            off: Int,
                            len: Int,
                        ): Int {
                            enteredPrefetch.countDown()
                            try {
                                Thread.sleep(150L)
                            } catch (_: InterruptedException) {
                                throw IOException("预读流已中断")
                            }
                            return super.read(b, off, len)
                        }

                        override fun close() {
                            prefetchStreamClosed.countDown()
                            super.close()
                        }
                    }
                }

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
            deferInitialZeroPrefetch = false,
        ).use { cache ->
            // 触发从 0 开始的慢速流式预读
            cache.openAt(0L).use { it.read(ByteArray(4096)) }
            assertTrue("应进入后台流式预读", enteredPrefetch.await(3, TimeUnit.SECONDS))

            // 发起前台远跳读取，后台预读流应立即被关闭让路。
            val farOffset = 8L * 1024 * 1024
            assertArrayEquals(
                sample.copyOfRange(farOffset.toInt(), farOffset.toInt() + 4096),
                cache.readRange(farOffset, 4096),
            )
            assertTrue("前台未命中时应立即关闭后台预读流让路", prefetchStreamClosed.await(3, TimeUnit.SECONDS))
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
                        releaseFetch.await(5, TimeUnit.SECONDS)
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
            // 等待后台写盘线程完成落盘
            assertTrue(awaitCondition { cache.snapshotStats().peakUsedDiskSlots >= 4 })
            assertEquals("匿名临时缓存文件打开后应立即 unlink 不在目录留痕", 0, cacheDir.listFiles()?.size ?: 0)

            val callsAfterFill = calls.get()
            val spilledOffset = 8L * blockSize
            assertArrayEquals(
                sample.copyOfRange(spilledOffset.toInt(), spilledOffset.toInt() + blockSize),
                cache.readRange(spilledOffset, blockSize),
            )
            assertEquals("命中二级磁盘槽位不应触发新的远端请求", callsAfterFill, calls.get())
            val stats = cache.snapshotStats()
            assertTrue("磁盘槽位峰值应至少为 4", stats.peakUsedDiskSlots >= 4)
            assertTrue("逻辑磁盘峰值应与槽位峰值一致", stats.peakLogicalDiskBytes >= 4L * blockSize)
        }
    }

    /** 满槽淘汰时应按「窗口外 → 后向最远端」顺序复用槽位，保护当前锚点前方的近处已读块。 */
    @Test fun diskEviction_evictsOutsideWindowThenFarthestBackwardAndProtectsNearForward() {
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

            // 依次读取块 8..27（共 20 块），使块 8、9、10、11（窗口外）先溢出到 4 个磁盘槽。
            for (b in 8..27) {
                cache.readRange(b.toLong() * blockSize, 4096)
            }
            assertTrue(awaitCondition { cache.snapshotStats().activeDiskSlots == 4 })
            // 等待 4 个槽都完成异步写盘变为可淘汰态
            Thread.sleep(80L)

            // 再读取块 28、29，触发热内存淘汰块 12、13 进入磁盘，应优先淘汰窗口外最远的块 8、9。
            cache.readRange(28L * blockSize, 4096)
            cache.readRange(29L * blockSize, 4096)
            assertTrue(
                "窗口外最远的块 8 应优先被淘汰复用",
                awaitCondition { !cache.isBlockLocallyCached(8) && cache.isBlockLocallyCached(21) },
            )
            // 前方近处块（如块 21..25）应完好保留。
            for (nearFwd in 21..25) {
                assertTrue("前方近处块 $nearFwd 应受保护保留", cache.isBlockLocallyCached(nearFwd))
            }
            assertTrue("磁盘槽位峰值绝不超过预算上限 4", cache.snapshotStats().peakUsedDiskSlots <= 4)
        }
    }

    /** 快速连续改写权威锚点并立即关闭缓存，确认无死锁、无异常泄漏且临时目录无残留文件。 */
    @Test fun rapidAnchorUpdatesAndClose_completeCleanlyWithoutDeadlockOrOrphans() {
        val sample = buildFixture(8 * 1024 * 1024)
        val cacheDir = temp.newFolder("rapid-close")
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
        val cache =
            SegmentedRemoteStreamCache(
                upstream = upstream,
                cacheDirectory = cacheDir,
                maxMemoryBytes = 4L * 1024 * 1024,
                maxDiskBytes = 2L * 1024 * 1024,
                prefetchAheadBytes = 2L * 1024 * 1024,
            )
        cache.updateDurationMs(600_000L)
        for (i in 0 until 50) {
            cache.updatePlaybackPosition((i * 10_000L) % 600_000L, isScrubbing = i % 2 == 0)
        }
        cache.close()
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)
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
            val ranges =
                cache.cachedTimeRangesAfter(
                    positionMs = currentPosMs,
                    durationMs = durationMs,
                    exoBufferedPositionMs = 16L * 60_000L,
                )
            assertTrue("应返回至少 2 段不连续的前向已缓存区间，实际 $ranges", ranges.size >= 2)
            assertTrue("所有返回区间起点必须不小于当前播放进度", ranges.all { it.first >= currentPosMs })
            assertTrue("首段应覆盖 15..19 分钟区域", ranges.first().first == currentPosMs && ranges.first().last >= 18L * 60_000L)
            assertTrue(
                "应包含远端 24..26 分钟已缓存段",
                ranges.any { it.first <= 25L * 60_000L && it.last >= 26L * 60_000L },
            )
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
            assertThrows(AuthenticationRequired::class.java) {
                cache.readRange(0L, 4096)
            }
            shouldFailAuth.set(false)
            assertArrayEquals(sample.copyOfRange(0, 4096), cache.readRange(0L, 4096))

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
                assertTrue(
                    awaitCondition(timeoutSec = 2L) {
                        !second.isDone &&
                            secondThread.get()?.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING)
                    },
                )
                assertFalse("并发等待者在取消前不应提前结束", second.isDone)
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
