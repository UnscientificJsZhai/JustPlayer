package com.unscientificjszhai.justplayer.player.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer

/**
 * 在设备运行时按需合成并缓存轻量 H.264/AAC MP4 测试样片，避免向仓库提交二进制样片文件。
 *
 * 每个样片在单次测试进程中仅编码一次并缓存于测试缓存目录，后续调用直接复制到目标路径。
 */
internal object TestMediaAssets {
    /**
     * 320×192、30fps CFR、8 秒带 440Hz AAC 音轨的彩色分段样片：
     * 第 0..29 帧为亮红，第 30 帧（1000ms）为亮绿关键帧，其后为亮青蓝。
     * 上方八个亮度块由左至右按低位到高位标记帧号，供逐帧和熄屏恢复测试从截图读取。
     */
    const val CYAN_CFR30_12S = "colored_cfr30_8s.mp4"

    /** 640×384、30fps、3 秒外围纯红、中央 `[1/4, 3/4)` 区域纯白的测试样片，用于验证高分辨率缩放到小视口不裁切偏角。 */
    const val CENTER_WHITE_ON_RED_720P = "center_white_on_red_640x384.mp4"

    private const val COLORED_WIDTH = 320
    private const val COLORED_HEIGHT = 192
    private const val PATTERN_WIDTH = 640
    private const val PATTERN_HEIGHT = 384
    private const val FPS = 30
    private const val COLORED_DURATION_SECONDS = 8
    private const val COLORED_FRAME_COUNT = FPS * COLORED_DURATION_SECONDS
    private const val PATTERN_FRAME_COUNT = 90
    private const val SAMPLE_RATE = 44_100
    private const val SYNC_GREEN_FRAME_INDEX = 30

    private val lock = Any()

    // 修改帧图案或编码参数时递增版本，避免沿用历史母片。
    private const val MASTER_PREFIX = "synthetic-master-v3"

    /**
     * 将指定样片复制到目标目录并返回文件对象；若进程内尚未生成该样片，则先在缓存目录动态合成。
     *
     * @param assetName 样片标识（如 [CYAN_CFR30_12S] 或 [CENTER_WHITE_ON_RED_720P]）。
     * @param cacheDir 可写入的目标目录（通常为测试缓存目录）。
     * @param targetName 目标文件名，默认与样片标识相同。
     * @return 已写入完成的目标 MP4 文件。
     */
    fun copyTo(
        assetName: String,
        cacheDir: File,
        targetName: String = assetName,
    ): File {
        val master = ensureSynthesized(assetName, cacheDir)
        val outFile = File(cacheDir, targetName)
        if (outFile.canonicalPath != master.canonicalPath) {
            outFile.delete()
            master.copyTo(outFile, overwrite = true)
        }
        return outFile
    }

    private fun ensureSynthesized(
        assetName: String,
        cacheDir: File,
    ): File =
        synchronized(lock) {
            val master = File(cacheDir, "$MASTER_PREFIX-$assetName")
            if (master.isFile && master.length() > 0L) {
                return master
            }
            val tmp = File(cacheDir, "synthetic-tmp-$assetName").apply { delete() }
            try {
                when (assetName) {
                    CYAN_CFR30_12S -> synthesizeColoredAudioVideo(tmp)
                    CENTER_WHITE_ON_RED_720P -> synthesizeCenterWhiteOnRed(tmp)
                    else -> error("未知测试样片标识: $assetName")
                }
                if (master.exists()) master.delete()
                check(tmp.renameTo(master)) { "无法移动合成样片到缓存路径: ${master.absolutePath}" }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            master
        }

    /**
     * 保存单个编码后的媒体样本数据包与时间戳元数据。
     *
     * @property data 编码后的负载字节。
     * @property info 样本时间戳与关键帧标志信息。
     */
    private class EncodedSample(
        val data: ByteArray,
        val info: MediaCodec.BufferInfo,
    )

    /**
     * 持有一条已完成编码轨道的媒体格式与样本列表。
     *
     * @property format 编码器输出的最终媒体格式。
     * @property samples 按输出顺序收集的数据包列表。
     */
    private class EncodedTrack(
        val format: MediaFormat,
        val samples: List<EncodedSample>,
    )

    /**
     * 描述单个 YUV 平面或区域的宽高尺寸。
     *
     * @property width 宽度（像素）。
     * @property height 高度（像素）。
     */
    private data class PixelDimensions(
        val width: Int,
        val height: Int,
    )

    /**
     * 描述测试视频平面上的内外双色矩形填充参数。
     *
     * @property left 内部矩形左边界像素坐标（含）。
     * @property right 内部矩形右边界像素坐标（不含）。
     * @property top 内部矩形上边界像素坐标（含）。
     * @property bottom 内部矩形下边界像素坐标（不含）。
     * @property outerValue 外部区域填充值。
     * @property innerValue 内部矩形填充值。
     */
    private data class PatternRect(
        val left: Int,
        val right: Int,
        val top: Int,
        val bottom: Int,
        val outerValue: Int,
        val innerValue: Int,
    )

    private fun synthesizeColoredAudioVideo(output: File) {
        val video =
            encodeAvcVideo(
                width = COLORED_WIDTH,
                height = COLORED_HEIGHT,
                bitRate = 600_000,
                frameCount = COLORED_FRAME_COUNT,
            ) { codec, inIndex, frameIndex ->
                val color = frameYuvColor(frameIndex)
                if (frameIndex == SYNC_GREEN_FRAME_INDEX) {
                    codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                }
                val size = fillNumberedYuvInput(codec, inIndex, frameIndex, color)
                codec.queueInputBuffer(inIndex, 0, size, frameIndex * 1_000_000L / FPS, 0)
            }
        val audio = encodeAacTone()
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val videoTrack = muxer.addTrack(video.format)
            val audioTrack = muxer.addTrack(audio.format)
            muxer.start()
            writeInterleavedTracks(muxer, videoTrack, video.samples, audioTrack, audio.samples)
            muxer.stop()
        } finally {
            muxer.release()
        }
    }

