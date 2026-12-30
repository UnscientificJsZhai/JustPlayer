package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegLibrary
import com.unscientificjszhai.justplayer.player.plugin.DecoderRouter
import com.unscientificjszhai.justplayer.player.plugin.PluginConnectOutcome
import com.unscientificjszhai.justplayer.player.plugin.PluginConnectionManager
import com.unscientificjszhai.justplayer.player.plugin.PluginDecoderSessionClient
import com.unscientificjszhai.justplayer.player.plugin.PluginMemoryBudgetGuard
import com.unscientificjszhai.justplayer.player.plugin.PluginSessionEvent
import com.unscientificjszhai.justplayer.player.plugin.PluginSharedBufferPool
import com.unscientificjszhai.justplayer.player.plugin.PluginSubmitOutcome
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoFrameValidationResult
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoFrameValidator
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoPacketNormalizer
import com.unscientificjszhai.justplayer.player.plugin.PluginYuvToBitmapConverter
import com.unscientificjszhai.justplayer.player.plugin.VideoPluginCandidate
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

private const val AV1_MAIN_10_BIT_DEPTH = 10

/**
 * AVD 的系统 AV1 软解向离屏 Surface 输出 10 位帧时可能返回重复、错色的画面，
 * 且不会报告解码失败。此时优先从 FFmpeg 的原始平面生成暂停位图。
 *
 * @param format 当前选中的视频轨格式，未确定时为空。
 * @param hardware Android 报告的硬件名称。
 * @return 是否在暂停逐帧的内置后端中优先尝试 FFmpeg。
 */
@OptIn(UnstableApi::class)
internal fun preferFfmpegForPausedFrame(
    format: Format?,
    hardware: String,
): Boolean =
    (hardware == "ranchu" || hardware == "goldfish") &&
        format?.sampleMimeType == MimeTypes.VIDEO_AV1 &&
        DecoderRouter.resolveVideoBitDepth(format) == AV1_MAIN_10_BIT_DEPTH

/**
 * 标识暂停逐帧渲染器当前使用的底层可插拔解码后端类型。
 */
internal enum class PausedFrameBackendType {
    /** 原生离屏 `MediaCodec` + `OffscreenFrameCapturer` 后端。 */
    MEDIA_CODEC,

    /** 宿主内置 LGPL-2.1 FFmpeg 软解暂停后端（零跳帧 + 统一 SDR 色调映射）。 */
    BUILTIN_FFMPEG,

    /** 独立隔离进程第三方视频插件暂停会话后端（转换入缓存后立即归还共享槽位）。 */
    PLUGIN_SESSION,
}

/**
 * 暂停逐帧底层解码后端统一契约（阶段 5.1）。
 *
 * 将 [PausedFrameRenderer] 的滑动窗口位图缓存、方向预载调度与锚点校准同具体解码管线解耦，
 * 支持 `离屏 MediaCodec | 内置 FFmpeg | 插件暂停会话` 三类后端自由组合与独立回归。
 * 所有方法仅在 [PausedFrameRenderer] 的单工作线程上调用。
 */
internal interface PausedFrameDecoderBackend : Closeable {
    /** 当前后端类型标识。 */
    val backendType: PausedFrameBackendType

    /** 从容器或解码器解析出的显示宽高（已计入旋转角度），尚未初始化时为空。 */
    val decodedVideoSize: Pair<Int, Int>?

    /** 当前已顺序推进到的最近输出帧稳定标识（含同时间戳次序），不支持续读或未解码时为空。 */
    val lastDecodedFrameKey: FrameTimestampKey?

    /** 后端解码输出是否已到达流尾。 */
    val isOutputEnded: Boolean

    /** 后端底层解码会话是否处于可顺序续读的健康活跃状态。 */
    val isDecoderActive: Boolean

    /**
     * 从 [startUs] 附近前置关键帧（或顺序续读）解码并捕获 [captureTargets] 集合中指定的目标帧。
     *
     * @param startUs 期望起始帧呈现时间戳（微秒）。
     * @param endUs 期望末尾帧呈现时间戳（微秒）。
     * @param captureTargets 需要捕获并交给 [onFrameCaptured] 的精确稳定帧标识集合（含同时间戳出现次序）。
     * @param continueSequentially 为真时沿当前解码位置顺序续读，否则定位至前置关键帧重新开始。
     * @param shouldCancel 返回真时应立即中止当前解码批次，避免迟到结果覆盖新请求。
     * @param onFrameCaptured 捕获到目标帧 `ARGB_8888` [Bitmap] 时的回调（共享内存槽位必须在调用前或 `finally` 中立即归还）。
     * @return 当 [captureTargets] 全部捕获完成时返回真；超时、取消、进程死亡或出错时返回假。
     */
    @Suppress("LongParameterList") // 聚合单批次解码范围、取消回调与逐帧回调，避免热路径构造对象。
    fun decodeRange(
        startUs: Long,
        endUs: Long,
        captureTargets: Set<FrameTimestampKey>,
        continueSequentially: Boolean,
        shouldCancel: () -> Boolean,
        onFrameCaptured: (frameKey: FrameTimestampKey, bitmap: Bitmap) -> Unit,
    ): Boolean

    /** 重置底层解码器状态（保留数据源与可复用的输出表面），供异常后重建重试。 */
    fun resetDecoderState()

    /**
     * 在解码器运行异常时尝试切换至同后端内的下一备选实现（例如硬解切系统软解）。
     *
     * @return 成功切换至下一备选实现时返回真。
     */
    fun advanceFallbackCandidate(): Boolean = false
}

/**
 * 原有离屏 `MediaCodec` + [OffscreenFrameCapturer] 暂停解码后端实现（可完全独立回归）。
 *
 * @param targetMaxEdgePx 输出位图长边像素上限。
 * @param configureSource 为新建 [MediaExtractor] 配置数据源并返回目标视频轨下标的回调。
 */
