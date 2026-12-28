package com.unscientificjszhai.justplayer.player.plugin

import kotlinx.serialization.Serializable

/**
 * 唯一标识第三方解码器插件的 Android Service 组件。
 *
 * @property packageName 插件应用包名。
 * @property className 插件服务的完整类名。
 */
@Serializable
data class PluginComponentId(
    val packageName: String,
    val className: String,
) {
    /** 返回 `packageName/className` 形式的规范组件键，仅用于内部索引与脱敏诊断。 */
    val flattenedKey: String
        get() = "$packageName/$className"
}

/**
 * 唯一标识一次已获用户授权的插件信任身份：包名、完整组件名与签名证书 SHA-256 集合三者缺一不可。
 *
 * @property component 目标插件服务组件标识。
 * @property signingCertSha256s 插件 APK 签名证书 SHA-256 小写十六进制摘要集合。
 */
@Serializable
data class PluginTrustKey(
    val component: PluginComponentId,
    val signingCertSha256s: Set<String>,
)

/**
 * 静态发现或绑定前重验过程中发现的合规性与兼容性问题分类。
 */
enum class PluginComplianceIssue {
    /** 组件全部检查项均通过。 */
    NONE,

    /** 插件包或目标服务组件处于禁用状态。 */
    DISABLED,

    /** 目标服务未声明 `android:exported="true"`。 */
    NOT_EXPORTED,

    /** 目标服务未声明 `android:isolatedProcess="true"`。 */
    NOT_ISOLATED_PROCESS,

    /** 目标服务挂载了会阻塞第三方宿主的额外权限（如 `signature` 权限）。 */
    BLOCKING_PERMISSION,

    /** 静态清单声明的协议主版本范围与宿主无交集。 */
    PROTOCOL_MAJOR_INCOMPATIBLE,

    /** 无法读取插件包签名证书摘要。 */
    SIGNATURE_UNAVAILABLE,

    /** 插件 APK 未打包当前设备主 ABI 所需的原生库。 */
    MISSING_ABI,

    /** 插件原生 `.so` 存在未满足 16 KB 页对齐的 `PT_LOAD` 段。 */
    UNALIGNED_16KB_NATIVE_LIB,
}

/**
 * 绑定隔离插件服务或握手期间的可分类失败原因。
 */
enum class PluginBindFailureReason {
    /** 插件未获用户授权或已被禁用/撤销。 */
    UNTRUSTED_OR_DISABLED,

    /** 扫描发现与实际绑定之间组件状态或权限配置发生变化。 */
    COMPONENT_CHANGED_BEFORE_BIND,

    /** 插件签名证书摘要与已保存信任记录不一致（例如被异签名重装替换）。 */
    SIGNATURE_MISMATCH,

    /** 插件缺少设备主 ABI 原生库或 16 KB 内存页未对齐导致无法安全加载。 */
    ABI_OR_PAGE_ALIGNMENT_ERROR,

    /** `bindIsolatedService` 返回 `false`（常见于定制 ROM 拦截跨应用关联启动）。 */
    ASSOCIATED_START_BLOCKED,

    /** 绑定等待或首次协议握手超过预算超时阈值。 */
    HANDSHAKE_TIMEOUT,

    /** 主协议版本不兼容或必需能力缺失。 */
    PROTOCOL_INCOMPATIBLE,

    /** 原生解码库自检失败或隔离进程在握手期间意外退出。 */
    NATIVE_SELF_CHECK_OR_PROCESS_DIED,

    /** 非法隔离实例名或其他内部参数错误。 */
    INVALID_ARGUMENT,

    /** 插件当前活跃会话数已达其声明的最大并发上限（良性降级，不计崩溃故障）。 */
    RESOURCE_EXHAUSTED,
}

/**
 * 静态扫描获得的第三方解码插件描述快照（不触发任何插件绑定或代码执行）。
 *
 * @property component 插件服务组件标识。
 * @property displayName 插件静态声明的展示名称。
 * @property versionName 插件版本名。
 * @property versionCode 插件长整型版本号。
 * @property signingCertSha256s 签名证书 SHA-256 小写十六进制集合。
 * @property minProtocolMajor 清单声明的最低协议主版本。
 * @property maxProtocolMajor 清单声明的最高协议主版本。
 * @property protocolMinor 清单声明的协议次版本。
 * @property complianceIssues 静态合规性检查发现的问题集合；为空表示全部通过。
 * @property sourceApkPath 插件基础 APK 本地路径（仅宿主内部用于 ELF/ABI 预检，绝不传给插件或日志）。
 * @property requestedPermissions 插件 APK 清单声明的系统权限列表（供信任确认与详情页提示额外权限风险）。
 * @property licenseSummary 插件清单静态声明的许可证摘要，未声明时为空字符串。
 * @property nativeAbis 插件 APK 内打包的原生库 ABI 集合（静态读取，零代码执行）。
 * @property declaredAudioMimes 清单静态声明的音频 MIME 列表（自检前视为未验证）。
 * @property declaredVideoMimes 清单静态声明的视频 MIME 列表（自检前视为未验证）。
 * @property installedAppUid 系统为当前安装实例分配的应用 UID，未知或纯 JVM 测试替身为 `-1`。
 * @property firstInstallTimeEpochMs 当前安装实例的 `PackageInfo.firstInstallTime`（毫秒），未知为 `0`。
 */
