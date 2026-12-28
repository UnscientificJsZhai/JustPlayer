package com.unscientificjszhai.justplayer.plugin.protocol

import android.os.Parcel
import android.os.Parcelable

/**
 * 宿主请求插件创建单条解码会话时的配置参数。
 *
 * 初始化数据保留原始分段边界；当总字节数不超过 [DecoderPluginContract.MAX_INLINE_INIT_DATA_BYTES]（8 KiB）时
 * 可直接经 [inlineInitData] 传递，超过上限时必须将 [inlineInitData] 置空并通过输入共享内存槽传递。
 *
 * @property sessionToken 本会话的随机归属校验令牌，回调必须原样回传。
 * @property mediaType 媒体类型（音频或视频）。
 * @property mimeType 规范化 MIME 字符串。
 * @property codecsString 可选 RFC 6381 `codecs` 字符串（如 `av01.0.08M.08`）。
 * @property packetFormat 本会话输入的封包形态（宿主已按插件声明完成转换）。
 * @property inputPoolId 输入共享内存池标识。
 * @property inputSlotCount 输入池槽位总数。
 * @property inputSlotSizeBytes 输入池单槽字节数。
 * @property outputPoolId 输出共享内存池标识。
 * @property outputSlotCount 输出池槽位总数。
 * @property outputSlotSizeBytes 输出池单槽字节数。
 * @property sampleRateHz 音频采样率（Hz，未知或视频为 0）。
 * @property channelCount 音频源声道数（未知或视频为 0）。
 * @property preferredPcmEncoding 期望输出的交错 PCM 编码常量。
 * @property width 视频宽度像素（未知或音频为 0）。
 * @property height 视频高度像素（未知或音频为 0）。
 * @property bitDepth 视频像素位深（8 或 10，音频为 0）。
 * @property colorSpace 色彩空间约定常量。
 * @property colorRange 色彩范围约定常量。
 * @property colorTransfer 光电传递特性约定常量。
 * @property hdrStaticInfo 可选 25 字节 CTA-861.3 静态 HDR 元数据。
 * @property inlineInitData 分段初始化数据列表，总字节数不得超过 8 KiB。
 * @property sharedInitDataTotalBytes 当初始化数据经共享内存传递时标记总字节数，否则为 0。
 */
