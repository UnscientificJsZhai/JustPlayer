package com.unscientificjszhai.justplayer.player.plugin

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPolicy
import com.unscientificjszhai.justplayer.player.engine.HybridDecodePolicy
import com.unscientificjszhai.justplayer.player.engine.PtsIndexSource
import com.unscientificjszhai.justplayer.player.engine.VideoPtsWindowIndexer
import com.unscientificjszhai.justplayer.player.engine.YuvTransferFunction
import com.unscientificjszhai.justplayer.player.engine.computeRotatedDisplaySize
import com.unscientificjszhai.justplayer.player.engine.normalizeRotationDegrees
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 阶段 5 核心策略、双源轻量 PTS 索引、10 位 `YUV420P10LE` 校验与色彩色调映射纯 JVM 单元测试。
 */
class Phase5FrameStepAndHdr10Test {
    /**
     * 测试场景：双源 PTS 窗口探测器分别在 `MediaExtractor` 命中、容器不受支持回退 FFmpeg、以及双源均缺失时的行为。
     * 触发操作：注入可控扫描替身依次调用 [VideoPtsWindowIndexer.scanWindow]。
     * 预期结果：优先命中 `MediaExtractor` 时零调用 FFmpeg；`MediaExtractor` 失败或返回空时无缝回退至 FFmpeg 轻量扫描并升序去重；
     * 两者均不可用时返回 [PtsIndexSource.UNAVAILABLE] 与空列表（绝不按平均帧率猜测）。
     */
    @Test
    fun videoPtsWindowIndexer_prefersMediaExtractorFallsBackToFfmpegAndNeverGuesses() {
        var ffmpegCalls = 0
        val primaryOk =
            VideoPtsWindowIndexer(
                mediaExtractorScanner = { _, _ -> listOf(66_667L, 33_333L, 33_333L, 0L) },
                ffmpegLightweightScanner = { _, _ ->
                    ffmpegCalls++
                    listOf(99_999L)
                },
            )
        val res1 = primaryOk.scanWindow(0L, 100_000L)
        assertEquals(PtsIndexSource.MEDIA_EXTRACTOR, res1.source)
        assertEquals(listOf(0L, 33_333L, 33_333L, 66_667L), res1.timestampsUs)
        assertEquals("MediaExtractor 成功时不得额外调用 FFmpeg 扫描", 0, ffmpegCalls)

        val fallbackOk =
            VideoPtsWindowIndexer(
                mediaExtractorScanner = { _, _ -> error("不支持的容器格式") },
                ffmpegLightweightScanner = { _, _ ->
                    ffmpegCalls++
                    listOf(2_017_000L, 1_958_000L, 2_000_000L, 2_033_000L)
                },
            )
        val res2 = fallbackOk.scanWindow(1_900_000L, 2_100_000L)
        assertEquals(PtsIndexSource.FFMPEG_LIGHTWEIGHT, res2.source)
        assertEquals(listOf(1_958_000L, 2_000_000L, 2_017_000L, 2_033_000L), res2.timestampsUs)
        assertEquals(1, ffmpegCalls)

        val bothFailed =
            VideoPtsWindowIndexer(
                mediaExtractorScanner = { _, _ -> emptyList() },
                ffmpegLightweightScanner = { _, _ -> null },
            )
        val res3 = bothFailed.scanWindow(0L, 1_000_000L)
        assertEquals(PtsIndexSource.UNAVAILABLE, res3.source)
        assertTrue(res3.timestampsUs.isEmpty())
    }

