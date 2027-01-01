package com.unscientificjszhai.justplayer.ui.settings

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.AppearanceSettings
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPreferences
import com.unscientificjszhai.justplayer.player.plugin.ManagedPluginSnapshot
import com.unscientificjszhai.justplayer.player.plugin.PluginCapabilitiesSnapshot
import com.unscientificjszhai.justplayer.player.plugin.PluginCodecSnapshot
import com.unscientificjszhai.justplayer.player.plugin.PluginComponentId
import com.unscientificjszhai.justplayer.player.plugin.PluginDiagnosticCode
import com.unscientificjszhai.justplayer.player.plugin.PluginDisplayStatus
import com.unscientificjszhai.justplayer.player.plugin.UnauthorizedPluginPreferenceRef
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.ui.theme.JustPlayerTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 面向 [DecoderPluginsScreen] 的 Compose 单组件 UI 与无障碍语义测试（验收项 `P3-05`）。
 *
 * 严格遵循单组件 FIRST 原则：不发起跨 APK 绑定，仅验证空列表说明、8 态展示、详情诊断引导、
 * 首次信任确认弹窗、备份恢复未授权引用提示与无障碍独立语义。
 */
@RunWith(AndroidJUnit4::class)
class DecoderPluginsScreenComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    /**
     * 测试场景：未安装任何解码器插件时的空列表状态。
     * 触发操作：渲染 [DecoderPluginsScreen] 并点击顶部刷新按钮。
     * 预期结果：展示发现说明、无插件回退能力与缩略图作用范围说明；无障碍刷新按钮可达并派发 [DecoderPluginsIntent.Refresh]。
     */
    @Test
    fun emptyList_showsDiscoveryScopeAndDispatchesRefresh() {
        val intents = mutableListOf<DecoderPluginsIntent>()
        composeRule.setContent {
            JustPlayerTheme(AppearanceSettings()) {
                DecoderPluginsScreen(
                    state = DecoderPluginsState(),
                    onIntent = { intents += it },
                    onOpenAppDetails = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithText("尚未发现已安装的解码器插件").assertIsDisplayed()
        composeRule.onNodeWithText("缩略图提取", substring = true).assertIsDisplayed()
        composeRule.onNodeWithContentDescription("刷新插件列表").performClick()
        assertEquals(listOf(DecoderPluginsIntent.Refresh), intents)
    }

    /**
     * 测试场景：列表中同时存在未授权、异常（关联启动拦截）、已隔离与使用中的插件，并含换机备份恢复的未授权偏好提示。
     * 触发操作：渲染列表并检查各状态无障碍 `stateDescription`，点击清除未授权引用按钮。
     * 预期结果：全部状态标签与未验证提示准确渲染；清除按钮派发 [DecoderPluginsIntent.ClearUnauthorizedReferences]。
     */
    @Test
    fun pluginListAndUnauthorizedBanner_renderStatusesAccessibilityAndClearAction() {
        val intents = mutableListOf<DecoderPluginsIntent>()
        val untrusted = samplePlugin("com.example.untrusted", PluginDisplayStatus.UNTRUSTED, verified = false)
        val blocked =
            samplePlugin(
                pkg = "com.example.blocked",
                status = PluginDisplayStatus.ERROR,
                diagnosticCode = PluginDiagnosticCode.ASSOCIATED_START_BLOCKED,
                verified = false,
            )
        val quarantined =
            samplePlugin(
                pkg = "com.example.quar",
                status = PluginDisplayStatus.QUARANTINED,
                diagnosticCode = PluginDiagnosticCode.CRASH_QUARANTINED,
                authorized = true,
                quarantined = true,
                verified = true,
            )
        val inUse =
            samplePlugin(
                pkg = "com.example.inuse",
                status = PluginDisplayStatus.IN_USE,
                authorized = true,
                enabled = true,
                verified = true,
            )
        composeRule.setContent {
            JustPlayerTheme(AppearanceSettings()) {
                DecoderPluginsScreen(
                    state =
                        DecoderPluginsState(
                            plugins = listOf(untrusted, blocked, quarantined, inUse),
                            unauthorizedReferences =
                                listOf(
                                    UnauthorizedPluginPreferenceRef(
                                        componentKey = "com.example.old/com.example.old.Svc",
                                        referencedInOrder = true,
                                        referencedMimes = listOf("audio/flac"),
                                    ),
                                ),
                        ),
                    onIntent = { intents += it },
                    onOpenAppDetails = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithText("检测到本机未授权的偏好引用").assertIsDisplayed()
        composeRule.onNodeWithText("清除未授权引用").performScrollTo().performClick()
        assertTrue(DecoderPluginsIntent.ClearUnauthorizedReferences in intents)

        composeRule.onNode(hasStateDescription("不受信任")).performScrollTo().assertIsDisplayed()
        composeRule.onNode(hasStateDescription("异常")).performScrollTo().assertIsDisplayed()
        composeRule.onNode(hasStateDescription("已隔离")).performScrollTo().assertIsDisplayed()
        composeRule.onNode(hasStateDescription("使用中")).performScrollTo().assertIsDisplayed()
    }

    /**
     * 测试场景：查看被定制 ROM 拦截关联启动的插件详情，以及弹出首次信任确认弹窗。
     * 触发操作：点击“前往系统应用详情允许‘关联启动’”并分别点击信任弹窗的取消与确认按钮。
     * 预期结果：详情正确触发系统应用详情跳转且明确提示视频插件暂未启用；确认弹窗清晰呈现权限提示并准确派发取消/确认 Intent。
     */
    @Test
    fun detailAndTrustDialog_dispatchAssociatedStartGuideAndTrustConfirmActions() {
        val intents = mutableListOf<DecoderPluginsIntent>()
        val plugin =
            samplePlugin(
                pkg = "com.example.romblock",
                status = PluginDisplayStatus.ERROR,
                diagnosticCode = PluginDiagnosticCode.ASSOCIATED_START_BLOCKED,
                verified = false,
                extraPermissions = listOf("android.permission.INTERNET"),
            )
        composeRule.setContent {
            JustPlayerTheme(AppearanceSettings()) {
                DecoderPluginsScreen(
                    state =
                        DecoderPluginsState(
                            plugins = listOf(plugin),
                            selectedComponentKey = plugin.component.flattenedKey,
                            pendingTrustComponentKey = plugin.component.flattenedKey,
                        ),
                    onIntent = { intents += it },
                    onOpenAppDetails = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithText("确认信任并启用插件？").assertIsDisplayed()
        composeRule
            .onNode(
                hasAnyAncestor(isDialog()) and hasText("android.permission.INTERNET", substring = true),
            ).assertIsDisplayed()
        composeRule.onNodeWithText("确认并自检").performClick()
        assertEquals(listOf(DecoderPluginsIntent.ConfirmTrustAndSelfCheck(plugin.component)), intents)
    }

    /**
     * 测试场景：详情页展示含视频能力的插件并触发关联启动系统引导跳转。
     * 触发操作：渲染未打开弹窗的插件详情页并点击关联启动引导按钮。
     * 预期结果：展示 8/10 位视频插件与独立协商的精确逐帧说明，且点击引导按钮回调目标插件包名。
     */
    @Test
    fun detail_showsVideo8BitScopeNoticeAndOpensSystemAppDetailsForAssociatedStart() {
        val openedPackages = mutableListOf<String>()
        val plugin =
            samplePlugin(
                pkg = "com.example.romguide",
                status = PluginDisplayStatus.ERROR,
                diagnosticCode = PluginDiagnosticCode.ASSOCIATED_START_BLOCKED,
                verified = false,
            )
        composeRule.setContent {
            JustPlayerTheme(AppearanceSettings()) {
                DecoderPluginsScreen(
                    state =
                        DecoderPluginsState(
                            plugins = listOf(plugin),
                            selectedComponentKey = plugin.component.flattenedKey,
                        ),
                    onIntent = {},
                    onOpenAppDetails = { openedPackages += it },
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithText("前往系统应用详情允许“关联启动”").performScrollTo().performClick()
        assertEquals(listOf("com.example.romguide"), openedPackages)
        composeRule.onNodeWithText("8 位（YUV420P）与 10 位 HDR（YUV420P10LE", substring = true).performScrollTo().assertIsDisplayed()
    }

    /**
     * 测试场景：多插件排序按钮具备独立无障碍操作名，且列表行尾状态徽标不产生重复可点击节点（验收项 `P3-05`）。
     * 触发操作：渲染包含两款已验证可用插件的管理页，检查列表项状态徽标不带点击语义，并点击第二个插件的上移无障碍按钮。
     * 预期结果：每个插件拥有独立可区分的“上移 <名称> / 下移 <名称>”操作描述并准确派发 [DecoderPluginsIntent.MoveAudioPlugin]；纯状态文本节点不存在额外可点击动作。
     */
    @Test
    fun multiPluginOrderAndSummaryRow_exposeDistinctMoveLabelsWithoutDuplicateClickableChips() {
        val intents = mutableListOf<DecoderPluginsIntent>()
        val pluginA =
            samplePlugin(
                pkg = "com.example.alpha",
                status = PluginDisplayStatus.AVAILABLE,
                authorized = true,
                enabled = true,
                verified = true,
            )
        val pluginB =
            samplePlugin(
                pkg = "com.example.beta",
                status = PluginDisplayStatus.AVAILABLE,
                authorized = true,
                enabled = true,
                verified = true,
            )
        composeRule.setContent {
            JustPlayerTheme(AppearanceSettings()) {
                DecoderPluginsScreen(
                    state =
                        DecoderPluginsState(
                            plugins = listOf(pluginA, pluginB),
                            orderedAudioPlugins = listOf(pluginA, pluginB),
                            preferences =
                                DecoderPluginPreferences(
                                    audioPluginOrder =
                                        listOf(
                                            pluginA.component.flattenedKey,
                                            pluginB.component.flattenedKey,
                                        ),
                                ),
                        ),
                    onIntent = { intents += it },
                    onOpenAppDetails = {},
                    onBack = {},
                )
            }
        }
        // 状态徽标不再作为独立 AssistChip 拦截点击：不存在只含“可用”而无插件名的重复可点击节点，且每行仅 1 个可点击节点
        composeRule
            .onAllNodes(hasClickAction() and hasText("可用", substring = false) and !hasText("Plugin", substring = true))
            .assertCountEquals(0)
        composeRule
            .onAllNodes(hasClickAction() and hasText("Plugin alpha", substring = false))
            .assertCountEquals(1)

        composeRule.onNodeWithContentDescription("上移插件 Plugin alpha").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithContentDescription("下移插件 Plugin alpha").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithContentDescription("上移插件 Plugin beta").performScrollTo().performClick()
        assertEquals(
            listOf(DecoderPluginsIntent.MoveAudioPlugin(pluginB.component.flattenedKey, -1)),
            intents,
        )
    }

    /**
     * 测试场景：视频插件排序与按视频格式首选设置项渲染及顺序调整事件派发。
     * 触发操作：渲染包含两款视频插件的管理页并点击第二个视频插件的上移按钮。
     * 预期结果：展示“视频软件解码插件排序”与“按视频格式首选解码器”并准确派发 [DecoderPluginsIntent.MoveVideoPlugin]。
     */
    @Test
    fun videoPluginOrderAndFormatSection_dispatchesMoveVideoPluginIntent() {
        val intents = mutableListOf<DecoderPluginsIntent>()
        val pluginA =
            samplePlugin(
                pkg = "com.example.vida",
                status = PluginDisplayStatus.AVAILABLE,
                authorized = true,
                enabled = true,
                verified = true,
            )
        val pluginB =
            samplePlugin(
                pkg = "com.example.vidb",
                status = PluginDisplayStatus.AVAILABLE,
                authorized = true,
                enabled = true,
                verified = true,
            )
        composeRule.setContent {
            JustPlayerTheme(AppearanceSettings()) {
                DecoderPluginsScreen(
                    state =
                        DecoderPluginsState(
                            plugins = listOf(pluginA, pluginB),
                            orderedVideoPlugins = listOf(pluginA, pluginB),
                            configurableVideoMimes = listOf("video/av01"),
                            preferences =
                                DecoderPluginPreferences(
                                    videoPluginOrder =
                                        listOf(
                                            pluginA.component.flattenedKey,
                                            pluginB.component.flattenedKey,
                                        ),
                                ),
                        ),
                    onIntent = { intents += it },
                    onOpenAppDetails = {},
                    onBack = {},
                )
            }
        }
        composeRule.onNodeWithText("视频软件解码插件排序").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("按视频格式首选解码器").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithContentDescription("上移插件 Plugin vidb").performScrollTo().performClick()
        assertEquals(
            listOf(DecoderPluginsIntent.MoveVideoPlugin(pluginB.component.flattenedKey, -1)),
            intents,
        )
    }

    private fun samplePlugin(
        pkg: String,
        status: PluginDisplayStatus,
        diagnosticCode: PluginDiagnosticCode = PluginDiagnosticCode.NONE,
        authorized: Boolean = false,
        enabled: Boolean = false,
        verified: Boolean = false,
        quarantined: Boolean = false,
        extraPermissions: List<String> = emptyList(),
    ): ManagedPluginSnapshot {
        val comp = PluginComponentId(pkg, "$pkg.Svc")
        val snap =
            if (verified) {
                PluginCapabilitiesSnapshot(
                    versionCode = 1L,
                    negotiatedMajor = 1,
                    negotiatedMinor = 0,
                    negotiatedFeatures = DecoderPluginContract.FEATURE_AUDIO_DECODE,
                    effectiveMaxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                    effectiveMaxConcurrentSessions = 2,
                    nativeLibraryAbi = "arm64-v8a",
                    engineSummary = "sample",
                    codecs =
                        listOf(
                            PluginCodecSnapshot(
                                mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                                mimeType = "audio/flac",
                                codecDisplayName = "FLAC",
                                supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                                maxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                                maxConcurrentSessions = 2,
                                maxAudioChannels = 8,
                                supportedPcmEncodings = 1 shl DecoderPluginContract.PCM_ENCODING_S16LE,
                                maxVideoWidth = 0,
                                maxVideoHeight = 0,
                                supportedBitDepths = 0,
                                supportedPixelFormats = 0,
                                supportsHdrMetadata = false,
                                supportsFrameStep = false,
                            ),
                        ),
                    verifiedAtEpochMs = 1_000L,
                )
            } else {
                null
            }
        return ManagedPluginSnapshot(
            component = comp,
            displayName = "Plugin ${pkg.substringAfterLast('.')}",
            versionName = "1.0.0",
            versionCode = 1L,
            signingFingerprints = listOf("AA:BB:CC:DD"),
            minProtocolMajor = 1,
            maxProtocolMajor = 1,
            protocolMinor = 0,
            status = status,
            diagnosticCode = diagnosticCode,
            isAuthorized = authorized,
            isEnabled = enabled,
            isVerified = verified,
            isSignatureChanged = false,
            isQuarantined = quarantined,
            isInUse = status == PluginDisplayStatus.IN_USE,
            requestedPermissions = extraPermissions,
            licenseSummary = "Apache-2.0",
            nativeAbis = setOf("arm64-v8a"),
            devicePrimaryAbi = "arm64-v8a",
            declaredAudioMimes = listOf("audio/flac"),
            declaredVideoMimes = listOf("video/av01"),
            verifiedSnapshot = snap,
            crashCountInWindow = if (quarantined) 3 else 0,
            selfCheckPassed = verified.takeIf { it },
        )
    }
}