data class DecoderSessionConfig(
    val sessionToken: String,
    val mediaType: Int,
    val mimeType: String,
    val codecsString: String = "",
    val packetFormat: Int = DecoderPluginContract.PACKET_FORMAT_RAW,
    val inputPoolId: Int,
    val inputSlotCount: Int,
    val inputSlotSizeBytes: Int,
    val outputPoolId: Int,
    val outputSlotCount: Int,
    val outputSlotSizeBytes: Int,
    val sampleRateHz: Int = 0,
    val channelCount: Int = 0,
    val preferredPcmEncoding: Int = DecoderPluginContract.PCM_ENCODING_S16LE,
    val width: Int = 0,
    val height: Int = 0,
    val bitDepth: Int = 0,
    val colorSpace: Int = DecoderPluginContract.COLOR_SPACE_UNSPECIFIED,
    val colorRange: Int = DecoderPluginContract.COLOR_RANGE_UNSPECIFIED,
    val colorTransfer: Int = DecoderPluginContract.COLOR_TRANSFER_UNSPECIFIED,
    val hdrStaticInfo: ByteArray? = null,
    val inlineInitData: List<ByteArray> = emptyList(),
    val sharedInitDataTotalBytes: Int = 0,
) : Parcelable {
    /**
     * 校验会话配置全部必填字段、槽位尺寸与初始化数据内联上限是否合法。
     *
     * @return 全部必填参数与共享池上下限合法时返回真，否则返回假。
     */
    fun isValid(): Boolean {
        val totalInlineBytes = inlineInitData.sumOf { it.size.toLong() }
        val validInit =
            inlineInitData.size <= DecoderPluginContract.MAX_INIT_DATA_SEGMENTS &&
                totalInlineBytes <= DecoderPluginContract.MAX_INLINE_INIT_DATA_BYTES.toLong()
        val validHdr =
            hdrStaticInfo == null || hdrStaticInfo.size == DecoderPluginContract.HDR_STATIC_INFO_BYTES
        val validPools =
            inputSlotCount > 0 &&
                inputSlotSizeBytes > 0 &&
                outputSlotCount > 0 &&
                outputSlotSizeBytes > 0
        return sessionToken.isNotBlank() &&
            mimeType.isNotBlank() &&
            !mimeType.contains('*') &&
            validInit &&
            validHdr &&
            validPools &&
            sharedInitDataTotalBytes >= 0
    }

    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) {
        val totalInline = inlineInitData.sumOf { it.size.toLong() }
        require(inlineInitData.size <= DecoderPluginContract.MAX_INIT_DATA_SEGMENTS) {
            "初始化数据分段数超限：${inlineInitData.size}"
        }
        require(totalInline <= DecoderPluginContract.MAX_INLINE_INIT_DATA_BYTES.toLong()) {
            "内联初始化数据总字节数超过 8 KiB 上限：$totalInline"
        }
        ParcelEnvelope.write(dest, WIRE_VERSION) { p ->
            p.writeString(sessionToken)
            p.writeInt(mediaType)
            p.writeString(mimeType)
            p.writeString(codecsString)
            p.writeInt(packetFormat)
            p.writeInt(inputPoolId)
            p.writeInt(inputSlotCount)
            p.writeInt(inputSlotSizeBytes)
            p.writeInt(outputPoolId)
            p.writeInt(outputSlotCount)
            p.writeInt(outputSlotSizeBytes)
            p.writeInt(sampleRateHz)
            p.writeInt(channelCount)
            p.writeInt(preferredPcmEncoding)
            p.writeInt(width)
            p.writeInt(height)
            p.writeInt(bitDepth)
            p.writeInt(colorSpace)
            p.writeInt(colorRange)
            p.writeInt(colorTransfer)
            ParcelEnvelope.writeNullableByteArray(p, hdrStaticInfo)
            p.writeInt(inlineInitData.size)
            inlineInitData.forEach { seg -> ParcelEnvelope.writeNullableByteArray(p, seg) }
            p.writeInt(sharedInitDataTotalBytes)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecoderSessionConfig) return false
        return sameIdentityAndPool(other) &&
            sameMediaGeometry(other) &&
            sameBinaryAttachments(other)
    }

    private fun sameIdentityAndPool(other: DecoderSessionConfig): Boolean =
        sessionToken == other.sessionToken &&
            mediaType == other.mediaType &&
            mimeType == other.mimeType &&
            codecsString == other.codecsString &&
            packetFormat == other.packetFormat &&
            inputPoolId == other.inputPoolId &&
            inputSlotCount == other.inputSlotCount &&
            inputSlotSizeBytes == other.inputSlotSizeBytes &&
            outputPoolId == other.outputPoolId &&
            outputSlotCount == other.outputSlotCount &&
            outputSlotSizeBytes == other.outputSlotSizeBytes

    private fun sameMediaGeometry(other: DecoderSessionConfig): Boolean =
        sampleRateHz == other.sampleRateHz &&
            channelCount == other.channelCount &&
            preferredPcmEncoding == other.preferredPcmEncoding &&
            width == other.width &&
            height == other.height &&
            bitDepth == other.bitDepth &&
            colorSpace == other.colorSpace &&
            colorRange == other.colorRange &&
            colorTransfer == other.colorTransfer &&
            sharedInitDataTotalBytes == other.sharedInitDataTotalBytes

    private fun sameBinaryAttachments(other: DecoderSessionConfig): Boolean {
        val sameHdr =
            (hdrStaticInfo == null && other.hdrStaticInfo == null) ||
                (hdrStaticInfo != null && other.hdrStaticInfo != null && hdrStaticInfo.contentEquals(other.hdrStaticInfo))
        val sameInit =
            inlineInitData.size == other.inlineInitData.size &&
                inlineInitData.indices.all { idx -> inlineInitData[idx].contentEquals(other.inlineInitData[idx]) }
        return sameHdr && sameInit
    }

    override fun hashCode(): Int {
        var result = sessionToken.hashCode()
        result = 31 * result + mediaType
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + inputPoolId
        result = 31 * result + outputPoolId
        result = 31 * result + (hdrStaticInfo?.contentHashCode() ?: 0)
        return result
    }

    /** 提供 `Parcelable.Creator` 与序列化版本号常量。 */
    companion object {
        private const val WIRE_VERSION = 1

        /** Android Parcel 反序列化构造器，严格校验内联初始化数据与静态 HDR 元数据边界。 */
        @JvmField
        val CREATOR: Parcelable.Creator<DecoderSessionConfig> =
            object : Parcelable.Creator<DecoderSessionConfig> {
                override fun createFromParcel(source: Parcel): DecoderSessionConfig =
                    ParcelEnvelope.read(source) { _, _ ->
                        val token = ParcelEnvelope.readBoundedString(source)
                        val mediaType = source.readInt()
                        val mime = ParcelEnvelope.readBoundedString(source)
                        val codecs = ParcelEnvelope.readBoundedString(source)
                        val packetFormat = source.readInt()
                        val inPoolId = source.readInt()
                        val inSlotCount = source.readInt()
                        val inSlotSize = source.readInt()
                        val outPoolId = source.readInt()
                        val outSlotCount = source.readInt()
                        val outSlotSize = source.readInt()
                        val sampleRate = source.readInt()
                        val channels = source.readInt()
                        val pcmEnc = source.readInt()
                        val width = source.readInt()
                        val height = source.readInt()
                        val bitDepth = source.readInt()
                        val colorSpace = source.readInt()
                        val colorRange = source.readInt()
                        val colorTransfer = source.readInt()
                        val hdrStatic = ParcelEnvelope.readBoundedByteArray(source, DecoderPluginContract.HDR_STATIC_INFO_BYTES)
                        require(hdrStatic == null || hdrStatic.size == DecoderPluginContract.HDR_STATIC_INFO_BYTES) {
                            "静态 HDR 元数据必须为 25 字节"
                        }
                        val segCount = source.readInt()
                        require(segCount in 0..DecoderPluginContract.MAX_INIT_DATA_SEGMENTS) {
                            "初始化数据分段数越界：$segCount"
                        }
                        var totalInline = 0L
                        val segments = ArrayList<ByteArray>(segCount)
                        repeat(segCount) {
                            val seg =
                                requireNotNull(
                                    ParcelEnvelope.readBoundedByteArray(source, DecoderPluginContract.MAX_INLINE_INIT_DATA_BYTES),
                                ) { "内联初始化数据不允许 null 段" }
                            totalInline += seg.size.toLong()
                            require(totalInline <= DecoderPluginContract.MAX_INLINE_INIT_DATA_BYTES.toLong()) {
                                "内联初始化数据总长度超过 8 KiB：$totalInline"
                            }
                            segments += seg
                        }
                        val sharedInitBytes = source.readInt()
                        require(sharedInitBytes >= 0) { "共享初始化数据长度不得为负：$sharedInitBytes" }
                        DecoderSessionConfig(
                            sessionToken = token,
                            mediaType = mediaType,
                            mimeType = mime,
                            codecsString = codecs,
                            packetFormat = packetFormat,
                            inputPoolId = inPoolId,
                            inputSlotCount = inSlotCount,
                            inputSlotSizeBytes = inSlotSize,
                            outputPoolId = outPoolId,
                            outputSlotCount = outSlotCount,
                            outputSlotSizeBytes = outSlotSize,
                            sampleRateHz = sampleRate,
                            channelCount = channels,
                            preferredPcmEncoding = pcmEnc,
                            width = width,
                            height = height,
                            bitDepth = bitDepth,
                            colorSpace = colorSpace,
                            colorRange = colorRange,
                            colorTransfer = colorTransfer,
                            hdrStaticInfo = hdrStatic,
                            inlineInitData = segments,
                            sharedInitDataTotalBytes = sharedInitBytes,
                        )
                    }

                override fun newArray(size: Int): Array<DecoderSessionConfig?> = arrayOfNulls(size)
            }
    }
}

