package com.unscientificjszhai.justplayer.player.plugin

import com.unscientificjszhai.justplayer.plugin.protocol.DecodedFormatInfo
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证阶段 1.3 全局共享内存预算守卫、槽位五元组租约状态机、会话 6 态迁移、
 * 100 次交错 Flush 与迟到回调过滤、重复 EOS 去重、无进展诊断及幂等单次终止。
 */
class PluginBufferPoolAndStateMachineTest {
    /**
     * 测试场景：按低内存设备 32 MiB 硬上限连续申请共享内存预算、尝试超限分配及归还预算。
     * 触发操作：调用 [PluginMemoryBudgetGuard.tryReserve] 与 [PluginMemoryBudgetGuard.release]。
     * 预期结果：累计不超过上限时成功，超限或非正数申请拒绝且不影响既有预留值，归还后可重新分配。
     */
    @Test
    fun memoryBudgetGuard_enforcesHardCapAndReleasesAccurately() {
        val guard = PluginMemoryBudgetGuard(maxTotalBytes = PluginMemoryBudgetGuard.LOW_RAM_HOST_BUDGET_BYTES)
        assertTrue(guard.tryReserve(20L * 1024L * 1024L))
        assertFalse(guard.tryReserve(16L * 1024L * 1024L))
        assertFalse(guard.tryReserve(0L))
        assertFalse(guard.tryReserve(-100L))
        assertEquals(20L * 1024L * 1024L, guard.currentReservedBytes)

        guard.release(20L * 1024L * 1024L)
        assertEquals(0L, guard.currentReservedBytes)
        assertTrue(guard.tryReserve(32L * 1024L * 1024L))
    }

    /**
     * 测试场景：验证 [PluginMemoryBudgetGuard] 对音频连续播放、视频连续播放及其他（如暂停逐帧）分类预留字节的精确记账、
     * 可回收额度夹紧与 64 位防溢出边界，以及 [PluginSharedBufferPool.allocateVideoDefault] 创建失败时的分类回滚。
     * 触发操作：在预算守卫上分别预留三类预算，校验 `canReserve(bytes, reclaimableBytes)` 在负数、超大值与正常可回收值下的行为，
     * 并归还所有分类预留后检查归零。
     * 预期结果：三类账目互不串账；`reclaimableBytes` 严格夹紧在 `0L..currentReservedBytes` 且绝不发生 64 位溢出；
     * 归还与失败回滚后总预留及音频/视频播放分类字节数均精确归零。
     */
    @Test
    fun memoryBudgetGuard_tracksPlaybackCategoriesAndClampsReclaimableSafely() {
        val guard = PluginMemoryBudgetGuard(maxTotalBytes = PluginMemoryBudgetGuard.LOW_RAM_HOST_BUDGET_BYTES)
        val audioBytes = 3L * 1024L * 1024L
        val videoBytes = 20L * 1024L * 1024L
        val otherBytes = 7L * 1024L * 1024L

        assertTrue(guard.tryReserve(audioBytes, PluginMemoryPoolCategory.AUDIO_PLAYBACK))
        assertTrue(guard.tryReserve(videoBytes, PluginMemoryPoolCategory.VIDEO_PLAYBACK))
        assertTrue(guard.tryReserve(otherBytes, PluginMemoryPoolCategory.OTHER))
        assertEquals(audioBytes + videoBytes + otherBytes, guard.currentReservedBytes)
        assertEquals(audioBytes, guard.reservedAudioPlaybackBytes)
        assertEquals(videoBytes, guard.reservedVideoPlaybackBytes)

        // 剩余仅 2 MiB：单参 canReserve 拒绝 3 MiB 音频与 20 MiB 视频，计入各自可回收播放池后放行
        assertFalse(guard.canReserve(audioBytes))
        assertTrue(guard.canReserve(audioBytes, reclaimableBytes = guard.reservedAudioPlaybackBytes))
        assertFalse(guard.canReserve(videoBytes))
        assertTrue(guard.canReserve(videoBytes, reclaimableBytes = guard.reservedVideoPlaybackBytes))
        // 即使 reclaimableBytes 为负数或 Long.MAX_VALUE，也不得破坏上限或发生 64 位溢出
        assertFalse(guard.canReserve(audioBytes, reclaimableBytes = -10L * 1024L * 1024L))
        assertTrue(guard.canReserve(PluginMemoryBudgetGuard.LOW_RAM_HOST_BUDGET_BYTES, reclaimableBytes = Long.MAX_VALUE))
        assertFalse(guard.canReserve(PluginMemoryBudgetGuard.LOW_RAM_HOST_BUDGET_BYTES + 1L, reclaimableBytes = Long.MAX_VALUE))

        // 64 位极限上限不溢出
        val hugeGuard = PluginMemoryBudgetGuard(maxTotalBytes = Long.MAX_VALUE)
        assertTrue(hugeGuard.tryReserve(1_000L, PluginMemoryPoolCategory.VIDEO_PLAYBACK))
        assertTrue(hugeGuard.canReserve(Long.MAX_VALUE, reclaimableBytes = Long.MAX_VALUE))

        // 全部归还后分类与总账精确归零
        guard.release(audioBytes, PluginMemoryPoolCategory.AUDIO_PLAYBACK)
        guard.release(videoBytes, PluginMemoryPoolCategory.VIDEO_PLAYBACK)
        guard.release(otherBytes, PluginMemoryPoolCategory.OTHER)
        assertEquals(0L, guard.currentReservedBytes)
        assertEquals(0L, guard.reservedAudioPlaybackBytes)
        assertEquals(0L, guard.reservedVideoPlaybackBytes)

        // JVM 环境下 SharedMemory.create 抛异常时 allocateVideoDefault 必须干净回滚视频播放分类预留
        assertNull(
            PluginSharedBufferPool.allocateVideoDefault(
                sessionToken = "tok_jvm_rollback",
                width = 640,
                height = 360,
                bitDepth = 8,
                budgetGuard = guard,
                isPlaybackPool = true,
            ),
        )
        assertEquals(0L, guard.currentReservedBytes)
        assertEquals(0L, guard.reservedVideoPlaybackBytes)
    }

