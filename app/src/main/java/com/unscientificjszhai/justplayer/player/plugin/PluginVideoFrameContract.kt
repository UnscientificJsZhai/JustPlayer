package com.unscientificjszhai.justplayer.player.plugin

import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegVideoFrameSink
import com.unscientificjszhai.justplayer.player.ffmpeg.SoftwareFrameRenderResult
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import java.nio.ByteBuffer

/**
 * 宿主侧通用软件视频帧消费契约，统一承接内置 FFmpeg 原生句柄路径与隔离插件共享内存路径。
 *
 * - 内置路径沿用 [FfmpegVideoFrameSink.renderSoftwareFrame]（原进程零开销访问原生 `AVFrame`）；
 * - 插件路径仅允许传入经 [PluginVideoFrameValidator] 完成 64 位无溢出校验后的 [ValidatedPluginVideoFrame]，
 *   不暴露任何跨进程指针，且严格遵循 `RENDERED / NOT_READY / FAILED` 租约归还语义。
 */
internal interface SoftwareVideoFrameSink : FfmpegVideoFrameSink {
    /**
     * 将单帧已校验通过的插件共享内存 YUV 视频帧上传至 OpenGL ES 2 并提交至当前显示表面。
     *
     * @param frame 宿主已完成 64 位平面与裁剪校验的不可变视频帧对象。
     * @return 本次渲染尝试结果状态（`NOT_READY` 保留租约；`RENDERED`/`FAILED` 由调用方严格归还一次租约）。
     */
    fun renderPluginVideoFrame(frame: ValidatedPluginVideoFrame): SoftwareFrameRenderResult
}

/**
 * 经宿主 64 位边界与无重叠校验通过后的单个 YUV 平面不可变布局描述。
 *
 * @property absOffsetInPool 相对输出共享内存池起点的绝对字节偏移。
 * @property strideBytes 行跨度字节数（`>= validRowBytes`）。
 * @property validRowPixels 本平面每行有效像素宽度（Y 为 `codedWidth`，U/V 为向上取整 `(codedWidth + 1) / 2`）。
 * @property heightRows 本平面行数（Y 为 `codedHeight`，U/V 为向上取整 `(codedHeight + 1) / 2`）。
 * @property bytesPerSample 单采样点字节数（8-bit 为 `1`，10-bit `YUV420P10LE` 为 `2`）。
 * @property validByteSpan 最后一行有效字节边界 `(heightRows - 1) * strideBytes + validRowPixels * bytesPerSample`。
 * @property fullStrideUploadSafe 槽内是否安全容纳完整 `heightRows * strideBytes` 矩形上传（无须尾行单独上传）。
 */
internal data class ValidatedYuvPlaneLayout(
    val absOffsetInPool: Int,
    val strideBytes: Int,
    val validRowPixels: Int,
    val heightRows: Int,
    val bytesPerSample: Int,
    val validByteSpan: Int,
    val fullStrideUploadSafe: Boolean,
) {
    /** 本平面纹理的 texel 宽度（8-bit 等于 `strideBytes`，10-bit `GL_LUMINANCE_ALPHA` 为 `strideBytes / 2`）。 */
    val textureWidthTexels: Int
        get() = strideBytes / bytesPerSample.coerceAtLeast(1)
}

/**
 * 经宿主 64 位无溢出平面与裁剪校验后的不可变插件视频帧描述符及只读切片提供器。
 *
 * 严格使用单调 [frameSeq] 作为帧身份标识（允许同 PTS 的不同帧，不以时间戳代替帧标识）。
 *
 * @property sessionToken 所属会话归属令牌。
 * @property generation 所属 Seek/Flush 代次。
 * @property frameSeq 当前代次内单调递增的帧序号。
 * @property formatVersion 所属格式版本单调编号。
 * @property lease 输出槽位五元组租约。
 * @property ptsUs 呈现时间戳（微秒）。
 * @property durationUs 帧时长（微秒，未知时为 [DecoderPluginContract.TIME_UNSET]）。
 * @property codedWidth 编码像素缓冲区宽度。
 * @property codedHeight 编码像素缓冲区高度。
 * @property cropLeft 显示裁剪区左边界像素坐标。
 * @property cropTop 显示裁剪区上边界像素坐标。
 * @property cropWidth 显示裁剪区有效宽度像素（支持奇数裁剪）。
 * @property cropHeight 显示裁剪区有效高度像素（支持奇数裁剪）。
 * @property pixelAspectRatioNum 像素宽高比（SAR）分子。
 * @property pixelAspectRatioDen 像素宽高比（SAR）分母。
 * @property bitDepth 像素位深（`8` 或 `10`）。
 * @property pixelFormat 像素格式常量（[DecoderPluginContract.PIXEL_FORMAT_YUV420P] 或 `PIXEL_FORMAT_YUV420P10LE`）。
 * @property colorSpace 色彩空间常量。
 * @property colorRange 色彩范围常量。
 * @property colorTransfer 光电传递特性常量。
 * @property planeY Y（亮度）平面校验后布局。
 * @property planeU U（Cb 色度）平面校验后布局。
 * @property planeV V（Cr 色度）平面校验后布局。
 * @property sliceProvider 按绝对偏移与字节长度获取共享内存只读切片的回调（零堆拷贝）。
 * @property hdrStaticInfo 可选的 25 字节 CTA-861.3 静态 HDR 元数据副本。
 */