/**
 * 宿主提交给隔离插件的输入压缩包有界描述符（严禁携带原始媒体字节数组）。
 *
 * @property poolId 所属输入共享内存池标识。
 * @property slotIndex 输入槽位索引。
 * @property offsetBytes 相对共享内存池起点的绝对字节偏移。
 * @property lengthBytes 有效压缩包字节长度。
 * @property ptsUs 样本呈现时间戳，单位微秒，未知时为 [DecoderPluginContract.TIME_UNSET]。
 * @property flags 样本标志位（关键帧、仅解码、时间轴中断、EOS、共享初始化数据等）。
 * @property generation 所属 Seek/Flush 代次编号。
 * @property leaseSeq 本槽位单调递增租约序号。
 */
data class InputBufferDescriptor(
    val poolId: Int,
    val slotIndex: Int,
    val offsetBytes: Int,
    val lengthBytes: Int,
    val ptsUs: Long,
    val flags: Int,
    val generation: Long,
    val leaseSeq: Long,
) : Parcelable {
    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) {
        ParcelEnvelope.write(dest, WIRE_VERSION) { p ->
            p.writeInt(poolId)
            p.writeInt(slotIndex)
            p.writeInt(offsetBytes)
            p.writeInt(lengthBytes)
            p.writeLong(ptsUs)
            p.writeInt(this.flags)
            p.writeLong(generation)
            p.writeLong(leaseSeq)
        }
    }

    /** 提供 `Parcelable.Creator` 与序列化版本号常量。 */
    companion object {
        private const val WIRE_VERSION = 1

        /** Android Parcel 反序列化构造器。 */
        @JvmField
        val CREATOR: Parcelable.Creator<InputBufferDescriptor> =
            object : Parcelable.Creator<InputBufferDescriptor> {
                override fun createFromParcel(source: Parcel): InputBufferDescriptor =
                    ParcelEnvelope.read(source) { _, _ ->
                        InputBufferDescriptor(
                            poolId = source.readInt(),
                            slotIndex = source.readInt(),
                            offsetBytes = source.readInt(),
                            lengthBytes = source.readInt(),
                            ptsUs = source.readLong(),
                            flags = source.readInt(),
                            generation = source.readLong(),
                            leaseSeq = source.readLong(),
                        )
                    }

                override fun newArray(size: Int): Array<InputBufferDescriptor?> = arrayOfNulls(size)
            }
    }
}

