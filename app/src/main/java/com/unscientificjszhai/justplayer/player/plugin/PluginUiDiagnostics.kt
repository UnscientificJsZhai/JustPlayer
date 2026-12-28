package com.unscientificjszhai.justplayer.player.plugin

import androidx.annotation.StringRes
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPolicy
import com.unscientificjszhai.justplayer.domain.model.DecoderPluginPreferences
import java.util.Locale

/**
 * 插件管理列表对外展示的 8 种规范运行状态（对齐阶段 3.1 规范）。
 */
enum class PluginDisplayStatus {
    /** 已获本机信任但已被用户禁用（保留身份与排序偏好）。 */
    DISABLED,

    /** 正在执行跨包隔离绑定、握手与能力自检。 */
    CHECKING,

    /** 已授权、自检通过且未隔离，可随时参与播放选路。 */
    AVAILABLE,

    /** 当前正被活跃播放会话使用中。 */
    IN_USE,

    /** 协议主版本、ABI、16 KB 页对齐或服务配置不满足宿主安全要求。 */
    INCOMPATIBLE,

    /** 尚未在本机获得信任授权，或签名指纹发生变化已被撤销旧信任。 */
    UNTRUSTED,

    /** 最近一次绑定、握手、关联启动或原生自检失败。 */
    ERROR,

    /** 滚动 10 分钟内连续 3 次崩溃或出现非法共享描述符，已自动隔离。 */
    QUARANTINED,
}

/**
 * 宿主向界面与日志输出的脱敏可读诊断分类。
 *
 * 严格遵循安全边界：所有面向用户的文案均来自宿主静态资源映射，
 * 绝不直接透传第三方插件返回的原始错误文本、本地路径或凭据。
 */
enum class PluginDiagnosticCode {
    /** 无异常。 */
    NONE,

    /** 缺少当前设备主 ABI 原生库。 */
    MISSING_ABI,

    /** Android 15+ 16 KB 内存页未对齐导致原生库无法安全加载。 */
    UNALIGNED_16KB_PAGE,

    /** `bindIsolatedService` 返回 `false`，常见于定制 ROM 拦截跨应用“关联启动”。 */
    ASSOCIATED_START_BLOCKED,

    /** 绑定等待或协议握手超时（可能因插件无响应或系统拦截关联启动）。 */
    HANDSHAKE_TIMEOUT,

    /** 签名证书 SHA-256 指纹发生变化，旧信任已自动撤销。 */
    SIGNATURE_CHANGED,

    /** 协议主版本与当前宿主不兼容。 */
    PROTOCOL_INCOMPATIBLE,

    /** 插件服务未导出、非隔离进程、挂载阻塞权限或组件已禁用。 */
    SERVICE_MISCONFIGURED,

    /** 插件原生解码器自检失败或隔离进程在握手期间意外退出。 */
    NATIVE_SELF_CHECK_FAILED,

    /** 滚动 10 分钟内累计 3 次独立会话崩溃或无进展超时，已自动隔离。 */
    CRASH_QUARANTINED,

    /** 远端回传越界或非法共享内存描述符，已立即隔离。 */
    INVALID_DESCRIPTOR_QUARANTINED,

    /** 同签名版本升级，旧能力快照已失效待重新自检。 */
    VERSION_UPDATED_RECHECK_REQUIRED,

    /** 播放运行期发生异常并已触发宿主自动恢复。 */
    RUNTIME_DECODE_FAILED,
}

/**
 * 换机备份恢复后在可备份 [DecoderPluginPreferences] 中发现的本机未授权插件引用记录。
 *
 * @property componentKey 引用的插件组件规范键（`packageName/className`）。
 * @property referencedInOrder 是否存在于音频软解排序列表中。
 * @property referencedMimes 引用了该未授权插件的音频格式 MIME 集合。
 */
data class UnauthorizedPluginPreferenceRef(
    val componentKey: String,
    val referencedInOrder: Boolean,
    val referencedMimes: List<String>,
)

/**
 * 面向第三方插件名称与标签的净化与防冒充工具。
 *
 * 限制展示长度、剔除控制字符/零宽字符/双向重排字符，并剥离冒充宿主/系统验证状态的诱导词，
 * 防止恶意或粗制插件通过名称误导用户认为其已通过官方或系统认证。
 */
internal object PluginLabelSanitizer {
    internal const val MAX_DISPLAY_NAME_LENGTH = 32
    internal const val MAX_LICENSE_LENGTH = 64