    /**
     * 测试场景：验证槽位租约五元组校验、拒绝重复释放与错代释放，以及 Flush 后需等待本地消费者归还旧租约再复用槽位。
     * 触发操作：驱动 [SlotLeasePoolTracker] 完成获取、就绪、Flush 推进、远端确认与旧租约归还。
     * 预期结果：伪造序号与重复释放返回假；`completeFlush` 后仍在 `READING` 的旧槽保持锁定，直至本地归还后才可重新分配。
     */
    @Test
    fun slotLeasePoolTracker_enforcesTupleLeaseAndWaitsForLocalReturnAfterFlush() {
        val outTracker = SlotLeasePoolTracker("tok-1", poolId = 2, slotCount = 2, slotSizeBytes = 4096)

        val lease0 = checkNotNull(outTracker.registerRemoteReadyForRead(slotIndex = 0, generation = 1L, leaseSeq = 10L))
        // 同槽未释放不得重复登记，伪造序号归还失败
        assertNull(outTracker.registerRemoteReadyForRead(slotIndex = 0, generation = 1L, leaseSeq = 11L))
        assertFalse(outTracker.release(lease0.copy(leaseSeq = 999L)))

        // 发起 Flush(2) 并收到远端确认，但 slot 0 仍在本地 READING 未归还 -> 不可复用 slot 0，但 slot 1 可用
        outTracker.beginFlush(2L)
        assertTrue(outTracker.completeFlush(2L))
        assertNull(outTracker.registerRemoteReadyForRead(slotIndex = 0, generation = 2L, leaseSeq = 20L))
        val lease1 = checkNotNull(outTracker.registerRemoteReadyForRead(slotIndex = 1, generation = 2L, leaseSeq = 21L))

        // 本地归还旧租约 lease0 后，slot 0 恢复空闲可供新代次使用；重复归还 lease0 返回假
        assertTrue(outTracker.release(lease0))
        assertFalse(outTracker.release(lease0))
        assertNotNull(outTracker.registerRemoteReadyForRead(slotIndex = 0, generation = 2L, leaseSeq = 22L))
        assertTrue(outTracker.release(lease1))

        outTracker.discard()
        assertTrue(outTracker.isDiscarded)
        assertNull(outTracker.registerRemoteReadyForRead(slotIndex = 1, generation = 2L, leaseSeq = 23L))
    }