internal class MediaCodecPausedFrameBackend(
    private val targetMaxEdgePx: Int,
    private val configureSource: (MediaExtractor) -> Int?,
) : PausedFrameDecoderBackend {
    override val backendType: PausedFrameBackendType = PausedFrameBackendType.MEDIA_CODEC

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var capturer: OffscreenFrameCapturer? = null
    private var format: MediaFormat? = null
    private var codecCandidates: List<String> = emptyList()
    private var activeCodecIndex = 0
    private var cacheWidth = 0
    private var cacheHeight = 0
    private var decoderLastFrameKey: FrameTimestampKey? = null
    private val seenPtsCounts = HashMap<Long, Int>()
    private var decoderInputEnded = false
    private var decoderOutputEnded = false

    @Volatile
    override var decodedVideoSize: Pair<Int, Int>? = null
        private set

    override val lastDecodedFrameKey: FrameTimestampKey?
        get() = decoderLastFrameKey

    override val isOutputEnded: Boolean
        get() = decoderOutputEnded

    override val isDecoderActive: Boolean
        get() = codec != null && extractor != null && !decoderOutputEnded

    @Suppress("TooGenericExceptionCaught") // 工作线程捕获提取器与 MediaCodec 异常并安全复位，交由上层切换回退后端。
    override fun decodeRange(
        startUs: Long,
        endUs: Long,
        captureTargets: Set<FrameTimestampKey>,
        continueSequentially: Boolean,
        shouldCancel: () -> Boolean,
        onFrameCaptured: (frameKey: FrameTimestampKey, bitmap: Bitmap) -> Unit,
    ): Boolean {
        if (captureTargets.isEmpty() || shouldCancel()) return false
        return try {
            ensureInitialized()
            val source = checkNotNull(extractor)
            val frameCapturer = checkNotNull(capturer)
            val decoder = ensureDecoder(frameCapturer)
            if (!continueSequentially) restartDecode(source, decoder, frameCapturer, startUs)
            val activeDecoder = checkNotNull(codec)
            val remaining = captureTargets.toMutableSet()
            val info = MediaCodec.BufferInfo()
            val deadline = SystemClock.elapsedRealtime() + DECODE_BATCH_TIMEOUT_MS
            var trailingInputPackets = 0
            var stopFeeding = false

            while (!shouldCancel() && remaining.isNotEmpty() && SystemClock.elapsedRealtime() < deadline) {
                if (!decoderInputEnded && !stopFeeding) {
                    val sampleTime = feedPacket(source, activeDecoder)
                    if (sampleTime != null && sampleTime > endUs) {
                        stopFeeding = ++trailingInputPackets >= B_FRAME_REORDER_MARGIN
                    }
                }
                val outputIndex = activeDecoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                if (outputIndex >= 0) {
                    val ended = readDecodedFrame(activeDecoder, frameCapturer, outputIndex, info, remaining, shouldCancel, onFrameCaptured)
                    if (ended) break
                } else if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER && stopFeeding && !decoderInputEnded) {
                    stopFeeding = false
                    trailingInputPackets = B_FRAME_REORDER_MARGIN - 2
                }
            }
            remaining.isEmpty()
        } catch (failure: Exception) {
            RedactingLogger.w("FrameStep", "离屏 MediaCodec 暂停解码失败：" + failure.javaClass.simpleName)
            resetDecoderState()
            false
        }
    }

    override fun resetDecoderState() {
        val active = codec
        codec = null
        decoderLastFrameKey = null
        seenPtsCounts.clear()
        decoderInputEnded = false
        decoderOutputEnded = false
        runCatching { active?.release() }
    }

    override fun advanceFallbackCandidate(): Boolean {
        if (activeCodecIndex + 1 >= codecCandidates.size) return false
        activeCodecIndex++
        resetDecoderState()
        return true
    }

    override fun close() {
        resetDecoderState()
        runCatching { capturer?.close() }
        capturer = null
        runCatching { extractor?.release() }
        extractor = null
    }

    private fun restartDecode(
        source: MediaExtractor,
        decoder: MediaCodec,
        frameCapturer: OffscreenFrameCapturer,
        startUs: Long,
    ) {
        runCatching { decoder.flush() }.onFailure {
            resetDecoderState()
            ensureDecoder(frameCapturer)
        }
        decoderInputEnded = false
        decoderOutputEnded = false
        decoderLastFrameKey = null
        seenPtsCounts.clear()
        source.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    }

    private fun feedPacket(
        source: MediaExtractor,
        decoder: MediaCodec,
    ): Long? {
        val index = decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
        if (index < 0) return null
        val buffer = checkNotNull(decoder.getInputBuffer(index))
        val size = source.readSampleData(buffer, 0)
        if (size < 0) {
            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            decoderInputEnded = true
            return null
        }
        val pts = source.sampleTime
        decoder.queueInputBuffer(index, 0, size, pts, 0)
        source.advance()
        return pts
    }

    @Suppress("LongParameterList") // 与 MediaCodec 单帧输出上下文参数一一对应。
    private fun readDecodedFrame(
        decoder: MediaCodec,
        frameCapturer: OffscreenFrameCapturer,
        index: Int,
        info: MediaCodec.BufferInfo,
        remaining: MutableSet<FrameTimestampKey>,
        shouldCancel: () -> Boolean,
        onFrameCaptured: (frameKey: FrameTimestampKey, bitmap: Bitmap) -> Unit,
    ): Boolean {
        val pts = info.presentationTimeUs
        val frameKey =
            if (info.size > 0) {
                val occ = seenPtsCounts[pts] ?: 0
                seenPtsCounts[pts] = occ + 1
                FrameTimestampKey(pts, occ)
            } else {
                null
            }
        val capture = frameKey != null && frameKey in remaining && !shouldCancel()
        if (capture) frameCapturer.resetPendingFrame()
        decoder.releaseOutputBuffer(index, capture)
        if (capture && frameKey != null) {
            frameCapturer.captureRenderedFrame()?.let { bitmap ->
                if (shouldCancel()) {
                    bitmap.recycle()
                } else {
                    onFrameCaptured(frameKey, bitmap)
                    remaining.remove(frameKey)
                }
            }
        }
        if (frameKey != null) {
            val prev = decoderLastFrameKey
            if (prev == null || frameKey > prev) decoderLastFrameKey = frameKey
        }
        val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        if (ended) decoderOutputEnded = true
        return ended
    }

    private fun MediaFormat.intOrZero(key: String): Int = if (containsKey(key)) getInteger(key) else 0

    private fun ensureInitialized() {
        if (extractor != null && capturer != null) return
        val source = MediaExtractor()
        extractor = source
        val videoTrack = checkNotNull(configureSource(source)) { "无法匹配当前视频轨" }
        source.selectTrack(videoTrack)
        val trackFormat = source.getTrackFormat(videoTrack)
        format = trackFormat
        val rawWidth = trackFormat.intOrZero(MediaFormat.KEY_WIDTH)
        val rawHeight = trackFormat.intOrZero(MediaFormat.KEY_HEIGHT)
        val rotation = trackFormat.intOrZero(MediaFormat.KEY_ROTATION)
        val rotated = rotation == ROTATION_90 || rotation == ROTATION_270
        val displayW = if (rotated) rawHeight else rawWidth
        val displayH = if (rotated) rawWidth else rawHeight
        if (displayW > 0 && displayH > 0) {
            decodedVideoSize = displayW to displayH
            val (scaledW, scaledH) = computeScaledCacheSize(displayW, displayH, targetMaxEdgePx)
            cacheWidth = scaledW
            cacheHeight = scaledH
        } else {
            cacheWidth = FALLBACK_CAPTURE_WIDTH
            cacheHeight = FALLBACK_CAPTURE_HEIGHT
        }

        val mime = checkNotNull(trackFormat.getString(MediaFormat.KEY_MIME))
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val softwareCodecs =
            codecs.codecInfos
                .filter { info ->
                    !info.isEncoder && info.isSoftwareOnly &&
                        info.supportedTypes.any { it.equals(mime, true) } &&
                        info.getCapabilitiesForType(mime).isFormatSupported(trackFormat)
                }.map { it.name }
        val hardwareCodecs =
            codecs.codecInfos
                .filter { info ->
                    !info.isEncoder && info.isHardwareAccelerated &&
                        !info.name.contains("goldfish", true) && !info.name.contains("ranchu", true) &&
                        info.supportedTypes.any { it.equals(mime, true) } &&
                        info.getCapabilitiesForType(mime).isFormatSupported(trackFormat)
                }.map { it.name }
        val isUhd = displayW.toLong() * displayH.toLong() > UHD_PIXEL_THRESHOLD
        val ordered =
            if (isUhd) {
                hardwareCodecs + softwareCodecs
            } else {
                softwareCodecs + hardwareCodecs
            }.distinct()
        codecCandidates = ordered.ifEmpty { listOfNotNull(codecs.findDecoderForFormat(trackFormat)) }
        check(codecCandidates.isNotEmpty()) { "没有可用的视频解码器：$mime" }
        activeCodecIndex = 0
        capturer = OffscreenFrameCapturer(cacheWidth, cacheHeight)
    }

    private fun ensureDecoder(frameCapturer: OffscreenFrameCapturer): MediaCodec {
        codec?.let { return it }
        val codecName = codecCandidates[activeCodecIndex.coerceIn(0, codecCandidates.lastIndex)]
        val decoder = MediaCodec.createByCodecName(codecName)
        decoder.configure(checkNotNull(format), frameCapturer.surface, null, 0)
        decoder.start()
        codec = decoder
        decoderLastFrameKey = null
        seenPtsCounts.clear()
        decoderInputEnded = false
        decoderOutputEnded = false
        return decoder
    }

    /** 声明离屏 MediaCodec 暂停后端尺寸、旋转与重排边界常量。 */
    private companion object {
        const val FALLBACK_CAPTURE_WIDTH = 640
        const val FALLBACK_CAPTURE_HEIGHT = 360
        const val ROTATION_90 = 90
        const val ROTATION_270 = 270
        const val UHD_PIXEL_THRESHOLD = 1920L * 1088L
        const val B_FRAME_REORDER_MARGIN = 20
        const val DEQUEUE_TIMEOUT_US = 4_000L
        const val DECODE_BATCH_TIMEOUT_MS = 8_000L
    }
}

/**
 * 宿主内置 LGPL-2.1 FFmpeg 软解暂停逐帧后端（阶段 5.1）。
 *
 * 强制关闭跳帧与环路滤波跳过（`skipLoopFilter=0, skipFrame=0, skipIdct=0`），
 * 原生层仅保留目标视频流并零拷贝提取 8/10-bit YUV 平面，经与连续播放一致的
 * [PluginYuvToBitmapConverter] 色彩矩阵与 PQ/HLG → sRGB 色调映射生成缓存位图后立即释放 `AVFrame`。
 *
 * @param targetMaxEdgePx 输出位图长边像素上限。
 * @param videoId 宿主当前选中的视频轨标识。
 * @param engineVideoCount 当前媒体视频轨总数。
 * @param avioFactory 为独立解复用器创建可随机定位 AVIO 句柄的工厂。
 */
