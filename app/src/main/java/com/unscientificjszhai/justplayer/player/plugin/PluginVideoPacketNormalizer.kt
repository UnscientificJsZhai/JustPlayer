package com.unscientificjszhai.justplayer.player.plugin

import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * 描述宿主对单个视频轨道解析出的提取器封包形态、参数集与目标插件封包转换规划。
 *
 * @property extractorPacketFormat 容器提取器输出的样本封包形态常量。
 * @property targetPacketFormat 经与插件声明交集协商后宿主最终向插件投递的封包形态常量。
 * @property nalLengthSize ISO BMFF 长度前缀字节数（1、2 或 4）；非长度前缀形态为 0。
 * @property parameterSetsAnnexB 从 `avcC`/`hvcC` 提取并转换为 Annex B 起始码形式的参数集拼接字节（空表示无）。
 * @property normalizedInitData 面向目标封包形态规范化后的初始化数据分段列表。
 */
internal data class VideoPacketNormalizationPlan(
    val extractorPacketFormat: Int,
    val targetPacketFormat: Int,
    val nalLengthSize: Int,
    val parameterSetsAnnexB: ByteArray,
    val normalizedInitData: List<ByteArray>,
) {
    /** 返回本次会话是否需要宿主在送入共享内存前逐包执行封包转换。 */
    val requiresSampleConversion: Boolean
        get() = extractorPacketFormat != targetPacketFormat

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VideoPacketNormalizationPlan) return false
        return extractorPacketFormat == other.extractorPacketFormat &&
            targetPacketFormat == other.targetPacketFormat &&
            nalLengthSize == other.nalLengthSize &&
            parameterSetsAnnexB.contentEquals(other.parameterSetsAnnexB) &&
            normalizedInitData.size == other.normalizedInitData.size &&
            normalizedInitData.indices.all { normalizedInitData[it].contentEquals(other.normalizedInitData[it]) }
    }

    override fun hashCode(): Int {
        var result = extractorPacketFormat
        result = 31 * result + targetPacketFormat
        result = 31 * result + nalLengthSize
        result = 31 * result + parameterSetsAnnexB.contentHashCode()
        return result
    }
}

/**
 * 宿主侧视频初始化数据与压缩包封包形态规范化转换器（工作包 4.1）。
 *
 * 严格履行“封包规范化与转换责任统一归宿主”契约：
 * - 自动识别提取器原生输出形态（`RAW`、`ANNEX_B`、`LENGTH_PREFIXED`）；
 * - 当插件声明支持的封包形态与提取器原生形态不一致时，由宿主在写入输入共享内存槽前完成
 *   `LENGTH_PREFIXED ↔ ANNEX_B` 64 位无溢出转换并在会话配置中明确标注目标封包形态；
 * - 任何畸形超界 NAL 长度或非法截断直接安全返回空，绝不越界崩溃。
 */
@OptIn(UnstableApi::class)
internal object PluginVideoPacketNormalizer {
    private val ANNEX_B_START_CODE_4 = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    private const val AVC_CONFIG_MIN_BYTES = 7
    private const val HEVC_CONFIG_MIN_BYTES = 23
    private const val NAL_LENGTH_SIZE_1 = 1
    private const val NAL_LENGTH_SIZE_2 = 2
    private const val NAL_LENGTH_SIZE_INVALID_3 = 3
    private const val NAL_LENGTH_SIZE_4 = 4
    private const val START_CODE_LEN_3 = 3
    private const val START_CODE_LEN_4 = 4
    private const val LENGTH_PREFIX_BYTES_4 = 4L
    private const val U16_BYTES = 2
    private const val HEVC_ARRAY_HEADER_BYTES = 3
    private const val AVC_NAL_LEN_OFFSET = 4
    private const val AVC_SPS_COUNT_OFFSET = 5
    private const val HEVC_NAL_LEN_OFFSET = 21
    private const val HEVC_ARRAY_COUNT_OFFSET = 22
    private const val HEVC_ARRAYS_START_OFFSET = 23
    private const val BYTE_MASK = 0xFF
    private const val BYTE_MASK_LONG = 0xFFL
    private const val NAL_LEN_MINUS_ONE_MASK = 0x03
    private const val AVC_SPS_COUNT_MASK = 0x1F
    private const val BIT_SHIFT_8 = 8
    private const val BIT_SHIFT_16 = 16
    private const val BIT_SHIFT_24 = 24
    private const val OUT_BUFFER_EXTRA_BYTES = 32
    private const val MAX_NAL_UNITS_PER_SAMPLE = 2048
    private const val MAX_CONVERTED_SAMPLE_BYTES = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES

