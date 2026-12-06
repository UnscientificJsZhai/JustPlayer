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
 * 为暂停后首次进入逐帧查看提供与平台视图解耦的视频裁剪计算和像素级初始锚点校准逻辑。
 */
internal object FrameAnchorCalibrator {
    /** 像素锚点校准使用的缩略图宽度，单位为像素。 */
    const val THUMB_WIDTH = 192

    /** 像素锚点校准使用的缩略图高度，单位为像素。 */
    const val THUMB_HEIGHT = 108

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
     * @param viewWidth 视频视图的布局宽度，单位为像素。
     * @param viewHeight 视频视图的布局高度，单位为像素。
     * @param surfaceWidth 底层表面缓冲区宽度，单位为像素。
     * @param surfaceHeight 底层表面缓冲区高度，单位为像素。
     * @param videoWidth 计入旋转和像素宽高比后的视频显示宽度。
     * @param videoHeight 计入旋转和像素宽高比后的视频显示高度。
     * @param mode 当前应用的画面比例或缩放模式。
     * @return 完全位于表面内部的视频内容区域；铺满表面、越界或尺寸无效时返回空。
     */
    fun computeVideoCaptureBounds(
        viewWidth: Int,
        viewHeight: Int,
        surfaceWidth: Int,
        surfaceHeight: Int,
        videoWidth: Int,
        videoHeight: Int,
        mode: VideoScaleMode,
    ): PixelBounds? {
        if (viewWidth <= 0 || viewHeight <= 0 || surfaceWidth <= 0 || surfaceHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) {
            return null
        }
        val ratio =
            when (mode) {
                VideoScaleMode.RATIO_16_9 -> 16f / 9f
                VideoScaleMode.RATIO_4_3 -> 4f / 3f
                else -> videoWidth.toFloat() / videoHeight.toFloat()
            }
        val fitHeight = minOf(viewHeight.toFloat(), viewWidth / ratio)
        val displayHeight =
            when (mode) {
                VideoScaleMode.ORIGINAL_CENTER -> videoHeight.toFloat()
                VideoScaleMode.FILL_CROP -> maxOf(viewHeight.toFloat(), viewWidth / ratio)
                else -> fitHeight
            }
        val targetWidth = (displayHeight * ratio * surfaceWidth / viewWidth).roundToInt().coerceAtLeast(1)
        val targetHeight = (displayHeight * surfaceHeight / viewHeight).roundToInt().coerceAtLeast(1)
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
        if (width < 16 || height < 16 || pixels.size < width * height) return true
        val xStart = EDGE_MARGIN_PX
        val xEnd = width - EDGE_MARGIN_PX
        val yStart = EDGE_MARGIN_PX
        val yEnd = height - EDGE_MARGIN_PX
        var minLuma = 255
        var maxLuma = 0
        for (y in yStart until yEnd step 2) {
            val rowOffset = y * width
            for (x in xStart until xEnd step 2) {
                val p = pixels[rowOffset + x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val luma = (r * 3 + g * 6 + b) / 10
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

        // 仅在垂直中间带估计每通道均值与标准差增益，避免顶底静态播放控制栏遮罩污染色彩对齐。
        val bandYStart = (height * CENTER_BAND_TOP_PERCENT / 100).coerceIn(yStart, yEnd - 1)
        val bandYEnd = (height * CENTER_BAND_BOTTOM_PERCENT / 100).coerceIn(bandYStart + 1, yEnd)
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
                sumAr += ((a ushr 16) and 0xFF)
                sumAg += ((a ushr 8) and 0xFF)
                sumAb += (a and 0xFF)
                sumBr += ((b ushr 16) and 0xFF)
                sumBg += ((b ushr 8) and 0xFF)
                sumBb += (b and 0xFF)
                bandCount++
            }
        }
        if (bandCount <= 0) return DoubleArray(0)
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
                val dar = ((a ushr 16) and 0xFF) - meanAr
                val dag = ((a ushr 8) and 0xFF) - meanAg
                val dab = (a and 0xFF) - meanAb
                val dbr = ((b ushr 16) and 0xFF) - meanBr
                val dbg = ((b ushr 8) and 0xFF) - meanBg
                val dbb = (b and 0xFF) - meanBb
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
                        val predR = meanAr + (((b ushr 16) and 0xFF) - meanBr) * gainR
                        val predG = meanAg + (((b ushr 8) and 0xFF) - meanBg) * gainG
                        val predB = meanAb + ((b and 0xFF) - meanBb) * gainB
                        patchDiff +=
                            abs(((a ushr 16) and 0xFF) - predR) +
                            abs(((a ushr 8) and 0xFF) - predG) +
                            abs((a and 0xFF) - predB)
                        patchPixels++
                    }
                }
                patchScores[patchIndex++] = if (patchPixels > 0) patchDiff / (patchPixels * 3.0) else 0.0
            }
        }
        return patchScores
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

        val ranked = scores.sortedBy { it.residualTopPatch * 0.75 + it.residualMean * 0.25 }
        val best = ranked.first()
        if (best.cleanHalfDiff >= MAX_CLEAN_HALF_DIFF) return fallback
        if (!requirePixelMatch && best.ptsUs == defaultAnchorUs) return fallback
        val comparison =
            if (requirePixelMatch) {
                ranked[1]
            } else {
                scores.firstOrNull { it.ptsUs == defaultAnchorUs } ?: return best.ptsUs
            }
        val topPatchImproved =
            comparison.residualTopPatch - best.residualTopPatch >= RESIDUAL_TOP_PATCH_MARGIN &&
                best.residualTopPatch <= comparison.residualTopPatch * RESIDUAL_IMPROVEMENT_RATIO
        val meanImproved =
            comparison.residualMean - best.residualMean >= RESIDUAL_MEAN_MARGIN &&
                best.residualMean <= comparison.residualMean * RESIDUAL_IMPROVEMENT_RATIO
        return if (topPatchImproved || meanImproved) best.ptsUs else fallback
    }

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