internal data class ValidatedPluginVideoFrame(
    val sessionToken: String,
    val generation: Long,
    val frameSeq: Long,
    val formatVersion: Int,
    val lease: BufferSlotLease,
    val ptsUs: Long,
    val durationUs: Long,
    val codedWidth: Int,
    val codedHeight: Int,
    val cropLeft: Int,
    val cropTop: Int,
    val cropWidth: Int,
    val cropHeight: Int,
    val pixelAspectRatioNum: Int,
    val pixelAspectRatioDen: Int,
    val bitDepth: Int,
    val pixelFormat: Int,
    val colorSpace: Int,
    val colorRange: Int,
    val colorTransfer: Int,
    val planeY: ValidatedYuvPlaneLayout,
    val planeU: ValidatedYuvPlaneLayout,
    val planeV: ValidatedYuvPlaneLayout,
    val sliceProvider: (slotIndex: Int, absOffset: Int, lengthBytes: Int) -> ByteBuffer?,
    val hdrStaticInfo: ByteArray? = null,
) {
    /** 当前帧是否为 10 位小端 `YUV420P10LE` 格式。 */
    val is10Bit: Boolean
        get() = bitDepth >= BIT_DEPTH_10 && pixelFormat == DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE

    /** 当前帧是否携带 PQ 或 HLG 高动态范围传递特性。 */
    val isHdr: Boolean
        get() =
            colorTransfer == DecoderPluginContract.COLOR_TRANSFER_ST2084 ||
                colorTransfer == DecoderPluginContract.COLOR_TRANSFER_HLG

    /**
     * 获取指定平面完整有效字节区间的只读直接缓冲区切片。
     *
     * @param plane 目标 Y/U/V 校验平面布局。
     * @param fullStrideRect 为真且平面支持完整行跨度上传时返回 `heightRows * strideBytes` 切片，否则返回 `validByteSpan` 切片。
     * @return 只读 [ByteBuffer] 切片；池已关闭或失效时返回空。
     */
    fun slicePlane(
        plane: ValidatedYuvPlaneLayout,
        fullStrideRect: Boolean = plane.fullStrideUploadSafe,
    ): ByteBuffer? {
        val len =
            if (fullStrideRect && plane.fullStrideUploadSafe) {
                plane.heightRows * plane.strideBytes
            } else {
                plane.validByteSpan
            }
        return sliceProvider(lease.slotIndex, plane.absOffsetInPool, len)
    }

    /**
     * 构造面向媒体信息展示的像素格式可读标签（如 `YUV420P (8-bit)` 或 `YUV420P10LE (10-bit)`）。
     *
     * @return 规范化后的像素格式与位深说明文本。
     */
    fun pixelFormatLabel(): String =
        when (pixelFormat) {
            DecoderPluginContract.PIXEL_FORMAT_YUV420P -> "YUV420P (8-bit)"
            DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE -> "YUV420P10LE (10-bit)"
            else -> "YUV ($bitDepth-bit)"
        }

    /**
     * 构造面向媒体信息展示的色彩空间、传递特性与范围可读标签（如 `BT.2020 · PQ / ST 2084 · Limited`）。
     *
     * @return 由色彩矩阵、传递特性与动态范围组成的可读标签。
     */
    fun colorInfoLabel(): String {
        val matrix =
            when (colorSpace) {
                DecoderPluginContract.COLOR_SPACE_BT601 -> "BT.601"
                DecoderPluginContract.COLOR_SPACE_BT709 -> "BT.709"
                DecoderPluginContract.COLOR_SPACE_BT2020 -> "BT.2020"
                else -> if (isHdr) "BT.2020 (默认)" else "BT.709 (默认)"
            }
        val transfer =
            when (colorTransfer) {
                DecoderPluginContract.COLOR_TRANSFER_ST2084 -> "PQ / ST 2084"
                DecoderPluginContract.COLOR_TRANSFER_HLG -> "HLG"
                else -> null
            }
        val range =
            when (colorRange) {
                DecoderPluginContract.COLOR_RANGE_FULL -> "Full"
                DecoderPluginContract.COLOR_RANGE_LIMITED -> "Limited"
                else -> "Limited"
            }
        return listOfNotNull(matrix, transfer, range).joinToString(" · ")
    }

    /**
     * 按结构值比较两帧元数据与共享平面布局，并对 [hdrStaticInfo] 执行字节内容比较。
     *
     * @param other 待比较的另一对象。
     * @return 所有属性及静态 HDR 元数据字节内容均一致时返回真。
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ValidatedPluginVideoFrame) return false
        return equalsHeader(other) &&
            equalsGeometry(other) &&
            equalsMediaPayload(other)
    }

    /**
     * 计算与 [equals] 一致的哈希值，并对 [hdrStaticInfo] 使用内容哈希。
     *
     * @return 当前帧对象的结构哈希值。
     */
    override fun hashCode(): Int {
        var result = sessionToken.hashCode()
        result = 31 * result + generation.hashCode()
        result = 31 * result + frameSeq.hashCode()
        result = 31 * result + formatVersion
        result = 31 * result + lease.hashCode()
        result = 31 * result + ptsUs.hashCode()
        result = 31 * result + durationUs.hashCode()
        result = 31 * result + codedWidth
        result = 31 * result + codedHeight
        result = 31 * result + cropLeft
        result = 31 * result + cropTop
        result = 31 * result + cropWidth
        result = 31 * result + cropHeight
        result = 31 * result + pixelAspectRatioNum
        result = 31 * result + pixelAspectRatioDen
        result = 31 * result + bitDepth
        result = 31 * result + pixelFormat
        result = 31 * result + colorSpace
        result = 31 * result + colorRange
        result = 31 * result + colorTransfer
        result = 31 * result + planeY.hashCode()
        result = 31 * result + planeU.hashCode()
        result = 31 * result + planeV.hashCode()
        result = 31 * result + sliceProvider.hashCode()
        result = 31 * result + hdrStaticInfo.contentHashCode()
        return result
    }

    private fun equalsHeader(other: ValidatedPluginVideoFrame): Boolean = equalsIdentity(other) && equalsTiming(other)

    private fun equalsIdentity(other: ValidatedPluginVideoFrame): Boolean =
        sessionToken == other.sessionToken &&
            generation == other.generation &&
            frameSeq == other.frameSeq &&
            formatVersion == other.formatVersion

    private fun equalsTiming(other: ValidatedPluginVideoFrame): Boolean =
        lease == other.lease &&
            ptsUs == other.ptsUs &&
            durationUs == other.durationUs

    private fun equalsGeometry(other: ValidatedPluginVideoFrame): Boolean =
        equalsDimensions(other) && equalsCropAndAspect(other)

    private fun equalsDimensions(other: ValidatedPluginVideoFrame): Boolean =
        codedWidth == other.codedWidth &&
            codedHeight == other.codedHeight &&
            cropLeft == other.cropLeft &&
            cropTop == other.cropTop

    private fun equalsCropAndAspect(other: ValidatedPluginVideoFrame): Boolean =
        cropWidth == other.cropWidth &&
            cropHeight == other.cropHeight &&
            pixelAspectRatioNum == other.pixelAspectRatioNum &&
            pixelAspectRatioDen == other.pixelAspectRatioDen

    private fun equalsMediaPayload(other: ValidatedPluginVideoFrame): Boolean =
        equalsColorMetadata(other) &&
            equalsPlanes(other) &&
            equalsBuffers(other)

    private fun equalsColorMetadata(other: ValidatedPluginVideoFrame): Boolean =
        bitDepth == other.bitDepth &&
            pixelFormat == other.pixelFormat &&
            colorSpace == other.colorSpace &&
            colorRange == other.colorRange

    private fun equalsPlanes(other: ValidatedPluginVideoFrame): Boolean =
        colorTransfer == other.colorTransfer &&
            planeY == other.planeY &&
            planeU == other.planeU &&
            planeV == other.planeV

    private fun equalsBuffers(other: ValidatedPluginVideoFrame): Boolean =
        sliceProvider == other.sliceProvider &&
            hdrStaticInfo.contentEquals(other.hdrStaticInfo)

    /** 声明 10 位像素判定阈值常量。 */
    private companion object {
        const val BIT_DEPTH_10 = 10
    }
}