    /**
     * 推断容器提取器为指定视频 [format] 输出的压缩包封包形态。
     *
     * @param format Media3 视频轨道格式。
     * @return 对应的 [DecoderPluginContract] 封包形态位常量。
     */
    fun detectExtractorPacketFormat(format: Format): Int {
        val mime = format.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
        if (mime != MimeTypes.VIDEO_H264 && mime != MimeTypes.VIDEO_H265) {
            return DecoderPluginContract.PACKET_FORMAT_RAW
        }
        val initData = format.initializationData
        if (initData.isEmpty()) {
            return DecoderPluginContract.PACKET_FORMAT_ANNEX_B
        }
        if (initData.any(::startsWithAnnexBStartCode)) {
            return DecoderPluginContract.PACKET_FORMAT_ANNEX_B
        }
        val first = initData.first()
        val isIsoConfig =
            (mime == MimeTypes.VIDEO_H264 && first.size >= AVC_CONFIG_MIN_BYTES && (first[0].toInt() and BYTE_MASK) == 1) ||
                (mime == MimeTypes.VIDEO_H265 && first.size >= HEVC_CONFIG_MIN_BYTES && (first[0].toInt() and BYTE_MASK) == 1)
        return if (isIsoConfig) {
            DecoderPluginContract.PACKET_FORMAT_LENGTH_PREFIXED
        } else {
            DecoderPluginContract.PACKET_FORMAT_ANNEX_B
        }
    }

    /**
     * 判断宿主能否将提取器原生封包形态直接透传或无损转换为插件声明支持的形态。
     *
     * @param format Media3 视频轨道格式。
     * @param pluginSupportedFormats 插件能力条目声明支持的输入封包位掩码。
     * @return 协商选定的目标封包形态位常量；无法兼容或转换不可行时返回 `0`。
     */
    fun resolveTargetPacketFormat(
        format: Format,
        pluginSupportedFormats: Int,
    ): Int {
        val extractorFmt = detectExtractorPacketFormat(format)
        if ((pluginSupportedFormats and extractorFmt) != 0) {
            return extractorFmt
        }
        val mime = format.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
        if (mime == MimeTypes.VIDEO_H264 || mime == MimeTypes.VIDEO_H265) {
            if (extractorFmt == DecoderPluginContract.PACKET_FORMAT_LENGTH_PREFIXED &&
                (pluginSupportedFormats and DecoderPluginContract.PACKET_FORMAT_ANNEX_B) != 0
            ) {
                return DecoderPluginContract.PACKET_FORMAT_ANNEX_B
            }
            if (extractorFmt == DecoderPluginContract.PACKET_FORMAT_ANNEX_B &&
                (pluginSupportedFormats and DecoderPluginContract.PACKET_FORMAT_LENGTH_PREFIXED) != 0
            ) {
                return DecoderPluginContract.PACKET_FORMAT_LENGTH_PREFIXED
            }
        }
        return 0
    }