/**
 * 隔离插件回传给宿主的解码输出帧/音频块有界描述符。
 *
 * 宿主收到后必须先复制并在本地校验范围、算术溢出与池容量，禁止读取可变共享区中的控制长度。
 *
 * @property poolId 所属输出共享内存池标识。
 * @property slotIndex 输出槽位索引。
 * @property offsetBytes 相对输出共享内存池起点的绝对字节偏移。
 * @property lengthBytes 有效解码数据字节长度。
 * @property ptsUs 呈现时间戳，单位微秒。
 * @property flags 输出标志位（关键帧、仅解码、EOS 等）。
 * @property generation 所属 Seek/Flush 代次编号。
 * @property leaseSeq 槽位租约单调序号。
 * @property width 视频帧有效显示宽度像素（音频为 0）。
 * @property height 视频帧有效显示高度像素（音频为 0）。
 * @property bitDepth 视频像素位深（8 或 10，音频为 0）。
 * @property strideY 视频亮度平面行步长字节数（音频为 0）。
 * @property strideUV 视频色度 U（及默认 V）平面行步长字节数（音频为 0）。
 * @property pixelFormat 视频平面格式常量（音频为 0）。
 * @property sampleRateHz 音频采样率（Hz，视频为 0）。
 * @property channelCount 音频源声道数（视频为 0）。
 * @property pcmEncoding 音频交错 PCM 编码常量（视频为 0）。
 * @property colorSpace 视频色彩空间常量。
 * @property colorRange 视频色彩范围常量。
 * @property colorTransfer 视频光电传递特性常量。
 * @property formatVersion 当前输出帧归属的格式版本单调编号（分辨率/布局变更时递增）。
 * @property frameSeq 当前代次内单调递增的视频帧序号（用于区分同 PTS 的不同帧）。
 * @property durationUs 帧呈现时长，单位微秒，未知时为 [DecoderPluginContract.TIME_UNSET]。
 * @property planeOffsetY Y 平面相对本槽起点 [offsetBytes] 的字节偏移（默认 0）。
 * @property planeOffsetU U 平面相对本槽起点 [offsetBytes] 的字节偏移；负值表示紧随 Y 平面之后。
 * @property planeOffsetV V 平面相对本槽起点 [offsetBytes] 的字节偏移；负值表示紧随 U 平面之后。
 * @property strideV V 平面独立行步长字节数；非正值表示与 [strideUV] 相同。
 * @property codedWidth 编码像素缓冲区宽度；非正值表示等于 [width]。
 * @property codedHeight 编码像素缓冲区高度；非正值表示等于 [height]。
 * @property cropLeft 显示裁剪区左边界像素坐标（默认 0）。
 * @property cropTop 显示裁剪区上边界像素坐标（默认 0）。
 * @property cropWidth 显示裁剪区宽度像素（支持奇数裁剪）；非正值表示等于 [width]。
 * @property cropHeight 显示裁剪区高度像素（支持奇数裁剪）；非正值表示等于 [height]。
 * @property pixelAspectRatioNum 像素宽高比（SAR）分子，默认 1。
 * @property pixelAspectRatioDen 像素宽高比（SAR）分母，默认 1。
 */
