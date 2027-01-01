package com.unscientificjszhai.justplayer.player.plugin

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPolicy
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPreferences
import com.unscientificjszhai.justplayer.player.engine.ActiveDecoderInfo
import com.unscientificjszhai.justplayer.player.engine.FallbackSystemVideoMediaCodecSelector
import com.unscientificjszhai.justplayer.player.engine.GlVideoSurfaceManager
import com.unscientificjszhai.justplayer.player.engine.HybridDecodePolicy
import com.unscientificjszhai.justplayer.player.ffmpeg.SoftwareFrameRenderResult
import com.unscientificjszhai.justplayer.plugin.protocol.CodecCapability
import com.unscientificjszhai.justplayer.plugin.protocol.DecodedFormatInfo
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderPlugin
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import com.unscientificjszhai.justplayer.plugin.protocol.PluginCapabilities
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeRequest
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue

/**
 * 面向阶段 4（视频与渲染）的纯 JVM 单元测试套件，覆盖 `P4-01` ~ `P4-05` 的核心路由、封包转换、
 * 64 位无溢出平面与奇数裁剪校验、重排尾帧与重配、单次租约归还与单并发良性降级。
 */
@OptIn(UnstableApi::class)
@Suppress("LargeClass") // 单一阶段 4 视频管线与路由测试套件聚合全部 P4-01~P4-05 行为及热替换/循环回归场景。
class PluginVideoPipelineAndRouterTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 测试场景：`P4-01` 覆盖真实硬解成功、硬件禁用/退避、软件优先、仅插件支持、插件虚报能力失败后恢复系统兜底、
     * 加密轨道与 10-bit/HDR 阶段 4 边界拦截。
     * 触发操作：构造双 8-bit 视频插件并在不同策略、失败集与格式下调用 [DecoderRouter.resolveVideoRoute] 与 [DecoderRouter.resolveVideoPluginCandidates]。
     * 预期结果：每种模式首选项与阶段 4 规格 100% 匹配，硬件退避后不重选硬解，插件失败后系统兜底不被屏蔽，10-bit 与加密轨严格拒绝插件。
     */
    @Test
    fun videoRouter_enforcesPriorityFallback8BitBoundaryAndNoDuplicateRetry() {
        val compA = PluginComponentId("com.example.vid.a", "com.example.vid.a.Svc")
        val compB = PluginComponentId("com.example.vid.b", "com.example.vid.b.Svc")
        val recA = makeVideoRecord(compA, priority = 10, maxWidth = 3840, maxHeight = 2160, maxLevel = 13)
        val recB = makeVideoRecord(compB, priority = 20, maxWidth = 1920, maxHeight = 1080, maxLevel = 9)
        val failed = linkedSetOf<FailedBackendKey>()
        var policy = VideoRoutingPolicy(pluginPolicy = DecoderPluginPolicy.AUTO_SUPPLEMENT, hardwareEnabled = true)

        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(recA, recB) },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = { policy },
                failedVideoBackendsProvider = { failed.toSet() },
            )

        val av18Bit =
            Format
                .Builder()
                .setId("v1")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.08M.08")
                .setWidth(1920)
                .setHeight(1080)
                .build()

        // 1) 默认 AUTO_SUPPLEMENT + 硬件开启：真实硬解 -> 内置 FFmpeg -> 插件 -> 系统兜底
        val defaultDecision =
            router.resolveVideoRoute(
                format = av18Bit,
                hardwareSupported = true,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            )
        assertEquals(
            listOf(
                DecoderBackendId.HardwareVideo,
                DecoderBackendId.BuiltinFfmpeg,
                DecoderBackendId.Plugin(compA),
                DecoderBackendId.Plugin(compB),
                DecoderBackendId.FallbackSystemVideo,
            ),
            defaultDecision.orderedBackends,
        )

        // 2) 硬件优先 + PREFER_PLUGIN_SOFTWARE：芯片硬解仍优先，软件层插件排在内置 FFmpeg 之前
        policy = policy.copy(pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE, hardwareEnabled = true)
        val preferPluginHw =
            router.resolveVideoRoute(av18Bit, hardwareSupported = true, ffmpegSupported = true, fallbackSystemSupported = true)
        assertEquals(DecoderBackendId.HardwareVideo, preferPluginHw.primaryBackend)
        assertEquals(DecoderBackendId.Plugin(compA), preferPluginHw.orderedBackends[1])
        assertEquals(DecoderBackendId.BuiltinFfmpeg, preferPluginHw.orderedBackends[3])

        // 3) 纯软解或硬件退避（hardwareEnabled = false）：严禁选入 HardwareVideo
        policy = policy.copy(hardwareEnabled = false)
        val softwareOnly =
            router.resolveVideoRoute(av18Bit, hardwareSupported = true, ffmpegSupported = true, fallbackSystemSupported = true)
        assertFalse(DecoderBackendId.HardwareVideo in softwareOnly.orderedBackends)
        assertEquals(DecoderBackendId.Plugin(compA), softwareOnly.primaryBackend)

        // 4) 会话临时覆盖选第二个插件 compB：队首与候选第 0 项均严格为 compB
        policy = policy.copy(sessionMediaOverride = DecoderBackendId.Plugin(compB))
        assertEquals(listOf(compB, compA), router.resolveVideoPluginCandidates(av18Bit).map { it.record.trustKey.component })
        assertEquals(
            DecoderBackendId.Plugin(compB),
            router.resolveVideoRoute(
                av18Bit,
                hardwareSupported = true,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            ).primaryBackend,
        )

        // 5) 仅插件支持但两款插件依次虚报/失败后，自动恢复至系统兜底（不被屏蔽、无重复尝试）
        policy = VideoRoutingPolicy(pluginPolicy = DecoderPluginPolicy.AUTO_SUPPLEMENT, hardwareEnabled = false)
        failed += FailedBackendKey("v1", DecoderBackendId.Plugin(compA), 1L)
        failed += FailedBackendKey("v1", DecoderBackendId.Plugin(compB), 1L)
        val fallbackDecision =
            router.resolveVideoRoute(av18Bit, hardwareSupported = false, ffmpegSupported = false, fallbackSystemSupported = true)
        assertEquals(listOf(DecoderBackendId.FallbackSystemVideo), fallbackDecision.orderedBackends)
        assertFalse(
            router.shouldVideoRendererYield(
                selfBackend = DecoderBackendId.FallbackSystemVideo,
                format = av18Bit,
                hardwareSupported = false,
                ffmpegSupported = false,
                fallbackSystemSupported = true,
            ),
        )
        assertTrue(
            FallbackSystemVideoMediaCodecSelector.acceptsCodec(
                mimeType = MimeTypes.VIDEO_AV1,
                decoderName = "c2.android.av1.decoder",
                hardwareAccelerated = false,
                softwareOnly = true,
                allowHardware = false,
                ffmpegSupportsVideoMime = { false },
            ),
        )

        // 6) 阶段 4 边界：10-bit（显式 lumaBitdepth、codecs .10、HDR PQ/HLG）与加密轨道一律拒绝进入视频插件
        failed.clear()
        val av110BitCodecs =
            Format.Builder().setId(
                "v10a",
            ).setSampleMimeType(MimeTypes.VIDEO_AV1).setCodecs("av01.0.08M.10").setWidth(1920).setHeight(1080).build()
        val av110BitColorInfo =
            Format
                .Builder()
                .setId("v10b")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setColorInfo(ColorInfo.Builder().setLumaBitdepth(10).setColorTransfer(C.COLOR_TRANSFER_ST2084).build())
                .setWidth(1920)
                .setHeight(1080)
                .build()
        val encrypted =
            Format
                .Builder()
                .setId("venc")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCryptoType(C.CRYPTO_TYPE_FRAMEWORK)
                .setWidth(1920)
                .setHeight(1080)
                .build()
        assertEquals(10, DecoderRouter.resolveVideoBitDepth(av110BitCodecs))
        assertEquals(10, DecoderRouter.resolveVideoBitDepth(av110BitColorInfo))
        assertTrue(router.resolveVideoPluginCandidates(av110BitCodecs).isEmpty())
        assertTrue(router.resolveVideoPluginCandidates(av110BitColorInfo).isEmpty())
        assertTrue(router.resolveVideoPluginCandidates(encrypted).isEmpty())

        // 7) 4K / 高 Level 超出 compB 能力上限时仅保留 compA
        val av14K =
            Format.Builder().setId(
                "v4k",
            ).setSampleMimeType(MimeTypes.VIDEO_AV1).setCodecs("av01.0.12M.08").setWidth(3840).setHeight(2160).build()
        assertEquals(listOf(compA), router.resolveVideoPluginCandidates(av14K).map { it.record.trustKey.component })
    }

    /**
     * 测试场景：`P4-01` 宿主侧封包形态探测与无溢出转换（`LENGTH_PREFIXED` ↔ `ANNEX_B`）及畸形输入拦截。
     * 触发操作：分别构造 ISO BMFF `avcC`（长度前缀）和 Annex B 样本，通过 [PluginVideoPacketNormalizer] 互相转换并测试截断/畸形大长度。
     * 预期结果：双向转换输出合法起始码与长度前缀且关键帧前自动注入 SPS/PPS；畸形超长 NAL 安全返回空零崩溃。
     */
    @Test
    fun packetNormalizer_convertsLengthPrefixedAndAnnexBSafelyAndRejectsMalformedInput() {
        // 构造最小合法 avcC（version=1, profile=66, compat=0, level=30, nalLenSize=4, 1 SPS [0x67,0x42], 1 PPS [0x68,0xCE]）
        val avcc =
            byteArrayOf(0x01, 0x42, 0x00, 0x1E, 0xFF.toByte(), 0xE1.toByte(), 0x00, 0x02, 0x67, 0x42, 0x01, 0x00, 0x02, 0x68, 0xCE.toByte())
        val avccFormat =
            Format
                .Builder()
                .setSampleMimeType(MimeTypes.VIDEO_H264)
                .setInitializationData(listOf(avcc))
                .build()
        assertEquals(
            DecoderPluginContract.PACKET_FORMAT_LENGTH_PREFIXED,
            PluginVideoPacketNormalizer.detectExtractorPacketFormat(avccFormat),
        )

        val toAnnexBPlan =
            PluginVideoPacketNormalizer.buildPlan(avccFormat, DecoderPluginContract.PACKET_FORMAT_ANNEX_B)
        assertNotNull(toAnnexBPlan)
        assertTrue(checkNotNull(toAnnexBPlan).requiresSampleConversion)

        // 单个 3 字节 IDR NAL：[0,0,0,3, 0x65,0x88,0x84]
        val lengthPrefixedSample = byteArrayOf(0x00, 0x00, 0x00, 0x03, 0x65, 0x88.toByte(), 0x84.toByte())
        val annexBKey = PluginVideoPacketNormalizer.normalizeSample(toAnnexBPlan, lengthPrefixedSample, isKeyFrame = true)
        assertNotNull(annexBKey)
        // 关键帧应包含 SPS + PPS + IDR 共 3 段起始码
        val expectedKey =
            byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x67, 0x42,
                0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(),
                0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(),
            )
        assertArrayEquals(expectedKey, annexBKey)

        // 反向 Annex B -> 4 字节长度前缀
        val backToLengthPrefixed = PluginVideoPacketNormalizer.convertAnnexBToLengthPrefixed(checkNotNull(annexBKey))
        assertNotNull(backToLengthPrefixed)
        assertEquals(2 + 4 + 2 + 4 + 3 + 4, checkNotNull(backToLengthPrefixed).size)

        // 畸形超大 NAL 长度（0x7F_FF_FF_FF）必须安全拒绝
        val malformedOverflow = byteArrayOf(0x7F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x65)
        assertNull(PluginVideoPacketNormalizer.convertLengthPrefixedToAnnexB(malformedOverflow, nalLengthSize = 4))
    }

    /**
     * 测试场景：`P4-02` 64 位平面边界校验（非紧密 stride、不等 U/V stride、非零左/上奇数裁剪、紧密尾行）与越界/溢出/重叠拦截。
     * 触发操作：对合法及多种恶意/畸形 [OutputBufferDescriptor] 调用 [PluginVideoFrameValidator.validate8BitYuv420Frame] 与 [GlVideoSurfaceManager.buildPluginYuvShaderParams]。
     * 预期结果：合法奇数裁剪与非紧密 stride 通过并生成严格安全边界的着色器裁剪坐标；10-bit、负偏移、越界、重叠、非单调帧号与过期格式版本一律拒绝。
     */
    @Test
    fun frameValidatorAndShaderCrop_acceptOddCropAndRejectOverflowOverlapAndStaleFrames() {
        val poolId = 7
        val slotSize = 512 * 1024
        val poolCap = slotSize * 3
        val lease1 = BufferSlotLease("tok", poolId, 0, 1L, 1L)

        // 1) 合法：coded=320x240, crop=(3,3,315,233) 奇数裁剪, 非紧密且不等 strideY=384, strideU=256, strideV=320
        val yBytes = 384 * 240
        val uBytes = 256 * 120
        val vBytes = 320 * 120
        val validDesc =
            OutputBufferDescriptor(
                poolId = poolId,
                slotIndex = 0,
                offsetBytes = 0,
                lengthBytes = yBytes + uBytes + vBytes,
                ptsUs = 33_333L,
                flags = 0,
                generation = 1L,
                leaseSeq = 1L,
                width = 315,
                height = 233,
                bitDepth = 8,
                strideY = 384,
                strideUV = 256,
                strideV = 320,
                pixelFormat = DecoderPluginContract.PIXEL_FORMAT_YUV420P,
                colorSpace = DecoderPluginContract.COLOR_SPACE_BT601,
                colorRange = DecoderPluginContract.COLOR_RANGE_FULL,
                colorTransfer = DecoderPluginContract.COLOR_TRANSFER_SDR,
                formatVersion = 1,
                frameSeq = 1L,
                planeOffsetY = 0,
                planeOffsetU = yBytes,
                planeOffsetV = yBytes + uBytes,
                codedWidth = 320,
                codedHeight = 240,
                cropLeft = 3,
                cropTop = 3,
                cropWidth = 315,
                cropHeight = 233,
            )
        val validRes =
            PluginVideoFrameValidator.validate8BitYuv420Frame(
                sessionToken = "tok",
                expectedPoolId = poolId,
                slotCount = 3,
                slotSizeBytes = slotSize,
                poolCapacityBytes = poolCap,
                expectedGeneration = 1L,
                lastAcceptedFrameSeq = 0L,
                minAcceptedFormatVersion = 1,
                descriptor = validDesc,
                lease = lease1,
                sliceProvider = { _, _, len -> ByteBuffer.allocateDirect(len) },
            )
        assertTrue(validRes is PluginVideoFrameValidationResult.Valid)
        val frame = (validRes as PluginVideoFrameValidationResult.Valid).frame
        assertEquals(315, frame.cropWidth)
        assertEquals(233, frame.cropHeight)
        assertEquals("BT.601 · Full", frame.colorInfoLabel())
        val shaderParams = GlVideoSurfaceManager.buildPluginYuvShaderParams(frame)
        val triCrop = checkNotNull(shaderParams.customTriPlaneCrop)
        assertTrue(triCrop.y.minU > 0f && triCrop.y.maxU < 320f / 384f)
        assertTrue(triCrop.u.maxU != triCrop.v.maxU) // 独立 U/V stride 反映到不同归一化坐标上限
        assertTrue(shaderParams.isFullRange)

        // 2) 同 PTS 但 frameSeq 单调递增 -> 必须放行（不能用 PTS 代替帧标识）
        val samePtsNextSeq =
            PluginVideoFrameValidator.validate8BitYuv420Frame(
                sessionToken = "tok",
                expectedPoolId = poolId,
                slotCount = 3,
                slotSizeBytes = slotSize,
                poolCapacityBytes = poolCap,
                expectedGeneration = 1L,
                lastAcceptedFrameSeq = 1L,
                minAcceptedFormatVersion = 1,
                descriptor = validDesc.copy(frameSeq = 2L, leaseSeq = 2L),
                lease = lease1.copy(leaseSeq = 2L),
                sliceProvider = { _, _, len -> ByteBuffer.allocateDirect(len) },
            )
        assertTrue(samePtsNextSeq is PluginVideoFrameValidationResult.Valid)

        // 3) 恶意/越界/重叠/10-bit/旧格式版本/非单调帧号均在上传前拒绝
        val badCases =
            listOf(
                validDesc.copy(bitDepth = 10, pixelFormat = DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE),
                validDesc.copy(planeOffsetV = yBytes + 16), // U/V 重叠
                validDesc.copy(offsetBytes = slotSize - 64, lengthBytes = 128), // 跨槽越界
                validDesc.copy(strideY = 100), // stride 小于宽度
                validDesc.copy(cropLeft = 10, cropWidth = 315), // 裁剪区超 codedWidth
                validDesc.copy(formatVersion = 0), // 旧格式版本
                validDesc.copy(frameSeq = 1L), // 非单调帧号（相对 lastAcceptedFrameSeq=1）
            )
        badCases.forEach { bad ->
            val res =
                PluginVideoFrameValidator.validate8BitYuv420Frame(
                    sessionToken = "tok",
                    expectedPoolId = poolId,
                    slotCount = 3,
                    slotSizeBytes = slotSize,
                    poolCapacityBytes = poolCap,
                    expectedGeneration = 1L,
                    lastAcceptedFrameSeq = 1L,
                    minAcceptedFormatVersion = 1,
                    descriptor = bad,
                    lease = lease1,
                    sliceProvider = { _, _, len -> ByteBuffer.allocateDirect(len) },
                )
            assertTrue("畸形描述符必须被拦截：$bad", res is PluginVideoFrameValidationResult.Rejected)
        }
    }

    /**
     * 测试场景：`P4-03` & `P4-04` 禁用主动丢帧验证重排尾帧完整性、运行期分辨率重配建新池防旧帧混入、
     * `NOT_READY` 保留租约重试 10 次不计崩溃以及 `RENDERED` 严格单次归还。
     * 触发操作：向 [PluginVideoRenderer] 注入假会话句柄与可控软件帧槽，执行多帧重排、分辨率增大重配与 10 次 `NOT_READY` 模拟。
     * 预期结果：输出帧数、顺序与尾帧 PTS 与参考一致；重配释放旧池并阻断旧格式版本帧；每个租约严格归还 1 次，重复归还为 0。
     */
    @Test
    fun pluginVideoRenderer_preservesReorderedTailFramesReconfiguresCleanlyAndReleasesLeaseOnce() {
        val comp = PluginComponentId("com.example.vid.ref", "com.example.vid.ref.Svc")
        val rec = makeVideoRecord(comp, priority = 1, maxWidth = 3840, maxHeight = 2160)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = { VideoRoutingPolicy(hardwareEnabled = false) },
            )

        val openedHandles = mutableListOf<FakeVideoSessionHandle>()
        val renderedPtsOrder = mutableListOf<Long>()
        var notReadyBudget = 10
        val sink =
            object : SoftwareVideoFrameSink {
                override fun renderSoftwareFrame(nativeDecoderHandle: Long): SoftwareFrameRenderResult =
                    SoftwareFrameRenderResult.RENDERED

                override fun renderPluginVideoFrame(frame: ValidatedPluginVideoFrame): SoftwareFrameRenderResult {
                    if (notReadyBudget > 0) {
                        notReadyBudget--
                        return SoftwareFrameRenderResult.NOT_READY
                    }
                    renderedPtsOrder += frame.ptsUs
                    return SoftwareFrameRenderResult.RENDERED
                }
            }

        val renderer =
            PluginVideoRenderer(
                eventHandler = null,
                eventListener = null,
                router = router,
                sessionOpener =
                    PluginVideoSessionOpener { _, _, w, h ->
                        val hdl = FakeVideoSessionHandle(comp, width = w, height = h, outputPoolId = 10 + openedHandles.size)
                        openedHandles += hdl
                        PluginVideoOpenResult.Opened(hdl)
                    },
                frameSink = sink,
                dropLateFramesEnabled = false,
            )
        renderer.init(0, PlayerId.UNSET, FakeVideoJvmClock())

        val fmt =
            Format
                .Builder()
                .setId("v_reord")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setWidth(320)
                .setHeight(240)
                .build()
        // 输入 3 包（含延迟 B 帧，最后 1 帧在 drain 时吐出）
        val stream =
            FakeVideoSampleStream(
                format = fmt,
                packets =
                    listOf(
                        Triple(byteArrayOf(1), 0L, true),
                        Triple(byteArrayOf(2), 66_666L, false),
                        Triple(byteArrayOf(3), 33_333L, false),
                    ),
            )
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(fmt), stream, 0L, false, true, 0L, 0L, MediaSource.MediaPeriodId("p0"))
        renderer.setCurrentStreamFinal()
        renderer.start()

        // 驱动 10 次 NOT_READY + 正常渲染直至 EOS
        var clockUs = 0L
        var loops = 0
        while (!renderer.isEnded && loops++ < 60) {
            renderer.render(clockUs, 0L)
            clockUs += 33_333L
        }
        assertTrue("应成功排空所有延迟尾帧并到达 EOS", renderer.isEnded)
        assertEquals(listOf(0L, 33_333L, 66_666L), renderedPtsOrder)
        val hdl = openedHandles.single()
        assertEquals("每个输出租约必须严格归还恰好一次", 3, hdl.releasedLeases.size)
        assertEquals("重复归还计数必须为 0", 0, hdl.duplicateReleaseAttempts)

        // 验证运行期分辨率增大触发同会话热替换（不关闭旧会话）或在不支持热替换时兜底重建
        renderer.resetPosition(0L, true)
        hdl.enqueueFormatChanged(width = 1280, height = 720, formatVersion = 2)
        renderer.render(0L, 0L)
        assertEquals("不支持热替换的旧插件兜底建新池并关闭旧会话", 2, openedHandles.size)
        assertTrue("旧池会话必须先被安全关闭", openedHandles[0].closed)
        assertEquals(1, renderer.currentMetrics().reconfigureCount)

        renderer.stop()
        renderer.disable()
        renderer.reset()
        renderer.release()
    }

    /**
     * 测试场景：运行期视频流从 `320×240` 切换至 `640×360`（单关键帧触发扩容后紧跟 Inter 非关键帧），以及编码宽高不变但非紧密行步长超出旧槽容量。
     * 触发操作：驱动支持同会话 `reconfigureOutputPool` 的假会话句柄经历分辨率扩容与 `requiredOutputSlotBytes` 扩容。
     * 预期结果：全程不销毁解码会话，暂存的触发关键帧与后续 Inter 非关键帧零丢失且无旧尺寸帧混入新池，非紧密步长也能准确触发热替换扩容。
     */
    @Test
    fun pluginVideoRenderer_reconfiguresOutputPoolInPlaceWithoutLosingKeyframeOrNonTightStride() {
        val comp = PluginComponentId("com.example.vid.inplace", "com.example.vid.inplace.Svc")
        val rec = makeVideoRecord(comp, priority = 1, maxWidth = 3840, maxHeight = 2160)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = { VideoRoutingPolicy(hardwareEnabled = false) },
            )
        val renderedDimsAndPts = mutableListOf<Triple<Int, Int, Long>>()
        val openedHandles = mutableListOf<FakeVideoSessionHandle>()
        val sink =
            object : SoftwareVideoFrameSink {
                override fun renderSoftwareFrame(nativeDecoderHandle: Long): SoftwareFrameRenderResult =
                    SoftwareFrameRenderResult.RENDERED

                override fun renderPluginVideoFrame(frame: ValidatedPluginVideoFrame): SoftwareFrameRenderResult {
                    renderedDimsAndPts += Triple(frame.codedWidth, frame.codedHeight, frame.ptsUs)
                    return SoftwareFrameRenderResult.RENDERED
                }
            }
        val renderer =
            PluginVideoRenderer(
                eventHandler = null,
                eventListener = null,
                router = router,
                sessionOpener =
                    PluginVideoSessionOpener { _, _, w, h ->
                        val hdl =
                            FakeVideoSessionHandle(
                                component = comp,
                                width = w,
                                height = h,
                                outputPoolId = 100 + openedHandles.size,
                                supportsInPlaceReconfigure = true,
                            )
                        openedHandles += hdl
                        PluginVideoOpenResult.Opened(hdl)
                    },
                frameSink = sink,
                dropLateFramesEnabled = false,
            )
        renderer.init(0, PlayerId.UNSET, FakeVideoJvmClock())
        val fmt = Format.Builder().setId("v_inpl").setSampleMimeType(MimeTypes.VIDEO_AV1).setWidth(320).setHeight(240).build()
        val stream =
            FakeVideoSampleStream(
                format = fmt,
                packets =
                    listOf(
                        Triple(byteArrayOf(1), 0L, true),
                        Triple(byteArrayOf(2), 33_333L, false),
                        Triple(byteArrayOf(3), 66_666L, false),
                    ),
            )
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(fmt), stream, 0L, false, true, 0L, 0L, MediaSource.MediaPeriodId("inpl"))
        renderer.start()

        // 1) 首两帧 320x240 正常渲染（流尚未结束，未达 EOS）
        var clockUs = 0L
        repeat(6) {
            renderer.render(clockUs, 0L)
            clockUs += 33_333L
        }
        val hdl = openedHandles.single()
        assertEquals(2, renderedDimsAndPts.size)

        // 2) 模拟 640x360 触发关键帧暂存并上报 FormatChanged -> 宿主同会话热替换新池 -> 关键帧与后续 Inter 帧完整吐出且会话未重建
        hdl.enqueuePendingReconfigureKeyframe(newW = 640, newH = 360, keyframePtsUs = 100_000L, interPtsUs = 133_333L, formatVersion = 2)
        renderer.render(100_000L, 0L)
        renderer.render(133_333L, 0L)
        renderer.render(166_666L, 0L)
        assertEquals("同会话热替换不得关闭或重建解码会话", 1, openedHandles.size)
        assertFalse("原解码会话必须保持存活以保留参考帧与 pendingPic", hdl.closed)
        assertEquals(1, hdl.reconfigureCalls)
        assertTrue(renderedDimsAndPts.contains(Triple(640, 360, 100_000L)))
        assertTrue(renderedDimsAndPts.contains(Triple(640, 360, 133_333L)))

        // 3) 模拟编码宽高不变（640x360）但非紧密 SIMD 步长超出旧槽 -> 凭 requiredOutputSlotBytes 触发同会话扩容
        val nonTightNeeded = hdl.outputSlotSizeBytes + 65_536
        hdl.enqueueFormatChanged(width = 640, height = 360, formatVersion = 3, requiredOutputSlotBytes = nonTightNeeded)
        renderer.render(200_000L, 0L)
        assertEquals("非紧密步长超限时也必须触发同会话热替换扩容", 2, hdl.reconfigureCalls)
        assertTrue("扩容后槽位必须满足 requiredOutputSlotBytes", hdl.outputSlotSizeBytes >= nonTightNeeded)

        renderer.stop()
        renderer.disable()
        renderer.reset()
        renderer.release()
    }

    /**
     * 测试场景：单曲循环（`REPEAT_MODE_ONE`）同格式流跨周期切换与 `onPositionReset(sampleStreamIsResetToKeyFrame = false)`。
     * 触发操作：周期 1 播至 EOS 后通过同格式 `replaceStream` 进入周期 2，再执行非关键帧标志的位置重置。
     * 预期结果：周期 2 清除 `outputStreamEnded` 并对现有会话 Flush 推进代次、正常渲染第二周期全部帧至 EOS；非关键帧标志重置同样触发 Flush。
     */
    @Test
    fun pluginVideoRenderer_recoversFromRepeatModeOneSameFormatLoopAndNonKeyframePositionReset() {
        val comp = PluginComponentId("com.example.vid.loop", "com.example.vid.loop.Svc")
        val rec = makeVideoRecord(comp, priority = 1, maxWidth = 1920, maxHeight = 1080)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = { VideoRoutingPolicy(hardwareEnabled = false) },
            )
        val renderedPts = mutableListOf<Long>()
        val openedHandles = mutableListOf<FakeVideoSessionHandle>()
        val sink =
            object : SoftwareVideoFrameSink {
                override fun renderSoftwareFrame(nativeDecoderHandle: Long): SoftwareFrameRenderResult =
                    SoftwareFrameRenderResult.RENDERED

                override fun renderPluginVideoFrame(frame: ValidatedPluginVideoFrame): SoftwareFrameRenderResult {
                    renderedPts += frame.ptsUs
                    return SoftwareFrameRenderResult.RENDERED
                }
            }
        val renderer =
            PluginVideoRenderer(
                eventHandler = null,
                eventListener = null,
                router = router,
                sessionOpener =
                    PluginVideoSessionOpener { _, _, w, h ->
                        val hdl = FakeVideoSessionHandle(comp, width = w, height = h, outputPoolId = 200 + openedHandles.size)
                        openedHandles += hdl
                        PluginVideoOpenResult.Opened(hdl)
                    },
                frameSink = sink,
                dropLateFramesEnabled = false,
            )
        renderer.init(0, PlayerId.UNSET, FakeVideoJvmClock())
        val fmt = Format.Builder().setId("v_loop").setSampleMimeType(MimeTypes.VIDEO_AV1).setWidth(320).setHeight(240).build()
        val packets = listOf(Triple(byteArrayOf(1), 0L, true), Triple(byteArrayOf(2), 33_333L, false))

        // 周期 1 读至流尾（模拟 REPEAT_MODE_ONE 衔接期未标记 streamIsFinal，随后由 ExoPlayer 调用 replaceStream 切入周期 2）
        val stream1 = FakeVideoSampleStream(fmt, packets + Triple(byteArrayOf(3), 66_666L, false))
        renderer.enable(RendererConfiguration.DEFAULT, arrayOf(fmt), stream1, 0L, false, true, 0L, 0L, MediaSource.MediaPeriodId("loop1"))
        renderer.start()
        var clockUs = 0L
        repeat(10) {
            renderer.render(clockUs, 0L)
            clockUs += 33_333L
        }
        assertEquals(listOf(0L, 33_333L), renderedPts)
        val hdl = openedHandles.single()
        val genAfterLoop1 = hdl.activeGeneration

        // 模拟 REPEAT_MODE_ONE：同格式流无缝替换进入周期 2 并播至最终 EOS
        val stream2 = FakeVideoSampleStream(fmt, packets)
        renderer.replaceStream(arrayOf(fmt), stream2, 0L, 0L, MediaSource.MediaPeriodId("loop2"))
        renderer.setCurrentStreamFinal()
        assertFalse("同格式跨周期后 outputStreamEnded 必须已复位", renderer.isEnded)
        assertTrue("同格式跨周期必须 Flush 推进代次", hdl.activeGeneration > genAfterLoop1)
        clockUs = 0L
        var loops = 0
        while (!renderer.isEnded && loops++ < 30) {
            renderer.render(clockUs, 0L)
            clockUs += 33_333L
        }
        assertTrue("周期 2 必须正常渲染并到达 EOS 而非卡死", renderer.isEnded)
        assertEquals(listOf(0L, 33_333L, 0L, 33_333L), renderedPts)

        // 验证 sampleStreamIsResetToKeyFrame = false 时 onPositionReset 同样强制 Flush 推进代次
        val genBeforeReset = hdl.activeGeneration
        renderer.resetPosition(33_333L, false)
        assertTrue("非关键帧标志重置也必须强制 Flush 推进代次", hdl.activeGeneration > genBeforeReset)

        renderer.stop()
        renderer.disable()
        renderer.reset()
        renderer.release()
    }

    /**
     * 测试场景：验证 [PluginMemoryBudgetGuard.canReserve] 与 [PluginSharedBufferPool.computeDefaultVideoPoolBytes]
     * 在低内存设备（32 MiB）与常规设备（128 MiB）下的同源预算一致性（含 128 像素步长余量）。
     * 触发操作：分别在 32 MiB 与 128 MiB 预算守卫上校验 1080p 8-bit 与 4K 8-bit 默认视频缓冲池字节数。
     * 预期结果：32 MiB 低内存设备放行 1080p 8-bit 但拒绝 4K 8-bit；128 MiB 常规设备可容纳 4K 8-bit 且与实际单槽步长余量公式一致。
     */
    @Test
    fun budgetGuardAndVideoPoolBytes_enforceLowRamAndStrideMarginConsistently() {
        val bytes1080p = checkNotNull(PluginSharedBufferPool.computeDefaultVideoPoolBytes(1920, 1080, 8))
        val bytes4k = checkNotNull(PluginSharedBufferPool.computeDefaultVideoPoolBytes(3840, 2160, 8))
        val tight4kOnly =
            DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_COUNT.toLong() *
                DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES.toLong() +
                DecoderPluginContract.DEFAULT_VIDEO_OUTPUT_SLOT_COUNT.toLong() *
                DecoderPluginContract.computeYuv420SlotBytes(3840, 2160, 8).toLong()
        assertTrue("默认视频池字节估算必须计入 128 像素行步长余量", bytes4k > tight4kOnly)

        val lowRamGuard = PluginMemoryBudgetGuard(PluginMemoryBudgetGuard.LOW_RAM_HOST_BUDGET_BYTES)
        assertTrue("32 MiB 低内存设备应放行 1080p 8-bit 池", lowRamGuard.canReserve(bytes1080p))
        assertFalse("32 MiB 低内存设备必须拒绝 4K 8-bit 池", lowRamGuard.canReserve(bytes4k))

        val stdGuard = PluginMemoryBudgetGuard(PluginMemoryBudgetGuard.STANDARD_HOST_BUDGET_BYTES)
        assertTrue("128 MiB 常规设备应放行 4K 8-bit 池", stdGuard.canReserve(bytes4k))
        assertTrue(stdGuard.tryReserve(bytes4k))
        assertEquals(bytes4k, stdGuard.currentReservedBytes)
        stdGuard.release(bytes4k)
        assertEquals(0L, stdGuard.currentReservedBytes)
    }

    /**
     * 测试场景：128 MiB 常规设备已激活 4K 10-bit 连续视频播放池（约 77.56 MiB），以及 32 MiB 低内存设备已激活
     * 1080p 10-bit 连续视频播放池（约 22.99 MiB）时，用户打开解码器选项列表或切换音轨/字幕触发重选轨。
     * 触发操作：在 [PluginMemoryBudgetGuard] 上按 [PluginMemoryPoolCategory.VIDEO_PLAYBACK] 预留当前活跃视频播放池，
     * 模拟同会话输出池扩容（先预留新输出池再退役旧输出池）与关闭归还，并通过计入 `reservedVideoPlaybackBytes` 的
     * [DecoderRouter.resolveAvailableVideoPluginsForSession] 与 [DecoderRouter.resolveVideoPluginCandidates] 查询候选。
     * 预期结果：单参 `canReserve` 仍准确返回假以保护暂停双池串行交接，而计入可回收视频播放池后两个路由入口均完整保留活跃插件与替换插件；
     * 输出池扩容及关闭释放后总预留与视频播放分类预留字节数均精确归零。
     */
    @Test
    fun videoRouter_reclaimsActiveVideoPlaybackPoolBudgetForReplacementAndTrackReselection() {
        val activeComp = PluginComponentId("com.example.vid.active", "com.example.vid.active.Svc")
        val replaceComp = PluginComponentId("com.example.vid.replace", "com.example.vid.replace.Svc")
        val records =
            listOf(
                makeVideoRecord(activeComp, priority = 10, maxWidth = 3840, maxHeight = 2160, maxLevel = 13, supports10Bit = true),
                makeVideoRecord(replaceComp, priority = 20, maxWidth = 3840, maxHeight = 2160, maxLevel = 13, supports10Bit = true),
            )
        val av14k10 =
            Format
                .Builder()
                .setId("v_4k10")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.12M.10")
                .setWidth(3840)
                .setHeight(2160)
                .setColorInfo(ColorInfo.Builder().setLumaBitdepth(10).build())
                .build()

        val stdBudget = PluginMemoryBudgetGuard(PluginMemoryBudgetGuard.STANDARD_HOST_BUDGET_BYTES)
        val inputBytes =
            DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_COUNT.toLong() *
                DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES.toLong()
        val bytes1080p10 = checkNotNull(PluginSharedBufferPool.computeDefaultVideoPoolBytes(1920, 1080, 10))
        val bytes4k10 = checkNotNull(PluginSharedBufferPool.computeDefaultVideoPoolBytes(3840, 2160, 10))
        val outBytes1080p10 = bytes1080p10 - inputBytes
        val outBytes4k10 = bytes4k10 - inputBytes

        // 模拟先以 1080p 10-bit 连续播放池起步，再经历 reconfigureOutputPool 扩容至 4K 10-bit 并退役旧输出池
        assertTrue(stdBudget.tryReserve(bytes1080p10, PluginMemoryPoolCategory.VIDEO_PLAYBACK))
        assertTrue(stdBudget.tryReserve(outBytes4k10, PluginMemoryPoolCategory.VIDEO_PLAYBACK))
        stdBudget.release(outBytes1080p10, PluginMemoryPoolCategory.VIDEO_PLAYBACK)
        assertEquals(bytes4k10, stdBudget.currentReservedBytes)
        assertEquals(bytes4k10, stdBudget.reservedVideoPlaybackBytes)

        // 剩余预算不足以并存第二个 4K 10-bit 池（保护暂停逐帧双池检测）
        assertFalse(stdBudget.canReserve(bytes4k10))
        assertTrue(stdBudget.canReserve(bytes4k10, reclaimableBytes = stdBudget.reservedVideoPlaybackBytes))

        val router =
            DecoderRouter(
                eligiblePluginsProvider = { records },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = {
                    VideoRoutingPolicy(
                        pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE,
                        hardwareEnabled = false,
                    )
                },
                hasVideoPluginCapacity = { w, h, d ->
                    val needed = PluginSharedBufferPool.computeDefaultVideoPoolBytes(w, h, d)
                    needed != null &&
                        stdBudget.canReserve(
                            bytes = needed,
                            reclaimableBytes = stdBudget.reservedVideoPlaybackBytes,
                        )
                },
            )
        assertEquals(
            listOf(activeComp, replaceComp),
            router.resolveAvailableVideoPluginsForSession(av14k10).map { it.record.trustKey.component },
        )
        assertEquals(
            listOf(activeComp, replaceComp),
            router.resolveVideoPluginCandidates(av14k10).map { it.record.trustKey.component },
        )

        // 模拟关闭视频播放池（退役输入映射与扩容后的输出映射），验证分类预留精确归零
        stdBudget.release(inputBytes, PluginMemoryPoolCategory.VIDEO_PLAYBACK)
        stdBudget.release(outBytes4k10, PluginMemoryPoolCategory.VIDEO_PLAYBACK)
        assertEquals(0L, stdBudget.currentReservedBytes)
        assertEquals(0L, stdBudget.reservedVideoPlaybackBytes)

        // 32 MiB 低内存设备：已激活 1080p 10-bit 播放池（约 22.99 MiB）时同样必须保留活跃与替换插件
        val lowRamBudget = PluginMemoryBudgetGuard(PluginMemoryBudgetGuard.LOW_RAM_HOST_BUDGET_BYTES)
        assertTrue(lowRamBudget.tryReserve(bytes1080p10, PluginMemoryPoolCategory.VIDEO_PLAYBACK))
        assertFalse(lowRamBudget.canReserve(bytes1080p10))
        val av11080p10 =
            Format
                .Builder()
                .setId("v_1080p10")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.08M.10")
                .setWidth(1920)
                .setHeight(1080)
                .setColorInfo(ColorInfo.Builder().setLumaBitdepth(10).build())
                .build()
        val lowRamRouter =
            DecoderRouter(
                eligiblePluginsProvider = { records },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = {
                    VideoRoutingPolicy(
                        pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE,
                        hardwareEnabled = false,
                    )
                },
                hasVideoPluginCapacity = { w, h, d ->
                    val needed = PluginSharedBufferPool.computeDefaultVideoPoolBytes(w, h, d)
                    needed != null &&
                        lowRamBudget.canReserve(
                            bytes = needed,
                            reclaimableBytes = lowRamBudget.reservedVideoPlaybackBytes,
                        )
                },
            )
        assertEquals(
            listOf(activeComp, replaceComp),
            lowRamRouter.resolveAvailableVideoPluginsForSession(av11080p10).map { it.record.trustKey.component },
        )
        assertEquals(
            listOf(activeComp, replaceComp),
            lowRamRouter.resolveVideoPluginCandidates(av11080p10).map { it.record.trustKey.component },
        )
    }

    /**
     * 测试场景：宿主共享内存预算被暂停逐帧等非视频播放池（`OTHER`）及音频播放池占满，且当前无活跃视频播放池可回收。
     * 触发操作：在 128 MiB 预算守卫上分别以 [PluginMemoryPoolCategory.OTHER] 预留 80 MiB、以
     * [PluginMemoryPoolCategory.AUDIO_PLAYBACK] 预留 10 MiB，再调用 [DecoderRouter.resolveAvailableVideoPluginsForSession]
     * 与 [DecoderRouter.resolveVideoPluginCandidates] 评估 4K 10-bit 与 1080p 8-bit 视频格式。
     * 预期结果：非视频播放池占用不计入 `reservedVideoPlaybackBytes`，超预算的 4K 10-bit 被两个入口一致拒绝，
     * 而仍落入剩余 38 MiB 预算内的 1080p 8-bit 正常放行。
     */
    @Test
    fun videoRouter_rejectsOverBudgetVideoWhenOccupiedByNonVideoPlaybackPools() {
        val comp = PluginComponentId("com.example.vid.nonplay", "com.example.vid.nonplay.Svc")
        val rec = makeVideoRecord(comp, priority = 10, maxWidth = 3840, maxHeight = 2160, maxLevel = 13, supports10Bit = true)
        val budget = PluginMemoryBudgetGuard(PluginMemoryBudgetGuard.STANDARD_HOST_BUDGET_BYTES)
        val pausePoolBytes = 80L * 1024L * 1024L
        val audioPoolBytes = 10L * 1024L * 1024L
        assertTrue(budget.tryReserve(pausePoolBytes, PluginMemoryPoolCategory.OTHER))
        assertTrue(budget.tryReserve(audioPoolBytes, PluginMemoryPoolCategory.AUDIO_PLAYBACK))
        assertEquals(0L, budget.reservedVideoPlaybackBytes)
        assertEquals(audioPoolBytes, budget.reservedAudioPlaybackBytes)

        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = {
                    VideoRoutingPolicy(
                        pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE,
                        hardwareEnabled = false,
                    )
                },
                hasVideoPluginCapacity = { w, h, d ->
                    val needed = PluginSharedBufferPool.computeDefaultVideoPoolBytes(w, h, d)
                    needed != null &&
                        budget.canReserve(
                            bytes = needed,
                            reclaimableBytes = budget.reservedVideoPlaybackBytes,
                        )
                },
            )

        val av14k10 =
            Format
                .Builder()
                .setId("v_4k10_oob")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.12M.10")
                .setWidth(3840)
                .setHeight(2160)
                .setColorInfo(ColorInfo.Builder().setLumaBitdepth(10).build())
                .build()
        val av11080p8 =
            Format
                .Builder()
                .setId("v_1080p8_ok")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.08M.08")
                .setWidth(1920)
                .setHeight(1080)
                .build()

        assertTrue("无活跃视频播放池可回收时，超预算 4K 10-bit 必须被会话菜单拒绝", router.resolveAvailableVideoPluginsForSession(av14k10).isEmpty())
        assertTrue("无活跃视频播放池可回收时，超预算 4K 10-bit 必须被选路候选拒绝", router.resolveVideoPluginCandidates(av14k10).isEmpty())
        assertEquals(
            listOf(comp),
            router.resolveVideoPluginCandidates(av11080p8).map { it.record.trustKey.component },
        )
    }

    /**
     * 测试场景：`P4-05` 单并发上限（`maxConcurrentSessions = 1`）跨轨竞争降级与视频媒体信息格式化。
     * 触发操作：先为组件占满唯一连接槽，再由另一轨道调用 `connectAndVerify(enforceConcurrencyLimit = true)`，并校验视频媒体信息格式化。
     * 预期结果：后打开轨道收到 `RESOURCE_EXHAUSTED`（不增加崩溃计数、不打断已有连接），可优雅降级下一候选；媒体信息完整呈现视频插件版本、像素格式、色彩信息与回退原因。
     */
    @Test
    fun concurrencyLimitOne_returnsResourceExhaustedWithoutFaultAndFormatsVideoMediaInfo() {
        val comp = PluginComponentId("com.example.single", "com.example.single.Svc")
        val desc =
            DiscoveredPluginDescriptor(
                component = comp,
                displayName = "Single Session Plugin",
                versionName = "2.1.0",
                versionCode = 2L,
                signingCertSha256s = setOf("b".repeat(64)),
                minProtocolMajor = 1,
                maxProtocolMajor = 1,
                protocolMinor = 0,
                complianceIssues = emptySet(),
                sourceApkPath = "",
            )
        val discovery =
            object : PluginDiscoverySource {
                override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> = listOf(desc)

                override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? =
                    desc.takeIf { it.component == component }
            }
        val trustStore = NoBackupPluginTrustStore(File(tempFolder.newFolder(), "trust_single.json"))
        val registry = PluginRegistryManager(discovery, trustStore)
        val connMgr =
            PluginConnectionManager(
                registryManager = registry,
                binderConnector =
                    IsolatedPluginBinderConnector { _, _, _, _ ->
                        IsolatedBindTransportResult.Connected(createSingleSessionFakeBinder(), unbind = {})
                    },
            )
        try {
            registry.reconcileInstalledPlugins()
            registry.authorizePlugin(comp)
            // 先执行一次自检写入 effectiveMaxConcurrentSessions = 1 快照
            val probe = connMgr.connectAndVerify(comp)
            assertTrue(probe is PluginConnectOutcome.Success)
            (probe as PluginConnectOutcome.Success).connection.close()

            // 第一条轨道占用唯一并发连接
            val first = connMgr.connectAndVerify(comp, enforceConcurrencyLimit = true)
            assertTrue(first is PluginConnectOutcome.Success)
            val firstConn = (first as PluginConnectOutcome.Success).connection
            assertEquals(1, connMgr.activeConnectionCountFor(comp))

            // 第二条轨道竞争同一插件 -> 优雅返回 RESOURCE_EXHAUSTED，绝不中断第一条连接且不记崩溃
            val second = connMgr.connectAndVerify(comp, enforceConcurrencyLimit = true)
            assertTrue(second is PluginConnectOutcome.Failure)
            assertEquals(PluginBindFailureReason.RESOURCE_EXHAUSTED, (second as PluginConnectOutcome.Failure).reason)
            assertFalse(firstConn.isClosed)
            assertEquals(0, checkNotNull(registry.getTrustedRecord(comp)).consecutiveFailureCount)
            firstConn.close()
        } finally {
            connMgr.close()
        }

        // 校验阶段 4 视频插件媒体信息格式化
        val videoPluginInfo =
            ActiveDecoderInfo(
                videoSourceCodec = "video/av01 (av01.0.08M.08)",
                videoDecoderName = "Plugin (Reference dav1d AV1)",
                videoIsPlugin = true,
                videoPluginVersion = "1.0.0-ref",
                videoPixelFormatLabel = "YUV420P (8-bit)",
                videoColorInfoLabel = "BT.709 · Limited",
                videoRenderPath = "OpenGL ES 2.0",
                videoColorOutputPath = "插件解码 · OpenGL ES 2.0 SDR",
                videoFallbackReason = "芯片硬件解码异常，已自动退避至软件解码",
            )
        val lines = HybridDecodePolicy.formatDecoderPipelineLines(videoPluginInfo)
        assertTrue(lines.any { it.contains("插件版本 1.0.0-ref") && it.contains("YUV420P (8-bit)") && it.contains("BT.709 · Limited") })
        assertTrue(lines.any { it.contains("视频回退原因：芯片硬件解码异常") })

        // 校验可备份偏好编解码器同步涵盖视频排序与格式首选的未授权检测与清理
        val prefs =
            DecoderPluginPreferences(
                policy = DecoderPluginPolicy.FORMAT_PREFERRED,
                videoPluginOrder = listOf(comp.flattenedKey),
                videoFormatPreferred = mapOf(MimeTypes.VIDEO_AV1 to PluginPreferenceCodec.encodePluginBackendKey(comp)),
            )
        val unauth = PluginPreferenceCodec.findUnauthorizedReferences(prefs, emptySet())
        assertEquals(1, unauth.size)
        val cleaned = PluginPreferenceCodec.removePluginReferences(prefs, setOf(comp.flattenedKey))
        assertTrue(cleaned.videoPluginOrder.isEmpty() && cleaned.videoFormatPreferred.isEmpty())
    }

    private fun makeVideoRecord(
        comp: PluginComponentId,
        priority: Int,
        maxWidth: Int,
        maxHeight: Int,
        maxLevel: Int = 0,
        supports10Bit: Boolean = false,
    ): TrustedPluginRecord {
        val features =
            DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE or
                (if (supports10Bit) DecoderPluginContract.FEATURE_VIDEO_10BIT_DECODE else 0L)
        val bitDepths = (1 shl 8) or (if (supports10Bit) 1 shl 10 else 0)
        val pixelFormats =
            (1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P) or
                (if (supports10Bit) 1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE else 0)
        return TrustedPluginRecord(
            trustKey = PluginTrustKey(comp, setOf("cert")),
            enabled = true,
            priority = priority,
            installedVersionCode = 1L,
            capabilitySnapshot =
                PluginCapabilitiesSnapshot(
                    versionCode = 1L,
                    negotiatedMajor = 1,
                    negotiatedMinor = 0,
                    negotiatedFeatures = features,
                    effectiveMaxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                    effectiveMaxConcurrentSessions = 2,
                    nativeLibraryAbi = "arm64-v8a",
                    engineSummary = "fake-dav1d",
                    codecs =
                        listOf(
                            PluginCodecSnapshot(
                                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                                mimeType = MimeTypes.VIDEO_AV1,
                                codecDisplayName = comp.packageName,
                                supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                                maxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                                maxConcurrentSessions = 2,
                                maxAudioChannels = 0,
                                supportedPcmEncodings = 0,
                                maxVideoWidth = maxWidth,
                                maxVideoHeight = maxHeight,
                                supportedBitDepths = bitDepths,
                                supportedPixelFormats = pixelFormats,
                                supportsHdrMetadata = supports10Bit,
                                supportsFrameStep = false,
                                maxVideoProfile = 0,
                                maxVideoLevel = maxLevel,
                            ),
                        ),
                    verifiedAtEpochMs = 1_000L,
                ),
        )
    }

    private fun createSingleSessionFakeBinder(): android.os.IBinder {
        lateinit var proxy: android.os.IBinder
        val impl =
            object : IDecoderPlugin {
                override fun asBinder(): android.os.IBinder = proxy

                override fun handshake(request: PluginHandshakeRequest): PluginHandshakeResult =
                    PluginHandshakeResult(
                        errorCode = DecoderPluginContract.ERROR_NONE,
                        negotiatedMajor = 1,
                        negotiatedMinor = 0,
                        negotiatedFeatures = DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE,
                        pluginVersionName = "2.1.0",
                        pluginVersionCode = 2L,
                        effectiveMaxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                        effectiveMaxConcurrentSessions = 1,
                        isolatedPid = 1001,
                        isolatedUid = 99001,
                        selfCheckSummary = "ok",
                        echoedNonce = request.handshakeNonce,
                    )

                override fun getCapabilities(): PluginCapabilities =
                    PluginCapabilities(
                        codecs =
                            listOf(
                                CodecCapability(
                                    mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                                    mimeType = MimeTypes.VIDEO_AV1,
                                    codecDisplayName = "Single AV1",
                                    supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                                    maxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                                    maxConcurrentSessions = 1,
                                    maxVideoWidth = 1920,
                                    maxVideoHeight = 1080,
                                    supportedBitDepths = 1 shl 8,
                                    supportedPixelFormats = 1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P,
                                ),
                            ),
                        nativeLibraryAbi = "arm64-v8a",
                        engineSummary = "single",
                    )

                override fun createSession(
                    config: com.unscientificjszhai.justplayer.plugin.protocol.DecoderSessionConfig?,
                    inputMemory: android.os.SharedMemory?,
                    outputMemory: android.os.SharedMemory?,
                    callback: com.unscientificjszhai.justplayer.plugin.protocol.IDecoderCallback?,
                ): com.unscientificjszhai.justplayer.plugin.protocol.IDecoderSession? = null
            }
        proxy =
            Proxy.newProxyInstance(
                android.os.IBinder::class.java.classLoader,
                arrayOf(android.os.IBinder::class.java),
            ) { _, method, _ ->
                when (method.name) {
                    "queryLocalInterface" -> impl
                    "isBinderAlive", "pingBinder", "unlinkToDeath" -> true
                    "getInterfaceDescriptor" -> IDecoderPlugin.DESCRIPTOR
                    else -> null
                }
            } as android.os.IBinder
        return proxy
    }

    /**
     * 测试场景：视频插件渲染器持有等待呈现时钟的 `pendingFrame`（合法租约）期间，管理线程并发禁用插件并终止底层会话。
     * 触发操作：驱动带真实 [PluginSessionStateMachine] 的视频句柄先输出首帧与挂起的第 2 帧（`ptsUs = 200_000us`，早于呈现时钟而滞留 `pendingFrame`），
     * 随后触发 `stateMachine.terminateOnce("plugin_connection_closed")` 并入队 `ERROR_UNAUTHORIZED_CALLER`，再推进 `render` 与释放渲染器。
     * 预期结果：释放 `pendingFrame` 历史合法租约时 `invalidDescriptorsRejected` 严格保持为 0，
     * `onBackendFailed` 绝不上报 `INVALID_SHARED_DESCRIPTOR` 且注册表不会被隔离。
     */
    @Test
    fun pluginVideoRenderer_disablingWhileHoldingPendingFrameDoesNotReportInvalidDescriptor() {
        val comp = PluginComponentId("com.example.vid.disable", "com.example.vid.disable.Svc")
        val rec = makeVideoRecord(comp, priority = 1, maxWidth = 1920, maxHeight = 1080, maxLevel = 13)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = {
                    VideoRoutingPolicy(
                        pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE,
                        hardwareEnabled = false,
                        userPluginOrder = listOf(comp),
                    )
                },
            )
        val slotBytes = DecoderPluginContract.computeYuv420SlotBytes(320, 240, 8)
        val sm =
            PluginSessionStateMachine(
                sessionToken = "tok_v_hold",
                inputTracker = SlotLeasePoolTracker("tok_v_hold", 1, 2, 1024),
                outputTracker = SlotLeasePoolTracker("tok_v_hold", 2, 3, slotBytes),
            ).apply {
                check(markConfigured() && markRunning())
            }
        val queue = LinkedBlockingQueue<PluginSessionEvent>()
        val handle =
            StateMachineBackedVideoHandle(
                comp,
                sm,
                queue,
                width = 320,
                height = 240,
                outputSlotSizeBytes = slotBytes,
            )
        val failedCategories = mutableListOf<PluginFailureCategory>()
        val renderedPts = mutableListOf<Long>()
        val sink =
            object : SoftwareVideoFrameSink {
                override fun renderSoftwareFrame(nativeDecoderHandle: Long): SoftwareFrameRenderResult =
                    SoftwareFrameRenderResult.RENDERED

                override fun renderPluginVideoFrame(frame: ValidatedPluginVideoFrame): SoftwareFrameRenderResult {
                    renderedPts += frame.ptsUs
                    return SoftwareFrameRenderResult.RENDERED
                }
            }
        val renderer =
            PluginVideoRenderer(
                eventHandler = null,
                eventListener = null,
                router = router,
                sessionOpener = PluginVideoSessionOpener { _, _, _, _ -> PluginVideoOpenResult.Opened(handle) },
                frameSink = sink,
                onBackendFailed = { _, _, _, _, cat, _ -> failedCategories += cat },
            )
        renderer.init(0, PlayerId.UNSET, FakeVideoJvmClock())
        val fmt =
            Format
                .Builder()
                .setId("v_dis")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.04M.08")
                .setWidth(320)
                .setHeight(240)
                .build()
        val stream =
            FakeVideoSampleStream(
                fmt,
                listOf(
                    Triple(byteArrayOf(1, 2, 3), 0L, true),
                    Triple(byteArrayOf(4, 5, 6), 200_000L, false),
                    Triple(byteArrayOf(7, 8, 9), 240_000L, false),
                ),
            )
        renderer.enable(
            RendererConfiguration.DEFAULT,
            arrayOf(fmt),
            stream,
            0L,
            false,
            true,
            0L,
            0L,
            MediaSource.MediaPeriodId("vp_dis"),
        )
        renderer.start()
        // 先产出第 1 帧（立刻呈现）与第 2 帧（PTS=200ms > 0ms + 30ms，滞留在 pendingFrame 等待呈现时钟）
        handle.emitValidVideoFrame(slotIndex = 0, leaseSeq = 1L, ptsUs = 0L)
        handle.emitValidVideoFrame(slotIndex = 1, leaseSeq = 2L, ptsUs = 200_000L)
        renderer.render(0L, 0L)
        assertEquals("首帧应已呈现，第 2 帧应挂起在 pendingFrame 中", listOf(0L), renderedPts)

        // 并发禁用插件：终止真实状态机废弃共享池，同时向队列投递唯一终止 Error
        sm.terminateOnce("plugin_connection_closed")
        queue.offer(PluginSessionEvent.Error(1L, DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER, "plugin_connection_closed"))

        // 推进渲染循环触发错误处理并释放 pendingFrame，随后正常停用释放渲染器
        runCatching { renderer.render(200_000L, 0L) }
        renderer.stop()
        renderer.disable()
        renderer.release()

        assertEquals("视频持帧期间禁用插件释放历史租约不得递增 invalidDescriptorsRejected", 0L, sm.invalidDescriptorsRejected)
        assertTrue(
            "视频持帧期间禁用插件绝不得误报 INVALID_SHARED_DESCRIPTOR，实际=$failedCategories",
            PluginFailureCategory.INVALID_SHARED_DESCRIPTOR !in failedCategories,
        )
    }

    /**
     * 测试场景：视频插件渲染器持有等待呈现时钟的 `pendingFrame`（`ptsUs = 200_000us`），且样本流仍有待提交压缩包。
     * 触发操作：在时钟仍早于呈现时间（`10_000us`，`drainAndPresentOnce` 会跳过 `pollEvent`）时，分别模拟宿主并发禁用
     * （`plugin_connection_closed`）与远端隔离进程意外死亡（`remote_isolated_process_died`）并驱动 `render(10_000L, 0L)`。
     * 预期结果：宿主并发禁用导致 `submitPacket` 返回 `INVALID_STATE` 时归类为 [PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL]
     * 且非法描述符计数为 0；远端真实死亡对照继续归类为 [PluginFailureCategory.CRASH_OR_TIMEOUT]。
     */
    @Test
    fun pluginVideoRenderer_disablingWhilePendingFrameAwaitsClockClassifiesSubmitInvalidStateAsBenign() {
        val comp = PluginComponentId("com.example.vid.rapid", "com.example.vid.rapid.Svc")
        val rec = makeVideoRecord(comp, priority = 1, maxWidth = 1920, maxHeight = 1080, maxLevel = 13)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = {
                    VideoRoutingPolicy(
                        pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE,
                        hardwareEnabled = false,
                        userPluginOrder = listOf(comp),
                    )
                },
            )
        val slotBytes = DecoderPluginContract.computeYuv420SlotBytes(320, 240, 8)
        val fmt =
            Format
                .Builder()
                .setId("v_rapid")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.04M.08")
                .setWidth(320)
                .setHeight(240)
                .build()

        fun runPendingFrameSubmitCase(
            token: String,
            terminationReason: String,
            enqueueErrorCode: Int?,
        ): Pair<Long, List<PluginFailureCategory>> {
            val sm =
                PluginSessionStateMachine(
                    sessionToken = token,
                    inputTracker = SlotLeasePoolTracker(token, 1, 2, 1024),
                    outputTracker = SlotLeasePoolTracker(token, 2, 3, slotBytes),
                ).apply {
                    check(markConfigured() && markRunning())
                }
            val queue = LinkedBlockingQueue<PluginSessionEvent>()
            val handle = StateMachineBackedVideoHandle(comp, sm, queue, width = 320, height = 240, outputSlotSizeBytes = slotBytes)
            val failed = mutableListOf<PluginFailureCategory>()
            val sink =
                object : SoftwareVideoFrameSink {
                    override fun renderSoftwareFrame(nativeDecoderHandle: Long): SoftwareFrameRenderResult =
                        SoftwareFrameRenderResult.RENDERED

                    override fun renderPluginVideoFrame(frame: ValidatedPluginVideoFrame): SoftwareFrameRenderResult =
                        SoftwareFrameRenderResult.RENDERED
                }
            val renderer =
                PluginVideoRenderer(
                    eventHandler = null,
                    eventListener = null,
                    router = router,
                    sessionOpener = PluginVideoSessionOpener { _, _, _, _ -> PluginVideoOpenResult.Opened(handle) },
                    frameSink = sink,
                    onBackendFailed = { _, _, _, _, cat, _ -> failed += cat },
                )
            renderer.init(0, PlayerId.UNSET, FakeVideoJvmClock())
            val stream =
                FakeVideoSampleStream(
                    fmt,
                    listOf(
                        Triple(byteArrayOf(1, 2, 3), 0L, true),
                        Triple(byteArrayOf(4, 5, 6), 40_000L, false),
                        Triple(byteArrayOf(7, 8, 9), 80_000L, false),
                        Triple(byteArrayOf(10, 11, 12), 120_000L, false),
                        Triple(byteArrayOf(13, 14, 15), 160_000L, false),
                        Triple(byteArrayOf(16, 17, 18), 200_000L, false),
                    ),
                )
            renderer.enable(
                RendererConfiguration.DEFAULT,
                arrayOf(fmt),
                stream,
                0L,
                false,
                true,
                0L,
                0L,
                MediaSource.MediaPeriodId("vp_rapid"),
            )
            renderer.start()
            handle.emitValidVideoFrame(slotIndex = 0, leaseSeq = 1L, ptsUs = 0L)
            handle.emitValidVideoFrame(slotIndex = 1, leaseSeq = 2L, ptsUs = 200_000L)
            // 先执行一次 render(0L, 0L)：首帧呈现，第 2 帧滞留 pendingFrame 等待呈现时钟，且样本流仍有剩余输入包
            renderer.render(0L, 0L)

            sm.terminateOnce(terminationReason)
            if (enqueueErrorCode != null) {
                queue.offer(PluginSessionEvent.Error(1L, enqueueErrorCode, terminationReason))
            }
            // 在时钟 10ms（仍早于 pendingFrame 200ms）推进：drainAndPresentOnce 跳过 pollEvent，feedInputOnce 命中 INVALID_STATE
            runCatching { renderer.render(10_000L, 0L) }
            renderer.stop()
            renderer.disable()
            renderer.release()
            return sm.invalidDescriptorsRejected to failed
        }

        val (benignRejected, benignFailed) =
            runPendingFrameSubmitCase(
                token = "tok_v_rapid_benign",
                terminationReason = "plugin_connection_closed",
                enqueueErrorCode = DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER,
            )
        assertEquals("持帧期间主动禁用不得误增非法描述符计数", 0L, benignRejected)
        assertEquals(
            "持帧跳过 pollEvent 触发 submitPacket=INVALID_STATE 时宿主禁用必须归类为 BENIGN_STOP_OR_UNINSTALL",
            listOf(PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL),
            benignFailed,
        )

        val (_, crashFailed) =
            runPendingFrameSubmitCase(
                token = "tok_v_rapid_crash",
                terminationReason = "remote_isolated_process_died",
                enqueueErrorCode = DecoderPluginContract.ERROR_DECODER_INTERNAL,
            )
        assertEquals(
            "持帧期间远端真实死亡导致 submitPacket=INVALID_STATE 必须保持归类为 CRASH_OR_TIMEOUT",
            listOf(PluginFailureCategory.CRASH_OR_TIMEOUT),
            crashFailed,
        )
    }

    /**
     * 测试场景：视频渲染器持有等待呈现时钟的 `pendingFrame` 时，状态机先因远端回传越界描述符拒绝了一次输出
     * （`invalidDescriptorsRejected == 1`），紧接着宿主禁用插件并关闭共享池。
     * 触发操作：分别在到点呈现（`200_000us`，命中 `withOutputPoolPinned == null`）与早于呈现时钟
     * （`10_000us`，命中 `submitPacket == INVALID_STATE`）两种调度时机下推进 `render`。
     * 预期结果：两种调度路径均不得被后续关闭快照降级为 `BENIGN_STOP_OR_UNINSTALL`，必须优先上报
     * [PluginFailureCategory.INVALID_SHARED_DESCRIPTOR] 触发立即隔离。
     */
    @Test
    fun pluginVideoRenderer_rejectedInvalidDescriptorWhileHoldingPendingFrameIsNotMaskedByDisable() {
        val comp = PluginComponentId("com.example.vid.badthenclose", "com.example.vid.badthenclose.Svc")
        val rec = makeVideoRecord(comp, priority = 1, maxWidth = 1920, maxHeight = 1080, maxLevel = 13)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(rec) },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = {
                    VideoRoutingPolicy(
                        pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE,
                        hardwareEnabled = false,
                        userPluginOrder = listOf(comp),
                    )
                },
            )
        val slotBytes = DecoderPluginContract.computeYuv420SlotBytes(320, 240, 8)
        val fmt =
            Format
                .Builder()
                .setId("v_bad_close")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.04M.08")
                .setWidth(320)
                .setHeight(240)
                .build()

        fun runCase(
            token: String,
            renderPosAfterDisableUs: Long,
        ) {
            val sm =
                PluginSessionStateMachine(
                    sessionToken = token,
                    inputTracker = SlotLeasePoolTracker(token, 1, 2, 1024),
                    outputTracker = SlotLeasePoolTracker(token, 2, 3, slotBytes),
                ).apply {
                    check(markConfigured() && markRunning())
                }
            val queue = LinkedBlockingQueue<PluginSessionEvent>()
            val handle = StateMachineBackedVideoHandle(comp, sm, queue, width = 320, height = 240, outputSlotSizeBytes = slotBytes)
            val failed = mutableListOf<PluginFailureCategory>()
            val sink =
                object : SoftwareVideoFrameSink {
                    override fun renderSoftwareFrame(nativeDecoderHandle: Long): SoftwareFrameRenderResult =
                        SoftwareFrameRenderResult.RENDERED

                    override fun renderPluginVideoFrame(frame: ValidatedPluginVideoFrame): SoftwareFrameRenderResult =
                        SoftwareFrameRenderResult.RENDERED
                }
            val renderer =
                PluginVideoRenderer(
                    eventHandler = null,
                    eventListener = null,
                    router = router,
                    sessionOpener = PluginVideoSessionOpener { _, _, _, _ -> PluginVideoOpenResult.Opened(handle) },
                    frameSink = sink,
                    onBackendFailed = { _, _, _, _, cat, _ -> failed += cat },
                )
            renderer.init(0, PlayerId.UNSET, FakeVideoJvmClock())
            val stream =
                FakeVideoSampleStream(
                    fmt,
                    listOf(
                        Triple(byteArrayOf(1, 2, 3), 0L, true),
                        Triple(byteArrayOf(4, 5, 6), 40_000L, false),
                        Triple(byteArrayOf(7, 8, 9), 80_000L, false),
                        Triple(byteArrayOf(10, 11, 12), 120_000L, false),
                        Triple(byteArrayOf(13, 14, 15), 160_000L, false),
                        Triple(byteArrayOf(16, 17, 18), 200_000L, false),
                    ),
                )
            renderer.enable(
                RendererConfiguration.DEFAULT,
                arrayOf(fmt),
                stream,
                0L,
                false,
                true,
                0L,
                0L,
                MediaSource.MediaPeriodId("vp_bad_close"),
            )
            renderer.start()
            handle.emitValidVideoFrame(slotIndex = 0, leaseSeq = 1L, ptsUs = 0L)
            handle.emitValidVideoFrame(slotIndex = 1, leaseSeq = 2L, ptsUs = 200_000L)
            renderer.render(0L, 0L)

            // 持帧期间远端注入越界槽位描述符（slotIndex=3 越界），状态机先拒绝并记为 1
            runCatching { handle.emitValidVideoFrame(slotIndex = 3, leaseSeq = 3L, ptsUs = 300_000L) }
            assertEquals(1L, sm.invalidDescriptorsRejected)

            // 紧接着并发禁用关闭会话
            sm.terminateOnce("plugin_connection_closed")
            queue.offer(PluginSessionEvent.Error(1L, DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER, "plugin_connection_closed"))

            runCatching { renderer.render(renderPosAfterDisableUs, 0L) }
            renderer.stop()
            renderer.disable()
            renderer.release()

            assertEquals(1L, sm.invalidDescriptorsRejected)
            assertEquals(
                "持帧期间已拒绝非法描述符不得被后续关闭掩盖（pos=$renderPosAfterDisableUs）",
                listOf(PluginFailureCategory.INVALID_SHARED_DESCRIPTOR),
                failed,
            )
        }

        runCase(token = "tok_v_bad_at_present", renderPosAfterDisableUs = 200_000L)
        runCase(token = "tok_v_bad_before_present", renderPosAfterDisableUs = 10_000L)
    }

    /** 基于真实 [PluginSessionStateMachine] 的假视频会话句柄，用于验证持帧期间并发禁用不误增非法描述符计数。 */
    private class StateMachineBackedVideoHandle(
        override val component: PluginComponentId,
        private val sm: PluginSessionStateMachine,
        private val queue: LinkedBlockingQueue<PluginSessionEvent>,
        private val width: Int,
        private val height: Int,
        override val outputSlotSizeBytes: Int,
    ) : PluginVideoSessionHandle {
        override val pluginVersionCode: Long = 1L
        override val sessionId: String = sm.outputTracker.sessionToken
        override val decoderDisplayName: String = "Plugin (SM AV1)"
        override val outputPoolId: Int = 2
        override val outputSlotCount: Int = 3
        override val outputPoolCapacityBytes: Int = outputSlotSizeBytes * outputSlotCount
        override val activeGeneration: Long
            get() = sm.activeGeneration
        override val terminationInfo: PluginSessionTermination?
            get() = sm.terminationInfo

        fun emitValidVideoFrame(
            slotIndex: Int,
            leaseSeq: Long,
            ptsUs: Long,
        ) {
            val strideY = DecoderPluginContract.align64(width.toLong()).toInt()
            val strideUv = DecoderPluginContract.align64(((width + 1) / 2).toLong()).toInt()
            val yBytes = strideY * height
            val uvBytes = strideUv * ((height + 1) / 2)
            val desc =
                OutputBufferDescriptor(
                    poolId = outputPoolId,
                    slotIndex = slotIndex,
                    offsetBytes = slotIndex * outputSlotSizeBytes,
                    lengthBytes = yBytes + uvBytes * 2,
                    ptsUs = ptsUs,
                    flags = 0,
                    generation = sm.activeGeneration,
                    leaseSeq = leaseSeq,
                    width = width,
                    height = height,
                    bitDepth = 8,
                    strideY = strideY,
                    strideUV = strideUv,
                    pixelFormat = DecoderPluginContract.PIXEL_FORMAT_YUV420P,
                    colorSpace = DecoderPluginContract.COLOR_SPACE_BT709,
                    colorRange = DecoderPluginContract.COLOR_RANGE_LIMITED,
                    colorTransfer = DecoderPluginContract.COLOR_TRANSFER_SDR,
                    formatVersion = 1,
                    frameSeq = leaseSeq,
                    planeOffsetY = 0,
                    planeOffsetU = yBytes,
                    planeOffsetV = yBytes + uvBytes,
                    codedWidth = width,
                    codedHeight = height,
                )
            queue.offer(checkNotNull(sm.handleOutputReady(sessionId, desc)))
        }

        override fun submitPacket(
            packetBytes: ByteArray,
            ptsUs: Long,
            flags: Int,
        ): PluginSubmitOutcome =
            if (sm.currentState == PluginSessionState.CLOSED) {
                PluginSubmitOutcome.INVALID_STATE
            } else {
                PluginSubmitOutcome.SUBMITTED
            }

        override fun pollEvent(timeoutMs: Long): PluginSessionEvent? = queue.poll()

        override fun sliceOutputRegionReadOnly(
            slotIndex: Int,
            absOffsetInPool: Int,
            lengthBytes: Int,
        ): ByteBuffer? =
            if (sm.currentState == PluginSessionState.CLOSED) null else ByteBuffer.allocateDirect(lengthBytes)

        override fun <T> withOutputPoolPinned(block: () -> T): T? =
            if (sm.currentState == PluginSessionState.CLOSED) null else block()

        override fun releaseOutputLease(lease: BufferSlotLease): Boolean = sm.releaseOutputLease(lease)

        override fun flush(): Long = sm.beginFlush()

        override fun drain(): Long = sm.beginDrain()

        override fun setPaused(paused: Boolean) = sm.setPaused(paused)

        override fun diagnoseProgress(): PluginProgressDiagnosis = sm.diagnoseProgress()

        override fun invalidDescriptorCount(): Long = sm.invalidDescriptorsRejected

        override fun close() {
            sm.terminateOnce("closed")
        }
    }

    /** 假视频样本流：先返回格式，再依次吐出预设压缩包与 EOS。 */
    private class FakeVideoSampleStream(
        private val format: Format,
        private val packets: List<Triple<ByteArray, Long, Boolean>>,
    ) : SampleStream {
        private var formatRead = false
        private var index = 0

        override fun isReady(): Boolean = true

        override fun maybeThrowError() = Unit

        override fun readData(
            formatHolder: FormatHolder,
            buffer: DecoderInputBuffer,
            readFlags: Int,
        ): Int {
            if (!formatRead || (readFlags and SampleStream.FLAG_REQUIRE_FORMAT) != 0) {
                formatRead = true
                formatHolder.format = format
                return C.RESULT_FORMAT_READ
            }
            if (index >= packets.size) {
                buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
                return C.RESULT_BUFFER_READ
            }
            val (bytes, ptsUs, isKey) = packets[index++]
            buffer.ensureSpaceForWrite(bytes.size)
            buffer.data?.put(bytes)
            buffer.timeUs = ptsUs
            if (isKey) buffer.addFlag(C.BUFFER_FLAG_KEY_FRAME)
            return C.RESULT_BUFFER_READ
        }

        override fun skipData(positionUs: Long): Int = 0
    }

    /** 假视频插件会话句柄：按 PTS 排序延迟重排输出、支持 drain 吐尾帧、同会话热替换扩容与精确租约重复归还检测。 */
    private class FakeVideoSessionHandle(
        override val component: PluginComponentId,
        private var width: Int,
        private var height: Int,
        override var outputPoolId: Int,
        private val supportsInPlaceReconfigure: Boolean = false,
    ) : PluginVideoSessionHandle {
        override val pluginVersionCode: Long = 1L
        override val sessionId: String = "fake_v_$outputPoolId"
        override val decoderDisplayName: String = "Plugin (Fake AV1)"
        override val outputSlotCount: Int = 3
        override var outputSlotSizeBytes: Int = DecoderPluginContract.computeYuv420SlotBytes(width, height, 8)
        override val outputPoolCapacityBytes: Int
            get() = outputSlotSizeBytes * outputSlotCount
        override var activeGeneration: Long = 1L

        private val queue = LinkedBlockingQueue<PluginSessionEvent>()
        private val reorderBuf = mutableListOf<Long>()
        private val activeLeases = linkedSetOf<BufferSlotLease>()
        private val pendingAfterReconfigurePts = mutableListOf<Long>()
        private var currentFormatVersion = 1
        private var seqCounter = 0L
        val releasedLeases = mutableListOf<BufferSlotLease>()
        var duplicateReleaseAttempts = 0
        var reconfigureCalls = 0
        var closed = false

        fun enqueueFormatChanged(
            width: Int,
            height: Int,
            formatVersion: Int,
            requiredOutputSlotBytes: Int = 0,
        ) {
            currentFormatVersion = formatVersion
            queue.offer(
                PluginSessionEvent.FormatChanged(
                    activeGeneration,
                    DecodedFormatInfo(
                        mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                        width = width,
                        height = height,
                        bitDepth = 8,
                        pixelFormat = DecoderPluginContract.PIXEL_FORMAT_YUV420P,
                        formatVersion = formatVersion,
                        codedWidth = width,
                        codedHeight = height,
                        requiredOutputSlotBytes = requiredOutputSlotBytes,
                    ),
                ),
            )
        }

        fun enqueuePendingReconfigureKeyframe(
            newW: Int,
            newH: Int,
            keyframePtsUs: Long,
            interPtsUs: Long,
            formatVersion: Int,
        ) {
            pendingAfterReconfigurePts += keyframePtsUs
            pendingAfterReconfigurePts += interPtsUs
            enqueueFormatChanged(width = newW, height = newH, formatVersion = formatVersion)
        }

        override fun reconfigureOutputPool(
            width: Int,
            height: Int,
            requiredSlotBytes: Int,
        ): Boolean {
            if (!supportsInPlaceReconfigure) return false
            reconfigureCalls++
            this.width = width
            this.height = height
            this.outputPoolId += 1
            val defaultSlot = DecoderPluginContract.computeYuv420SlotBytes(width, height, 8)
            this.outputSlotSizeBytes = maxOf(defaultSlot, requiredSlotBytes)
            val toEmit = pendingAfterReconfigurePts.toList()
            pendingAfterReconfigurePts.clear()
            toEmit.forEach { emitFrame(it) }
            return true
        }

        override fun submitPacket(
            packetBytes: ByteArray,
            ptsUs: Long,
            flags: Int,
        ): PluginSubmitOutcome {
            reorderBuf += ptsUs
            reorderBuf.sort()
            // 保留 1 帧模拟 B-frame 重排延迟
            if (reorderBuf.size >= 2) {
                emitFrame(reorderBuf.removeAt(0))
            }
            return PluginSubmitOutcome.SUBMITTED
        }

        override fun pollEvent(timeoutMs: Long): PluginSessionEvent? = queue.poll()

        override fun sliceOutputRegionReadOnly(
            slotIndex: Int,
            absOffsetInPool: Int,
            lengthBytes: Int,
        ): ByteBuffer = ByteBuffer.allocateDirect(lengthBytes)

        override fun releaseOutputLease(lease: BufferSlotLease): Boolean {
            if (!activeLeases.remove(lease)) {
                duplicateReleaseAttempts++
                return false
            }
            releasedLeases += lease
            return true
        }

        override fun flush(): Long {
            activeGeneration++
            reorderBuf.clear()
            queue.offer(PluginSessionEvent.FlushCompleted(activeGeneration))
            return activeGeneration
        }

        override fun drain(): Long {
            reorderBuf.sort()
            while (reorderBuf.isNotEmpty()) {
                emitFrame(reorderBuf.removeAt(0))
            }
            queue.offer(PluginSessionEvent.EndOfStream(activeGeneration, seqCounter))
            return activeGeneration
        }

        override fun setPaused(paused: Boolean) = Unit

        override fun diagnoseProgress(): PluginProgressDiagnosis = PluginProgressDiagnosis.ACTIVE

        override fun invalidDescriptorCount(): Long = 0L

        override fun close() {
            closed = true
        }

        private fun emitFrame(ptsUs: Long) {
            val seq = ++seqCounter
            val slot = ((seq - 1L) % outputSlotCount).toInt()
            val offset = slot * outputSlotSizeBytes
            val strideY = DecoderPluginContract.align64(width.toLong()).toInt()
            val chromaW = (width + 1) / 2
            val chromaH = (height + 1) / 2
            val strideUv = DecoderPluginContract.align64(chromaW.toLong()).toInt()
            val yBytes = strideY * height
            val uvBytes = strideUv * chromaH
            val lease = BufferSlotLease(sessionId, outputPoolId, slot, activeGeneration, seq)
            activeLeases += lease
            queue.offer(
                PluginSessionEvent.OutputAvailable(
                    OutputBufferDescriptor(
                        poolId = outputPoolId,
                        slotIndex = slot,
                        offsetBytes = offset,
                        lengthBytes = yBytes + uvBytes * 2,
                        ptsUs = ptsUs,
                        flags = 0,
                        generation = activeGeneration,
                        leaseSeq = seq,
                        width = width,
                        height = height,
                        bitDepth = 8,
                        strideY = strideY,
                        strideUV = strideUv,
                        pixelFormat = DecoderPluginContract.PIXEL_FORMAT_YUV420P,
                        colorSpace = DecoderPluginContract.COLOR_SPACE_BT709,
                        colorRange = DecoderPluginContract.COLOR_RANGE_LIMITED,
                        colorTransfer = DecoderPluginContract.COLOR_TRANSFER_SDR,
                        formatVersion = currentFormatVersion,
                        frameSeq = seq,
                        planeOffsetY = 0,
                        planeOffsetU = yBytes,
                        planeOffsetV = yBytes + uvBytes,
                        codedWidth = width,
                        codedHeight = height,
                    ),
                    lease,
                ),
            )
        }
    }

    /** JVM 单元测试专用的可控时钟替身。 */
    private class FakeVideoJvmClock : androidx.media3.common.util.Clock {
        private var nowMs = 1_000L

        override fun currentTimeMillis(): Long = nowMs

        override fun elapsedRealtime(): Long = ++nowMs

        override fun uptimeMillis(): Long = nowMs

        override fun nanoTime(): Long = nowMs * 1_000_000L

        override fun createHandler(
            looper: android.os.Looper,
            callback: android.os.Handler.Callback?,
        ): androidx.media3.common.util.HandlerWrapper = error("JVM 单测不创建 Handler")

        override fun onThreadBlocked() = Unit
    }
}
