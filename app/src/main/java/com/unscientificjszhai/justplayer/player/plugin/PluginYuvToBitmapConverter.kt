package com.unscientificjszhai.justplayer.player.plugin

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import com.unscientificjszhai.justplayer.player.engine.GlVideoSurfaceManager
import com.unscientificjszhai.justplayer.player.engine.YuvColorMatrix
import com.unscientificjszhai.justplayer.player.engine.YuvTransferFunction
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import java.nio.ByteBuffer
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 将 8 位 `YUV420P` 或 10 位 `YUV420P10LE`（每样本 2 字节小端、有效位 `0..1023`）软件解码帧转换为 `ARGB_8888` [Bitmap]，
 * 严格复用与 [GlVideoSurfaceManager] 片元着色器一致的色彩矩阵、信号范围与 PQ/HLG → sRGB 色调映射公式。
 *
 * 用于插件暂停逐帧后端与内置 FFmpeg 暂停后端在宿主侧立即转换并归还共享内存槽位，
 * 确保同一 HDR 样片在连续播放、暂停、逐帧与恢复之间保持完全一致的 SDR 色调映射色彩意图，杜绝洗白或双重映射。
 */
internal object PluginYuvToBitmapConverter {
    private const val BIT_DEPTH_8 = 8
    private const val BIT_DEPTH_10 = 10
    private const val MAX_8BIT = 255f
    private const val MAX_10BIT = 1023f
    private const val MASK_BYTE = 0xFF
    private const val MASK_10BIT = 0x03FF
    private const val SHIFT_HIGH_BYTE = 8
    private const val ALPHA_OPAQUE = 0xFF shl 24
    private const val SHIFT_RED = 16
    private const val SHIFT_GREEN = 8

    // 与 GlVideoSurfaceManager.YUV_FRAGMENT_SHADER_CODE 100% 一致的 PQ/HLG 与 BT.2020 -> BT.709 常量
    private const val PQ_INV_M2 = 1.0 / 78.84375
    private const val PQ_C1 = 0.8359375
    private const val PQ_C2 = 18.8515625
    private const val PQ_C3 = 18.6875
    private const val PQ_INV_M1 = 1.0 / 0.1593017578125
    private const val PQ_PEAK_NITS = 10_000.0
    private const val HLG_PEAK_NITS = 1_000.0
    private const val SDR_REF_WHITE_NITS = 203.0
    private const val HLG_A = 0.17883277
    private const val HLG_B = 0.28466892
    private const val HLG_C = 0.55991073
    private const val HLG_MIDPOINT = 0.5
    private const val HLG_LOW_DIVISOR = 3.0
    private const val HLG_HIGH_DIVISOR = 12.0
    private const val HLG_OOTF_GAMMA_MINUS_ONE = 0.2
    private const val SRGB_LINEAR_THRESHOLD = 0.0031308
    private const val SRGB_LOW_SLOPE = 12.92
    private const val SRGB_HIGH_SCALE = 1.055
    private const val SRGB_HIGH_OFFSET = 0.055
    private const val SRGB_INV_GAMMA = 1.0 / 2.4