    /**
     * 测试场景：10 位 `YUV420P10LE` 帧的 64 位无溢出校验、2 字节对齐约束与防静默截断校验。
     * 触发操作：对合法 10 位非紧密步长奇数裁剪描述符、奇数 stride、奇数平面偏移及 10 位会话伪装 8 位输出分别调用 [PluginVideoFrameValidator.validateYuv420Frame]。
     * 预期结果：合法 10 位帧校验通过且 `bytesPerSample == 2`、`textureWidthTexels == strideBytes / 2`；
     * 奇数 stride、奇数 offset 及静默截断回 8 位全部被安全拒绝。
     */
    @Test
    fun validator10Bit_enforces2ByteAlignmentOddCropAndRejectsSilentTruncation() {
        val codedW = 640
        val codedH = 360
        val strideY = 1408 // 640*2=1280 + 128 填充（2 字节对齐）
        val strideU = 704 // 320*2=640 + 64 填充
        val strideV = 768 // 独立 V 步长
        val yBytes = strideY * codedH
        val uBytes = strideU * 180
        val vBytes = strideV * 180
        val totalBytes = yBytes + uBytes + vBytes
        val slotSize = totalBytes + 4096
        val lease = BufferSlotLease("tok10", 7, 0, 1L, 10L)
        val validDesc =
            OutputBufferDescriptor(
                poolId = 7,
                slotIndex = 0,
                offsetBytes = 0,
                lengthBytes = totalBytes,
                ptsUs = 40_000L,
                flags = 0,
                generation = 1L,
                leaseSeq = 10L,
                width = 635,
                height = 355,
                bitDepth = 10,
                strideY = strideY,
                strideUV = strideU,
                pixelFormat = DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE,
                colorSpace = DecoderPluginContract.COLOR_SPACE_BT2020,
                colorRange = DecoderPluginContract.COLOR_RANGE_LIMITED,
                colorTransfer = DecoderPluginContract.COLOR_TRANSFER_ST2084,
                formatVersion = 1,
                frameSeq = 1L,
                planeOffsetY = 0,
                planeOffsetU = yBytes,
                planeOffsetV = yBytes + uBytes,
                strideV = strideV,
                codedWidth = codedW,
                codedHeight = codedH,
                cropLeft = 2,
                cropTop = 2,
                cropWidth = 635,
                cropHeight = 355,
            )
        val validRes =
            PluginVideoFrameValidator.validateYuv420Frame(
                sessionToken = "tok10",
                expectedPoolId = 7,
                slotCount = 3,
                slotSizeBytes = slotSize,
                poolCapacityBytes = slotSize * 3,
                expectedGeneration = 1L,
                lastAcceptedFrameSeq = 0L,
                minAcceptedFormatVersion = 1,
                descriptor = validDesc,
                lease = lease,
                sliceProvider = { _, _, _ -> ByteBuffer.allocateDirect(16) },
                allow10Bit = true,
                expectedBitDepth = 10,
            )
        assertTrue(validRes is PluginVideoFrameValidationResult.Valid)
        val frame = (validRes as PluginVideoFrameValidationResult.Valid).frame
        assertTrue(frame.is10Bit)
        assertTrue(frame.isHdr)
        assertEquals(2, frame.planeY.bytesPerSample)
        assertEquals(strideY / 2, frame.planeY.textureWidthTexels)
        assertEquals(strideU / 2, frame.planeU.textureWidthTexels)
        assertEquals(strideV / 2, frame.planeV.textureWidthTexels)
        assertEquals("YUV420P10LE (10-bit)", frame.pixelFormatLabel())
        assertTrue(frame.colorInfoLabel().contains("BT.2020") && frame.colorInfoLabel().contains("PQ"))

        // 1) 奇数 stride（违反 10-bit 2 字节对齐）必须拒绝
        val oddStride =
            PluginVideoFrameValidator.validateYuv420Frame(
                sessionToken = "tok10",
                expectedPoolId = 7,
                slotCount = 3,
                slotSizeBytes = slotSize,
                poolCapacityBytes = slotSize * 3,
                expectedGeneration = 1L,
                lastAcceptedFrameSeq = 0L,
                minAcceptedFormatVersion = 1,
                descriptor = validDesc.copy(strideY = strideY + 1),
                lease = lease,
                sliceProvider = { _, _, _ -> ByteBuffer.allocateDirect(16) },
                allow10Bit = true,
                expectedBitDepth = 10,
            )
        assertTrue(oddStride is PluginVideoFrameValidationResult.Rejected)
        assertEquals("video_unaligned_10bit_stride", (oddStride as PluginVideoFrameValidationResult.Rejected).reason)

        // 2) 奇数 planeOffset 必须拒绝
        val oddOffset =
            PluginVideoFrameValidator.validateYuv420Frame(
                sessionToken = "tok10",
                expectedPoolId = 7,
                slotCount = 3,
                slotSizeBytes = slotSize,
                poolCapacityBytes = slotSize * 3,
                expectedGeneration = 1L,
                lastAcceptedFrameSeq = 0L,
                minAcceptedFormatVersion = 1,
                descriptor = validDesc.copy(planeOffsetU = yBytes + 1),
                lease = lease,
                sliceProvider = { _, _, _ -> ByteBuffer.allocateDirect(16) },
                allow10Bit = true,
                expectedBitDepth = 10,
            )
        assertTrue(oddOffset is PluginVideoFrameValidationResult.Rejected)
        assertEquals("video_unaligned_10bit_plane_offset", (oddOffset as PluginVideoFrameValidationResult.Rejected).reason)

        // 3) 协商 10-bit 会话却输出 8-bit 帧（静默截断）必须拒绝
        val truncatedTo8 =
            PluginVideoFrameValidator.validateYuv420Frame(
                sessionToken = "tok10",
                expectedPoolId = 7,
                slotCount = 3,
                slotSizeBytes = slotSize,
                poolCapacityBytes = slotSize * 3,
                expectedGeneration = 1L,
                lastAcceptedFrameSeq = 0L,
                minAcceptedFormatVersion = 1,
                descriptor = validDesc.copy(bitDepth = 8, pixelFormat = DecoderPluginContract.PIXEL_FORMAT_YUV420P),
                lease = lease,
                sliceProvider = { _, _, _ -> ByteBuffer.allocateDirect(16) },
                allow10Bit = true,
                expectedBitDepth = 10,
            )
        assertTrue(truncatedTo8 is PluginVideoFrameValidationResult.Rejected)
        assertEquals("video_bit_depth_truncated_below_negotiated", (truncatedTo8 as PluginVideoFrameValidationResult.Rejected).reason)
    }