internal class FfmpegPausedFrameBackend(
    private val targetMaxEdgePx: Int,
    private val videoId: String?,
    private val engineVideoCount: Int,
    private val avioFactory: () -> PlaybackInput.SeekableFfmpegAvioHandle?,
) : PausedFrameDecoderBackend {
    override val backendType: PausedFrameBackendType = PausedFrameBackendType.BUILTIN_FFMPEG

    private var avioHandle: PlaybackInput.SeekableFfmpegAvioHandle? = null
    private var demuxerHandle: Long = 0L
    private var decoderHandle: Long = 0L
    private var videoStreamIndex: Int = -1
    private var cacheWidth = 0
    private var cacheHeight = 0
    private var rotationDegrees = 0
    private var decoderLastFrameKey: FrameTimestampKey? = null
    private val seenPtsCounts = HashMap<Long, Int>()
    private var decoderInputEnded = false
    private var decoderOutputEnded = false
    private var directInputBuffer: ByteBuffer = ByteBuffer.allocateDirect(INITIAL_DIRECT_BUFFER_BYTES)

    @Volatile
    override var decodedVideoSize: Pair<Int, Int>? = null
        private set

    override val lastDecodedFrameKey: FrameTimestampKey?
        get() = decoderLastFrameKey

    override val isOutputEnded: Boolean
        get() = decoderOutputEnded

    override val isDecoderActive: Boolean
        get() = demuxerHandle != 0L && decoderHandle != 0L && !decoderOutputEnded

    @Suppress("TooGenericExceptionCaught", "LongMethod", "CyclomaticComplexMethod")
    override fun decodeRange(
        startUs: Long,
        endUs: Long,
        captureTargets: Set<FrameTimestampKey>,
        continueSequentially: Boolean,
        shouldCancel: () -> Boolean,
        onFrameCaptured: (frameKey: FrameTimestampKey, bitmap: Bitmap) -> Unit,
    ): Boolean {
        if (captureTargets.isEmpty() || shouldCancel() || !FfmpegLibrary.isAvailable()) return false
        return try {
            ensureInitialized()
            if (!continueSequentially) {
                FfmpegLibrary.flushVideoDecoder(decoderHandle)
                FfmpegLibrary.seekDemuxer(demuxerHandle, startUs)
                decoderInputEnded = false
                decoderOutputEnded = false
                decoderLastFrameKey = null
                seenPtsCounts.clear()
            }
            val remaining = captureTargets.toMutableSet()
            val pktMeta = LongArray(PACKET_META_LEN)
            val frameMeta = LongArray(FRAME_META_LEN)
            val planeBuffers = arrayOfNulls<ByteBuffer>(3)
            val planeInfo = IntArray(PLANE_INFO_LEN)
            val shaderParams = FloatArray(FfmpegLibrary.YUV_PARAM_COUNT)
            val deadline = SystemClock.elapsedRealtime() + DECODE_BATCH_TIMEOUT_MS
            var trailingPackets = 0
            var stopFeeding = false
            var pendingBytes: ByteArray? = null
            var pendingPtsUs = 0L

            while (!shouldCancel() && remaining.isNotEmpty() && SystemClock.elapsedRealtime() < deadline) {
                if (!decoderInputEnded && !stopFeeding) {
                    val fed = feedNextFfmpegVideoPacket(pktMeta, pendingBytes, pendingPtsUs)
                    pendingBytes = fed.retryBytes
                    pendingPtsUs = fed.retryPtsUs
                    if (fed.submittedPtsUs != null && fed.submittedPtsUs > endUs && ++trailingPackets >= B_FRAME_REORDER_MARGIN) {
                        stopFeeding = true
                    }
                } else if (stopFeeding && !decoderInputEnded && pendingBytes == null) {
                    stopFeeding = false
                    trailingPackets = B_FRAME_REORDER_MARGIN - 2
                }

                val drainedAny =
                    drainFfmpegReadyFrames(
                        frameMeta = frameMeta,
                        planeBuffers = planeBuffers,
                        planeInfo = planeInfo,
                        shaderParams = shaderParams,
                        remaining = remaining,
                        shouldCancel = shouldCancel,
                        onFrameCaptured = onFrameCaptured,
                    )
                if (decoderOutputEnded || (decoderInputEnded && !drainedAny)) {
                    decoderOutputEnded = true
                    break
                }
            }
            remaining.isEmpty()
        } catch (failure: Exception) {
            RedactingLogger.w("FrameStep", "内置 FFmpeg 暂停解码失败：" + failure.javaClass.simpleName)
            resetDecoderState()
            false
        }
    }

    /**
     * 描述单次向 FFmpeg 暂停视频解码器送包后的推进结果。
     *
     * @property submittedPtsUs 成功送入解码器的包时间戳（微秒）；遇非目标流、流尾或 `EAGAIN` 时为空。
     * @property retryBytes 遇 `AVERROR(EAGAIN)` 需在排空帧后重送的原始包载荷，为空表示已消费或无需重试。
     * @property retryPtsUs 与 [retryBytes] 对应的呈现时间戳（微秒）。
     */
    private class FfmpegFeedStep(
        val submittedPtsUs: Long?,
        val retryBytes: ByteArray?,
        val retryPtsUs: Long,
    )

    @Suppress("ReturnCount") // 按待重送包、流尾、非视频流、EAGAIN 与成功送入分段早返回。
    private fun feedNextFfmpegVideoPacket(
        pktMeta: LongArray,
        pendingBytes: ByteArray?,
        pendingPtsUs: Long,
    ): FfmpegFeedStep {
        val packetBytes: ByteArray
        val ptsUs: Long
        if (pendingBytes != null) {
            packetBytes = pendingBytes
            ptsUs = pendingPtsUs
        } else {
            val read = FfmpegLibrary.readDemuxerPacket(demuxerHandle, pktMeta)
            val streamIdx = pktMeta[0].toInt()
            if (read == null || streamIdx < 0) {
                FfmpegLibrary.sendVideoPacket(decoderHandle, null, 0, 0L, isEndOfStream = true)
                decoderInputEnded = true
                return FfmpegFeedStep(submittedPtsUs = null, retryBytes = null, retryPtsUs = 0L)
            }
            if (streamIdx != videoStreamIndex) {
                return FfmpegFeedStep(submittedPtsUs = null, retryBytes = null, retryPtsUs = 0L)
            }
            packetBytes = read
            ptsUs = pktMeta[1]
        }
        if (directInputBuffer.capacity() < packetBytes.size) {
            directInputBuffer = ByteBuffer.allocateDirect(packetBytes.size)
        }
        directInputBuffer.clear()
        directInputBuffer.put(packetBytes)
        directInputBuffer.flip()
        val sendRet = FfmpegLibrary.sendVideoPacket(decoderHandle, directInputBuffer, packetBytes.size, ptsUs, isEndOfStream = false)
        if (sendRet == SEND_PACKET_EAGAIN) {
            return FfmpegFeedStep(submittedPtsUs = null, retryBytes = packetBytes, retryPtsUs = ptsUs)
        }
        return FfmpegFeedStep(submittedPtsUs = ptsUs, retryBytes = null, retryPtsUs = 0L)
    }

    @Suppress("LongParameterList") // 复用单批次临时缓冲区提取 FFmpeg 已就绪视频帧，避免每帧分配对象。
    private fun drainFfmpegReadyFrames(
        frameMeta: LongArray,
        planeBuffers: Array<ByteBuffer?>,
        planeInfo: IntArray,
        shaderParams: FloatArray,
        remaining: MutableSet<FrameTimestampKey>,
        shouldCancel: () -> Boolean,
        onFrameCaptured: (frameKey: FrameTimestampKey, bitmap: Bitmap) -> Unit,
    ): Boolean {
        var drainedAny = false
        while (!shouldCancel() && remaining.isNotEmpty()) {
            val recv = FfmpegLibrary.receiveVideoFrame(decoderHandle, frameMeta)
            if (recv != RECEIVE_FRAME_READY) {
                if (recv == RECEIVE_FRAME_EOF || recv < 0) decoderOutputEnded = true
                break
            }
            drainedAny = true
            try {
                val ptsUs = frameMeta[0]
                val occ = seenPtsCounts[ptsUs] ?: 0
                seenPtsCounts[ptsUs] = occ + 1
                val frameKey = FrameTimestampKey(ptsUs, occ)
                val prev = decoderLastFrameKey
                if (prev == null || frameKey > prev) decoderLastFrameKey = frameKey
                if (frameKey in remaining) {
                    captureFfmpegReadyFrame(frameKey, planeBuffers, planeInfo, shaderParams, remaining, shouldCancel, onFrameCaptured)
                }
            } finally {
                FfmpegLibrary.dropVideoFrame(decoderHandle)
            }
        }
        return drainedAny
    }

    @Suppress("LongParameterList") // 转换单帧 FFmpeg YUV 平面为位图并在未取消时交还缓存。
    private fun captureFfmpegReadyFrame(
        frameKey: FrameTimestampKey,
        planeBuffers: Array<ByteBuffer?>,
        planeInfo: IntArray,
        shaderParams: FloatArray,
        remaining: MutableSet<FrameTimestampKey>,
        shouldCancel: () -> Boolean,
        onFrameCaptured: (frameKey: FrameTimestampKey, bitmap: Bitmap) -> Unit,
    ) {
        if (!FfmpegLibrary.prepareVideoFrameYuvPlanes(decoderHandle, planeBuffers, planeInfo, shaderParams)) return
        val bitmap = convertFfmpegPlanesToBitmap(planeBuffers, planeInfo, shaderParams) ?: return
        if (shouldCancel()) {
            bitmap.recycle()
        } else {
            onFrameCaptured(frameKey, bitmap)
            remaining.remove(frameKey)
        }
    }

    override fun resetDecoderState() {
        if (decoderHandle != 0L) {
            runCatching { FfmpegLibrary.flushVideoDecoder(decoderHandle) }
        }
        decoderLastFrameKey = null
        seenPtsCounts.clear()
        decoderInputEnded = false
        decoderOutputEnded = false
    }

    override fun close() {
        if (decoderHandle != 0L) {
            runCatching { FfmpegLibrary.releaseVideoDecoder(decoderHandle) }
            decoderHandle = 0L
        }
        if (demuxerHandle != 0L) {
            runCatching { FfmpegLibrary.releaseDemuxer(demuxerHandle) }
            demuxerHandle = 0L
        }
        runCatching { avioHandle?.close() }
        avioHandle = null
    }

    private fun ensureInitialized() {
        if (demuxerHandle != 0L && decoderHandle != 0L) return
        val handleHolder = checkNotNull(avioFactory()) { "无法打开 FFmpeg 可随机定位数据源" }
        avioHandle = handleHolder
        val demuxer = FfmpegLibrary.createDemuxer(handleHolder.callback, seekable = true, fileNameHint = handleHolder.fileNameHint)
        check(demuxer != 0L) { "无法创建 FFmpeg 解复用器" }
        demuxerHandle = demuxer
        val streamIdx = VideoPtsWindowIndexer.resolveFfmpegVideoStreamIndex(demuxer, videoId, engineVideoCount)
        check(streamIdx >= 0) { "FFmpeg 未找到目标视频流" }
        videoStreamIndex = streamIdx
        FfmpegLibrary.setDemuxerSelectedStream(demuxer, streamIdx)

        val intInfo = IntArray(TRACK_INT_SIZE)
        val fps = FloatArray(1)
        val sampleMime = checkNotNull(FfmpegLibrary.getDemuxerTrackMeta(demuxer, streamIdx, intInfo, fps)) { "无法读取 FFmpeg 视频轨元数据" }
        val codecName = checkNotNull(FfmpegLibrary.videoCodecName(sampleMime)) { "内置 FFmpeg 不支持视频解码：$sampleMime" }
        check(FfmpegLibrary.hasDecoder(codecName)) { "精简 FFmpeg 未编译解码器：$codecName" }
        val rawW = intInfo[1].coerceAtLeast(1)
        val rawH = intInfo[2].coerceAtLeast(1)
        val rotation = normalizeRotationDegrees(intInfo[IDX_ROTATION])
        rotationDegrees = rotation
        decodedVideoSize = computeRotatedDisplaySize(rawW, rawH, rotation)
        val (scaledW, scaledH) = computeScaledCacheSize(rawW, rawH, targetMaxEdgePx)
        cacheWidth = scaledW
        cacheHeight = scaledH
        val extraData = FfmpegLibrary.getDemuxerTrackExtraData(demuxer, streamIdx)
        val dec =
            FfmpegLibrary.initVideoDecoder(
                codecName = codecName,
                width = rawW,
                height = rawH,
                threadCount = FFMPEG_PAUSE_DECODE_THREADS,
                skipLoopFilter = 0,
                skipFrame = 0,
                skipIdct = 0,
                extraData = extraData,
            )
        check(dec != 0L) { "无法初始化内置 FFmpeg 暂停视频解码器：$codecName" }
        decoderHandle = dec
    }

    private fun convertFfmpegPlanesToBitmap(
        planeBuffers: Array<ByteBuffer?>,
        planeInfo: IntArray,
        shaderParams: FloatArray,
    ): Bitmap? {
        val yBuf = planeBuffers[0] ?: return null
        val uBuf = planeBuffers[1] ?: return null
        val vBuf = planeBuffers[2] ?: return null
        val is16BitLe = planeInfo[4] != 0
        val bps = if (is16BitLe) 2 else 1
        val strideY = planeInfo[0] * bps
        val strideUv = planeInfo[2] * bps
        val codedW = shaderParams[FfmpegLibrary.YUV_PARAM_WIDTH].roundToInt().coerceAtLeast(1)
        val codedH = shaderParams[FfmpegLibrary.YUV_PARAM_HEIGHT].roundToInt().coerceAtLeast(1)
        val colorSpace =
            when (shaderParams[FfmpegLibrary.YUV_PARAM_COLOR_MATRIX].roundToInt()) {
                GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT601 -> DecoderPluginContract.COLOR_SPACE_BT601
                GlVideoSurfaceManager.YUV_COLOR_MATRIX_BT2020 -> DecoderPluginContract.COLOR_SPACE_BT2020
                else -> DecoderPluginContract.COLOR_SPACE_BT709
            }
        val colorRange =
            if (shaderParams[FfmpegLibrary.YUV_PARAM_FULL_RANGE] >= 0.5f) {
                DecoderPluginContract.COLOR_RANGE_FULL
            } else {
                DecoderPluginContract.COLOR_RANGE_LIMITED
            }
        val colorTransfer =
            when (shaderParams[FfmpegLibrary.YUV_PARAM_TRANSFER].roundToInt()) {
                GlVideoSurfaceManager.YUV_TRANSFER_PQ -> DecoderPluginContract.COLOR_TRANSFER_ST2084
                GlVideoSurfaceManager.YUV_TRANSFER_HLG -> DecoderPluginContract.COLOR_TRANSFER_HLG
                else -> DecoderPluginContract.COLOR_TRANSFER_SDR
            }
        val bitmap =
            PluginYuvToBitmapConverter.convertPlanes(
                planes =
                    PluginYuvToBitmapConverter.RawYuvPlanes(
                        yBuffer = yBuf,
                        uBuffer = uBuf,
                        vBuffer = vBuf,
                        strideY = strideY,
                        strideU = strideUv,
                        strideV = strideUv,
                        codedWidth = codedW,
                        codedHeight = codedH,
                        bitDepth = if (is16BitLe) 10 else 8,
                        colorSpace = colorSpace,
                        colorRange = colorRange,
                        colorTransfer = colorTransfer,
                    ),
                targetWidth = cacheWidth,
                targetHeight = cacheHeight,
            ) ?: return null
        return rotateBitmapIfNeeded(bitmap, rotationDegrees)
    }

    /** 声明内置 FFmpeg 暂停后端元数据数组长度与重排边界常量。 */
    private companion object {
        const val INITIAL_DIRECT_BUFFER_BYTES = 256 * 1024
        const val PACKET_META_LEN = 5
        const val FRAME_META_LEN = 6
        const val PLANE_INFO_LEN = 5
        const val TRACK_INT_SIZE = 18
        const val IDX_ROTATION = 3
        const val SEND_PACKET_EAGAIN = 1
        const val RECEIVE_FRAME_READY = 1
        const val RECEIVE_FRAME_EOF = 2
        const val FFMPEG_PAUSE_DECODE_THREADS = 2
        const val B_FRAME_REORDER_MARGIN = 20
        const val DECODE_BATCH_TIMEOUT_MS = 8_000L
    }
}