    /**
     * 描述一段待转换的原始平面 YUV 帧数据及其裁剪、色彩与位深元数据。
     *
     * @property yBuffer 亮度平面只读直接缓冲区（位置 0 即平面起点）。
     * @property uBuffer U 色度平面只读直接缓冲区（位置 0 即平面起点）。
     * @property vBuffer V 色度平面只读直接缓冲区（位置 0 即平面起点）。
     * @property strideY Y 平面行跨度字节数。
     * @property strideU U 平面行跨度字节数。
     * @property strideV V 平面行跨度字节数。
     * @property codedWidth 编码像素宽度。
     * @property codedHeight 编码像素高度。
     * @property cropLeft 裁剪区左边界像素坐标。
     * @property cropTop 裁剪区上边界像素坐标。
     * @property cropWidth 裁剪区有效像素宽度。
     * @property cropHeight 裁剪区有效像素高度。
     * @property bitDepth 像素位深（`8` 或 `10`）。
     * @property colorSpace 色彩矩阵常量（[DecoderPluginContract.COLOR_SPACE_BT601]/`BT709`/`BT2020`）。
     * @property colorRange 信号范围常量（[DecoderPluginContract.COLOR_RANGE_LIMITED]/`FULL`）。
     * @property colorTransfer 光电传递特性常量（[DecoderPluginContract.COLOR_TRANSFER_SDR]/`ST2084`/`HLG`）。
     */
    internal data class RawYuvPlanes(
        val yBuffer: ByteBuffer,
        val uBuffer: ByteBuffer,
        val vBuffer: ByteBuffer,
        val strideY: Int,
        val strideU: Int,
        val strideV: Int,
        val codedWidth: Int,
        val codedHeight: Int,
        val cropLeft: Int = 0,
        val cropTop: Int = 0,
        val cropWidth: Int = codedWidth,
        val cropHeight: Int = codedHeight,
        val bitDepth: Int = BIT_DEPTH_8,
        val colorSpace: Int = DecoderPluginContract.COLOR_SPACE_BT709,
        val colorRange: Int = DecoderPluginContract.COLOR_RANGE_LIMITED,
        val colorTransfer: Int = DecoderPluginContract.COLOR_TRANSFER_SDR,
    )

    /**
     * 将单帧经 64 位校验通过的插件共享内存视频帧直接转换为目标尺寸 `ARGB_8888` [Bitmap]。
     *
     * 调用方应在返回后立即归还该帧的共享内存槽位租约，避免缓存阶段长期占用隔离共享池。
     *
     * @param frame 已通过 [PluginVideoFrameValidator] 校验的不可变视频帧。
     * @param targetWidth 输出位图目标宽度像素（`<= 0` 时沿用裁剪区宽度）。
     * @param targetHeight 输出位图目标高度像素（`<= 0` 时沿用裁剪区高度）。
     * @return 生成的 `ARGB_8888` 位图；共享池已关闭无法切片时返回空。
     */
    fun convertValidatedFrame(
        frame: ValidatedPluginVideoFrame,
        targetWidth: Int = frame.cropWidth,
        targetHeight: Int = frame.cropHeight,
    ): Bitmap? {
        val yBuf = frame.slicePlane(frame.planeY, fullStrideRect = false) ?: return null
        val uBuf = frame.slicePlane(frame.planeU, fullStrideRect = false) ?: return null
        val vBuf = frame.slicePlane(frame.planeV, fullStrideRect = false) ?: return null
        return convertPlanes(
            planes =
                RawYuvPlanes(
                    yBuffer = yBuf,
                    uBuffer = uBuf,
                    vBuffer = vBuf,
                    strideY = frame.planeY.strideBytes,
                    strideU = frame.planeU.strideBytes,
                    strideV = frame.planeV.strideBytes,
                    codedWidth = frame.codedWidth,
                    codedHeight = frame.codedHeight,
                    cropLeft = frame.cropLeft,
                    cropTop = frame.cropTop,
                    cropWidth = frame.cropWidth,
                    cropHeight = frame.cropHeight,
                    bitDepth = frame.bitDepth,
                    colorSpace = frame.colorSpace,
                    colorRange = frame.colorRange,
                    colorTransfer = frame.colorTransfer,
                ),
            targetWidth = targetWidth,
            targetHeight = targetHeight,
        )
    }