    private val BIDI_AND_CONTROL_REGEX = Regex("[\\p{Cc}\\p{Cf}\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]+")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SPOOF_TOKENS_REGEX =
        Regex(
            pattern =
                "(\\[|\\(|【)?\\s*(官方认证|官方验证|系统认证|系统已验证|已验证|已认证|受信任|安全认证|" +
                    "official\\s*verified|system\\s*verified|verified|trusted|certified)\\s*(\\]|\\)|】)?",
            option = RegexOption.IGNORE_CASE,
        )

    /**
     * 净化第三方插件展示名称，限制长度并移除冒充系统验证状态的诱导词。
     *
     * @param rawName 插件清单或包信息声明的原始名称。
     * @param fallbackPackage 净化结果为空时使用的包名兜底值。
     * @return 安全、有界且无控制字符的可展示插件名称。
     */
    fun sanitizeDisplayName(
        rawName: String?,
        fallbackPackage: String,
    ): String {
        val cleaned =
            rawName
                .orEmpty()
                .replace(BIDI_AND_CONTROL_REGEX, " ")
                .replace(SPOOF_TOKENS_REGEX, " ")
                .replace(WHITESPACE_REGEX, " ")
                .trim()
        val candidate = cleaned.ifBlank { fallbackPackage.substringAfterLast('.').ifBlank { fallbackPackage } }
        return if (candidate.length > MAX_DISPLAY_NAME_LENGTH) {
            candidate.take(MAX_DISPLAY_NAME_LENGTH - 1) + "…"
        } else {
            candidate
        }
    }

    /**
     * 净化许可证摘要等静态辅助文本，防止换行注入与超长撑破布局。
     *
     * @param rawText 原始静态文本。
     * @param maxLength 允许的最大字符长度。
     * @return 净化并截断后的单行安全文本。
     */
    fun sanitizeMetadataText(
        rawText: String?,
        maxLength: Int = MAX_LICENSE_LENGTH,
    ): String {
        val cleaned =
            rawText
                .orEmpty()
                .replace(BIDI_AND_CONTROL_REGEX, " ")
                .replace(WHITESPACE_REGEX, " ")
                .trim()
        return if (cleaned.length > maxLength) {
            cleaned.take(maxLength - 1) + "…"
        } else {
            cleaned
        }
    }

    /**
     * 将 64 位小写十六进制 SHA-256 指纹格式化为便于人工比对的分组大写指纹。
     *
     * @param sha256Hex 原始 64 字符十六进制摘要。
     * @return 每 2 位冒号分隔的大写摘要字符串。
     */
    fun formatFingerprint(sha256Hex: String): String {
        val hex = sha256Hex.trim().uppercase(Locale.ROOT)
        if (hex.length <= 2) return hex
        return hex.chunked(2).joinToString(":")
    }
}

/**
 * 负责将插件内部合规问题、绑定错误、故障原因映射为宿主脱敏 [PluginDiagnosticCode] 与可展示字符串资源。
 */
internal object PluginDiagnosticsMapper {
    /**
     * 根据静态合规问题集合判定最优先展示的诊断分类。
     *
     * @param issues 静态合规问题集合。
     * @return 最高优先级的 [PluginDiagnosticCode]。
     */
    fun fromComplianceIssues(issues: Set<PluginComplianceIssue>): PluginDiagnosticCode =
        when {
            issues.isEmpty() -> PluginDiagnosticCode.NONE
            PluginComplianceIssue.MISSING_ABI in issues -> PluginDiagnosticCode.MISSING_ABI
            PluginComplianceIssue.UNALIGNED_16KB_NATIVE_LIB in issues -> PluginDiagnosticCode.UNALIGNED_16KB_PAGE
            PluginComplianceIssue.PROTOCOL_MAJOR_INCOMPATIBLE in issues -> PluginDiagnosticCode.PROTOCOL_INCOMPATIBLE
            PluginComplianceIssue.SIGNATURE_UNAVAILABLE in issues -> PluginDiagnosticCode.SIGNATURE_CHANGED
            else -> PluginDiagnosticCode.SERVICE_MISCONFIGURED
        }