/**
 * 独立隔离进程第三方视频插件暂停逐帧后端（阶段 5.1）。
 *
 * 严格约束：
 * - 始终通过独立隔离进程实例创建专属暂停会话，绝不与连续播放共享活动槽位、代次或重排队列；
 * - 优先复用系统 `MediaExtractor` 读取压缩包，容器或轨道不支持时自动切换至 FFmpeg 解复用器；
 * - 所有输入包由宿主 [PluginVideoPacketNormalizer] 统一规范化，从前置关键帧按解码顺序送入并覆盖重排余量及流尾排空；
 * - 所有输出帧先过 64 位 [PluginVideoFrameValidator] 校验与单调 `frameSeq` 消歧，经 [PluginYuvToBitmapConverter]
 *   应用与连续播放一致的色彩矩阵与 PQ/HLG → sRGB 色调映射生成 `Bitmap` 后，**在 `finally` 内立即归还共享内存槽位**；
 * - 远端暂停进程崩溃、预算不足或超时时安全清理并返回 `false`，不干扰连续播放恢复。
 *
 * @param candidate 经 [com.unscientificjszhai.justplayer.player.plugin.DecoderRouter.resolveFrameStepPluginCandidates] 选出的插件候选。
 * @param mediaFormat 当前轨道 Media3 [Format]（含色彩与静态 HDR 元数据）。
 * @param targetMaxEdgePx 暂停缓存位图长边像素上限。
 * @param connectionManager 宿主隔离插件连接管理器。
 * @param budgetGuard 宿主全局插件共享内存预算守卫。
 * @param configureMediaExtractor 优先尝试的 `MediaExtractor` 配置回调；返回空或异常时自动走 FFmpeg 解复用器。
 * @param videoId 当前选中的视频轨标识（FFmpeg 回退时用于轨道定位）。
 * @param engineVideoCount 当前媒体视频轨总数。
 * @param avioFactory FFmpeg 回退解复用器使用的可随机定位 AVIO 句柄工厂。
 * @param onProcessDied 暂停隔离进程意外死亡或发生致命错误时的通知回调。
 */