data class OutputBufferDescriptor(
    val poolId: Int,
    val slotIndex: Int,
    val offsetBytes: Int,
    val lengthBytes: Int,
    val ptsUs: Long,
    val flags: Int,
    val generation: Long,
    val leaseSeq: Long,
    val width: Int = 0,
    val height: Int = 0,
    val bitDepth: Int = 0,
    val strideY: Int = 0,
    val strideUV: Int = 0,
    val pixelFormat: Int = 0,
    val sampleRateHz: Int = 0,
    val channelCount: Int = 0,
    val pcmEncoding: Int = 0,
    val colorSpace: Int = DecoderPluginContract.COLOR_SPACE_UNSPECIFIED,
    val colorRange: Int = DecoderPluginContract.COLOR_RANGE_UNSPECIFIED,
    val colorTransfer: Int = DecoderPluginContract.COLOR_TRANSFER_UNSPECIFIED,
    val formatVersion: Int = 0,
    val frameSeq: Long = 0L,
    val durationUs: Long = DecoderPluginContract.TIME_UNSET,
    val planeOffsetY: Int = 0,
    val planeOffsetU: Int = -1,
    val planeOffsetV: Int = -1,
    val strideV: Int = 0,
    val codedWidth: Int = 0,
    val codedHeight: Int = 0,
    val cropLeft: Int = 0,
    val cropTop: Int = 0,
    val cropWidth: Int = 0,
    val cropHeight: Int = 0,
    val pixelAspectRatioNum: Int = 1,
    val pixelAspectRatioDen: Int = 1,
) : Parcelable {
    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) {
        ParcelEnvelope.write(dest, WIRE_VERSION) { p ->
            p.writeInt(poolId)
            p.writeInt(slotIndex)
            p.writeInt(offsetBytes)
            p.writeInt(lengthBytes)
            p.writeLong(ptsUs)
            p.writeInt(this.flags)
            p.writeLong(generation)
            p.writeLong(leaseSeq)
            p.writeInt(width)
            p.writeInt(height)
            p.writeInt(bitDepth)
            p.writeInt(strideY)
            p.writeInt(strideUV)
            p.writeInt(pixelFormat)
            p.writeInt(sampleRateHz)
            p.writeInt(channelCount)
            p.writeInt(pcmEncoding)
            p.writeInt(colorSpace)
            p.writeInt(colorRange)
            p.writeInt(colorTransfer)
            p.writeInt(formatVersion)
            p.writeLong(frameSeq)
            p.writeLong(durationUs)
            p.writeInt(planeOffsetY)
            p.writeInt(planeOffsetU)
            p.writeInt(planeOffsetV)
            p.writeInt(strideV)
            p.writeInt(codedWidth)
            p.writeInt(codedHeight)
            p.writeInt(cropLeft)
            p.writeInt(cropTop)
            p.writeInt(cropWidth)
            p.writeInt(cropHeight)
            p.writeInt(pixelAspectRatioNum)
            p.writeInt(pixelAspectRatioDen)
        }
    }

    /** 提供 `Parcelable.Creator` 与序列化版本号常量。 */
    companion object {
        private const val WIRE_VERSION = 2
        private const val WIRE_VERSION_V2 = 2
        private const val V2_EXTENSION_BYTES = 68

        /** Android Parcel 反序列化构造器（按信封版本号严格区分 v1 与 v2+ 字段并前向跳读未知尾字节）。 */
        @JvmField
        val CREATOR: Parcelable.Creator<OutputBufferDescriptor> =
            object : Parcelable.Creator<OutputBufferDescriptor> {
                override fun createFromParcel(source: Parcel): OutputBufferDescriptor =
                    ParcelEnvelope.read(source) { wireVersion, endPosition ->
                        val poolId = source.readInt()
                        val slotIndex = source.readInt()
                        val offsetBytes = source.readInt()
                        val lengthBytes = source.readInt()
                        val ptsUs = source.readLong()
                        val bufFlags = source.readInt()
                        val generation = source.readLong()
                        val leaseSeq = source.readLong()
                        val width = source.readInt()
                        val height = source.readInt()
                        val bitDepth = source.readInt()
                        val strideY = source.readInt()
                        val strideUV = source.readInt()
                        val pixelFormat = source.readInt()
                        val sampleRateHz = source.readInt()
                        val channelCount = source.readInt()
                        val pcmEncoding = source.readInt()
                        val colorSpace = source.readInt()
                        val colorRange = source.readInt()
                        val colorTransfer = source.readInt()
                        if (wireVersion >= WIRE_VERSION_V2) {
                            require(endPosition - source.dataPosition() >= V2_EXTENSION_BYTES) {
                                "OutputBufferDescriptor v$wireVersion 缺少必填尾部字段"
                            }
                            OutputBufferDescriptor(
                                poolId = poolId,
                                slotIndex = slotIndex,
                                offsetBytes = offsetBytes,
                                lengthBytes = lengthBytes,
                                ptsUs = ptsUs,
                                flags = bufFlags,
                                generation = generation,
                                leaseSeq = leaseSeq,
                                width = width,
                                height = height,
                                bitDepth = bitDepth,
                                strideY = strideY,
                                strideUV = strideUV,
                                pixelFormat = pixelFormat,
                                sampleRateHz = sampleRateHz,
                                channelCount = channelCount,
                                pcmEncoding = pcmEncoding,
                                colorSpace = colorSpace,
                                colorRange = colorRange,
                                colorTransfer = colorTransfer,
                                formatVersion = source.readInt(),
                                frameSeq = source.readLong(),
                                durationUs = source.readLong(),
                                planeOffsetY = source.readInt(),
                                planeOffsetU = source.readInt(),
                                planeOffsetV = source.readInt(),
                                strideV = source.readInt(),
                                codedWidth = source.readInt(),
                                codedHeight = source.readInt(),
                                cropLeft = source.readInt(),
                                cropTop = source.readInt(),
                                cropWidth = source.readInt(),
                                cropHeight = source.readInt(),
                                pixelAspectRatioNum = source.readInt(),
                                pixelAspectRatioDen = source.readInt(),
                            )
                        } else {
                            OutputBufferDescriptor(
                                poolId = poolId,
                                slotIndex = slotIndex,
                                offsetBytes = offsetBytes,
                                lengthBytes = lengthBytes,
                                ptsUs = ptsUs,
                                flags = bufFlags,
                                generation = generation,
                                leaseSeq = leaseSeq,
                                width = width,
                                height = height,
                                bitDepth = bitDepth,
                                strideY = strideY,
                                strideUV = strideUV,
                                pixelFormat = pixelFormat,
                                sampleRateHz = sampleRateHz,
                                channelCount = channelCount,
                                pcmEncoding = pcmEncoding,
                                colorSpace = colorSpace,
                                colorRange = colorRange,
                                colorTransfer = colorTransfer,
                            )
                        }
                    }

                override fun newArray(size: Int): Array<OutputBufferDescriptor?> = arrayOfNulls(size)
            }
    }
}