    /**
     * 将绑定或握手失败原因映射为宿主脱敏诊断分类。
     *
     * @param reason 绑定与握手失败枚举。
     * @return 对应的 [PluginDiagnosticCode]。
     */
    fun fromBindFailure(reason: PluginBindFailureReason): PluginDiagnosticCode =
        when (reason) {
            PluginBindFailureReason.ABI_OR_PAGE_ALIGNMENT_ERROR -> PluginDiagnosticCode.UNALIGNED_16KB_PAGE
            PluginBindFailureReason.ASSOCIATED_START_BLOCKED -> PluginDiagnosticCode.ASSOCIATED_START_BLOCKED
            PluginBindFailureReason.HANDSHAKE_TIMEOUT -> PluginDiagnosticCode.HANDSHAKE_TIMEOUT
            PluginBindFailureReason.SIGNATURE_MISMATCH -> PluginDiagnosticCode.SIGNATURE_CHANGED
            PluginBindFailureReason.PROTOCOL_INCOMPATIBLE -> PluginDiagnosticCode.PROTOCOL_INCOMPATIBLE
            PluginBindFailureReason.NATIVE_SELF_CHECK_OR_PROCESS_DIED -> PluginDiagnosticCode.NATIVE_SELF_CHECK_FAILED
            PluginBindFailureReason.RESOURCE_EXHAUSTED -> PluginDiagnosticCode.RUNTIME_DECODE_FAILED
            PluginBindFailureReason.COMPONENT_CHANGED_BEFORE_BIND,
            PluginBindFailureReason.UNTRUSTED_OR_DISABLED,
            PluginBindFailureReason.INVALID_ARGUMENT,
            -> PluginDiagnosticCode.SERVICE_MISCONFIGURED
        }

    /**
     * 将持久化在信任记录中的脱敏内部原因标识映射为宿主枚举分类（绝不直接输出原始文本）。
     *
     * @param rawReason 内部记录的失败键。
     * @param isQuarantined 当前是否处于隔离冷却期。
     * @return 规范化后的 [PluginDiagnosticCode]。
     */
    fun fromStoredFailureReason(
        rawReason: String?,
        isQuarantined: Boolean,
    ): PluginDiagnosticCode {
        val key = rawReason.orEmpty()
        return when {
            key.contains("invalid_descriptor", ignoreCase = true) -> PluginDiagnosticCode.INVALID_DESCRIPTOR_QUARANTINED
            isQuarantined -> PluginDiagnosticCode.CRASH_QUARANTINED
            key.contains("ASSOCIATED_START_BLOCKED", ignoreCase = true) -> PluginDiagnosticCode.ASSOCIATED_START_BLOCKED
            key.contains("HANDSHAKE_TIMEOUT", ignoreCase = true) -> PluginDiagnosticCode.HANDSHAKE_TIMEOUT
            key.contains("PROTOCOL_INCOMPATIBLE", ignoreCase = true) -> PluginDiagnosticCode.PROTOCOL_INCOMPATIBLE
            key.contains("ABI_OR_PAGE_ALIGNMENT_ERROR", ignoreCase = true) -> PluginDiagnosticCode.UNALIGNED_16KB_PAGE
            key.contains("NATIVE_SELF_CHECK", ignoreCase = true) -> PluginDiagnosticCode.NATIVE_SELF_CHECK_FAILED
            key.contains("SIGNATURE_MISMATCH", ignoreCase = true) -> PluginDiagnosticCode.SIGNATURE_CHANGED
            key.isNotBlank() -> PluginDiagnosticCode.RUNTIME_DECODE_FAILED
            else -> PluginDiagnosticCode.NONE
        }
    }

    /**
     * 判断指定诊断码是否应向用户展示“前往系统应用详情开启关联启动”的可执行引导。
     *
     * @param code 脱敏诊断分类。
     * @return 为关联启动拦截或握手超时时返回真。
     */
    fun needsAssociatedStartGuide(code: PluginDiagnosticCode): Boolean =
        code == PluginDiagnosticCode.ASSOCIATED_START_BLOCKED ||
            code == PluginDiagnosticCode.HANDSHAKE_TIMEOUT

