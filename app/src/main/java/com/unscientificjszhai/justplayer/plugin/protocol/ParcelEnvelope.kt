package com.unscientificjszhai.justplayer.plugin.protocol

import android.os.Parcel
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 为跨进程 `Parcelable` 提供带版本号与长度前缀的前向兼容信封读写工具。
 *
 * 写入时先占位 4 字节负载总长度，写入完毕后回填；读取时无论新版在末尾追加多少可选字段，
 * 均可按信封总长度精确跳过未知尾字节，同时对负长度或越界畸形输入立即拒绝。
 */
internal object ParcelEnvelope {
    private const val MAX_ENVELOPE_BYTES = 256 * 1024

    /**
     * 将带字段版本号的负载写入 [parcel] 并自动回填信封长度。
     *
     * @param parcel 目标序列化容器。
     * @param wireVersion 当前结构体的线缆格式版本号。
     * @param writer 负责写入字段内容的回调。
     */
    inline fun write(
        parcel: Parcel,
        wireVersion: Int,
        writer: (Parcel) -> Unit,
    ) {
        parcel.writeInt(wireVersion)
        val sizePosition = parcel.dataPosition()
        parcel.writeInt(0)
        val payloadStart = parcel.dataPosition()
        writer(parcel)
        val payloadEnd = parcel.dataPosition()
        val payloadSize = payloadEnd - payloadStart
        parcel.setDataPosition(sizePosition)
        parcel.writeInt(payloadSize)
        parcel.setDataPosition(payloadEnd)
    }

    /**
     * 从 [parcel] 读取带长度前缀的信封负载，并在回调结束后自动快进到信封末尾跳过未知可选尾字段。
     *
     * @param T 反序列化结果类型。
     * @param parcel 源序列化容器。
     * @param reader 接收 `(wireVersion, endPosition)` 并读取已知字段的回调。
     * @return 反序列化后的对象实例。
     */
    inline fun <T> read(
        parcel: Parcel,
        reader: (wireVersion: Int, endPosition: Int) -> T,
    ): T {
        val wireVersion = parcel.readInt()
        require(wireVersion >= 1) { "非法 Parcel 信封版本：$wireVersion" }
        val payloadSize = parcel.readInt()
        require(payloadSize in 1..MAX_ENVELOPE_BYTES) { "非法 Parcel 信封长度：$payloadSize" }
        val payloadStart = parcel.dataPosition()
        val endPositionLong = payloadStart.toLong() + payloadSize.toLong()
        require(endPositionLong <= parcel.dataSize().toLong()) {
            "Parcel 信封长度越界（end=$endPositionLong, dataSize=${parcel.dataSize()}）"
        }
        val endPosition = endPositionLong.toInt()
        val value = reader(wireVersion, endPosition)
        require(parcel.dataPosition() <= endPosition) { "字段超出 Parcel 信封，拒绝读取后续参数" }
        parcel.setDataPosition(endPosition)
        return value
    }

    /**
     * 读取有界字符串并截断或拒绝超长文本，防止畸形跨进程包耗尽内存。
     *
     * @param parcel 源序列化容器。
     * @param maxLength 允许的最大字符数。
     * @return 读取到的有界字符串；原值为空时返回空字符串。
     */
    fun readBoundedString(
        parcel: Parcel,
        maxLength: Int = DecoderPluginContract.MAX_BOUNDED_STRING_LENGTH,
    ): String {
        val raw = parcel.readString().orEmpty()
        require(raw.length <= maxLength) { "跨进程字符串字段超长（len=${raw.length}, max=$maxLength）" }
        return raw
    }

    /**
     * 读取可空的有界字节数组，校验长度不超过指定上限。
     *
     * @param parcel 源序列化容器。
     * @param maxBytes 允许的最大字节长度。
     * @return 字节数组或空。
     */
    fun readBoundedByteArray(
        parcel: Parcel,
        maxBytes: Int,
    ): ByteArray? {
        val len = parcel.readInt()
        if (len == -1) return null
        require(len in 0..maxBytes) { "跨进程字节数组超限（len=$len, max=$maxBytes）" }
        val bytes = ByteArray(len)
        if (len > 0) parcel.readByteArray(bytes)
        return bytes
    }