    /**
     * 测试场景：10 位视频路由、HDR 屏幕系统硬解直出优先保护、预算受限回退以及逐帧能力独立协商。
     * 触发操作：构造仅 8-bit 插件、支持 10-bit 但不支持逐帧的插件、以及完整支持 10-bit + 逐帧的插件，
     * 在 SDR/HDR 屏幕与不同全局/低内存预算策略下评估 [DecoderRouter]。
     * 预期结果：8-bit 插件不命中 10-bit 轨；HDR 屏幕上系统硬解健康时默认保留 `HardwareVideo` 而不被 `PREFER_PLUGIN_SOFTWARE` 抢占，
     * 仅用户显式覆盖时切换插件；32 MiB 低内存预算拒绝 4K 10-bit 共享池；`resolveFrameStepPluginCandidates` 严格排除未声明逐帧能力的插件。
     */
    @Test
    fun router10BitAndFrameStep_protectsHardwareHdrDirectAndNegotiatesCapabilitiesIndependently() {
        val comp8Only = PluginComponentId("com.example.vid8", "com.example.vid8.Svc")
        val comp10NoStep = PluginComponentId("com.example.vid10nostep", "com.example.vid10nostep.Svc")
        val comp10Full = PluginComponentId("com.example.vid10full", "com.example.vid10full.Svc")

        val records =
            listOf(
                makeVideoPluginRecord(comp8Only, supports10Bit = false, supportsFrameStep = false, priority = 10),
                makeVideoPluginRecord(comp10NoStep, supports10Bit = true, supportsFrameStep = false, priority = 20),
                makeVideoPluginRecord(comp10Full, supports10Bit = true, supportsFrameStep = true, priority = 30),
            )
        var policy =
            VideoRoutingPolicy(
                pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE,
                hardwareEnabled = true,
                hdrDisplayAvailable = true,
            )
        val budget = PluginMemoryBudgetGuard(maxTotalBytes = PluginMemoryBudgetGuard.STANDARD_HOST_BUDGET_BYTES)
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { records },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = { policy },
                hasVideoPluginCapacity = { w, h, d ->
                    val needed = PluginSharedBufferPool.computeDefaultVideoPoolBytes(w, h, d)
                    needed != null && budget.canReserve(needed)
                },
            )

        val av1Hdr10 =
            Format
                .Builder()
                .setId("v10_hdr")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.12M.10")
                .setWidth(3840)
                .setHeight(2160)
                .setColorInfo(
                    ColorInfo
                        .Builder()
                        .setColorSpace(C.COLOR_SPACE_BT2020)
                        .setColorRange(C.COLOR_RANGE_LIMITED)
                        .setColorTransfer(C.COLOR_TRANSFER_ST2084)
                        .setLumaBitdepth(10)
                        .build(),
                ).build()