/**
 * 解码过程中确认或变更的输出媒体格式通知载荷。
 *
 * @property mediaType 媒体类型（音频或视频）。
 * @property sampleRateHz 音频采样率（Hz，视频为 0）。
 * @property channelCount 音频源声道数（视频为 0）。
 * @property channelMask 音频声道布局掩码（未知为 0）。
 * @property pcmEncoding 音频交错 PCM 编码常量。
 * @property width 视频帧有效显示宽度像素（音频为 0）。
 * @property height 视频帧有效显示高度像素（音频为 0）。
 * @property bitDepth 视频像素位深（8 或 10）。
 * @property pixelFormat 视频平面格式常量。
 * @property colorSpace 视频色彩空间常量。
 * @property colorRange 视频色彩范围常量。
 * @property colorTransfer 视频光电传递特性常量。
 * @property hdrStaticInfo 可选 25 字节 CTA-861.3 静态 HDR 元数据。
 * @property formatVersion 格式版本单调编号（分辨率或色彩布局变化时递增）。
 * @property codedWidth 编码像素缓冲区宽度，非正值表示等于 [width]。
 * @property codedHeight 编码像素缓冲区高度，非正值表示等于 [height]。
 * @property cropLeft 显示裁剪区左边界像素坐标。
 * @property cropTop 显示裁剪区上边界像素坐标。
 * @property cropWidth 显示裁剪区宽度像素，非正值表示等于 [width]。
 * @property cropHeight 显示裁剪区高度像素，非正值表示等于 [height]。
 * @property pixelAspectRatioNum 像素宽高比分子，默认 1。
 * @property pixelAspectRatioDen 像素宽高比分母，默认 1。
 * @property requiredOutputSlotBytes 插件写出该格式单帧（含非紧密行步长）所需的最小输出槽位字节数，0 表示按默认公式估算。
 */