data class DiscoveredPluginDescriptor(
    val component: PluginComponentId,
    val displayName: String,
    val versionName: String,
    val versionCode: Long,
    val signingCertSha256s: Set<String>,
    val minProtocolMajor: Int,
    val maxProtocolMajor: Int,
    val protocolMinor: Int,
    val complianceIssues: Set<PluginComplianceIssue>,
    val sourceApkPath: String,
    val requestedPermissions: List<String> = emptyList(),
    val licenseSummary: String = "",
    val nativeAbis: Set<String> = emptySet(),
    val declaredAudioMimes: List<String> = emptyList(),
    val declaredVideoMimes: List<String> = emptyList(),
    val installedAppUid: Int = UNKNOWN_APP_UID,
    val firstInstallTimeEpochMs: Long = 0L,
) {
    /** 提供安装实例标识默认值常量。 */
    companion object {
        /** 未获取到系统应用 UID 时的占位值。 */
        const val UNKNOWN_APP_UID: Int = -1
    }

    /** 返回当前插件是否通过全部静态安全、协议与原生页对齐检查。 */
    val isCompliant: Boolean
        get() = complianceIssues.isEmpty()

    /**
     * 构造对应的不可变信任键。
     *
     * @return 由组件标识与签名指纹集合组成的 [PluginTrustKey]。
     */
    fun toTrustKey(): PluginTrustKey = PluginTrustKey(component, signingCertSha256s)
}

/**
 * 持久化在防备份信任存储中的单条不可变编解码能力条目快照。
 *
 * @property mediaType 媒体类型（音频或视频）。
 * @property mimeType 规范化小写 MIME 类型。
 * @property codecDisplayName 解码器展示名称。
 * @property supportedPacketFormats 插件声明支持的输入封包形态位掩码。
 * @property maxInputBytes 单包最大输入字节数。
 * @property maxConcurrentSessions 最大并发会话数。
 * @property maxAudioChannels 音频最大源声道数。
 * @property supportedPcmEncodings 音频支持的交错 PCM 编码位掩码。
 * @property maxVideoWidth 视频最大宽度像素。
 * @property maxVideoHeight 视频最大高度像素。
 * @property supportedBitDepths 视频支持像素位深位掩码。
 * @property supportedPixelFormats 视频支持平面格式位掩码。
 * @property supportsHdrMetadata 是否支持 HDR 元数据透传。
 * @property supportsFrameStep 是否支持暂停逐帧解码。
 * @property maxVideoProfile 可选最高支持视频 Profile 数值（0 表示未限制）。
 * @property maxVideoLevel 可选最高支持视频 Level 数值（0 表示未限制）。
 */
@Serializable
data class PluginCodecSnapshot(
    val mediaType: Int,
    val mimeType: String,
    val codecDisplayName: String,
    val supportedPacketFormats: Int,
    val maxInputBytes: Int,
    val maxConcurrentSessions: Int,
    val maxAudioChannels: Int,
    val supportedPcmEncodings: Int,
    val maxVideoWidth: Int,
    val maxVideoHeight: Int,
    val supportedBitDepths: Int,
    val supportedPixelFormats: Int,
    val supportsHdrMetadata: Boolean,
    val supportsFrameStep: Boolean,
    val maxVideoProfile: Int = 0,
    val maxVideoLevel: Int = 0,
)

/**
 * 自检成功后按组件、签名、版本与协议生成的不可变插件能力快照。
 *
 * @property versionCode 生成该快照时的插件安装版本号。
 * @property negotiatedMajor 协商生效的协议主版本。
 * @property negotiatedMinor 协商生效的协议次版本。
 * @property negotiatedFeatures 协商生效的功能位掩码。
 * @property effectiveMaxInputBytes 协商生效的单包输入字节上限。
 * @property effectiveMaxConcurrentSessions 协商生效的单实例最大并发会话数。
 * @property nativeLibraryAbi 自检报告的原生运行态 ABI。
 * @property engineSummary 有界引擎说明文本。
 * @property codecs 已过滤非法条目的不可变编解码能力列表。
 * @property verifiedAtEpochMs 自检通过时间戳（毫秒）。
 */
