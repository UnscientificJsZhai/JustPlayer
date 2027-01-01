package com.unscientificjszhai.justplayer.plugin.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 验证宿主对插件协议的实例名规则、
 * 64 位无溢出共享内存边界检查及能力/会话配置合法性约束。
 */
class DecoderPluginContractTest {
    /** 将带空段的初始化数据编码成协议示例，验证长度前缀为小端且各段间没有 Parcel 对齐填充。 */
    @Test
    fun sharedInitData_writesPublishedLittleEndianSegmentsWithoutPadding() {
        val encoded = InitDataSegmentCodec.encode(listOf(byteArrayOf(0x11, 0x22), byteArrayOf(), byteArrayOf(0x33)))
        assertArrayEquals(
            byteArrayOf(
                3, 0, 0, 0,
                2, 0, 0, 0, 0x11, 0x22,
                0, 0, 0, 0,
                1, 0, 0, 0, 0x33,
            ),
            encoded,
        )
    }

    /**
     * 测试场景：对共享内存切片与槽位描述符传入正常边界、负偏移、跨槽越界及 32 位整数加法回绕攻击值。
     * 触发操作：调用 [BufferDescriptorValidator.isValidSlice] 与 [BufferDescriptorValidator.isValidSlotRegion]。
     * 预期结果：合法槽位区间返回真，任何负值、超上限、跨槽越界及 `Int.MAX_VALUE + 1` 回绕均返回假。
     */
    @Test
    fun bufferDescriptorValidator_blocksOverflowNegativeAndCrossSlotAccess() {
        assertTrue(BufferDescriptorValidator.isValidSlice(offsetBytes = 0, lengthBytes = 4096, capacityBytes = 4096))
        assertFalse(BufferDescriptorValidator.isValidSlice(offsetBytes = -1, lengthBytes = 16, capacityBytes = 4096))
        assertFalse(BufferDescriptorValidator.isValidSlice(offsetBytes = 0, lengthBytes = -1, capacityBytes = 4096))
        assertFalse(BufferDescriptorValidator.isValidSlice(offsetBytes = Int.MAX_VALUE, lengthBytes = 16, capacityBytes = 4096))
        assertFalse(BufferDescriptorValidator.isValidSlice(offsetBytes = 16, lengthBytes = Int.MAX_VALUE, capacityBytes = 4096))

        assertTrue(
            BufferDescriptorValidator.isValidSlotRegion(
                slotIndex = 2,
                slotCount = 4,
                slotSizeBytes = 64 * 1024,
                poolCapacityBytes = 256 * 1024,
                offsetInPoolBytes = 2 * 64 * 1024,
                lengthBytes = 16 * 1024,
            ),
        )
        // 跨槽位写越界必须被拒绝
        assertFalse(
            BufferDescriptorValidator.isValidSlotRegion(
                slotIndex = 2,
                slotCount = 4,
                slotSizeBytes = 64 * 1024,
                poolCapacityBytes = 256 * 1024,
                offsetInPoolBytes = 2 * 64 * 1024 + 60 * 1024,
                lengthBytes = 8 * 1024,
            ),
        )
        // 32 位偏移加法溢出必须被拒绝
        assertFalse(
            BufferDescriptorValidator.isValidSlotRegion(
                slotIndex = 0,
                slotCount = 4,
                slotSizeBytes = 64 * 1024,
                poolCapacityBytes = 256 * 1024,
                offsetInPoolBytes = Int.MAX_VALUE,
                lengthBytes = 128,
            ),
        )
    }

