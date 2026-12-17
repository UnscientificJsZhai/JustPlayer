package com.unscientificjszhai.justplayer.player.ffmpeg

import android.opengl.GLES20
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import java.nio.ByteBuffer

/**
 * 加载并封装严格按 LGPL-2.1 动态链接编译的 FFmpeg、FriBidi 原生库与 JNI 桥接接口。
 *
 * 按动态库依赖拓扑顺序依次加载 `avutil`、`swresample`、`swscale`、`avcodec`、`avformat`、
 * `fribidi` 和 `justplayer_ffmpeg_jni`，供 Media3 音视频软解渲染器、原生 `libass` 字幕渲染与设备能力自检调用。
 */
@OptIn(UnstableApi::class)
@Suppress("TooManyFunctions") // 原生 JNI 桥接统一入口集中声明音视频与版本查询方法。
object FfmpegLibrary {
    private const val TAG = "FfmpegLibrary"
    private const val YUV_PLANE_COUNT = 3
    private const val YUV_PLANE_INFO_COUNT = 5
    private const val PLANE_INFO_TEX_WIDTH_Y = 0
    private const val PLANE_INFO_TEX_HEIGHT_Y = 1
    private const val PLANE_INFO_TEX_WIDTH_UV = 2
    private const val PLANE_INFO_TEX_HEIGHT_UV = 3
    private const val PLANE_INFO_IS_16BIT_LE = 4
    private const val DEFAULT_GL_UNPACK_ALIGNMENT = 4

    /** YUV 着色器参数索引：Y 平面水平有效采样比例（`width / textureWidthY`）。 */
    internal const val YUV_PARAM_VALID_RATIO_Y = 0

    /** YUV 着色器参数索引：UV 平面水平有效采样比例（`chromaWidth / textureWidthUV`）。 */
    internal const val YUV_PARAM_VALID_RATIO_UV = 1

    /** YUV 着色器参数索引：像素格式是否为 10/12-bit 小端 `GL_LUMINANCE_ALPHA`（`1f` 为真，`0f` 为 8-bit `GL_LUMINANCE`）。 */
    internal const val YUV_PARAM_IS_16BIT_LE = 2

    /** YUV 着色器参数索引：单分量位深最大值（`255f` / `1023f` / `4095f`）。 */
    internal const val YUV_PARAM_BIT_DEPTH_MAX = 3

    /** YUV 着色器参数索引：YCbCr 转 RGB 色彩矩阵编码（`0f` = BT.601，`1f` = BT.709，`2f` = BT.2020）。 */
    internal const val YUV_PARAM_COLOR_MATRIX = 4

    /** YUV 着色器参数索引：亮度与色度是否为全范围（`1f` = Full，`0f` = Limited）。 */
    internal const val YUV_PARAM_FULL_RANGE = 5

    /** YUV 着色器参数索引：电光传递函数编码（`0f` = SDR，`1f` = PQ ST.2084，`2f` = HLG）。 */
    internal const val YUV_PARAM_TRANSFER = 6

    /** YUV 着色器参数索引：有效视频帧宽度（像素浮点值）。 */
    internal const val YUV_PARAM_WIDTH = 7

    /** YUV 着色器参数索引：有效视频帧高度（像素浮点值）。 */
    internal const val YUV_PARAM_HEIGHT = 8

    /** YUV 着色器参数索引：预留扩展槽位。 */
    internal const val YUV_PARAM_RESERVED = 9

    /** YUV 着色器参数数组标准长度。 */
    internal const val YUV_PARAM_COUNT = 10

    private val loaded: Boolean =
        try {
            System.loadLibrary("avutil")
            System.loadLibrary("swresample")
            System.loadLibrary("swscale")
            System.loadLibrary("avcodec")
            System.loadLibrary("avformat")
            System.loadLibrary("fribidi")
            System.loadLibrary("justplayer_ffmpeg_jni")
            true
        } catch (error: UnsatisfiedLinkError) {
            RedactingLogger.w(TAG, "加载 FFmpeg/libass 原生库失败：${error.message}")
            false
        }

    /**
     * 判断当前进程是否已成功加载 FFmpeg 原生动态库与 JNI 桥接库。
     *
     * @return 原生库全部加载可用时返回真。
     */
    fun isAvailable(): Boolean = loaded

