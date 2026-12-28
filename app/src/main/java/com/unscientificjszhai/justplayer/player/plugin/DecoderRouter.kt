package com.unscientificjszhai.justplayer.player.plugin

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPolicy
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import java.security.MessageDigest
import java.util.Locale

/**
 * 统一标识音视频解码选路中的具体后端（系统、芯片硬解、内置 FFmpeg、系统视频兜底或指定第三方隔离插件）。
 */
internal sealed interface DecoderBackendId {
    /** Android 系统 MediaCodec 音频后端。 */
    data object System : DecoderBackendId

    /** 真实芯片硬件视频解码后端（仅放行真硬解 `HardwareOnlyMediaCodecSelector`）。 */
    data object HardwareVideo : DecoderBackendId

    /** 宿主内置 LGPL-2.1 FFmpeg 软解后端（音频与视频共用）。 */
    data object BuiltinFfmpeg : DecoderBackendId

    /** 位于内置软解与插件之后的系统视频兜底后端（`FallbackSystemVideoMediaCodecSelector`）。 */
    data object FallbackSystemVideo : DecoderBackendId

    /**
     * 指定的第三方隔离解码器插件后端。
     *
     * @property component 目标插件服务组件标识。
     */
    data class Plugin(
        val component: PluginComponentId,
    ) : DecoderBackendId
}

/**
 * 单次媒体会话内按轨道与版本粒度的失败后端记录键，用于在重建 ExoPlayer 后持久避免重复命中已坏后端。
 *
 * @property trackId 稳定轨道标识（为空或未知时使用通配哨兵 [ANY_TRACK_ID]）。
 * @property backendId 失败的解码后端标识。
 * @property pluginVersionCode 插件版本号；非插件后端固定为 `0L`。
 */
internal data class FailedBackendKey(
    val trackId: String,
    val backendId: DecoderBackendId,
    val pluginVersionCode: Long = 0L,
) {
    /** 声明轨道标识尚未解析时的通配轨道键常量。 */
    internal companion object {
        internal const val ANY_TRACK_ID = "*"
    }
}

/**
 * 音频解码统一选路策略与用户偏好快照（阶段 2 供引擎与测试注入，阶段 3 衔接正式设置管理页）。
 *
 * 严格遵循优先级规则：禁用高于一切 > 当前媒体临时覆盖 > 按格式首选 > 软件音频优先/立体声下混让位 > 自动补充；
 * 多插件之间严格按用户次序、能力匹配程度与稳定组件标识确定性排序，绝不采信插件自设优先级。
 *
 * @property pluginPolicy 全局第三方插件选路策略（禁用 / 自动补充 / 插件软解优先 / 指定格式优先）。
 * @property preferSoftwareAudio 是否优先使用软件音频解码（软件层位于系统之前）。
 * @property stereoDownmixEnabled 是否开启多声道立体声下混（超过 2 声道且存在可用软解/插件时系统让位）。
 * @property disabledBackends 被显式禁用的后端集合（禁用高于一切偏好与临时覆盖）。
 * @property userPluginOrder 用户显式指定的插件先后次序列表（未在列表中的插件按信任记录优先级与组件名排在之后）。
 * @property formatPreferredBackend 按规范小写 MIME 指定的格式级首选后端映射。
 * @property sessionMediaOverride 当前媒体会话临时指定的首选后端覆盖，空值表示沿用格式/全局策略。
 */
internal data class AudioRoutingPolicy(
    val pluginPolicy: DecoderPluginPolicy = DecoderPluginPolicy.AUTO_SUPPLEMENT,
    val preferSoftwareAudio: Boolean = false,
    val stereoDownmixEnabled: Boolean = false,
    val disabledBackends: Set<DecoderBackendId> = emptySet(),
    val userPluginOrder: List<PluginComponentId> = emptyList(),
    val formatPreferredBackend: Map<String, DecoderBackendId> = emptyMap(),
    val sessionMediaOverride: DecoderBackendId? = null,
)

/**
 * 经 [DecoderRouter] 严格过滤与确定性排序后的单个候选音频插件条目。
 *
 * @property record 不可变信任记录快照。
 * @property snapshot 匹配当前安装版本的不可变能力快照。
 * @property codec 命中的编解码器能力条目。
 * @property packetFormat 宿主为该轨道规范化选定的输入封包形态常量。
 * @property preferredPcmEncoding 协商优先选用的交错 PCM 编码常量（优先 `F32LE`，回退 `S16LE`）。
 */
internal data class AudioPluginCandidate(
    val record: TrustedPluginRecord,
    val snapshot: PluginCapabilitiesSnapshot,
    val codec: PluginCodecSnapshot,
    val packetFormat: Int,
    val preferredPcmEncoding: Int,
)

/**
 * 面向单条音频轨道的统一选路结果，供 `DownmixAwareMediaCodecAudioRenderer`、`FfmpegAudioRenderer`
 * 与单一 `PluginAudioRenderer` 共享，彻底杜绝让位与误报不支持的分歧。
 *
 * @property orderedBackends 按优先级降序排列的全部健康可用后端列表。
 * @property pluginCandidates 按确定性顺序排列的全部健康可用音频插件候选列表。
 */
internal data class AudioRouteDecision(
    val orderedBackends: List<DecoderBackendId>,
    val pluginCandidates: List<AudioPluginCandidate>,
) {
    /** 当前健康候选列表的首选后端；无任何可用后端时返回空。 */
    val primaryBackend: DecoderBackendId?
        get() = orderedBackends.firstOrNull()
}

/**
 * 视频解码统一选路策略与用户偏好快照（覆盖 8 位 `YUV420P` 与 10 位 `YUV420P10LE`）。
 *
 * 默认顺序为：**真实芯片硬解 → 内置 FFmpeg 软解 → 已授权视频插件 → 系统软解兜底**；
 * `hardwareEnabled = false`（纯软解或硬解失败退避后）禁止重新选入 [DecoderBackendId.HardwareVideo]；
 * 在支持 HDR 直出的屏幕上（`hdrDisplayAvailable = true`），面对 10 位 PQ/HLG HDR 内容且系统硬解健康时，
 * 除非用户显式覆盖选择插件，否则默认优先保留 [DecoderBackendId.HardwareVideo] 系统 HDR 直出路径。
 *
 * @property pluginPolicy 全局第三方插件选路策略（禁用 / 自动补充 / 插件软解优先 / 指定格式优先）。
 * @property hardwareEnabled 当前会话是否允许真实芯片硬件视频解码。
 * @property hdrDisplayAvailable 当前物理显示设备是否支持真机 HDR10/HLG 直出。
 * @property disabledBackends 被显式禁用的视频后端集合。
 * @property userPluginOrder 用户显式指定的视频插件先后次序列表。
 * @property formatPreferredBackend 按规范小写视频 MIME 指定的格式级首选后端映射（仅 `FORMAT_PREFERRED` 下生效）。
 * @property sessionMediaOverride 当前媒体会话临时指定的视频首选后端覆盖，空值表示沿用全局策略。
 */
