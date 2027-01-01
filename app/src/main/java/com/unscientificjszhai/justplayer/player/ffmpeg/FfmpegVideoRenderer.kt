package com.unscientificjszhai.justplayer.player.ffmpeg

import android.os.Handler
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.unscientificjszhai.justplayer.domain.model.DeblockingMode
import com.unscientificjszhai.justplayer.player.plugin.DecoderBackendId
import com.unscientificjszhai.justplayer.player.plugin.DecoderRouter
import java.io.ByteArrayOutputStream
import kotlin.math.max

private const val EARLY_RENDER_THRESHOLD_US = 30_000L
private const val LATE_DROP_THRESHOLD_US = -45_000L
private const val SCRUB_PREROLL_TOLERANCE_US = 50_000L
private const val MAX_PACKETS_PER_RENDER_LOOP = 8
private const val META_FIELD_COUNT = 6
private const val EAGAIN_STATUS = 1
private const val FRAME_READY_STATUS = 1
private const val FRAME_EOF_STATUS = 2
private const val DEFAULT_MIN_DECODE_THREADS = 2
private const val DEFAULT_MAX_DECODE_THREADS = 4
private const val AVDISCARD_ALL_VALUE = 4

/**
 * 配置 FFmpeg 视频软解行为的参数集合。
 *
 * @property deblockingMode 软解去块滤波跳过的级别。
 * @property frameSkipEnabled 连续播放时是否允许跳过非参考帧以缓解卡顿。
 * @property toneMapHdrToSdr 渲染 10-bit HDR 帧至 SDR 表面时是否启用色调映射。
 * @property threadCount 解码器使用的软件线程数。
 */
internal data class FfmpegVideoConfig(
    val deblockingMode: DeblockingMode = DeblockingMode.AUTO,
    val frameSkipEnabled: Boolean = false,
    val toneMapHdrToSdr: Boolean = true,
    val threadCount: Int = Runtime.getRuntime().availableProcessors().coerceIn(DEFAULT_MIN_DECODE_THREADS, DEFAULT_MAX_DECODE_THREADS),
)

/**
 * 描述软解视频帧槽执行一次帧上传/渲染后的结果状态。
 */
internal enum class SoftwareFrameRenderResult {
    /** 帧已成功上传并提交至渲染表面，渲染器可通知首帧并释放原生帧。 */
    RENDERED,

    /** 渲染表面或 OpenGL 管线尚未就绪，帧未被消费，渲染器应保留当前待呈现帧等待下次重试。 */
    NOT_READY,

    /** 渲染管线已尝试消费该帧但上传或绘制失败，渲染器应释放当前帧继续解码后续帧。 */
    FAILED,
}

/**
 * 接收 FFmpeg 视频软解帧并交由 OpenGL ES 2 YUV 管线渲染的外部帧槽接口。
 */
internal interface FfmpegVideoFrameSink {
    /**
     * 将指定原生解码器句柄当前待显示的视频帧上传并提交至渲染表面。
     *
     * @param nativeDecoderHandle 持有待渲染视频帧的 FFmpeg 视频解码器原生句柄。
     * @return 本次渲染尝试的结果状态，明确区分已呈现、暂未就绪与失败。
     */
    fun renderSoftwareFrame(nativeDecoderHandle: Long): SoftwareFrameRenderResult
}

/**
 * 基于 FFmpeg `libavcodec` 的 Media3 视频软解渲染器。
 *
 * 支持去块滤波级别与跳帧策略透传；注入 [frameSink] 时优先通过 OpenGL ES 2 YUV 三平面纹理
 * （8-bit / 10-bit）完成 GPU 色彩转换与 HDR 色调映射，未注入时自动回退至 `ANativeWindow` 软解路径。
 *
 * @param eventHandler 派发解码器初始化、视频尺寸与首帧渲染事件的处理器。
 * @param eventListener 接收解码器初始化、尺寸变化与首帧上屏回调的监听器。
 * @param config 解码线程数、去块、跳帧与 HDR 色调映射配置。
 * @param frameSink 可选的 OpenGL ES 2 YUV 软解帧槽；为空时回退直接渲染至 `Surface`。
 * @param audioDelayOffsetUsProvider 提供音画同步偏移量（微秒）的回调，用于调整视频释放时机。
 * @param decoderRouter 可选的统一视频解码路由器，用于感知插件首选/临时覆盖精确让位。
 * @param hardwareSupportsVideoFormat 判定真实芯片硬件解码器是否支持该格式的回调。
 * @param fallbackSystemSupportsVideoFormat 判定系统软件兜底是否支持该格式的回调。
 */