@OptIn(UnstableApi::class)
@Suppress("LongParameterList", "TooManyFunctions") // 聚合隔离连接、预算守卫、双源读包与独立暂停会话生命周期。
internal class PluginPausedFrameBackend(
    private val candidate: VideoPluginCandidate,
    private val mediaFormat: Format,
    private val targetMaxEdgePx: Int,
    private val connectionManager: PluginConnectionManager,
    private val budgetGuard: PluginMemoryBudgetGuard,
    private val configureMediaExtractor: (MediaExtractor) -> Int?,
    private val videoId: String?,
    private val engineVideoCount: Int,
    private val avioFactory: () -> PlaybackInput.SeekableFfmpegAvioHandle?,
    private val onProcessDied: (reason: String) -> Unit = {},
) : PausedFrameDecoderBackend {
    override val backendType: PausedFrameBackendType = PausedFrameBackendType.PLUGIN_SESSION

    private var packetReader: PausedPacketReader? = null
    private var client: PluginDecoderSessionClient? = null
    private var cacheWidth = 0
    private var cacheHeight = 0
    private var rotationDegrees = 0
    private var decoderLastFrameKey: FrameTimestampKey? = null
    private val seenPtsCounts = HashMap<Long, Int>()
    private var decoderInputEnded = false
    private var decoderOutputEnded = false
    private var lastAcceptedFrameSeq = 0L
    private var minAcceptedFormatVersion = 0
    private var latestHdrStaticInfo: ByteArray? = mediaFormat.colorInfo?.hdrStaticInfo?.copyOf()

    @Volatile
    override var decodedVideoSize: Pair<Int, Int>? = null
        private set

    override val lastDecodedFrameKey: FrameTimestampKey?
        get() = decoderLastFrameKey

    override val isOutputEnded: Boolean
        get() = decoderOutputEnded

    override val isDecoderActive: Boolean
        get() = client != null && packetReader != null && !decoderOutputEnded

    @Suppress("TooGenericExceptionCaught", "LongMethod", "ReturnCount") // 按取消、Flush、投包与事件循环分阶段早返回。
    override fun decodeRange(
        startUs: Long,
        endUs: Long,
        captureTargets: Set<FrameTimestampKey>,
        continueSequentially: Boolean,
        shouldCancel: () -> Boolean,
        onFrameCaptured: (frameKey: FrameTimestampKey, bitmap: Bitmap) -> Unit,
    ): Boolean {
        if (captureTargets.isEmpty() || shouldCancel()) return false
        return try {
            ensureInitialized()
            val session = checkNotNull(client)
            val reader = checkNotNull(packetReader)
            if (!continueSequentially && !prepareSeekRestart(session, reader, startUs, shouldCancel)) {
                return false
            }

            val remaining = captureTargets.toMutableSet()
            val deadline = SystemClock.elapsedRealtime() + DECODE_BATCH_TIMEOUT_MS
            var trailingPackets = 0
            var stopFeeding = false
            var pendingPacket: ReadSamplePacket? = null

            while (!shouldCancel() && remaining.isNotEmpty() && SystemClock.elapsedRealtime() < deadline) {
                if (!decoderInputEnded && !stopFeeding) {
                    val stepResult = feedOnePluginPacket(session, reader, pendingPacket, endUs, trailingPackets)
                    if (stepResult.fatal) return false
                    pendingPacket = stepResult.retryPacket
                    trailingPackets = stepResult.trailingPackets
                    stopFeeding = stepResult.stopFeeding
                } else if (stopFeeding && !decoderInputEnded && pendingPacket == null) {
                    stopFeeding = false
                    trailingPackets = B_FRAME_REORDER_MARGIN - 2
                }

                val event = session.pollEvent(EVENT_POLL_TIMEOUT_MS) ?: continue
                if (!handleSessionEvent(session, event, remaining, shouldCancel, onFrameCaptured)) {
                    return remaining.isEmpty()
                }
            }
            if (shouldCancel()) {
                runCatching { session.flush() }
                decoderLastFrameKey = null
                seenPtsCounts.clear()
                return false
            }
            remaining.isEmpty()
        } catch (failure: Exception) {
            RedactingLogger.w("FrameStep", "插件暂停会话解码失败：" + failure.javaClass.simpleName)
            resetDecoderState()
            false
        }
    }

    private fun prepareSeekRestart(
        session: PluginDecoderSessionClient,
        reader: PausedPacketReader,
        startUs: Long,
        shouldCancel: () -> Boolean,
    ): Boolean {
        val flushedGen = session.flush()
        if (flushedGen < 0L) {
            resetDecoderState()
            return false
        }
        if (!awaitFlushCompleted(session, flushedGen, shouldCancel)) {
            return false
        }
        reader.seekToPreviousSync(startUs)
        decoderInputEnded = false
        decoderOutputEnded = false
        decoderLastFrameKey = null
        seenPtsCounts.clear()
        lastAcceptedFrameSeq = 0L
        return true
    }

    private fun feedOnePluginPacket(
        session: PluginDecoderSessionClient,
        reader: PausedPacketReader,
        pendingPacket: ReadSamplePacket?,
        endUs: Long,
        trailingPackets: Int,
    ): PluginFeedStep {
        val sample = pendingPacket ?: reader.readNextPacket()
        if (sample == null) {
            decoderInputEnded = true
            session.drain()
            return PluginFeedStep(retryPacket = null, trailingPackets = trailingPackets, stopFeeding = true, fatal = false)
        }
        val normalized =
            PluginVideoPacketNormalizer.normalizeSample(
                plan = candidate.normalizationPlan,
                sampleBytes = sample.bytes,
                isKeyFrame = sample.isKeyFrame,
            )
        if (normalized == null) {
            resetDecoderState()
            return PluginFeedStep(retryPacket = null, trailingPackets = trailingPackets, stopFeeding = true, fatal = true)
        }
        val flags = if (sample.isKeyFrame) DecoderPluginContract.BUFFER_FLAG_KEY_FRAME else 0
        return when (session.submitInputPacket(normalized, sample.ptsUs, flags)) {
            PluginSubmitOutcome.SUBMITTED -> {
                val nextTrailing = if (sample.ptsUs > endUs) trailingPackets + 1 else trailingPackets
                PluginFeedStep(
                    retryPacket = null,
                    trailingPackets = nextTrailing,
                    stopFeeding = nextTrailing >= B_FRAME_REORDER_MARGIN,
                    fatal = false,
                )
            }

            PluginSubmitOutcome.TRY_AGAIN_LATER ->
                PluginFeedStep(retryPacket = sample, trailingPackets = trailingPackets, stopFeeding = false, fatal = false)

            PluginSubmitOutcome.PACKET_TOO_LARGE,
            PluginSubmitOutcome.INVALID_STATE,
            -> {
                onProcessDied("plugin_pause_submit_failed")
                resetDecoderState()
                PluginFeedStep(retryPacket = null, trailingPackets = trailingPackets, stopFeeding = true, fatal = true)
            }
        }
    }

    private fun handleSessionEvent(
        session: PluginDecoderSessionClient,
        event: PluginSessionEvent,
        remaining: MutableSet<FrameTimestampKey>,
        shouldCancel: () -> Boolean,
        onFrameCaptured: (frameKey: FrameTimestampKey, bitmap: Bitmap) -> Unit,
    ): Boolean =
        when (event) {
            is PluginSessionEvent.FlushCompleted -> true
            is PluginSessionEvent.FormatChanged -> handlePluginFormatChanged(session, event)
            is PluginSessionEvent.OutputAvailable -> handlePluginOutputAvailable(session, event, remaining, shouldCancel, onFrameCaptured)
            is PluginSessionEvent.EndOfStream -> {
                decoderOutputEnded = true
                false
            }

            is PluginSessionEvent.Error -> {
                onProcessDied("plugin_pause_error_${event.errorCode}")
                resetDecoderState()
                false
            }
        }

    private fun handlePluginFormatChanged(
        session: PluginDecoderSessionClient,
        event: PluginSessionEvent.FormatChanged,
    ): Boolean {
        val info = event.formatInfo
        if (info.formatVersion > minAcceptedFormatVersion) {
            minAcceptedFormatVersion = info.formatVersion
        }
        info.hdrStaticInfo?.takeIf { it.isNotEmpty() }?.let { latestHdrStaticInfo = it.copyOf() }
        val codedW = info.codedWidth.takeIf { it > 0 } ?: info.width
        val codedH = info.codedHeight.takeIf { it > 0 } ?: info.height
        if (codedW <= 0 || codedH <= 0) return true
        val effectiveDepth =
            info.bitDepth.takeIf { it >= BIT_DEPTH_10 }
                ?: candidate.bitDepth.takeIf { it >= BIT_DEPTH_10 }
                ?: BIT_DEPTH_8
        val tightBytes =
            runCatching { DecoderPluginContract.computeYuv420SlotBytes(codedW, codedH, effectiveDepth) }.getOrDefault(0)
        val requiredBytes = maxOf(tightBytes, info.requiredOutputSlotBytes)
        if (requiredBytes <= session.pool.outputTracker.slotSizeBytes) return true
        val ok = session.reconfigureOutputPool(codedW, codedH, effectiveDepth, requiredBytes)
        if (!ok) {
            onProcessDied("plugin_pause_reconfigure_failed")
            resetDecoderState()
        }
        return ok
    }

    private fun handlePluginOutputAvailable(
        session: PluginDecoderSessionClient,
        event: PluginSessionEvent.OutputAvailable,
        remaining: MutableSet<FrameTimestampKey>,
        shouldCancel: () -> Boolean,
        onFrameCaptured: (frameKey: FrameTimestampKey, bitmap: Bitmap) -> Unit,
    ): Boolean {
        var validFrameHandled = true
        try {
            val expectedDepth = candidate.bitDepth
            val handledInsidePin =
                session.pool.withPinnedOutputSlices { pinnedSliceProvider ->
                    val validation =
                        PluginVideoFrameValidator.validateYuv420Frame(
                            sessionToken = session.pool.sessionToken,
                            expectedPoolId = session.pool.outputTracker.poolId,
                            slotCount = session.pool.outputTracker.slotCount,
                            slotSizeBytes = session.pool.outputTracker.slotSizeBytes,
                            poolCapacityBytes = session.pool.outputTracker.totalCapacityBytes.toInt(),
                            expectedGeneration = session.stateMachine.activeGeneration,
                            lastAcceptedFrameSeq = lastAcceptedFrameSeq,
                            minAcceptedFormatVersion = minAcceptedFormatVersion,
                            descriptor = event.descriptor,
                            lease = event.lease,
                            sliceProvider = pinnedSliceProvider,
                            allow10Bit = expectedDepth >= BIT_DEPTH_10,
                            expectedBitDepth = expectedDepth,
                            hdrStaticInfo = latestHdrStaticInfo,
                        )
                    when (validation) {
                        is PluginVideoFrameValidationResult.Rejected -> {
                            validFrameHandled = false
                            onProcessDied(validation.reason)
                        }

                        is PluginVideoFrameValidationResult.Valid -> {
                            val isDecodeOnly =
                                (event.descriptor.flags and DecoderPluginContract.BUFFER_FLAG_DECODE_ONLY) != 0
                            consumeValidatedPauseFrame(
                                validation.frame,
                                isDecodeOnly,
                                remaining,
                                shouldCancel,
                                onFrameCaptured,
                            )
                        }
                    }
                    true
                }
            if (handledInsidePin == null) {
                validFrameHandled = false
                onProcessDied("paused_plugin_pool_closed")
            }
        } finally {
            // 关键约束：插件暂停帧转换完成后必须立即归还共享内存槽位，绝不在位图缓存期持槽
            session.releaseOutput(event.lease)
        }
        if (!validFrameHandled) {
            resetDecoderState()
            return false
        }
        return true
    }

    private fun consumeValidatedPauseFrame(
        frame: com.unscientificjszhai.justplayer.player.plugin.ValidatedPluginVideoFrame,
        isDecodeOnly: Boolean,
        remaining: MutableSet<FrameTimestampKey>,
        shouldCancel: () -> Boolean,
        onFrameCaptured: (frameKey: FrameTimestampKey, bitmap: Bitmap) -> Unit,
    ) {
        lastAcceptedFrameSeq = frame.frameSeq
        if (isDecodeOnly) return
        val occ = seenPtsCounts[frame.ptsUs] ?: 0
        seenPtsCounts[frame.ptsUs] = occ + 1
        val frameKey = FrameTimestampKey(frame.ptsUs, occ)
        val prev = decoderLastFrameKey
        if (prev == null || frameKey > prev) decoderLastFrameKey = frameKey
        if (shouldCancel() || frameKey !in remaining) return
        val (targetW, targetH) = resolveTargetBitmapSize(frame.cropWidth, frame.cropHeight)
        val rawBitmap = PluginYuvToBitmapConverter.convertValidatedFrame(frame, targetW, targetH) ?: return
        val bitmap = rotateBitmapIfNeeded(rawBitmap, rotationDegrees)
        if (shouldCancel()) {
            bitmap.recycle()
        } else {
            onFrameCaptured(frameKey, bitmap)
            remaining.remove(frameKey)
        }
    }

    /**
     * 描述暂停插件后端单次尝试投递压缩包后的状态推进结果。
     *
     * @property retryPacket 遇满槽背压时需在下一轮重试的压缩包，为空表示已消费或流尾。
     * @property trailingPackets 已越过尾目标累计送入的重排余量包数。
     * @property stopFeeding 是否已送足重排余量或到达流尾。
     * @property fatal 是否遭遇不可恢复的封包转换或进程错误。
     */
    private data class PluginFeedStep(
        val retryPacket: ReadSamplePacket?,
        val trailingPackets: Int,
        val stopFeeding: Boolean,
        val fatal: Boolean,
    )

    private fun awaitFlushCompleted(
        session: PluginDecoderSessionClient,
        expectedGen: Long,
        shouldCancel: () -> Boolean,
    ): Boolean {
        val deadline = SystemClock.elapsedRealtime() + FLUSH_WAIT_TIMEOUT_MS
        while (!shouldCancel() && SystemClock.elapsedRealtime() < deadline) {
            val ev = session.pollEvent(EVENT_POLL_TIMEOUT_MS) ?: continue
            when (ev) {
                is PluginSessionEvent.FlushCompleted -> if (ev.generation == expectedGen) return true
                is PluginSessionEvent.OutputAvailable -> session.releaseOutput(ev.lease)
                is PluginSessionEvent.Error -> {
                    onProcessDied("plugin_pause_flush_error_${ev.errorCode}")
                    resetDecoderState()
                    return false
                }

                else -> Unit
            }
        }
        return false
    }

    override fun resetDecoderState() {
        val active = client.also { client = null }
        runCatching { active?.close() }
        decoderLastFrameKey = null
        seenPtsCounts.clear()
        decoderInputEnded = false
        decoderOutputEnded = false
        lastAcceptedFrameSeq = 0L
        minAcceptedFormatVersion = 0
    }

    override fun close() {
        resetDecoderState()
        runCatching { packetReader?.close() }
        packetReader = null
    }

    private fun ensureInitialized() {
        if (packetReader == null) {
            packetReader = openPacketReader()
        }
        if (client != null) return

        val safeW = candidate.targetWidth.coerceAtLeast(MIN_VIDEO_DIMENSION)
        val safeH = candidate.targetHeight.coerceAtLeast(MIN_VIDEO_DIMENSION)
        val rotation = normalizeRotationDegrees(mediaFormat.rotationDegrees)
        rotationDegrees = rotation
        decodedVideoSize = computeRotatedDisplaySize(safeW, safeH, rotation)
        val (scaledW, scaledH) = computeScaledCacheSize(safeW, safeH, targetMaxEdgePx)
        cacheWidth = scaledW
        cacheHeight = scaledH

        val component = candidate.record.trustKey.component
        val sessionToken = PluginDecoderSessionClient.nextSessionToken()
        var openedClient: PluginDecoderSessionClient? = null
        val connectOutcome =
            connectionManager.connectAndVerify(
                component = component,
                enforceConcurrencyLimit = true,
                sessionId = sessionToken,
                onUnexpectedDisconnect = {
                    openedClient?.terminateWithError(
                        reason = "plugin_pause_process_died",
                        errorCode = DecoderPluginContract.ERROR_DECODER_INTERNAL,
                    )
                },
            )
        val connection =
            when (connectOutcome) {
                is PluginConnectOutcome.Success -> connectOutcome.connection
                is PluginConnectOutcome.Failure -> {
                    error("插件暂停会话绑定失败：${connectOutcome.reason}")
                }
            }

        val sessionBitDepth = if (candidate.bitDepth >= BIT_DEPTH_10) BIT_DEPTH_10 else BIT_DEPTH_8
        val negotiatedMaxInput =
            minOf(
                candidate.snapshot.effectiveMaxInputBytes,
                candidate.codec.maxInputBytes,
                DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
            ).coerceAtLeast(DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES)
        val inputSlotBytes =
            maxOf(
                DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES,
                mediaFormat.maxInputSize.takeIf { it != Format.NO_VALUE && it > 0 } ?: 0,
            ).coerceAtMost(negotiatedMaxInput)
        val pool = allocatePauseSharedPool(sessionToken, safeW, safeH, sessionBitDepth, inputSlotBytes)
        if (pool == null) {
            connection.close()
            error("插件暂停共享池超出宿主全局内存预算")
        }

        val colorInfo = mediaFormat.colorInfo
        val created =
            PluginDecoderSessionClient.open(
                plugin = connection.plugin,
                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                mimeType = candidate.codec.mimeType,
                packetFormat = candidate.normalizationPlan.targetPacketFormat,
                pool = pool,
                maxInputPacketBytes = inputSlotBytes,
                initDataSegments = candidate.normalizationPlan.normalizedInitData,
                width = safeW,
                height = safeH,
                bitDepth = sessionBitDepth,
                colorSpace = mapColorSpace(colorInfo?.colorSpace ?: Format.NO_VALUE),
                colorRange = mapColorRange(colorInfo?.colorRange ?: Format.NO_VALUE),
                colorTransfer = mapColorTransfer(colorInfo?.colorTransfer ?: Format.NO_VALUE),
                hdrStaticInfo = colorInfo?.hdrStaticInfo,
                codecsString = mediaFormat.codecs.orEmpty(),
                onCloseHook = { connection.close() },
            )
        if (created == null) {
            connection.close()
            error("插件拒绝创建暂停视频解码会话")
        }
        openedClient = created
        connection.addCloseListener {
            created.terminateWithError(
                reason = "plugin_pause_connection_closed",
                errorCode = DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER,
            )
        }
        client = created
    }

    private fun allocatePauseSharedPool(
        sessionToken: String,
        width: Int,
        height: Int,
        bitDepth: Int,
        inputSlotBytes: Int,
    ): PluginSharedBufferPool? =
        PluginSharedBufferPool.allocateVideoDefault(
            sessionToken = sessionToken,
            width = width,
            height = height,
            bitDepth = bitDepth,
            budgetGuard = budgetGuard,
            inputSlotBytes = inputSlotBytes,
            outputSlotCount = PAUSE_PREFERRED_OUTPUT_SLOTS,
            inputSlotCount = PAUSE_PREFERRED_INPUT_SLOTS,
            isPlaybackPool = false,
        ) ?: PluginSharedBufferPool.allocateVideoDefault(
            sessionToken = sessionToken,
            width = width,
            height = height,
            bitDepth = bitDepth,
            budgetGuard = budgetGuard,
            inputSlotBytes = inputSlotBytes,
            outputSlotCount = 1,
            inputSlotCount = PAUSE_PREFERRED_INPUT_SLOTS,
            isPlaybackPool = false,
        )

    private fun openPacketReader(): PausedPacketReader {
        val extractor = MediaExtractor()
        val mediaExtractorTrack =
            try {
                configureMediaExtractor(extractor)?.also { track ->
                    extractor.selectTrack(track)
                }
            } catch (_: Exception) {
                null
            }
        if (mediaExtractorTrack != null) {
            return MediaExtractorPacketReader(extractor)
        }
        runCatching { extractor.release() }
        // MediaExtractor 无法识别容器或插件独占轨时，自动回退至宿主 FFmpeg 解复用器读包
        val avio = checkNotNull(avioFactory()) { "无法打开暂停读包数据源" }
        val demuxer = FfmpegLibrary.createDemuxer(avio.callback, seekable = true, fileNameHint = avio.fileNameHint)
        if (demuxer == 0L) {
            avio.close()
            error("无法打开 FFmpeg 暂停读包解复用器")
        }
        val streamIdx = VideoPtsWindowIndexer.resolveFfmpegVideoStreamIndex(demuxer, videoId, engineVideoCount)
        if (streamIdx < 0) {
            FfmpegLibrary.releaseDemuxer(demuxer)
            avio.close()
            error("FFmpeg 未找到目标暂停视频流")
        }
        FfmpegLibrary.setDemuxerSelectedStream(demuxer, streamIdx)
        return FfmpegDemuxerPacketReader(avio, demuxer, streamIdx)
    }

    private fun resolveTargetBitmapSize(
        cropW: Int,
        cropH: Int,
    ): Pair<Int, Int> {
        if (cacheWidth > 0 && cacheHeight > 0) return cacheWidth to cacheHeight
        val (w, h) = computeScaledCacheSize(cropW.coerceAtLeast(2), cropH.coerceAtLeast(2), targetMaxEdgePx)
        cacheWidth = w
        cacheHeight = h
        return w to h
    }

    private fun mapColorSpace(colorSpace: Int): Int =
        when (colorSpace) {
            C.COLOR_SPACE_BT601 -> DecoderPluginContract.COLOR_SPACE_BT601
            C.COLOR_SPACE_BT709 -> DecoderPluginContract.COLOR_SPACE_BT709
            C.COLOR_SPACE_BT2020 -> DecoderPluginContract.COLOR_SPACE_BT2020
            else -> DecoderPluginContract.COLOR_SPACE_UNSPECIFIED
        }

    private fun mapColorRange(colorRange: Int): Int =
        when (colorRange) {
            C.COLOR_RANGE_LIMITED -> DecoderPluginContract.COLOR_RANGE_LIMITED
            C.COLOR_RANGE_FULL -> DecoderPluginContract.COLOR_RANGE_FULL
            else -> DecoderPluginContract.COLOR_RANGE_UNSPECIFIED
        }

    private fun mapColorTransfer(colorTransfer: Int): Int =
        when (colorTransfer) {
            C.COLOR_TRANSFER_SDR -> DecoderPluginContract.COLOR_TRANSFER_SDR
            C.COLOR_TRANSFER_ST2084 -> DecoderPluginContract.COLOR_TRANSFER_ST2084
            C.COLOR_TRANSFER_HLG -> DecoderPluginContract.COLOR_TRANSFER_HLG
            else -> DecoderPluginContract.COLOR_TRANSFER_UNSPECIFIED
        }

    /** 声明暂停插件后端的缓冲槽数、超时与重排边界常量。 */
    private companion object {
        const val MIN_VIDEO_DIMENSION = 16
        const val BIT_DEPTH_8 = 8
        const val BIT_DEPTH_10 = 10
        const val PAUSE_PREFERRED_INPUT_SLOTS = 2
        const val PAUSE_PREFERRED_OUTPUT_SLOTS = 2
        const val B_FRAME_REORDER_MARGIN = 20
        const val EVENT_POLL_TIMEOUT_MS = 10L
        const val FLUSH_WAIT_TIMEOUT_MS = 2_000L
        const val DECODE_BATCH_TIMEOUT_MS = 8_000L
    }
}