    /**
     * 返回 [PluginDiagnosticCode] 对应的宿主本地化可读提示文案资源。
     *
     * @param code 脱敏诊断分类。
     * @return 字符串资源 ID，无异常返回空。
     */
    @StringRes
    fun messageRes(code: PluginDiagnosticCode): Int? =
        when (code) {
            PluginDiagnosticCode.NONE -> null
            PluginDiagnosticCode.MISSING_ABI -> R.string.plugin_diag_missing_abi
            PluginDiagnosticCode.UNALIGNED_16KB_PAGE -> R.string.plugin_diag_unaligned_16kb
            PluginDiagnosticCode.ASSOCIATED_START_BLOCKED -> R.string.plugin_diag_associated_start_blocked
            PluginDiagnosticCode.HANDSHAKE_TIMEOUT -> R.string.plugin_diag_handshake_timeout
            PluginDiagnosticCode.SIGNATURE_CHANGED -> R.string.plugin_diag_signature_changed
            PluginDiagnosticCode.PROTOCOL_INCOMPATIBLE -> R.string.plugin_diag_protocol_incompatible
            PluginDiagnosticCode.SERVICE_MISCONFIGURED -> R.string.plugin_diag_service_misconfigured
            PluginDiagnosticCode.NATIVE_SELF_CHECK_FAILED -> R.string.plugin_diag_native_self_check_failed
            PluginDiagnosticCode.CRASH_QUARANTINED -> R.string.plugin_diag_crash_quarantined
            PluginDiagnosticCode.INVALID_DESCRIPTOR_QUARANTINED -> R.string.plugin_diag_invalid_descriptor
            PluginDiagnosticCode.VERSION_UPDATED_RECHECK_REQUIRED -> R.string.plugin_diag_version_updated
            PluginDiagnosticCode.RUNTIME_DECODE_FAILED -> R.string.plugin_diag_runtime_failed
        }
}

/**
 * 负责在可备份 [DecoderPluginPreferences] 与运行时 [AudioRoutingPolicy] 之间转换编码键，
 * 并检测换机备份恢复后缺失本机授权的悬空插件引用。
 */
internal object PluginPreferenceCodec {
    internal const val BACKEND_KEY_SYSTEM = "system"
    internal const val BACKEND_KEY_HARDWARE_VIDEO = "hardware"
    internal const val BACKEND_KEY_FFMPEG = "ffmpeg"
    internal const val BACKEND_KEY_FALLBACK_SYSTEM_VIDEO = "fallback_system"
    internal const val BACKEND_KEY_PLUGIN_PREFIX = "plugin:"

    /**
     * 将 [PluginComponentId] 编码为可备份的偏好后端键。
     *
     * @param component 插件组件标识。
     * @return `plugin:<packageName>/<className>` 形式键。
     */
    fun encodePluginBackendKey(component: PluginComponentId): String = "$BACKEND_KEY_PLUGIN_PREFIX${component.flattenedKey}"

    /**
     * 将 [DecoderBackendId] 编码为可备份或会话级字符串键。
     *
     * @param backend 后端标识。
     * @return 字符串编码键。
     */
    fun encodeBackendKey(backend: DecoderBackendId): String =
        when (backend) {
            DecoderBackendId.System -> BACKEND_KEY_SYSTEM
            DecoderBackendId.HardwareVideo -> BACKEND_KEY_HARDWARE_VIDEO
            DecoderBackendId.BuiltinFfmpeg -> BACKEND_KEY_FFMPEG
            DecoderBackendId.FallbackSystemVideo -> BACKEND_KEY_FALLBACK_SYSTEM_VIDEO
            is DecoderBackendId.Plugin -> encodePluginBackendKey(backend.component)
        }

    /**
     * 解析规范组件键（`packageName/className`）为 [PluginComponentId]。
     *
     * @param flattenedKey 原始组件键字符串。
     * @return 合法时返回 [PluginComponentId]，否则返回空。
     */
    fun parseComponentKey(flattenedKey: String): PluginComponentId? {
        val trimmed = flattenedKey.trim()
        val slash = trimmed.indexOf('/')
        if (slash <= 0 || slash >= trimmed.lastIndex) return null
        val pkg = trimmed.substring(0, slash)
        val cls = trimmed.substring(slash + 1)
        return if (pkg.isNotBlank() && cls.isNotBlank() && '/' !in cls) {
            PluginComponentId(pkg, cls)
        } else {
            null
        }
    }

    /**
     * 解析可备份或会话级后端键为 [DecoderBackendId]。
     *
     * @param rawKey 原始编码键字符串。
     * @return 解析成功的 [DecoderBackendId]，未知格式返回空。
     */
    fun parseBackendKey(rawKey: String?): DecoderBackendId? {
        val key = rawKey?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return when {
            key == BACKEND_KEY_SYSTEM -> DecoderBackendId.System
            key == BACKEND_KEY_HARDWARE_VIDEO -> DecoderBackendId.HardwareVideo
            key == BACKEND_KEY_FFMPEG -> DecoderBackendId.BuiltinFfmpeg
            key == BACKEND_KEY_FALLBACK_SYSTEM_VIDEO -> DecoderBackendId.FallbackSystemVideo
            key.startsWith(BACKEND_KEY_PLUGIN_PREFIX) ->
                parseComponentKey(key.removePrefix(BACKEND_KEY_PLUGIN_PREFIX))?.let(DecoderBackendId::Plugin)

            else -> null
        }
    }