    /**
     * 测试场景：在会话状态机上连续执行 100 次 Flush 并交错注入旧代次输出、越界偏移、异令牌回调、重复 EOS 与单次终止。
     * 触发操作：驱动 [PluginSessionStateMachine] 完成配置、运行、100 轮 Flush、排空、无进展诊断及重复 `terminateOnce`。
     * 预期结果：100 轮 Flush 中旧代与越界回调全部被拦截（0 污染）；EOS 单代次仅发射一次；准确区分无输入/暂停/满槽背压/超时；终止回调仅触发 1 次。
     */
    @Test
    fun sessionStateMachine_handles100InterleavedFlushesDeduplicatesEosAndTerminatesOnce() {
        val inTracker = SlotLeasePoolTracker("tok-s", poolId = 1, slotCount = 4, slotSizeBytes = 4096)
        val outTracker = SlotLeasePoolTracker("tok-s", poolId = 2, slotCount = 2, slotSizeBytes = 4096)
        var nowMs = 5_000L
        val terminations = mutableListOf<String>()
        val sm =
            PluginSessionStateMachine(
                sessionToken = "tok-s",
                inputTracker = inTracker,
                outputTracker = outTracker,
                stallTimeoutMs = 2_000L,
                clockMs = { nowMs },
                onTerminated = terminations::add,
            )

        assertEquals(PluginSessionState.NEW, sm.currentState)
        assertTrue(sm.markConfigured())
        assertEquals(PluginSessionState.CONFIGURED, sm.currentState)
        assertTrue(sm.markRunning())
        assertEquals(PluginSessionState.RUNNING, sm.currentState)

        // 验证初始代次 1 无需额外 Flush 即可直接获取输入槽与接收输出
        val initialInLease = checkNotNull(sm.tryAcquireInputLease())
        assertEquals(1L, initialInLease.generation)
        assertTrue(sm.markInputSubmitted(initialInLease))
        assertTrue(
            sm.handleInputConsumed(
                callbackToken = "tok-s",
                poolId = initialInLease.poolId,
                slotIndex = initialInLease.slotIndex,
                generation = initialInLease.generation,
                leaseSeq = initialInLease.leaseSeq,
            ),
        )

        // 100 次交错 Flush + 迟到旧代回调 + 越界/异令牌攻击
        for (round in 1..100) {
            val nextGen = sm.beginFlush()
            assertEquals(1L + round, nextGen)
            // 故意注入旧代次迟到回调与异令牌回调
            val staleDesc =
                OutputBufferDescriptor(
                    poolId = 2,
                    slotIndex = 0,
                    offsetBytes = 0,
                    lengthBytes = 128,
                    ptsUs = 100L,
                    flags = 0,
                    generation = nextGen - 1L,
                    leaseSeq = round.toLong(),
                )
            assertNull(sm.handleOutputReady("tok-s", staleDesc))
            assertNull(sm.handleOutputReady("wrong-token", staleDesc.copy(generation = nextGen)))
            // 确认 Flush 完成
            assertNotNull(sm.handleFlushCompleted("tok-s", nextGen))
            // 故意注入越界输出长度（超过单槽 4096）
            assertNull(
                sm.handleOutputReady(
                    "tok-s",
                    staleDesc.copy(generation = nextGen, lengthBytes = 8192),
                ),
            )
            // 正常新代次输出通过并归还
            val okEvent =
                checkNotNull(
                    sm.handleOutputReady(
                        "tok-s",
                        staleDesc.copy(generation = nextGen, leaseSeq = round * 10L),
                    ),
                )
            assertTrue(sm.releaseOutputLease(okEvent.lease))
        }
        assertTrue(sm.staleCallbacksDropped >= 200L)
        assertTrue(sm.invalidDescriptorsRejected >= 100L)

        // 验证无进展诊断精确区分：无输入 / 暂停 / 消费端背压 / 真实无进展超时
        assertEquals(PluginProgressDiagnosis.NO_PENDING_INPUT, sm.diagnoseProgress())
        val inLease = checkNotNull(sm.tryAcquireInputLease())
        assertTrue(sm.markInputSubmitted(inLease))
        assertEquals(PluginProgressDiagnosis.ACTIVE, sm.diagnoseProgress())

        sm.setPaused(true)
        nowMs += 10_000L
        assertEquals(PluginProgressDiagnosis.PAUSED, sm.diagnoseProgress())
        sm.setPaused(false)

        // 占满全部 2 个输出槽 -> 判定为主动背压而非挂起超时
        val activeGen = sm.activeGeneration
        val out0 =
            checkNotNull(
                sm.handleOutputReady(
                    "tok-s",
                    OutputBufferDescriptor(2, 0, 0, 64, 1_000L, 0, activeGen, 9001L),
                ),
            )
        val out1 =
            checkNotNull(
                sm.handleOutputReady(
                    "tok-s",
                    OutputBufferDescriptor(2, 1, 4096, 64, 2_000L, 0, activeGen, 9002L),
                ),
            )
        nowMs += 5_000L
        assertEquals(PluginProgressDiagnosis.CONSUMER_BACKPRESSURE, sm.diagnoseProgress())

        // 归还输出槽且仍存在未消费输入并推进超 2,000 ms -> 精确诊断为 STALLED_TIMEOUT
        assertTrue(sm.releaseOutputLease(out0.lease))
        assertTrue(sm.releaseOutputLease(out1.lease))
        nowMs += 2_500L
        assertEquals(PluginProgressDiagnosis.STALLED_TIMEOUT, sm.diagnoseProgress())

        // Drain + 重复 EOS 去重
        val drainGen = sm.beginDrain()
        assertEquals(activeGen, drainGen)
        assertEquals(PluginSessionState.DRAINING, sm.currentState)
        assertNotNull(sm.handleEndOfStream("tok-s", drainGen, 120L))
        assertEquals(PluginSessionState.ENDED, sm.currentState)
        assertNull("同代次第二次 EOS 必须被丢弃", sm.handleEndOfStream("tok-s", drainGen, 120L))

        // 多次终止仅触发一次回调，且 CLOSED 后迟到的同代次 FormatChanged / Error 必须被拦截计入 staleCallbacksDropped
        val droppedBeforeClose = sm.staleCallbacksDropped
        assertTrue(sm.terminateOnce("binder_died"))
        assertFalse(sm.terminateOnce("closed_by_host"))
        assertEquals(PluginSessionState.CLOSED, sm.currentState)
        assertEquals(listOf("binder_died"), terminations)
        assertTrue(inTracker.isDiscarded)
        assertTrue(outTracker.isDiscarded)
        assertNull(
            sm.handleFormatChanged(
                callbackToken = "tok-s",
                generation = drainGen,
                formatInfo = DecodedFormatInfo(mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO, sampleRateHz = 48_000, channelCount = 2),
            ),
        )
        assertNull(
            sm.handleRemoteError(
                callbackToken = "tok-s",
                generation = drainGen,
                errorCode = DecoderPluginContract.ERROR_DECODER_INTERNAL,
                message = "late_after_close",
            ),
        )
        assertEquals(droppedBeforeClose + 2L, sm.staleCallbacksDropped)
    }