    /**
     * 为指定视频 [format] 与插件能力构建完整的初始化数据与封包转换规划。
     *
     * @param format Media3 视频轨道格式。
     * @param pluginSupportedFormats 插件声明支持的封包位掩码。
     * @return 合法的 [VideoPacketNormalizationPlan]；封包不兼容或配置畸形时返回空。
     */
    @Suppress("ReturnCount") // 按透传、长度前缀转 Annex B、Annex B 转长度前缀三条分支分别构造转换规划。
    fun buildPlan(
        format: Format,
        pluginSupportedFormats: Int,
    ): VideoPacketNormalizationPlan? {
        val extractorFmt = detectExtractorPacketFormat(format)
        val targetFmt = resolveTargetPacketFormat(format, pluginSupportedFormats)
        if (targetFmt == 0) return null

        val mime = format.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
        val rawInit = format.initializationData.map { it.copyOf() }
        if (extractorFmt == targetFmt) {
            return VideoPacketNormalizationPlan(
                extractorPacketFormat = extractorFmt,
                targetPacketFormat = targetFmt,
                nalLengthSize = 0,
                parameterSetsAnnexB = ByteArray(0),
                normalizedInitData = rawInit,
            )
        }
        if (extractorFmt == DecoderPluginContract.PACKET_FORMAT_LENGTH_PREFIXED &&
            targetFmt == DecoderPluginContract.PACKET_FORMAT_ANNEX_B
        ) {
            val firstConfig = rawInit.firstOrNull() ?: return null
            val parsed =
                if (mime == MimeTypes.VIDEO_H264) {
                    parseAvcConfigToAnnexB(firstConfig)
                } else {
                    parseHevcConfigToAnnexB(firstConfig)
                } ?: return null
            val (nalLenSize, paramBytes) = parsed
            return VideoPacketNormalizationPlan(
                extractorPacketFormat = extractorFmt,
                targetPacketFormat = targetFmt,
                nalLengthSize = nalLenSize,
                parameterSetsAnnexB = paramBytes,
                normalizedInitData = if (paramBytes.isNotEmpty()) listOf(paramBytes) else emptyList(),
            )
        }
        // ANNEX_B -> LENGTH_PREFIXED：4 字节大端长度前缀，保留规范化初始化数据
        return VideoPacketNormalizationPlan(
            extractorPacketFormat = extractorFmt,
            targetPacketFormat = targetFmt,
            nalLengthSize = NAL_LENGTH_SIZE_4,
            parameterSetsAnnexB = ByteArray(0),
            normalizedInitData = rawInit,
        )
    }

    /**
     * 按 [plan] 将单个容器压缩包转换为目标封包形态（全程 64 位长度校验防溢出）。
     *
     * @param plan 当前会话的封包规范化转换规划。
     * @param sampleBytes 容器提取器输出的原始压缩包字节数组。
     * @param isKeyFrame 当前压缩包是否为关键帧（用于 `LENGTH_PREFIXED -> ANNEX_B` 注入参数集）。
     * @return 转换后可直接写入共享内存的字节数组；源数据畸形或转换后超限时返回空。
     */
    fun normalizeSample(
        plan: VideoPacketNormalizationPlan,
        sampleBytes: ByteArray,
        isKeyFrame: Boolean,
    ): ByteArray? {
        if (!plan.requiresSampleConversion) {
            return if (sampleBytes.size <= MAX_CONVERTED_SAMPLE_BYTES) sampleBytes else null
        }
        return when (plan.extractorPacketFormat) {
            DecoderPluginContract.PACKET_FORMAT_LENGTH_PREFIXED ->
                if (plan.targetPacketFormat == DecoderPluginContract.PACKET_FORMAT_ANNEX_B) {
                    convertLengthPrefixedToAnnexB(
                        sampleBytes = sampleBytes,
                        nalLengthSize = plan.nalLengthSize,
                        prependParamSets = if (isKeyFrame) plan.parameterSetsAnnexB else ByteArray(0),
                    )
                } else {
                    null
                }

            DecoderPluginContract.PACKET_FORMAT_ANNEX_B ->
                if (plan.targetPacketFormat == DecoderPluginContract.PACKET_FORMAT_LENGTH_PREFIXED) {
                    convertAnnexBToLengthPrefixed(sampleBytes)
                } else {
                    null
                }

            else -> null
        }
    }