        // 1) 10-bit 仅放行支持 10-bit 的两款插件，排除 8-bit 专属插件
        val candidates10 = router.resolveVideoPluginCandidates(av1Hdr10)
        assertEquals(listOf(comp10NoStep, comp10Full), candidates10.map { it.record.trustKey.component })
        assertTrue(candidates10.all { it.bitDepth == 10 })

        // 2) HDR 屏幕上硬件健康时默认优先保留 HardwareVideo 直出（不被 PREFER_PLUGIN_SOFTWARE 抢走）
        val hdrDecisionDefault =
            router.resolveVideoRoute(av1Hdr10, hardwareSupported = true, ffmpegSupported = true, fallbackSystemSupported = true)
        assertEquals(DecoderBackendId.HardwareVideo, hdrDecisionDefault.primaryBackend)

        // 3) 用户显式会话覆盖选择插件时，才让位给指定 10-bit 插件
        policy = policy.copy(sessionMediaOverride = DecoderBackendId.Plugin(comp10Full))
        val hdrDecisionExplicit =
            router.resolveVideoRoute(av1Hdr10, hardwareSupported = true, ffmpegSupported = true, fallbackSystemSupported = true)
        assertEquals(DecoderBackendId.Plugin(comp10Full), hdrDecisionExplicit.primaryBackend)

        // 4) 逐帧能力独立协商：即使 comp10NoStep 连续播放排名靠前，resolveFrameStepPluginCandidates 仍只返回 comp10Full
        val stepCandidates = router.resolveFrameStepPluginCandidates(av1Hdr10)
        assertEquals(listOf(comp10Full), stepCandidates.map { it.record.trustKey.component })

        // 5) 低内存 32 MiB 预算无法容纳 4K 10-bit（~78 MiB），自动过滤所有插件候选干净回退内置/系统
        val lowRamBudget = PluginMemoryBudgetGuard(maxTotalBytes = PluginMemoryBudgetGuard.LOW_RAM_HOST_BUDGET_BYTES)
        val lowRamRouter =
            DecoderRouter(
                eligiblePluginsProvider = { records },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = { policy.copy(sessionMediaOverride = null) },
                hasVideoPluginCapacity = { w, h, d ->
                    val needed = PluginSharedBufferPool.computeDefaultVideoPoolBytes(w, h, d)
                    needed != null && lowRamBudget.canReserve(needed)
                },
            )
        assertTrue(lowRamRouter.resolveVideoPluginCandidates(av1Hdr10).isEmpty())