    /**
     * 测试场景：分别在绑定/新建、配置创建、占满输出缓冲、Flush 等待中、排空等待中及已关闭 6 个阶段注入远端死亡或超时故障。
     * 触发操作：对每个阶段分别构建独立 [PluginSessionStateMachine] 实例并重复触发 `terminateOnce`，随后创建全新会话恢复运行。
     * 预期结果：全部 6 个阶段的每次故障均仅触发恰好 1 次终止回调、立刻废弃输入输出池租约，且新会话可立即正常工作。
     */
    @Test
    fun deathOrTimeoutAcrossAllSixStages_terminatesExactlyOnceAndAllowsCleanRecovery() {
        val stages = listOf("bind_new", "create_configured", "full_buffer", "during_flush", "during_drain", "after_close")
        for (stage in stages) {
            val inTracker = SlotLeasePoolTracker("tok_$stage", poolId = 1, slotCount = 2, slotSizeBytes = 1024)
            val outTracker = SlotLeasePoolTracker("tok_$stage", poolId = 2, slotCount = 2, slotSizeBytes = 1024)
            val terminations = mutableListOf<String>()
            val sm =
                PluginSessionStateMachine(
                    sessionToken = "tok_$stage",
                    inputTracker = inTracker,
                    outputTracker = outTracker,
                    onTerminated = terminations::add,
                )
            when (stage) {
                "bind_new" -> Unit
                "create_configured" -> assertTrue(sm.markConfigured())
                "full_buffer" -> {
                    assertTrue(sm.markConfigured())
                    assertTrue(sm.markRunning())
                    assertNotNull(sm.handleOutputReady("tok_$stage", OutputBufferDescriptor(2, 0, 0, 64, 1L, 0, 1L, 1L)))
                    assertNotNull(sm.handleOutputReady("tok_$stage", OutputBufferDescriptor(2, 1, 1024, 64, 2L, 0, 1L, 2L)))
                    assertEquals(PluginProgressDiagnosis.CONSUMER_BACKPRESSURE, sm.diagnoseProgress())
                }

                "during_flush" -> {
                    assertTrue(sm.markConfigured())
                    assertTrue(sm.markRunning())
                    assertEquals(2L, sm.beginFlush())
                }

                "during_drain" -> {
                    assertTrue(sm.markConfigured())
                    assertTrue(sm.markRunning())
                    assertEquals(1L, sm.beginDrain())
                }

                "after_close" -> {
                    assertTrue(sm.markConfigured())
                    assertTrue(sm.markRunning())
                    assertTrue(sm.terminateOnce("normal_close"))
                }
            }
            // 连续注入远端死亡与本地超时两次终止请求
            sm.terminateOnce("death_or_timeout_$stage")
            sm.terminateOnce("duplicate_cleanup_$stage")
            assertEquals("阶段 $stage 必须精确触发一次终止回调", 1, terminations.size)
            assertEquals(PluginSessionState.CLOSED, sm.currentState)
            assertTrue(inTracker.isDiscarded)
            assertTrue(outTracker.isDiscarded)
            assertNull(sm.tryAcquireInputLease())
        }

        // 故障清理后重新建立全新会话立即恢复正常
        val freshIn = SlotLeasePoolTracker("tok_recovered", poolId = 1, slotCount = 2, slotSizeBytes = 1024)
        val freshOut = SlotLeasePoolTracker("tok_recovered", poolId = 2, slotCount = 2, slotSizeBytes = 1024)
        val recovered = PluginSessionStateMachine("tok_recovered", freshIn, freshOut)
        assertTrue(recovered.markConfigured())
        assertTrue(recovered.markRunning())
        assertNotNull(recovered.tryAcquireInputLease())
    }

