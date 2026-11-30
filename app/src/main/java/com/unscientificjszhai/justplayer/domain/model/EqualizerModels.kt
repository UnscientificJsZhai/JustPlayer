package com.unscientificjszhai.justplayer.domain.model

import kotlinx.serialization.Serializable

/**
 * 描述十段均衡器的前置增益和各频段增益，每项均限定在 -20 至 20 dB。
 *
 * @property preAmp 作用于所有频段的前置增益，单位为 dB。
 * @property bands 按频段索引排列的十个增益值，单位为 dB。
 */
@Serializable
data class EqualizerCurve(
    val preAmp: Float = 0f,
    val bands: List<Float> = List(10) { 0f },
) {
    init {
        require(preAmp in -20f..20f && bands.size == 10 && bands.all { it in -20f..20f }) { "均衡器需要十个频段，增益范围为 -20 至 20 dB" }
    }
}

/**
 * 将可重复使用的均衡器曲线与其名称关联。
 *
 * @property name 预设的显示名称。
 * @property curve 应用该预设时使用的前置增益和十个频段增益。
 * @property builtIn 是否来自原生引擎，持久存储中的旧预设均为自定义。
 */
@Serializable
data class EqualizerPreset(
    val name: String,
    val curve: EqualizerCurve,
    @kotlinx.serialization.Transient val builtIn: Boolean = false,
)
