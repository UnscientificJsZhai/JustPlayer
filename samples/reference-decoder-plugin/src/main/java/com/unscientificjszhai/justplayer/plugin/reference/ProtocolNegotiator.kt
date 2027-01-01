package com.unscientificjszhai.justplayer.plugin.reference

import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract

/**
 * 描述一次协议主次版本、功能位与资源上限的协商结果。
 *
 * @property compatible 双方是否存在可兼容的主协议版本。
 * @property negotiatedMajor 协商达成的主版本号，不兼容时为 `0`。
 * @property negotiatedMinor 协商达成的次版本号，取双方共同支持的最小值。
 * @property negotiatedFeatures 双方共同支持的功能位按位与结果（未知功能位自动剔除）。
 * @property effectiveMaxInputBytes 协商生效的单包最大输入字节数。
 * @property effectiveMaxConcurrentSessions 协商生效的单实例最大并发会话数。
 * @property errorCode 成功时为 [DecoderPluginContract.ERROR_NONE]，否则为具体错误码。
 */
data class ProtocolNegotiationOutcome(
    val compatible: Boolean,
    val negotiatedMajor: Int,
    val negotiatedMinor: Int,
    val negotiatedFeatures: Long,
    val effectiveMaxInputBytes: Int,
    val effectiveMaxConcurrentSessions: Int,
    val errorCode: Int,
)

/**
 * 执行宿主与插件之间的确定性协议版本与能力位协商。
 *
 * 规则：主版本区间无交集时必须拒绝；有交集时选最高共同主版本，次版本取双方共同支持下限，
 * 功能位按位与，资源上限取双方允许范围的较小正值。
 */
object ProtocolNegotiator {
    /**
     * 协商宿主与插件支持的协议主次版本、功能位与资源上限。
     *
     * @param hostMinMajor 宿主支持的最低协议主版本。
     * @param hostMaxMajor 宿主支持的最高协议主版本。
     * @param hostMinor 宿主在目标主版本下的次版本号。
     * @param hostFeatures 宿主声明支持的功能位掩码。
     * @param hostMaxInputBytes 宿主允许的单包最大输入字节数。
     * @param hostMaxSessions 宿主允许的单实例最大并发会话数。
     * @param pluginMinMajor 插件支持的最低协议主版本。
     * @param pluginMaxMajor 插件支持的最高协议主版本。
     * @param pluginMinor 插件在目标主版本下的次版本号。
     * @param pluginFeatures 插件声明支持的功能位掩码。
     * @param pluginMaxInputBytes 插件允许的单包最大输入字节数。
     * @param pluginMaxSessions 插件允许的单实例最大并发会话数。
     * @return 可重复、确定性的协商结果 [ProtocolNegotiationOutcome]。
     */
    @Suppress("LongParameterList") // 完整对称地接收宿主与插件双端协商参数，避免构造额外中间对象。
    fun negotiate(
        hostMinMajor: Int,
        hostMaxMajor: Int,
        hostMinor: Int,
        hostFeatures: Long,
        hostMaxInputBytes: Int,
        hostMaxSessions: Int,
        pluginMinMajor: Int,
        pluginMaxMajor: Int,
        pluginMinor: Int,
        pluginFeatures: Long,
        pluginMaxInputBytes: Int,
        pluginMaxSessions: Int,
    ): ProtocolNegotiationOutcome {
        val validRanges =
            hostMinMajor > 0 &&
                hostMaxMajor >= hostMinMajor &&
                pluginMinMajor > 0 &&
                pluginMaxMajor >= pluginMinMajor
        val commonMinMajor = maxOf(hostMinMajor, pluginMinMajor)
        val commonMaxMajor = minOf(hostMaxMajor, pluginMaxMajor)
        if (!validRanges || commonMinMajor > commonMaxMajor) {
            return ProtocolNegotiationOutcome(
                compatible = false,
                negotiatedMajor = 0,
                negotiatedMinor = 0,
                negotiatedFeatures = 0L,
                effectiveMaxInputBytes = 0,
                effectiveMaxConcurrentSessions = 0,
                errorCode = DecoderPluginContract.ERROR_PROTOCOL_INCOMPATIBLE,
            )
        }
        val negotiatedMinor = minOf(hostMinor.coerceAtLeast(0), pluginMinor.coerceAtLeast(0))
        val negotiatedFeatures = hostFeatures and pluginFeatures
        val effectiveMaxInput = minOf(hostMaxInputBytes, pluginMaxInputBytes).coerceAtLeast(0)
        val effectiveMaxSessions = minOf(hostMaxSessions, pluginMaxSessions).coerceAtLeast(1)
        return ProtocolNegotiationOutcome(
            compatible = true,
            negotiatedMajor = commonMaxMajor,
            negotiatedMinor = negotiatedMinor,
            negotiatedFeatures = negotiatedFeatures,
            effectiveMaxInputBytes = effectiveMaxInput,
            effectiveMaxConcurrentSessions = effectiveMaxSessions,
            errorCode = DecoderPluginContract.ERROR_NONE,
        )
    }
}
