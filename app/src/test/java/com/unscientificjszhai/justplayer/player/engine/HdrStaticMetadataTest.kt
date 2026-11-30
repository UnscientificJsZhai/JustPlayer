package com.unscientificjszhai.justplayer.player.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.nio.ByteBuffer

/** 验证在 Annex B 和长度前缀 HEVC 中读取真实静态亮度，并拒绝截断及无元数据的样本。 */
class HdrStaticMetadataTest {
    /** 混合前置/后置 SEI 含转义字节，在两类封装中均恢复同一组母版和内容亮度。 */
    @Test fun bothFramingsReadMultipleEscapedSeiMessages() {
        val master = hex("4e01891833c286c41d4c0bb884d03e803d13404200989680000003003280")
        val light = hex("5001900403e8019080")
        val expected = listOf("母版亮度 0.005–1000 cd/m²", "MaxCLL 1000 cd/m²", "MaxFALL 400 cd/m²")
        val annexB = hex("00000001") + master + hex("000001") + light
        for (width in listOf(1, 2, 4)) {
            fun length(n: Int): ByteArray =
                ByteBuffer
                    .allocate(4)
                    .putInt(n)
                    .array()
                    .takeLast(width)
                    .toByteArray()
            val prefixed = length(master.size) + master + length(light.size) + light
            assertEquals(expected, HdrStaticMetadata().apply { readHevc(ByteBuffer.wrap(prefixed)) }.descriptions())
        }
        assertEquals(expected, HdrStaticMetadata().apply { readHevc(ByteBuffer.wrap(annexB)) }.descriptions())
    }

    /** 已声明但截断的 SEI、不带静态元数据的同步帧与空平台描述符不生成静态 HDR 标记。 */
    @Test fun truncatedAndUnspecifiedMetadataStayUnknown() {
        val info = HdrStaticMetadata()
        info.readAndroid(ByteBuffer.allocate(25))
        for (sample in listOf("0000014e01900403", "0000000426010000", "0000014e019004000003000080")) {
            info.readHevc(ByteBuffer.wrap(hex(sample)))
        }
        assertFalse(info.known)
        assertEquals(emptyList<String>(), info.descriptions())
    }

    private fun hex(value: String): ByteArray = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
