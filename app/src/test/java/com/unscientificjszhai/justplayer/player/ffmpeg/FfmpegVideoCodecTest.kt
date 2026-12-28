package com.unscientificjszhai.justplayer.player.ffmpeg

import android.opengl.GLES20
import androidx.media3.common.MimeTypes
import com.unscientificjszhai.justplayer.domain.model.DeblockingMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证 FFmpeg 视频软解映射（含 AV1 `libdav1d`）、YUV 着色器参数契约与渲染器辅助逻辑。 */
class FfmpegVideoCodecTest {
    /** 视频 MIME 映射应包含 AV1 -> `libdav1d` 及全部受支持的软件解码器。 */
    @Test
    fun videoCodecName_supportedMimesIncludingAv1_returnsExpectedNames() {
        assertEquals("libdav1d", FfmpegLibrary.videoCodecName(MimeTypes.VIDEO_AV1))
        assertEquals("h264", FfmpegLibrary.videoCodecName(MimeTypes.VIDEO_H264))
        assertEquals("hevc", FfmpegLibrary.videoCodecName(MimeTypes.VIDEO_H265))
        assertEquals("vp8", FfmpegLibrary.videoCodecName(MimeTypes.VIDEO_VP8))
        assertEquals("vp9", FfmpegLibrary.videoCodecName(MimeTypes.VIDEO_VP9))
        assertEquals("mpeg4", FfmpegLibrary.videoCodecName(MimeTypes.VIDEO_MP4V))
        assertEquals("mpeg2video", FfmpegLibrary.videoCodecName(MimeTypes.VIDEO_MPEG2))
        assertEquals("mpeg1video", FfmpegLibrary.videoCodecName(MimeTypes.VIDEO_MPEG))
        assertEquals("vc1", FfmpegLibrary.videoCodecName(MimeTypes.VIDEO_VC1))
        assertEquals("mjpeg", FfmpegLibrary.videoCodecName(MimeTypes.VIDEO_MJPEG))
        assertEquals("wmv3", FfmpegLibrary.videoCodecName("video/x-ms-wmv"))
        assertEquals("msmpeg4v3", FfmpegLibrary.videoCodecName("video/x-msmpeg"))
        assertEquals("dnxhd", FfmpegLibrary.videoCodecName("video/x-dnxhd"))
        assertEquals("prores", FfmpegLibrary.videoCodecName("video/prores"))
        assertNull(FfmpegLibrary.videoCodecName("video/unsupported-custom"))
        assertNull(FfmpegLibrary.videoCodecName(null))
    }

    /** OpenGL ES 2 YUV 着色器 10 项参数索引常量应严格匹配跨模块契约且连续无重复。 */
    @Test
    fun yuvParamConstants_matchCrossModuleContractLayout() {
        assertEquals(0, FfmpegLibrary.YUV_PARAM_VALID_RATIO_Y)
        assertEquals(1, FfmpegLibrary.YUV_PARAM_VALID_RATIO_UV)
        assertEquals(2, FfmpegLibrary.YUV_PARAM_IS_16BIT_LE)
        assertEquals(3, FfmpegLibrary.YUV_PARAM_BIT_DEPTH_MAX)
        assertEquals(4, FfmpegLibrary.YUV_PARAM_COLOR_MATRIX)
        assertEquals(5, FfmpegLibrary.YUV_PARAM_FULL_RANGE)
        assertEquals(6, FfmpegLibrary.YUV_PARAM_TRANSFER)
        assertEquals(7, FfmpegLibrary.YUV_PARAM_WIDTH)
        assertEquals(8, FfmpegLibrary.YUV_PARAM_HEIGHT)
        assertEquals(9, FfmpegLibrary.YUV_PARAM_RESERVED)
        assertEquals(10, FfmpegLibrary.YUV_PARAM_COUNT)

        val indices =
            setOf(
                FfmpegLibrary.YUV_PARAM_VALID_RATIO_Y,
                FfmpegLibrary.YUV_PARAM_VALID_RATIO_UV,
                FfmpegLibrary.YUV_PARAM_IS_16BIT_LE,
                FfmpegLibrary.YUV_PARAM_BIT_DEPTH_MAX,
                FfmpegLibrary.YUV_PARAM_COLOR_MATRIX,
                FfmpegLibrary.YUV_PARAM_FULL_RANGE,
                FfmpegLibrary.YUV_PARAM_TRANSFER,
                FfmpegLibrary.YUV_PARAM_WIDTH,
                FfmpegLibrary.YUV_PARAM_HEIGHT,
                FfmpegLibrary.YUV_PARAM_RESERVED,
            )
        assertEquals(FfmpegLibrary.YUV_PARAM_COUNT, indices.size)
    }

    /** 8-bit 平面应使用 `GL_LUMINANCE`，10/12-bit 小端平面应使用 `GL_LUMINANCE_ALPHA`。 */
    @Test
    fun resolveYuvPlaneGlFormat_selectsLuminanceOrLuminanceAlpha() {
        assertEquals(GLES20.GL_LUMINANCE, FfmpegLibrary.resolveYuvPlaneGlFormat(is16BitLe = false))
        assertEquals(GLES20.GL_LUMINANCE_ALPHA, FfmpegLibrary.resolveYuvPlaneGlFormat(is16BitLe = true))
    }