internal data class VideoRoutingPolicy(
    val pluginPolicy: DecoderPluginPolicy = DecoderPluginPolicy.AUTO_SUPPLEMENT,
    val hardwareEnabled: Boolean = true,
    val hdrDisplayAvailable: Boolean = false,
    val disabledBackends: Set<DecoderBackendId> = emptySet(),
    val userPluginOrder: List<PluginComponentId> = emptyList(),
    val formatPreferredBackend: Map<String, DecoderBackendId> = emptyMap(),
    val sessionMediaOverride: DecoderBackendId? = null,
)

/**
 * 经 [DecoderRouter] 严格校验与确定性排序后的单个候选视频插件条目（支持 8 位 `YUV420P` 与 10 位 `YUV420P10LE`）。
 *
 * @property record 不可变信任记录快照。
 * @property snapshot 匹配当前安装版本的不可变能力快照。
 * @property codec 命中的视频编解码器能力条目。
 * @property normalizationPlan 宿主侧初始化数据与样本封包转换规划。
 * @property targetWidth 目标视频帧宽度像素（用于预算与共享池初值估算）。
 * @property targetHeight 目标视频帧高度像素（用于预算与共享池初值估算）。
 * @property bitDepth 轨道像素位深（`8` 或 `10`）。
 */
internal data class VideoPluginCandidate(
    val record: TrustedPluginRecord,
    val snapshot: PluginCapabilitiesSnapshot,
    val codec: PluginCodecSnapshot,
    val normalizationPlan: VideoPacketNormalizationPlan,
    val targetWidth: Int,
    val targetHeight: Int,
    val bitDepth: Int,
)

/**
 * 面向单条视频轨道的统一选路结果，供芯片硬解、内置 `FfmpegVideoRenderer`、单一 `PluginVideoRenderer`
 * 与 `FallbackSystemVideoMediaCodecSelector` 共享，彻底消除让位分歧与屏蔽系统兜底。
 *
 * @property orderedBackends 按优先级降序排列的全部健康可用视频后端列表。
 * @property pluginCandidates 按确定性顺序排列的全部健康可用 8 位视频插件候选列表。
 */
internal data class VideoRouteDecision(
    val orderedBackends: List<DecoderBackendId>,
    val pluginCandidates: List<VideoPluginCandidate>,
) {
    /** 当前健康候选列表的首选视频后端；无任何可用后端时返回空。 */
    val primaryBackend: DecoderBackendId?
        get() = orderedBackends.firstOrNull()
}

/**
 * 阶段 2/4 统一音视频解码路由器。
 *
 * 严格约束：所有 `supportsFormat` 路由判定仅读取内存中的不可变能力快照与会话失败集，
 * **0 次 IPC、0 次 `PackageManager` 查询、0 次文件 I/O、0 次实际插件初始化**；
 * 加密轨道（`cryptoType != C.CRYPTO_TYPE_NONE`）一律直接拒绝进入插件候选集；
 * 阶段 4 视频路由严格仅放行 8 位（`bitDepth <= 8`）视频插件会话，10 位自动让位。
 *
 * @param eligiblePluginsProvider 提供当前已启用、自检通过且未隔离的不可变插件记录快照的回调。
 * @param policyProvider 读取当前音频选路策略的回调。
 * @param failedBackendsProvider 读取当前媒体会话已失败音频后端键集合的回调。
 * @param hasPluginCapacity 检查宿主全局共享内存与并发容量是否允许新开音频插件会话的回调。
 * @param videoPolicyProvider 读取当前视频选路策略的回调。
 * @param failedVideoBackendsProvider 读取当前媒体会话已失败视频后端键集合的回调。
 * @param hasVideoPluginCapacity 检查宿主全局共享内存预算是否足以容纳目标分辨率视频缓冲池的回调。
 */
