package com.unscientificjszhai.justplayer.plugin.protocol

import android.os.Parcel
import android.os.Parcelable

/**
 * 宿主向隔离解码插件发起首次握手时的请求载荷。
 *
 * @property minProtocolMajor 宿主支持的最低协议主版本号。
 * @property maxProtocolMajor 宿主支持的最高协议主版本号。
 * @property protocolMinor 宿主当前协议次版本号。
 * @property supportedFeatures 宿主声明支持的功能位掩码。
 * @property maxInputPacketBytes 宿主单包输入硬上限字节数。
 * @property maxConcurrentSessions 宿主允许单隔离实例同时持有的最大会话数。
 * @property handshakeNonce 宿主为本次绑定生成的随机归属校验令牌（不含任何媒体路径或凭据）。
 */
data class PluginHandshakeRequest(
    val minProtocolMajor: Int = DecoderPluginContract.PROTOCOL_MAJOR_VERSION,
    val maxProtocolMajor: Int = DecoderPluginContract.PROTOCOL_MAJOR_VERSION,
    val protocolMinor: Int = DecoderPluginContract.PROTOCOL_MINOR_VERSION,
    val supportedFeatures: Long =
        DecoderPluginContract.FEATURE_AUDIO_DECODE or
            DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE or
            DecoderPluginContract.FEATURE_SHARED_MEMORY_INIT_DATA,
    val maxInputPacketBytes: Int = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
    val maxConcurrentSessions: Int = 1,
    val handshakeNonce: String = "",
) : Parcelable {
    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) {
        ParcelEnvelope.write(dest, WIRE_VERSION) { p ->
            p.writeInt(minProtocolMajor)
            p.writeInt(maxProtocolMajor)
            p.writeInt(protocolMinor)
            p.writeLong(supportedFeatures)
            p.writeInt(maxInputPacketBytes)
            p.writeInt(maxConcurrentSessions)
            p.writeString(handshakeNonce)
        }
    }

    /** 提供 `Parcelable.Creator` 与序列化版本号常量。 */
    companion object {
        private const val WIRE_VERSION = 1

        /** Android Parcel 反序列化构造器。 */
        @JvmField
        val CREATOR: Parcelable.Creator<PluginHandshakeRequest> =
            object : Parcelable.Creator<PluginHandshakeRequest> {
                override fun createFromParcel(source: Parcel): PluginHandshakeRequest =
                    ParcelEnvelope.read(source) { _, _ ->
                        PluginHandshakeRequest(
                            minProtocolMajor = source.readInt(),
                            maxProtocolMajor = source.readInt(),
                            protocolMinor = source.readInt(),
                            supportedFeatures = source.readLong(),
                            maxInputPacketBytes = source.readInt(),
                            maxConcurrentSessions = source.readInt(),
                            handshakeNonce = ParcelEnvelope.readBoundedString(source),
                        )
                    }

                override fun newArray(size: Int): Array<PluginHandshakeRequest?> = arrayOfNulls(size)
            }
    }
}

/**
 * 隔离解码插件返回给宿主的握手协商结果与运行态隔离信息。
 *
 * @property errorCode 协商结果错误码，成功时为 [DecoderPluginContract.ERROR_NONE]。
 * @property negotiatedMajor 协商生效的主协议版本号。
 * @property negotiatedMinor 协商生效的次协议版本号。
 * @property negotiatedFeatures 协商生效的共同功能位掩码。
 * @property pluginVersionName 插件人类可读版本字符串。
 * @property pluginVersionCode 插件单调递增整数版本号。
 * @property effectiveMaxInputBytes 协商生效的单包最大输入字节数。
 * @property effectiveMaxConcurrentSessions 协商生效的单实例最大并发会话数。
 * @property isolatedPid 隔离服务运行进程 PID。
 * @property isolatedUid 隔离服务运行进程隔离 UID（通常在 `99000..99999`）。
 * @property selfCheckSummary 有界原生自检摘要（例如免版税解码库版本与 ABI，不含敏感路径）。
 * @property echoedNonce 回显宿主握手随机数，用于双向归属核对。
 */
data class PluginHandshakeResult(
    val errorCode: Int,
    val negotiatedMajor: Int,
    val negotiatedMinor: Int,
    val negotiatedFeatures: Long,
    val pluginVersionName: String,
    val pluginVersionCode: Long,
    val effectiveMaxInputBytes: Int,
    val effectiveMaxConcurrentSessions: Int,
    val isolatedPid: Int,
    val isolatedUid: Int,
    val selfCheckSummary: String,
    val echoedNonce: String,
) : Parcelable {
    /** 握手是否成功并达成协议兼容。 */
    val isCompatible: Boolean
        get() = errorCode == DecoderPluginContract.ERROR_NONE && negotiatedMajor > 0

    override fun describeContents(): Int = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) {
        ParcelEnvelope.write(dest, WIRE_VERSION) { p ->
            p.writeInt(errorCode)
            p.writeInt(negotiatedMajor)
            p.writeInt(negotiatedMinor)
            p.writeLong(negotiatedFeatures)
            p.writeString(pluginVersionName)
            p.writeLong(pluginVersionCode)
            p.writeInt(effectiveMaxInputBytes)
            p.writeInt(effectiveMaxConcurrentSessions)
            p.writeInt(isolatedPid)
            p.writeInt(isolatedUid)
            p.writeString(selfCheckSummary)
            p.writeString(echoedNonce)
        }
    }

    /** 提供 `Parcelable.Creator` 与序列化版本号常量。 */
    companion object {
        private const val WIRE_VERSION = 1

        /** Android Parcel 反序列化构造器。 */
        @JvmField
        val CREATOR: Parcelable.Creator<PluginHandshakeResult> =
            object : Parcelable.Creator<PluginHandshakeResult> {
                override fun createFromParcel(source: Parcel): PluginHandshakeResult =
                    ParcelEnvelope.read(source) { _, _ ->
                        PluginHandshakeResult(
                            errorCode = source.readInt(),
                            negotiatedMajor = source.readInt(),
                            negotiatedMinor = source.readInt(),
                            negotiatedFeatures = source.readLong(),
                            pluginVersionName = ParcelEnvelope.readBoundedString(source),
                            pluginVersionCode = source.readLong(),
                            effectiveMaxInputBytes = source.readInt(),
                            effectiveMaxConcurrentSessions = source.readInt(),
                            isolatedPid = source.readInt(),
                            isolatedUid = source.readInt(),
                            selfCheckSummary = ParcelEnvelope.readBoundedString(source),
                            echoedNonce = ParcelEnvelope.readBoundedString(source),
                        )
                    }

                override fun newArray(size: Int): Array<PluginHandshakeResult?> = arrayOfNulls(size)
            }
    }
}