    /**
     * 读取当前打包的 `libavcodec` 版本号字符串。
     *
     * @return 版本号文本；库不可用时返回空字符串。
     */
    fun version(): String = if (loaded) nativeGetVersion() else ""

    /**
     * 检查当前编译的 FFmpeg 动态库是否包含指定名称的解码器。
     *
     * @param codecName FFmpeg 解码器名称，如 `h264`、`hevc`、`aac`。
     * @return 解码器已编译启用时返回真。
     */
    fun hasDecoder(codecName: String): Boolean = loaded && nativeHasDecoder(codecName)

    /**
     * 将 Media3 的音频 MIME 类型映射为 FFmpeg 解码器名称。
     *
     * @param mimeType 轨道声明的音频 MIME 类型。
     * @return 匹配的 FFmpeg 解码器名称；不支持时为空。
     */
    fun audioCodecName(mimeType: String?): String? =
        when (mimeType) {
            MimeTypes.AUDIO_AAC -> "aac"
            MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L1 -> "mp3"
            MimeTypes.AUDIO_MPEG_L2 -> "mp2"
            MimeTypes.AUDIO_AC3 -> "ac3"
            MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "eac3"
            MimeTypes.AUDIO_TRUEHD -> "truehd"
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS -> "dca"
            MimeTypes.AUDIO_VORBIS -> "vorbis"
            MimeTypes.AUDIO_OPUS -> "opus"
            MimeTypes.AUDIO_AMR_NB -> "amrnb"
            MimeTypes.AUDIO_AMR_WB -> "amrwb"
            MimeTypes.AUDIO_FLAC -> "flac"
            MimeTypes.AUDIO_ALAC -> "alac"
            MimeTypes.AUDIO_MLAW -> "pcm_mulaw"
            MimeTypes.AUDIO_ALAW -> "pcm_alaw"
            else -> null
        }

    /**
     * 将 Media3 的视频 MIME 类型映射为 FFmpeg 纯软件解码器名称。
     *
     * @param mimeType 轨道声明的视频 MIME 类型。
     * @return 匹配的 FFmpeg 解码器名称；不支持纯软解时为空。
     */
    fun videoCodecName(mimeType: String?): String? =
        when (mimeType) {
            MimeTypes.VIDEO_H264 -> "h264"
            MimeTypes.VIDEO_H265 -> "hevc"
            MimeTypes.VIDEO_VP8 -> "vp8"
            MimeTypes.VIDEO_VP9 -> "vp9"
            MimeTypes.VIDEO_AV1 -> "libdav1d"
            MimeTypes.VIDEO_MP4V -> "mpeg4"
            MimeTypes.VIDEO_MPEG2 -> "mpeg2video"
            MimeTypes.VIDEO_MPEG -> "mpeg1video"
            MimeTypes.VIDEO_VC1 -> "vc1"
            MimeTypes.VIDEO_MJPEG -> "mjpeg"
            "video/x-ms-wmv" -> "wmv3"
            "video/x-msmpeg" -> "msmpeg4v3"
            "video/x-dnxhd" -> "dnxhd"
            "video/prores" -> "prores"
            else -> null
        }

    /**
     * 判断 FFmpeg 是否可软件解码指定的音频 MIME 类型。
     *
     * @param mimeType 音频轨道的 MIME 类型。
     * @return 原生库可用且对应解码器已启用时为真。
     */
    fun supportsAudioMime(mimeType: String?): Boolean {
        val name = audioCodecName(mimeType) ?: return false
        return hasDecoder(name)
    }

    /**
     * 判断 FFmpeg 是否可软件解码指定的视频 MIME 类型。
     *
     * @param mimeType 视频轨道的 MIME 类型。
     * @return 原生库可用且对应解码器已启用时为真。
     */
    fun supportsVideoMime(mimeType: String?): Boolean {
        val name = videoCodecName(mimeType) ?: return false
        return hasDecoder(name)
    }

