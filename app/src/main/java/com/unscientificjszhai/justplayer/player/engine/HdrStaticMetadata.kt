package com.unscientificjszhai.justplayer.player.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val STATIC_INFO_TYPE_1_BYTES = 25
private const val STATIC_INFO_PEAK_OFFSET = 17
private const val STATIC_INFO_MIN_OFFSET = 19
private const val STATIC_INFO_MAX_CLL_OFFSET = 21
private const val STATIC_INFO_MAX_FALL_OFFSET = 23
private const val LUMINANCE_UNITS_PER_NIT = 10_000.0

private const val ANNEX_B_START_CODE_BYTES = 3
private const val NAL_HEADER_BYTES = 2
private const val FORBIDDEN_ZERO_BIT = 0x80
private const val TEMPORAL_ID_MASK = 0x07
private const val NAL_TYPE_MASK = 0x3f
private const val PREFIX_SEI_NAL = 39
private const val SUFFIX_SEI_NAL = 40
private const val EMULATION_PREVENTION_BYTE = 3
private const val MASTERING_DISPLAY_SEI = 137
private const val CONTENT_LIGHT_SEI = 144
private const val MASTERING_DISPLAY_PAYLOAD_BYTES = 24
private const val MASTERING_PEAK_OFFSET = 16
private const val MASTERING_MIN_OFFSET = 20
private const val CONTENT_LIGHT_PAYLOAD_BYTES = 2 * Short.SIZE_BYTES
private val NAL_LENGTH_WIDTHS = intArrayOf(4, 2, 1, 3)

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
        if (info.remaining() < STATIC_INFO_TYPE_1_BYTES || info.get(0).toInt() != 0) return
        val peak = info.ushort(STATIC_INFO_PEAK_OFFSET)
        if (peak > 0) {
            masteringPeak = peak.toDouble()
            masteringMinimum = info.ushort(STATIC_INFO_MIN_OFFSET) / LUMINANCE_UNITS_PER_NIT
        }
        maxCll = info.ushort(STATIC_INFO_MAX_CLL_OFFSET).takeIf { it > 0 }
        maxFall = info.ushort(STATIC_INFO_MAX_FALL_OFFSET).takeIf { it > 0 }
    }

    /**
     * 从一组 Annex B 或以长度为前缀的 HEVC NAL 单元补全内容亮度和母版亮度。
     *
     * @param sample 一个同步样本或解复用器提供的编解码初始化数据。
     */
    fun readHevc(sample: ByteBuffer) {
        val data = sample.slice().order(ByteOrder.BIG_ENDIAN)
        val end = data.limit()
        if (end <= NAL_HEADER_BYTES) return
        val width = NAL_LENGTH_WIDTHS.firstOrNull { matchesLengthPrefix(data, it) }
        if (width != null) {
            readLengthPrefixed(data, width)
        } else {
            readAnnexB(data, end)
        }
    }

    private fun matchesLengthPrefix(
        data: ByteBuffer,
        width: Int,
    ): Boolean {
        val end = data.limit()
        var offset = 0
        while (end - offset >= width) {
            val length = data.nalLength(offset, width)
            offset += width
            if (length !in NAL_HEADER_BYTES.toLong()..(end - offset).toLong() || !validNal(data, offset)) return false
            offset += length.toInt()
        }
        return offset == end
    }

    private fun readAnnexB(
        data: ByteBuffer,
        end: Int,
    ) {
        var start = startCode(data, 0)
        while (start < end) {
            val from = start + ANNEX_B_START_CODE_BYTES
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
            val length = data.nalLength(offset, width).toInt()
            offset += width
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
    ): Boolean = data.ubyte(from) and FORBIDDEN_ZERO_BIT == 0 && data.ubyte(from + 1) and TEMPORAL_ID_MASK != 0

    private fun readNal(
        data: ByteBuffer,
        from: Int,
        end: Int,
    ) {
        if (end - from <= NAL_HEADER_BYTES || !validNal(data, from)) return
        val type = (data.ubyte(from) ushr 1) and NAL_TYPE_MASK
        if (type == PREFIX_SEI_NAL || type == SUFFIX_SEI_NAL) {
            readSeiMessages(data.removeEmulationBytes(from + NAL_HEADER_BYTES, end))
        }
    }

    private fun ByteBuffer.removeEmulationBytes(
        from: Int,
        end: Int,
    ): ByteBuffer {
        // NAL 中的 00 00 03 是防止误判起始码的转义；SEI 长度按移除转义后的内容计数。
        val rbsp = ByteBuffer.allocate(end - from)
        var zeros = 0
        for (i in from until end) {
            val value = ubyte(i)
            val escaped = value == EMULATION_PREVENTION_BYTE && i + 1 < end && ubyte(i + 1) <= EMULATION_PREVENTION_BYTE
            if (zeros >= 2 && escaped) {
                zeros = 0
                continue
            }
            rbsp.put(value.toByte())
            zeros = if (value == 0) zeros + 1 else 0
        }
        rbsp.flip()
        return rbsp
    }

    private fun readSeiMessages(rbsp: ByteBuffer) {
        while (rbsp.hasRemaining()) {
            val kind = seiNumber(rbsp) ?: return
            val size = seiNumber(rbsp) ?: return
            if (size > rbsp.remaining()) return
            val pos = rbsp.position()
            when (kind) {
                MASTERING_DISPLAY_SEI if size == MASTERING_DISPLAY_PAYLOAD_BYTES && masteringPeak == null -> readMastering(rbsp, pos)
                CONTENT_LIGHT_SEI if size == CONTENT_LIGHT_PAYLOAD_BYTES -> {
                    if (maxCll == null) maxCll = rbsp.ushort(pos).takeIf { it > 0 }
                    if (maxFall == null) maxFall = rbsp.ushort(pos + Short.SIZE_BYTES).takeIf { it > 0 }
                }
            }
            rbsp.position(pos + size)
        }
    }

    private fun readMastering(
        data: ByteBuffer,
        position: Int,
    ) {
        val peak = data.getInt(position + MASTERING_PEAK_OFFSET).toUInt().toLong()
        val minimum = data.getInt(position + MASTERING_MIN_OFFSET).toUInt().toLong()
        if (peak > 0 && minimum <= peak) {
            masteringPeak = peak / LUMINANCE_UNITS_PER_NIT
            masteringMinimum = minimum / LUMINANCE_UNITS_PER_NIT
        }
    }

    private fun seiNumber(data: ByteBuffer): Int? {
        var result = 0
        while (data.hasRemaining()) {
            val octet = data.get().toUByte().toInt()
            if (result > Int.MAX_VALUE - octet) return null
            result += octet
            if (octet != UByte.MAX_VALUE.toInt()) return result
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

    private fun ByteBuffer.nalLength(
        offset: Int,
        width: Int,
    ): Long {
        var length = 0L
        repeat(width) { length = (length shl Byte.SIZE_BITS) + ubyte(offset + it) }
        return length
    }

    private fun ByteBuffer.ubyte(offset: Int): Int = get(offset).toUByte().toInt()

    private fun ByteBuffer.ushort(offset: Int): Int = getShort(offset).toUShort().toInt()
}
