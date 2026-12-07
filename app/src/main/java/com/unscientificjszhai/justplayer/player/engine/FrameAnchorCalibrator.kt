package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 表示底层渲染表面像素坐标系下的非空视频内容裁剪区域。
 *
 * @property left 裁剪区域左边界像素坐标，含该像素。
 * @property top 裁剪区域顶边界像素坐标，含该像素。
 * @property right 裁剪区域右边界像素坐标，不含该像素。
 * @property bottom 裁剪区域底边界像素坐标，不含该像素。
 */
internal data class PixelBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * 记录屏幕缩略图与候选解码帧在整体与局部高差异区域上的像素偏差得分。
 *
 * @property meanAbsDiff 经过通道线性仿射对齐后的有效区域每通道平均绝对误差。
 * @property topPatchDiff 将有效区域分块后差异最大的若干网格块的平均每通道误差。
 */
internal data class FrameSimilarityScore(
    val meanAbsDiff: Double,
    val topPatchDiff: Double,
)

/**
 * 记录单个候选帧在扣除跨候选静态基线误差后的残差与干净区域匹配得分。
 *
 * @property ptsUs 候选帧呈现时间戳，单位为微秒。
 * @property cleanHalfDiff 未扣基线前误差最小的一半网格块均值，用于排除与视频完全无关的屏幕画面。
 * @property residualMean 扣除每块最小静态基线后的全图残差均值。
 * @property residualTopPatch 扣除每块最小静态基线后差异最大的若干块残差均值。
 */
private data class CandidateResidualScore(
    val ptsUs: Long,
    val cleanHalfDiff: Double,
    val residualMean: Double,
    val residualTopPatch: Double,
)

/**
 * 参与暂停画面定位的像素尺寸。
 *
 * @property width 宽度，单位像素。
 * @property height 高度，单位像素。
 */
internal data class PixelDimensions(val width: Int, val height: Int) {
    val valid: Boolean get() = width > 0 && height > 0
}

/**
 * 为暂停后首次进入逐帧查看提供与平台视图解耦的视频裁剪计算和像素级初始锚点校准逻辑。
 */
internal object FrameAnchorCalibrator {
    /** 像素锚点校准使用的缩略图宽度，单位为像素。 */
    const val THUMB_WIDTH = 192

    /** 像素锚点校准使用的缩略图高度，单位为像素。 */
    const val THUMB_HEIGHT = 108

    private const val WIDE_ASPECT_RATIO = 16f / 9f
    private const val CLASSIC_ASPECT_RATIO = 4f / 3f
    private const val MIN_SAMPLE_SIDE = 16
    private const val RED_LUMA_WEIGHT = 3
    private const val GREEN_LUMA_WEIGHT = 6
    private const val LUMA_WEIGHT_SUM = RED_LUMA_WEIGHT + GREEN_LUMA_WEIGHT + 1
    private const val PERCENT_SCALE = 100
    private const val RGB_CHANNEL_COUNT = 3
    private const val PATCH_RESIDUAL_WEIGHT = 0.75
    private const val MEAN_RESIDUAL_WEIGHT = 0.25
    private const val EDGE_MARGIN_PX = 4
    private const val UNIFORM_LUMA_RANGE_THRESHOLD = 12
    private const val PATCH_GRID_COLS = 12
    private const val PATCH_GRID_ROWS = 8
    private const val TOP_PATCH_COUNT = 8
    private const val CENTER_BAND_TOP_PERCENT = 20
    private const val CENTER_BAND_BOTTOM_PERCENT = 78
    private const val MIN_STD_FOR_GAIN = 4.0
    private const val MIN_CHANNEL_GAIN = 0.75
    private const val MAX_CHANNEL_GAIN = 1.35
    private const val MAX_CLEAN_HALF_DIFF = 26.0
    private const val RESIDUAL_TOP_PATCH_MARGIN = 2.5
    private const val RESIDUAL_MEAN_MARGIN = 0.8
    private const val RESIDUAL_IMPROVEMENT_RATIO = 0.65

