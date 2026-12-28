package com.unscientificjszhai.justplayer.player.ffmpeg

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 验证 [FfmpegContainerExtractor] 在兜底解封装路径中对 Profile/Level `codecs` 字符串、
 * 视频像素位深与 [androidx.media3.common.ColorInfo]（含 CTA-861.3 静态 HDR 元数据）的映射逻辑。
 */
@OptIn(UnstableApi::class)
class FfmpegContainerExtractorMetadataTest {
    /**
     * 测试场景：为 H.264、HEVC（Main 与 Main10 High Tier）、AV1（8/10/12 位）和 VP9 视频轨道构造 RFC 6381 `codecs`。
     * 触发操作：调用 [FfmpegContainerExtractor.buildVideoCodecsString] 传入各档次、级别、层级与位深参数。
     * 预期结果：返回标准化的 `avc1`、`hvc1`、`av01` 与 `vp09` 编解码器字符串；未知档次或不支持的 MIME 返回空。
     */
    @Test
    fun buildVideoCodecsString_formatsStandardRfc6381StringsAccurately() {
        assertEquals(
            "avc1.640028",
            FfmpegContainerExtractor.buildVideoCodecsString(
                sampleMime = MimeTypes.VIDEO_H264,
                profile = 100,
                level = 40,
                constraintOrTier = 0,
                lumaBitdepth = 8,
            ),
        )
        assertEquals(
            "avc1.42401F",
            FfmpegContainerExtractor.buildVideoCodecsString(
                sampleMime = MimeTypes.VIDEO_H264,
                profile = 66 or (1 shl 9),
                level = 31,
                constraintOrTier = -1,
                lumaBitdepth = 8,
            ),
        )
        assertEquals(
            "hvc1.1.2.L120.90",
            FfmpegContainerExtractor.buildVideoCodecsString(
                sampleMime = MimeTypes.VIDEO_H265,
                profile = 1,
                level = 120,
                constraintOrTier = 0,
                lumaBitdepth = 8,
            ),
        )
        assertEquals(
            "hvc1.2.4.L150.90",
            FfmpegContainerExtractor.buildVideoCodecsString(
                sampleMime = MimeTypes.VIDEO_H265,
                profile = 2,
                level = 150,
                constraintOrTier = 0,
                lumaBitdepth = 10,
            ),
        )
        assertEquals(
            "hvc1.2.4.H153.90",
            FfmpegContainerExtractor.buildVideoCodecsString(
                sampleMime = MimeTypes.VIDEO_H265,
                profile = 2,
                level = 153,
                constraintOrTier = 1,
                lumaBitdepth = 10,
            ),
        )
        assertEquals(
            "av01.0.08M.08",
            FfmpegContainerExtractor.buildVideoCodecsString(
                sampleMime = MimeTypes.VIDEO_AV1,
                profile = 0,
                level = 8,
                constraintOrTier = 0,
                lumaBitdepth = 8,
            ),
        )
        assertEquals(
            "av01.0.12H.10",
            FfmpegContainerExtractor.buildVideoCodecsString(
                sampleMime = MimeTypes.VIDEO_AV1,
                profile = 0,
                level = 12,
                constraintOrTier = 1,
                lumaBitdepth = 10,
            ),
        )
        assertEquals(
            "vp09.02.50.10",
            FfmpegContainerExtractor.buildVideoCodecsString(
                sampleMime = MimeTypes.VIDEO_VP9,
                profile = 2,
                level = 50,
                lumaBitdepth = 10,
            ),
        )
        assertNull(
            FfmpegContainerExtractor.buildVideoCodecsString(
                sampleMime = MimeTypes.VIDEO_H265,
                profile = -99,
                level = 150,
            ),
        )
        assertNull(
            FfmpegContainerExtractor.buildVideoCodecsString(
                sampleMime = MimeTypes.VIDEO_MPEG2,
                profile = 4,
                level = 8,
            ),
        )
    }

    /**
     * 测试场景：为 AAC 各音频对象类型及其他音频 MIME 构造 `Format.codecs`。
     * 触发操作：调用 [FfmpegContainerExtractor.buildAudioCodecsString]。
     * 预期结果：AAC LC、HE-AAC、HE-AAC v2 分别映射为 `mp4a.40.2`、`mp4a.40.5`、`mp4a.40.29`，未知档次与非 AAC 返回空。
     */
    @Test
    fun buildAudioCodecsString_mapsAacProfilesAndIgnoresUnknownOrOtherMimes() {
        assertEquals("mp4a.40.1", FfmpegContainerExtractor.buildAudioCodecsString(MimeTypes.AUDIO_AAC, 0))
        assertEquals("mp4a.40.2", FfmpegContainerExtractor.buildAudioCodecsString(MimeTypes.AUDIO_AAC, 1))
        assertEquals("mp4a.40.5", FfmpegContainerExtractor.buildAudioCodecsString(MimeTypes.AUDIO_AAC, 4))
        assertEquals("mp4a.40.29", FfmpegContainerExtractor.buildAudioCodecsString(MimeTypes.AUDIO_AAC, 28))
        assertEquals("mp4a.40.39", FfmpegContainerExtractor.buildAudioCodecsString(MimeTypes.AUDIO_AAC, 38))
        assertEquals("mp4a.40.42", FfmpegContainerExtractor.buildAudioCodecsString(MimeTypes.AUDIO_AAC, 41))
        assertEquals("mp4a.40.2", FfmpegContainerExtractor.buildAudioCodecsString(MimeTypes.AUDIO_AAC, 128))
        assertNull(FfmpegContainerExtractor.buildAudioCodecsString(MimeTypes.AUDIO_AAC, -99))
        assertNull(FfmpegContainerExtractor.buildAudioCodecsString(MimeTypes.AUDIO_AAC, 999))
        assertNull(FfmpegContainerExtractor.buildAudioCodecsString(MimeTypes.AUDIO_OPUS, 1))
    }

