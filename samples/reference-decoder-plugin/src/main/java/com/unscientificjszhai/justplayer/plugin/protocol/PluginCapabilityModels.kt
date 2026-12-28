package com.unscientificjszhai.justplayer.plugin.protocol

import android.os.Parcel
import android.os.Parcelable

/**
 * 描述插件支持的单个规范 MIME 编解码能力条目。
 *
 * @property mediaType 媒体类型（[DecoderPluginContract.MEDIA_TYPE_AUDIO] 或 [DecoderPluginContract.MEDIA_TYPE_VIDEO]）。
 * @property mimeType 规范化小写 MIME 字符串（如 `audio/flac`、`video/av01`），严禁通配符。
 * @property codecDisplayName 面向诊断与媒体信息展示的简洁解码器名称（如 `dav1d AV1`）。
 * @property supportedPacketFormats 插件显式声明支持的输入封包形态位掩码。
 * @property maxInputBytes 该编码允许的单包最大字节数。
 * @property maxConcurrentSessions 该编码允许的最大并发会话数。
 * @property maxAudioChannels 音频最大支持源声道数（视频为 0）。
 * @property supportedPcmEncodings 音频支持输出的交错 PCM 编码位掩码（`1 shl PCM_ENCODING_*`）。
 * @property maxVideoWidth 视频最大支持宽度像素（音频为 0）。
 * @property maxVideoHeight 视频最大支持高度像素（音频为 0）。
 * @property supportedBitDepths 视频支持的像素位深位掩码（如 `1 shl 8`、`1 shl 10`）。
 * @property supportedPixelFormats 视频支持输出的平面格式位掩码（`1 shl PIXEL_FORMAT_*`）。
 * @property supportsHdrMetadata 视频是否透传/保留 10-bit PQ/HLG 色彩与静态 HDR 元数据。
 * @property supportsFrameStep 是否支持暂停态单帧精确解码。
 * @property maxVideoProfile 可选支持的最高视频 Profile 数值（0 表示未设限或由初始化期判定）。
 * @property maxVideoLevel 可选支持的最高视频 Level 数值（0 表示未设限或由初始化期判定）。
 */
data class CodecCapability(
    val mediaType: Int,
    val mimeType: String,
    val codecDisplayName: String,
    val supportedPacketFormats: Int,
    val maxInputBytes: Int,
    val maxConcurrentSessions: Int = 1,
    val maxAudioChannels: Int = 0,
    val supportedPcmEncodings: Int = 0,
    val maxVideoWidth: Int = 0,
    val maxVideoHeight: Int = 0,
    val supportedBitDepths: Int = 0,
    val supportedPixelFormats: Int = 0,
    val supportsHdrMetadata: Boolean = false,
    val supportsFrameStep: Boolean = false,
    val maxVideoProfile: Int = 0,
    val maxVideoLevel: Int = 0,
) : Parcelable {
    /**
     * 校验当前能力条目是否包含合法的非通配 MIME、正输入上限及有效封包声明。
     *
     * @return 全部必填字段与上下限合法时返回真，否则返回假。
     */
    fun isValid(): Boolean {
        val validMime = mimeType.isNotBlank() && !mimeType.contains('*') && mimeType.contains('/')
        val validMediaType =
            mediaType == DecoderPluginContract.MEDIA_TYPE_AUDIO ||
                mediaType == DecoderPluginContract.MEDIA_TYPE_VIDEO
        return validMime && validMediaType && supportedPacketFormats != 0 && maxInputBytes > 0 && maxConcurrentSessions > 0
    }

    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) {
        ParcelEnvelope.write(dest, WIRE_VERSION) { p ->
            p.writeInt(mediaType)
            p.writeString(mimeType)
            p.writeString(codecDisplayName)
            p.writeInt(supportedPacketFormats)
            p.writeInt(maxInputBytes)
            p.writeInt(maxConcurrentSessions)
            p.writeInt(maxAudioChannels)
            p.writeInt(supportedPcmEncodings)
            p.writeInt(maxVideoWidth)
            p.writeInt(maxVideoHeight)
            p.writeInt(supportedBitDepths)
            p.writeInt(supportedPixelFormats)
            p.writeInt(if (supportsHdrMetadata) 1 else 0)
            p.writeInt(if (supportsFrameStep) 1 else 0)
            p.writeInt(maxVideoProfile)
            p.writeInt(maxVideoLevel)
        }
    }

    /** 提供 `Parcelable.Creator` 与序列化版本号常量。 */
    companion object {
        private const val WIRE_VERSION = 2
        private const val WIRE_VERSION_V2 = 2
        private const val V2_EXTENSION_BYTES = 8

        /** Android Parcel 反序列化构造器（按信封版本号严格区分 v1 与 v2+ 字段并前向跳读未知尾字节）。 */
        @JvmField
        val CREATOR: Parcelable.Creator<CodecCapability> =
            object : Parcelable.Creator<CodecCapability> {
                override fun createFromParcel(source: Parcel): CodecCapability =
                    ParcelEnvelope.read(source) { wireVersion, endPosition ->
                        val mediaType = source.readInt()
                        val mimeType = ParcelEnvelope.readBoundedString(source)
                        val codecDisplayName = ParcelEnvelope.readBoundedString(source)
                        val supportedPacketFormats = source.readInt()
                        val maxInputBytes = source.readInt()
                        val maxConcurrentSessions = source.readInt()
                        val maxAudioChannels = source.readInt()
                        val supportedPcmEncodings = source.readInt()
                        val maxVideoWidth = source.readInt()
                        val maxVideoHeight = source.readInt()
                        val supportedBitDepths = source.readInt()
                        val supportedPixelFormats = source.readInt()
                        val supportsHdrMetadata = source.readInt() != 0
                        val supportsFrameStep = source.readInt() != 0
                        val maxVideoProfile: Int
                        val maxVideoLevel: Int
                        if (wireVersion >= WIRE_VERSION_V2) {
                            require(endPosition - source.dataPosition() >= V2_EXTENSION_BYTES) {
                                "CodecCapability v$wireVersion 缺少必填尾部字段"
                            }
                            maxVideoProfile = source.readInt()
                            maxVideoLevel = source.readInt()
                        } else {
                            maxVideoProfile = 0
                            maxVideoLevel = 0
                        }
                        CodecCapability(
                            mediaType = mediaType,
                            mimeType = mimeType,
                            codecDisplayName = codecDisplayName,
                            supportedPacketFormats = supportedPacketFormats,
                            maxInputBytes = maxInputBytes,
                            maxConcurrentSessions = maxConcurrentSessions,
                            maxAudioChannels = maxAudioChannels,
                            supportedPcmEncodings = supportedPcmEncodings,
                            maxVideoWidth = maxVideoWidth,
                            maxVideoHeight = maxVideoHeight,
                            supportedBitDepths = supportedBitDepths,
                            supportedPixelFormats = supportedPixelFormats,
                            supportsHdrMetadata = supportsHdrMetadata,
                            supportsFrameStep = supportsFrameStep,
                            maxVideoProfile = maxVideoProfile,
                            maxVideoLevel = maxVideoLevel,
                        )
                    }

                override fun newArray(size: Int): Array<CodecCapability?> = arrayOfNulls(size)
            }
    }
}

