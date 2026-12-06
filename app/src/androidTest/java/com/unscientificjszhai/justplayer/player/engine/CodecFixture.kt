package com.unscientificjszhai.justplayer.player.engine

import android.media.MediaCodec
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * 复制合成媒体夹具的编码样本，使封装器能在编解码器释放后写入数据。
 *
 * @param index 当前已取出的编码器输出位置。
 * @param info 输出缓冲区的字节范围、时间戳和标志。
 * @return 独立的样本数据与元数据，空包和编解码器配置包返回空。
 */
internal fun MediaCodec.copyFixtureSample(index: Int, info: MediaCodec.BufferInfo): Pair<ByteArray, MediaCodec.BufferInfo>? {
    val buffer = checkNotNull(getOutputBuffer(index))
    if (info.size <= 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return null
    val bytes = ByteArray(info.size)
    buffer.position(info.offset)
    buffer.limit(info.offset + info.size)
    buffer.get(bytes)
    return bytes to MediaCodec.BufferInfo().apply { set(0, bytes.size, info.presentationTimeUs, info.flags) }
}

/**
 * 向合成媒体夹具的编码器写入一批 440 Hz 正弦音频样本。
 *
 * @param index 当前已取出的编码器输入位置。
 * @param sampleRate 每秒采样数。
 * @param start 首个样本在完整音轨中的序号。
 * @param count 本次写入的样本数。
 */
internal fun MediaCodec.queueFixtureTone(index: Int, sampleRate: Int, start: Int, count: Int) {
    val buffer = checkNotNull(getInputBuffer(index))
    buffer.clear()
    buffer.order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until count) {
        val timeSeconds = (start + i).toDouble() / sampleRate
        val sample = (sin(2.0 * PI * 440.0 * timeSeconds) * 12_000.0).toInt().toShort()
        buffer.putShort(sample)
    }
    queueInputBuffer(index, 0, count * Short.SIZE_BYTES, start * 1_000_000L / sampleRate, 0)
}