/**
 * 描述宿主对单个插件视频帧描述符执行 64 位校验的结果。
 */
internal sealed interface PluginVideoFrameValidationResult {
    /**
     * 全部 64 位几何、裁剪、行步长、槽边界与无重叠校验通过。
     *
     * @property frame 不可变校验帧对象。
     */
    data class Valid(
        val frame: ValidatedPluginVideoFrame,
    ) : PluginVideoFrameValidationResult

    /**
     * 检测到越界、负值、溢出、非法重叠、不支持布局或帧序号回退，必须在 GL 上传前拒绝并隔离来源。
     *
     * @property reason 宿主受控分类拒绝原因（绝不包含插件原始文本）。
     */
    data class Rejected(
        val reason: String,
    ) : PluginVideoFrameValidationResult
}

/**
 * 严格 64 位无溢出插件视频帧校验器（覆盖 8-bit `YUV420P` 与 10-bit `YUV420P10LE`）。
 *
 * 逐项校验会话归属、代次、单调帧序号、格式版本、位深与像素格式一致性（10 位强制 2 字节对齐 stride/offset，
 * 严防静默位深截断）、裁剪区（含非零左/上裁剪与奇数宽高）、色度向上取整宽高、三平面偏移与独立行跨度、
 * 最后一行有效字节边界 `(planeHeight - 1) * stride + validRowPixels * bytesPerSample`、
 * 槽容量与池容量上限以及三平面有效区间两两互不重叠。
 */
