package com.unscientificjszhai.justplayer.ui.settings

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPolicy
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPreferences
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.player.plugin.ManagedPluginSnapshot
import com.unscientificjszhai.justplayer.player.plugin.PluginComponentId
import com.unscientificjszhai.justplayer.player.plugin.PluginDisplayStatus
import com.unscientificjszhai.justplayer.player.plugin.PluginPreferenceCodec
import com.unscientificjszhai.justplayer.player.plugin.PluginRuntimeCoordinator
import com.unscientificjszhai.justplayer.player.plugin.UnauthorizedPluginPreferenceRef
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 承载解码器插件管理页全部展示数据的不可变界面状态。
 *
 * @property plugins 已发现的全部第三方插件 8 态快照列表。
 * @property preferences 持久化在可备份 `AppSettings` 中的全局插件偏好。
 * @property unauthorizedReferences 换机备份恢复后检测到的本机未授权悬空插件偏好引用。
 * @property orderedAudioPlugins 按当前用户音频软解排序排列的已授权音频插件列表。
 * @property configurableAudioMimes 可配置“按音频格式首选”的规范音频 MIME 列表。
 * @property orderedVideoPlugins 按当前用户 8 位视频软解排序排列的已授权 8 位视频插件列表。
 * @property configurableVideoMimes 可配置“按视频格式首选”的规范视频 MIME 列表。
 * @property selectedComponentKey 当前查看详情的插件规范组件键，列表页为空。
 * @property pendingTrustComponentKey 正在等待用户首次信任确认弹窗的插件组件键。
 * @property pendingRevokeComponentKey 正在等待用户撤销信任确认弹窗的插件组件键。
 * @property writeFailed 最近一次写入全局设置是否失败。
 */
@Immutable
data class DecoderPluginsState(
    val plugins: List<ManagedPluginSnapshot> = emptyList(),
    val preferences: DecoderPluginPreferences = DecoderPluginPreferences(),
    val unauthorizedReferences: List<UnauthorizedPluginPreferenceRef> = emptyList(),
    val orderedAudioPlugins: List<ManagedPluginSnapshot> = emptyList(),
    val configurableAudioMimes: List<String> = emptyList(),
    val orderedVideoPlugins: List<ManagedPluginSnapshot> = emptyList(),
    val configurableVideoMimes: List<String> = emptyList(),
    val selectedComponentKey: String? = null,
    val pendingTrustComponentKey: String? = null,
    val pendingRevokeComponentKey: String? = null,
    val writeFailed: Boolean = false,
) : UiState {
    /** 当前详情面板选中的插件快照。 */
    val selectedPlugin: ManagedPluginSnapshot?
        get() = selectedComponentKey?.let { key -> plugins.firstOrNull { it.component.flattenedKey == key } }

    /** 待首次信任确认弹窗展示的目标插件快照。 */
    val pendingTrustPlugin: ManagedPluginSnapshot?
        get() = pendingTrustComponentKey?.let { key -> plugins.firstOrNull { it.component.flattenedKey == key } }

    /** 待撤销信任确认弹窗展示的目标插件快照。 */
    val pendingRevokePlugin: ManagedPluginSnapshot?
        get() = pendingRevokeComponentKey?.let { key -> plugins.firstOrNull { it.component.flattenedKey == key } }
}

/** 描述用户在解码器插件管理页与详情页发起的所有交互操作。 */
sealed interface DecoderPluginsIntent : UiIntent {
    /** 重新执行静态扫描与防备份信任库对账（不触发未授权插件绑定）。 */
    data object Refresh : DecoderPluginsIntent

    /**
     * 选中某插件查看详情或清空选中回到列表。
     *
     * @property componentKey 目标组件规范键，为空表示关闭窄屏详情。
     */
    data class SelectPlugin(
        val componentKey: String?,
    ) : DecoderPluginsIntent