data class DecodedFormatInfo(
    val mediaType: Int,
    val sampleRateHz: Int = 0,
    val channelCount: Int = 0,
    val channelMask: Int = 0,
    val pcmEncoding: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val bitDepth: Int = 0,
    val pixelFormat: Int = 0,
    val colorSpace: Int = DecoderPluginContract.COLOR_SPACE_UNSPECIFIED,
    val colorRange: Int = DecoderPluginContract.COLOR_RANGE_UNSPECIFIED,
    val colorTransfer: Int = DecoderPluginContract.COLOR_TRANSFER_UNSPECIFIED,
    val hdrStaticInfo: ByteArray? = null,
    val formatVersion: Int = 0,
    val codedWidth: Int = 0,
    val codedHeight: Int = 0,
    val cropLeft: Int = 0,
    val cropTop: Int = 0,
    val cropWidth: Int = 0,
    val cropHeight: Int = 0,
    val pixelAspectRatioNum: Int = 1,
    val pixelAspectRatioDen: Int = 1,
    val requiredOutputSlotBytes: Int = 0,
) : Parcelable {
    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) {
        ParcelEnvelope.write(dest, WIRE_VERSION) { p ->
            p.writeInt(mediaType)
            p.writeInt(sampleRateHz)
            p.writeInt(channelCount)
            p.writeInt(channelMask)
            p.writeInt(pcmEncoding)
            p.writeInt(width)
            p.writeInt(height)
            p.writeInt(bitDepth)
            p.writeInt(pixelFormat)
            p.writeInt(colorSpace)
            p.writeInt(colorRange)
            p.writeInt(colorTransfer)
            ParcelEnvelope.writeNullableByteArray(p, hdrStaticInfo)
            p.writeInt(formatVersion)
            p.writeInt(codedWidth)
            p.writeInt(codedHeight)
            p.writeInt(cropLeft)
            p.writeInt(cropTop)
            p.writeInt(cropWidth)
            p.writeInt(cropHeight)
            p.writeInt(pixelAspectRatioNum)
            p.writeInt(pixelAspectRatioDen)
            p.writeInt(requiredOutputSlotBytes)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedFormatInfo) return false
        return equalsAudioAndColor(other) && equalsVideoGeometry(other) && equalsHdrStaticInfo(other)
    }

    private fun equalsAudioAndColor(other: DecodedFormatInfo): Boolean =
        mediaType == other.mediaType &&
            sampleRateHz == other.sampleRateHz &&
            channelCount == other.channelCount &&
            channelMask == other.channelMask &&
            pcmEncoding == other.pcmEncoding &&
            bitDepth == other.bitDepth &&
            pixelFormat == other.pixelFormat &&
            colorSpace == other.colorSpace &&
            colorRange == other.colorRange &&
            colorTransfer == other.colorTransfer

    private fun equalsVideoGeometry(other: DecodedFormatInfo): Boolean =
        width == other.width &&
            height == other.height &&
            formatVersion == other.formatVersion &&
            codedWidth == other.codedWidth &&
            codedHeight == other.codedHeight &&
            cropLeft == other.cropLeft &&
            cropTop == other.cropTop &&
            cropWidth == other.cropWidth &&
            cropHeight == other.cropHeight &&
            pixelAspectRatioNum == other.pixelAspectRatioNum &&
            pixelAspectRatioDen == other.pixelAspectRatioDen &&
            requiredOutputSlotBytes == other.requiredOutputSlotBytes

    private fun equalsHdrStaticInfo(other: DecodedFormatInfo): Boolean =
        when {
            hdrStaticInfo == null && other.hdrStaticInfo == null -> true
            hdrStaticInfo != null && other.hdrStaticInfo != null -> hdrStaticInfo.contentEquals(other.hdrStaticInfo)
            else -> false
        }

    override fun hashCode(): Int {
        var result = mediaType
        result = 31 * result + sampleRateHz
        result = 31 * result + channelCount
        result = 31 * result + width
        result = 31 * result + height
        result = 31 * result + formatVersion
        result = 31 * result + (hdrStaticInfo?.contentHashCode() ?: 0)
        return result
    }

    /** 提供 `Parcelable.Creator` 与序列化版本号常量。 */
    companion object {
        private const val WIRE_VERSION = 2
        private const val WIRE_VERSION_V2 = 2
        private const val V2_EXTENSION_BYTES = 40

        /** Android Parcel 反序列化构造器（按信封版本号严格区分 v1 与 v2+ 字段并前向跳读未知尾字节）。 */
        @JvmField
        val CREATOR: Parcelable.Creator<DecodedFormatInfo> =
            object : Parcelable.Creator<DecodedFormatInfo> {
                override fun createFromParcel(source: Parcel): DecodedFormatInfo =
                    ParcelEnvelope.read(source) { wireVersion, endPosition ->
                        val mediaType = source.readInt()
                        val sampleRate = source.readInt()
                        val channels = source.readInt()
                        val channelMask = source.readInt()
                        val pcmEnc = source.readInt()
                        val width = source.readInt()
                        val height = source.readInt()
                        val bitDepth = source.readInt()
                        val pixelFormat = source.readInt()
                        val colorSpace = source.readInt()
                        val colorRange = source.readInt()
                        val colorTransfer = source.readInt()
                        val hdr = ParcelEnvelope.readBoundedByteArray(source, DecoderPluginContract.HDR_STATIC_INFO_BYTES)
                        require(hdr == null || hdr.size == DecoderPluginContract.HDR_STATIC_INFO_BYTES) {
                            "静态 HDR 元数据必须为 25 字节"
                        }
                        if (wireVersion >= WIRE_VERSION_V2) {
                            require(endPosition - source.dataPosition() >= V2_EXTENSION_BYTES) {
                                "DecodedFormatInfo v$wireVersion 缺少必填尾部字段"
                            }
                            DecodedFormatInfo(
                                mediaType = mediaType,
                                sampleRateHz = sampleRate,
                                channelCount = channels,
                                channelMask = channelMask,
                                pcmEncoding = pcmEnc,
                                width = width,
                                height = height,
                                bitDepth = bitDepth,
                                pixelFormat = pixelFormat,
                                colorSpace = colorSpace,
                                colorRange = colorRange,
                                colorTransfer = colorTransfer,
                                hdrStaticInfo = hdr,
                                formatVersion = source.readInt(),
                                codedWidth = source.readInt(),
                                codedHeight = source.readInt(),
                                cropLeft = source.readInt(),
                                cropTop = source.readInt(),
                                cropWidth = source.readInt(),
                                cropHeight = source.readInt(),
                                pixelAspectRatioNum = source.readInt(),
                                pixelAspectRatioDen = source.readInt(),
                                requiredOutputSlotBytes = source.readInt(),
                            )
                        } else {
                            DecodedFormatInfo(
                                mediaType = mediaType,
                                sampleRateHz = sampleRate,
                                channelCount = channels,
                                channelMask = channelMask,
                                pcmEncoding = pcmEnc,
                                width = width,
                                height = height,
                                bitDepth = bitDepth,
                                pixelFormat = pixelFormat,
                                colorSpace = colorSpace,
                                colorRange = colorRange,
                                colorTransfer = colorTransfer,
                                hdrStaticInfo = hdr,
                            )
                        }
                    }

                override fun newArray(size: Int): Array<DecodedFormatInfo?> = arrayOfNulls(size)
            }
    }
}