internal object PluginVideoFrameValidator {
    private const val MAX_SUPPORTED_VIDEO_DIMENSION = 16_384
    private const val BIT_DEPTH_8 = 8
    private const val BIT_DEPTH_10 = 10

    /**
     * 校验 8 位 `YUV420P` 视频描述符（兼容旧测试调用的便捷入口，委托至 [validateYuv420Frame]）。
     *
     * @param sessionToken 当前会话归属令牌。
     * @param expectedPoolId 输出池标识。
     * @param slotCount 输出池总槽位数。
     * @param slotSizeBytes 单槽字节容量。
     * @param poolCapacityBytes 整个输出共享内存池总容量字节数。
     * @param expectedGeneration 当前活跃 Seek/Flush 代次。
     * @param lastAcceptedFrameSeq 本代次内上一次已接收的帧序号。
     * @param minAcceptedFormatVersion 允许接收的最低格式版本号。
     * @param descriptor 插件回传的输出描述符。
     * @param lease 宿主状态机已登记的五元组租约。
     * @param sliceProvider 共享内存只读切片提供器。
     * @return [PluginVideoFrameValidationResult.Valid] 或 [PluginVideoFrameValidationResult.Rejected]。
     */
    @Suppress("LongParameterList") // 对齐全量视频槽与代次边界校验参数表。
    fun validate8BitYuv420Frame(
        sessionToken: String,
        expectedPoolId: Int,
        slotCount: Int,
        slotSizeBytes: Int,
        poolCapacityBytes: Int,
        expectedGeneration: Long,
        lastAcceptedFrameSeq: Long,
        minAcceptedFormatVersion: Int,
        descriptor: OutputBufferDescriptor,
        lease: BufferSlotLease,
        sliceProvider: (slotIndex: Int, absOffset: Int, lengthBytes: Int) -> ByteBuffer?,
    ): PluginVideoFrameValidationResult =
        validateYuv420Frame(
            sessionToken = sessionToken,
            expectedPoolId = expectedPoolId,
            slotCount = slotCount,
            slotSizeBytes = slotSizeBytes,
            poolCapacityBytes = poolCapacityBytes,
            expectedGeneration = expectedGeneration,
            lastAcceptedFrameSeq = lastAcceptedFrameSeq,
            minAcceptedFormatVersion = minAcceptedFormatVersion,
            descriptor = descriptor,
            lease = lease,
            sliceProvider = sliceProvider,
            allow10Bit = false,
            expectedBitDepth = BIT_DEPTH_8,
        )