    private fun synthesizeCenterWhiteOnRed(output: File) {
        val video =
            encodeAvcVideo(
                width = PATTERN_WIDTH,
                height = PATTERN_HEIGHT,
                bitRate = 1_200_000,
                frameCount = PATTERN_FRAME_COUNT,
            ) { codec, inIndex, frameIndex ->
                val size = fillCenterWhiteOnRedInput(codec, inIndex, PATTERN_WIDTH, PATTERN_HEIGHT)
                codec.queueInputBuffer(inIndex, 0, size, frameIndex * 1_000_000L / FPS, 0)
            }
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val videoTrack = muxer.addTrack(video.format)
            muxer.start()
            video.samples.forEach { sample ->
                muxer.writeSampleData(videoTrack, ByteBuffer.wrap(sample.data), sample.info)
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
    }

    private fun frameYuvColor(frameIndex: Int): Triple<Int, Int, Int> =
        when {
            frameIndex < SYNC_GREEN_FRAME_INDEX -> Triple(76, 85, 255) // 亮红
            frameIndex == SYNC_GREEN_FRAME_INDEX -> Triple(150, 44, 21) // 亮绿（第 30 帧关键帧）
            else -> Triple(110, 215, 40) // 亮青蓝
        }

    private fun encodeAvcVideo(
        width: Int,
        height: Int,
        bitRate: Int,
        frameCount: Int,
        queueFrame: (MediaCodec, Int, Int) -> Unit,
    ): EncodedTrack {
        val format =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val samples = mutableListOf<EncodedSample>()
        var outputFormat: MediaFormat? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var frameIndex = 0
            var inputDone = false
            var outputDone = false
            val deadline = SystemClock.elapsedRealtime() + 30_000L
            while (!outputDone) {
                check(SystemClock.elapsedRealtime() < deadline) {
                    "AVC 编码超时，输入位置 $frameIndex，已输出 ${samples.size}，输入 EOS=$inputDone，输出 EOS=$outputDone"
                }
                val inIndex = if (inputDone) -1 else codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    if (frameIndex >= frameCount) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        queueFrame(codec, inIndex, frameIndex)
                        frameIndex++
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outputFormat = codec.outputFormat
                } else if (outIndex >= 0) {
                    codec
                        .copyFixtureSample(outIndex, info)
                        ?.let { (bytes, sampleInfo) -> samples += EncodedSample(bytes, sampleInfo) }
                    codec.releaseOutputBuffer(outIndex, false)
                    outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                }
            }
        } finally {
            codec.stop()
            codec.release()
        }
        return EncodedTrack(checkNotNull(outputFormat), samples)
    }

    private fun encodeAacTone(): EncodedTrack {
        val format =
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val samples = mutableListOf<EncodedSample>()
        var outputFormat: MediaFormat? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            val totalSamples = SAMPLE_RATE * COLORED_DURATION_SECONDS
            var sampleCursor = 0
            var inputDone = false
            var outputDone = false
            val deadline = SystemClock.elapsedRealtime() + 30_000L
            while (!outputDone) {
                check(SystemClock.elapsedRealtime() < deadline) {
                    "AAC 编码超时，输入位置 $sampleCursor，已输出 ${samples.size}，输入 EOS=$inputDone，输出 EOS=$outputDone"
                }
                val inIndex = if (inputDone) -1 else codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    if (sampleCursor >= totalSamples) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val count = minOf(1024, totalSamples - sampleCursor)
                        codec.queueFixtureTone(inIndex, SAMPLE_RATE, sampleCursor, count)
                        sampleCursor += count
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outputFormat = codec.outputFormat
                } else if (outIndex >= 0) {
                    codec
                        .copyFixtureSample(outIndex, info)
                        ?.let { (bytes, sampleInfo) -> samples += EncodedSample(bytes, sampleInfo) }
                    codec.releaseOutputBuffer(outIndex, false)
                    outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                }
            }
        } finally {
            codec.stop()
            codec.release()
        }
        return EncodedTrack(checkNotNull(outputFormat), samples)
    }

    private fun writeInterleavedTracks(
        muxer: MediaMuxer,
        videoTrack: Int,
        videoSamples: List<EncodedSample>,
        audioTrack: Int,
        audioSamples: List<EncodedSample>,
    ) {
        var vIdx = 0
        var aIdx = 0
        while (vIdx < videoSamples.size || aIdx < audioSamples.size) {
            val writeVideo =
                when {
                    vIdx >= videoSamples.size -> false
                    aIdx >= audioSamples.size -> true
                    else -> videoSamples[vIdx].info.presentationTimeUs <= audioSamples[aIdx].info.presentationTimeUs
                }
            if (writeVideo) {
                val sample = videoSamples[vIdx++]
                muxer.writeSampleData(videoTrack, ByteBuffer.wrap(sample.data), sample.info)
            } else {
                val sample = audioSamples[aIdx++]
                muxer.writeSampleData(audioTrack, ByteBuffer.wrap(sample.data), sample.info)
            }
        }
    }

    private fun writeFrameNumber(
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        frameIndex: Int,
    ) {
        require(frameIndex in 0..0xFF) { "8 位视觉帧号条码超出上限 255: $frameIndex" }
        for (row in COLORED_HEIGHT / 8 until COLORED_HEIGHT / 4) {
            for (x in 0 until COLORED_WIDTH) {
                val bit = x * 8 / COLORED_WIDTH
                val luma = if (frameIndex and (1 shl bit) == 0) 16 else 235
                buffer.put(row * rowStride + x * pixelStride, luma.toByte())
            }
        }
    }

    private fun fillNumberedYuvInput(
        codec: MediaCodec,
        index: Int,
        frameIndex: Int,
        color: Triple<Int, Int, Int>,
    ): Int {
        val width = COLORED_WIDTH
        val height = COLORED_HEIGHT
        val (yVal, uVal, vVal) = color
        val image = codec.getInputImage(index)
        image?.use { img ->
            val planes = img.planes
            fillPlane(planes[0].buffer, width, height, planes[0].rowStride, planes[0].pixelStride, yVal.toByte())
            writeFrameNumber(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride, frameIndex)
            fillPlane(planes[1].buffer, width / 2, height / 2, planes[1].rowStride, planes[1].pixelStride, uVal.toByte())
            fillPlane(planes[2].buffer, width / 2, height / 2, planes[2].rowStride, planes[2].pixelStride, vVal.toByte())
            return width * height * 3 / 2
        }
        val buf = checkNotNull(codec.getInputBuffer(index))
        buf.clear()
        val (stride, sliceHeight) = inputStrideAndSliceHeight(codec, width, height)
        val yPlaneSize = stride * sliceHeight
        val uvStride = stride / 2
        val uvPlaneSize = uvStride * (sliceHeight / 2)
        fillBufferConstantPlane(buf, 0, stride, PixelDimensions(width, height), yVal.toByte())
        writeFrameNumber(buf, stride, 1, frameIndex)
        fillBufferConstantPlane(buf, yPlaneSize, uvStride, PixelDimensions(width / 2, height / 2), uVal.toByte())
        fillBufferConstantPlane(buf, yPlaneSize + uvPlaneSize, uvStride, PixelDimensions(width / 2, height / 2), vVal.toByte())
        return (yPlaneSize + uvPlaneSize * 2).coerceAtMost(buf.capacity())
    }

    private fun fillCenterWhiteOnRedInput(
        codec: MediaCodec,
        index: Int,
        width: Int,
        height: Int,
    ): Int {
        val whiteLeft = width / 4
        val whiteRight = width * 3 / 4
        val whiteTop = height / 4
        val whiteBottom = height * 3 / 4
        val lumaRect = PatternRect(whiteLeft, whiteRight, whiteTop, whiteBottom, 76, 235)
        val chromaU = PatternRect(whiteLeft / 2, whiteRight / 2, whiteTop / 2, whiteBottom / 2, 85, 128)
        val chromaV = PatternRect(whiteLeft / 2, whiteRight / 2, whiteTop / 2, whiteBottom / 2, 255, 128)
        val image = codec.getInputImage(index)
        image?.use { img ->
            val planes = img.planes
            fillPatternPlane(planes[0].buffer, width, height, planes[0].rowStride, planes[0].pixelStride, lumaRect)
            fillPatternPlane(planes[1].buffer, width / 2, height / 2, planes[1].rowStride, planes[1].pixelStride, chromaU)
            fillPatternPlane(planes[2].buffer, width / 2, height / 2, planes[2].rowStride, planes[2].pixelStride, chromaV)
            return width * height * 3 / 2
        }
        val buf = checkNotNull(codec.getInputBuffer(index))
        buf.clear()
        val (stride, sliceHeight) = inputStrideAndSliceHeight(codec, width, height)
        val yPlaneSize = stride * sliceHeight
        val uvStride = stride / 2
        val uvPlaneSize = uvStride * (sliceHeight / 2)
        fillBufferPatternPlane(buf, 0, stride, PixelDimensions(width, height), lumaRect)
        fillBufferPatternPlane(buf, yPlaneSize, uvStride, PixelDimensions(width / 2, height / 2), chromaU)
        fillBufferPatternPlane(buf, yPlaneSize + uvPlaneSize, uvStride, PixelDimensions(width / 2, height / 2), chromaV)
        return (yPlaneSize + uvPlaneSize * 2).coerceAtMost(buf.capacity())
    }

    private fun inputStrideAndSliceHeight(
        codec: MediaCodec,
        width: Int,
        height: Int,
    ): Pair<Int, Int> {
        val inputFormat = codec.inputFormat
        val stride =
            if (inputFormat.containsKey(MediaFormat.KEY_STRIDE)) {
                inputFormat.getInteger(MediaFormat.KEY_STRIDE).coerceAtLeast(width)
            } else {
                width
            }
        val sliceHeight =
            if (inputFormat.containsKey(MediaFormat.KEY_SLICE_HEIGHT)) {
                inputFormat.getInteger(MediaFormat.KEY_SLICE_HEIGHT).coerceAtLeast(height)
            } else {
                height
            }
        return stride to sliceHeight
    }

    private fun fillPlane(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        value: Byte,
    ) {
        if (pixelStride == 1 && rowStride == width) {
            buffer.position(0)
            buffer.put(ByteArray(width * height) { value })
            return
        }
        for (row in 0 until height) {
            val rowBase = row * rowStride
            for (col in 0 until width) {
                buffer.put(rowBase + col * pixelStride, value)
            }
        }
    }

    private fun fillPatternPlane(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rect: PatternRect,
    ) {
        for (row in 0 until height) {
            val rowBase = row * rowStride
            val inY = row in rect.top until rect.bottom
            for (col in 0 until width) {
                val value = if (inY && col in rect.left until rect.right) rect.innerValue else rect.outerValue
                buffer.put(rowBase + col * pixelStride, value.toByte())
            }
        }
    }

    private fun fillBufferConstantPlane(
        buffer: ByteBuffer,
        offset: Int,
        stride: Int,
        size: PixelDimensions,
        value: Byte,
    ) {
        for (row in 0 until size.height) {
            val rowBase = offset + row * stride
            for (col in 0 until size.width) {
                buffer.put(rowBase + col, value)
            }
        }
    }

    private fun fillBufferPatternPlane(
        buffer: ByteBuffer,
        offset: Int,
        stride: Int,
        size: PixelDimensions,
        rect: PatternRect,
    ) {
        for (row in 0 until size.height) {
            val rowBase = offset + row * stride
            val inY = row in rect.top until rect.bottom
            for (col in 0 until size.width) {
                val value = if (inY && col in rect.left until rect.right) rect.innerValue else rect.outerValue
                buffer.put(rowBase + col, value.toByte())
            }
        }
    }
}