    /**
     * 将长度前缀（AVCC/HVCC）压缩包无溢出转换为 Annex B 起始码格式。
     *
     * @param sampleBytes 原始长度前缀压缩包。
     * @param nalLengthSize 长度前缀字节数（1、2 或 4）。
     * @param prependParamSets 关键帧前需前置的 Annex B 参数集字节数组（可为空数组）。
     * @return Annex B 字节数组；数据截断、非法长度或超限时返回空。
     */
    @Suppress("ReturnCount") // 逐 NAL 边界检查并在溢出/截断时立即早返回空。
    internal fun convertLengthPrefixedToAnnexB(
        sampleBytes: ByteArray,
        nalLengthSize: Int,
        prependParamSets: ByteArray = ByteArray(0),
    ): ByteArray? {
        if (nalLengthSize != NAL_LENGTH_SIZE_1 && nalLengthSize != NAL_LENGTH_SIZE_2 && nalLengthSize != NAL_LENGTH_SIZE_4) {
            return null
        }
        if (sampleBytes.isEmpty()) return null
        val out = ByteArrayOutputStream(sampleBytes.size + prependParamSets.size + OUT_BUFFER_EXTRA_BYTES)
        if (prependParamSets.isNotEmpty()) {
            out.write(prependParamSets)
        }
        var offset = 0L
        val totalLen = sampleBytes.size.toLong()
        var nalCount = 0
        while (offset < totalLen) {
            if (++nalCount > MAX_NAL_UNITS_PER_SAMPLE || offset + nalLengthSize.toLong() > totalLen) {
                return null
            }
            var nalLen = 0L
            for (b in 0 until nalLengthSize) {
                nalLen = (nalLen shl BIT_SHIFT_8) or (sampleBytes[(offset + b).toInt()].toLong() and BYTE_MASK_LONG)
            }
            offset += nalLengthSize.toLong()
            if (nalLen < 0L || offset + nalLen > totalLen) {
                return null
            }
            if (nalLen > 0L) {
                if (out.size().toLong() + ANNEX_B_START_CODE_4.size.toLong() + nalLen > MAX_CONVERTED_SAMPLE_BYTES.toLong()) {
                    return null
                }
                out.write(ANNEX_B_START_CODE_4)
                out.write(sampleBytes, offset.toInt(), nalLen.toInt())
                offset += nalLen
            }
        }
        return out.toByteArray()
    }

