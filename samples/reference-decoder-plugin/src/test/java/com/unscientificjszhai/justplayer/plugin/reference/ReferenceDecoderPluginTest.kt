package com.unscientificjszhai.justplayer.plugin.reference

import com.unscientificjszhai.justplayer.plugin.protocol.InitDataSegmentCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * 验证免版税参考解码器插件仅声明真实实现的免版税格式（AV1 `libdav1d` 与 RFC 9639 FLAC），
 * 绝不虚报未实现的占位格式或在缺少 `dav1d` 时谎报 AV1 能力。
 */
class ReferenceDecoderPluginTest {
    /**
     * 读取公开协议的多段初始化数据示例。传入带前后填充的只读切片，验证空段和非零偏移，
     * 并确认截短或多读一个字节都会被拒绝。
     */
    @Test
    fun sharedInitData_readsPublishedLittleEndianSegmentsOnlyWithinDescriptor() {
        val data =
            byteArrayOf(
                0x7F,
                3, 0, 0, 0,
                2, 0, 0, 0, 0x11, 0x22,
                0, 0, 0, 0,
                1, 0, 0, 0, 0x33,
                0x7F,
            )
        val buffer = ByteBuffer.wrap(data).asReadOnlyBuffer()
        val decoded = requireNotNull(InitDataSegmentCodec.decode(buffer, 1, 19))
        assertEquals(3, decoded.size)
        assertArrayEquals(byteArrayOf(0x11, 0x22), decoded[0])
        assertArrayEquals(byteArrayOf(), decoded[1])
        assertArrayEquals(byteArrayOf(0x33), decoded[2])
        assertNull(InitDataSegmentCodec.decode(buffer, 1, 18))
        assertNull(InitDataSegmentCodec.decode(buffer, 1, 20))
    }

    /**
     * 测试场景：构建免版税参考插件的能力清单并核对 `hasDav1d=true/false` 两种构建形态下的 MIME 申报边界。
     * 触发操作：分别以 `hasDav1d = true` 与 `hasDav1d = false` 调用 [ReferenceDecoderPluginService.buildReferenceCapabilities]
     * 与 [ReferenceDecoderPluginService.isSupportedMime]。
     * 预期结果：完整构建仅声明 `audio/flac` 与 `video/av01`（不含占位的 `audio/opus` 或任何专利格式）；
     * 无 `dav1d` 时仅声明 `audio/flac` 且拒绝 `video/av01`。
     */
    @Test
    fun referenceCapabilities_exposeOnlyRealRoyaltyFreeCodecsAndGateAv1OnDav1d() {
        val caps = ReferenceDecoderPluginService.buildReferenceCapabilities("arm64-v8a", hasDav1d = true)
        assertEquals("arm64-v8a", caps.nativeLibraryAbi)
        assertEquals(2, caps.codecs.size)
        assertTrue(caps.codecs.all { it.isValid() })
        assertEquals(
            setOf("audio/flac", "video/av01"),
            caps.codecs.map { it.mimeType }.toSet(),
        )

        assertTrue(ReferenceDecoderPluginService.isSupportedMime("audio/flac", hasDav1d = true))
        assertTrue(ReferenceDecoderPluginService.isSupportedMime("video/av01", hasDav1d = true))
        assertFalse(ReferenceDecoderPluginService.isSupportedMime("audio/opus", hasDav1d = true))
        assertFalse(ReferenceDecoderPluginService.isSupportedMime("video/avc", hasDav1d = true))
        assertFalse(ReferenceDecoderPluginService.isSupportedMime("video/hevc", hasDav1d = true))
        assertFalse(ReferenceDecoderPluginService.isSupportedMime("audio/ac3", hasDav1d = true))
        assertFalse(ReferenceDecoderPluginService.isSupportedMime("audio/vnd.dts", hasDav1d = true))
        val av1 = caps.codecs.first { it.mimeType == "video/av01" }
        assertTrue(av1.supportsHdrMetadata)
        assertTrue(av1.supportsFrameStep)
        assertTrue((av1.supportedBitDepths and (1 shl 10)) != 0)

        val capsNoDav1d = ReferenceDecoderPluginService.buildReferenceCapabilities("arm64-v8a", hasDav1d = false)
        assertEquals(listOf("audio/flac"), capsNoDav1d.codecs.map { it.mimeType })
        assertFalse(ReferenceDecoderPluginService.isSupportedMime("video/av01", hasDav1d = false))
        assertTrue(ReferenceDecoderPluginService.isSupportedMime("audio/flac", hasDav1d = false))

        val caps8BitNoStep =
            ReferenceDecoderPluginService.buildReferenceCapabilities(
                abi = "arm64-v8a",
                hasDav1d = true,
                supports10Bit = false,
                supportsFrameStep = false,
            )
        val av1Limited = caps8BitNoStep.codecs.first { it.mimeType == "video/av01" }
        assertFalse(av1Limited.supportsHdrMetadata)
        assertFalse(av1Limited.supportsFrameStep)
        assertEquals(0, av1Limited.supportedBitDepths and (1 shl 10))
    }