    /**
     * 初始化 FFmpeg 音频软解会话，支持 32-bit Float 输出与 ITU-R BS.775 立体声下混。
     *
     * @param codecName FFmpeg 音频解码器名称。
     * @param sampleRate 初始采样率（Hz），未知时传 0。
     * @param channelCount 初始声道数，未知时传 0。
     * @param extraData 编码器所需的初始化配置字节，可为空。
     * @param outputFloat 是否优先输出 32-bit Float PCM（为假时输出 16-bit 整型 PCM）。
     * @param downmixToStereo 多声道源是否通过 ITU-R BS.775 系数下混至立体声。
     * @return 原生解码器上下文句柄；初始化失败时返回 0。
     */
    @Suppress("LongParameterList") // 与 JNI 原生初始化函数签名一一对应。
    internal fun initAudioDecoder(
        codecName: String,
        sampleRate: Int,
        channelCount: Int,
        extraData: ByteArray?,
        outputFloat: Boolean = false,
        downmixToStereo: Boolean = false,
    ): Long = nativeInitAudioDecoder(codecName, sampleRate, channelCount, extraData, outputFloat, downmixToStereo)

    /**
     * 将单个编码音频包送入原生解码器并累加全部解码重采样后的 PCM 字节，返回本次产出总字节数。
     *
     * @param handle 原生音频解码器句柄。
     * @param inputBuffer 直接字节缓冲区形式的编码输入包；传空表示流末尾冲刷。
     * @param inputSize 输入包有效字节长度。
     * @param outFormatInfo 长度不少于 3 的回填数组，依次写入采样率、输出声道数与浮点标识（1/0）。
     * @return 本次解码产出的 PCM 总字节数；负值表示发生解码错误。
     */
    internal fun decodeAudioPacket(
        handle: Long,
        inputBuffer: ByteBuffer?,
        inputSize: Int,
        outFormatInfo: IntArray,
    ): Int = nativeDecodeAudioPacket(handle, inputBuffer, inputSize, outFormatInfo)

    /**
     * 将最近一次 [decodeAudioPacket] 累加在原生动态缓冲池中的 PCM 字节拷入目标直接缓冲区。
     *
     * @param handle 原生音频解码器句柄。
     * @param outputBuffer 已按实际产出字节数分配好的直接字节缓冲区。
     * @param byteCount 期望拷贝的字节数。
     * @return 实际拷贝写入的字节数；失败返回负值。
     */
    internal fun copyDecodedAudio(
        handle: Long,
        outputBuffer: ByteBuffer,
        byteCount: Int,
    ): Int = nativeCopyDecodedAudio(handle, outputBuffer, byteCount)

    internal fun flushAudioDecoder(handle: Long) = nativeFlushAudioDecoder(handle)

    internal fun releaseAudioDecoder(handle: Long) = nativeReleaseAudioDecoder(handle)

    @Suppress("LongParameterList") // 与 JNI 原生初始化函数签名一一对应。
    internal fun initVideoDecoder(
        codecName: String,
        width: Int,
        height: Int,
        threadCount: Int,
        skipLoopFilter: Int,
        skipFrame: Int,
        skipIdct: Int,
        extraData: ByteArray?,
    ): Long = nativeInitVideoDecoder(codecName, width, height, threadCount, skipLoopFilter, skipFrame, skipIdct, extraData)

    internal fun sendVideoPacket(
        handle: Long,
        inputBuffer: ByteBuffer?,
        inputSize: Int,
        ptsUs: Long,
        isEndOfStream: Boolean,
    ): Int = nativeSendVideoPacket(handle, inputBuffer, inputSize, ptsUs, isEndOfStream)

    internal fun receiveVideoFrame(
        handle: Long,
        outMeta: LongArray,
    ): Int = nativeReceiveVideoFrame(handle, outMeta)