    /**
     * 请求启用指定插件：未授权或签名变更时先弹出首次信任确认弹窗，已授权有效快照则直接启用。
     *
     * @property component 目标插件组件标识。
     */
    data class RequestEnable(
        val component: PluginComponentId,
    ) : DecoderPluginsIntent

    /** 取消首次信任确认弹窗（绝不触发绑定或隐式授权）。 */
    data object DismissTrustDialog : DecoderPluginsIntent

    /**
     * 用户在首次信任确认弹窗点击确认后发起防重入授权与自检。
     *
     * @property component 目标插件组件标识。
     */
    data class ConfirmTrustAndSelfCheck(
        val component: PluginComponentId,
    ) : DecoderPluginsIntent

    /**
     * 禁用已授权插件（保留身份与偏好，立即终止活跃播放会话并触发自动恢复）。
     *
     * @property component 目标插件组件标识。
     */
    data class DisablePlugin(
        val component: PluginComponentId,
    ) : DecoderPluginsIntent

    /**
     * 请求弹出撤销信任二次确认框。
     *
     * @property component 目标插件组件标识。
     */
    data class RequestRevoke(
        val component: PluginComponentId,
    ) : DecoderPluginsIntent

    /** 关闭撤销信任确认弹窗。 */
    data object DismissRevokeDialog : DecoderPluginsIntent

    /**
     * 确认撤销指定插件信任：清除本机防备份授权、同步清理可备份首选引用并终止活跃会话。
     *
     * @property component 目标插件组件标识。
     */
    data class ConfirmRevoke(
        val component: PluginComponentId,
    ) : DecoderPluginsIntent

    /**
     * 手动发起重新自检或自检解除故障隔离（仅自检通过才解除隔离，失败保持隔离）。
     *
     * @property component 目标插件组件标识。
     */
    data class RecheckPlugin(
        val component: PluginComponentId,
    ) : DecoderPluginsIntent

    /**
     * 更新全局插件选路策略。
     *
     * @property policy 目标全局策略。
     */
    data class SetPolicy(
        val policy: DecoderPluginPolicy,
    ) : DecoderPluginsIntent

    /**
     * 在音频软解插件排序中将指定插件向前（-1）或向后（+1）移动一位。
     *
     * @property componentKey 目标插件规范组件键。
     * @property delta 移动方向（`-1` 上移，`+1` 下移）。
     */
    data class MoveAudioPlugin(
        val componentKey: String,
        val delta: Int,
    ) : DecoderPluginsIntent

    /**
     * 设置指定音频 MIME 格式的首选解码后端键；传入空值表示跟随全局策略。
     *
     * @property mime 规范化小写音频 MIME。
     * @property backendKey 目标后端编码键，为空清除该格式覆盖。
     */
    data class SetAudioFormatPreferred(
        val mime: String,
        val backendKey: String?,
    ) : DecoderPluginsIntent

    /**
     * 在 8 位视频软解插件排序中将指定插件向前（-1）或向后（+1）移动一位。
     *
     * @property componentKey 目标插件规范组件键。
     * @property delta 移动方向（`-1` 上移，`+1` 下移）。
     */
    data class MoveVideoPlugin(
        val componentKey: String,
        val delta: Int,
    ) : DecoderPluginsIntent

    /**
     * 设置指定视频 MIME 格式的首选解码后端键；传入空值表示跟随全局策略。
     *
     * @property mime 规范化小写视频 MIME。
     * @property backendKey 目标后端编码键，为空清除该格式覆盖。
     */
    data class SetVideoFormatPreferred(
        val mime: String,
        val backendKey: String?,
    ) : DecoderPluginsIntent

    /** 一键清除可备份设置中所有本机未授权的悬空插件引用。 */
    data object ClearUnauthorizedReferences : DecoderPluginsIntent
}

/**
 * 协调解码器插件管理页的 MVI 状态流、防重入授权自检、偏好持久化与未授权备份引用清理。
 *
 * @param pluginCoordinator 应用级插件运行时协调器。
 * @param settingsRepository 可备份全局设置仓库。
 * @param appScope 应用级协程作用域，确保配置变更或离开页面时已确认的自检与持久化有序完成。
 */