    /**
     * 测试场景：构造 HDR10 PQ（BT.2020 Limited + 10-bit + 25 字节静态元数据）、HLG 与 SDR BT.709 的 [androidx.media3.common.ColorInfo]。
     * 触发操作：调用 [FfmpegContainerExtractor.buildVideoColorInfo] 传入不同色彩编码与位深。
     * 预期结果：色彩空间、色彩范围、传递函数、亮度/色度位深及 CTA-861.3 静态 HDR 元数据完整写入；截断的静态元数据被安全忽略；全未知时返回空。
     */
    @Test
    fun buildVideoColorInfo_mapsHdr10HlgSdrAndRejectsTruncatedStaticInfo() {
        val staticInfo = ByteArray(25) { index -> index.toByte() }
        val hdr10 =
            FfmpegContainerExtractor.buildVideoColorInfo(
                colorSpaceCode = FfmpegContainerExtractor.JNI_COLOR_SPACE_BT2020,
                colorRangeCode = FfmpegContainerExtractor.JNI_COLOR_RANGE_LIMITED,
                colorTransferCode = FfmpegContainerExtractor.JNI_COLOR_TRANSFER_ST2084,
                lumaBitdepth = 10,
                chromaBitdepth = 10,
                hdrStaticInfo = staticInfo,
            )
        assertNotNull(hdr10)
        val hdr10Info = checkNotNull(hdr10)
        assertEquals(C.COLOR_SPACE_BT2020, hdr10Info.colorSpace)
        assertEquals(C.COLOR_RANGE_LIMITED, hdr10Info.colorRange)
        assertEquals(C.COLOR_TRANSFER_ST2084, hdr10Info.colorTransfer)
        assertEquals(10, hdr10Info.lumaBitdepth)
        assertEquals(10, hdr10Info.chromaBitdepth)
        assertArrayEquals(staticInfo, hdr10Info.hdrStaticInfo)

        val hlg =
            FfmpegContainerExtractor.buildVideoColorInfo(
                colorSpaceCode = FfmpegContainerExtractor.JNI_COLOR_SPACE_BT2020,
                colorRangeCode = FfmpegContainerExtractor.JNI_COLOR_RANGE_FULL,
                colorTransferCode = FfmpegContainerExtractor.JNI_COLOR_TRANSFER_HLG,
                lumaBitdepth = 10,
                chromaBitdepth = -1,
                hdrStaticInfo = ByteArray(10),
            )
        assertNotNull(hlg)
        val hlgInfo = checkNotNull(hlg)
        assertEquals(C.COLOR_RANGE_FULL, hlgInfo.colorRange)
        assertEquals(C.COLOR_TRANSFER_HLG, hlgInfo.colorTransfer)
        assertEquals(10, hlgInfo.lumaBitdepth)
        assertEquals(10, hlgInfo.chromaBitdepth)
        assertNull("非 25 字节截断静态元数据必须被忽略", hlgInfo.hdrStaticInfo)

        val sdr =
            FfmpegContainerExtractor.buildVideoColorInfo(
                colorSpaceCode = FfmpegContainerExtractor.JNI_COLOR_SPACE_BT709,
                colorRangeCode = FfmpegContainerExtractor.JNI_COLOR_RANGE_LIMITED,
                colorTransferCode = FfmpegContainerExtractor.JNI_COLOR_TRANSFER_SDR,
                lumaBitdepth = 8,
                chromaBitdepth = 8,
                hdrStaticInfo = null,
            )
        assertNotNull(sdr)
        val sdrInfo = checkNotNull(sdr)
        assertEquals(C.COLOR_SPACE_BT709, sdrInfo.colorSpace)
        assertEquals(C.COLOR_TRANSFER_SDR, sdrInfo.colorTransfer)
        assertEquals(8, sdrInfo.lumaBitdepth)

        val bitdepthOnly =
            FfmpegContainerExtractor.buildVideoColorInfo(
                colorSpaceCode = 0,
                colorRangeCode = 0,
                colorTransferCode = 0,
                lumaBitdepth = 10,
                chromaBitdepth = 10,
            )
        assertNotNull(bitdepthOnly)
        assertEquals(Format.NO_VALUE, checkNotNull(bitdepthOnly).colorSpace)
        assertEquals(10, bitdepthOnly.lumaBitdepth)

        assertNull(
            FfmpegContainerExtractor.buildVideoColorInfo(
                colorSpaceCode = 0,
                colorRangeCode = 0,
                colorTransferCode = 0,
                lumaBitdepth = -1,
                chromaBitdepth = -1,
                hdrStaticInfo = null,
            ),
        )
    }
}