    /**
     * 测试场景：校验实例名规则、能力条目通配 MIME 拦截与会话配置 8 KiB 内联初始化数据边界。
     * 触发操作：分别测试 [DecoderPluginContract.isValidInstanceName]、[CodecCapability.isValid] 与 [DecoderSessionConfig.isValid]。
     * 预期结果：仅 `[A-Za-z0-9_.]` 实例名合法；含 `*` 的通配 MIME 被拒绝；初始化数据超过 8 KiB 或静态 HDR 非 25 字节时配置校验失败。
     */
    @Test
    fun contractValidators_enforceInstanceNameWildcardMimeAndInitDataBounds() {
        assertTrue(DecoderPluginContract.isValidInstanceName("jp.s1_a0"))
        assertFalse(DecoderPluginContract.isValidInstanceName("bad-dash"))
        assertFalse(DecoderPluginContract.isValidInstanceName("bad/slash"))
        assertFalse(DecoderPluginContract.isValidInstanceName(""))

        val validCodec =
            CodecCapability(
                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                mimeType = "video/av01",
                codecDisplayName = "dav1d AV1",
                supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                maxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
            )
        assertTrue(validCodec.isValid())
        assertFalse(validCodec.copy(mimeType = "video/*").isValid())
        assertFalse(validCodec.copy(supportedPacketFormats = 0).isValid())

        val baseConfig =
            DecoderSessionConfig(
                sessionToken = "tok-01",
                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                mimeType = "video/av01",
                inputPoolId = 1,
                inputSlotCount = 4,
                inputSlotSizeBytes = 1024 * 1024,
                outputPoolId = 2,
                outputSlotCount = 3,
                outputSlotSizeBytes = DecoderPluginContract.computeYuv420SlotBytes(1920, 1080, 8),
                inlineInitData = listOf(ByteArray(DecoderPluginContract.MAX_INLINE_INIT_DATA_BYTES)),
            )
        assertTrue(baseConfig.isValid())
        assertFalse(
            baseConfig.copy(
                inlineInitData = listOf(ByteArray(DecoderPluginContract.MAX_INLINE_INIT_DATA_BYTES + 1)),
            ).isValid(),
        )
        assertFalse(baseConfig.copy(hdrStaticInfo = ByteArray(12)).isValid())
        assertTrue(baseConfig.copy(hdrStaticInfo = ByteArray(DecoderPluginContract.HDR_STATIC_INFO_BYTES)).isValid())
    }

    /**
     * 测试场景：对超过 8 KiB 的多段初始化数据执行共享区封包编码与还原，并注入截断、负长度、超段数与尾字节污染。
     * 触发操作：调用 [InitDataSegmentCodec.encode] 与 [InitDataSegmentCodec.decode]。
     * 预期结果：多段（含空段）精确还原各自边界与字节内容；任何截断、负长度、超限段数或多余尾字节均返回空。
     */
    @Test
    fun initDataSegmentCodec_preservesMultiSegmentBoundariesAndRejectsMalformedPayloads() {
        val seg0 = ByteArray(6 * 1024) { idx -> ((idx * 3) and 0xFF).toByte() }
        val seg1 = ByteArray(0)
        val seg2 = ByteArray(5 * 1024) { idx -> ((idx * 7 + 1) and 0xFF).toByte() }
        val encoded = InitDataSegmentCodec.encode(listOf(seg0, seg1, seg2))
        val decoded = InitDataSegmentCodec.decode(encoded)
        assertNotNull(decoded)
        assertEquals(3, decoded!!.size)
        assertArrayEquals(seg0, decoded[0])
        assertArrayEquals(seg1, decoded[1])
        assertArrayEquals(seg2, decoded[2])

        // 截断与多余尾字节必须被拒绝
        assertNull(InitDataSegmentCodec.decode(encoded.copyOf(encoded.size - 1)))
        assertNull(InitDataSegmentCodec.decode(encoded + byteArrayOf(0x00)))

        // 负段长与超限段数必须被拒绝
        val negLen = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putInt(-4).array()
        assertNull(InitDataSegmentCodec.decode(negLen))
        val tooMany =
            ByteBuffer
                .allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(DecoderPluginContract.MAX_INIT_DATA_SEGMENTS + 1)
                .array()
        assertNull(InitDataSegmentCodec.decode(tooMany))
    }