/**
 * 插件在握手自检期间返回的不可变能力快照清单。
 *
 * @property codecs 插件支持的规范编解码器条目列表，长度上限为 [DecoderPluginContract.MAX_CAPABILITY_ENTRIES]。
 * @property nativeLibraryAbi 当前隔离进程实际加载的原生库 ABI 标识。
 * @property engineSummary 有界引擎说明文本（如 `libdav1d 1.5.3`）。
 */
data class PluginCapabilities(
    val codecs: List<CodecCapability>,
    val nativeLibraryAbi: String,
    val engineSummary: String,
) : Parcelable {
    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) {
        require(codecs.size <= DecoderPluginContract.MAX_CAPABILITY_ENTRIES) {
            "能力条目数超限：${codecs.size}"
        }
        ParcelEnvelope.write(dest, WIRE_VERSION) { p ->
            p.writeString(nativeLibraryAbi)
            p.writeString(engineSummary)
            p.writeInt(codecs.size)
            codecs.forEach { codec -> codec.writeToParcel(p, flags) }
        }
    }

    /** 提供 `Parcelable.Creator` 与序列化版本号常量。 */
    companion object {
        private const val WIRE_VERSION = 1

        /** Android Parcel 反序列化构造器。 */
        @JvmField
        val CREATOR: Parcelable.Creator<PluginCapabilities> =
            object : Parcelable.Creator<PluginCapabilities> {
                override fun createFromParcel(source: Parcel): PluginCapabilities =
                    ParcelEnvelope.read(source) { _, _ ->
                        val abi = ParcelEnvelope.readBoundedString(source)
                        val summary = ParcelEnvelope.readBoundedString(source)
                        val count = source.readInt()
                        require(count in 0..DecoderPluginContract.MAX_CAPABILITY_ENTRIES) {
                            "非法能力条目数：$count"
                        }
                        val items = ArrayList<CodecCapability>(count)
                        repeat(count) {
                            items += CodecCapability.CREATOR.createFromParcel(source)
                        }
                        PluginCapabilities(
                            codecs = items,
                            nativeLibraryAbi = abi,
                            engineSummary = summary,
                        )
                    }

                override fun newArray(size: Int): Array<PluginCapabilities?> = arrayOfNulls(size)
            }
    }
}