    /**
     * 测试场景：重复上传同尺寸与同格式的 YUV 平面以及发生尺寸、步长、格式、纹理句柄变化或状态重置。
     * 触发操作：对 [YuvTextureUploadState] 依次调用 `resolveUploadMode`、`recordAllocated` 与 `reset`。
     * 预期结果：首次与规格变更或重置后均返回 `ALLOCATE`（走 `glTexImage2D`），规格完全一致时返回 `SUB_IMAGE`（复用 `glTexSubImage2D`）。
     */
    @Test
    fun yuvTextureUploadState_reusesSubImageOnlyWhenSpecMatchesExactly() {
        val state = YuvTextureUploadState()

        // 首次上传必须重新分配
        assertEquals(
            YuvPlaneUploadMode.ALLOCATE,
            state.resolveUploadMode(0, textureId = 11, glFormat = GLES20.GL_LUMINANCE, width = 1920, height = 1080),
        )
        state.recordAllocated(0, textureId = 11, glFormat = GLES20.GL_LUMINANCE, width = 1920, height = 1080)
        assertEquals(YuvTextureSlotSpec(11, GLES20.GL_LUMINANCE, 1920, 1080), state.snapshot(0))

        // 同规格连续帧复用 glTexSubImage2D
        assertEquals(
            YuvPlaneUploadMode.SUB_IMAGE,
            state.resolveUploadMode(0, textureId = 11, glFormat = GLES20.GL_LUMINANCE, width = 1920, height = 1080),
        )

        // 行步长/宽度变化、高度变化、8-bit 切 10-bit 格式变化、纹理 ID 变化均回退 ALLOCATE
        assertEquals(
            YuvPlaneUploadMode.ALLOCATE,
            state.resolveUploadMode(0, textureId = 11, glFormat = GLES20.GL_LUMINANCE, width = 1984, height = 1080),
        )
        assertEquals(
            YuvPlaneUploadMode.ALLOCATE,
            state.resolveUploadMode(0, textureId = 11, glFormat = GLES20.GL_LUMINANCE, width = 1920, height = 2160),
        )
        assertEquals(
            YuvPlaneUploadMode.ALLOCATE,
            state.resolveUploadMode(0, textureId = 11, glFormat = GLES20.GL_LUMINANCE_ALPHA, width = 1920, height = 1080),
        )
        assertEquals(
            YuvPlaneUploadMode.ALLOCATE,
            state.resolveUploadMode(0, textureId = 12, glFormat = GLES20.GL_LUMINANCE, width = 1920, height = 1080),
        )

        // 其他平面槽位互不干扰，越界槽位安全回退 ALLOCATE
        assertEquals(
            YuvPlaneUploadMode.ALLOCATE,
            state.resolveUploadMode(1, textureId = 21, glFormat = GLES20.GL_LUMINANCE, width = 960, height = 540),
        )
        assertEquals(
            YuvPlaneUploadMode.ALLOCATE,
            state.resolveUploadMode(3, textureId = 11, glFormat = GLES20.GL_LUMINANCE, width = 1920, height = 1080),
        )
        assertNull(state.snapshot(3))

        // EGL 上下文或纹理重置后，即使 textureId 相同也必须重新 ALLOCATE
        state.reset()
        assertNull(state.snapshot(0))
        assertEquals(
            YuvPlaneUploadMode.ALLOCATE,
            state.resolveUploadMode(0, textureId = 11, glFormat = GLES20.GL_LUMINANCE, width = 1920, height = 1080),
        )
    }

    /** 传入无效句柄、无效纹理 ID 或过短参数数组时，`uploadVideoFrameToGlTextures` 应确定性返回假而不抛出异常。 */
    @Test
    fun uploadVideoFrameToGlTextures_invalidInputs_returnsFalseSafely() {
        val validParams = FloatArray(FfmpegLibrary.YUV_PARAM_COUNT)
        val shortParams = FloatArray(FfmpegLibrary.YUV_PARAM_COUNT - 1)

        assertFalse(FfmpegLibrary.uploadVideoFrameToGlTextures(0L, 1, 2, 3, validParams))
        assertFalse(FfmpegLibrary.uploadVideoFrameToGlTextures(-1L, 1, 2, 3, validParams))
        assertFalse(FfmpegLibrary.uploadVideoFrameToGlTextures(1L, 0, 2, 3, validParams))
        assertFalse(FfmpegLibrary.uploadVideoFrameToGlTextures(1L, 1, 0, 3, validParams))
        assertFalse(FfmpegLibrary.uploadVideoFrameToGlTextures(1L, 1, 2, 0, validParams))
        assertFalse(FfmpegLibrary.uploadVideoFrameToGlTextures(1L, 1, 2, 3, shortParams))
    }