    /**
     * 测试场景：主仓库同时维护 `protocol/aidl/`、宿主 `app/` 与免版税参考插件三处公开协议副本。
     * 触发操作：定位仓库根目录并逐文件字节级比对三处全部 `.aidl` 定义及双端共享 `Parcelable` 模型源码。
     * 预期结果：三处 `.aidl` 文件集合与内容 100% 一致，双端 3 个共享 `Parcelable` 模型源码 100% 字节一致，防止本地演进漂移。
     */
    @Test
    fun protocolCopies_staySynchronizedAcrossSpecHostAndReferencePlugin() {
        val repoRoot = locateRepoRootWithProtocol() ?: return
        val specAidlDir = File(repoRoot, "protocol/aidl/com/unscientificjszhai/justplayer/plugin/protocol")
        val hostAidlDir = File(repoRoot, "app/src/main/aidl/com/unscientificjszhai/justplayer/plugin/protocol")
        val refAidlDir = File(repoRoot, "samples/reference-decoder-plugin/src/main/aidl/com/unscientificjszhai/justplayer/plugin/protocol")

        val specAidlFiles = specAidlDir.listFiles { f -> f.isFile && f.extension == "aidl" }?.sortedBy { it.name }.orEmpty()
        assertTrue("protocol/aidl 下必须存在公开 AIDL 文件", specAidlFiles.isNotEmpty())
        val expectedNames = specAidlFiles.map { it.name }
        assertEquals(expectedNames, hostAidlDir.listFiles { f -> f.isFile && f.extension == "aidl" }?.map { it.name }?.sorted().orEmpty())
        assertEquals(expectedNames, refAidlDir.listFiles { f -> f.isFile && f.extension == "aidl" }?.map { it.name }?.sorted().orEmpty())
        for (specFile in specAidlFiles) {
            val expectedBytes = specFile.readBytes()
            assertArrayEquals("宿主 AIDL 与公开协议不一致：${specFile.name}", expectedBytes, File(hostAidlDir, specFile.name).readBytes())
            assertArrayEquals("参考插件 AIDL 与公开协议不一致：${specFile.name}", expectedBytes, File(refAidlDir, specFile.name).readBytes())
        }

        val hostModelDir = File(repoRoot, "app/src/main/java/com/unscientificjszhai/justplayer/plugin/protocol")
        val refModelDir =
            File(repoRoot, "samples/reference-decoder-plugin/src/main/java/com/unscientificjszhai/justplayer/plugin/protocol")
        val sharedModels = listOf("PluginHandshakeModels.kt", "PluginCapabilityModels.kt", "PluginSessionModels.kt")
        for (fileName in sharedModels) {
            val hostFile = File(hostModelDir, fileName)
            val refFile = File(refModelDir, fileName)
            assertTrue("缺少宿主协议模型：$fileName", hostFile.isFile)
            assertTrue("缺少参考插件协议模型：$fileName", refFile.isFile)
            assertArrayEquals("宿主与参考插件协议模型漂移：$fileName", hostFile.readBytes(), refFile.readBytes())
        }
    }

    private fun locateRepoRootWithProtocol(): File? {
        var dir: File? = File(System.getProperty("user.dir").orEmpty()).canonicalFile
        repeat(MAX_PARENT_SEARCH_DEPTH) {
            val candidate = dir ?: return null
            if (File(candidate, "protocol/aidl").isDirectory &&
                File(candidate, "app/src/main/aidl").isDirectory &&
                File(candidate, "samples/reference-decoder-plugin/src/main/aidl").isDirectory
            ) {
                return candidate
            }
            dir = candidate.parentFile
        }
        return null
    }

    /** 协议根目录向上查找最大层级常量。 */
    private companion object {
        const val MAX_PARENT_SEARCH_DEPTH = 4
    }
}
