package com.unscientificjszhai.justplayer.player.plugin

import android.os.SharedMemory
import android.system.ErrnoException
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.plugin.protocol.CodecCapability
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderSessionConfig
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderCallback
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderPlugin
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderSession
import com.unscientificjszhai.justplayer.plugin.protocol.InitDataSegmentCodec
import com.unscientificjszhai.justplayer.plugin.protocol.InputBufferDescriptor
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import com.unscientificjszhai.justplayer.plugin.protocol.PluginCapabilities
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeRequest
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 单组件插桩单元测试：在宿主进程内注入 Fake `IBinder` 测试替身（不涉及跨 APK 绑定），
 * 搭配真实 Android [SharedMemory] 验证 [PluginConnectionManager]、[PluginSharedBufferPool]
 * 与 [PluginDecoderSessionClient] 的协议协商、只读降权、超 8 KiB 共享初始化数据、双并发同槽排空及 100 次交错 Flush。
 */
@RunWith(AndroidJUnit4::class)
@Suppress("LargeClass") // 集中覆盖单组件 Fake IBinder 协议协商、共享池与并发禁用回归测试。
class PluginFakeBinderSessionTest {
    /**
     * 测试场景：触发 Flush 后远端插件不再回复 `onFlushCompleted` 确认。
     * 触发操作：调用 [PluginSessionStateMachine.beginFlush] 推进代次，将可控时钟推进 10 秒后调用 `diagnoseProgress()`。
     * 预期结果：宿主将超时未确认的 Flush 控制请求判定为 [PluginProgressDiagnosis.STALLED_TIMEOUT] 以便触发回退，绝不永久死等。
     */
    @Test
    fun review_flushTimeout() {
        var now = 0L
        val state =
            PluginSessionStateMachine(
                "review",
                SlotLeasePoolTracker("review", 1, 1, 8192),
                SlotLeasePoolTracker("review", 2, 1, 8192),
                stallTimeoutMs = 2000L,
                clockMs = { now },
            )
        check(state.markConfigured() && state.markRunning())
        check(state.beginFlush() == 2L)
        now += 10_000L
        assertEquals(PluginProgressDiagnosis.STALLED_TIMEOUT, state.diagnoseProgress())
    }

    /**
     * 测试场景：仅有一个输入槽，Flush 确认后宿主已提交新代压缩包给插件，随后重复收到同一代 `onFlushCompleted`。
     * 触发操作：执行 `beginFlush` -> 首次 `handleFlushCompleted` -> 提交唯一输入槽 -> 再次调用同代 `handleFlushCompleted` 并尝试再租输入槽。
     * 预期结果：重复同代 Flush 确认被忽略且绝不提前释放尚未收到消费确认的新代输入槽，`tryAcquireInputLease()` 返回空。
     */
    @Test
    fun review_duplicateFlush() {
        val input = SlotLeasePoolTracker("review", 1, 1, 8192)
        val state = PluginSessionStateMachine("review", input, SlotLeasePoolTracker("review", 2, 1, 8192))
        check(state.markConfigured() && state.markRunning())
        val gen = state.beginFlush()
        checkNotNull(state.handleFlushCompleted("review", gen))
        check(state.markInputSubmitted(checkNotNull(state.tryAcquireInputLease())))
        check(input.occupiedSlotCount() == 1)
        state.handleFlushCompleted("review", gen)
        org.junit.Assert.assertNull("插件尚未确认消费，不得复用输入槽", state.tryAcquireInputLease())
    }

    /**
     * 测试场景：使用真实共享内存池，在 Seek（Flush 推进到第 2 代）后中途分辨率扩容将输出池从 320×240 扩到 640×360。
     * 触发操作：调用 `client.flush()` 推进到第 2 代，再执行 `reconfigureOutputPool(640, 360, 8)` 并向新池提交第 2 代合法首帧描述符。
     * 预期结果：新输出池跟踪器原子继承会话第 2 代，新池首帧被正确接收（`invalidDescriptorsRejected == 0`）并可正常归还租约。
     */
    @Test
    fun review_seekThenResize() {
        val token = PluginDecoderSessionClient.nextSessionToken()
        val pool = checkNotNull(PluginSharedBufferPool.allocateVideoDefault(token, 320, 240, 8, PluginMemoryBudgetGuard()))
        val client =
            checkNotNull(
                PluginDecoderSessionClient.open(
                    FakeInProcessDecoderPlugin(true),
                    DecoderPluginContract.MEDIA_TYPE_VIDEO,
                    "video/av01",
                    DecoderPluginContract.PACKET_FORMAT_RAW,
                    pool,
                    DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES,
                    width = 320,
                    height = 240,
                    bitDepth = 8,
                ),
            )
        client.use {
            val gen = client.flush()
            check(client.pollEvent(0) is PluginSessionEvent.FlushCompleted)
            check(client.reconfigureOutputPool(width = 640, height = 360, bitDepth = 8))
            val out =
                OutputBufferDescriptor(
                    poolId = pool.outputTracker.poolId,
                    slotIndex = 0,
                    offsetBytes = 0,
                    lengthBytes = 640 * 360 * 3 / 2,
                    ptsUs = 1_000L,
                    flags = 0,
                    generation = gen,
                    leaseSeq = 1L,
                    width = 640,
                    height = 360,
                    strideY = 640,
                    strideUV = 320,
                    bitDepth = 8,
                    pixelFormat = DecoderPluginContract.PIXEL_FORMAT_YUV420P,
                    frameSeq = 1L,
                    formatVersion = 1,
                    codedWidth = 640,
                    codedHeight = 360,
                    cropWidth = 640,
                    cropHeight = 360,
                )
            val event = client.stateMachine.handleOutputReady(token, out)
            assertNotNull("新池首帧被拒，generation=$gen, invalid=${client.stateMachine.invalidDescriptorsRejected}", event)
            check(client.releaseOutput(checkNotNull(event).lease))
        }
    }

    /**
     * 测试场景：系统音频解码器出错后，引擎以带前缀的 `"audio/2"` 记账失败后端，重建后 Renderer 以裸 `Format.id="2"` 查询让位。
     * 触发操作：在 [com.unscientificjszhai.justplayer.player.engine.TrackFaultIsolator] 记录 `"audio/2"` 系统失败，
     * 随后通过 [DecoderRouter.shouldAudioRendererYield] 对裸 `Format.id="2"` 判断系统渲染器是否让位。
     * 预期结果：规范化轨道键对齐，系统音频 Renderer 准确让位给内置 FFmpeg，绝不重复选择已失败解码器。
     */
    @Test
    fun review_failedSystemRoute() {
        val isolator = com.unscientificjszhai.justplayer.player.engine.TrackFaultIsolator()
        val format =
            androidx.media3.common.Format
                .Builder()
                .setId("2")
                .setSampleMimeType("audio/flac")
                .setChannelCount(2)
                .setSampleRate(48_000)
                .build()
        val router = DecoderRouter({ emptyList() }, { AudioRoutingPolicy() }, { isolator.failedAudioBackendKeys })
        isolator.recordFailedAudioBackend("audio/2", DecoderBackendId.System)
        check(router.resolveAudioRoute(format, true, true, "audio/2").primaryBackend == DecoderBackendId.BuiltinFfmpeg)
        assertTrue("重建后系统 Renderer 应让位给 FFmpeg", router.shouldAudioRendererYield(DecoderBackendId.System, format, true, true))
    }