@HiltViewModel
class DecoderPluginsViewModel
    @Inject
    constructor(
        private val pluginCoordinator: PluginRuntimeCoordinator,
        private val settingsRepository: SettingsRepository,
        @param:ApplicationScope private val appScope: CoroutineScope,
    ) : MviViewModel<DecoderPluginsState, DecoderPluginsIntent, UiEffect>(DecoderPluginsState()) {
        init {
            pluginCoordinator.refreshInstalledPlugins()
            viewModelScope.launch {
                combine(pluginCoordinator.snapshot, settingsRepository.settings) { runtime, appSettings ->
                    runtime to appSettings.advanced.pluginPreferences
                }.collect { (runtime, prefs) ->
                    val unauthorized =
                        PluginPreferenceCodec.findUnauthorizedReferences(
                            preferences = prefs,
                            authorizedComponents = runtime.authorizedComponents,
                        )
                    val orderedAudio = computeOrderedAudioPlugins(runtime.plugins, prefs.audioPluginOrder)
                    val configurableMimes = computeConfigurableAudioMimes(runtime.plugins, prefs)
                    val orderedVideo = computeOrderedVideoPlugins(runtime.plugins, prefs.videoPluginOrder)
                    val configurableVideoMimes = computeConfigurableVideoMimes(runtime.plugins, prefs)
                    updateState { current ->
                        val validSelected =
                            current.selectedComponentKey?.takeIf { key ->
                                runtime.plugins.any { it.component.flattenedKey == key }
                            }
                        current.copy(
                            plugins = runtime.plugins,
                            preferences = prefs,
                            unauthorizedReferences = unauthorized,
                            orderedAudioPlugins = orderedAudio,
                            configurableAudioMimes = configurableMimes,
                            orderedVideoPlugins = orderedVideo,
                            configurableVideoMimes = configurableVideoMimes,
                            selectedComponentKey = validSelected,
                        )
                    }
                }
            }
        }

        override fun dispatch(intent: DecoderPluginsIntent) {
            when (intent) {
                DecoderPluginsIntent.Refresh -> {
                    appScope.launch { pluginCoordinator.refreshInstalledPlugins() }
                }

                is DecoderPluginsIntent.SelectPlugin -> {
                    updateState { it.copy(selectedComponentKey = intent.componentKey) }
                }

                is DecoderPluginsIntent.RequestEnable -> handleRequestEnable(intent.component)

                DecoderPluginsIntent.DismissTrustDialog -> {
                    updateState { it.copy(pendingTrustComponentKey = null) }
                }

                is DecoderPluginsIntent.ConfirmTrustAndSelfCheck -> {
                    updateState { it.copy(pendingTrustComponentKey = null) }
                    appScope.launch { pluginCoordinator.authorizeAndSelfCheck(intent.component) }
                }

                is DecoderPluginsIntent.DisablePlugin -> {
                    pluginCoordinator.setEnabled(intent.component, enabled = false)
                }

                is DecoderPluginsIntent.RequestRevoke -> {
                    updateState { it.copy(pendingRevokeComponentKey = intent.component.flattenedKey) }
                }

                DecoderPluginsIntent.DismissRevokeDialog -> {
                    updateState { it.copy(pendingRevokeComponentKey = null) }
                }

                is DecoderPluginsIntent.ConfirmRevoke -> {
                    updateState { it.copy(pendingRevokeComponentKey = null) }
                    pluginCoordinator.revokeTrust(intent.component)
                    updatePluginPreferences { current ->
                        PluginPreferenceCodec.removePluginReferences(current, setOf(intent.component.flattenedKey))
                    }
                }

                is DecoderPluginsIntent.RecheckPlugin -> {
                    appScope.launch { pluginCoordinator.recheckAndRecover(intent.component) }
                }

                is DecoderPluginsIntent.SetPolicy -> {
                    updatePluginPreferences { it.copy(policy = intent.policy) }
                }

                is DecoderPluginsIntent.MoveAudioPlugin -> handleMoveAudioPlugin(intent.componentKey, intent.delta)

                is DecoderPluginsIntent.SetAudioFormatPreferred -> {
                    updatePluginPreferences { current ->
                        val nextMap = current.audioFormatPreferred.toMutableMap()
                        val key = intent.mime.trim().lowercase()
                        if (intent.backendKey.isNullOrBlank()) {
                            nextMap.remove(key)
                        } else {
                            nextMap[key] = intent.backendKey
                        }
                        current.copy(audioFormatPreferred = nextMap)
                    }
                }

                is DecoderPluginsIntent.MoveVideoPlugin -> handleMoveVideoPlugin(intent.componentKey, intent.delta)

                is DecoderPluginsIntent.SetVideoFormatPreferred -> {
                    updatePluginPreferences { current ->
                        val nextMap = current.videoFormatPreferred.toMutableMap()
                        val key = intent.mime.trim().lowercase()
                        if (intent.backendKey.isNullOrBlank()) {
                            nextMap.remove(key)
                        } else {
                            nextMap[key] = intent.backendKey
                        }
                        current.copy(videoFormatPreferred = nextMap)
                    }
                }

                DecoderPluginsIntent.ClearUnauthorizedReferences -> {
                    val keys = uiState.value.unauthorizedReferences.map { it.componentKey }.toSet()
                    updatePluginPreferences { current ->
                        PluginPreferenceCodec.removePluginReferences(current, keys)
                    }
                }
            }
        }

        private fun handleRequestEnable(component: PluginComponentId) {
            val item = uiState.value.plugins.firstOrNull { it.component == component } ?: return
            if (item.status == PluginDisplayStatus.CHECKING || item.status == PluginDisplayStatus.INCOMPATIBLE) return
            if (!item.isAuthorized || item.isSignatureChanged) {
                updateState { it.copy(pendingTrustComponentKey = component.flattenedKey) }
                return
            }
            if (item.isQuarantined) {
                appScope.launch { pluginCoordinator.recheckAndRecover(component) }
                return
            }
            val enabledDirectly = pluginCoordinator.setEnabled(component, enabled = true)
            if (!enabledDirectly) {
                appScope.launch { pluginCoordinator.authorizeAndSelfCheck(component) }
            }
        }

        private fun handleMoveAudioPlugin(
            componentKey: String,
            delta: Int,
        ) {
            val currentList = uiState.value.orderedAudioPlugins.map { it.component.flattenedKey }.toMutableList()
            val idx = currentList.indexOf(componentKey)
            val targetIdx = idx + delta
            if (idx < 0 || targetIdx !in currentList.indices) return
            currentList.removeAt(idx)
            currentList.add(targetIdx, componentKey)
            updatePluginPreferences { it.copy(audioPluginOrder = currentList) }
        }

        private fun handleMoveVideoPlugin(
            componentKey: String,
            delta: Int,
        ) {
            val currentList = uiState.value.orderedVideoPlugins.map { it.component.flattenedKey }.toMutableList()
            val idx = currentList.indexOf(componentKey)
            val targetIdx = idx + delta
            if (idx < 0 || targetIdx !in currentList.indices) return
            currentList.removeAt(idx)
            currentList.add(targetIdx, componentKey)
            updatePluginPreferences { it.copy(videoPluginOrder = currentList) }
        }

        private fun updatePluginPreferences(transform: (DecoderPluginPreferences) -> DecoderPluginPreferences) {
            appScope.launch {
                try {
                    settingsRepository.update { current ->
                        current.copy(
                            advanced =
                                current.advanced.copy(
                                    pluginPreferences = transform(current.advanced.pluginPreferences),
                                ),
                        )
                    }
                    updateState { it.copy(writeFailed = false) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    updateState { it.copy(writeFailed = true) }
                }
            }
        }

        private fun computeOrderedAudioPlugins(
            plugins: List<ManagedPluginSnapshot>,
            savedOrder: List<String>,
        ): List<ManagedPluginSnapshot> {
            val orderIdx = savedOrder.withIndex().associate { it.value to it.index }
            return plugins
                .filter { plugin ->
                    plugin.isAuthorized &&
                        plugin.verifiedSnapshot?.codecs?.any { it.mediaType == DecoderPluginContract.MEDIA_TYPE_AUDIO } == true
                }.sortedWith(
                    compareBy<ManagedPluginSnapshot>(
                        { orderIdx[it.component.flattenedKey] ?: Int.MAX_VALUE },
                        { it.component.flattenedKey },
                    ),
                )
        }

        private fun computeConfigurableAudioMimes(
            plugins: List<ManagedPluginSnapshot>,
            prefs: DecoderPluginPreferences,
        ): List<String> {
            val verifiedMimes =
                plugins
                    .asSequence()
                    .filter { it.isAuthorized }
                    .flatMap { it.verifiedSnapshot?.codecs.orEmpty().asSequence() }
                    .filter { it.mediaType == DecoderPluginContract.MEDIA_TYPE_AUDIO }
                    .map { it.mimeType.lowercase() }
            val configuredMimes = prefs.audioFormatPreferred.keys.asSequence().map { it.lowercase() }
            return (verifiedMimes + configuredMimes).distinct().sorted().toList()
        }

        private fun computeOrderedVideoPlugins(
            plugins: List<ManagedPluginSnapshot>,
            savedOrder: List<String>,
        ): List<ManagedPluginSnapshot> {
            val orderIdx = savedOrder.withIndex().associate { it.value to it.index }
            return plugins
                .filter { plugin ->
                    val snap = plugin.verifiedSnapshot
                    val hasVideoFeature =
                        snap != null &&
                            (
                                (snap.negotiatedFeatures and DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE) != 0L ||
                                    (snap.negotiatedFeatures and DecoderPluginContract.FEATURE_VIDEO_10BIT_DECODE) != 0L
                            )
                    plugin.isAuthorized &&
                        hasVideoFeature &&
                        snap.codecs.any(::supportsSupportedVideoBitDepth)
                }.sortedWith(
                    compareBy<ManagedPluginSnapshot>(
                        { orderIdx[it.component.flattenedKey] ?: Int.MAX_VALUE },
                        { it.component.flattenedKey },
                    ),
                )
        }

        private fun computeConfigurableVideoMimes(
            plugins: List<ManagedPluginSnapshot>,
            prefs: DecoderPluginPreferences,
        ): List<String> {
            val verifiedMimes =
                plugins
                    .asSequence()
                    .filter { it.isAuthorized }
                    .flatMap { it.verifiedSnapshot?.codecs.orEmpty().asSequence() }
                    .filter(::supportsSupportedVideoBitDepth)
                    .map { it.mimeType.lowercase() }
            val configuredMimes = prefs.videoFormatPreferred.keys.asSequence().map { it.lowercase() }
            return (verifiedMimes + configuredMimes).distinct().sorted().toList()
        }

        private fun supportsSupportedVideoBitDepth(
            codec: com.unscientificjszhai.justplayer.player.plugin.PluginCodecSnapshot,
        ): Boolean {
            if (codec.mediaType != DecoderPluginContract.MEDIA_TYPE_VIDEO) return false
            val has8Bit =
                (codec.supportedBitDepths and BIT_DEPTH_8_MASK) != 0 &&
                    (codec.supportedPixelFormats and (1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P)) != 0
            val has10Bit =
                (codec.supportedBitDepths and BIT_DEPTH_10_MASK) != 0 &&
                    (codec.supportedPixelFormats and (1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE)) != 0
            return has8Bit || has10Bit
        }

        /** 声明视频 8/10 位深筛选掩码常量。 */
        private companion object {
            const val BIT_DEPTH_8_MASK = 1 shl 8
            const val BIT_DEPTH_10_MASK = 1 shl 10
        }
    }