    /**
     * 将 FFmpeg 视频解码器当前就绪帧的 Y/U/V 三平面零拷贝上传至 OpenGL ES 2 纹理，
     * 并回填供片元着色器使用的 10 项渲染参数，上传完成后立即释放该原生帧引用。
     *
     * 调用方需确保当前线程已绑定有效的 EGL 上下文，且三个纹理 ID 均为已创建的 `GL_TEXTURE_2D`。
     *
     * @param handle 原生视频解码器句柄。
     * @param texY 亮度（Y）平面目标纹理 ID。
     * @param texU 色度（U/Cb）平面目标纹理 ID。
     * @param texV 色度（V/Cr）平面目标纹理 ID。
     * @param outParams 长度不少于 [YUV_PARAM_COUNT] 的参数回填数组。
     * @return 纹理全部上传成功时返回真。
     */
    internal fun uploadVideoFrameToGlTextures(
        handle: Long,
        texY: Int,
        texU: Int,
        texV: Int,
        outParams: FloatArray,
    ): Boolean {
        val hasValidTextures = texY != 0 && texU != 0 && texV != 0
        if (!loaded || handle == 0L || !hasValidTextures || outParams.size < YUV_PARAM_COUNT) {
            return false
        }
        val planeBuffers = arrayOfNulls<ByteBuffer>(YUV_PLANE_COUNT)
        val planeInfo = IntArray(YUV_PLANE_INFO_COUNT)
        if (!nativePrepareVideoFrameYuvPlanes(handle, planeBuffers, planeInfo, outParams)) {
            return false
        }
        return try {
            val yBuf = planeBuffers[0]
            val uBuf = planeBuffers[1]
            val vBuf = planeBuffers[2]
            if (yBuf == null || uBuf == null || vBuf == null) {
                false
            } else {
                val texWidthY = planeInfo[PLANE_INFO_TEX_WIDTH_Y]
                val texHeightY = planeInfo[PLANE_INFO_TEX_HEIGHT_Y]
                val texWidthUv = planeInfo[PLANE_INFO_TEX_WIDTH_UV]
                val texHeightUv = planeInfo[PLANE_INFO_TEX_HEIGHT_UV]
                val glFormat = resolveYuvPlaneGlFormat(planeInfo[PLANE_INFO_IS_16BIT_LE] != 0)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                uploadPlaneTexture(texY, glFormat, texWidthY, texHeightY, yBuf)
                uploadPlaneTexture(texU, glFormat, texWidthUv, texHeightUv, uBuf)
                uploadPlaneTexture(texV, glFormat, texWidthUv, texHeightUv, vBuf)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, DEFAULT_GL_UNPACK_ALIGNMENT)
                true
            }
        } finally {
            nativeDropVideoFrame(handle)
        }
    }

    /**
     * 根据 YUV 平面位深标识选择 OpenGL ES 2 纹理格式常量。
     *
     * @param is16BitLe 是否为 10/12-bit 小端每像素 2 字节平面布局。
     * @return 16-bit 小端返回 `GL_LUMINANCE_ALPHA`，8-bit 返回 `GL_LUMINANCE`。
     */
    internal fun resolveYuvPlaneGlFormat(is16BitLe: Boolean): Int =
        if (is16BitLe) GLES20.GL_LUMINANCE_ALPHA else GLES20.GL_LUMINANCE

    private fun uploadPlaneTexture(
        textureId: Int,
        glFormat: Int,
        width: Int,
        height: Int,
        buffer: ByteBuffer,
    ) {
        buffer.position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            glFormat,
            width,
            height,
            0,
            glFormat,
            GLES20.GL_UNSIGNED_BYTE,
            buffer,
        )
    }

    internal fun renderVideoFrameToSurface(
        handle: Long,
        surface: Surface,
        toneMapHdrToSdr: Boolean,
    ): Boolean = nativeRenderVideoFrameToSurface(handle, surface, toneMapHdrToSdr)

    internal fun dropVideoFrame(handle: Long) = nativeDropVideoFrame(handle)

    internal fun flushVideoDecoder(handle: Long) = nativeFlushVideoDecoder(handle)

    internal fun releaseVideoDecoder(handle: Long) = nativeReleaseVideoDecoder(handle)

    internal fun probeContainer(
        probeBytes: ByteArray,
        fileNameHint: String?,
    ): String? = if (loaded) nativeProbeContainer(probeBytes, fileNameHint) else null

    internal fun createDemuxer(
        callback: FfmpegAvioCallback,
        seekable: Boolean,
        fileNameHint: String?,
    ): Long = if (loaded) nativeCreateDemuxer(callback, seekable, fileNameHint) else 0L

    internal fun getDemuxerInfo(
        handle: Long,
        outLongs: LongArray,
    ): String? = nativeGetDemuxerInfo(handle, outLongs)

    internal fun getDemuxerTrackMeta(
        handle: Long,
        streamIndex: Int,
        outInts: IntArray,
        outFrameRate: FloatArray,
    ): String? = nativeGetDemuxerTrackMeta(handle, streamIndex, outInts, outFrameRate)

    internal fun getDemuxerTrackExtraData(
        handle: Long,
        streamIndex: Int,
    ): ByteArray? = nativeGetDemuxerTrackExtraData(handle, streamIndex)

    internal fun getDemuxerTrackLanguage(
        handle: Long,
        streamIndex: Int,
    ): String? = nativeGetDemuxerTrackLanguage(handle, streamIndex)

    internal fun readDemuxerPacket(
        handle: Long,
        outMeta: LongArray,
    ): ByteArray? = nativeReadDemuxerPacket(handle, outMeta)

    internal fun seekDemuxer(
        handle: Long,
        timeUs: Long,
    ): Long = nativeSeekDemuxer(handle, timeUs)

    internal fun releaseDemuxer(handle: Long) = nativeReleaseDemuxer(handle)

    private external fun nativeGetVersion(): String

    private external fun nativeHasDecoder(codecName: String): Boolean

    @Suppress("LongParameterList") // 对应 C++ JNI 函数参数表，保持零装箱开销。
    private external fun nativeInitAudioDecoder(
        codecName: String,
        sampleRate: Int,
        channelCount: Int,
        extraData: ByteArray?,
        outputFloat: Boolean,
        downmixToStereo: Boolean,
    ): Long

    private external fun nativeDecodeAudioPacket(
        handle: Long,
        inputBuffer: ByteBuffer?,
        inputSize: Int,
        outFormatInfo: IntArray,
    ): Int

    private external fun nativeCopyDecodedAudio(
        handle: Long,
        outputBuffer: ByteBuffer,
        byteCount: Int,
    ): Int

    private external fun nativeFlushAudioDecoder(handle: Long)

    private external fun nativeReleaseAudioDecoder(handle: Long)

    @Suppress("LongParameterList") // 对应 C++ JNI 函数参数表，保持零装箱开销。
    private external fun nativeInitVideoDecoder(
        codecName: String,
        width: Int,
        height: Int,
        threadCount: Int,
        skipLoopFilter: Int,
        skipFrame: Int,
        skipIdct: Int,
        extraData: ByteArray?,
    ): Long

    private external fun nativeSendVideoPacket(
        handle: Long,
        inputBuffer: ByteBuffer?,
        inputSize: Int,
        ptsUs: Long,
        isEndOfStream: Boolean,
    ): Int

    private external fun nativeReceiveVideoFrame(
        handle: Long,
        outMeta: LongArray,
    ): Int

    private external fun nativePrepareVideoFrameYuvPlanes(
        handle: Long,
        outPlaneBuffers: Array<ByteBuffer?>,
        outPlaneInfo: IntArray,
        outParams: FloatArray,
    ): Boolean

    private external fun nativeRenderVideoFrameToSurface(
        handle: Long,
        surface: Surface,
        toneMapHdrToSdr: Boolean,
    ): Boolean

    private external fun nativeDropVideoFrame(handle: Long)

    private external fun nativeFlushVideoDecoder(handle: Long)

    private external fun nativeReleaseVideoDecoder(handle: Long)

    private external fun nativeProbeContainer(
        probeBytes: ByteArray,
        fileNameHint: String?,
    ): String?

    private external fun nativeCreateDemuxer(
        callback: FfmpegAvioCallback,
        seekable: Boolean,
        fileNameHint: String?,
    ): Long

    private external fun nativeGetDemuxerInfo(
        handle: Long,
        outLongs: LongArray,
    ): String?

    private external fun nativeGetDemuxerTrackMeta(
        handle: Long,
        streamIndex: Int,
        outInts: IntArray,
        outFrameRate: FloatArray,
    ): String?

    private external fun nativeGetDemuxerTrackExtraData(
        handle: Long,
        streamIndex: Int,
    ): ByteArray?

    private external fun nativeGetDemuxerTrackLanguage(
        handle: Long,
        streamIndex: Int,
    ): String?

    private external fun nativeReadDemuxerPacket(
        handle: Long,
        outMeta: LongArray,
    ): ByteArray?

    private external fun nativeSeekDemuxer(
        handle: Long,
        timeUs: Long,
    ): Long

    private external fun nativeReleaseDemuxer(handle: Long)
}