    /**
     * 将 Annex B 起始码压缩包无溢出转换为 4 字节大端长度前缀格式。
     *
     * @param sampleBytes 原始 Annex B 压缩包字节数组。
     * @return 4 字节大端长度前缀字节数组；不含任何合法起始码或超限时返回空。
     */
    @Suppress("ReturnCount") // 逐段扫描起始码并在空包/非法结构/超限时早返回空。
    internal fun convertAnnexBToLengthPrefixed(sampleBytes: ByteArray): ByteArray? {
        if (sampleBytes.size < START_CODE_LEN_4) return null
        val ranges = ArrayList<IntRange>()
        var i = 0
        val len = sampleBytes.size
        var currentNalStart = -1
        while (i < len) {
            val scLen = startCodeLengthAt(sampleBytes, i)
            if (scLen > 0) {
                if (currentNalStart in 0 until i) {
                    ranges += currentNalStart until i
                    if (ranges.size > MAX_NAL_UNITS_PER_SAMPLE) return null
                }
                i += scLen
                currentNalStart = i
            } else {
                i++
            }
        }
        if (currentNalStart in 0 until len) {
            ranges += currentNalStart until len
        }
        if (ranges.isEmpty()) return null
        val out = ByteArrayOutputStream(sampleBytes.size + ranges.size * NAL_LENGTH_SIZE_4)
        for (range in ranges) {
            val nalLen = range.last - range.first + 1
            if (nalLen <= 0) continue
            if (out.size().toLong() + LENGTH_PREFIX_BYTES_4 + nalLen.toLong() > MAX_CONVERTED_SAMPLE_BYTES.toLong()) return null
            out.write((nalLen ushr BIT_SHIFT_24) and BYTE_MASK)
            out.write((nalLen ushr BIT_SHIFT_16) and BYTE_MASK)
            out.write((nalLen ushr BIT_SHIFT_8) and BYTE_MASK)
            out.write(nalLen and BYTE_MASK)
            out.write(sampleBytes, range.first, nalLen)
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    @Suppress("ReturnCount") // 逐字段解析 AVCC 头部与 SPS/PPS，遇截断或畸形长度立即早返回空。
    private fun parseAvcConfigToAnnexB(avcc: ByteArray): Pair<Int, ByteArray>? {
        if (avcc.size < AVC_CONFIG_MIN_BYTES || (avcc[0].toInt() and BYTE_MASK) != 1) return null
        val nalLenSize = (avcc[AVC_NAL_LEN_OFFSET].toInt() and NAL_LEN_MINUS_ONE_MASK) + 1
        if (nalLenSize == NAL_LENGTH_SIZE_INVALID_3) return null
        val out = ByteArrayOutputStream()
        var pos = AVC_SPS_COUNT_OFFSET
        val numSps = avcc[pos++].toInt() and AVC_SPS_COUNT_MASK
        repeat(numSps) {
            if (pos + U16_BYTES > avcc.size) return null
            val spsLen = ((avcc[pos].toInt() and BYTE_MASK) shl BIT_SHIFT_8) or (avcc[pos + 1].toInt() and BYTE_MASK)
            pos += U16_BYTES
            if (pos + spsLen > avcc.size) return null
            out.write(ANNEX_B_START_CODE_4)
            out.write(avcc, pos, spsLen)
            pos += spsLen
        }
        if (pos >= avcc.size) return null
        val numPps = avcc[pos++].toInt() and BYTE_MASK
        repeat(numPps) {
            if (pos + U16_BYTES > avcc.size) return null
            val ppsLen = ((avcc[pos].toInt() and BYTE_MASK) shl BIT_SHIFT_8) or (avcc[pos + 1].toInt() and BYTE_MASK)
            pos += U16_BYTES
            if (pos + ppsLen > avcc.size) return null
            out.write(ANNEX_B_START_CODE_4)
            out.write(avcc, pos, ppsLen)
            pos += ppsLen
        }
        return nalLenSize to out.toByteArray()
    }

    @Suppress("ReturnCount") // 逐段解析 HVCC NALU 数组，遇截断或畸形长度立即早返回空。
    private fun parseHevcConfigToAnnexB(hvcc: ByteArray): Pair<Int, ByteArray>? {
        if (hvcc.size < HEVC_CONFIG_MIN_BYTES || (hvcc[0].toInt() and BYTE_MASK) != 1) return null
        val nalLenSize = (hvcc[HEVC_NAL_LEN_OFFSET].toInt() and NAL_LEN_MINUS_ONE_MASK) + 1
        if (nalLenSize == NAL_LENGTH_SIZE_INVALID_3) return null
        val numArrays = hvcc[HEVC_ARRAY_COUNT_OFFSET].toInt() and BYTE_MASK
        val out = ByteArrayOutputStream()
        var pos = HEVC_ARRAYS_START_OFFSET
        repeat(numArrays) {
            if (pos + HEVC_ARRAY_HEADER_BYTES > hvcc.size) return null
            pos += 1 // array_completeness + NAL_unit_type
            val numNalus = ((hvcc[pos].toInt() and BYTE_MASK) shl BIT_SHIFT_8) or (hvcc[pos + 1].toInt() and BYTE_MASK)
            pos += U16_BYTES
            repeat(numNalus) {
                if (pos + U16_BYTES > hvcc.size) return null
                val naluLen = ((hvcc[pos].toInt() and BYTE_MASK) shl BIT_SHIFT_8) or (hvcc[pos + 1].toInt() and BYTE_MASK)
                pos += U16_BYTES
                if (pos + naluLen > hvcc.size) return null
                out.write(ANNEX_B_START_CODE_4)
                out.write(hvcc, pos, naluLen)
                pos += naluLen
            }
        }
        return nalLenSize to out.toByteArray()
    }

    private fun startsWithAnnexBStartCode(bytes: ByteArray): Boolean = startCodeLengthAt(bytes, 0) > 0

    private fun startCodeLengthAt(
        bytes: ByteArray,
        index: Int,
    ): Int {
        if (index + START_CODE_LEN_3 <= bytes.size && bytes[index] == 0.toByte() && bytes[index + 1] == 0.toByte()) {
            if (bytes[index + 2] == 1.toByte()) return START_CODE_LEN_3
            if (index + START_CODE_LEN_4 <= bytes.size && bytes[index + 2] == 0.toByte() && bytes[index + START_CODE_LEN_3] == 1.toByte()) {
                return START_CODE_LEN_4
            }
        }
        return 0
    }
}