@Serializable
data class PluginCapabilitiesSnapshot(
    val versionCode: Long,
    val negotiatedMajor: Int,
    val negotiatedMinor: Int,
    val negotiatedFeatures: Long,
    val effectiveMaxInputBytes: Int,
    val effectiveMaxConcurrentSessions: Int,
    val nativeLibraryAbi: String,
    val engineSummary: String,
    val codecs: List<PluginCodecSnapshot>,
    val verifiedAtEpochMs: Long,
)

/**
 * 插件运行时故障的语义分类，用于决定是否计入滚动 10 分钟崩溃隔离窗口或立即隔离。
 */
enum class PluginFailureCategory {
    /** 隔离进程崩溃、Binder 意外死亡或真实无进展超时（计入滚动 10 分钟 3 次阈值）。 */
    CRASH_OR_TIMEOUT,

    /** 远端回传越界、溢出或伪造租约等非法共享内存描述符（立即终止并隔离）。 */
    INVALID_SHARED_DESCRIPTOR,

    /** 普通格式不支持或参数超限（不计入崩溃故障计数）。 */
    UNSUPPORTED_FORMAT,

    /** 正常停止、暂停、网络缺包或用户卸载/撤销（不计入崩溃故障计数）。 */
    BENIGN_STOP_OR_UNINSTALL,
}

/**
 * 持久化在 `noBackupFilesDir` 下的单插件信任、自检快照与崩溃健康记录。
 *
 * @property trustKey 包名、组件名与证书 SHA-256 集合。
 * @property enabled 用户是否允许该插件参与选路。
 * @property priority 选路优先级（数值越小越优先）。
 * @property installedVersionCode 最近一次确认信任时的插件版本号。
 * @property capabilitySnapshot 最近一次同签名同版本自检通过的能力快照，未自检或同签名更新后失效为空。
 * @property consecutiveFailureCount 滚动 10 分钟窗口内累计的独立崩溃或超时故障次数。
 * @property crashTimestampsMs 滚动 10 分钟窗口内已去重的独立崩溃时间戳列表（毫秒）。
 * @property crashTrackedVersionCode 当前崩溃时间窗统计所归属的插件版本号，版本变更时自动清零旧计数。
 * @property quarantinedUntilEpochMs 隔离冷却截止时间戳（毫秒，未隔离为 0）。
 * @property lastFailureReason 最近一次绑定或运行时失败原因名称，无故障为空。
 * @property installedAppUid 授权时记录的插件应用安装 UID，用于识别宿主停运期间卸载后重装的全新安装实例。
 * @property firstInstallTimeEpochMs 授权时记录的 `PackageInfo.firstInstallTime`（毫秒），同签名原地升级不变、卸载重装必变。
 */
@Serializable
data class TrustedPluginRecord(
    val trustKey: PluginTrustKey,
    val enabled: Boolean = true,
    val priority: Int = 100,
    val installedVersionCode: Long = 0L,
    val capabilitySnapshot: PluginCapabilitiesSnapshot? = null,
    val consecutiveFailureCount: Int = 0,
    val crashTimestampsMs: List<Long> = emptyList(),
    val crashTrackedVersionCode: Long = 0L,
    val quarantinedUntilEpochMs: Long = 0L,
    val lastFailureReason: String? = null,
    val installedAppUid: Int = DiscoveredPluginDescriptor.UNKNOWN_APP_UID,
    val firstInstallTimeEpochMs: Long = 0L,
) {
    /**
     * 判断当前记录在给定时刻 [nowEpochMs] 是否处于隔离冷却期。
     *
     * @param nowEpochMs 当前时钟毫秒值。
     * @return 处于隔离冷却期内返回真。
     */
    fun isQuarantined(nowEpochMs: Long): Boolean = quarantinedUntilEpochMs > nowEpochMs

    /**
     * 判断该插件当前是否具备进入下一次选路的完整资格（已启用、有匹配当前版本的能力快照且未隔离）。
     *
     * @param currentVersionCode 当前系统已安装的插件版本号。
     * @param nowEpochMs 当前时钟毫秒值。
     * @return 可参与选路返回真。
     */
    fun isEligibleForRouting(
        currentVersionCode: Long,
        nowEpochMs: Long,
    ): Boolean {
        val snapshot = capabilitySnapshot ?: return false
        return enabled &&
            !isQuarantined(nowEpochMs) &&
            snapshot.versionCode == currentVersionCode &&
            snapshot.codecs.isNotEmpty()
    }
}