    /**
     * 按视频显示尺寸与缩放模式计算视频画面在 `Surface` 像素坐标系中的可见内容区域，用于截帧时剥离黑边。
     *
     * @param view 视频视图的布局尺寸。
     * @param surface 底层表面缓冲区尺寸。
     * @param video 计入旋转和像素宽高比后的视频显示尺寸。
     * @param mode 当前应用的画面比例或缩放模式。
     * @param zoom 额外画面缩放倍率，默认 `1f`。
     * @return 完全位于表面内部的视频内容区域；铺满表面、越界或尺寸无效时返回空。
     */
    fun computeVideoCaptureBounds(
        view: PixelDimensions,
        surface: PixelDimensions,
        video: PixelDimensions,
        mode: VideoScaleMode,
        zoom: Float = 1f,
    ): PixelBounds? {
        if (!view.valid || !surface.valid || !video.valid) return null
        val (viewWidth, viewHeight) = view
        val (surfaceWidth, surfaceHeight) = surface
        val (videoWidth, videoHeight) = video
        val clampedZoom = zoom.coerceIn(0.25f, 4.0f)
        val ratio =
            when (mode) {
                VideoScaleMode.FIT_SCREEN -> viewWidth.toFloat() / viewHeight.toFloat()
                VideoScaleMode.RATIO_16_9 -> WIDE_ASPECT_RATIO
                VideoScaleMode.RATIO_4_3 -> CLASSIC_ASPECT_RATIO
                else -> videoWidth.toFloat() / videoHeight.toFloat()
            }
        val fitHeight = minOf(viewHeight.toFloat(), viewWidth / ratio)
        val displayHeight =
            when (mode) {
                VideoScaleMode.FIT_SCREEN -> viewHeight.toFloat()
                VideoScaleMode.ORIGINAL_CENTER -> videoHeight.toFloat()
                VideoScaleMode.FILL_CROP -> maxOf(viewHeight.toFloat(), viewWidth / ratio)
                else -> fitHeight
            }
        val targetWidth = (displayHeight * ratio * clampedZoom * surfaceWidth / viewWidth).roundToInt().coerceAtLeast(1)
        val targetHeight = (displayHeight * clampedZoom * surfaceHeight / viewHeight).roundToInt().coerceAtLeast(1)
        val left = (surfaceWidth - targetWidth) / 2
        val top = (surfaceHeight - targetHeight) / 2
        val right = left + targetWidth
        val bottom = top + targetHeight
        if (left < 0 || top < 0 || right > surfaceWidth || bottom > surfaceHeight) return null
        if (left == 0 && top == 0 && right == surfaceWidth && bottom == surfaceHeight) return null
        return PixelBounds(left = left, top = top, right = right, bottom = bottom)
    }

