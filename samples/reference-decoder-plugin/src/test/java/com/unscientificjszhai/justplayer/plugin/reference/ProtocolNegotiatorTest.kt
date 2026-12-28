package com.unscientificjszhai.justplayer.plugin.reference

import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证插件端握手使用的版本、功能位和资源上限协商。 */
class ProtocolNegotiatorTest {
    /**
     * 测试场景：旧插件（minor=0）与新宿主（minor=2，含未知功能位）以及新插件与旧宿主分别进行协议协商。
     * 触发操作：调用 [ProtocolNegotiator.negotiate] 传入不同主次版本组合、未知功能位与资源上限。
     * 预期结果：主版本重叠时取最高共同主版本与较低次版本，功能位按位与自动忽略未知高位，资源上限取较小值；主版本无交集时拒绝并返回 `ERROR_PROTOCOL_INCOMPATIBLE`。
     */
    @Test
    fun protocolNegotiator_negotiatesCommonMinorFeaturesAndRejectsMajorMismatch() {
        val unknownFutureBit = 1L shl 40
        val oldPluginOutcome =
            ProtocolNegotiator.negotiate(
                hostMinMajor = 1,
                hostMaxMajor = 2,
                hostMinor = 3,
                hostFeatures =
                    DecoderPluginContract.FEATURE_AUDIO_DECODE or
                        DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE or
                        unknownFutureBit,
                hostMaxInputBytes = 4 * 1024 * 1024,
                hostMaxSessions = 4,
                pluginMinMajor = 1,
                pluginMaxMajor = 1,
                pluginMinor = 1,
                pluginFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
                pluginMaxInputBytes = 1024 * 1024,
                pluginMaxSessions = 2,
            )
        assertTrue(oldPluginOutcome.compatible)
        assertEquals(1, oldPluginOutcome.negotiatedMajor)
        assertEquals(1, oldPluginOutcome.negotiatedMinor)
        assertEquals(DecoderPluginContract.FEATURE_AUDIO_DECODE, oldPluginOutcome.negotiatedFeatures)
        assertEquals(1024 * 1024, oldPluginOutcome.effectiveMaxInputBytes)
        assertEquals(2, oldPluginOutcome.effectiveMaxConcurrentSessions)
        assertEquals(DecoderPluginContract.ERROR_NONE, oldPluginOutcome.errorCode)

        val newPluginWithOldHost =
            ProtocolNegotiator.negotiate(
                hostMinMajor = 1,
                hostMaxMajor = 1,
                hostMinor = 0,
                hostFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE or DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE,
                hostMaxInputBytes = 2 * 1024 * 1024,
                hostMaxSessions = 2,
                pluginMinMajor = 1,
                pluginMaxMajor = 2,
                pluginMinor = 5,
                pluginFeatures =
                    DecoderPluginContract.FEATURE_AUDIO_DECODE or
                        DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE or
                        unknownFutureBit,
                pluginMaxInputBytes = 8 * 1024 * 1024,
                pluginMaxSessions = 8,
            )
        assertTrue(newPluginWithOldHost.compatible)
        assertEquals(1, newPluginWithOldHost.negotiatedMajor)
        assertEquals(0, newPluginWithOldHost.negotiatedMinor)
        assertEquals(
            DecoderPluginContract.FEATURE_AUDIO_DECODE or DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE,
            newPluginWithOldHost.negotiatedFeatures,
        )
        assertEquals(2 * 1024 * 1024, newPluginWithOldHost.effectiveMaxInputBytes)
        assertEquals(2, newPluginWithOldHost.effectiveMaxConcurrentSessions)

        val incompatible =
            ProtocolNegotiator.negotiate(
                hostMinMajor = 2,
                hostMaxMajor = 3,
                hostMinor = 0,
                hostFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
                hostMaxInputBytes = 1024 * 1024,
                hostMaxSessions = 1,
                pluginMinMajor = 1,
                pluginMaxMajor = 1,
                pluginMinor = 9,
                pluginFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
                pluginMaxInputBytes = 1024 * 1024,
                pluginMaxSessions = 1,
            )
        assertFalse(incompatible.compatible)
        assertEquals(DecoderPluginContract.ERROR_PROTOCOL_INCOMPATIBLE, incompatible.errorCode)
    }
}