@OptIn(UnstableApi::class)
@Suppress("LongParameterList", "TooManyFunctions") // 统一聚合音视频双轨零 IPC 选路规则与确定性排序策略。
internal class DecoderRouter(
    private val eligiblePluginsProvider: () -> List<TrustedPluginRecord>,
    private val policyProvider: () -> AudioRoutingPolicy,
    private val failedBackendsProvider: () -> Set<FailedBackendKey> = { emptySet() },
    private val hasPluginCapacity: () -> Boolean = { true },
    private val videoPolicyProvider: () -> VideoRoutingPolicy = { VideoRoutingPolicy() },
    private val failedVideoBackendsProvider: () -> Set<FailedBackendKey> = { emptySet() },
    private val hasVideoPluginCapacity: (width: Int, height: Int, bitDepth: Int) -> Boolean = { _, _, _ -> true },
) {
    /**
     * 为指定音频 [format] 筛选并按确定性规则排序全部健康可用的第三方音频插件候选。
     *
     * 排序准则严格遵循：`sessionMediaOverride`（临时覆盖）→ `formatPreferredBackend`（按格式首选）→
     * `userPluginOrder`（或宿主记录优先级）→ 能力匹配丰富度 → 稳定组件标识，
     * 拒绝任何插件自设优先级；禁用策略高于一切。
     *
     * 在 `FORMAT_PREFERRED` 策略下：若该格式既未通过按格式首选指定插件、也未通过当前媒体临时覆盖指定插件，
     * 返回空列表；一旦指定了任意插件，则将同轨其余健康插件保留在其后作为故障恢复后备。
     *
     * @param format Media3 音频轨道格式。
     * @param trackId 可选稳定轨道标识，用于过滤本媒体会话内已失败的插件后端。
     * @return 有序的 [AudioPluginCandidate] 列表；加密、不兼容、资源满或禁用时返回空列表。
     */
    fun resolveAudioPluginCandidates(
        format: Format,
        trackId: String = format.id.orEmpty(),
    ): List<AudioPluginCandidate> =
        resolveAudioPluginCandidatesInternal(
            format = format,
            trackId = trackId,
            enforceFormatPreferredGate = true,
        )

    /**
     * 列出当前音频轨道全部已授权、兼容且健康的插件候选，供播放器「当前媒体音频解码器」菜单展示。
     *
     * 仅在全局策略为 `DISABLED` 时返回空；在 `FORMAT_PREFERRED` 策略下不受当前格式是否已预设限制，
     * 以便用户临时选择同轨上的任意健康插件。
     *
     * @param format Media3 音频轨道格式。
     * @param trackId 可选稳定轨道标识，用于过滤本媒体会话内已失败的插件后端。
     * @return 有序的 [AudioPluginCandidate] 列表。
     */
    fun resolveAvailableAudioPluginsForSession(
        format: Format,
        trackId: String = format.id.orEmpty(),
    ): List<AudioPluginCandidate> =
        resolveAudioPluginCandidatesInternal(
            format = format,
            trackId = trackId,
            enforceFormatPreferredGate = false,
        )

    private fun resolveAudioPluginCandidatesInternal(
        format: Format,
        trackId: String,
        enforceFormatPreferredGate: Boolean,
    ): List<AudioPluginCandidate> {
        if (!MimeTypes.isAudio(format.sampleMimeType)) return emptyList()
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) return emptyList()
        if (!hasPluginCapacity()) return emptyList()

        val mime = format.sampleMimeType?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank) ?: return emptyList()
        val policy = policyProvider()
        // 全局禁用策略覆盖一切优先级、格式首选与临时选择
        if (policy.pluginPolicy == DecoderPluginPolicy.DISABLED) return emptyList()
        val explicitPreferredPlugin = policy.formatPreferredBackend[mime] as? DecoderBackendId.Plugin
        val explicitSessionPlugin = policy.sessionMediaOverride as? DecoderBackendId.Plugin
        if (enforceFormatPreferredGate &&
            policy.pluginPolicy == DecoderPluginPolicy.FORMAT_PREFERRED &&
            explicitPreferredPlugin == null &&
            explicitSessionPlugin == null
        ) {
            return emptyList()
        }

        val failed = failedBackendsProvider()
        val effectiveTrackId = canonicalTrackId(format, trackId)
        val hostPacketFormat = resolveHostAudioPacketFormat(mime, format)
        val userOrderIndex = policy.userPluginOrder.withIndex().associate { it.value to it.index }

        val candidates =
            eligiblePluginsProvider().mapNotNull { record ->
                val component = record.trustKey.component
                val backend = DecoderBackendId.Plugin(component)
                if (!record.enabled || backend in policy.disabledBackends) {
                    return@mapNotNull null
                }
                val snapshot = record.capabilitySnapshot ?: return@mapNotNull null
                if (snapshot.versionCode != record.installedVersionCode) return@mapNotNull null
                if (isBackendFailedForTrack(failed, effectiveTrackId, backend, snapshot.versionCode)) {
                    return@mapNotNull null
                }
                val matchedCodec =
                    matchAudioCodec(
                        format = format,
                        mime = mime,
                        hostPacketFormat = hostPacketFormat,
                        snapshot = snapshot,
                    ) ?: return@mapNotNull null
                val preferredPcm = pickPreferredPcmEncoding(matchedCodec.supportedPcmEncodings) ?: return@mapNotNull null
                AudioPluginCandidate(
                    record = record,
                    snapshot = snapshot,
                    codec = matchedCodec,
                    packetFormat = hostPacketFormat,
                    preferredPcmEncoding = preferredPcm,
                )
            }

        return candidates.sortedWith(
            compareBy<AudioPluginCandidate>(
                { candidate -> if (explicitSessionPlugin?.component == candidate.record.trustKey.component) 0 else 1 },
                { candidate -> if (explicitPreferredPlugin?.component == candidate.record.trustKey.component) 0 else 1 },
                { candidate -> userOrderIndex[candidate.record.trustKey.component] ?: Int.MAX_VALUE },
                { candidate -> candidate.record.priority },
                { candidate -> -scoreAudioCapabilityMatch(candidate, format) },
                { candidate -> candidate.record.trustKey.component.flattenedKey },
            ),
        )
    }

    /**
     * 计算单条音频轨道涵盖系统、内置 FFmpeg 与全部可用音频插件的完整统一选路决策。
     *
     * @param format Media3 音频轨道格式。
     * @param systemSupported 系统 MediaCodec 是否能解码该格式。
     * @param ffmpegSupported 内置 FFmpeg 软解库是否能解码该格式。
     * @param trackId 可选稳定轨道标识。
     * @return 统一的 [AudioRouteDecision]。
     */
    fun resolveAudioRoute(
        format: Format,
        systemSupported: Boolean,
        ffmpegSupported: Boolean,
        trackId: String = format.id.orEmpty(),
    ): AudioRouteDecision {
        val policy = policyProvider()
        val failed = failedBackendsProvider()
        val effectiveTrackId = canonicalTrackId(format, trackId)
        val mime = format.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
        val pluginCandidates = resolveAudioPluginCandidates(format, effectiveTrackId)

        val systemHealthy =
            systemSupported &&
                DecoderBackendId.System !in policy.disabledBackends &&
                !isBackendFailedForTrack(failed, effectiveTrackId, DecoderBackendId.System, 0L)
        val ffmpegHealthy =
            ffmpegSupported &&
                format.cryptoType == C.CRYPTO_TYPE_NONE &&
                DecoderBackendId.BuiltinFfmpeg !in policy.disabledBackends &&
                !isBackendFailedForTrack(failed, effectiveTrackId, DecoderBackendId.BuiltinFfmpeg, 0L)

        val pluginBackends = pluginCandidates.map { DecoderBackendId.Plugin(it.record.trustKey.component) }
        val mustYieldSystemForDownmix =
            policy.stereoDownmixEnabled &&
                format.channelCount > STEREO_CHANNELS &&
                (ffmpegHealthy || pluginBackends.isNotEmpty())

        val base = LinkedHashSet<DecoderBackendId>()
        val pluginBeforeFfmpeg = policy.pluginPolicy == DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE
        if (policy.preferSoftwareAudio || mustYieldSystemForDownmix) {
            if (pluginBeforeFfmpeg) {
                base += pluginBackends
                if (ffmpegHealthy) base += DecoderBackendId.BuiltinFfmpeg
            } else {
                if (ffmpegHealthy) base += DecoderBackendId.BuiltinFfmpeg
                base += pluginBackends
            }
            if (systemHealthy) base += DecoderBackendId.System
        } else {
            if (systemHealthy) base += DecoderBackendId.System
            if (pluginBeforeFfmpeg) {
                base += pluginBackends
                if (ffmpegHealthy) base += DecoderBackendId.BuiltinFfmpeg
            } else {
                if (ffmpegHealthy) base += DecoderBackendId.BuiltinFfmpeg
                base += pluginBackends
            }
        }

        // 按格式首选与当前媒体临时覆盖逐级提升（禁用或已失败的后端不在 base 中，自动回落至下一合法候选）
        val ordered = base.toMutableList()
        policy.formatPreferredBackend[mime]?.let { preferred ->
            promoteIfPresent(ordered, preferred)
        }
        policy.sessionMediaOverride?.let { overrideBackend ->
            promoteIfPresent(ordered, overrideBackend)
        }
        return AudioRouteDecision(orderedBackends = ordered, pluginCandidates = pluginCandidates)
    }

    /**
     * 判断指定音频渲染器面对 [format] 时是否应让位给更高优先级的健康后端。
     *
     * 一旦高优先级后端不可用或进入本会话失败集，本方法立即返回假，确保当前渲染器正常报 `FORMAT_HANDLED`
     * 而不会导致轨道误报不支持。
     *
     * @param selfBackend 当前渲染器对应的后端类型（系统、FFmpeg 或任意插件）。
     * @param format 待评估的音频格式。
     * @param systemSupported 系统 MediaCodec 是否支持该格式。
     * @param ffmpegSupported 内置 FFmpeg 是否支持该格式。
     * @param trackId 可选稳定轨道标识。
     * @return 当且仅当存在更高优先级且当前健康的替代后端时返回真。
     */
    fun shouldAudioRendererYield(
        selfBackend: DecoderBackendId,
        format: Format,
        systemSupported: Boolean,
        ffmpegSupported: Boolean,
        trackId: String = format.id.orEmpty(),
    ): Boolean {
        val decision = resolveAudioRoute(format, systemSupported, ffmpegSupported, trackId)
        val primary = decision.primaryBackend ?: return false
        return when (selfBackend) {
            DecoderBackendId.System -> primary != DecoderBackendId.System
            DecoderBackendId.BuiltinFfmpeg -> primary != DecoderBackendId.BuiltinFfmpeg
            is DecoderBackendId.Plugin -> primary !is DecoderBackendId.Plugin
            DecoderBackendId.HardwareVideo,
            DecoderBackendId.FallbackSystemVideo,
            -> false
        }
    }

    /**
     * 判断是否存在至少一个健康可用的音频插件能够解码 [format]（供立体声下混让位与插件渲染器 `supportsFormat` 使用）。
     *
     * @param format 待评估音频格式。
     * @param trackId 可选稳定轨道标识。
     * @return 存在健康可用插件候选时返回真。
     */
    fun hasEligibleAudioPlugin(
        format: Format,
        trackId: String = format.id.orEmpty(),
    ): Boolean = resolveAudioPluginCandidates(format, trackId).isNotEmpty()

    /**
     * 为指定视频 [format] 筛选并按确定性规则排序全部健康可用的 8/10 位第三方视频插件候选。
     *
     * 8 位与 10 位能力独立协商：8 位要求 `FEATURE_VIDEO_8BIT_DECODE` + `YUV420P`，
     * 10 位要求 `FEATURE_VIDEO_10BIT_DECODE` + `YUV420P10LE`（HDR 轨同时要求 `supportsHdrMetadata`）；
     * 不支持的位深（如 >10 位）或共享内存预算不足时干净过滤回退，严禁静默截断位深。
     *
     * @param format Media3 视频轨道格式。
     * @param trackId 可选稳定轨道标识。
     * @return 有序的 [VideoPluginCandidate] 列表。
     */
    fun resolveVideoPluginCandidates(
        format: Format,
        trackId: String = format.id.orEmpty(),
    ): List<VideoPluginCandidate> =
        resolveVideoPluginCandidatesInternal(
            format = format,
            trackId = trackId,
            enforceFormatPreferredGate = true,
            requireFrameStep = false,
            checkBudget = true,
        )

    /**
     * 列出当前 8/10 位视频轨道全部已授权、兼容且健康的视频插件候选，供播放器「当前媒体视频解码器」菜单展示。
     *
     * 仅在全局策略为 `DISABLED`、加密轨或超 10 位轨下返回空；在 `FORMAT_PREFERRED` 下不要求格式已预设。
     *
     * @param format Media3 视频轨道格式。
     * @param trackId 可选稳定轨道标识。
     * @return 有序的 [VideoPluginCandidate] 列表。
     */
    fun resolveAvailableVideoPluginsForSession(
        format: Format,
        trackId: String = format.id.orEmpty(),
    ): List<VideoPluginCandidate> =
        resolveVideoPluginCandidatesInternal(
            format = format,
            trackId = trackId,
            enforceFormatPreferredGate = false,
            requireFrameStep = false,
            checkBudget = true,
        )

    /**
     * 筛选独立声明支持精确逐帧（`FEATURE_FRAME_STEPPING` 且编解码器 `supportsFrameStep = true`）的健康视频插件候选。
     *
     * 严格遵循能力独立协商原则：连续播放成功绝不自动取得逐帧资格。
     *
     * @param format Media3 视频轨道格式。
     * @param trackId 可选稳定轨道标识。
     * @return 有序且均声明精确逐帧能力的 [VideoPluginCandidate] 列表。
     */
    fun resolveFrameStepPluginCandidates(
        format: Format,
        trackId: String = format.id.orEmpty(),
    ): List<VideoPluginCandidate> =
        resolveVideoPluginCandidatesInternal(
            format = format,
            trackId = trackId,
            enforceFormatPreferredGate = false,
            requireFrameStep = true,
            checkBudget = false,
        )

    @Suppress("ReturnCount", "CyclomaticComplexMethod") // 按类型、加密、8/10 位独立能力、预算与格式门控分步过滤并确定性排序。
    private fun resolveVideoPluginCandidatesInternal(
        format: Format,
        trackId: String,
        enforceFormatPreferredGate: Boolean,
        requireFrameStep: Boolean,
        checkBudget: Boolean,
    ): List<VideoPluginCandidate> {
        if (!MimeTypes.isVideo(format.sampleMimeType)) return emptyList()
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) return emptyList()
        val rawBitDepth = resolveVideoBitDepth(format)
        if (rawBitDepth > VIDEO_BIT_DEPTH_10) return emptyList()
        val effectiveBitDepth = if (rawBitDepth > VIDEO_BIT_DEPTH_8) VIDEO_BIT_DEPTH_10 else VIDEO_BIT_DEPTH_8
        val isHdrTrack = isHdrVideoFormat(format)

        val mime = format.sampleMimeType?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank) ?: return emptyList()
        val policy = videoPolicyProvider()
        if (policy.pluginPolicy == DecoderPluginPolicy.DISABLED) return emptyList()

        val explicitPreferredPlugin = policy.formatPreferredBackend[mime] as? DecoderBackendId.Plugin
        val explicitSessionPlugin = policy.sessionMediaOverride as? DecoderBackendId.Plugin
        if (enforceFormatPreferredGate &&
            policy.pluginPolicy == DecoderPluginPolicy.FORMAT_PREFERRED &&
            explicitPreferredPlugin == null &&
            explicitSessionPlugin == null
        ) {
            return emptyList()
        }

        val targetW = format.width.takeIf { it != Format.NO_VALUE && it > 0 } ?: DEFAULT_PROBE_VIDEO_WIDTH
        val targetH = format.height.takeIf { it != Format.NO_VALUE && it > 0 } ?: DEFAULT_PROBE_VIDEO_HEIGHT
        if (checkBudget && !hasVideoPluginCapacity(targetW, targetH, effectiveBitDepth)) return emptyList()

        val failed = failedVideoBackendsProvider()
        val effectiveTrackId = canonicalTrackId(format, trackId)
        val userOrderIndex = policy.userPluginOrder.withIndex().associate { it.value to it.index }
        val (parsedProfile, parsedLevel) = parseVideoProfileAndLevel(format)
        val requiredFeature =
            if (effectiveBitDepth >= VIDEO_BIT_DEPTH_10) {
                DecoderPluginContract.FEATURE_VIDEO_10BIT_DECODE
            } else {
                DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE
            }

        val candidates =
            eligiblePluginsProvider().mapNotNull { record ->
                val component = record.trustKey.component
                val backend = DecoderBackendId.Plugin(component)
                if (!record.enabled || backend in policy.disabledBackends) return@mapNotNull null
                val snapshot = record.capabilitySnapshot ?: return@mapNotNull null
                if (snapshot.versionCode != record.installedVersionCode) return@mapNotNull null
                if ((snapshot.negotiatedFeatures and requiredFeature) == 0L) {
                    return@mapNotNull null
                }
                if (requireFrameStep && (snapshot.negotiatedFeatures and DecoderPluginContract.FEATURE_FRAME_STEP) == 0L) {
                    return@mapNotNull null
                }
                if (isBackendFailedForTrack(failed, effectiveTrackId, backend, snapshot.versionCode)) return@mapNotNull null
                val matched =
                    matchVideoCodec(
                        format = format,
                        mime = mime,
                        targetW = targetW,
                        targetH = targetH,
                        bitDepth = effectiveBitDepth,
                        isHdrTrack = isHdrTrack,
                        requireFrameStep = requireFrameStep,
                        parsedProfile = parsedProfile,
                        parsedLevel = parsedLevel,
                        snapshot = snapshot,
                    ) ?: return@mapNotNull null
                VideoPluginCandidate(
                    record = record,
                    snapshot = snapshot,
                    codec = matched.first,
                    normalizationPlan = matched.second,
                    targetWidth = targetW,
                    targetHeight = targetH,
                    bitDepth = effectiveBitDepth,
                )
            }

        return candidates.sortedWith(
            compareBy<VideoPluginCandidate>(
                { candidate -> if (explicitSessionPlugin?.component == candidate.record.trustKey.component) 0 else 1 },
                { candidate -> if (explicitPreferredPlugin?.component == candidate.record.trustKey.component) 0 else 1 },
                { candidate -> userOrderIndex[candidate.record.trustKey.component] ?: Int.MAX_VALUE },
                { candidate -> candidate.record.priority },
                { candidate -> -scoreVideoCapabilityMatch(candidate) },
                { candidate -> candidate.record.trustKey.component.flattenedKey },
            ),
        )
    }

    /**
     * 计算单条视频轨道涵盖真实芯片硬解、内置 FFmpeg、全部可用 8 位视频插件与系统软解兜底的完整统一选路决策。
     *
     * @param format Media3 视频轨道格式。
     * @param hardwareSupported 真实芯片硬件解码器是否支持该轨道。
     * @param ffmpegSupported 内置 FFmpeg 软解库是否支持该轨道。
     * @param fallbackSystemSupported 系统兜底视频解码器（软解）是否支持该轨道。
     * @param trackId 可选稳定轨道标识。
     * @return 统一的 [VideoRouteDecision]。
     */
    fun resolveVideoRoute(
        format: Format,
        hardwareSupported: Boolean,
        ffmpegSupported: Boolean,
        fallbackSystemSupported: Boolean,
        trackId: String = format.id.orEmpty(),
    ): VideoRouteDecision {
        val policy = videoPolicyProvider()
        val failed = failedVideoBackendsProvider()
        val effectiveTrackId = canonicalTrackId(format, trackId)
        val mime = format.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
        val pluginCandidates = resolveVideoPluginCandidates(format, effectiveTrackId)

        val hardwareHealthy =
            policy.hardwareEnabled &&
                hardwareSupported &&
                DecoderBackendId.HardwareVideo !in policy.disabledBackends &&
                !isBackendFailedForTrack(failed, effectiveTrackId, DecoderBackendId.HardwareVideo, 0L)
        val ffmpegHealthy =
            ffmpegSupported &&
                format.cryptoType == C.CRYPTO_TYPE_NONE &&
                DecoderBackendId.BuiltinFfmpeg !in policy.disabledBackends &&
                !isBackendFailedForTrack(failed, effectiveTrackId, DecoderBackendId.BuiltinFfmpeg, 0L)
        val fallbackHealthy =
            fallbackSystemSupported &&
                DecoderBackendId.FallbackSystemVideo !in policy.disabledBackends &&
                !isBackendFailedForTrack(failed, effectiveTrackId, DecoderBackendId.FallbackSystemVideo, 0L)

        val pluginBackends = pluginCandidates.map { DecoderBackendId.Plugin(it.record.trustKey.component) }
        val isHdrTrack = isHdrVideoFormat(format)
        val explicitPreferred =
            policy.formatPreferredBackend[mime].takeIf { policy.pluginPolicy == DecoderPluginPolicy.FORMAT_PREFERRED }
        val explicitSession = policy.sessionMediaOverride
        val effectivePluginBackends =
            selectEffectiveVideoPluginBackends(
                format = format,
                pluginBackends = pluginBackends,
                explicitPreferred = explicitPreferred,
                explicitSession = explicitSession,
                hasHealthyNonPluginAlternative = hardwareHealthy || ffmpegHealthy,
            )

        val base = LinkedHashSet<DecoderBackendId>()
        if (hardwareHealthy) base += DecoderBackendId.HardwareVideo
        val pluginBeforeFfmpeg = policy.pluginPolicy == DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE
        if (pluginBeforeFfmpeg) {
            base += effectivePluginBackends
            if (ffmpegHealthy) base += DecoderBackendId.BuiltinFfmpeg
        } else {
            if (ffmpegHealthy) base += DecoderBackendId.BuiltinFfmpeg
            base += effectivePluginBackends
        }
        if (fallbackHealthy) base += DecoderBackendId.FallbackSystemVideo

        val ordered = base.toMutableList()
        // 在支持 HDR 直出的屏幕上，面对 HDR 内容且系统硬解健康时，除非用户显式覆盖选择，否则默认保留系统硬解直出
        val preserveHardwareHdrDirect =
            policy.hdrDisplayAvailable &&
                isHdrTrack &&
                hardwareHealthy &&
                explicitSession == null &&
                explicitPreferred == null
        if (!preserveHardwareHdrDirect) {
            explicitPreferred?.let { preferred ->
                promoteIfPresent(ordered, preferred)
            }
            explicitSession?.let { overrideBackend ->
                promoteIfPresent(ordered, overrideBackend)
            }
        }
        return VideoRouteDecision(orderedBackends = ordered, pluginCandidates = pluginCandidates)
    }

    private fun selectEffectiveVideoPluginBackends(
        format: Format,
        pluginBackends: List<DecoderBackendId>,
        explicitPreferred: DecoderBackendId?,
        explicitSession: DecoderBackendId?,
        hasHealthyNonPluginAlternative: Boolean,
    ): List<DecoderBackendId> {
        val isUnverifiedHighLoadVideo =
            resolveVideoBitDepth(format) >= VIDEO_BIT_DEPTH_10 ||
                format.width > FULL_HD_MAX_WIDTH ||
                format.height > FULL_HD_MAX_HEIGHT
        val userExplicitlySelectedPlugin =
            explicitSession is DecoderBackendId.Plugin ||
                explicitPreferred is DecoderBackendId.Plugin
        // 10-bit 与 4K 尚未在物理参考真机通过 1,000 帧端到端性能门槛；
        // 非用户显式指定插件且存在健康芯片硬解或内置 FFmpeg 时，默认回退至系统/内置后端。
        return if (isUnverifiedHighLoadVideo && !userExplicitlySelectedPlugin && hasHealthyNonPluginAlternative) {
            emptyList()
        } else {
            pluginBackends
        }
    }

    /**
     * 判断指定视频渲染器面对 [format] 时是否应让位给更高优先级的健康视频后端。
     *
     * @param selfBackend 当前渲染器对应的后端类型（芯片硬解、内置 FFmpeg、任意插件或系统兜底）。
     * @param format 待评估的视频轨道格式。
     * @param hardwareSupported 芯片硬解是否支持该轨道。
     * @param ffmpegSupported 内置 FFmpeg 是否支持该轨道。
     * @param fallbackSystemSupported 系统兜底是否支持该轨道。
     * @param trackId 可选稳定轨道标识。
     * @return 存在更高优先级且当前健康的替代后端时返回真。
     */
    @Suppress("LongParameterList") // 对齐全部 4 类视频候选的实时支持状态进行零 IPC 让位决策。
    fun shouldVideoRendererYield(
        selfBackend: DecoderBackendId,
        format: Format,
        hardwareSupported: Boolean,
        ffmpegSupported: Boolean,
        fallbackSystemSupported: Boolean,
        trackId: String = format.id.orEmpty(),
    ): Boolean {
        val decision = resolveVideoRoute(format, hardwareSupported, ffmpegSupported, fallbackSystemSupported, trackId)
        val primary = decision.primaryBackend ?: return false
        return when (selfBackend) {
            DecoderBackendId.HardwareVideo -> primary != DecoderBackendId.HardwareVideo
            DecoderBackendId.BuiltinFfmpeg -> primary != DecoderBackendId.BuiltinFfmpeg
            DecoderBackendId.FallbackSystemVideo -> primary != DecoderBackendId.FallbackSystemVideo
            is DecoderBackendId.Plugin -> primary !is DecoderBackendId.Plugin
            DecoderBackendId.System -> false
        }
    }

    /**
     * 判断是否存在至少一个健康可用且未失败的 8 位视频插件能够解码 [format]。
     *
     * @param format 待评估视频轨道格式。
     * @param trackId 可选稳定轨道标识。
     * @return 存在可用视频插件候选时返回真。
     */
    fun hasEligibleVideoPlugin(
        format: Format,
        trackId: String = format.id.orEmpty(),
    ): Boolean = resolveVideoPluginCandidates(format, trackId).isNotEmpty()

    @Suppress("LongParameterList", "CyclomaticComplexMethod") // 集中校验视频编解码器分辨率、8/10 位深、HDR 元数据、逐帧、封包转换与 Profile/Level。
    private fun matchVideoCodec(
        format: Format,
        mime: String,
        targetW: Int,
        targetH: Int,
        bitDepth: Int,
        isHdrTrack: Boolean,
        requireFrameStep: Boolean,
        parsedProfile: Int,
        parsedLevel: Int,
        snapshot: PluginCapabilitiesSnapshot,
    ): Pair<PluginCodecSnapshot, VideoPacketNormalizationPlan>? {
        val maxPacketLimit = snapshot.effectiveMaxInputBytes.coerceAtLeast(1)
        val requiredPacketSize = format.maxInputSize.takeIf { it != Format.NO_VALUE && it > 0 } ?: 0
        if (requiredPacketSize > maxPacketLimit) return null

        val requiredPixelFormat =
            if (bitDepth >= VIDEO_BIT_DEPTH_10) {
                DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE
            } else {
                DecoderPluginContract.PIXEL_FORMAT_YUV420P
            }

        for (codec in snapshot.codecs) {
            val basicMatch =
                codec.mediaType == DecoderPluginContract.MEDIA_TYPE_VIDEO &&
                    codec.mimeType == mime &&
                    (codec.supportedBitDepths and (1 shl bitDepth)) != 0 &&
                    (codec.supportedPixelFormats and (1 shl requiredPixelFormat)) != 0
            val hdrAndStepMatch =
                (!isHdrTrack || codec.supportsHdrMetadata) &&
                    (!requireFrameStep || codec.supportsFrameStep)
            val boundsMatch =
                (codec.maxVideoWidth <= 0 || targetW <= codec.maxVideoWidth) &&
                    (codec.maxVideoHeight <= 0 || targetH <= codec.maxVideoHeight) &&
                    requiredPacketSize <= codec.maxInputBytes
            val profileLevelMatch =
                (codec.maxVideoProfile <= 0 || parsedProfile <= 0 || parsedProfile <= codec.maxVideoProfile) &&
                    (codec.maxVideoLevel <= 0 || parsedLevel <= 0 || parsedLevel <= codec.maxVideoLevel)
            if (!basicMatch || !hdrAndStepMatch || !boundsMatch || !profileLevelMatch) {
                continue
            }
            val plan = PluginVideoPacketNormalizer.buildPlan(format, codec.supportedPacketFormats) ?: continue
            return codec to plan
        }
        return null
    }

    private fun scoreVideoCapabilityMatch(candidate: VideoPluginCandidate): Int {
        var score = 0
        if (!candidate.normalizationPlan.requiresSampleConversion) score += SCORE_NATIVE_PACKET_MATCH
        if (candidate.codec.maxVideoWidth >= UHD_WIDTH_THRESHOLD) score += SCORE_UHD_CAPABLE
        score += candidate.snapshot.negotiatedMinor.coerceAtMost(SCORE_MAX_MINOR_BONUS)
        return score
    }

    private fun matchAudioCodec(
        format: Format,
        mime: String,
        hostPacketFormat: Int,
        snapshot: PluginCapabilitiesSnapshot,
    ): PluginCodecSnapshot? {
        val allowsDeferredProbing =
            (snapshot.negotiatedFeatures and DecoderPluginContract.FEATURE_DEFERRED_FORMAT_PROBING) != 0L
        val unknownAudioParams =
            format.channelCount == Format.NO_VALUE ||
                format.channelCount <= 0 ||
                format.sampleRate == Format.NO_VALUE ||
                format.sampleRate <= 0
        if (unknownAudioParams && !allowsDeferredProbing) return null

        val maxPacketLimit = snapshot.effectiveMaxInputBytes.coerceAtLeast(1)
        val requiredPacketSize = format.maxInputSize.takeIf { it != Format.NO_VALUE && it > 0 } ?: 0
        if (requiredPacketSize > maxPacketLimit) return null

        return snapshot.codecs.firstOrNull { codec ->
            val mimeMatch = codec.mediaType == DecoderPluginContract.MEDIA_TYPE_AUDIO && codec.mimeType == mime
            val packetMatch = (codec.supportedPacketFormats and hostPacketFormat) != 0
            val channelMatch =
                format.channelCount == Format.NO_VALUE ||
                    format.channelCount <= 0 ||
                    format.channelCount <= codec.maxAudioChannels
            val sizeMatch = requiredPacketSize <= codec.maxInputBytes
            mimeMatch && packetMatch && channelMatch && sizeMatch
        }
    }

    private fun scoreAudioCapabilityMatch(
        candidate: AudioPluginCandidate,
        format: Format,
    ): Int {
        var score = 0
        val pcmMask = candidate.codec.supportedPcmEncodings
        if ((pcmMask and (1 shl DecoderPluginContract.PCM_ENCODING_F32LE)) != 0) score += SCORE_SUPPORTS_FLOAT
        if ((pcmMask and (1 shl DecoderPluginContract.PCM_ENCODING_S16LE)) != 0) score += SCORE_SUPPORTS_S16
        if (format.channelCount > STEREO_CHANNELS && candidate.codec.maxAudioChannels >= format.channelCount) {
            score += SCORE_MULTICHANNEL_MATCH
        }
        score += candidate.snapshot.negotiatedMinor.coerceAtMost(SCORE_MAX_MINOR_BONUS)
        return score
    }

    private fun promoteIfPresent(
        ordered: MutableList<DecoderBackendId>,
        target: DecoderBackendId,
    ) {
        val idx = ordered.indexOf(target)
        if (idx > 0) {
            ordered.removeAt(idx)
            ordered.add(0, target)
        }
    }

    /** 提供音频封包形态规范化、首选 PCM 编码选择与会话失败集匹配辅助方法。 */
    internal companion object {
        private const val STEREO_CHANNELS = 2
        private const val VIDEO_BIT_DEPTH_8 = 8
        private const val VIDEO_BIT_DEPTH_10 = 10
        private const val VIDEO_BIT_DEPTH_12 = 12
        private const val DEFAULT_PROBE_VIDEO_WIDTH = 1280
        private const val DEFAULT_PROBE_VIDEO_HEIGHT = 720
        private const val UHD_WIDTH_THRESHOLD = 3840
        private const val SCORE_SUPPORTS_FLOAT = 20
        private const val SCORE_SUPPORTS_S16 = 10
        private const val SCORE_MULTICHANNEL_MATCH = 15
        private const val SCORE_NATIVE_PACKET_MATCH = 20
        private const val SCORE_UHD_CAPABLE = 10
        private const val SCORE_MAX_MINOR_BONUS = 10
        private const val CODECS_PARTS_AV1_VP9_MIN = 4
        private const val CODECS_PARTS_AV1_VP9_LEVEL_MIN = 3
        private const val CODECS_PARTS_HEVC_LEVEL_MIN = 4
        private const val CODECS_BITDEPTH_INDEX = 3
        private const val CODECS_AVC_HEX_LEN = 6
        private const val CODECS_AVC_LEVEL_START = 4
        private const val RADIX_HEX = 16
        private const val AVC_PROFILE_HIGH_10 = 0x6E
        private const val AVC_PROFILE_HIGH_422 = 0x7A
        private const val AVC_PROFILE_HIGH_444 = 0xF4

        /**
         * 判断 Media3 视频 [Format] 是否为 PQ（ST.2084）或 HLG 高动态范围视频轨道。
         *
         * @param format Media3 视频轨道格式。
         * @return 轨道传递函数为 PQ 或 HLG 时返回真。
         */
        internal fun isHdrVideoFormat(format: Format): Boolean {
            val transfer = format.colorInfo?.colorTransfer ?: Format.NO_VALUE
            return transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG
        }

        /**
         * 从 Media3 [Format] 的 `colorInfo` 与 `codecs` 字符串准确推断视频像素位深。
         *
         * 阶段 4 使用该函数严格区分 8 位与 10/12 位视频，确保 10 位或 PQ/HLG 视频不会误进入 8 位视频插件管线。
         *
         * @param format Media3 视频轨道格式。
         * @return 推断的像素位深（`8`、`10` 或 `12`）。
         */
        @Suppress("ReturnCount", "CyclomaticComplexMethod") // 依次依据显式 lumaBitdepth、HDR 传递函数与 RFC 6381 codecs 字符串判定。
        internal fun resolveVideoBitDepth(format: Format): Int {
            val lumaBits = format.colorInfo?.lumaBitdepth ?: Format.NO_VALUE
            if (lumaBits > 0) return lumaBits
            val transfer = format.colorInfo?.colorTransfer ?: Format.NO_VALUE
            if (transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG) {
                return VIDEO_BIT_DEPTH_10
            }
            val codecs = format.codecs?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (codecs.isEmpty()) return VIDEO_BIT_DEPTH_8
            val parts = codecs.split('.')
            return when {
                (codecs.startsWith("av01.") || codecs.startsWith("vp09.")) && parts.size >= CODECS_PARTS_AV1_VP9_MIN -> {
                    when (parts[CODECS_BITDEPTH_INDEX].toIntOrNull()) {
                        VIDEO_BIT_DEPTH_12 -> VIDEO_BIT_DEPTH_12
                        VIDEO_BIT_DEPTH_10 -> VIDEO_BIT_DEPTH_10
                        else -> VIDEO_BIT_DEPTH_8
                    }
                }

                (codecs.startsWith("hev1.") || codecs.startsWith("hvc1.")) && parts.size >= 2 -> {
                    if (parts[1].toIntOrNull() == 2) VIDEO_BIT_DEPTH_10 else VIDEO_BIT_DEPTH_8
                }

                codecs.startsWith("avc1.") && parts.size >= 2 && parts[1].length >= 2 -> {
                    val profileHex = parts[1].substring(0, 2).toIntOrNull(RADIX_HEX) ?: 0
                    if (profileHex == AVC_PROFILE_HIGH_10 || profileHex == AVC_PROFILE_HIGH_422 || profileHex == AVC_PROFILE_HIGH_444) {
                        VIDEO_BIT_DEPTH_10
                    } else {
                        VIDEO_BIT_DEPTH_8
                    }
                }

                else -> VIDEO_BIT_DEPTH_8
            }
        }

        /**
         * 从 RFC 6381 `Format.codecs` 解析视频 Profile 与 Level 整数值（无法解析时返回 `0 to 0`）。
         *
         * @param format Media3 视频轨道格式。
         * @return `(profile, level)` 整数对。
         */
        internal fun parseVideoProfileAndLevel(format: Format): Pair<Int, Int> {
            val codecs = format.codecs?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (codecs.isEmpty()) return 0 to 0
            val parts = codecs.split('.')
            return when {
                codecs.startsWith("av01.") && parts.size >= CODECS_PARTS_AV1_VP9_LEVEL_MIN -> {
                    val profile = parts[1].toIntOrNull() ?: 0
                    val level = parts[2].takeWhile(Char::isDigit).toIntOrNull() ?: 0
                    profile to level
                }

                codecs.startsWith("vp09.") && parts.size >= CODECS_PARTS_AV1_VP9_LEVEL_MIN -> {
                    val profile = parts[1].toIntOrNull() ?: 0
                    val level = parts[2].toIntOrNull() ?: 0
                    profile to level
                }

                (codecs.startsWith("hev1.") || codecs.startsWith("hvc1.")) && parts.size >= CODECS_PARTS_HEVC_LEVEL_MIN -> {
                    val profile = parts[1].toIntOrNull() ?: 0
                    val levelToken = parts[CODECS_BITDEPTH_INDEX].dropWhile { !it.isDigit() }.toIntOrNull() ?: 0
                    profile to levelToken
                }

                codecs.startsWith("avc1.") && parts.size >= 2 && parts[1].length >= CODECS_AVC_HEX_LEN -> {
                    val profile = parts[1].substring(0, 2).toIntOrNull(RADIX_HEX) ?: 0
                    val level = parts[1].substring(CODECS_AVC_LEVEL_START, CODECS_AVC_HEX_LEN).toIntOrNull(RADIX_HEX) ?: 0
                    profile to level
                }

                else -> 0 to 0
            }
        }

        /**
         * 根据规范小写 MIME 与轨道初始化数据推断宿主向插件投递的输入封包形态常量。
         *
         * @param mime 规范化小写音频 MIME。
         * @param format 轨道格式元数据。
         * @return 对应的 [DecoderPluginContract] 封包形态位。
         */
        internal fun resolveHostAudioPacketFormat(
            mime: String,
            format: Format,
        ): Int =
            when (mime) {
                MimeTypes.AUDIO_AAC -> {
                    if (format.initializationData.isNotEmpty()) {
                        DecoderPluginContract.PACKET_FORMAT_AUDIO_SPECIFIC_CONFIG
                    } else {
                        DecoderPluginContract.PACKET_FORMAT_ADTS
                    }
                }

                else -> DecoderPluginContract.PACKET_FORMAT_RAW
            }

        /**
         * 在插件声明支持的交错 PCM 编码掩码中，优先选择 `PCM F32LE`（经宿主浮点音效链与量化桥接），
         * 否则回退至必选基础格式 `PCM S16LE`。
         *
         * @param supportedMask 插件声明支持的 PCM 编码位掩码。
         * @return 选定的编码常量；均不支持时返回空。
         */
        internal fun pickPreferredPcmEncoding(supportedMask: Int): Int? =
            when {
                (supportedMask and (1 shl DecoderPluginContract.PCM_ENCODING_F32LE)) != 0 ->
                    DecoderPluginContract.PCM_ENCODING_F32LE

                (supportedMask and (1 shl DecoderPluginContract.PCM_ENCODING_S16LE)) != 0 ->
                    DecoderPluginContract.PCM_ENCODING_S16LE

                else -> null
            }

        private const val FULL_HD_MAX_WIDTH = 1920
        private const val FULL_HD_MAX_HEIGHT = 1080
        private const val COMPOSITE_TRACK_FP_PREFIX = "fp:"
        private const val INIT_HASH_HEX_BYTES = 8
        private const val SHIFT_BYTE_3 = 24
        private const val SHIFT_BYTE_2 = 16
        private const val SHIFT_BYTE_1 = 8
        private const val BYTE_MASK = 0xFF
        private const val LOW_NIBBLE_MASK = 0x0F
        private const val NIBBLE_SHIFT = 4

        /**
         * 规范化轨道故障隔离键：仅剥离引擎内部附加的 `audio/`、`video/` 前缀，
         * 保留原始 ID 与 `#N` 区分后缀，避免把多条同 `Format.id` 轨道合并导致互相误伤。
         *
         * @param rawTrackId 原始轨道标识字符串。
         * @return 规范化后的轨道键；为空或空白时返回空字符串。
         */
        internal fun normalizeTrackFaultId(rawTrackId: String?): String {
            val trimmed = rawTrackId?.trim().orEmpty()
            if (trimmed.isEmpty() || trimmed == FailedBackendKey.ANY_TRACK_ID) return trimmed
            if (trimmed.startsWith(COMPOSITE_TRACK_FP_PREFIX)) return trimmed
            val withoutPrefix =
                when {
                    trimmed.startsWith("audio/") -> trimmed.removePrefix("audio/")
                    trimmed.startsWith("video/") -> trimmed.removePrefix("video/")
                    else -> trimmed
                }
            return withoutPrefix.trim()
        }

        /**
         * 为指定 [format] 计算稳定且跨播放器重建保持一致的复合轨道故障指纹。
         *
         * 组合规范化 `Format.id`、媒体类型、`sampleMimeType`、`codecs`、音视频核心参数（采样率/声道或宽高/位深）、
         * `language`、`label`、`roleFlags`、`selectionFlags` 以及 `initializationData` 摘要，
         * 彻底解决空 `Format.id` 重建失配以及多条重复 `Format.id` 轨道互相误伤的问题。
         *
         * @param format Media3 轨道格式对象。
         * @param explicitTrackId 可选显式轨道标识；当其本身已是复合指纹时直接复用。
         * @return 以 `fp:` 开头的稳定复合轨道故障键。
         */
        internal fun canonicalTrackId(
            format: Format,
            explicitTrackId: String? = null,
        ): String {
            val trimmedExplicit = explicitTrackId?.trim().orEmpty()
            if (trimmedExplicit.startsWith(COMPOSITE_TRACK_FP_PREFIX)) return trimmedExplicit
            val mime = format.sampleMimeType?.lowercase(Locale.ROOT).orEmpty()
            val isVideo = MimeTypes.isVideo(mime)
            val normFormatId = normalizeTrackFaultId(format.id).replace("|", "/")
            val codecs = format.codecs?.trim()?.lowercase(Locale.ROOT).orEmpty().replace("|", "/")
            val lang = format.language?.trim()?.lowercase(Locale.ROOT).orEmpty().replace("|", "/")
            val label = format.label?.trim().orEmpty().replace("|", "/")
            val coreParams =
                if (isVideo) {
                    "${format.width}x${format.height}:${resolveVideoBitDepth(format)}"
                } else {
                    "${format.sampleRate}:${format.channelCount}:${format.pcmEncoding}"
                }
            val initHash = computeInitDataDigest(format.initializationData)
            val kind = if (isVideo) "v" else "a"
            return "$COMPOSITE_TRACK_FP_PREFIX$kind|$normFormatId|$mime|$codecs|$coreParams|$lang|$label|" +
                "${format.roleFlags}|${format.selectionFlags}|$initHash"
        }

        private fun computeInitDataDigest(initData: List<ByteArray>): String {
            if (initData.isEmpty()) return "0"
            val digest = MessageDigest.getInstance("SHA-256")
            for (segment in initData) {
                val len = segment.size
                digest.update(
                    byteArrayOf(
                        (len ushr SHIFT_BYTE_3).toByte(),
                        (len ushr SHIFT_BYTE_2).toByte(),
                        (len ushr SHIFT_BYTE_1).toByte(),
                        len.toByte(),
                    ),
                )
                digest.update(segment)
            }
            val hash = digest.digest()
            return buildString(INIT_HASH_HEX_BYTES * 2) {
                for (i in 0 until INIT_HASH_HEX_BYTES) {
                    val v = hash[i].toInt() and BYTE_MASK
                    append(HEX_DIGITS[v ushr NIBBLE_SHIFT])
                    append(HEX_DIGITS[v and LOW_NIBBLE_MASK])
                }
            }
        }

        private fun extractFormatIdFromCompositeFingerprint(trackId: String): String {
            if (!trackId.startsWith(COMPOSITE_TRACK_FP_PREFIX)) return ""
            val parts = trackId.split('|')
            return if (parts.size >= 2) parts[1] else ""
        }

        private const val HEX_DIGITS = "0123456789abcdef"

        /**
         * 判断指定后端在当前媒体会话中是否已被记录为指定轨道的失败后端。
         *
         * 复合指纹键（`fp:...`）严格按完整指纹精确匹配，避免空或重复 `Format.id` 轨道互相误伤；
         * 裸槽位 ID 键（如 `"audio/1"`、`"video/1"` 或 `"1"`）兼容匹配携带相同非空 `Format.id` 的目标轨道。
         *
         * @param failed 当前会话全部已失败后端键集合。
         * @param trackId 轨道标识（支持复合指纹、带 `audio/` 或 `video/` 前缀及裸 ID）。
         * @param backendId 目标后端标识。
         * @param pluginVersionCode 目标插件版本号（非插件为 0）。
         * @return 已在本会话失败时返回真。
         */
        internal fun isBackendFailedForTrack(
            failed: Set<FailedBackendKey>,
            trackId: String,
            backendId: DecoderBackendId,
            pluginVersionCode: Long,
        ): Boolean {
            val normalizedTarget = normalizeTrackFaultId(trackId)
            val targetFormatId = extractFormatIdFromCompositeFingerprint(normalizedTarget)
            return failed.any { key ->
                if (key.backendId != backendId || key.pluginVersionCode != pluginVersionCode) {
                    return@any false
                }
                if (key.trackId == FailedBackendKey.ANY_TRACK_ID || normalizedTarget.isBlank()) {
                    return@any true
                }
                val normalizedKey = normalizeTrackFaultId(key.trackId)
                when {
                    normalizedKey.startsWith(COMPOSITE_TRACK_FP_PREFIX) -> normalizedKey == normalizedTarget
                    normalizedTarget.startsWith(COMPOSITE_TRACK_FP_PREFIX) ->
                        targetFormatId.isNotEmpty() && normalizedKey == targetFormatId
                    else -> key.trackId == trackId || normalizedKey == normalizedTarget
                }
            }
        }
    }
}