    /**
     * 将原始 8/10 位 YUV420 三平面转换为指定尺寸的 `ARGB_8888` [Bitmap]（自动完成裁剪、等比缩放与 HDR→SDR 色调映射）。
     *
     * @param planes 原始 YUV 三平面缓冲及几何色彩参数。
     * @param targetWidth 目标输出宽度像素。
     * @param targetHeight 目标输出高度像素。
     * @return 生成的 `ARGB_8888` 位图；输入维度非法时返回空。
     */
    fun convertPlanes(
        planes: RawYuvPlanes,
        targetWidth: Int = planes.cropWidth,
        targetHeight: Int = planes.cropHeight,
    ): Bitmap? {
        val outW = targetWidth.takeIf { it > 0 } ?: planes.cropWidth
        val outH = targetHeight.takeIf { it > 0 } ?: planes.cropHeight
        if (outW <= 0 || outH <= 0 || planes.cropWidth <= 0 || planes.cropHeight <= 0) return null
        val pixels = convertPlanesToArgbPixels(planes, outW, outH) ?: return null
        return createBitmap(outW, outH, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, outW, 0, 0, outW, outH)
        }
    }

    /**
     * 将原始 8/10 位 YUV420 三平面渲染为 `ARGB_8888` 像素数组（纯 JVM 可直接单测，不依赖 Android [Bitmap]）。
     *
     * @param planes 原始 YUV 三平面缓冲及几何色彩参数。
     * @param targetWidth 输出像素宽度。
     * @param targetHeight 输出像素高度。
     * @return 长度为 `targetWidth * targetHeight` 的 ARGB 整型数组；参数非法时返回空。
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod") // 高频逐像素转换内联避免每像素分配对象，保持与 GLSL 着色器严格一致。
    internal fun convertPlanesToArgbPixels(
        planes: RawYuvPlanes,
        targetWidth: Int,
        targetHeight: Int,
    ): IntArray? {
        if (targetWidth <= 0 || targetHeight <= 0 || planes.cropWidth <= 0 || planes.cropHeight <= 0) return null
        val is10Bit = planes.bitDepth >= BIT_DEPTH_10
        val bitDepthMax = if (is10Bit) MAX_10BIT else MAX_8BIT
        val isFullRange = planes.colorRange == DecoderPluginContract.COLOR_RANGE_FULL
        val range = GlVideoSurfaceManager.computeYuvRangeParams(bitDepthMax, isFullRange)
        val matrix =
            GlVideoSurfaceManager.yuvColorMatrix3x3(
                when (planes.colorSpace) {
                    DecoderPluginContract.COLOR_SPACE_BT601 -> YuvColorMatrix.BT601
                    DecoderPluginContract.COLOR_SPACE_BT2020 -> YuvColorMatrix.BT2020
                    else -> YuvColorMatrix.BT709
                },
            )
        val transfer =
            when (planes.colorTransfer) {
                DecoderPluginContract.COLOR_TRANSFER_ST2084 -> YuvTransferFunction.PQ
                DecoderPluginContract.COLOR_TRANSFER_HLG -> YuvTransferFunction.HLG
                else -> YuvTransferFunction.SDR
            }

        val maxSrcX = (planes.cropLeft + planes.cropWidth - 1).coerceAtMost(planes.codedWidth - 1).coerceAtLeast(0)
        val maxSrcY = (planes.cropTop + planes.cropHeight - 1).coerceAtMost(planes.codedHeight - 1).coerceAtLeast(0)
        val maxUvX = ((planes.codedWidth + 1) / 2 - 1).coerceAtLeast(0)
        val maxUvY = ((planes.codedHeight + 1) / 2 - 1).coerceAtLeast(0)

        val srcXMap =
            IntArray(targetWidth) { dx ->
                val sx = planes.cropLeft + ((dx + 0.5) * planes.cropWidth / targetWidth).toInt()
                sx.coerceIn(planes.cropLeft, maxSrcX)
            }
        val uvXMap = IntArray(targetWidth) { dx -> (srcXMap[dx] ushr 1).coerceIn(0, maxUvX) }

        val yBuf = planes.yBuffer
        val uBuf = planes.uBuffer
        val vBuf = planes.vBuffer
        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()
        val invMax = 1f / bitDepthMax
        val m00 = matrix[0]
        val m10 = matrix[1]
        val m20 = matrix[2]
        val m01 = matrix[3]
        val m11 = matrix[4]
        val m21 = matrix[5]
        val m02 = matrix[6]
        val m12 = matrix[7]
        val m22 = matrix[8]

        val out = IntArray(targetWidth * targetHeight)
        for (dy in 0 until targetHeight) {
            val sy = (planes.cropTop + ((dy + 0.5) * planes.cropHeight / targetHeight).toInt()).coerceIn(planes.cropTop, maxSrcY)
            val uvy = (sy ushr 1).coerceIn(0, maxUvY)
            val yRowBase = sy * planes.strideY
            val uRowBase = uvy * planes.strideU
            val vRowBase = uvy * planes.strideV
            val dstRowBase = dy * targetWidth
            for (dx in 0 until targetWidth) {
                val sx = srcXMap[dx]
                val uvx = uvXMap[dx]
                val rawY = readNormalizedSample(yBuf, yLimit, yRowBase, sx, is10Bit, invMax)
                val rawU = readNormalizedSample(uBuf, uLimit, uRowBase, uvx, is10Bit, invMax)
                val rawV = readNormalizedSample(vBuf, vLimit, vRowBase, uvx, is10Bit, invMax)

                val y = (rawY - range.yOffset) * range.yScale
                val u = (rawU - range.uvOffset) * range.uvScale
                val v = (rawV - range.uvOffset) * range.uvScale

                val r = (m00 * y + m01 * u + m02 * v).coerceIn(0f, 1f)
                val g = (m10 * y + m11 * u + m12 * v).coerceIn(0f, 1f)
                val b = (m20 * y + m21 * u + m22 * v).coerceIn(0f, 1f)

                out[dstRowBase + dx] =
                    when (transfer) {
                        YuvTransferFunction.PQ -> {
                            val linR = pqToLinear(r.toDouble()) / SDR_REF_WHITE_NITS
                            val linG = pqToLinear(g.toDouble()) / SDR_REF_WHITE_NITS
                            val linB = pqToLinear(b.toDouble()) / SDR_REF_WHITE_NITS
                            toneMapBt2020LinearToArgb(linR, linG, linB)
                        }

                        YuvTransferFunction.HLG -> {
                            val sr = hlgInverseOetfChannel(r.toDouble())
                            val sg = hlgInverseOetfChannel(g.toDouble())
                            val sb = hlgInverseOetfChannel(b.toDouble())
                            val ys = 0.2627 * sr + 0.6780 * sg + 0.0593 * sb
                            val ootfGain = max(ys, 1e-5).pow(HLG_OOTF_GAMMA_MINUS_ONE) * HLG_PEAK_NITS / SDR_REF_WHITE_NITS
                            toneMapBt2020LinearToArgb(sr * ootfGain, sg * ootfGain, sb * ootfGain)
                        }

                        YuvTransferFunction.SDR -> {
                            val ri = (r * MAX_8BIT).roundToInt().coerceIn(0, MASK_BYTE)
                            val gi = (g * MAX_8BIT).roundToInt().coerceIn(0, MASK_BYTE)
                            val bi = (b * MAX_8BIT).roundToInt().coerceIn(0, MASK_BYTE)
                            ALPHA_OPAQUE or (ri shl SHIFT_RED) or (gi shl SHIFT_GREEN) or bi
                        }
                    }
            }
        }
        return out
    }

    /**
     * 按与 [GlVideoSurfaceManager] 片元着色器完全一致的数学路径执行单个 BT.2020 PQ/HLG RGB 像素的 SDR 色调映射（供单测核验）。
     *
     * @param r 归一化非线性红通道 `[0, 1]`。
     * @param g 归一化非线性绿通道 `[0, 1]`。
     * @param b 归一化非线性蓝通道 `[0, 1]`。
     * @param transfer 传递函数（[YuvTransferFunction.PQ] 或 [YuvTransferFunction.HLG]）。
     * @return 映射后的 `ARGB_8888` 像素值。
     */
    internal fun toneMapNormalizedHdrRgbToArgb(
        r: Float,
        g: Float,
        b: Float,
        transfer: YuvTransferFunction,
    ): Int {
        val rc = r.coerceIn(0f, 1f).toDouble()
        val gc = g.coerceIn(0f, 1f).toDouble()
        val bc = b.coerceIn(0f, 1f).toDouble()
        return when (transfer) {
            YuvTransferFunction.PQ ->
                toneMapBt2020LinearToArgb(
                    pqToLinear(rc) / SDR_REF_WHITE_NITS,
                    pqToLinear(gc) / SDR_REF_WHITE_NITS,
                    pqToLinear(bc) / SDR_REF_WHITE_NITS,
                )

            YuvTransferFunction.HLG -> {
                val sr = hlgInverseOetfChannel(rc)
                val sg = hlgInverseOetfChannel(gc)
                val sb = hlgInverseOetfChannel(bc)
                val ys = 0.2627 * sr + 0.6780 * sg + 0.0593 * sb
                val gain = max(ys, 1e-5).pow(HLG_OOTF_GAMMA_MINUS_ONE) * HLG_PEAK_NITS / SDR_REF_WHITE_NITS
                toneMapBt2020LinearToArgb(sr * gain, sg * gain, sb * gain)
            }

            YuvTransferFunction.SDR -> {
                val ri = (rc * MAX_8BIT).roundToInt().coerceIn(0, MASK_BYTE)
                val gi = (gc * MAX_8BIT).roundToInt().coerceIn(0, MASK_BYTE)
                val bi = (bc * MAX_8BIT).roundToInt().coerceIn(0, MASK_BYTE)
                ALPHA_OPAQUE or (ri shl SHIFT_RED) or (gi shl SHIFT_GREEN) or bi
            }
        }
    }

    @Suppress("LongParameterList") // 内联零分配读取单像素归一化样本值。
    private fun readNormalizedSample(
        buffer: ByteBuffer,
        limit: Int,
        rowBase: Int,
        x: Int,
        is10Bit: Boolean,
        invMax: Float,
    ): Float =
        if (is10Bit) {
            val pos = rowBase + (x shl 1)
            if (pos + 1 < limit) {
                val lo = buffer.get(pos).toInt() and MASK_BYTE
                val hi = buffer.get(pos + 1).toInt() and MASK_BYTE
                ((lo or (hi shl SHIFT_HIGH_BYTE)) and MASK_10BIT) * invMax
            } else {
                0f
            }
        } else {
            val pos = rowBase + x
            if (pos < limit) (buffer.get(pos).toInt() and MASK_BYTE) * invMax else 0f
        }

    private fun pqToLinear(v: Double): Double {
        val clamped = min(max(v, 0.0), 1.0)
        val p = clamped.pow(PQ_INV_M2)
        val num = max(p - PQ_C1, 0.0)
        val den = max(PQ_C2 - PQ_C3 * p, 0.0001)
        return (num / den).pow(PQ_INV_M1) * PQ_PEAK_NITS
    }

    private fun hlgInverseOetfChannel(e: Double): Double {
        val cl = min(max(e, 0.0), 1.0)
        return if (cl <= HLG_MIDPOINT) {
            (cl * cl) / HLG_LOW_DIVISOR
        } else {
            (exp((cl - HLG_C) / HLG_A) + HLG_B) / HLG_HIGH_DIVISOR
        }
    }

    private fun linearToSrgbChannel(c: Double): Double {
        val cl = min(max(c, 0.0), 1.0)
        return if (cl < SRGB_LINEAR_THRESHOLD) {
            SRGB_LOW_SLOPE * cl
        } else {
            SRGB_HIGH_SCALE * cl.pow(SRGB_INV_GAMMA) - SRGB_HIGH_OFFSET
        }
    }

    private fun toneMapBt2020LinearToArgb(
        lin2020R: Double,
        lin2020G: Double,
        lin2020B: Double,
    ): Int {
        val lin709R = max(1.6605 * lin2020R - 0.5876 * lin2020G - 0.0728 * lin2020B, 0.0)
        val lin709G = max(-0.1246 * lin2020R + 1.1329 * lin2020G - 0.0083 * lin2020B, 0.0)
        val lin709B = max(-0.0182 * lin2020R - 0.1006 * lin2020G + 1.1187 * lin2020B, 0.0)
        val lum = 0.2126 * lin709R + 0.7152 * lin709G + 0.0722 * lin709B
        val scale = 1.0 / (1.0 + lum)
        val r = (linearToSrgbChannel(lin709R * scale) * MAX_8BIT).roundToInt().coerceIn(0, MASK_BYTE)
        val g = (linearToSrgbChannel(lin709G * scale) * MAX_8BIT).roundToInt().coerceIn(0, MASK_BYTE)
        val b = (linearToSrgbChannel(lin709B * scale) * MAX_8BIT).roundToInt().coerceIn(0, MASK_BYTE)
        return ALPHA_OPAQUE or (r shl SHIFT_RED) or (g shl SHIFT_GREEN) or b
    }
}