@OptIn(UnstableApi::class)
@Suppress("LongParameterList") // 透传配置、帧槽与可选统一视频路由协作者。
internal class FfmpegVideoRenderer(
    private val eventHandler: Handler?,
    private val eventListener: VideoRendererEventListener?,
    private val config: FfmpegVideoConfig,
    private val frameSink: FfmpegVideoFrameSink? = null,
    private val audioDelayOffsetUsProvider: () -> Long = { 0L },
    private val decoderRouter: DecoderRouter? = null,
    private val hardwareSupportsVideoFormat: (Format) -> Boolean = { false },
    private val fallbackSystemSupportsVideoFormat: (Format) -> Boolean = { false },
) : BaseRenderer(C.TRACK_TYPE_VIDEO) {
    private val inputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    private val frameMeta = LongArray(META_FIELD_COUNT)
    private val counters = DecoderCounters()
    private var currentFormat: Format? = null
    private var nativeHandle: Long = 0L
    private var outputSurface: Surface? = null
    private var inputStreamEnded = false
    private var outputStreamEnded = false
    private var hasBufferedPacket = false
    private var hasPendingFrame = false
    private var pendingFramePtsUs = C.TIME_UNSET
    private var resetTargetPositionUs = C.TIME_UNSET
    private var renderedFirstFrame = false
    private var reportedWidth = 0
    private var reportedHeight = 0
    private var reportedPixelRatio = 1f

    override fun getName(): String = "JustPlayerFfmpegVideoRenderer"

    override fun supportsFormat(format: Format): Int {
        val mime = format.sampleMimeType
        if (!FfmpegLibrary.isAvailable() || !MimeTypes.isVideo(mime)) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM)
        }
        if (!FfmpegLibrary.supportsVideoMime(mime)) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        val shouldYield =
            decoderRouter?.shouldVideoRendererYield(
                selfBackend = DecoderBackendId.BuiltinFfmpeg,
                format = format,
                hardwareSupported = hardwareSupportsVideoFormat(format),
                ffmpegSupported = true,
                fallbackSystemSupported = fallbackSystemSupportsVideoFormat(format),
            ) == true
        return if (shouldYield) {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        } else {
            RendererCapabilities.create(C.FORMAT_HANDLED)
        }
    }

    override fun handleMessage(
        messageType: Int,
        message: Any?,
    ) {
        if (messageType == MSG_SET_VIDEO_OUTPUT) {
            val nextSurface = message as? Surface
            if (outputSurface !== nextSurface) {
                outputSurface = nextSurface
                renderedFirstFrame = false
            }
        } else {
            super.handleMessage(messageType, message)
        }
    }

    override fun onEnabled(
        joining: Boolean,
        mayRenderStartOfStream: Boolean,
    ) {
        renderedFirstFrame = false
        eventHandler?.post { eventListener?.onVideoEnabled(counters) }
    }

    override fun onStreamChanged(
        formats: Array<Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
    ) {
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
        val nextFormat = formats.firstOrNull()
        if (nextFormat != null && nextFormat != currentFormat) {
            currentFormat = nextFormat
            openDecoder(nextFormat)
        }
    }

    override fun onPositionReset(
        positionUs: Long,
        joining: Boolean,
        sampleStreamIsResetToKeyFrame: Boolean,
    ) {
        inputStreamEnded = false
        outputStreamEnded = false
        resetTargetPositionUs = positionUs
        renderedFirstFrame = false
        if (sampleStreamIsResetToKeyFrame) {
            hasBufferedPacket = false
            hasPendingFrame = false
            pendingFramePtsUs = C.TIME_UNSET
            if (nativeHandle != 0L) {
                FfmpegLibrary.flushVideoDecoder(nativeHandle)
            }
        } else if (hasPendingFrame && pendingFramePtsUs + SCRUB_PREROLL_TOLERANCE_US < positionUs) {
            if (nativeHandle != 0L) {
                FfmpegLibrary.dropVideoFrame(nativeHandle)
            }
            hasPendingFrame = false
            pendingFramePtsUs = C.TIME_UNSET
        }
    }

    override fun onDisabled() {
        currentFormat = null
        releaseDecoder()
        eventHandler?.post { eventListener?.onVideoDisabled(counters) }
    }

    override fun isReady(): Boolean = renderedFirstFrame || hasPendingFrame || (nativeHandle != 0L && isSourceReady)

    override fun isEnded(): Boolean = outputStreamEnded

    override fun render(
        positionUs: Long,
        elapsedRealtimeUs: Long,
    ) {
        if (outputStreamEnded) return
        if (currentFormat == null) {
            val holder = formatHolder
            holder.clear()
            if (readSource(holder, inputBuffer, SampleStream.FLAG_REQUIRE_FORMAT) == C.RESULT_FORMAT_READ) {
                val format = holder.format ?: return
                currentFormat = format
                openDecoder(format)
            } else {
                return
            }
        }
        if (nativeHandle == 0L) return

        val effectivePositionUs = positionUs + audioDelayOffsetUsProvider()
        var steps = 0
        while (steps++ < MAX_PACKETS_PER_RENDER_LOOP && !outputStreamEnded && nativeHandle != 0L) {
            if (!hasPendingFrame) {
                drainOrFeed()
            }
            if (!hasPendingFrame) break
            if (!processPendingFrame(effectivePositionUs)) break
        }
    }

    private fun drainOrFeed() {
        val initialHandle = nativeHandle
        if (initialHandle == 0L) return
        when (FfmpegLibrary.receiveVideoFrame(initialHandle, frameMeta)) {
            FRAME_READY_STATUS -> {
                onFrameReceived()
                return
            }

            FRAME_EOF_STATUS -> {
                outputStreamEnded = true
                return
            }
        }
        if (!inputStreamEnded) {
            feedOnePacket()
            val currentHandle = nativeHandle
            if (currentHandle == 0L) return
            when (FfmpegLibrary.receiveVideoFrame(currentHandle, frameMeta)) {
                FRAME_READY_STATUS -> onFrameReceived()
                FRAME_EOF_STATUS -> outputStreamEnded = true
            }
        }
    }

    private fun feedOnePacket() {
        if (!hasBufferedPacket) {
            val holder = formatHolder
            holder.clear()
            inputBuffer.clear()
            when (readSource(holder, inputBuffer, 0)) {
                C.RESULT_FORMAT_READ -> {
                    holder.format?.let { format ->
                        if (format != currentFormat || nativeHandle == 0L) {
                            currentFormat = format
                            openDecoder(format)
                        }
                    }
                    return
                }

                C.RESULT_BUFFER_READ -> {
                    if (inputBuffer.isEndOfStream) {
                        inputStreamEnded = true
                        val handle = nativeHandle
                        if (handle != 0L) {
                            FfmpegLibrary.sendVideoPacket(handle, null, 0, C.TIME_UNSET, true)
                        }
                        return
                    }
                    inputBuffer.flip()
                    hasBufferedPacket = true
                }

                else -> {
                    return
                }
            }
        }
        val handle = nativeHandle
        if (handle == 0L) return
        val data = inputBuffer.data
        val size = data?.limit() ?: 0
        val sendResult = FfmpegLibrary.sendVideoPacket(handle, data, size, inputBuffer.timeUs, false)
        if (sendResult != EAGAIN_STATUS) {
            hasBufferedPacket = false
        }
    }

    private fun onFrameReceived() {
        hasPendingFrame = true
        pendingFramePtsUs = frameMeta[0]
        val width = frameMeta[1].toInt()
        val height = frameMeta[2].toInt()
        val sarNum = frameMeta[3].toInt().coerceAtLeast(1)
        val sarDen = frameMeta[4].toInt().coerceAtLeast(1)
        val pixelRatio = sarNum.toFloat() / sarDen.toFloat()
        val hasValidSize = width > 0 && height > 0
        val changed = width != reportedWidth || height != reportedHeight || pixelRatio != reportedPixelRatio
        if (hasValidSize && changed) {
            reportedWidth = width
            reportedHeight = height
            reportedPixelRatio = pixelRatio
            val size = VideoSize(width, height, pixelRatio)
            eventHandler?.post { eventListener?.onVideoSizeChanged(size) }
        }
    }

    private fun processPendingFrame(effectivePositionUs: Long): Boolean {
        val handle = nativeHandle
        if (handle == 0L) return false
        val isPrerollFrame =
            !renderedFirstFrame &&
                resetTargetPositionUs != C.TIME_UNSET &&
                pendingFramePtsUs != C.TIME_UNSET &&
                pendingFramePtsUs + SCRUB_PREROLL_TOLERANCE_US < resetTargetPositionUs
        val earlyUs = pendingFramePtsUs - effectivePositionUs
        val waitingForClock = !isPrerollFrame && renderedFirstFrame && (state != STATE_STARTED || earlyUs > EARLY_RENDER_THRESHOLD_US)
        if (waitingForClock) return false

        val isLateDrop = renderedFirstFrame && earlyUs < LATE_DROP_THRESHOLD_US
        if (isPrerollFrame || isLateDrop) {
            FfmpegLibrary.dropVideoFrame(handle)
            hasPendingFrame = false
            if (isLateDrop) counters.droppedBufferCount++
            return true
        }
        val sink = frameSink
        val surface = outputSurface
        return if (sink != null) {
            handleSoftwareSinkResult(
                handle = handle,
                result = sink.renderSoftwareFrame(handle),
                renderOutput = surface ?: sink,
            )
        } else {
            renderPendingFrameToDirectSurface(handle, surface)
        }
    }

    private fun renderPendingFrameToDirectSurface(
        handle: Long,
        surface: Surface?,
    ): Boolean {
        if (surface == null || !surface.isValid) {
            if (!renderedFirstFrame) return false
            FfmpegLibrary.dropVideoFrame(handle)
            hasPendingFrame = false
            return true
        }
        val ok = FfmpegLibrary.renderVideoFrameToSurface(handle, surface, config.toneMapHdrToSdr)
        hasPendingFrame = false
        if (ok) {
            notifyFrameRendered(surface)
        }
        return true
    }

    /**
     * 根据软解帧槽返回的结果更新待呈现帧状态并在帧已消费时由播放线程统一释放原生帧。
     *
     * @param handle 当前视频解码器原生句柄。
     * @param result 帧槽本次尝试渲染的结果状态。
     * @param renderOutput 用于首帧回调的输出对象标识。
     * @param dropFrame 释放当前待呈现原生帧的回调，默认调用 [FfmpegLibrary.dropVideoFrame]。
     * @return 当前帧已被消费且可继续解码下一帧时返回真；输出暂未就绪需保留重试时返回假。
     */
    internal fun handleSoftwareSinkResult(
        handle: Long,
        result: SoftwareFrameRenderResult,
        renderOutput: Any,
        dropFrame: (Long) -> Unit = FfmpegLibrary::dropVideoFrame,
    ): Boolean =
        when (result) {
            SoftwareFrameRenderResult.RENDERED -> {
                dropFrame(handle)
                hasPendingFrame = false
                notifyFrameRendered(renderOutput)
                true
            }

            SoftwareFrameRenderResult.NOT_READY -> false

            SoftwareFrameRenderResult.FAILED -> {
                dropFrame(handle)
                hasPendingFrame = false
                true
            }
        }

    private fun notifyFrameRendered(renderOutput: Any) {
        counters.renderedOutputBufferCount++
        if (!renderedFirstFrame) {
            renderedFirstFrame = true
            resetTargetPositionUs = C.TIME_UNSET
            val handler = eventHandler
            val listener = eventListener
            if (handler != null && listener != null) {
                val renderTimeMs = SystemClock.elapsedRealtime()
                handler.post { listener.onRenderedFirstFrame(renderOutput, renderTimeMs) }
            }
        }
    }

    private fun openDecoder(format: Format) {
        releaseDecoder()
        val codecName =
            FfmpegLibrary.videoCodecName(format.sampleMimeType)
                ?: throw ExoPlaybackException.createForRenderer(
                    FfmpegDecoderException("不支持的视频软解格式：${format.sampleMimeType}"),
                    name,
                    index,
                    format,
                    C.FORMAT_UNSUPPORTED_SUBTYPE,
                    false,
                    ExoPlaybackException.TYPE_RENDERER,
                )
        val extraData = mergeVideoExtraData(format.initializationData)
        val skipLoop = mapDeblockingToAvDiscard(config.deblockingMode)
        val skipFrame = if (config.frameSkipEnabled) 1 else -1
        val skipIdct = if (config.frameSkipEnabled) 1 else -1
        val width = max(0, format.width)
        val height = max(0, format.height)
        val startTimestampMs = SystemClock.elapsedRealtime()
        val handle =
            FfmpegLibrary.initVideoDecoder(
                codecName = codecName,
                width = width,
                height = height,
                threadCount = config.threadCount,
                skipLoopFilter = skipLoop,
                skipFrame = skipFrame,
                skipIdct = skipIdct,
                extraData = extraData,
            )
        if (handle == 0L) {
            throw ExoPlaybackException.createForRenderer(
                FfmpegDecoderException("初始化 FFmpeg 视频解码器失败：$codecName"),
                name,
                index,
                format,
                C.FORMAT_HANDLED,
                false,
                ExoPlaybackException.TYPE_RENDERER,
            )
        }
        val initializedTimestampMs = SystemClock.elapsedRealtime()
        val elapsedMs = (initializedTimestampMs - startTimestampMs).coerceAtLeast(0L)
        nativeHandle = handle
        hasBufferedPacket = false
        hasPendingFrame = false
        resetTargetPositionUs = C.TIME_UNSET
        inputStreamEnded = false
        outputStreamEnded = false
        renderedFirstFrame = false
        val decoderName = formatVideoDecoderName(codecName)
        eventHandler?.post {
            eventListener?.onVideoDecoderInitialized(decoderName, initializedTimestampMs, elapsedMs)
        }
    }

    private fun releaseDecoder() {
        val handle = nativeHandle
        nativeHandle = 0L
        hasBufferedPacket = false
        hasPendingFrame = false
        resetTargetPositionUs = C.TIME_UNSET
        if (handle != 0L) {
            FfmpegLibrary.releaseVideoDecoder(handle)
        }
    }

    /** 辅助构造解码器名称、拼接视频初始化配置数据并转换去块滤波策略。 */
    internal companion object {
        /**
         * 构造面向日志与控制面板展示的规范化 FFmpeg 视频解码器名称。
         *
         * @param codecName FFmpeg 视频解码器标识（如 `libdav1d`、`hevc`、`h264`）。
         * @return 统一格式的展示名称 `FFmpeg (<codecName>)`。
         */
        internal fun formatVideoDecoderName(codecName: String): String = "FFmpeg ($codecName)"

        internal fun mergeVideoExtraData(initializationData: List<ByteArray>): ByteArray? {
            if (initializationData.isEmpty()) return null
            if (initializationData.size == 1) return initializationData.first()
            return ByteArrayOutputStream().apply { initializationData.forEach(::write) }.toByteArray()
        }

        internal fun mapDeblockingToAvDiscard(mode: DeblockingMode): Int =
            when (mode) {
                DeblockingMode.AUTO -> -1
                DeblockingMode.DISABLED -> 0
                DeblockingMode.LOW -> 1
                DeblockingMode.MEDIUM -> 2
                DeblockingMode.FULL -> AVDISCARD_ALL_VALUE
            }
    }
}
