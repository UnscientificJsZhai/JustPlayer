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
 * 基于 FFmpeg `libavcodec` 与 `libswscale` 的 Media3 视频软解渲染器。
 *
 * 支持去块滤波级别与跳帧策略透传、10-bit HDR10 → SDR 软解色调映射，
 * 并与 ExoPlayer 媒体时钟同步将解码帧直接渲染至目标 `Surface`。
 *
 * @param eventHandler 派发视频尺寸与首帧渲染事件的处理器。
 * @param eventListener 接收视频尺寸变化和首帧上屏回调的监听器。
 * @param config 解码线程数、去块、跳帧与 HDR 色调映射配置。
 * @param audioDelayOffsetUsProvider 提供音画同步偏移量（微秒）的回调，用于调整视频释放时机。
 */
@OptIn(UnstableApi::class)
internal class FfmpegVideoRenderer(
    private val eventHandler: Handler?,
    private val eventListener: VideoRendererEventListener?,
    private val config: FfmpegVideoConfig,
    private val audioDelayOffsetUsProvider: () -> Long = { 0L },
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
        return if (FfmpegLibrary.supportsVideoMime(mime)) {
            RendererCapabilities.create(C.FORMAT_HANDLED)
        } else {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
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
        val surface = outputSurface
        val isPrerollFrame =
            !renderedFirstFrame &&
                resetTargetPositionUs != C.TIME_UNSET &&
                pendingFramePtsUs != C.TIME_UNSET &&
                pendingFramePtsUs + SCRUB_PREROLL_TOLERANCE_US < resetTargetPositionUs
        val earlyUs = pendingFramePtsUs - effectivePositionUs
        val waitingForClock = !isPrerollFrame && renderedFirstFrame && (state != STATE_STARTED || earlyUs > EARLY_RENDER_THRESHOLD_US)
        if (waitingForClock) return false
        val shouldDrop = isPrerollFrame || (renderedFirstFrame && earlyUs < LATE_DROP_THRESHOLD_US) || surface == null || !surface.isValid
        if (shouldDrop) {
            FfmpegLibrary.dropVideoFrame(handle)
            hasPendingFrame = false
            if (renderedFirstFrame && earlyUs < LATE_DROP_THRESHOLD_US) counters.droppedBufferCount++
            return true
        }
        val ok = FfmpegLibrary.renderVideoFrameToSurface(handle, surface, config.toneMapHdrToSdr)
        hasPendingFrame = false
        if (ok) {
            counters.renderedOutputBufferCount++
            if (!renderedFirstFrame) {
                renderedFirstFrame = true
                resetTargetPositionUs = C.TIME_UNSET
                val renderTimeMs = SystemClock.elapsedRealtime()
                eventHandler?.post { eventListener?.onRenderedFirstFrame(surface, renderTimeMs) }
            }
        }
        return true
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
        nativeHandle = handle
        hasBufferedPacket = false
        hasPendingFrame = false
        resetTargetPositionUs = C.TIME_UNSET
        inputStreamEnded = false
        outputStreamEnded = false
        renderedFirstFrame = false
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

    /** 辅助拼接视频初始化配置数据并转换去块滤波策略。 */
    internal companion object {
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
