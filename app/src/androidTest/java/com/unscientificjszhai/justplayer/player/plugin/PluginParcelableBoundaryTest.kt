package com.unscientificjszhai.justplayer.player.plugin

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SharedMemory
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.plugin.protocol.CodecCapability
import com.unscientificjszhai.justplayer.plugin.protocol.DecodedFormatInfo
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderSessionConfig
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderSession
import com.unscientificjszhai.justplayer.plugin.protocol.InputBufferDescriptor
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import com.unscientificjszhai.justplayer.plugin.protocol.PluginCapabilities
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeRequest
import com.unscientificjszhai.justplayer.plugin.protocol.PluginHandshakeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 在 Android 上验证协议 1.0 的 Binder 事务、[Parcel] 序列化往返、未知尾字段和畸形输入处理。
 */
@RunWith(AndroidJUnit4::class)
class PluginParcelableBoundaryTest {
    /**
     * 用按公开协议读取 Parcel 的独立 Binder 接收宿主提交的输入、输出池重配与关闭请求。
     * 校验事务编号、同步方式、字段顺序和实际传递的共享内存，避免双端同时改错时往返测试仍通过。
     */
    @Test
    fun sessionProxy_sendsInputReconfigureAndCloseUsingPublishedTransactionIds() {
        val operations = mutableListOf<String>()
        val peer =
            object : Binder() {
                override fun onTransact(
                    code: Int,
                    data: Parcel,
                    reply: Parcel?,
                    flags: Int,
                ): Boolean {
                    data.enforceInterface("com.unscientificjszhai.justplayer.plugin.protocol.IDecoderSession")
                    when (code - IBinder.FIRST_CALL_TRANSACTION) {
                        0 -> {
                            assertEquals(IBinder.FLAG_ONEWAY, flags and IBinder.FLAG_ONEWAY)
                            assertEquals(1, data.readInt()) // AIDL 的非空标记
                            assertEquals(1, data.readInt()) // 结构版本
                            assertEquals(44, data.readInt()) // 负载字节数
                            assertEquals(listOf(7, 2, 8192, 512), List(4) { data.readInt() })
                            assertEquals(5_000_000_000L, data.readLong())
                            assertEquals(3, data.readInt())
                            assertEquals(8L, data.readLong())
                            assertEquals(19L, data.readLong())
                            operations += "input"
                        }
                        4 -> {
                            requireNotNull(reply).writeNoException()
                            operations += "close"
                        }
                        5 -> {
                            assertEquals(listOf(9, 3, 4096), List(3) { data.readInt() })
                            assertEquals(1, data.readInt())
                            SharedMemory.CREATOR.createFromParcel(data).use { pool ->
                                assertEquals(3 * 4096, pool.size)
                            }
                            requireNotNull(reply).writeNoException()
                            reply.writeInt(1005) // 插件拒绝扩容，错误码应原样返回
                            operations += "resize"
                        }
                        else -> return false
                    }
                    assertEquals(0, data.dataAvail())
                    return true
                }
            }
        val proxy = IDecoderSession.Stub.asInterface(peer)
        proxy.submitInput(InputBufferDescriptor(7, 2, 8192, 512, 5_000_000_000L, 3, 8L, 19L))
        SharedMemory.create("protocol_test", 3 * 4096).use { pool ->
            assertEquals(1005, proxy.reconfigureOutputPool(9, 3, 4096, pool))
        }
        proxy.closeSession()
        assertEquals(listOf("input", "resize", "close"), operations)
    }

