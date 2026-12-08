package com.unscientificjszhai.justplayer.player.ffmpeg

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
     * 读取 FFmpeg 编译期写入的许可证标识文本。
     *
     * @return 许可证描述，严格 LGPL-2.1 模式下应为 `LGPL version 2.1 or later`。
     */
    fun license(): String = if (loaded) nativeGetLicense() else ""

    /**
     * 读取 `libavformat` 编译期写入的许可证标识文本。
     *
     * @return 许可证描述，严格 LGPL-2.1 模式下应为 `LGPL version 2.1 or later`。
     */
    fun avformatLicense(): String = if (loaded) nativeGetAvformatLicense() else ""

    /**
     * 读取 FFmpeg 编译配置参数，供运行期合规审计验证未开启 GPL 或非自由组件。
     *
     * @return `avcodec_configuration()` 返回的原始参数字符串。
     */
    fun configuration(): String = if (loaded) nativeGetConfiguration() else ""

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

    internal fun initAudioDecoder(
        codecName: String,
        sampleRate: Int,
        channelCount: Int,
        extraData: ByteArray?,
    ): Long = nativeInitAudioDecoder(codecName, sampleRate, channelCount, extraData)

    internal fun decodeAudio(
        handle: Long,
        inputBuffer: ByteBuffer?,
        inputSize: Int,
        outputBuffer: ByteBuffer,
        outputCapacity: Int,
        outFormatInfo: IntArray,
    ): Int = nativeDecodeAudio(handle, inputBuffer, inputSize, outputBuffer, outputCapacity, outFormatInfo)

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

    private external fun nativeGetLicense(): String

    private external fun nativeGetAvformatLicense(): String

    private external fun nativeGetConfiguration(): String

    private external fun nativeHasDecoder(codecName: String): Boolean

    private external fun nativeInitAudioDecoder(
        codecName: String,
        sampleRate: Int,
        channelCount: Int,
        extraData: ByteArray?,
    ): Long

    private external fun nativeDecodeAudio(
        handle: Long,
        inputBuffer: ByteBuffer?,
        inputSize: Int,
        outputBuffer: ByteBuffer,
        outputCapacity: Int,
        outFormatInfo: IntArray,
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