    /**
     * 检测缩略图有效区域是否为亮度几乎一致的纯色或单调画面。
     *
     * @param pixels 按行优先排列的 ARGB 像素数组。
     * @param width 图像宽度，单位为像素。
     * @param height 图像高度，单位为像素。
     * @return 当有效区域亮度极差小于阈值或尺寸无效时返回真。
     */
    fun isUniformPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
    ): Boolean {
        if (width < MIN_SAMPLE_SIDE || height < MIN_SAMPLE_SIDE || pixels.size < width * height) return true
        val xStart = EDGE_MARGIN_PX
        val xEnd = width - EDGE_MARGIN_PX
        val yStart = EDGE_MARGIN_PX
        val yEnd = height - EDGE_MARGIN_PX
        var minLuma = UByte.MAX_VALUE.toInt()
        var maxLuma = 0
        for (y in yStart until yEnd step 2) {
            val rowOffset = y * width
            for (x in xStart until xEnd step 2) {
                val p = pixels[rowOffset + x]
                val r = p.red()
                val g = p.green()
                val b = p.blue()
                val luma = (r * RED_LUMA_WEIGHT + g * GREEN_LUMA_WEIGHT + b) / LUMA_WEIGHT_SUM
                if (luma < minLuma) minLuma = luma
                if (luma > maxLuma) maxLuma = luma
                if (maxLuma - minLuma >= UNIFORM_LUMA_RANGE_THRESHOLD) return false
            }
        }
        return maxLuma - minLuma < UNIFORM_LUMA_RANGE_THRESHOLD
    }

    /**
     * 在执行垂直中间带通道仿射色彩对齐后，计算屏幕缩略图与候选帧在 `12×8` 网格上的逐块每通道平均绝对误差。
     *
     * @param screenPixels 当前屏幕暂停画面的 ARGB 像素数组。
     * @param candidatePixels 候选解码帧缩放到同尺寸后的 ARGB 像素数组。
     * @param width 图像宽度，单位为像素。
     * @param height 图像高度，单位为像素。
     * @return 各网格块的每通道平均绝对误差数组；输入尺寸无效时返回空数组。
     */
    fun computePatchErrors(
        screenPixels: IntArray,
        candidatePixels: IntArray,
        width: Int,
        height: Int,
    ): DoubleArray {
        val required = width * height
        if (width <= EDGE_MARGIN_PX * 2 || height <= EDGE_MARGIN_PX * 2 ||
            screenPixels.size < required || candidatePixels.size < required
        ) {
            return DoubleArray(0)
        }
        val xStart = EDGE_MARGIN_PX
        val xEnd = width - EDGE_MARGIN_PX
        val yStart = EDGE_MARGIN_PX
        val yEnd = height - EDGE_MARGIN_PX

        val color = estimateColorCalibration(
            screenPixels,
            candidatePixels,
            width,
            height,
            PixelBounds(xStart, yStart, xEnd, yEnd),
        ) ?: return DoubleArray(0)

        val effectiveW = xEnd - xStart
        val effectiveH = yEnd - yStart
        val cols = PATCH_GRID_COLS.coerceAtMost(effectiveW).coerceAtLeast(1)
        val rows = PATCH_GRID_ROWS.coerceAtMost(effectiveH).coerceAtLeast(1)
        val patchW = effectiveW / cols
        val patchH = effectiveH / rows
        val patchScores = DoubleArray(cols * rows)
        var patchIndex = 0
        for (row in 0 until rows) {
            val pyStart = yStart + row * patchH
            val pyEnd = if (row == rows - 1) yEnd else pyStart + patchH
            for (col in 0 until cols) {
                val pxStart = xStart + col * patchW
                val pxEnd = if (col == cols - 1) xEnd else pxStart + patchW
                var patchDiff = 0.0
                var patchPixels = 0
                for (y in pyStart until pyEnd) {
                    val rowOffset = y * width
                    for (x in pxStart until pxEnd) {
                        val a = screenPixels[rowOffset + x]
                        val b = candidatePixels[rowOffset + x]
                        val predR = color.red.predict(b.red())
                        val predG = color.green.predict(b.green())
                        val predB = color.blue.predict(b.blue())
                        patchDiff +=
                            abs(a.red() - predR) +
                            abs(a.green() - predG) +
                            abs(a.blue() - predB)
                        patchPixels++
                    }
                }
                patchScores[patchIndex++] = if (patchPixels > 0) patchDiff / (patchPixels * RGB_CHANNEL_COUNT.toDouble()) else 0.0
            }
        }
        return patchScores
    }

    /**
     * 单个颜色通道中把解码帧映射到屏幕画面的亮度修正。
     *
     * @property screenMean 屏幕采样的通道均值。
     * @property decodedMean 解码帧采样的通道均值。
     * @property gain 将解码样本的通道标准差对齐到屏幕样本的倍率。
     */
    private data class ChannelCalibration(val screenMean: Double, val decodedMean: Double, val gain: Double) {
        fun predict(decoded: Int): Double = screenMean + (decoded - decodedMean) * gain
    }

    /**
     * 屏幕和解码画面之间的 RGB 色彩修正。
     *
     * @property red 红色通道修正。
     * @property green 绿色通道修正。
     * @property blue 蓝色通道修正。
     */
    private data class ColorCalibration(val red: ChannelCalibration, val green: ChannelCalibration, val blue: ChannelCalibration)

    private fun estimateColorCalibration(
        screenPixels: IntArray,
        candidatePixels: IntArray,
        width: Int,
        height: Int,
        bounds: PixelBounds,
    ): ColorCalibration? {
        val (xStart, yStart) = bounds
        val xEnd = bounds.right
        val yEnd = bounds.bottom
        // 仅在垂直中间带估计每通道均值与标准差增益，避免顶底静态播放控制栏遮罩污染色彩对齐。
        val bandYStart = (height * CENTER_BAND_TOP_PERCENT / PERCENT_SCALE).coerceIn(yStart, yEnd - 1)
        val bandYEnd = (height * CENTER_BAND_BOTTOM_PERCENT / PERCENT_SCALE).coerceIn(bandYStart + 1, yEnd)
        var sumAr = 0.0
        var sumAg = 0.0
        var sumAb = 0.0
        var sumBr = 0.0
        var sumBg = 0.0
        var sumBb = 0.0
        var bandCount = 0
        for (y in bandYStart until bandYEnd) {
            val rowOffset = y * width
            for (x in xStart until xEnd) {
                val a = screenPixels[rowOffset + x]
                val b = candidatePixels[rowOffset + x]
                sumAr += a.red()
                sumAg += a.green()
                sumAb += a.blue()
                sumBr += b.red()
                sumBg += b.green()
                sumBb += b.blue()
                bandCount++
            }
        }
        if (bandCount <= 0) return null
        val meanAr = sumAr / bandCount
        val meanAg = sumAg / bandCount
        val meanAb = sumAb / bandCount
        val meanBr = sumBr / bandCount
        val meanBg = sumBg / bandCount
        val meanBb = sumBb / bandCount

        var varAr = 0.0
        var varAg = 0.0
        var varAb = 0.0
        var varBr = 0.0
        var varBg = 0.0
        var varBb = 0.0
        for (y in bandYStart until bandYEnd) {
            val rowOffset = y * width
            for (x in xStart until xEnd) {
                val a = screenPixels[rowOffset + x]
                val b = candidatePixels[rowOffset + x]
                val dar = a.red() - meanAr
                val dag = a.green() - meanAg
                val dab = a.blue() - meanAb
                val dbr = b.red() - meanBr
                val dbg = b.green() - meanBg
                val dbb = b.blue() - meanBb
                varAr += dar * dar
                varAg += dag * dag
                varAb += dab * dab
                varBr += dbr * dbr
                varBg += dbg * dbg
                varBb += dbb * dbb
            }
        }
        val gainR = computeChannelGain(varAr, varBr, bandCount)
        val gainG = computeChannelGain(varAg, varBg, bandCount)
        val gainB = computeChannelGain(varAb, varBb, bandCount)
        return ColorCalibration(
            ChannelCalibration(meanAr, meanBr, gainR),
            ChannelCalibration(meanAg, meanBg, gainG),
            ChannelCalibration(meanAb, meanBb, gainB),
        )
    }

    /**
     * 计算屏幕缩略图与候选帧在通道线性仿射对齐后的整体误差与局部高变化网格误差。
     *
     * @param screenPixels 当前屏幕暂停画面的 ARGB 像素数组。
     * @param candidatePixels 候选解码帧缩放到同尺寸后的 ARGB 像素数组。
     * @param width 图像宽度，单位为像素。
     * @param height 图像高度，单位为像素。
     * @return 包含整体误差与局部高变化块误差的相似度得分。
     */
    fun comparePixels(
        screenPixels: IntArray,
        candidatePixels: IntArray,
        width: Int,
        height: Int,
    ): FrameSimilarityScore {
        val patches = computePatchErrors(screenPixels, candidatePixels, width, height)
        if (patches.isEmpty()) return FrameSimilarityScore(Double.MAX_VALUE, Double.MAX_VALUE)
        val sorted = patches.sortedArray()
        val topCount = TOP_PATCH_COUNT.coerceAtMost(sorted.size)
        var total = 0.0
        for (value in sorted) total += value
        var topSum = 0.0
        for (i in sorted.size - topCount until sorted.size) topSum += sorted[i]
        return FrameSimilarityScore(
            meanAbsDiff = total / sorted.size,
            topPatchDiff = topSum / topCount,
        )
    }

    /**
     * 在候选帧列表中选出与当前屏幕暂停画面最一致的帧时间戳。
     *
     * @param screenPixels 当前屏幕暂停画面的 ARGB 像素数组。
     * @param width 图像宽度，单位为像素。
     * @param height 图像高度，单位为像素。
     * @param candidates 候选帧时间戳（微秒）与对应 ARGB 像素数组的有序列表。
     * @param defaultAnchorUs 依据时钟截断补偿算出的默认锚点时间戳，单位为微秒。
     * @param requirePixelMatch 无法从候选帧中确认画面时，是否拒绝回退到时钟锚点。
     * @return 目标锚点时间戳，单位为微秒。要求像素匹配却无法确认时为空。
     */
    fun selectBestAnchorPtsUs(
        screenPixels: IntArray,
        width: Int,
        height: Int,
        candidates: List<Pair<Long, IntArray>>,
        defaultAnchorUs: Long,
        requirePixelMatch: Boolean = false,
    ): Long? {
        val fallback = defaultAnchorUs.takeUnless { requirePixelMatch }
        if (candidates.size <= 1 || isUniformPixels(screenPixels, width, height)) return fallback
        val rawPatchesByCandidate =
            candidates.mapNotNull { (pts, pixels) ->
                val patches = computePatchErrors(screenPixels, pixels, width, height)
                if (patches.isEmpty()) null else pts to patches
            }
        if (rawPatchesByCandidate.size <= 1) return fallback
        val patchCount = rawPatchesByCandidate.first().second.size
        if (rawPatchesByCandidate.any { it.second.size != patchCount }) return fallback

        // 每个网格块在所有候选帧上的最小误差代表静态遮罩（如控制栏）与跨解码器静态残余色差基线。
        val baseline =
            DoubleArray(patchCount) { p ->
                var minValue = Double.MAX_VALUE
                for ((_, patches) in rawPatchesByCandidate) {
                    val value = patches[p]
                    if (value < minValue) minValue = value
                }
                minValue
            }
        val cleanCount = (patchCount / 2).coerceAtLeast(1)
        val topCount = TOP_PATCH_COUNT.coerceAtMost(patchCount)
        val scores =
            rawPatchesByCandidate.map { (pts, patches) ->
                val sortedRaw = patches.sortedArray()
                var cleanSum = 0.0
                for (i in 0 until cleanCount) cleanSum += sortedRaw[i]

                val residuals = DoubleArray(patchCount) { p -> (patches[p] - baseline[p]).coerceAtLeast(0.0) }
                residuals.sort()
                var resTotal = 0.0
                for (value in residuals) resTotal += value
                var resTopSum = 0.0
                for (i in patchCount - topCount until patchCount) resTopSum += residuals[i]

                CandidateResidualScore(
                    ptsUs = pts,
                    cleanHalfDiff = cleanSum / cleanCount,
                    residualMean = resTotal / patchCount,
                    residualTopPatch = resTopSum / topCount,
                )
            }

        return chooseAnchor(scores, defaultAnchorUs, requirePixelMatch) ?: fallback
    }

    private fun chooseAnchor(scores: List<CandidateResidualScore>, defaultAnchorUs: Long, requirePixelMatch: Boolean): Long? {
        val ranked = scores.sortedBy { it.residualTopPatch * PATCH_RESIDUAL_WEIGHT + it.residualMean * MEAN_RESIDUAL_WEIGHT }
        val best = ranked.first()
        if (best.cleanHalfDiff >= MAX_CLEAN_HALF_DIFF) return null
        if (!requirePixelMatch && best.ptsUs == defaultAnchorUs) return null
        val comparison =
            if (requirePixelMatch) ranked[1] else scores.firstOrNull { it.ptsUs == defaultAnchorUs }
        return best.ptsUs.takeIf { comparison == null || improvesAnchor(best, comparison) }
    }

    private fun improvesAnchor(best: CandidateResidualScore, comparison: CandidateResidualScore): Boolean {
        val topPatchImproved =
            comparison.residualTopPatch - best.residualTopPatch >= RESIDUAL_TOP_PATCH_MARGIN &&
                best.residualTopPatch <= comparison.residualTopPatch * RESIDUAL_IMPROVEMENT_RATIO
        val meanImproved =
            comparison.residualMean - best.residualMean >= RESIDUAL_MEAN_MARGIN &&
                best.residualMean <= comparison.residualMean * RESIDUAL_IMPROVEMENT_RATIO
        return topPatchImproved || meanImproved
    }

    private fun Int.red() = (this ushr (2 * Byte.SIZE_BITS)).blue()

    private fun Int.green() = (this ushr Byte.SIZE_BITS).blue()

    private fun Int.blue() = this and UByte.MAX_VALUE.toInt()

    private fun computeChannelGain(
        varScreen: Double,
        varCandidate: Double,
        sampleCount: Int,
    ): Double {
        val stdCandidate = sqrt(varCandidate / sampleCount)
        if (stdCandidate <= MIN_STD_FOR_GAIN) return 1.0
        val stdScreen = sqrt(varScreen / sampleCount)
        return (stdScreen / stdCandidate).coerceIn(MIN_CHANNEL_GAIN, MAX_CHANNEL_GAIN)
    }
}