    /**
     * 测试场景：旧代次输出槽已登记为 `READING`（模拟在事件队列中尚未消费）时发生 Flush。
     * 触发操作：触发 [PluginSessionStateMachine.beginFlush]，归还旧代待消费输出租约并收到新代次 `handleFlushCompleted`，随后新代次复用 0 号输出槽。
     * 预期结果：旧代租约合法释放且不计为非法描述符，新代次 0 号槽位 `handleOutputReady` 正常接纳且 `invalidDescriptorRejections` 保持为 0。
     */
    @Test
    fun flush_releasesQueuedReadingLeasesSoNextGenerationReusesSlotZeroWithoutFalseRejection() {
        val inTracker = SlotLeasePoolTracker("tok_seek", poolId = 1, slotCount = 4, slotSizeBytes = 1024)
        val outTracker = SlotLeasePoolTracker("tok_seek", poolId = 2, slotCount = 4, slotSizeBytes = 1024)
        val sm = PluginSessionStateMachine("tok_seek", inTracker, outTracker)
        assertTrue(sm.markConfigured())
        assertTrue(sm.markRunning())

        val oldDesc =
            OutputBufferDescriptor(
                poolId = 2,
                slotIndex = 0,
                offsetBytes = 0,
                lengthBytes = 256,
                ptsUs = 1_000L,
                flags = 0,
                generation = 1L,
                leaseSeq = 1L,
                sampleRateHz = 48_000,
                channelCount = 2,
                pcmEncoding = DecoderPluginContract.PCM_ENCODING_S16LE,
            )
        val oldEvent = checkNotNull(sm.handleOutputReady("tok_seek", oldDesc))

        val nextGen = sm.beginFlush()
        assertEquals(2L, nextGen)
        assertTrue("Flush 丢弃旧事件时归还 READING 租约必须成功", sm.releaseOutputLease(oldEvent.lease))
        assertNotNull(sm.handleFlushCompleted("tok_seek", nextGen))

        val newDesc = oldDesc.copy(generation = nextGen, leaseSeq = 2L, ptsUs = 50_000L)
        assertNotNull("新代次复用 0 号输出槽不得误报重复占槽", sm.handleOutputReady("tok_seek", newDesc))
        assertEquals(0L, sm.invalidDescriptorsRejected)
    }

