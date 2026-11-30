package com.unscientificjszhai.justplayer.player.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 汇总解复用器和 HEVC 码流实际提供的静态 HDR 数值，忽略未声明、截断或全零的数据。 */
internal class HdrStaticMetadata {
    private var masteringPeak: Double? = null
    private var masteringMinimum: Double? = null
    private var maxCll: Int? = null
    private var maxFall: Int? = null

    val known: Boolean get() = masteringPeak != null || maxCll != null || maxFall != null
    val complete: Boolean get() = masteringPeak != null && maxCll != null && maxFall != null

    /**
     * 从 Android 的 CTA-861.3 静态元数据描述符读取母版与内容亮度。
     *
     * @param data 媒体轨格式中的 KEY_HDR_STATIC_INFO，缺少时保持未知。
     */
    fun readAndroid(data: ByteBuffer?) {
        val info = data?.slice()?.order(ByteOrder.LITTLE_ENDIAN) ?: return
        if (info.remaining() < 25 || info.get(0).toInt() != 0) return
        val peak = info.ushort(17)
        if (peak > 0) {
            masteringPeak = peak.toDouble()
            masteringMinimum = info.ushort(19) / 10000.0
        }
        maxCll = info.ushort(21).takeIf { it > 0 }
        maxFall = info.ushort(23).takeIf { it > 0 }
    }

    /**
     * 从一组 Annex B 或以长度为前缀的 HEVC NAL 单元补全内容亮度和母版亮度。
     *
     * @param sample 一个同步样本或解复用器提供的编解码初始化数据。
     */
    fun readHevc(sample: ByteBuffer) {
        val data = sample.slice().order(ByteOrder.BIG_ENDIAN)
        val end = data.limit()
        if (end < 3) return
        for (width in listOf(4, 2, 1, 3)) {
            var offset = 0
            while (end - offset >= width) {
                var length = 0L
                for (n in 0 until width) length = (length shl 8) + data.ubyte(offset + n)
                offset += width
                if (length !in 2L..(end - offset).toLong() || !validNal(data, offset)) break
                offset += length.toInt()
                if (offset == end) {
                    readLengthPrefixed(data, width)
                    return
                }
            }
        }
        var start = startCode(data, 0)
        while (start < end) {
            val from = start + 3
            start = startCode(data, from)
            readNal(data, from, start)
        }
    }

    private fun readLengthPrefixed(
        data: ByteBuffer,
        width: Int,
    ) {
        var offset = 0
        while (offset < data.limit()) {
            var length = 0
            repeat(width) { length = (length shl 8) + data.ubyte(offset++) }
            readNal(data, offset, offset + length)
            offset += length
        }
    }

    private fun startCode(
        data: ByteBuffer,
        from: Int,
    ): Int {
        for (i in from until data.limit() - 2) {
            if (data.get(i).toInt() == 0 && data.get(i + 1).toInt() == 0 && data.get(i + 2).toInt() == 1) return i
        }
        return data.limit()
    }

    private fun validNal(
        data: ByteBuffer,
        from: Int,
    ): Boolean = data.ubyte(from) and 0x80 == 0 && data.ubyte(from + 1) and 7 != 0

    private fun readNal(
        data: ByteBuffer,
        from: Int,
        end: Int,
    ) {
        if (end - from < 3 || !validNal(data, from)) return
        val type = (data.ubyte(from) ushr 1) and 0x3f
        if (type != 39 && type != 40) return
        // NAL 中的 00 00 03 是防止误判起始码的转义；SEI 长度按移除转义后的内容计数。
        val rbsp = ByteBuffer.allocate(end - from - 2)
        var zeros = 0
        for (i in from + 2 until end) {
            val value = data.ubyte(i)
            if (zeros >= 2 && value == 3 && i + 1 < end && data.ubyte(i + 1) <= 3) {
                zeros = 0
                continue
            }
            rbsp.put(value.toByte())
            zeros = if (value == 0) zeros + 1 else 0
        }
        rbsp.flip()
        while (rbsp.hasRemaining()) {
            val kind = seiNumber(rbsp) ?: return
            val size = seiNumber(rbsp) ?: return
            if (size > rbsp.remaining()) return
            val pos = rbsp.position()
            when {
                kind == 137 && size == 24 && masteringPeak == null -> {
                    val peak = rbsp.getInt(pos + 16).toLong() and 0xffffffffL
                    val minimum = rbsp.getInt(pos + 20).toLong() and 0xffffffffL
                    if (peak > 0 && minimum <= peak) {
                        masteringPeak = peak / 10000.0
                        masteringMinimum = minimum / 10000.0
                    }
                }

                kind == 144 && size == 4 -> {
                    if (maxCll == null) maxCll = rbsp.ushort(pos).takeIf { it > 0 }
                    if (maxFall == null) maxFall = rbsp.ushort(pos + 2).takeIf { it > 0 }
                }
            }
            rbsp.position(pos + size)
        }
    }

    private fun seiNumber(data: ByteBuffer): Int? {
        var result = 0
        while (data.hasRemaining()) {
            val octet = data.get().toInt() and 0xff
            if (result > Int.MAX_VALUE - octet) return null
            result += octet
            if (octet != 255) return result
        }
        return null
    }

    /**
     * 输出可验证的亮度读数，单位为 cd/m²。
     *
     * @return 含母版显示范围、MaxCLL 或 MaxFALL 的已知字段。
     */
    fun descriptions(): List<String> =
        buildList {
            masteringPeak?.let { peak ->
                val minimum = requireNotNull(masteringMinimum)
                add("母版亮度 ${minimum.display()}–${peak.display()} cd/m²")
            }
            maxCll?.let { add("MaxCLL $it cd/m²") }
            maxFall?.let { add("MaxFALL $it cd/m²") }
        }

    private fun Double.display(): String = toBigDecimal().stripTrailingZeros().toPlainString()

    private fun ByteBuffer.ubyte(offset: Int): Int = get(offset).toInt() and 0xff

    private fun ByteBuffer.ushort(offset: Int): Int = getShort(offset).toInt() and 0xffff
}