    /**
     * 测试场景：对握手请求/结果、能力清单、会话配置、输入/输出描述符与格式通知执行真实 [Parcel] 往返。
     * 触发操作：依次将 7 类对象写入 `Parcel`、重置偏移并经 `CREATOR.createFromParcel` 反序列化。
     * 预期结果：所有字段（含 25 字节静态 HDR 与分段初始化数据）100% 精确还原。
     */
    @Test
    fun allProtocolParcelables_roundTripThroughAndroidParcelAccurately() {
        val hdr25 = ByteArray(DecoderPluginContract.HDR_STATIC_INFO_BYTES) { idx -> (idx + 1).toByte() }
        val handshakeReq = PluginHandshakeRequest(handshakeNonce = "nonce_a1")
        assertEquals(handshakeReq, parcelRoundTrip(handshakeReq, PluginHandshakeRequest.CREATOR))

        val handshakeRes =
            PluginHandshakeResult(
                errorCode = DecoderPluginContract.ERROR_NONE,
                negotiatedMajor = 1,
                negotiatedMinor = 0,
                negotiatedFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
                pluginVersionName = "1.0.0",
                pluginVersionCode = 1L,
                effectiveMaxInputBytes = 512 * 1024,
                effectiveMaxConcurrentSessions = 2,
                isolatedPid = 1234,
                isolatedUid = 99010,
                selfCheckSummary = "dav1d-1.5.3",
                echoedNonce = "nonce_a1",
            )
        assertEquals(handshakeRes, parcelRoundTrip(handshakeRes, PluginHandshakeResult.CREATOR))

        val caps =
            PluginCapabilities(
                codecs =
                    listOf(
                        CodecCapability(
                            mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                            mimeType = "video/av01",
                            codecDisplayName = "dav1d",
                            supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                            maxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                            maxVideoWidth = 3840,
                            maxVideoHeight = 2160,
                            supportedBitDepths = (1 shl 8) or (1 shl 10),
                            supportedPixelFormats = 1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P,
                            supportsHdrMetadata = true,
                        ),
                    ),
                nativeLibraryAbi = "arm64-v8a",
                engineSummary = "dav1d",
            )
        assertEquals(caps, parcelRoundTrip(caps, PluginCapabilities.CREATOR))

        val cfg =
            DecoderSessionConfig(
                sessionToken = "tok-1",
                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                mimeType = "video/av01",
                codecsString = "av01.0.08M.10",
                inputPoolId = 1,
                inputSlotCount = 4,
                inputSlotSizeBytes = 1024 * 1024,
                outputPoolId = 2,
                outputSlotCount = 3,
                outputSlotSizeBytes = 6 * 1024 * 1024,
                width = 1920,
                height = 1080,
                bitDepth = 10,
                hdrStaticInfo = hdr25,
                inlineInitData = listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5)),
            )
        assertEquals(cfg, parcelRoundTrip(cfg, DecoderSessionConfig.CREATOR))

        val inDesc = InputBufferDescriptor(1, 0, 0, 1024, 33_333L, DecoderPluginContract.BUFFER_FLAG_KEY_FRAME, 2L, 9L)
        assertEquals(inDesc, parcelRoundTrip(inDesc, InputBufferDescriptor.CREATOR))

        val outDesc = OutputBufferDescriptor(2, 1, 4096, 2048, 33_333L, 0, 2L, 10L, width = 1920, height = 1080, bitDepth = 8)
        assertEquals(outDesc, parcelRoundTrip(outDesc, OutputBufferDescriptor.CREATOR))

        val fmtInfo =
            DecodedFormatInfo(
                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                width = 1920,
                height = 1080,
                hdrStaticInfo = hdr25,
            )
        assertEquals(fmtInfo, parcelRoundTrip(fmtInfo, DecodedFormatInfo.CREATOR))
    }

    /**
     * 测试场景：模拟新版宿主在 `PluginHandshakeRequest` 信封尾部追加未知可选字段，读取后继续读取哨兵整数。
     * 触发操作：构造带额外 16 字节未知尾负载的信封 `Parcel` 并紧随写入哨兵整数 `0x55AA`。
     * 预期结果：反序列化器安全跳过未知尾字节并精确停在信封终点，后续读取哨兵整数等于 `0x55AA`。
     */
    @Test
    fun parcelEnvelope_skipsUnknownTrailingFieldsFromNewerMinorVersion() {
        val parcel = Parcel.obtain()
        try {
            val base =
                PluginHandshakeRequest(
                    minProtocolMajor = 1,
                    maxProtocolMajor = 1,
                    protocolMinor = 2,
                    supportedFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
                    maxInputPacketBytes = 65536,
                    maxConcurrentSessions = 1,
                    handshakeNonce = "v2_compat",
                )
            base.writeToParcel(parcel, 0)
            // 改大信封 payloadSize (+16 字节未知未来字段)，在尾部塞入 16 字节未知数据及哨兵
            val origEnd = parcel.dataPosition()
            parcel.setDataPosition(4) // 跳过 wireVersion(4B) 读取原 payloadSize
            val origSize = parcel.readInt()
            parcel.setDataPosition(4)
            parcel.writeInt(origSize + 16)
            parcel.setDataPosition(origEnd)
            parcel.writeByteArray(ByteArray(12)) // 4B length + 12B payload = 16B 未知可选字段
            parcel.writeInt(0x55AA)

            parcel.setDataPosition(0)
            val parsed = PluginHandshakeRequest.CREATOR.createFromParcel(parcel)
            assertEquals(base, parsed)
            assertEquals("未知尾字段后游标必须精确对齐到哨兵整数", 0x55AA, parcel.readInt())
        } finally {
            parcel.recycle()
        }
    }

    /**
     * 读取缺失字段、长度为负或越界的信封和长度不合法的静态 HDR，或写入超过 8 KiB 的内联数据。
     * 上述操作均应抛出 [IllegalArgumentException]，包括后续参数的字节足以补齐缺失字段的情况。
     */
    @Test
    fun malformedParcels_rejectedDeterministicallyWithoutCrashOrOom() {
        // 输入描述符的最后一个 long 不能从信封后紧随的另一个参数借用。
        assertParcelRejected { p ->
            InputBufferDescriptor(1, 0, 0, 8, 7L, 0, 1L, 2L).writeToParcel(p, 0)
            p.setDataPosition(Int.SIZE_BYTES)
            p.writeInt(36)
            p.setDataPosition(0)
            InputBufferDescriptor.CREATOR.createFromParcel(p)
        }

        // 1) 负信封长度
        assertParcelRejected { p ->
            p.writeInt(1)
            p.writeInt(-10)
            p.setDataPosition(0)
            InputBufferDescriptor.CREATOR.createFromParcel(p)
        }

        // 2) 信封长度超出 dataSize
        assertParcelRejected { p ->
            p.writeInt(1)
            p.writeInt(100_000)
            p.writeInt(0)
            p.setDataPosition(0)
            OutputBufferDescriptor.CREATOR.createFromParcel(p)
        }

        // 3) 非 25 字节静态 HDR 元数据
        assertParcelRejected { p ->
            val bad = DecodedFormatInfo(mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO, hdrStaticInfo = ByteArray(10))
            bad.writeToParcel(p, 0)
            p.setDataPosition(0)
            DecodedFormatInfo.CREATOR.createFromParcel(p)
        }

        // 4) 超 8 KiB 内联初始化数据写入即被拒绝
        try {
            val oversized =
                DecoderSessionConfig(
                    sessionToken = "tok-bad",
                    mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                    mimeType = "audio/flac",
                    inputPoolId = 1,
                    inputSlotCount = 8,
                    inputSlotSizeBytes = 65536,
                    outputPoolId = 2,
                    outputSlotCount = 8,
                    outputSlotSizeBytes = 262144,
                    inlineInitData = listOf(ByteArray(DecoderPluginContract.MAX_INLINE_INIT_DATA_BYTES + 1)),
                )
            val p = Parcel.obtain()
            try {
                oversized.writeToParcel(p, 0)
                fail("超过 8 KiB 的内联初始化数据必须被拒绝")
            } finally {
                p.recycle()
            }
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("8 KiB"))
        }
    }

    /**
     * 测试场景：向结构版本 2 的 3 个 `Parcelable` 发送 `wireVersion = 1` 且携带未知尾字节的信封，并紧随哨兵整数。
     * 触发操作：构造 `wireVersion = 1` 且 v1 必填字段后附带非零扩展尾字节及哨兵 `0x66BB` 的 `CodecCapability`、
     * `OutputBufferDescriptor` 与 `DecodedFormatInfo` 信封并反序列化。
     * 预期结果：反序列化器严禁将 v1 未知尾字节误读为 v2 字段（全部 v2 字段严格保持默认值），并精确跳读至哨兵 `0x66BB`。
     */
    @Test
    fun wireVersion1WithUnknownTrailingBytes_readsOnlyV1AndSkipsTailSafely() {
        val sentinel = 0x66BB
        // 1) CodecCapability v1 + 12 字节未知尾负载（非零值）
        run {
            val p = Parcel.obtain()
            try {
                writeEnvelope(p, wireVersion = 1) { dst ->
                    dst.writeInt(DecoderPluginContract.MEDIA_TYPE_VIDEO)
                    dst.writeString("video/av01")
                    dst.writeString("v1-dav1d")
                    dst.writeInt(DecoderPluginContract.PACKET_FORMAT_RAW)
                    dst.writeInt(1024 * 1024)
                    dst.writeInt(2)
                    dst.writeInt(0)
                    dst.writeInt(0)
                    dst.writeInt(1920)
                    dst.writeInt(1080)
                    dst.writeInt(1 shl 8)
                    dst.writeInt(1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P)
                    dst.writeInt(0)
                    dst.writeInt(1)
                    // v1 未知扩展尾字节：若误当成 v2 会读出 77 / 88
                    dst.writeInt(77)
                    dst.writeInt(88)
                    dst.writeInt(99)
                }
                p.writeInt(sentinel)
                p.setDataPosition(0)
                val parsed = CodecCapability.CREATOR.createFromParcel(p)
                assertEquals(0, parsed.maxVideoProfile)
                assertEquals(0, parsed.maxVideoLevel)
                assertEquals(sentinel, p.readInt())
            } finally {
                p.recycle()
            }
        }

        // 2) OutputBufferDescriptor v1 + 16 字节未知尾负载
        run {
            val p = Parcel.obtain()
            try {
                writeEnvelope(p, wireVersion = 1) { dst ->
                    dst.writeInt(2)
                    dst.writeInt(0)
                    dst.writeInt(0)
                    dst.writeInt(4096)
                    dst.writeLong(33_333L)
                    dst.writeInt(0)
                    dst.writeLong(1L)
                    dst.writeLong(1L)
                    dst.writeInt(1920)
                    dst.writeInt(1080)
                    dst.writeInt(8)
                    dst.writeInt(1920)
                    dst.writeInt(960)
                    dst.writeInt(DecoderPluginContract.PIXEL_FORMAT_YUV420P)
                    dst.writeInt(0)
                    dst.writeInt(0)
                    dst.writeInt(0)
                    dst.writeInt(DecoderPluginContract.COLOR_SPACE_BT709)
                    dst.writeInt(DecoderPluginContract.COLOR_RANGE_LIMITED)
                    dst.writeInt(DecoderPluginContract.COLOR_TRANSFER_SDR)
                    dst.writeInt(123)
                    dst.writeLong(456L)
                    dst.writeInt(789)
                }
                p.writeInt(sentinel)
                p.setDataPosition(0)
                val parsed = OutputBufferDescriptor.CREATOR.createFromParcel(p)
                assertEquals(0, parsed.formatVersion)
                assertEquals(0L, parsed.frameSeq)
                assertEquals(DecoderPluginContract.TIME_UNSET, parsed.durationUs)
                assertEquals(-1, parsed.planeOffsetU)
                assertEquals(1, parsed.pixelAspectRatioNum)
                assertEquals(sentinel, p.readInt())
            } finally {
                p.recycle()
            }
        }

        // 3) DecodedFormatInfo v1 + 12 字节未知尾负载
        run {
            val p = Parcel.obtain()
            try {
                writeEnvelope(p, wireVersion = 1) { dst ->
                    dst.writeInt(DecoderPluginContract.MEDIA_TYPE_VIDEO)
                    dst.writeInt(0)
                    dst.writeInt(0)
                    dst.writeInt(0)
                    dst.writeInt(0)
                    dst.writeInt(1920)
                    dst.writeInt(1080)
                    dst.writeInt(8)
                    dst.writeInt(DecoderPluginContract.PIXEL_FORMAT_YUV420P)
                    dst.writeInt(DecoderPluginContract.COLOR_SPACE_BT709)
                    dst.writeInt(DecoderPluginContract.COLOR_RANGE_LIMITED)
                    dst.writeInt(DecoderPluginContract.COLOR_TRANSFER_SDR)
                    dst.writeInt(-1) // hdrStaticInfo = null
                    dst.writeInt(55)
                    dst.writeInt(66)
                    dst.writeInt(77)
                }
                p.writeInt(sentinel)
                p.setDataPosition(0)
                val parsed = DecodedFormatInfo.CREATOR.createFromParcel(p)
                assertEquals(0, parsed.formatVersion)
                assertEquals(0, parsed.codedWidth)
                assertEquals(0, parsed.requiredOutputSlotBytes)
                assertEquals(1, parsed.pixelAspectRatioNum)
                assertEquals(sentinel, p.readInt())
            } finally {
                p.recycle()
            }
        }
    }

    /**
     * 测试场景：向 3 个 v2 `Parcelable` 分别注入 `wireVersion = 0`、`wireVersion = 2` 残缺尾字节包，
     * 以及 `wireVersion = 3` 附带未来扩展尾字节的前向兼容包。
     * 触发操作：篡改 `Parcel` 头部版本或缩短 `payloadBytes` 验证拒绝；增大版本号至 `3` 并追加 12 字节扩展尾数据及哨兵 `0x77CC`。
     * 预期结果：`wireVersion <= 0` 与所有残缺 v2 包均抛出 [IllegalArgumentException]；
     * `wireVersion = 3` 包完整还原全部 v2 字段且游标精确跳至哨兵 `0x77CC`。
     */
    @Test
    fun wireVersion2TruncatedAndVersion3ForwardCompat_enforcedAcrossAllV2Parcelables() {
        val sampleCap =
            CodecCapability(
                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                mimeType = "video/av01",
                codecDisplayName = "dav1d",
                supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                maxInputBytes = 1024 * 1024,
                maxVideoProfile = 2,
                maxVideoLevel = 13,
            )
        val sampleOut =
            OutputBufferDescriptor(
                poolId = 2,
                slotIndex = 0,
                offsetBytes = 0,
                lengthBytes = 4096,
                ptsUs = 66_667L,
                flags = 0,
                generation = 1L,
                leaseSeq = 2L,
                width = 1920,
                height = 1080,
                bitDepth = 10,
                formatVersion = 3,
                frameSeq = 42L,
                durationUs = 33_333L,
                planeOffsetY = 0,
                planeOffsetU = 2048,
                planeOffsetV = 3072,
                strideV = 1024,
                codedWidth = 1920,
                codedHeight = 1088,
                cropLeft = 2,
                cropTop = 2,
                cropWidth = 1916,
                cropHeight = 1076,
                pixelAspectRatioNum = 4,
                pixelAspectRatioDen = 3,
            )
        val sampleFmt =
            DecodedFormatInfo(
                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                width = 1920,
                height = 1080,
                bitDepth = 10,
                formatVersion = 5,
                codedWidth = 1920,
                codedHeight = 1088,
                cropLeft = 0,
                cropTop = 0,
                cropWidth = 1920,
                cropHeight = 1080,
                pixelAspectRatioNum = 1,
                pixelAspectRatioDen = 1,
                requiredOutputSlotBytes = 6 * 1024 * 1024,
            )

        // 1) wireVersion <= 0 必须拒绝
        assertParcelRejected { p ->
            sampleCap.writeToParcel(p, 0)
            p.setDataPosition(0)
            p.writeInt(0)
            p.setDataPosition(0)
            CodecCapability.CREATOR.createFromParcel(p)
        }

        // 2) wireVersion = 2 残缺包（缺最后 4 字节，使剩余长度 < V2_EXTENSION_BYTES）必须全部拒绝
        assertTruncatedV2Rejected(sampleCap, CodecCapability.CREATOR, trimBytes = 4)
        assertTruncatedV2Rejected(sampleOut, OutputBufferDescriptor.CREATOR, trimBytes = 4)
        assertTruncatedV2Rejected(sampleFmt, DecodedFormatInfo.CREATOR, trimBytes = 4)

        // 3) wireVersion = 3 携带 12 字节未来未知扩展尾字段 + 哨兵，必须完整读出 v2 字段并精确跳读至哨兵
        assertVersion3ForwardCompat(sampleCap, CodecCapability.CREATOR)
        assertVersion3ForwardCompat(sampleOut, OutputBufferDescriptor.CREATOR)
        assertVersion3ForwardCompat(sampleFmt, DecodedFormatInfo.CREATOR)
    }

    /**
     * 测试场景：`DecoderSessionConfig.inlineInitData` 包含 `0` 字节空段（合法）与长度前缀为 `-1` 的 `null` 段（非法）。
     * 触发操作：先往返含空段的配置；再将其中一个分段长度前缀改写为 `-1` 触发反序列化。
     * 预期结果：空段配置正常往返且保留空段；含 `-1` `null` 段的信封立即抛出 [IllegalArgumentException]。
     */
    @Test
    fun decoderSessionConfig_rejectsNullInlineInitSegmentAndAllowsEmptySegment() {
        val withEmpty =
            DecoderSessionConfig(
                sessionToken = "tok-empty-seg",
                mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                mimeType = "audio/flac",
                inputPoolId = 1,
                inputSlotCount = 4,
                inputSlotSizeBytes = 65536,
                outputPoolId = 2,
                outputSlotCount = 4,
                outputSlotSizeBytes = 262144,
                inlineInitData = listOf(byteArrayOf(0x66, 0x4C, 0x61, 0x43), ByteArray(0), byteArrayOf(0x01)),
            )
        val roundTripped = parcelRoundTrip(withEmpty, DecoderSessionConfig.CREATOR)
        assertEquals(withEmpty, roundTripped)
        assertEquals(0, roundTripped.inlineInitData[1].size)

        assertParcelRejected { p ->
            writeEnvelope(p, wireVersion = 1) { dst ->
                dst.writeString("tok-null-seg")
                dst.writeInt(DecoderPluginContract.MEDIA_TYPE_AUDIO)
                dst.writeString("audio/flac")
                dst.writeString("")
                dst.writeInt(DecoderPluginContract.PACKET_FORMAT_RAW)
                dst.writeInt(1)
                dst.writeInt(4)
                dst.writeInt(65536)
                dst.writeInt(2)
                dst.writeInt(4)
                dst.writeInt(262144)
                dst.writeInt(48_000)
                dst.writeInt(2)
                dst.writeInt(DecoderPluginContract.PCM_ENCODING_S16LE)
                dst.writeInt(0)
                dst.writeInt(0)
                dst.writeInt(0)
                dst.writeInt(0)
                dst.writeInt(0)
                dst.writeInt(0)
                dst.writeInt(-1) // hdrStaticInfo = null
                dst.writeInt(1) // segmentCount = 1
                dst.writeInt(-1) // 非法 null 初始化分段
                dst.writeInt(0) // sharedInitDataTotalBytes = 0
            }
            p.setDataPosition(0)
            DecoderSessionConfig.CREATOR.createFromParcel(p)
        }
    }

    private fun writeEnvelope(
        parcel: Parcel,
        wireVersion: Int,
        writer: (Parcel) -> Unit,
    ) {
        parcel.writeInt(wireVersion)
        val sizePos = parcel.dataPosition()
        parcel.writeInt(0)
        val start = parcel.dataPosition()
        writer(parcel)
        val end = parcel.dataPosition()
        parcel.setDataPosition(sizePos)
        parcel.writeInt(end - start)
        parcel.setDataPosition(end)
    }

    private fun <T : android.os.Parcelable> assertTruncatedV2Rejected(
        value: T,
        creator: android.os.Parcelable.Creator<T>,
        trimBytes: Int,
    ) {
        assertParcelRejected { p ->
            value.writeToParcel(p, 0)
            p.setDataPosition(Int.SIZE_BYTES)
            val origSize = p.readInt()
            p.setDataPosition(Int.SIZE_BYTES)
            p.writeInt(origSize - trimBytes)
            p.setDataPosition(0)
            creator.createFromParcel(p)
        }
    }

    private fun <T : android.os.Parcelable> assertVersion3ForwardCompat(
        value: T,
        creator: android.os.Parcelable.Creator<T>,
    ) {
        val sentinel = 0x77CC
        val p = Parcel.obtain()
        try {
            value.writeToParcel(p, 0)
            val origEnd = p.dataPosition()
            p.setDataPosition(0)
            p.writeInt(3) // 升级至未来 wireVersion = 3
            val origSize = p.readInt()
            p.setDataPosition(Int.SIZE_BYTES)
            p.writeInt(origSize + 12)
            p.setDataPosition(origEnd)
            p.writeInt(0x1111)
            p.writeInt(0x2222)
            p.writeInt(0x3333)
            p.writeInt(sentinel)
            p.setDataPosition(0)
            val parsed = creator.createFromParcel(p)
            assertEquals(value, parsed)
            assertEquals("wireVersion=3 跳过未知尾字节后游标必须对齐到哨兵", sentinel, p.readInt())
        } finally {
            p.recycle()
        }
    }

    private fun <T : android.os.Parcelable> parcelRoundTrip(
        value: T,
        creator: android.os.Parcelable.Creator<T>,
    ): T {
        val parcel = Parcel.obtain()
        return try {
            value.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            creator.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun assertParcelRejected(block: (Parcel) -> Unit) {
        val parcel = Parcel.obtain()
        try {
            block(parcel)
            fail("畸形 Parcel 必须抛出 IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // 预期拦截
        } finally {
            parcel.recycle()
        }
    }
}