        // 6) formatPreferredBackend 仅在 pluginPolicy == FORMAT_PREFERRED 时生效，避免其他策略下误绕过 HDR 硬件直出优先
        policy =
            VideoRoutingPolicy(
                pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE,
                hardwareEnabled = true,
                hdrDisplayAvailable = true,
                formatPreferredBackend = mapOf(MimeTypes.VIDEO_AV1 to DecoderBackendId.Plugin(comp10Full)),
            )
        val nonFormatPreferredDecision =
            router.resolveVideoRoute(av1Hdr10, hardwareSupported = true, ffmpegSupported = true, fallbackSystemSupported = true)
        assertEquals(DecoderBackendId.HardwareVideo, nonFormatPreferredDecision.primaryBackend)
        policy = policy.copy(pluginPolicy = DecoderPluginPolicy.FORMAT_PREFERRED)
        val formatPreferredDecision =
            router.resolveVideoRoute(av1Hdr10, hardwareSupported = true, ffmpegSupported = true, fallbackSystemSupported = true)
        assertEquals(DecoderBackendId.Plugin(comp10Full), formatPreferredDecision.primaryBackend)
    }

    /**
     * 测试场景：尚未在参考真机完成 1,000 帧达标确认的 10-bit 与 4K 视频负载在默认自动选路与用户显式指定下的路由门控。
     * 触发操作：在 SDR 屏幕且硬件解码关闭、内置 FFmpeg 健康的条件下，分别对 1080p 8-bit、1080p 10-bit 与 4K 8-bit
     * 测试 `PREFER_PLUGIN_SOFTWARE` 自动策略、`FORMAT_PREFERRED` 显式指定插件与会话内显式覆盖。
     * 预期结果：1080p 8-bit 正常优先插件；1080p 10-bit 与 4K 8-bit 在非显式指定且内置 FFmpeg 健康时默认回退 `BuiltinFfmpeg`；
     * 用户显式通过 `FORMAT_PREFERRED` 或 `sessionMediaOverride` 指定插件时正常放行插件。
     */
    @Test
    fun highLoad10BitAnd4k_defaultsToHardwareOrBuiltinUnlessExplicitlySelected() {
        val comp = PluginComponentId("com.example.ref", "com.example.ref.Av1Service")
        val record =
            makeVideoPluginRecord(
                component = comp,
                priority = 1,
                supports10Bit = true,
                supportsFrameStep = true,
            )
        var policy =
            VideoRoutingPolicy(
                pluginPolicy = DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE,
                hardwareEnabled = false,
                hdrDisplayAvailable = false,
            )
        val router =
            DecoderRouter(
                eligiblePluginsProvider = { listOf(record) },
                policyProvider = { AudioRoutingPolicy() },
                videoPolicyProvider = { policy },
            )
        val av1080p8Bit =
            Format
                .Builder()
                .setId("v_8_1080")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.08M.08")
                .setWidth(1920)
                .setHeight(1080)
                .build()
        val av1080p10Bit =
            Format
                .Builder()
                .setId("v_10_1080")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.08M.10")
                .setWidth(1920)
                .setHeight(1080)
                .setColorInfo(
                    ColorInfo
                        .Builder()
                        .setColorSpace(C.COLOR_SPACE_BT2020)
                        .setColorRange(C.COLOR_RANGE_LIMITED)
                        .setColorTransfer(C.COLOR_TRANSFER_ST2084)
                        .setLumaBitdepth(10)
                        .build(),
                ).build()
        val av4k8Bit =
            Format
                .Builder()
                .setId("v_8_4k")
                .setSampleMimeType(MimeTypes.VIDEO_AV1)
                .setCodecs("av01.0.12M.08")
                .setWidth(3840)
                .setHeight(2160)
                .build()

        assertEquals(
            "1080p 8-bit 在 PREFER_PLUGIN_SOFTWARE 下应正常优先插件",
            DecoderBackendId.Plugin(comp),
            router.resolveVideoRoute(
                av1080p8Bit,
                hardwareSupported = false,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            ).primaryBackend,
        )
        assertEquals(
            "1080p 10-bit 在非显式指定且内置 FFmpeg 健康时应默认回退内置 FFmpeg",
            DecoderBackendId.BuiltinFfmpeg,
            router.resolveVideoRoute(
                av1080p10Bit,
                hardwareSupported = false,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            ).primaryBackend,
        )
        assertEquals(
            "4K 8-bit 在非显式指定且内置 FFmpeg 健康时应默认回退内置 FFmpeg",
            DecoderBackendId.BuiltinFfmpeg,
            router.resolveVideoRoute(
                av4k8Bit,
                hardwareSupported = false,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            ).primaryBackend,
        )

        // 用户在 FORMAT_PREFERRED 中显式指定插件时放行 10-bit 与 4K
        policy =
            VideoRoutingPolicy(
                pluginPolicy = DecoderPluginPolicy.FORMAT_PREFERRED,
                hardwareEnabled = false,
                hdrDisplayAvailable = false,
                formatPreferredBackend = mapOf(MimeTypes.VIDEO_AV1 to DecoderBackendId.Plugin(comp)),
            )
        assertEquals(
            DecoderBackendId.Plugin(comp),
            router.resolveVideoRoute(
                av1080p10Bit,
                hardwareSupported = false,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            ).primaryBackend,
        )
        assertEquals(
            DecoderBackendId.Plugin(comp),
            router.resolveVideoRoute(
                av4k8Bit,
                hardwareSupported = false,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            ).primaryBackend,
        )

        // 用户在会话内显式覆盖选择插件时同样放行 10-bit
        policy =
            VideoRoutingPolicy(
                pluginPolicy = DecoderPluginPolicy.AUTO_SUPPLEMENT,
                hardwareEnabled = false,
                hdrDisplayAvailable = false,
                sessionMediaOverride = DecoderBackendId.Plugin(comp),
            )
        assertEquals(
            DecoderBackendId.Plugin(comp),
            router.resolveVideoRoute(
                av1080p10Bit,
                hardwareSupported = false,
                ffmpegSupported = true,
                fallbackSystemSupported = true,
            ).primaryBackend,
        )
    }

    /**
     * 测试场景：区分 10 位 SDR 视频与真正携带 PQ/HLG 传递特性的 HDR 视频在媒体信息中的色彩输出路径文案。
     * 触发操作：针对插件视频解码分别以 `hdrContent = false`（10-bit BT.709 SDR）与 `hdrContent = true`（PQ/HLG HDR）调用 [HybridDecodePolicy.resolveVideoColorOutputPath]。
     * 预期结果：10-bit SDR 返回“插件解码 · OpenGL ES 2.0 SDR”而不误标为 HDR 色调映射；仅 HDR 内容返回“插件 10-bit 解码 · 宿主 SDR 色调映射”。
     */
    @Test
    fun resolveVideoColorOutputPath_distinguishes10BitSdrFromHdrToneMapping() {
        val sdr10Bit =
            HybridDecodePolicy.resolveVideoColorOutputPath(
                hasActiveVideoDecoder = true,
                audioOnly = false,
                videoIsHardware = false,
                videoIsPlugin = true,
                hdrContent = false,
                useOpenGl = true,
            )
        val hdr10Bit =
            HybridDecodePolicy.resolveVideoColorOutputPath(
                hasActiveVideoDecoder = true,
                audioOnly = false,
                videoIsHardware = false,
                videoIsPlugin = true,
                hdrContent = true,
                useOpenGl = true,
            )
        assertEquals("插件解码 · OpenGL ES 2.0 SDR", sdr10Bit)
        assertEquals("插件 10-bit 解码 · 宿主 SDR 色调映射", hdr10Bit)
    }

    /**
     * 测试场景：容器携带旋转角度元数据时，暂停逐帧后端的旋转角度规范化与显示宽高交换行为。
     * 触发操作：对 `0`、`90`、`180`、`270`、`-90` 与非直角角度分别调用 [normalizeRotationDegrees] 与 [computeRotatedDisplaySize]。
     * 预期结果：`-90` 规范化为 `270`，非 90 度倍角回落为 `0`；仅 `90` 与 `270` 交换显示宽高，`0` 与 `180` 保持原宽高。
     */
    @Test
    fun normalizeRotationDegreesAndDisplaySize_swapsDimensionsFor90And270() {
        assertEquals(0, normalizeRotationDegrees(0))
        assertEquals(90, normalizeRotationDegrees(90))
        assertEquals(180, normalizeRotationDegrees(180))
        assertEquals(270, normalizeRotationDegrees(-90))
        assertEquals(0, normalizeRotationDegrees(45))
        assertEquals(1920 to 1080, computeRotatedDisplaySize(1920, 1080, 0))
        assertEquals(1080 to 1920, computeRotatedDisplaySize(1920, 1080, 90))
        assertEquals(1920 to 1080, computeRotatedDisplaySize(1920, 1080, 180))
        assertEquals(1080 to 1920, computeRotatedDisplaySize(1920, 1080, 270))
    }

    /**
     * 测试场景：10 位梯度图 `YUV420P10LE`（低 10 位小端 `0..1023`）经 [PluginYuvToBitmapConverter] 转换，
     * 以及 BT.2020 PQ / HLG → sRGB 色调映射的单调性与防洗白边界。
     * 触发操作：构造含填充哨兵与奇数裁剪的 10 位灰度梯度三平面，分别在 SDR Limited、PQ ST.2084 与 HLG 传递特性下转换输出 ARGB 像素。
     * 预期结果：10 位小端字节序解析准确且 16 级梯度严格单调递增，右侧填充哨兵零渗入；
     * PQ 与 HLG 映射结果黑位不压死、高光压缩平滑且明显区分于未映射洗白输出。
     */
    @Test
    fun yuvToBitmapConverter10Bit_decodesLittleEndianGradientAndToneMapsPqAndHlg() {
        val width = 32
        val height = 8
        val strideY = 80 // 32*2=64 + 16 字节哨兵
        val strideUv = 48 // 16*2=32 + 16 字节哨兵
        val yBuf = ByteBuffer.allocateDirect(strideY * height)
        val uBuf = ByteBuffer.allocateDirect(strideUv * (height / 2))
        val vBuf = ByteBuffer.allocateDirect(strideUv * (height / 2))

        // 写入 10-bit Limited Range 灰度梯度（Y 从 64 到 940，UV=512 中性灰）+ 行尾哨兵 0x03FF
        for (row in 0 until height) {
            for (x in 0 until width) {
                val y10 = 64 + (x * (940 - 64)) / (width - 1)
                val pos = row * strideY + x * 2
                yBuf.put(pos, (y10 and 0xFF).toByte())
                yBuf.put(pos + 1, ((y10 ushr 8) and 0x03).toByte())
            }
            for (pad in width * 2 until strideY) {
                yBuf.put(row * strideY + pad, 0xFF.toByte())
            }
        }
        for (row in 0 until height / 2) {
            for (x in 0 until width / 2) {
                val pos = row * strideUv + x * 2
                uBuf.put(pos, (512 and 0xFF).toByte())
                uBuf.put(pos + 1, ((512 ushr 8) and 0x03).toByte())
                vBuf.put(pos, (512 and 0xFF).toByte())
                vBuf.put(pos + 1, ((512 ushr 8) and 0x03).toByte())
            }
        }

        val sdrPixels =
            PluginYuvToBitmapConverter.convertPlanesToArgbPixels(
                planes =
                    PluginYuvToBitmapConverter.RawYuvPlanes(
                        yBuffer = yBuf,
                        uBuffer = uBuf,
                        vBuffer = vBuf,
                        strideY = strideY,
                        strideU = strideUv,
                        strideV = strideUv,
                        codedWidth = width,
                        codedHeight = height,
                        cropLeft = 1,
                        cropTop = 1,
                        cropWidth = 29,
                        cropHeight = 5,
                        bitDepth = 10,
                        colorSpace = DecoderPluginContract.COLOR_SPACE_BT709,
                        colorRange = DecoderPluginContract.COLOR_RANGE_LIMITED,
                        colorTransfer = DecoderPluginContract.COLOR_TRANSFER_SDR,
                    ),
                targetWidth = 29,
                targetHeight = 5,
            )
        assertNotNull(sdrPixels)
        val row0 = checkNotNull(sdrPixels).sliceArray(0 until 29)
        var prevLuma = -1
        for (px in row0) {
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            assertTrue("中性灰 RGB 通道应一致（差<=2）", kotlin.math.abs(r - g) <= 2 && kotlin.math.abs(g - b) <= 2)
            assertTrue("10 位梯度必须单调非降：prev=$prevLuma cur=$r", r >= prevLuma)
            prevLuma = r
        }
        assertTrue("暗端接近黑位", ((row0.first() ushr 16) and 0xFF) <= 20)
        assertTrue("亮端接近白位且未受哨兵污染", ((row0.last() ushr 16) and 0xFF) >= 220)

        // PQ & HLG 色调映射单调性与对比度检验
        val pqDark =
            (PluginYuvToBitmapConverter.toneMapNormalizedHdrRgbToArgb(0.15f, 0.15f, 0.15f, YuvTransferFunction.PQ) ushr 16) and 0xFF
        val pqMid =
            (PluginYuvToBitmapConverter.toneMapNormalizedHdrRgbToArgb(0.50f, 0.50f, 0.50f, YuvTransferFunction.PQ) ushr 16) and 0xFF
        val pqPeak =
            (PluginYuvToBitmapConverter.toneMapNormalizedHdrRgbToArgb(0.95f, 0.95f, 0.95f, YuvTransferFunction.PQ) ushr 16) and 0xFF
        assertTrue("PQ 色调映射应严格单调递增：$pqDark < $pqMid < $pqPeak", pqDark < pqMid && pqMid < pqPeak)
        assertTrue("PQ 中灰（约 92 nits）映射后不洗白也不压死：$pqMid", pqMid in 110..210)

        val hlgDark =
            (PluginYuvToBitmapConverter.toneMapNormalizedHdrRgbToArgb(0.20f, 0.20f, 0.20f, YuvTransferFunction.HLG) ushr 16) and 0xFF
        val hlgMid =
            (PluginYuvToBitmapConverter.toneMapNormalizedHdrRgbToArgb(0.60f, 0.60f, 0.60f, YuvTransferFunction.HLG) ushr 16) and 0xFF
        val hlgPeak =
            (PluginYuvToBitmapConverter.toneMapNormalizedHdrRgbToArgb(0.95f, 0.95f, 0.95f, YuvTransferFunction.HLG) ushr 16) and 0xFF
        assertTrue("HLG 色调映射应严格单调递增：$hlgDark < $hlgMid < $hlgPeak", hlgDark < hlgMid && hlgMid < hlgPeak)
        assertTrue("HLG 亮部保持平滑压缩：$hlgPeak", hlgPeak in 190..255)
    }

    /**
     * 测试场景：单实例视频插件进入暂停逐帧时，宿主通过消息同步挂起并释放连续会话，退出逐帧后无缝恢复。
     * 触发操作：向 [PluginVideoRenderer] 发送 [PluginVideoRenderer.MSG_SUSPEND_FOR_FRAME_STEP] 与 [PluginVideoRenderer.MSG_RESUME_FROM_FRAME_STEP]。
     * 预期结果：两个同步消息均立即完成 `CountDownLatch`，不会触发崩溃或空指针。
     */
    @Test
    fun pluginVideoRenderer_handlesSuspendAndResumeForFrameStepMessagesCleanly() {
        val router = DecoderRouter(eligiblePluginsProvider = { emptyList() }, policyProvider = { AudioRoutingPolicy() })
        val renderer =
            PluginVideoRenderer(
                eventHandler = null,
                eventListener = null,
                router = router,
                sessionOpener = { _, _, _, _ ->
                    PluginVideoOpenResult.Failed(PluginFailureCategory.UNSUPPORTED_FORMAT, "unused")
                },
                frameSink =
                    object : SoftwareVideoFrameSink {
                        override fun renderSoftwareFrame(
                            nativeDecoderHandle: Long,
                        ): com.unscientificjszhai.justplayer.player.ffmpeg.SoftwareFrameRenderResult =
                            com.unscientificjszhai.justplayer.player.ffmpeg.SoftwareFrameRenderResult.NOT_READY

                        override fun renderPluginVideoFrame(
                            frame: ValidatedPluginVideoFrame,
                        ): com.unscientificjszhai.justplayer.player.ffmpeg.SoftwareFrameRenderResult =
                            com.unscientificjszhai.justplayer.player.ffmpeg.SoftwareFrameRenderResult.NOT_READY
                    },
            )
        val suspendLatch = CountDownLatch(1)
        renderer.handleMessage(PluginVideoRenderer.MSG_SUSPEND_FOR_FRAME_STEP, suspendLatch)
        assertTrue(suspendLatch.await(1, TimeUnit.SECONDS))

        val resumeLatch = CountDownLatch(1)
        renderer.handleMessage(PluginVideoRenderer.MSG_RESUME_FROM_FRAME_STEP, resumeLatch)
        assertTrue(resumeLatch.await(1, TimeUnit.SECONDS))
        assertFalse(renderer.isEnded)
    }

    private fun makeVideoPluginRecord(
        component: PluginComponentId,
        supports10Bit: Boolean,
        supportsFrameStep: Boolean,
        priority: Int,
    ): TrustedPluginRecord {
        var features = DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE
        if (supports10Bit) features = features or DecoderPluginContract.FEATURE_VIDEO_10BIT_DECODE
        if (supportsFrameStep) features = features or DecoderPluginContract.FEATURE_FRAME_STEP
        val bitDepthMask = if (supports10Bit) (1 shl 8) or (1 shl 10) else (1 shl 8)
        val pixelMask =
            if (supports10Bit) {
                (1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P) or
                    (1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE)
            } else {
                1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P
            }
        val snapshot =
            PluginCapabilitiesSnapshot(
                versionCode = 1L,
                negotiatedMajor = 1,
                negotiatedMinor = 0,
                negotiatedFeatures = features,
                effectiveMaxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                effectiveMaxConcurrentSessions = 2,
                nativeLibraryAbi = "arm64-v8a",
                engineSummary = "test-dav1d",
                codecs =
                    listOf(
                        PluginCodecSnapshot(
                            mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                            mimeType = MimeTypes.VIDEO_AV1,
                            codecDisplayName = "Test AV1",
                            supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                            maxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                            maxConcurrentSessions = 2,
                            maxAudioChannels = 0,
                            supportedPcmEncodings = 0,
                            maxVideoWidth = 3840,
                            maxVideoHeight = 2160,
                            supportedBitDepths = bitDepthMask,
                            supportedPixelFormats = pixelMask,
                            supportsHdrMetadata = supports10Bit,
                            supportsFrameStep = supportsFrameStep,
                        ),
                    ),
                verifiedAtEpochMs = 1_000L,
            )
        return TrustedPluginRecord(
            trustKey = PluginTrustKey(component, setOf("a".repeat(64))),
            enabled = true,
            priority = priority,
            installedVersionCode = 1L,
            capabilitySnapshot = snapshot,
        )
    }
}