/**
 * 封装从暂停解复用器读取出的单个视频压缩包。
 *
 * @property bytes 压缩包原始字节数组。
 * @property ptsUs 原始呈现时间戳（微秒）。
 * @property isKeyFrame 是否为关键帧同步样本。
 */
private class ReadSamplePacket(
    val bytes: ByteArray,
    val ptsUs: Long,
    val isKeyFrame: Boolean,
)

/**
 * 暂停解码后端的统一读包抽象，透明屏蔽 `MediaExtractor` 与 `FfmpegLibrary` 解复用器差异。
 */
private interface PausedPacketReader : Closeable {
    /**
     * 定位至 [startUs] 之前最近的关键帧位置。
     *
     * @param startUs 目标呈现时间戳（微秒）。
     */
    fun seekToPreviousSync(startUs: Long)

    /**
     * 按解码顺序读取下一个视频压缩包；到达流尾返回空。
     *
     * @return 读取到的 [ReadSamplePacket]，流尾返回空。
     */
    fun readNextPacket(): ReadSamplePacket?
}

/**
 * 基于系统 [MediaExtractor] 的暂停读包实现。
 *
 * @param extractor 已选中目标视频轨的提取器实例。
 */
private class MediaExtractorPacketReader(
    private val extractor: MediaExtractor,
) : PausedPacketReader {
    private var readBuf: ByteBuffer = ByteBuffer.allocateDirect(INITIAL_SAMPLE_CAPACITY)

    override fun seekToPreviousSync(startUs: Long) {
        extractor.seekTo(startUs.coerceAtLeast(0L), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    }

    override fun readNextPacket(): ReadSamplePacket? {
        val sampleSize = extractor.sampleSize
        if (sampleSize < 0L) return null
        val needed = sampleSize.toInt().coerceAtLeast(1)
        if (readBuf.capacity() < needed) {
            readBuf = ByteBuffer.allocateDirect(needed)
        }
        readBuf.clear()
        val count = extractor.readSampleData(readBuf, 0)
        if (count < 0) return null
        val ptsUs = extractor.sampleTime
        val isKey = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
        val out = ByteArray(count)
        readBuf.position(0)
        readBuf.get(out, 0, count)
        extractor.advance()
        return ReadSamplePacket(out, ptsUs, isKey)
    }

    override fun close() {
        runCatching { extractor.release() }
    }

    /** 声明默认样本直读缓冲区初值。 */
    private companion object {
        const val INITIAL_SAMPLE_CAPACITY = 256 * 1024
    }
}

/**
 * 基于宿主 [FfmpegLibrary] 原生解复用器的暂停读包实现（用于系统 `MediaExtractor` 无法识别的容器或独占轨）。
 *
 * @param avioHandle 可随机定位 AVIO 句柄。
 * @param demuxerHandle FFmpeg 解复用器原生句柄。
 * @param videoStreamIndex 目标视频流下标。
 */
private class FfmpegDemuxerPacketReader(
    private val avioHandle: PlaybackInput.SeekableFfmpegAvioHandle,
    private val demuxerHandle: Long,
    private val videoStreamIndex: Int,
) : PausedPacketReader {
    private val pktMeta = LongArray(PACKET_META_LEN)

    override fun seekToPreviousSync(startUs: Long) {
        FfmpegLibrary.seekDemuxer(demuxerHandle, startUs.coerceAtLeast(0L))
    }

    override fun readNextPacket(): ReadSamplePacket? {
        while (true) {
            val bytes = FfmpegLibrary.readDemuxerPacket(demuxerHandle, pktMeta) ?: return null
            val streamIdx = pktMeta[0].toInt()
            if (streamIdx < 0) return null
            if (streamIdx != videoStreamIndex) continue
            val ptsUs = pktMeta[1]
            val isKey = pktMeta[2] != 0L
            return ReadSamplePacket(bytes, ptsUs, isKey)
        }
    }

    override fun close() {
        runCatching { FfmpegLibrary.releaseDemuxer(demuxerHandle) }
        runCatching { avioHandle.close() }
    }

    /** 声明解复用器包元数据回填数组长度。 */
    private companion object {
        const val PACKET_META_LEN = 5
    }
}

/**
 * 按目标长边上限等比缩放并偶数对齐计算暂停缓存位图尺寸。
 *
 * @param displayW 原始显示宽度像素。
 * @param displayH 原始显示高度像素。
 * @param targetMaxEdgePx 长边上限像素。
 * @return `(width, height)` 偶数对齐后的位图尺寸。
 */
internal fun computeScaledCacheSize(
    displayW: Int,
    displayH: Int,
    targetMaxEdgePx: Int,
): Pair<Int, Int> {
    val boundedEdge = targetMaxEdgePx.coerceIn(MIN_CACHE_EDGE_PX, MAX_CACHE_EDGE_PX)
    val maxDim = max(displayW, displayH).coerceAtLeast(1)
    val scale = if (maxDim > boundedEdge) boundedEdge.toDouble() / maxDim else 1.0
    val w = ((displayW * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
    val h = ((displayH * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
    return w to h
}

/**
 * 将容器旋转角度规范化至 `[0, 90, 180, 270]` 集合，非 90 度整倍数视为不旋转（`0`）。
 *
 * @param degrees 原始旋转角度（度）。
 * @return 规范化后的旋转角度（`0`、`90`、`180` 或 `270`）。
 */
internal fun normalizeRotationDegrees(degrees: Int): Int {
    return when (val mod = ((degrees % FULL_CIRCLE_DEGREES) + FULL_CIRCLE_DEGREES) % FULL_CIRCLE_DEGREES) {
        ROTATION_DEGREES_90, ROTATION_DEGREES_180, ROTATION_DEGREES_270 -> mod
        else -> 0
    }
}

/**
 * 按容器旋转角度计算显示宽高（旋转 `90` 或 `270` 度时交换宽高）。
 *
 * @param rawW 原始编码宽度像素。
 * @param rawH 原始编码高度像素。
 * @param rotationDegrees 已规范化的旋转角度（`0`、`90`、`180` 或 `270`）。
 * @return `(displayWidth, displayHeight)` 显示像素尺寸。
 */
internal fun computeRotatedDisplaySize(
    rawW: Int,
    rawH: Int,
    rotationDegrees: Int,
): Pair<Int, Int> =
    if (rotationDegrees == ROTATION_DEGREES_90 || rotationDegrees == ROTATION_DEGREES_270) {
        rawH to rawW
    } else {
        rawW to rawH
    }

private fun rotateBitmapIfNeeded(
    bitmap: Bitmap,
    rotationDegrees: Int,
): Bitmap {
    if (rotationDegrees == 0) return bitmap
    val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
    val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (rotated !== bitmap) {
        bitmap.recycle()
    }
    return rotated
}

private const val MIN_CACHE_EDGE_PX = 640
private const val MAX_CACHE_EDGE_PX = 1600
private const val FULL_CIRCLE_DEGREES = 360
private const val ROTATION_DEGREES_90 = 90
private const val ROTATION_DEGREES_180 = 180
private const val ROTATION_DEGREES_270 = 270