    /**
     * 写入可空的字节数组（长度前缀 `-1` 表示 null）。
     *
     * @param parcel 目标序列化容器。
     * @param bytes 待写入字节数组，可为空。
     */
    fun writeNullableByteArray(
        parcel: Parcel,
        bytes: ByteArray?,
    ) {
        if (bytes == null) {
            parcel.writeInt(-1)
        } else {
            parcel.writeInt(bytes.size)
            if (bytes.isNotEmpty()) parcel.writeByteArray(bytes)
        }
    }
}

/**
 * 当初始化数据总字节超过内联上限（`> 8 KiB`）并改走输入共享内存槽传递时，
 * 负责以长度前缀封包保留多段初始化数据（如多段 CSD / Vorbis 头）边界的公共编解码器。
 *
 * 线缆布局（小端序）：`[segmentCount: Int32][len0: Int32][bytes0...][len1: Int32][bytes1...]...`
 */
object InitDataSegmentCodec {
    private const val INT32_BYTES = 4

    /**
     * 将分段初始化数据编码为保留各段边界的单个字节数组。
     *
     * @param segments 初始化数据分段列表，段数不得超过 [DecoderPluginContract.MAX_INIT_DATA_SEGMENTS]。
     * @return 带小端序段计数与逐段长度前缀的字节数组。
     */
    fun encode(segments: List<ByteArray>): ByteArray {
        require(segments.size <= DecoderPluginContract.MAX_INIT_DATA_SEGMENTS) {
            "初始化数据分段数量超限（count=${segments.size}）"
        }
        var totalLong = INT32_BYTES.toLong()
        for (seg in segments) {
            totalLong += INT32_BYTES.toLong() + seg.size.toLong()
            require(totalLong <= Int.MAX_VALUE.toLong()) { "共享初始化数据编码总长度溢出" }
        }
        val out = ByteArray(totalLong.toInt())
        val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(segments.size)
        for (seg in segments) {
            buf.putInt(seg.size)
            if (seg.isNotEmpty()) buf.put(seg)
        }
        return out
    }

    /**
     * 从共享内存只读视图的指定区间解码分段初始化数据，严格执行 64 位无溢出与尾部完整消费校验。
     *
     * @param buffer 共享内存只读 [ByteBuffer]。
     * @param offsetBytes 槽位内起始绝对字节偏移。
     * @param lengthBytes 经宿主边界校验后的有效负载总长度。
     * @return 解码还原的分段列表；格式畸形、截断、超段数或存在多余尾字节时返回空。
     */
    fun decode(
        buffer: ByteBuffer,
        offsetBytes: Int,
        lengthBytes: Int,
    ): List<ByteArray>? {
        if (!BufferDescriptorValidator.isValidSlice(offsetBytes, lengthBytes, buffer.capacity())) return null
        if (lengthBytes < INT32_BYTES) return null
        val slice = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val endLong = offsetBytes.toLong() + lengthBytes.toLong()
        var posLong = offsetBytes.toLong()
        slice.position(offsetBytes)
        val segmentCount = slice.int
        posLong += INT32_BYTES.toLong()
        if (segmentCount !in 0..DecoderPluginContract.MAX_INIT_DATA_SEGMENTS) return null
        val result = ArrayList<ByteArray>(segmentCount)
        repeat(segmentCount) {
            if (posLong + INT32_BYTES.toLong() > endLong) return null
            val segLen = slice.int
            posLong += INT32_BYTES.toLong()
            if (segLen < 0 || posLong + segLen.toLong() > endLong) return null
            val seg = ByteArray(segLen)
            if (segLen > 0) slice.get(seg)
            posLong += segLen.toLong()
            result += seg
        }
        return if (posLong == endLong) result else null
    }

    /**
     * 从内存字节数组解码分段初始化数据（便捷重载，用于测试与进程内校验）。
     *
     * @param bytes 编码后的完整字节数组。
     * @return 解码还原的分段列表；非法输入返回空。
     */
    fun decode(bytes: ByteArray): List<ByteArray>? = decode(ByteBuffer.wrap(bytes), 0, bytes.size)
}