    /** 视频解码器展示名称应严格遵循 `FFmpeg (<codec>)` 格式。 */
    @Test
    fun formatVideoDecoderName_returnsStandardFormat() {
        assertEquals("FFmpeg (libdav1d)", FfmpegVideoRenderer.formatVideoDecoderName("libdav1d"))
        assertEquals("FFmpeg (hevc)", FfmpegVideoRenderer.formatVideoDecoderName("hevc"))
        assertEquals("FFmpeg (h264)", FfmpegVideoRenderer.formatVideoDecoderName("h264"))
    }

    /** 视频初始化配置数据拼接应正确处理空列表、单段与多段 SPS/PPS 合并。 */
    @Test
    fun mergeVideoExtraData_handlesEmptySingleAndMultipleSegments() {
        assertNull(FfmpegVideoRenderer.mergeVideoExtraData(emptyList()))

        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68)
        assertArrayEquals(sps, FfmpegVideoRenderer.mergeVideoExtraData(listOf(sps)))
        assertArrayEquals(sps + pps, FfmpegVideoRenderer.mergeVideoExtraData(listOf(sps, pps)))
    }

    /** 去块滤波设置枚举应准确映射为原生 `AVDiscard` 编码值。 */
    @Test
    fun mapDeblockingToAvDiscard_mapsAllModesAccurately() {
        assertEquals(-1, FfmpegVideoRenderer.mapDeblockingToAvDiscard(DeblockingMode.AUTO))
        assertEquals(0, FfmpegVideoRenderer.mapDeblockingToAvDiscard(DeblockingMode.DISABLED))
        assertEquals(1, FfmpegVideoRenderer.mapDeblockingToAvDiscard(DeblockingMode.LOW))
        assertEquals(2, FfmpegVideoRenderer.mapDeblockingToAvDiscard(DeblockingMode.MEDIUM))
        assertEquals(4, FfmpegVideoRenderer.mapDeblockingToAvDiscard(DeblockingMode.FULL))
    }

    /** 使用可选 [FfmpegVideoFrameSink] 构造 `FfmpegVideoRenderer` 后，应拒绝非视频格式并保持标准渲染器名称。 */
    @Test
    fun ffmpegVideoRenderer_supportsFormat_rejectsNonVideoAndConstructsWithOptionalFrameSink() {
        val fakeSink =
            object : FfmpegVideoFrameSink {
                override fun renderSoftwareFrame(nativeDecoderHandle: Long): SoftwareFrameRenderResult = SoftwareFrameRenderResult.RENDERED
            }
        val glRenderer =
            FfmpegVideoRenderer(
                eventHandler = null,
                eventListener = null,
                config = FfmpegVideoConfig(),
                frameSink = fakeSink,
            )
        val fallbackRenderer =
            FfmpegVideoRenderer(
                eventHandler = null,
                eventListener = null,
                config = FfmpegVideoConfig(),
            )
        val audioFormat =
            androidx.media3.common.Format
                .Builder()
                .setSampleMimeType(MimeTypes.AUDIO_AAC)
                .build()

        assertEquals("JustPlayerFfmpegVideoRenderer", glRenderer.name)
        assertEquals("JustPlayerFfmpegVideoRenderer", fallbackRenderer.name)
        assertEquals(
            androidx.media3.common.C.FORMAT_UNSUPPORTED_TYPE,
            androidx.media3.exoplayer.RendererCapabilities.getFormatSupport(glRenderer.supportsFormat(audioFormat)),
        )
        assertEquals(
            androidx.media3.common.C.FORMAT_UNSUPPORTED_TYPE,
            androidx.media3.exoplayer.RendererCapabilities.getFormatSupport(fallbackRenderer.supportsFormat(audioFormat)),
        )
    }

    /** 软解帧槽返回 `NOT_READY` 时不得丢弃待呈现帧，返回 `FAILED` 与 `RENDERED` 时由播放线程唯一释放该帧。 */
    @Test
    fun handleSoftwareSinkResult_retainsFrameWhenNotReadyAndDropsOnlyWhenConsumed() {
        val droppedHandles = mutableListOf<Long>()
        val renderer =
            FfmpegVideoRenderer(
                eventHandler = null,
                eventListener = null,
                config = FfmpegVideoConfig(),
            )

        assertFalse(
            renderer.handleSoftwareSinkResult(
                handle = 101L,
                result = SoftwareFrameRenderResult.NOT_READY,
                renderOutput = "sink",
                dropFrame = droppedHandles::add,
            ),
        )
        assertTrue(droppedHandles.isEmpty())

        assertTrue(
            renderer.handleSoftwareSinkResult(
                handle = 101L,
                result = SoftwareFrameRenderResult.FAILED,
                renderOutput = "sink",
                dropFrame = droppedHandles::add,
            ),
        )
        assertEquals(listOf(101L), droppedHandles)

        assertTrue(
            renderer.handleSoftwareSinkResult(
                handle = 202L,
                result = SoftwareFrameRenderResult.RENDERED,
                renderOutput = "sink",
                dropFrame = droppedHandles::add,
            ),
        )
        assertEquals(listOf(101L, 202L), droppedHandles)
    }
}