    /**
     * 将可备份全局插件偏好、音频软解偏好与当前媒体临时覆盖合并为 [AudioRoutingPolicy]。
     *
     * 未在 [authorizedComponents] 中获得本机授权的插件引用会被静默忽略，绝不产生隐式激活，
     * 由 [DecoderRouter] 自动回落至下一合法候选。
     *
     * @param preferences 可备份插件偏好快照。
     * @param preferSoftwareAudio 是否开启“优先使用软件解码音频”。
     * @param stereoDownmixEnabled 是否开启多声道立体声下混。
     * @param authorizedComponents 本机 `noBackupFilesDir` 已授权的组件标识集合。
     * @param sessionOverrideKey 当前媒体会话临时选择的后端键，空值表示沿用全局策略。
     * @return 可直接供 [DecoderRouter] 使用的 [AudioRoutingPolicy]。
     */
    fun toAudioRoutingPolicy(
        preferences: DecoderPluginPreferences,
        preferSoftwareAudio: Boolean,
        stereoDownmixEnabled: Boolean,
        authorizedComponents: Set<PluginComponentId>,
        sessionOverrideKey: String? = null,
    ): AudioRoutingPolicy {
        val order =
            preferences.audioPluginOrder
                .mapNotNull(::parseComponentKey)
                .filter { it in authorizedComponents }
        val formatMap =
            if (preferences.policy == DecoderPluginPolicy.FORMAT_PREFERRED) {
                preferences.audioFormatPreferred
                    .entries
                    .mapNotNull { (mime, rawBackend) ->
                        val parsed = parseBackendKey(rawBackend) ?: return@mapNotNull null
                        if (parsed is DecoderBackendId.Plugin && parsed.component !in authorizedComponents) {
                            return@mapNotNull null
                        }
                        mime.lowercase(Locale.ROOT) to parsed
                    }.toMap()
            } else {
                emptyMap()
            }
        val sessionOverride =
            parseBackendKey(sessionOverrideKey)?.takeUnless {
                it is DecoderBackendId.Plugin && it.component !in authorizedComponents
            }
        return AudioRoutingPolicy(
            pluginPolicy = preferences.policy,
            preferSoftwareAudio = preferSoftwareAudio,
            stereoDownmixEnabled = stereoDownmixEnabled,
            userPluginOrder = order,
            formatPreferredBackend = formatMap,
            sessionMediaOverride = sessionOverride,
        )
    }

    /**
     * 将可备份全局插件偏好、当前会话硬件开关与视频临时覆盖合并为 [VideoRoutingPolicy]。
     *
     * 未在本机获得授权的插件引用自动静默忽略，仅当全局策略为 `FORMAT_PREFERRED` 时激活视频格式级首选映射。
     *
     * @param preferences 可备份插件偏好快照。
     * @param hardwareEnabled 当前会话是否允许真实芯片硬件视频解码（纯软解或硬解退避后必须为假）。
     * @param authorizedComponents 本机 `noBackupFilesDir` 已授权的组件集合。
     * @param sessionOverrideKey 当前媒体会话临时选择的视频后端键，空值表示沿用全局策略。
     * @param hdrDisplayAvailable 当前物理显示设备是否支持真机 HDR10/HLG 直出。
     * @return 可直接供 [DecoderRouter] 使用的 [VideoRoutingPolicy]。
     */
    fun toVideoRoutingPolicy(
        preferences: DecoderPluginPreferences,
        hardwareEnabled: Boolean,
        authorizedComponents: Set<PluginComponentId>,
        sessionOverrideKey: String? = null,
        hdrDisplayAvailable: Boolean = false,
    ): VideoRoutingPolicy {
        val order =
            preferences.videoPluginOrder
                .mapNotNull(::parseComponentKey)
                .filter { it in authorizedComponents }
        val formatMap =
            if (preferences.policy == DecoderPluginPolicy.FORMAT_PREFERRED) {
                preferences.videoFormatPreferred
                    .entries
                    .mapNotNull { (mime, rawBackend) ->
                        val parsed = parseBackendKey(rawBackend) ?: return@mapNotNull null
                        if (parsed is DecoderBackendId.Plugin && parsed.component !in authorizedComponents) {
                            return@mapNotNull null
                        }
                        mime.lowercase(Locale.ROOT) to parsed
                    }.toMap()
            } else {
                emptyMap()
            }
        val sessionOverride =
            parseBackendKey(sessionOverrideKey)?.takeUnless {
                it is DecoderBackendId.Plugin && it.component !in authorizedComponents
            }
        return VideoRoutingPolicy(
            pluginPolicy = preferences.policy,
            hardwareEnabled = hardwareEnabled,
            hdrDisplayAvailable = hdrDisplayAvailable,
            userPluginOrder = order,
            formatPreferredBackend = formatMap,
            sessionMediaOverride = sessionOverride,
        )
    }