    /**
     * 测试场景：正反双向验证 [PluginSessionStateMachine.releaseOutputLease] 与输入/输出回调的非法描述符拦截红线。
     * 触发操作：在活跃会话中注入越界输出描述符、伪造输入消费序号、活跃态重复归还租约与错池/错代归还；
     * 随后在另一合法租约持有期间调用 `terminateOnce` 终止会话并废弃缓冲池，再延迟归还该租约与尚未消费的排队租约。
     * 预期结果：活跃态下全部真实越界与非法归还均严格累加 `invalidDescriptorsRejected`；
     * 会话终止并废弃缓冲池后的本地清理归还静默返回假且绝不累加 `invalidDescriptorsRejected`。
     */
    @Test
    fun releaseOutputLease_countsActiveInvalidReleaseButIgnoresPostTerminationCleanup() {
        val inTracker = SlotLeasePoolTracker("tok_guard", poolId = 1, slotCount = 2, slotSizeBytes = 1024)
        val outTracker = SlotLeasePoolTracker("tok_guard", poolId = 2, slotCount = 2, slotSizeBytes = 1024)
        val sm = PluginSessionStateMachine("tok_guard", inTracker, outTracker)
        assertTrue(sm.markConfigured())
        assertTrue(sm.markRunning())

        // 1) 正向安全红线：活跃态越界描述符、伪造输入消费与活跃态重复/伪造归还必须严格累加 invalidDescriptorsRejected
        val oobDesc = OutputBufferDescriptor(2, 0, 0, 4096, 1_000L, 0, 1L, 1L)
        assertNull(sm.handleOutputReady("tok_guard", oobDesc))
        assertEquals(1L, sm.invalidDescriptorsRejected)

        val inLease = checkNotNull(sm.tryAcquireInputLease())
        assertTrue(sm.markInputSubmitted(inLease))
        assertFalse(sm.handleInputConsumed("tok_guard", 1, inLease.slotIndex, 1L, 999_999L))
        assertEquals(2L, sm.invalidDescriptorsRejected)

        val validDesc0 = OutputBufferDescriptor(2, 0, 0, 256, 1_000L, 0, 1L, 10L)
        val event0 = checkNotNull(sm.handleOutputReady("tok_guard", validDesc0))
        // 同槽未释放重复占槽 -> 必须累加
        assertNull(sm.handleOutputReady("tok_guard", validDesc0.copy(leaseSeq = 11L)))
        assertEquals(3L, sm.invalidDescriptorsRejected)

        // 首次归还合法租约成功，随后活跃态重复归还同一租约与伪造租约 -> 必须继续累加
        assertTrue(sm.releaseOutputLease(event0.lease))
        assertEquals(3L, sm.invalidDescriptorsRejected)
        assertFalse(sm.releaseOutputLease(event0.lease))
        assertEquals(4L, sm.invalidDescriptorsRejected)
        assertFalse(sm.releaseOutputLease(event0.lease.copy(poolId = 999)))
        assertEquals(5L, sm.invalidDescriptorsRejected)

        // 2) 反向防误报：持有合法租约与队列中合法租约时并发终止会话，后续本地清理归还不得增加 invalidDescriptorsRejected
        val heldEvent = checkNotNull(sm.handleOutputReady("tok_guard", OutputBufferDescriptor(2, 0, 0, 256, 2_000L, 0, 1L, 20L)))
        val queuedEvent =
            checkNotNull(sm.handleOutputReady("tok_guard", OutputBufferDescriptor(2, 1, 1024, 256, 3_000L, 0, 1L, 21L)))
        val rejectedBeforeClose = sm.invalidDescriptorsRejected
        assertEquals(5L, rejectedBeforeClose)

        assertTrue(sm.terminateOnce("plugin_connection_closed"))
        assertFalse(sm.releaseOutputLease(queuedEvent.lease))
        assertFalse(sm.releaseOutputLease(heldEvent.lease))
        assertEquals(
            "会话终止后废弃队列或延迟释放已持有合法租约绝不能误增非法描述符计数",
            rejectedBeforeClose,
            sm.invalidDescriptorsRejected,
        )
    }
}