    /**
     * 测试场景：容器初始化数据包含带 `configOBUs` 的标准 `av1C`、仅 4 字节头部的 `av1C` 以及裸 OBU 分段。
     * 触发操作：调用 [ReferenceNativeDecoder.extractAv1ConfigObus] 解析初始化分段列表。
     * 预期结果：标准 `av1C` 精确剥离前 4 字节头输出尾部 `configOBUs`，仅 4 字节头分段被跳过，裸 OBU 分段完整保留。
     */
    @Test
    fun extractAv1ConfigObus_stripsAv1cHeaderSkipsHeaderOnlyAndPreservesRawObu() {
        val av1cWithObus = byteArrayOf(0x81.toByte(), 0x08, 0x0C, 0x00, 0x0A, 0x0B, 0x01, 0x02)
        val av1cHeaderOnly = byteArrayOf(0x81.toByte(), 0x08, 0x0C, 0x00)
        val rawObu = byteArrayOf(0x0A, 0x05, 0x11, 0x22)
        val extracted = ReferenceNativeDecoder.extractAv1ConfigObus(listOf(av1cWithObus, av1cHeaderOnly, ByteArray(0), rawObu))
        assertEquals(2, extracted.size)
        assertTrue(byteArrayOf(0x0A, 0x0B, 0x01, 0x02).contentEquals(extracted[0]))
        assertTrue(rawObu.contentEquals(extracted[1]))
    }

    /**
     * 测试场景：参考插件在流尾排空期间遇输出槽不足等待宿主扩容输出池，以及扩容前被 Flush 中断。
     * 触发操作：先触发 `onOutputPoolTooSmall` 再调用 `onDrainAttemptCompleted`，随后依次验证扩容排空后消费挂起 EOS
     * 以及扩容前 `reset`（Flush）清除旧代挂起 EOS。
     * 预期结果：排空被输出池扩容阻断时返回空（绝不提前发 EOS）；扩容并排空完成后返回原代次释放唯一 EOS；
     * 扩容前发生 Flush 时清除旧代挂起 EOS，防止陈旧代次误发 EOS。
     */
    @Test
    fun deferredDrainEosTracker_defersUntilReconfigureCompletesAndClearsOnFlush() {
        val tracker = DeferredDrainEosTracker()
        // 1) 未阻断时直接发 EOS
        assertEquals(1L, tracker.onDrainAttemptCompleted(generation = 1L, isBlocked = false))

        // 2) 排空期间遇输出池不足：挂起代次 2 的 EOS，绝不提前发出
        tracker.onOutputPoolTooSmall()
        assertTrue(tracker.awaitingOutputReconfigure)
        assertEquals(null, tracker.onDrainAttemptCompleted(generation = 2L, isBlocked = true))
        // 扩容期间仍受阻时不释放
        assertEquals(null, tracker.consumeReadyDeferredEos(minValidGeneration = 2L, stillBlocked = true))
        // 扩容完成且排空无阻断后释放一次，且二次消费返回空
        tracker.onOutputPoolReconfigured()
        assertFalse(tracker.awaitingOutputReconfigure)
        assertEquals(2L, tracker.consumeReadyDeferredEos(minValidGeneration = 2L, stillBlocked = false))
        assertEquals(null, tracker.consumeReadyDeferredEos(minValidGeneration = 2L, stillBlocked = false))

        // 3) 扩容前 Flush 清零挂起状态，绝不向新代次泄漏旧代 EOS
        tracker.onOutputPoolTooSmall()
        assertEquals(null, tracker.onDrainAttemptCompleted(generation = 3L, isBlocked = true))
        tracker.reset()
        assertFalse(tracker.awaitingOutputReconfigure)
        assertEquals(null, tracker.consumeReadyDeferredEos(minValidGeneration = 4L, stillBlocked = false))
    }
}