    /**
     * 检测可备份 [DecoderPluginPreferences] 中所有未在本机获得授权的插件引用（涵盖音频与视频排序及格式首选）。
     *
     * @param preferences 可备份插件偏好快照。
     * @param authorizedComponents 本机防备份信任库中已授权的组件集合。
     * @return 所有本机未授权的悬空插件引用摘要列表。
     */
    fun findUnauthorizedReferences(
        preferences: DecoderPluginPreferences,
        authorizedComponents: Set<PluginComponentId>,
    ): List<UnauthorizedPluginPreferenceRef> {
        val orderKeys = linkedSetOf<String>()
        (preferences.audioPluginOrder + preferences.videoPluginOrder).forEach { raw ->
            val comp = parseComponentKey(raw) ?: return@forEach
            if (comp !in authorizedComponents) orderKeys += comp.flattenedKey
        }
        val mimesByKey = linkedMapOf<String, MutableList<String>>()
        (preferences.audioFormatPreferred.entries + preferences.videoFormatPreferred.entries).forEach { (mime, rawBackend) ->
            val parsed = parseBackendKey(rawBackend) as? DecoderBackendId.Plugin ?: return@forEach
            if (parsed.component !in authorizedComponents) {
                mimesByKey.getOrPut(parsed.component.flattenedKey) { mutableListOf() }.add(mime)
            }
        }
        val allKeys = (orderKeys + mimesByKey.keys).distinct()
        return allKeys.map { key ->
            UnauthorizedPluginPreferenceRef(
                componentKey = key,
                referencedInOrder = key in orderKeys,
                referencedMimes = mimesByKey[key]?.distinct().orEmpty(),
            )
        }
    }

    /**
     * 从可备份 [DecoderPluginPreferences] 中移除指定插件组件的全部音视频排序与格式首选引用（用于撤销信任或清理未授权引用）。
     *
     * @param preferences 当前插件偏好快照。
     * @param componentKeys 待移除的规范组件键集合（`packageName/className`）。
     * @return 清理后的新 [DecoderPluginPreferences]。
     */
    fun removePluginReferences(
        preferences: DecoderPluginPreferences,
        componentKeys: Set<String>,
    ): DecoderPluginPreferences {
        if (componentKeys.isEmpty()) return preferences
        val backendKeysToRemove = componentKeys.map { "$BACKEND_KEY_PLUGIN_PREFIX$it" }.toSet()
        return preferences.copy(
            audioPluginOrder = preferences.audioPluginOrder.filterNot { it in componentKeys },
            audioFormatPreferred = preferences.audioFormatPreferred.filterValues { it !in backendKeysToRemove },
            videoPluginOrder = preferences.videoPluginOrder.filterNot { it in componentKeys },
            videoFormatPreferred = preferences.videoFormatPreferred.filterValues { it !in backendKeysToRemove },
        )
    }

    /**
     * 返回全局插件策略枚举对应的字符串资源标识。
     *
     * @param policy 全局插件策略。
     * @return 字符串资源 ID。
     */
    @StringRes
    fun policyLabelRes(policy: DecoderPluginPolicy): Int =
        when (policy) {
            DecoderPluginPolicy.DISABLED -> R.string.plugin_policy_disabled
            DecoderPluginPolicy.AUTO_SUPPLEMENT -> R.string.plugin_policy_auto_supplement
            DecoderPluginPolicy.PREFER_PLUGIN_SOFTWARE -> R.string.plugin_policy_prefer_software
            DecoderPluginPolicy.FORMAT_PREFERRED -> R.string.plugin_policy_format_preferred
        }
}