    /**
     * 校验来自隔离插件的 8/10 位视频 [OutputBufferDescriptor] 并构建不可变 [ValidatedPluginVideoFrame]。
     *
     * @param sessionToken 当前会话归属令牌。
     * @param expectedPoolId 输出池标识。
     * @param slotCount 输出池总槽位数。
     * @param slotSizeBytes 单槽字节容量。
     * @param poolCapacityBytes 整个输出共享内存池总容量字节数。
     * @param expectedGeneration 当前活跃 Seek/Flush 代次。
     * @param lastAcceptedFrameSeq 本代次内上一次已接收的帧序号（新帧须严格递增或非零单调）。
     * @param minAcceptedFormatVersion 允许接收的最低格式版本号（防止旧尺寸帧混入新池）。
     * @param descriptor 插件回传的输出描述符。
     * @param lease 宿主状态机已登记的五元组租约。
     * @param sliceProvider 共享内存只读切片提供器。
     * @param allow10Bit 是否允许 10-bit `YUV420P10LE` 帧（默认真）。
     * @param expectedBitDepth 期望协商位深（`> 0` 时若插件输出位深低于声明则拒绝，防止静默截断有效位）。
     * @param hdrStaticInfo 可选的 25 字节静态 HDR 元数据。
     * @return [PluginVideoFrameValidationResult.Valid] 或 [PluginVideoFrameValidationResult.Rejected]。
     */
    @Suppress("LongParameterList", "ReturnCount", "CyclomaticComplexMethod", "LongMethod")
    fun validateYuv420Frame(
        sessionToken: String,
        expectedPoolId: Int,
        slotCount: Int,
        slotSizeBytes: Int,
        poolCapacityBytes: Int,
        expectedGeneration: Long,
        lastAcceptedFrameSeq: Long,
        minAcceptedFormatVersion: Int,
        descriptor: OutputBufferDescriptor,
        lease: BufferSlotLease,
        sliceProvider: (slotIndex: Int, absOffset: Int, lengthBytes: Int) -> ByteBuffer?,
        allow10Bit: Boolean = true,
        expectedBitDepth: Int = 0,
        hdrStaticInfo: ByteArray? = null,
    ): PluginVideoFrameValidationResult {
        if (descriptor.poolId != expectedPoolId || lease.poolId != expectedPoolId || lease.sessionToken != sessionToken) {
            return PluginVideoFrameValidationResult.Rejected("video_pool_or_session_mismatch")
        }
        if (descriptor.generation != expectedGeneration || lease.generation != expectedGeneration) {
            return PluginVideoFrameValidationResult.Rejected("video_stale_generation")
        }
        if (descriptor.formatVersion < minAcceptedFormatVersion) {
            return PluginVideoFrameValidationResult.Rejected("video_stale_format_version")
        }
        val effectiveFrameSeq = if (descriptor.frameSeq > 0L) descriptor.frameSeq else lease.leaseSeq
        if (effectiveFrameSeq <= 0L || effectiveFrameSeq <= lastAcceptedFrameSeq) {
            return PluginVideoFrameValidationResult.Rejected("video_non_monotonic_frame_seq")
        }
        val bps =
            when {
                descriptor.pixelFormat == DecoderPluginContract.PIXEL_FORMAT_YUV420P &&
                    descriptor.bitDepth == BIT_DEPTH_8 -> 1L

                allow10Bit &&
                    descriptor.pixelFormat == DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE &&
                    descriptor.bitDepth == BIT_DEPTH_10 -> 2L

                else -> return PluginVideoFrameValidationResult.Rejected("video_unsupported_pixel_format_or_depth")
            }
        if (expectedBitDepth >= BIT_DEPTH_10 && descriptor.bitDepth < BIT_DEPTH_10) {
            return PluginVideoFrameValidationResult.Rejected("video_bit_depth_truncated_below_negotiated")
        }

        val validPool = slotCount > 0 && slotSizeBytes > 0 && poolCapacityBytes > 0
        if (!validPool || descriptor.slotIndex !in 0 until slotCount || lease.slotIndex != descriptor.slotIndex) {
            return PluginVideoFrameValidationResult.Rejected("video_invalid_slot_index")
        }
        if (descriptor.offsetBytes < 0 || descriptor.lengthBytes <= 0) {
            return PluginVideoFrameValidationResult.Rejected("video_negative_offset_or_length")
        }

        val slotStart = descriptor.slotIndex.toLong() * slotSizeBytes.toLong()
        val slotEnd = slotStart + slotSizeBytes.toLong()
        val descStart = descriptor.offsetBytes.toLong()
        val descEnd = descStart + descriptor.lengthBytes.toLong()
        if (slotEnd > poolCapacityBytes.toLong() || descStart < slotStart || descEnd > slotEnd) {
            return PluginVideoFrameValidationResult.Rejected("video_descriptor_out_of_slot_bounds")
        }

        val codedW = (descriptor.codedWidth.takeIf { it > 0 } ?: descriptor.width).toLong()
        val codedH = (descriptor.codedHeight.takeIf { it > 0 } ?: descriptor.height).toLong()
        if (codedW !in 1L..MAX_SUPPORTED_VIDEO_DIMENSION.toLong() ||
            codedH !in 1L..MAX_SUPPORTED_VIDEO_DIMENSION.toLong()
        ) {
            return PluginVideoFrameValidationResult.Rejected("video_invalid_coded_dimensions")
        }

        val cropLeft = descriptor.cropLeft.toLong()
        val cropTop = descriptor.cropTop.toLong()
        val cropW = (descriptor.cropWidth.takeIf { it > 0 } ?: descriptor.width.takeIf { it > 0 } ?: codedW.toInt()).toLong()
        val cropH = (descriptor.cropHeight.takeIf { it > 0 } ?: descriptor.height.takeIf { it > 0 } ?: codedH.toInt()).toLong()
        val cropOriginValid = cropLeft >= 0L && cropTop >= 0L && cropW > 0L && cropH > 0L
        val cropBoundsValid = cropLeft + cropW <= codedW && cropTop + cropH <= codedH
        if (!cropOriginValid || !cropBoundsValid) {
            return PluginVideoFrameValidationResult.Rejected("video_invalid_crop_rect")
        }

        val uvW = (codedW + 1L) / 2L
        val uvH = (codedH + 1L) / 2L
        val strideY = descriptor.strideY.toLong()
        val strideU = descriptor.strideUV.toLong()
        val strideV = (descriptor.strideV.takeIf { it > 0 } ?: descriptor.strideUV).toLong()
        if (strideY < codedW * bps || strideU < uvW * bps || strideV < uvW * bps) {
            return PluginVideoFrameValidationResult.Rejected("video_stride_smaller_than_row")
        }
        if (strideY > Int.MAX_VALUE.toLong() || strideU > Int.MAX_VALUE.toLong() || strideV > Int.MAX_VALUE.toLong()) {
            return PluginVideoFrameValidationResult.Rejected("video_stride_overflow")
        }
        if (bps == 2L && ((strideY and 1L) != 0L || (strideU and 1L) != 0L || (strideV and 1L) != 0L)) {
            return PluginVideoFrameValidationResult.Rejected("video_unaligned_10bit_stride")
        }

        val yValidSpan = (codedH - 1L) * strideY + codedW * bps
        val uValidSpan = (uvH - 1L) * strideU + uvW * bps
        val vValidSpan = (uvH - 1L) * strideV + uvW * bps
        val yFullStrideBytes = codedH * strideY
        val uFullStrideBytes = uvH * strideU
        val vFullStrideBytes = uvH * strideV

        val relOffsetY = descriptor.planeOffsetY.toLong()
        val relOffsetU = if (descriptor.planeOffsetU >= 0) descriptor.planeOffsetU.toLong() else relOffsetY + yFullStrideBytes
        val relOffsetV = if (descriptor.planeOffsetV >= 0) descriptor.planeOffsetV.toLong() else relOffsetU + uFullStrideBytes
        if (relOffsetY < 0L || relOffsetU < 0L || relOffsetV < 0L) {
            return PluginVideoFrameValidationResult.Rejected("video_negative_plane_offset")
        }
        if (bps == 2L && ((relOffsetY and 1L) != 0L || (relOffsetU and 1L) != 0L || (relOffsetV and 1L) != 0L)) {
            return PluginVideoFrameValidationResult.Rejected("video_unaligned_10bit_plane_offset")
        }

        val yStart = descStart + relOffsetY
        val uStart = descStart + relOffsetU
        val vStart = descStart + relOffsetV
        val yEnd = yStart + yValidSpan
        val uEnd = uStart + uValidSpan
        val vEnd = vStart + vValidSpan

        val spansValid =
            yValidSpan in 1L..Int.MAX_VALUE.toLong() &&
                uValidSpan in 1L..Int.MAX_VALUE.toLong() &&
                vValidSpan in 1L..Int.MAX_VALUE.toLong()
        val endsWithinBounds =
            yEnd <= descEnd && uEnd <= descEnd && vEnd <= descEnd &&
                yEnd <= slotEnd && uEnd <= slotEnd && vEnd <= slotEnd
        if (!spansValid || !endsWithinBounds) {
            return PluginVideoFrameValidationResult.Rejected("video_plane_out_of_bounds")
        }

        // 严格校验三平面有效字节区间两两互不重叠
        val intervals =
            listOf(yStart to yEnd, uStart to uEnd, vStart to vEnd).sortedBy { it.first }
        if (intervals[0].second > intervals[1].first || intervals[1].second > intervals[2].first) {
            return PluginVideoFrameValidationResult.Rejected("video_planes_overlap")
        }

        val yFullSafe = yFullStrideBytes <= Int.MAX_VALUE.toLong() && yStart + yFullStrideBytes <= slotEnd
        val uFullSafe = uFullStrideBytes <= Int.MAX_VALUE.toLong() && uStart + uFullStrideBytes <= slotEnd
        val vFullSafe = vFullStrideBytes <= Int.MAX_VALUE.toLong() && vStart + vFullStrideBytes <= slotEnd

        val sarNum = descriptor.pixelAspectRatioNum.takeIf { it > 0 } ?: 1
        val sarDen = descriptor.pixelAspectRatioDen.takeIf { it > 0 } ?: 1

        return PluginVideoFrameValidationResult.Valid(
            ValidatedPluginVideoFrame(
                sessionToken = sessionToken,
                generation = expectedGeneration,
                frameSeq = effectiveFrameSeq,
                formatVersion = descriptor.formatVersion,
                lease = lease,
                ptsUs = descriptor.ptsUs,
                durationUs = descriptor.durationUs,
                codedWidth = codedW.toInt(),
                codedHeight = codedH.toInt(),
                cropLeft = cropLeft.toInt(),
                cropTop = cropTop.toInt(),
                cropWidth = cropW.toInt(),
                cropHeight = cropH.toInt(),
                pixelAspectRatioNum = sarNum,
                pixelAspectRatioDen = sarDen,
                bitDepth = descriptor.bitDepth,
                pixelFormat = descriptor.pixelFormat,
                colorSpace = descriptor.colorSpace,
                colorRange = descriptor.colorRange,
                colorTransfer = descriptor.colorTransfer,
                planeY =
                    ValidatedYuvPlaneLayout(
                        absOffsetInPool = yStart.toInt(),
                        strideBytes = strideY.toInt(),
                        validRowPixels = codedW.toInt(),
                        heightRows = codedH.toInt(),
                        bytesPerSample = bps.toInt(),
                        validByteSpan = yValidSpan.toInt(),
                        fullStrideUploadSafe = yFullSafe,
                    ),
                planeU =
                    ValidatedYuvPlaneLayout(
                        absOffsetInPool = uStart.toInt(),
                        strideBytes = strideU.toInt(),
                        validRowPixels = uvW.toInt(),
                        heightRows = uvH.toInt(),
                        bytesPerSample = bps.toInt(),
                        validByteSpan = uValidSpan.toInt(),
                        fullStrideUploadSafe = uFullSafe,
                    ),
                planeV =
                    ValidatedYuvPlaneLayout(
                        absOffsetInPool = vStart.toInt(),
                        strideBytes = strideV.toInt(),
                        validRowPixels = uvW.toInt(),
                        heightRows = uvH.toInt(),
                        bytesPerSample = bps.toInt(),
                        validByteSpan = vValidSpan.toInt(),
                        fullStrideUploadSafe = vFullSafe,
                    ),
                sliceProvider = sliceProvider,
                hdrStaticInfo = hdrStaticInfo?.copyOf(),
            ),
        )
    }
}