    /**
     * 测试场景：芯片硬件视频解码器出错后，引擎以 `"video/1"` 记账失败后端，重建后视频 Renderer 以裸 `Format.id="1"` 查询让位。
     * 触发操作：在 [com.unscientificjszhai.justplayer.player.engine.TrackFaultIsolator] 记录 `"video/1"` 芯片硬解失败，
     * 随后调用 [DecoderRouter.shouldVideoRendererYield] 对裸 `Format.id="1"` 判断硬解渲染器是否让位。
     * 预期结果：规范化轨道键对齐，硬解视频 Renderer 准确让位给内置 FFmpeg，同时不影响 `"video/2"` 另一视频轨。
     */
    @Test
    fun review_failedVideoSystemRoute() {
        val isolator = com.unscientificjszhai.justplayer.player.engine.TrackFaultIsolator()
        val formatTrack1 =
            androidx.media3.common.Format
                .Builder()
                .setId("1")
                .setSampleMimeType("video/av01")
                .setWidth(1920)
                .setHeight(1080)
                .build()
        val formatTrack2 = formatTrack1.buildUpon().setId("2").build()
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { emptyList() },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = { VideoRoutingPolicy(hardwareEnabled = true) },
                failedVideoBackendsProvider = { isolator.failedVideoBackendKeys },
            )
        isolator.recordFailedVideoBackend("video/1", DecoderBackendId.HardwareVideo)
        val route1 =
            router.resolveVideoRoute(
                format = formatTrack1,
                hardwareSupported = true,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            )
        assertEquals(DecoderBackendId.BuiltinFfmpeg, route1.primaryBackend)
        assertTrue(
            "重建后失败的硬解视频 Renderer 应对轨道 1 让位给 FFmpeg",
            router.shouldVideoRendererYield(DecoderBackendId.HardwareVideo, formatTrack1, true, true, true),
        )
        val route2 =
            router.resolveVideoRoute(
                format = formatTrack2,
                hardwareSupported = true,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            )
        assertEquals("不同视频轨道 2 不得被轨道 1 的硬解失败误伤", DecoderBackendId.HardwareVideo, route2.primaryBackend)
    }

    /**
     * 测试场景：容器未设置 `Format.id`（空 ID）或多条轨道拥有相同 `Format.id="1"` 但语言/参数/初始化数据不同时，
     * 引擎记录失败后端后重建播放器，Renderer 仅携带 `Format`（不带槽位 ID）查询让位。
     * 触发操作：分别按 [DecoderRouter.canonicalTrackId] 记录无 ID 音视频轨与同 ID 不同参数轨的系统/硬解失败，
     * 随后调用 `resolveAudioRoute` / `resolveVideoRoute` 与 `should*RendererYield`。
     * 预期结果：无 ID 失败轨道重建后准确让位给内置 FFmpeg，同媒体另一条无 ID 轨道不受误伤；
     * 同 `Format.id="1"` 的不同语言/初始化数据轨道互不误伤拉黑。
     */
    @Test
    fun review_nullFormatIdAndDuplicateFormatIdTrackFaultIsolation() {
        val isolator = com.unscientificjszhai.justplayer.player.engine.TrackFaultIsolator()
        val nullIdAudioA =
            androidx.media3.common.Format
                .Builder()
                .setSampleMimeType("audio/flac")
                .setSampleRate(48_000)
                .setChannelCount(2)
                .setLanguage("en")
                .build()
        val nullIdAudioB =
            androidx.media3.common.Format
                .Builder()
                .setSampleMimeType("audio/flac")
                .setSampleRate(48_000)
                .setChannelCount(6)
                .setLanguage("zh")
                .build()
        val nullIdVideoA =
            androidx.media3.common.Format
                .Builder()
                .setSampleMimeType("video/av01")
                .setWidth(1920)
                .setHeight(1080)
                .setLanguage("en")
                .build()
        val nullIdVideoB =
            androidx.media3.common.Format
                .Builder()
                .setSampleMimeType("video/av01")
                .setWidth(1280)
                .setHeight(720)
                .setLanguage("ja")
                .build()
        val dupIdAudioEn =
            androidx.media3.common.Format
                .Builder()
                .setId("1")
                .setSampleMimeType("audio/flac")
                .setSampleRate(48_000)
                .setChannelCount(2)
                .setLanguage("en")
                .setInitializationData(listOf(byteArrayOf(1, 2, 3, 4)))
                .build()
        val dupIdAudioZh =
            androidx.media3.common.Format
                .Builder()
                .setId("1")
                .setSampleMimeType("audio/flac")
                .setSampleRate(48_000)
                .setChannelCount(2)
                .setLanguage("zh")
                .setInitializationData(listOf(byteArrayOf(5, 6, 7, 8)))
                .build()

        val router =
            DecoderRouter(
                eligiblePluginsProvider = { emptyList() },
                policyProvider = { AudioRoutingPolicy() },
                failedBackendsProvider = { isolator.failedAudioBackendKeys },
                videoPolicyProvider = { VideoRoutingPolicy(hardwareEnabled = true) },
                failedVideoBackendsProvider = { isolator.failedVideoBackendKeys },
            )

        // 1) 空 Format.id 音频与视频轨：引擎按 canonicalTrackId 记账后，重建查询无显式 trackId 必须准确让位，且不误伤另一无 ID 轨
        isolator.recordFailedAudioBackend(DecoderRouter.canonicalTrackId(nullIdAudioA), DecoderBackendId.System)
        isolator.recordFailedVideoBackend(DecoderRouter.canonicalTrackId(nullIdVideoA), DecoderBackendId.HardwareVideo)
        assertEquals(
            DecoderBackendId.BuiltinFfmpeg,
            router.resolveAudioRoute(nullIdAudioA, systemSupported = true, ffmpegSupported = true).primaryBackend,
        )
        assertTrue(
            router.shouldAudioRendererYield(
                DecoderBackendId.System,
                nullIdAudioA,
                systemSupported = true,
                ffmpegSupported = true,
            ),
        )
        assertEquals(
            "同媒体另一条无 ID 音频轨不得被误伤",
            DecoderBackendId.System,
            router.resolveAudioRoute(nullIdAudioB, systemSupported = true, ffmpegSupported = true).primaryBackend,
        )
        assertEquals(
            DecoderBackendId.BuiltinFfmpeg,
            router.resolveVideoRoute(
                nullIdVideoA,
                hardwareSupported = true,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            ).primaryBackend,
        )
        assertTrue(router.shouldVideoRendererYield(DecoderBackendId.HardwareVideo, nullIdVideoA, true, true, true))
        assertEquals(
            "同媒体另一条无 ID 视频轨不得被误伤",
            DecoderBackendId.HardwareVideo,
            router.resolveVideoRoute(
                nullIdVideoB,
                hardwareSupported = true,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            ).primaryBackend,
        )

        // 2) 相同 Format.id="1" 但语言与初始化数据不同的两条轨道：仅失败轨让位，另一轨不受误伤
        isolator.recordFailedAudioBackend(DecoderRouter.canonicalTrackId(dupIdAudioEn), DecoderBackendId.System)
        assertEquals(
            DecoderBackendId.BuiltinFfmpeg,
            router.resolveAudioRoute(dupIdAudioEn, systemSupported = true, ffmpegSupported = true).primaryBackend,
        )
        assertEquals(
            "同 Format.id 但语言/初始化数据不同的轨道不得互相误伤拉黑",
            DecoderBackendId.System,
            router.resolveAudioRoute(dupIdAudioZh, systemSupported = true, ffmpegSupported = true).primaryBackend,
        )
    }

    /**
     * 测试场景：包含相同时间戳（Duplicate PTS）但不同画面的连续帧流经 [com.unscientificjszhai.justplayer.player.engine.PausedFrameRenderer]。
     * 触发操作：注入可控 [com.unscientificjszhai.justplayer.player.engine.PausedFrameDecoderBackend] 替身，
     * 为 `pts=33_333us` 第 0 帧产出纯红、第 1 帧产出纯绿，为 `pts=66_667us` 产出纯蓝；随后按前向与后向顺序调用 `show`。
     * 预期结果：暂停渲染器按 `(ptsUs, occurrenceIndex)` 独立缓存并依次绘制红→绿→蓝→绿→红，同 PTS 两帧画面绝不互相覆盖。
     */
    @Test
    fun pausedFrameRenderer_distinguishesDuplicateTimestampFramesInBothDirections() {
        val red = android.graphics.Color.RED
        val green = android.graphics.Color.GREEN
        val blue = android.graphics.Color.BLUE
        val key0 = com.unscientificjszhai.justplayer.player.engine.FrameTimestampKey(33_333L, 0)
        val key1 = com.unscientificjszhai.justplayer.player.engine.FrameTimestampKey(33_333L, 1)
        val key2 = com.unscientificjszhai.justplayer.player.engine.FrameTimestampKey(66_667L, 0)
        val windowPts = listOf(33_333L, 33_333L, 66_667L)
        val drawnColors = mutableListOf<Int>()

        val fakeBackend =
            object : com.unscientificjszhai.justplayer.player.engine.PausedFrameDecoderBackend {
                override val backendType = com.unscientificjszhai.justplayer.player.engine.PausedFrameBackendType.BUILTIN_FFMPEG
                override val decodedVideoSize: Pair<Int, Int> = 16 to 16
                override var lastDecodedFrameKey: com.unscientificjszhai.justplayer.player.engine.FrameTimestampKey? = null
                    private set
                override val isOutputEnded: Boolean = false
                override val isDecoderActive: Boolean = true

                override fun decodeRange(
                    startUs: Long,
                    endUs: Long,
                    captureTargets: Set<com.unscientificjszhai.justplayer.player.engine.FrameTimestampKey>,
                    continueSequentially: Boolean,
                    shouldCancel: () -> Boolean,
                    onFrameCaptured: (com.unscientificjszhai.justplayer.player.engine.FrameTimestampKey, android.graphics.Bitmap) -> Unit,
                ): Boolean {
                    val frames = listOf(key0 to red, key1 to green, key2 to blue)
                    for ((key, color) in frames) {
                        if (shouldCancel()) return false
                        lastDecodedFrameKey = key
                        if (key in captureTargets) {
                            val bmp = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(color)
                            onFrameCaptured(key, bmp)
                        }
                    }
                    return true
                }

                override fun resetDecoderState() {
                    lastDecodedFrameKey = null
                }

                override fun close() = Unit
            }

        val renderer =
            com.unscientificjszhai.justplayer.player.engine.PausedFrameRenderer(
                drawFrame = { bitmap ->
                    drawnColors.add(bitmap.getPixel(8, 8))
                    true
                },
                backendFactories = listOf { fakeBackend },
            )
        try {
            kotlinx.coroutines.runBlocking {
                assertTrue(renderer.show(key0, windowPts))
                assertTrue(renderer.show(key1, windowPts))
                assertTrue(renderer.show(key2, windowPts))
                assertTrue(renderer.show(key1, windowPts))
                assertTrue(renderer.show(key0, windowPts))
            }
            assertEquals(listOf(red, green, blue, green, red), drawnColors)
        } finally {
            renderer.close()
        }
    }

    /**
     * 测试场景：插件通过绑定前重验后，在底层 `bindIsolated` 返回前被用户禁用。
     * 触发操作：在假连接器回调中调用 `registry.setPluginEnabled(comp, false)` 模拟绑定中途禁用，随后返回连接句柄。
     * 预期结果：`connectAndVerify` 原子检测到信任纪元失效并立即解绑关闭，返回 [PluginConnectOutcome.Failure] 且活跃连接数为 0。
     */
    @Test
    fun review_disableWhileBinding() {
        withReviewRegistry { registry, comp ->
            val unbindCount = AtomicInteger(0)
            val connector =
                IsolatedPluginBinderConnector { _, _, _, _ ->
                    checkNotNull(registry.setPluginEnabled(comp, false))
                    IsolatedBindTransportResult.Connected(
                        FakeInProcessDecoderPlugin().asBinder(),
                        { unbindCount.incrementAndGet() },
                    )
                }
            PluginConnectionManager(registry, connector).use { manager ->
                val result = manager.connectAndVerify(comp, enforceConcurrencyLimit = true)
                check(registry.getTrustedRecord(comp)?.enabled == false)
                assertTrue("禁用后仍返回 ${result.javaClass.simpleName}", result is PluginConnectOutcome.Failure)
                assertEquals("禁用拦截的连接必须立即同步解绑", 1, unbindCount.get())
                assertEquals(0, manager.activeConnectionCount())
            }
        }
    }

    /**
     * 测试场景：合法输出事件仍在会话 `eventQueue` 中尚未消费时，用户主动禁用插件并关闭连接。
     * 触发操作：提交压缩包使合法 `OutputAvailable` 进入队列但不拉取，随后禁用插件并关闭连接。
     * 预期结果：关闭前后 `invalidDescriptorsRejected` 保持为 0，队列仅剩唯一终止 `Error`，
     * 注册表状态保持 `DISABLED`、故障数为 0，且再次启用插件直接成功。
     */
    @Test
    fun queuedOutputOnDisable() = checkDisableWithOutput(DisableOutputTiming.QUEUED_IN_EVENT_QUEUE)

    /**
     * 测试场景：先取出并归还合法输出后再主动禁用插件并关闭连接。
     * 触发操作：提交压缩包、拉取 `OutputAvailable` 并归还租约，随后禁用插件并关闭连接。
     * 预期结果：关闭前后 `invalidDescriptorsRejected` 保持为 0，注册表状态保持 `DISABLED`、故障数为 0，
     * 且再次启用插件直接成功。
     */
    @Test
    fun consumedOutputOnDisable() = checkDisableWithOutput(DisableOutputTiming.CONSUMED_BEFORE_DISABLE)

    /**
     * 测试场景：播放线程已从 `eventQueue` 取出并持有合法输出租约（模拟视频待呈现帧、音频部分写入缓冲或暂停帧转换持槽），
     * 此时管理线程并发禁用插件并关闭连接废弃共享池，随后播放线程延迟归还该历史合法租约。
     * 触发操作：拉取 `OutputAvailable` 后暂不归还，先禁用插件并关闭连接，再调用 `client.releaseOutput(held.lease)`。
     * 预期结果：已终止会话上的延迟清理归还静默返回假且 `invalidDescriptorsRejected` 保持为 0；
     * 注册表保持 `DISABLED`、故障数为 0、未触发隔离，重新启用插件直接成功。
     */
    @Test
    fun heldOutputReleasedAfterDisable() = checkDisableWithOutput(DisableOutputTiming.HELD_AND_RELEASED_AFTER_DISABLE)

    /** 描述禁用插件时合法输出租约所处的三种并发时机。 */
    private enum class DisableOutputTiming {
        QUEUED_IN_EVENT_QUEUE,
        CONSUMED_BEFORE_DISABLE,
        HELD_AND_RELEASED_AFTER_DISABLE,
    }

    private fun checkDisableWithOutput(timing: DisableOutputTiming) {
        withReviewRegistry { registry, comp ->
            val connector =
                IsolatedPluginBinderConnector { _, _, _, _ ->
                    IsolatedBindTransportResult.Connected(FakeInProcessDecoderPlugin().asBinder(), {})
                }
            PluginConnectionManager(registry, connector).use { manager ->
                lateinit var client: PluginDecoderSessionClient
                val outcome =
                    manager.connectAndVerify(
                        comp,
                        onUnexpectedDisconnect = {
                            client.terminateWithError("binder_disconnected", DecoderPluginContract.ERROR_DECODER_INTERNAL)
                        },
                    )
                val connection = (outcome as PluginConnectOutcome.Success).connection
                val pool = checkNotNull(PluginSharedBufferPool.allocateAudioDefault("review", PluginMemoryBudgetGuard()))
                client =
                    checkNotNull(
                        PluginDecoderSessionClient.open(
                            connection.plugin,
                            DecoderPluginContract.MEDIA_TYPE_AUDIO,
                            "audio/flac",
                            DecoderPluginContract.PACKET_FORMAT_RAW,
                            pool,
                            DecoderPluginContract.DEFAULT_AUDIO_INPUT_SLOT_BYTES,
                            sampleRateHz = 48_000,
                            channelCount = 2,
                            onCloseHook = { connection.close() },
                        ),
                    )
                client.use {
                    connection.addCloseListener {
                        client.terminateWithError("plugin_connection_closed", DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER)
                    }
                    check(client.submitInputPacket(ByteArray(16), 0L) == PluginSubmitOutcome.SUBMITTED)
                    var heldOutput: PluginSessionEvent.OutputAvailable? = null
                    when (timing) {
                        DisableOutputTiming.QUEUED_IN_EVENT_QUEUE -> Unit

                        DisableOutputTiming.CONSUMED_BEFORE_DISABLE -> {
                            val output = client.pollEvent(1_000L) as PluginSessionEvent.OutputAvailable
                            check(client.releaseOutput(output.lease))
                        }

                        DisableOutputTiming.HELD_AND_RELEASED_AFTER_DISABLE -> {
                            heldOutput = client.pollEvent(1_000L) as PluginSessionEvent.OutputAvailable
                        }
                    }
                    val before = client.stateMachine.invalidDescriptorsRejected
                    check(before == 0L)
                    val disabledRecord = checkNotNull(registry.setPluginEnabled(comp, false))
                    assertEquals(false, disabledRecord.enabled)
                    connection.close()
                    if (heldOutput != null) {
                        // 模拟播放线程在会话已终止后归还先前持有的合法租约
                        org.junit.Assert.assertFalse(client.releaseOutput(heldOutput.lease))
                    }
                    val after = client.stateMachine.invalidDescriptorsRejected
                    assertEquals("主动禁用并关闭前后非法描述符计数必须保持为 0（时机=$timing）", before, after)
                    check(connection.isClosed)
                    val event = client.pollEvent(0)
                    assertTrue("断连后应能收到唯一 Error，实际为 $event", event is PluginSessionEvent.Error)
                    assertEquals(
                        DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER,
                        (event as PluginSessionEvent.Error).errorCode,
                    )
                    org.junit.Assert.assertNull(client.pollEvent(0))
                    // 校验注册表保持纯禁用态（零故障计数、零隔离），且直接重新启用即可恢复
                    val afterDisable = checkNotNull(registry.getTrustedRecord(comp))
                    assertEquals(false, afterDisable.enabled)
                    assertEquals(0, afterDisable.consecutiveFailureCount)
                    org.junit.Assert.assertFalse(afterDisable.isQuarantined(System.currentTimeMillis()))
                    val reenabled = registry.setPluginEnabled(comp, true)
                    assertNotNull("无故障禁用后直接重新启用必须成功", reenabled)
                    assertTrue(checkNotNull(reenabled).enabled)
                }
            }
        }
    }

    /**
     * 测试场景：远端隔离进程在活跃会话期间意外断开，沿用正式渲染器的双向关闭回调释放连接与会话。
     * 触发操作：模拟 `onUnexpectedDisconnect` 触发 `terminateWithError` 并经 `onCloseHook -> connection.close() -> closeListener` 重入。
     * 预期结果：首次终止单次生效，事件队列中保留唯一一条 [PluginSessionEvent.Error] 绝不被重入清空，后续读取返回空。
     */
    @Test
    fun review_disconnectDuringSession() {
        withReviewRegistry { registry, comp ->
            lateinit var disconnect: () -> Unit
            val connector =
                IsolatedPluginBinderConnector { _, _, _, onDisconnect ->
                    disconnect = onDisconnect
                    IsolatedBindTransportResult.Connected(FakeInProcessDecoderPlugin().asBinder(), {})
                }
            PluginConnectionManager(registry, connector).use { manager ->
                lateinit var client: PluginDecoderSessionClient
                val outcome =
                    manager.connectAndVerify(
                        comp,
                        onUnexpectedDisconnect = {
                            client.terminateWithError("binder_disconnected", DecoderPluginContract.ERROR_DECODER_INTERNAL)
                        },
                    )
                val connection = (outcome as PluginConnectOutcome.Success).connection
                val pool = checkNotNull(PluginSharedBufferPool.allocateAudioDefault("review", PluginMemoryBudgetGuard()))
                client =
                    checkNotNull(
                        PluginDecoderSessionClient.open(
                            connection.plugin,
                            DecoderPluginContract.MEDIA_TYPE_AUDIO,
                            "audio/flac",
                            DecoderPluginContract.PACKET_FORMAT_RAW,
                            pool,
                            DecoderPluginContract.DEFAULT_AUDIO_INPUT_SLOT_BYTES,
                            sampleRateHz = 48_000,
                            channelCount = 2,
                            onCloseHook = { connection.close() },
                        ),
                    )
                client.use {
                    connection.addCloseListener {
                        client.terminateWithError("plugin_connection_closed", DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER)
                    }
                    disconnect()
                    check(connection.isClosed)
                    val event = client.pollEvent(0)
                    assertTrue("断连后应能收到 Error，实际为 $event", event is PluginSessionEvent.Error)
                    org.junit.Assert.assertNull(client.pollEvent(0))
                }
            }
        }
    }

    /**
     * 测试场景：本地消费者（如 GL 上传或位图转换）正在通过 [PluginSharedBufferPool.withPinnedOutputSlices] 读取输出映射时，
     * 另一线程并发触发远端断连关闭 `pool.close()`。
     * 触发操作：在 `withPinnedOutputSlices` 临界区内先调用 `pool.close()`，再继续读取切片字节并退出临界区。
     * 预期结果：关闭操作先阻断新借用而不提前 `SharedMemory.unmap`，临界区内读取完整零崩溃；退出临界区后预算自动归零。
     */
    @Test
    fun sharedBufferPool_pinnedOutputSlicesDefersUnmapUntilActiveReadCompletes() {
        val budget = PluginMemoryBudgetGuard()
        val pool = checkNotNull(PluginSharedBufferPool.allocateVideoDefault("tok_pin", 320, 240, 8, budget))
        assertTrue(budget.currentReservedBytes > 0L)
        val bytesRead =
            pool.withPinnedOutputSlices { sliceProvider ->
                // 模拟后台断连线程在本地 GL/位图读取中途并发关闭共享池
                pool.close()
                // 退出临界区前原映射仍受借用计数保护，读取合法切片不得崩溃
                val slice = checkNotNull(sliceProvider(0, 0, 1024))
                val tmp = ByteArray(1024)
                slice.get(tmp)
                // 关闭后禁止任何新借用
                org.junit.Assert.assertNull(pool.withPinnedOutputSlices { 1 })
                tmp.size
            }
        assertEquals(1024, bytesRead)
        assertEquals("全部活跃借用归零后必须自动完成 unmap 并归还全部共享内存预算", 0L, budget.currentReservedBytes)
    }

    /**
     * 测试场景：基于真实 Android `SharedMemory` 与进程内 Fake `IBinder`，复现两类并发关闭边界：
     * 1) 音频会话取得合法输出后，在 `onTerminated` 同步点截住管理线程（`CLOSED` 与池废弃已可见、但 `Error(1002)` 尚未入队）；
     * 2) 快速连续执行禁用与启用后，旧会话遇 `INVALID_STATE` 且模拟迟到上报 `CRASH_OR_TIMEOUT`。
     * 触发操作：通过 [DefaultPluginAudioSessionOpener] 打开真实共享内存会话并先后执行并发禁用截停与快速启停。
     * 预期结果：事件未入队前原子终止快照已可判定为 [PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL]；
     * 快速启停后旧会话迟到崩溃上报被注册表按信任纪元拦截，故障数恒为 0、未触发隔离且共享内存预算归零。
     */
    @OptIn(UnstableApi::class)
    @Test
    fun concurrentDisableBeforeErrorQueuedAndRapidToggle_preservesBenignClassificationAndZeroBudget() {
        withReviewRegistry { registry, comp ->
            val connector =
                IsolatedPluginBinderConnector { _, _, _, _ ->
                    IsolatedBindTransportResult.Connected(FakeInProcessDecoderPlugin().asBinder(), {})
                }
            val budget = PluginMemoryBudgetGuard()
            PluginConnectionManager(registry, connector).use { manager ->
                val verifiedOutcome = manager.connectAndVerify(comp)
                assertTrue(verifiedOutcome is PluginConnectOutcome.Success)
                (verifiedOutcome as PluginConnectOutcome.Success).connection.close()

                val record = checkNotNull(registry.getTrustedRecord(comp))
                val snapshot = checkNotNull(record.capabilitySnapshot)
                val candidate =
                    AudioPluginCandidate(
                        record = record,
                        snapshot = snapshot,
                        codec = snapshot.codecs.first(),
                        packetFormat = DecoderPluginContract.PACKET_FORMAT_RAW,
                        preferredPcmEncoding = DecoderPluginContract.PCM_ENCODING_S16LE,
                    )
                val fmt =
                    Format
                        .Builder()
                        .setId("a_inst")
                        .setSampleMimeType(MimeTypes.AUDIO_FLAC)
                        .setSampleRate(48_000)
                        .setChannelCount(2)
                        .build()
                val opener = DefaultPluginAudioSessionOpener(manager, budget)

                // 子场景 1：在 onTerminated 处阻塞，使 state==CLOSED & pool 已废弃，但 Error(1002) 尚未入队
                val opened1 = opener.open(candidate, fmt, emptyList(), DecoderPluginContract.PCM_ENCODING_S16LE)
                assertTrue(opened1 is PluginAudioOpenResult.Opened)
                val handle1 = (opened1 as PluginAudioOpenResult.Opened).handle
                val clientField = handle1.javaClass.getDeclaredField("client").apply { isAccessible = true }
                val client1 = clientField.get(handle1) as PluginDecoderSessionClient
                val enteredOnTerminated = CountDownLatch(1)
                val releaseOnTerminated = CountDownLatch(1)
                val disableDone = CountDownLatch(1)
                val hook: (String) -> Unit = {
                    enteredOnTerminated.countDown()
                    releaseOnTerminated.await(4L, TimeUnit.SECONDS)
                }
                client1.stateMachine.javaClass
                    .getDeclaredField("onTerminated")
                    .apply { isAccessible = true }
                    .set(client1.stateMachine, hook)

                try {
                    assertEquals(PluginSubmitOutcome.SUBMITTED, handle1.submitPacket(ByteArray(16), 0L, 0))
                    val output = handle1.pollEvent(1_000L) as PluginSessionEvent.OutputAvailable
                    val disableThread =
                        Thread {
                            try {
                                registry.setPluginEnabled(comp, enabled = false)
                            } finally {
                                disableDone.countDown()
                            }
                        }
                    disableThread.start()
                    assertTrue("管理线程应进入 onTerminated 同步点", enteredOnTerminated.await(3L, TimeUnit.SECONDS))
                    assertTrue("此时状态机必须已可见 CLOSED", handle1.isSessionClosed)
                    assertNull("此时共享池已废弃，copyOutputBytes 应返回空", handle1.copyOutputBytes(output))
                    assertNull("此时 Error 事件尚未入队，pollEvent(0) 应为空", handle1.pollEvent(0L))
                    val term1 = checkNotNull(handle1.terminationInfo)
                    assertEquals(DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER, term1.errorCode)
                    assertEquals(PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL, term1.toFailureCategory())
                    assertFalse(handle1.releaseOutputLease(output.lease))
                    assertEquals(0L, handle1.invalidDescriptorCount())
                } finally {
                    releaseOnTerminated.countDown()
                    assertTrue(disableDone.await(5L, TimeUnit.SECONDS))
                    handle1.close()
                }
                assertEquals("关闭后共享内存预算必须归零", 0L, budget.currentReservedBytes)

                // 子场景 2：重新启用后执行快速连续禁用再启用，验证旧会话 INVALID_STATE 分类与纪元拒绝
                assertNotNull(registry.setPluginEnabled(comp, enabled = true))
                val opened2 = opener.open(candidate, fmt, emptyList(), DecoderPluginContract.PCM_ENCODING_S16LE)
                assertTrue(opened2 is PluginAudioOpenResult.Opened)
                val handle2 = (opened2 as PluginAudioOpenResult.Opened).handle
                try {
                    assertNotNull(registry.setPluginEnabled(comp, enabled = false))
                    assertNotNull(registry.setPluginEnabled(comp, enabled = true))
                    assertEquals(PluginSubmitOutcome.INVALID_STATE, handle2.submitPacket(ByteArray(16), 0L, 0))
                    assertEquals(
                        PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL,
                        handle2.terminationInfo?.toFailureCategory(),
                    )
                    // 即使旧会话因极端竞态仍以 CRASH_OR_TIMEOUT 迟到上报，也必须被信任纪元拒绝
                    registry.recordSessionFailure(
                        component = comp,
                        pluginVersionCode = snapshot.versionCode,
                        sessionId = handle2.sessionId,
                        category = PluginFailureCategory.CRASH_OR_TIMEOUT,
                        reason = "late_after_rapid_reenable",
                    )
                    val recordAfter = checkNotNull(registry.getTrustedRecord(comp))
                    assertEquals(0, recordAfter.consecutiveFailureCount)
                    assertNull(recordAfter.lastFailureReason)
                    assertFalse(recordAfter.isQuarantined(System.currentTimeMillis()))
                } finally {
                    handle2.close()
                }
                assertEquals("全部会话关闭后共享内存预算必须归零", 0L, budget.currentReservedBytes)
            }
        }
    }

    /**
     * 测试场景：验证真实 `SharedMemory` 输入池在单包越界与并发关闭（如进程死亡或禁用导致池在获租与写入之间关闭）时的返回值区分。
     * 触发操作：先提交超出槽位上限的超大包并校验 `writeInputSlot` 越界返回码；再获取合法输入租约后关闭共享池，
     * 分别验证 `pool.writeInputSlot` 返回 [PluginSharedBufferPool.WRITE_RESULT_POOL_CLOSED] 且 `client.submitInputPacket`
     * 返回 [PluginSubmitOutcome.INVALID_STATE]。
     * 预期结果：池关闭绝不被误判为 `PACKET_TOO_LARGE`（`UNSUPPORTED_FORMAT`），超大包仍精确拒绝，退出后预算归零。
     */
    @Test
    fun writeInputSlotAndSubmit_distinguishesClosedPoolFromOversizedPacket() {
        val budget = PluginMemoryBudgetGuard()
        val token = PluginDecoderSessionClient.nextSessionToken()
        val slotBytes = 1024
        val pool = checkNotNull(PluginSharedBufferPool.allocateAudioDefault(token, budget, inputSlotBytes = slotBytes))
        val client =
            checkNotNull(
                PluginDecoderSessionClient.open(
                    plugin = FakeInProcessDecoderPlugin(),
                    mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                    mimeType = "audio/flac",
                    packetFormat = DecoderPluginContract.PACKET_FORMAT_RAW,
                    pool = pool,
                    maxInputPacketBytes = slotBytes,
                    sampleRateHz = 48_000,
                    channelCount = 2,
                ),
            )
        client.use {
            // 1) 真正超限的大包：submitInputPacket 返回 PACKET_TOO_LARGE，writeInputSlot 返回 WRITE_RESULT_OUT_OF_BOUNDS
            assertEquals(PluginSubmitOutcome.PACKET_TOO_LARGE, client.submitInputPacket(ByteArray(slotBytes + 1), 0L))
            val leaseForOob = checkNotNull(client.stateMachine.tryAcquireInputLease())
            assertEquals(
                PluginSharedBufferPool.WRITE_RESULT_OUT_OF_BOUNDS,
                pool.writeInputSlot(leaseForOob, ByteArray(slotBytes + 1)),
            )
            assertTrue(pool.inputTracker.release(leaseForOob))

            // 2) 获租与写入之间共享池关闭：writeInputSlot 返回 WRITE_RESULT_POOL_CLOSED，submitInputPacket 返回 INVALID_STATE
            val leaseBeforeClose = checkNotNull(client.stateMachine.tryAcquireInputLease())
            pool.close()
            assertEquals(
                PluginSharedBufferPool.WRITE_RESULT_POOL_CLOSED,
                pool.writeInputSlot(leaseBeforeClose, ByteArray(16)),
            )
            // 即使状态机尚未切到 CLOSED 但共享池已关闭，submitInputPacket 也必须返回 INVALID_STATE 而非 PACKET_TOO_LARGE
            assertEquals(PluginSubmitOutcome.INVALID_STATE, client.submitInputPacket(ByteArray(16), 0L))
        }
        assertEquals("关闭会话后共享内存预算必须精确归零", 0L, budget.currentReservedBytes)
    }

    private fun withReviewRegistry(block: (PluginRegistryManager, PluginComponentId) -> Unit) {
        val file = File.createTempFile("review_plugin", ".json").also { it.delete() }
        val comp = PluginComponentId("com.example.fakeplugin", "com.example.fakeplugin.FakeService")
        val desc =
            DiscoveredPluginDescriptor(
                component = comp,
                displayName = "Fake",
                versionName = "1.0.0",
                versionCode = 1L,
                signingCertSha256s = setOf("cafebabe"),
                minProtocolMajor = 1,
                maxProtocolMajor = 1,
                protocolMinor = 0,
                complianceIssues = emptySet(),
                sourceApkPath = "",
            )
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins() = listOf(desc)

                override fun queryPluginComponent(component: PluginComponentId) = desc.takeIf { it.component == component }
            }
        try {
            val registry = PluginRegistryManager(discovery, NoBackupPluginTrustStore(file))
            registry.reconcileInstalledPlugins()
            checkNotNull(registry.authorizePlugin(comp))
            block(registry, comp)
        } finally {
            file.delete()
        }
    }

    /**
     * 测试场景：通过进程内 Fake `IBinder` 驱动真实 [PluginConnectionManager] 完成握手自检，
     * 随后打开两个并发会话（含 > 8 KiB 共享初始化数据）并验证输入只读保护、同槽号独立排空及预算 100% 归还。
     * 触发操作：分配两组真实音频共享池，提交压缩包、执行 100 次交错 Flush、排空与幂等关闭。
     * 预期结果：Fake 远端 `inputPool.mapReadWrite()` 被内核拒绝；两个并发会话同用槽号 0 均独立排空且各收 1 次 EOS；
     * 100 次 Flush 后旧代消费为 0；全部关闭后预算守卫预留字节精确归零。
     */
    @Test
    fun fakeBinderSession_enforcesReadOnlyInputSharedInitConcurrentDrainAnd100Flushes() {
        val tempFile = File.createTempFile("p1_fake_trust", ".json")
        tempFile.delete()
        val trustStore = NoBackupPluginTrustStore(tempFile)
        val comp = PluginComponentId("com.example.fakeplugin", "com.example.fakeplugin.FakeService")
        val descriptor =
            DiscoveredPluginDescriptor(
                component = comp,
                displayName = "Fake In-Process Plugin",
                versionName = "1.0.0",
                versionCode = 1L,
                signingCertSha256s = setOf("cafebabe"),
                minProtocolMajor = 1,
                maxProtocolMajor = 1,
                protocolMinor = 0,
                complianceIssues = emptySet(),
                sourceApkPath = "",
            )
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(descriptor)

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    descriptor.takeIf { it.component == component }
            }
        val registry = PluginRegistryManager(discovery, trustStore)
        registry.reconcileInstalledPlugins()
        assertNotNull(registry.authorizePlugin(comp))

        val fakePlugin = FakeInProcessDecoderPlugin()
        val unbindCalls = AtomicInteger(0)
        val connector =
            IsolatedPluginBinderConnector { _, _, _, _ ->
                IsolatedBindTransportResult.Connected(
                    binder = fakePlugin.asBinder(),
                    unbind = { unbindCalls.incrementAndGet() },
                )
            }

        val budget = PluginMemoryBudgetGuard()
        val connectionManager = PluginConnectionManager(registry, connector)
        try {
            val connectOutcome = connectionManager.connectAndVerify(comp)
            assertTrue("进程内 Fake IBinder 握手自检应成功", connectOutcome is PluginConnectOutcome.Success)
            val connection = (connectOutcome as PluginConnectOutcome.Success).connection

            // 并发会话 A（含两段总计 11 KiB > 8 KiB 的初始化数据，验证共享区传递仍严格保留多段边界）与会话 B
            val poolA = checkNotNull(PluginSharedBufferPool.allocateAudioDefault("tok_A", budget))
            val poolB = checkNotNull(PluginSharedBufferPool.allocateAudioDefault("tok_B", budget))
            val initSeg0 = ByteArray(6 * 1024) { idx -> (idx and 0xFF).toByte() }
            val initSeg1 = ByteArray(5 * 1024) { idx -> ((idx * 5 + 3) and 0xFF).toByte() }
            val largeInitData = listOf(initSeg0, initSeg1)

            val clientA =
                checkNotNull(
                    PluginDecoderSessionClient.open(
                        plugin = connection.plugin,
                        mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                        mimeType = "audio/flac",
                        packetFormat = DecoderPluginContract.PACKET_FORMAT_RAW,
                        pool = poolA,
                        maxInputPacketBytes = DecoderPluginContract.DEFAULT_AUDIO_INPUT_SLOT_BYTES,
                        initDataSegments = largeInitData,
                        sampleRateHz = 48_000,
                        channelCount = 2,
                    ),
                )
            val clientB =
                checkNotNull(
                    PluginDecoderSessionClient.open(
                        plugin = connection.plugin,
                        mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                        mimeType = "audio/opus",
                        packetFormat = DecoderPluginContract.PACKET_FORMAT_RAW,
                        pool = poolB,
                        maxInputPacketBytes = DecoderPluginContract.DEFAULT_AUDIO_INPUT_SLOT_BYTES,
                        sampleRateHz = 48_000,
                        channelCount = 6,
                    ),
                )
            try {
                assertTrue("Fake 插件端验证输入 SharedMemory 必须拒绝 mapReadWrite", fakePlugin.lastInputWriteRejected.get())
                assertTrue("超过 8 KiB 的初始化数据必须经共享内存通道送达插件", fakePlugin.sawSharedInitPacket.get())
                val decodedSegs = checkNotNull(fakePlugin.decodedSharedInitSegments)
                assertEquals("多段初始化数据经共享内存传递后必须完整保留分段数量", 2, decodedSegs.size)
                assertArrayEquals(initSeg0, decodedSegs[0])
                assertArrayEquals(initSeg1, decodedSegs[1])

                // 两个并发会话均在槽位 0 提交并验证各自独立内容互不串流
                val payloadA = "AUDIO_A_DATA".toByteArray(Charsets.UTF_8)
                val payloadB = "AUDIO_B_DATA".toByteArray(Charsets.UTF_8)
                assertEquals(PluginSubmitOutcome.SUBMITTED, clientA.submitInputPacket(payloadA, 10_000L))
                assertEquals(PluginSubmitOutcome.SUBMITTED, clientB.submitInputPacket(payloadB, 20_000L))

                val evA = clientA.pollEvent(1_000L) as PluginSessionEvent.OutputAvailable
                val evB = clientB.pollEvent(1_000L) as PluginSessionEvent.OutputAvailable
                assertArrayEquals(
                    payloadA,
                    clientA.pool.copyOutputSlotBytes(evA.descriptor.slotIndex, evA.descriptor.offsetBytes, evA.descriptor.lengthBytes),
                )
                assertArrayEquals(
                    payloadB,
                    clientB.pool.copyOutputSlotBytes(evB.descriptor.slotIndex, evB.descriptor.offsetBytes, evB.descriptor.lengthBytes),
                )
                assertTrue(clientA.releaseOutput(evA.lease))
                assertTrue(clientB.releaseOutput(evB.lease))

                // 连续 100 次交错 Flush 验证旧代零消费与恢复
                repeat(100) {
                    val gen = clientA.flush()
                    assertTrue(gen > 1L)
                    val flushEv = clientA.pollEvent(1_000L)
                    assertTrue(flushEv is PluginSessionEvent.FlushCompleted && flushEv.generation == gen)
                }

                // 两个并发会话各自独立排空并各收到恰好 1 次 EOS
                val drainGenA = clientA.drain()
                val drainGenB = clientB.drain()
                val eosA = clientA.pollEvent(1_000L)
                val eosB = clientB.pollEvent(1_000L)
                assertTrue(eosA is PluginSessionEvent.EndOfStream && eosA.generation == drainGenA)
                assertTrue(eosB is PluginSessionEvent.EndOfStream && eosB.generation == drainGenB)
            } finally {
                clientA.close()
                clientA.close() // 幂等重复关闭
                clientB.close()
            }
            connection.close()
            connection.close() // 幂等重复解绑
            assertEquals(1, unbindCalls.get())
            assertEquals("全部会话关闭后宿主共享内存预算必须精确归零", 0L, budget.currentReservedBytes)
        } finally {
            connectionManager.close()
            tempFile.delete()
        }
    }

    /**
     * 测试场景：旧视频输出池中存在尚未消费的挂起 `OutputAvailable` 租约，此时宿主发起同会话 `reconfigureOutputPool`。
     * 触发操作：提交 1 帧进入 `eventQueue` 但不拉取消费，直接调用 [PluginDecoderSessionClient.reconfigureOutputPool] 扩容至 `640x360`。
     * 预期结果：宿主在调用远端 `reconfigureOutputPool` 之前先向远端补发旧池 `releaseOutput` 解除满槽背压；
     * 热替换成功切换 `outputPoolId`，会话关闭后全局内存预算精确归零。
     */
    @Test
    fun reconfigureOutputPool_releasesQueuedOldPoolLeasesRemotelyAndSwapsPool() {
        val tempFile = File.createTempFile("p4_reconfig_trust", ".json")
        tempFile.delete()
        val trustStore = NoBackupPluginTrustStore(tempFile)
        val comp = PluginComponentId("com.example.fakeplugin", "com.example.fakeplugin.FakeService")
        val descriptor =
            DiscoveredPluginDescriptor(
                component = comp,
                displayName = "Fake Video Plugin",
                versionName = "1.0.0",
                versionCode = 1L,
                signingCertSha256s = setOf("cafebabe"),
                minProtocolMajor = 1,
                maxProtocolMajor = 1,
                protocolMinor = 0,
                complianceIssues = emptySet(),
                sourceApkPath = "",
            )
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(descriptor)

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    descriptor.takeIf { it.component == component }
            }
        val registry = PluginRegistryManager(discovery, trustStore)
        registry.reconcileInstalledPlugins()
        assertNotNull(registry.authorizePlugin(comp))

        val fakePlugin = FakeInProcessDecoderPlugin(acceptReconfigure = true)
        val connector =
            IsolatedPluginBinderConnector { _, _, _, _ ->
                IsolatedBindTransportResult.Connected(
                    binder = fakePlugin.asBinder(),
                    unbind = { },
                )
            }
        val budget = PluginMemoryBudgetGuard()
        val connectionManager = PluginConnectionManager(registry, connector)
        try {
            val connectOutcome = connectionManager.connectAndVerify(comp)
            assertTrue(connectOutcome is PluginConnectOutcome.Success)
            val connection = (connectOutcome as PluginConnectOutcome.Success).connection
            val token = PluginDecoderSessionClient.nextSessionToken()
            val pool =
                checkNotNull(
                    PluginSharedBufferPool.allocateVideoDefault(
                        sessionToken = token,
                        width = 320,
                        height = 240,
                        bitDepth = 8,
                        budgetGuard = budget,
                    ),
                )
            val client =
                checkNotNull(
                    PluginDecoderSessionClient.open(
                        plugin = connection.plugin,
                        mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                        mimeType = "video/av01",
                        packetFormat = DecoderPluginContract.PACKET_FORMAT_RAW,
                        pool = pool,
                        maxInputPacketBytes = DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES,
                        width = 320,
                        height = 240,
                        bitDepth = 8,
                    ),
                )
            try {
                val oldPoolId = pool.outputTracker.poolId
                assertEquals(
                    PluginSubmitOutcome.SUBMITTED,
                    client.submitInputPacket(byteArrayOf(1, 2, 3, 4), ptsUs = 1_000L),
                )
                assertEquals(0, fakePlugin.remoteReleaseOutputCount.get())

                // 不消费 eventQueue 中的旧池输出帧，直接发起同会话输出池热替换
                assertTrue(client.reconfigureOutputPool(width = 640, height = 360, bitDepth = 8))
                assertTrue(
                    "调用远端 reconfigureOutputPool 之前必须先向远端补发旧池 releaseOutput",
                    fakePlugin.releasesSeenBeforeReconfigure.get() >= 1,
                )
                assertEquals(oldPoolId, fakePlugin.lastReleasedPoolId.get())
                assertNotEquals(oldPoolId, pool.outputTracker.poolId)
            } finally {
                client.close()
            }
            connection.close()
            assertEquals("关闭后宿主共享内存预算必须归零", 0L, budget.currentReservedBytes)
        } finally {
            connectionManager.close()
            tempFile.delete()
        }
    }

    /** 进程内 Fake `IDecoderPlugin.Stub` 替身：校验 `PROT_READ` 并原样回显输入载荷至输出共享池。 */
    private class FakeInProcessDecoderPlugin(
        private val acceptReconfigure: Boolean = false,
    ) : IDecoderPlugin.Stub() {
        val lastInputWriteRejected = AtomicBoolean(false)
        val sawSharedInitPacket = AtomicBoolean(false)
        val remoteReleaseOutputCount = AtomicInteger(0)
        val releasesSeenBeforeReconfigure = AtomicInteger(0)
        val lastReleasedPoolId = AtomicInteger(-1)

        @Volatile
        var decodedSharedInitSegments: List<ByteArray>? = null

        override fun handshake(request: PluginHandshakeRequest): PluginHandshakeResult =
            PluginHandshakeResult(
                errorCode = DecoderPluginContract.ERROR_NONE,
                negotiatedMajor = 1,
                negotiatedMinor = 0,
                negotiatedFeatures = request.supportedFeatures,
                pluginVersionName = "1.0.0-fake",
                pluginVersionCode = 1L,
                effectiveMaxInputBytes = request.maxInputPacketBytes,
                effectiveMaxConcurrentSessions = 2,
                isolatedPid = android.os.Process.myPid(),
                isolatedUid = android.os.Process.myUid(),
                selfCheckSummary = "fake-in-process",
                echoedNonce = request.handshakeNonce,
            )

        override fun getCapabilities(): PluginCapabilities =
            PluginCapabilities(
                codecs =
                    listOf(
                        CodecCapability(
                            mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                            mimeType = "audio/flac",
                            codecDisplayName = "Fake FLAC",
                            supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                            maxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                            maxConcurrentSessions = 2,
                        ),
                    ),
                nativeLibraryAbi = "arm64-v8a",
                engineSummary = "fake",
            )

        override fun createSession(
            config: DecoderSessionConfig,
            inputPool: SharedMemory,
            outputPool: SharedMemory,
            callback: IDecoderCallback,
        ): IDecoderSession {
            val writeBlocked =
                try {
                    val illegal = inputPool.mapReadWrite()
                    SharedMemory.unmap(illegal)
                    false
                } catch (_: ErrnoException) {
                    true
                }
            lastInputWriteRejected.set(writeBlocked)
            val inMap = inputPool.mapReadOnly()
            val outMap = outputPool.mapReadWrite()
            val leaseSeq = AtomicLong(0L)
            return object : IDecoderSession.Stub() {
                override fun submitInput(descriptor: InputBufferDescriptor) {
                    if ((descriptor.flags and DecoderPluginContract.BUFFER_FLAG_INIT_DATA_IN_SHARED_MEMORY) != 0) {
                        sawSharedInitPacket.set(true)
                        decodedSharedInitSegments =
                            InitDataSegmentCodec.decode(inMap, descriptor.offsetBytes, descriptor.lengthBytes)
                        callback.onInputConsumed(
                            config.sessionToken,
                            descriptor.poolId,
                            descriptor.slotIndex,
                            descriptor.generation,
                            descriptor.leaseSeq,
                            DecoderPluginContract.ERROR_NONE,
                        )
                        return
                    }
                    val bytes = ByteArray(descriptor.lengthBytes)
                    val inSlice = inMap.duplicate()
                    inSlice.position(descriptor.offsetBytes)
                    inSlice.get(bytes)

                    val outSlice = outMap.duplicate()
                    outSlice.position(0)
                    outSlice.put(bytes)
                    callback.onInputConsumed(
                        config.sessionToken,
                        descriptor.poolId,
                        descriptor.slotIndex,
                        descriptor.generation,
                        descriptor.leaseSeq,
                        DecoderPluginContract.ERROR_NONE,
                    )
                    callback.onOutputReady(
                        config.sessionToken,
                        OutputBufferDescriptor(
                            poolId = config.outputPoolId,
                            slotIndex = 0,
                            offsetBytes = 0,
                            lengthBytes = bytes.size,
                            ptsUs = descriptor.ptsUs,
                            flags = 0,
                            generation = descriptor.generation,
                            leaseSeq = leaseSeq.incrementAndGet(),
                            sampleRateHz = config.sampleRateHz,
                            channelCount = config.channelCount,
                            pcmEncoding = config.preferredPcmEncoding,
                        ),
                    )
                }

                override fun releaseOutput(
                    poolId: Int,
                    slotIndex: Int,
                    generation: Long,
                    leaseSeq: Long,
                ) {
                    lastReleasedPoolId.set(poolId)
                    remoteReleaseOutputCount.incrementAndGet()
                }

                override fun flush(newGeneration: Long) {
                    // 模拟交错迟到旧代回调 + 新代 Flush 完成确认
                    callback.onOutputReady(
                        config.sessionToken,
                        OutputBufferDescriptor(
                            poolId = config.outputPoolId,
                            slotIndex = 0,
                            offsetBytes = 0,
                            lengthBytes = 16,
                            ptsUs = 0L,
                            flags = 0,
                            generation = newGeneration - 1L,
                            leaseSeq = leaseSeq.incrementAndGet(),
                        ),
                    )
                    callback.onFlushCompleted(config.sessionToken, newGeneration)
                }

                override fun drain(generation: Long) {
                    callback.onEndOfStream(config.sessionToken, generation, leaseSeq.get())
                }

                override fun closeSession() {
                    runCatching { SharedMemory.unmap(inMap) }
                    runCatching { SharedMemory.unmap(outMap) }
                    runCatching { inputPool.close() }
                    runCatching { outputPool.close() }
                }

                override fun reconfigureOutputPool(
                    newOutputPoolId: Int,
                    newOutputSlotCount: Int,
                    newOutputSlotSizeBytes: Int,
                    newOutputPool: SharedMemory?,
                ): Int {
                    releasesSeenBeforeReconfigure.set(remoteReleaseOutputCount.get())
                    runCatching { newOutputPool?.close() }
                    return if (acceptReconfigure) {
                        DecoderPluginContract.ERROR_NONE
                    } else {
                        DecoderPluginContract.ERROR_UNSUPPORTED_FORMAT
                    }
                }
            }
        }
    }
}
