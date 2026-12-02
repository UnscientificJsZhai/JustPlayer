package com.unscientificjszhai.justplayer.player.engine

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 暂停时解码至目标帧，仅向 Surface 提交目标画面，由解码器处理 B 帧重排。
 *
 * @param surface 接收目标帧的输出表面。
 * @param configureSource 为新建的提取器设置媒体数据源的回调。
 */
internal class PausedFrameRenderer(
    private val surface: Surface,
    private val configureSource: (MediaExtractor) -> Unit,
) : Closeable {
    private val worker = Executors.newSingleThreadExecutor()
    private val dispatcher = worker.asCoroutineDispatcher()
    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private lateinit var format: MediaFormat
    private lateinit var codecName: String

    /** 从提取器视频轨格式解析出的显示宽高（已计入旋转角度），未初始化或不可用时为空。 */
    var decodedVideoSize: Pair<Int, Int>? = null
        private set

    @Volatile private var closed = false

    /**
     * 在专用解码线程上查找并提交指定呈现时间戳的帧。
     *
     * @param targetUs 目标帧的呈现时间戳，单位为微秒。
     * @return 解码器是否成功输出目标帧。
     */
    suspend fun show(targetUs: Long): Boolean =
        withContext(dispatcher) {
            for (attempt in 0..1) {
                if (closed || !surface.isValid) return@withContext false
                try {
                    // Surface 模式的 Codec2 仍可能异步回收上一帧的输出。每次定位使用独立解码器，
                    // 保留已选轨的提取器，且只向同一 Surface 提交目标帧。
                    releaseDecoder()
                    if (extractor == null) initializeSource()
                    val decoder = MediaCodec.createByCodecName(codecName)
                    codec = decoder
                    decoder.configure(format, surface, null, 0)
                    decoder.start()
                    if (decode(targetUs)) return@withContext true
                } catch (failure: Exception) {
                    RedactingLogger.w("FrameStep", "暂停解码失败：" + failure.javaClass.simpleName)
                }
                releaseResources()
            }
            false
        }

    private fun decode(targetUs: Long): Boolean {
        val source = checkNotNull(extractor)
        val decoder = checkNotNull(codec)
        source.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val presented = CountDownLatch(1)
        decoder.setOnFrameRenderedListener({ _, pts, _ -> if (pts == targetUs) presented.countDown() }, Handler(Looper.getMainLooper()))
        var inputEnded = false
        val info = MediaCodec.BufferInfo()
        val until = SystemClock.elapsedRealtime() + 8_000
        while (!closed && SystemClock.elapsedRealtime() < until) {
            if (!inputEnded) {
                val inputIndex = decoder.dequeueInputBuffer(4_000)
                if (inputIndex >= 0) {
                    val buffer = checkNotNull(decoder.getInputBuffer(inputIndex))
                    val size = source.readSampleData(buffer, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        decoder.queueInputBuffer(inputIndex, 0, size, source.sampleTime, 0)
                        source.advance()
                    }
                }
            }
            val output = decoder.dequeueOutputBuffer(info, 4_000)
            if (output < 0) continue
            val match = info.size > 0 && info.presentationTimeUs == targetUs
            decoder.releaseOutputBuffer(output, match && !closed)
            if (match && !closed) return presented.await(2, TimeUnit.SECONDS)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || info.presentationTimeUs > targetUs) return false
        }
        return false
    }

    private fun initializeSource() {
        val source = MediaExtractor()
        extractor = source
        configureSource(source)
        val video =
            (0 until source.trackCount).first {
                source.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") ==
                    true
            }
        source.selectTrack(video)
        format = source.getTrackFormat(video)
        val width = if (format.containsKey(MediaFormat.KEY_WIDTH)) format.getInteger(MediaFormat.KEY_WIDTH) else 0
        val height = if (format.containsKey(MediaFormat.KEY_HEIGHT)) format.getInteger(MediaFormat.KEY_HEIGHT) else 0
        val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
        decodedVideoSize =
            if (width > 0 && height > 0) {
                if (rotation == 90 || rotation == 270) height to width else width to height
            } else {
                null
            }
        val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        codecName =
            codecs.codecInfos
                .firstOrNull { candidate ->
                    !candidate.isEncoder && candidate.isSoftwareOnly && candidate.supportedTypes.any { it.equals(mime, true) } &&
                        candidate.getCapabilitiesForType(mime).isFormatSupported(format)
                }?.name ?: checkNotNull(codecs.findDecoderForFormat(format))
    }

    private fun releaseDecoder() {
        val previous = codec
        codec = null
        previous?.release()
    }

    private fun releaseResources() {
        try {
            releaseDecoder()
        } finally {
            extractor?.release()
            extractor = null
        }
    }

    /** 释放暂停预览占用的解码器、提取器与工作线程。 */
    override fun close() {
        if (closed) return
        closed = true
        worker.execute(::releaseResources)
        dispatcher.close()
    }
}
