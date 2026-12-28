package com.unscientificjszhai.justplayer.player.plugin

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * 对单个插件 APK 的原生 ABI 与 16 KB ELF 页对齐执行静态预检的抽象接口，便于 JVM 单测注入替身。
 */
internal fun interface PluginApkNativeInspector {
    /**
     * 检查目标插件 APK 针对 [primaryAbi] 是否存在缺失 ABI 或 16 KB 页未对齐问题。
     *
     * @param apkPath 插件基础 APK 路径。
     * @param primaryAbi 当前设备主 ABI（如 `arm64-v8a`、`x86_64`）。
     * @return 发现的原生库合规问题集合；无原生库或全部合规时返回空集合。
     */
    fun inspect(
        apkPath: String,
        primaryAbi: String,
    ): Set<PluginComplianceIssue> = inspectDetailed(apkPath, primaryAbi).first

    /**
     * 检查目标插件 APK 的原生库合规性并同时提取打包的全部 ABI 集合。
     *
     * @param apkPath 插件基础 APK 路径。
     * @param primaryAbi 当前设备主 ABI（如 `arm64-v8a`、`x86_64`）。
     * @return `(合规问题集合, APK 内打包的 ABI 集合)` 二元组。
     */
    fun inspectDetailed(
        apkPath: String,
        primaryAbi: String,
    ): Pair<Set<PluginComplianceIssue>, Set<String>>
}

/**
 * 面向宿主发现与绑定前重验的静态插件扫描接口（只读取包清单与签名，绝不绑定或执行插件代码）。
 */
internal interface PluginDiscoverySource {
    /**
     * 定向查询声明了 [DecoderPluginContract.ACTION_DECODER_PLUGIN] 的所有第三方插件服务。
     *
     * @return 发现的插件描述快照列表。
     */
    fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor>

    /**
     * 针对单个指定组件重新读取最新安装状态、签名与标志位，供绑定前防 TOCTOU 重验使用。
     *
     * @param component 目标插件服务组件标识。
     * @return 最新描述快照；包已卸载或组件已移除时返回空。
     */
    fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor?
}

/**
 * 解析插件 APK 内 `lib/<abi>/` 目录下的 `.so` 的 ELF64 `PT_LOAD` 对齐与 ABI 匹配检查器。
 */
internal object ZipElfPluginNativeInspector : PluginApkNativeInspector {
    private const val PAGE_ALIGN_16KB = 16_384L
    private const val MIN_LIB_PATH_SEGMENTS = 3
    private const val ELF_HEADER_MIN_BYTES = 64
    private const val ELF_CLASS_OFFSET = 4
    private const val ELF_CLASS_64 = 2.toByte()
    private const val ELF_PT_LOAD = 1
    private const val ELF64_PHOFF_OFFSET = 32
    private const val ELF64_PHENTSIZE_OFFSET = 54
    private const val ELF64_PHNUM_OFFSET = 56
    private const val ELF64_PHDR_MIN_BYTES = 56
    private const val ELF64_PHDR_ALIGN_OFFSET = 48
    private const val UNSIGNED_SHORT_MASK = 0xFFFF

    override fun inspectDetailed(
        apkPath: String,
        primaryAbi: String,
    ): Pair<Set<PluginComplianceIssue>, Set<String>> {
        if (apkPath.isBlank() || !File(apkPath).isFile) return emptySet<PluginComplianceIssue>() to emptySet()
        return runCatching {
            val bundledAbis = linkedSetOf<String>()
            var hasPrimaryAbiLib = false
            var hasUnalignedLib = false
            ZipFile(apkPath).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name
                    if (!name.startsWith("lib/") || !name.endsWith(".so")) continue
                    val parts = name.split('/')
                    if (parts.size < MIN_LIB_PATH_SEGMENTS) continue
                    val abi = parts[1]
                    bundledAbis += abi
                    if (abi == primaryAbi) {
                        hasPrimaryAbiLib = true
                        val headerBytes = zip.getInputStream(entry).use { it.readBytes() }
                        val minAlign = readElf64MinLoadAlign(headerBytes)
                        if (minAlign in 1L until PAGE_ALIGN_16KB) {
                            hasUnalignedLib = true
                        }
                    }
                }
            }
            val issues =
                buildSet {
                    if (bundledAbis.isNotEmpty() && !hasPrimaryAbiLib) {
                        add(PluginComplianceIssue.MISSING_ABI)
                    }
                    if (hasUnalignedLib) {
                        add(PluginComplianceIssue.UNALIGNED_16KB_NATIVE_LIB)
                    }
                }
            issues to bundledAbis.toSet()
        }.getOrElse { emptySet<PluginComplianceIssue>() to emptySet() }
    }

    /**
     * 解析 ELF64 字节序列中所有 `PT_LOAD` 段的最小 `p_align` 对齐值。
     *
     * @param bytes 共享库原始字节。
     * @return 最小 `p_align` 字节数；非 ELF64 或截断数据返回 `-1L`。
     */
    internal fun readElf64MinLoadAlign(bytes: ByteArray): Long {
        if (bytes.size < ELF_HEADER_MIN_BYTES || bytes[0] != 0x7F.toByte() || bytes[1] != 'E'.code.toByte()) {
            return -1L
        }
        if (bytes[ELF_CLASS_OFFSET] != ELF_CLASS_64) return -1L
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val phoffLong = buf.getLong(ELF64_PHOFF_OFFSET)
        val phentsize = buf.getShort(ELF64_PHENTSIZE_OFFSET).toInt() and UNSIGNED_SHORT_MASK
        val phnum = buf.getShort(ELF64_PHNUM_OFFSET).toInt() and UNSIGNED_SHORT_MASK
        if (phoffLong < 0L || phentsize < ELF64_PHDR_MIN_BYTES || phnum <= 0) return -1L
        var minAlign = Long.MAX_VALUE
        for (i in 0 until phnum) {
            val offsetLong = phoffLong + i.toLong() * phentsize.toLong()
            if (offsetLong < 0L || offsetLong + ELF64_PHDR_MIN_BYTES > bytes.size.toLong()) break
            val offset = offsetLong.toInt()
            if (buf.getInt(offset) == ELF_PT_LOAD) {
                val align = buf.getLong(offset + ELF64_PHDR_ALIGN_OFFSET)
                if (align in 1L until minAlign) {
                    minAlign = align
                }
            }
        }
        return if (minAlign == Long.MAX_VALUE) -1L else minAlign
    }
}

/**
 * 基于 Android [PackageManager] 定向发现与校验第三方隔离解码器插件服务的实现。
 *
 * 仅依赖 Manifest `<queries>` 中的自定义 Action，不申请 `QUERY_ALL_PACKAGES`，
 * 且在静态扫描阶段严格保持零绑定、零插件进程拉起。
 *
 * @param context 应用上下文。
 * @param hostProtocolMajor 宿主支持的协议主版本号。
 * @param primaryAbi 当前设备主 ABI。
 * @param nativeInspector 原生库 ABI 与 16 KB 页对齐检查器。
 */
internal class AndroidPluginDiscoveryScanner(
    private val context: Context,
    private val hostProtocolMajor: Int = DecoderPluginContract.PROTOCOL_MAJOR_VERSION,
    private val primaryAbi: String = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
    private val nativeInspector: PluginApkNativeInspector = ZipElfPluginNativeInspector,
) : PluginDiscoverySource {
    private val packageManager: PackageManager = context.applicationContext.packageManager

    override fun discoverInstalledPlugins(): List<DiscoveredPluginDescriptor> {
        val intent = Intent(DecoderPluginContract.ACTION_DECODER_PLUGIN)
        val queryFlags = PackageManager.GET_META_DATA or PackageManager.MATCH_DISABLED_COMPONENTS
        val resolved =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(queryFlags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentServices(intent, queryFlags)
            }
        return resolved.mapNotNull { info ->
            val serviceInfo = info.serviceInfo ?: return@mapNotNull null
            if (serviceInfo.packageName == context.packageName) return@mapNotNull null
            buildDescriptor(serviceInfo)
        }
    }

    override fun queryPluginComponent(component: PluginComponentId): DiscoveredPluginDescriptor? {
        val intent =
            Intent(DecoderPluginContract.ACTION_DECODER_PLUGIN)
                .setClassName(component.packageName, component.className)
        val queryFlags = PackageManager.GET_META_DATA or PackageManager.MATCH_DISABLED_COMPONENTS
        val resolved =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentServices(intent, PackageManager.ResolveInfoFlags.of(queryFlags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentServices(intent, queryFlags)
            }
        val serviceInfo =
            resolved
                .firstOrNull {
                    it.serviceInfo?.packageName == component.packageName &&
                        it.serviceInfo?.name == component.className
                }?.serviceInfo ?: return null
        return buildDescriptor(serviceInfo)
    }

    private fun buildDescriptor(serviceInfo: ServiceInfo): DiscoveredPluginDescriptor {
        val pkgName = serviceInfo.packageName
        val pkgInfo = queryPackageWithSigning(pkgName)
        val signatures = pkgInfo?.let(::extractSigningCertSha256s).orEmpty()
        val meta = serviceInfo.metaData
        val minMajor = meta?.getInt(DecoderPluginContract.META_MIN_PROTOCOL_MAJOR, 0) ?: 0
        val maxMajor = meta?.getInt(DecoderPluginContract.META_MAX_PROTOCOL_MAJOR, 0) ?: 0
        val minor = meta?.getInt(DecoderPluginContract.META_PROTOCOL_MINOR, 0) ?: 0
        val label =
            meta?.getString(DecoderPluginContract.META_DISPLAY_NAME)?.takeIf(String::isNotBlank)
                ?: serviceInfo.loadLabel(packageManager).toString().takeIf(String::isNotBlank)
                ?: pkgName
        val licenseSummary = meta?.getString(DecoderPluginContract.META_LICENSE).orEmpty().trim()
        val declaredAudioMimes = parseStaticMimeList(meta?.getString(DecoderPluginContract.META_DECLARED_AUDIO_MIMES), "audio/")
        val declaredVideoMimes = parseStaticMimeList(meta?.getString(DecoderPluginContract.META_DECLARED_VIDEO_MIMES), "video/")
        val requestedPermissions = pkgInfo?.requestedPermissions?.filter(String::isNotBlank)?.distinct().orEmpty()
        val sourceApk = serviceInfo.applicationInfo?.sourceDir.orEmpty()
        val enabled = isServiceEffectivelyEnabled(serviceInfo)
        val isolated = (serviceInfo.flags and ServiceInfo.FLAG_ISOLATED_PROCESS) != 0
        val (nativeIssues, nativeAbis) = nativeInspector.inspectDetailed(sourceApk, primaryAbi)
        val issues =
            evaluateComplianceIssues(
                enabled = enabled,
                exported = serviceInfo.exported,
                isolatedProcess = isolated,
                requiredPermission = serviceInfo.permission,
                signingCertSha256s = signatures,
                minProtocolMajor = minMajor,
                maxProtocolMajor = maxMajor,
                hostProtocolMajor = hostProtocolMajor,
                nativeIssues = nativeIssues,
            )
        val installedAppUid =
            pkgInfo?.applicationInfo?.uid
                ?: serviceInfo.applicationInfo?.uid
                ?: DiscoveredPluginDescriptor.UNKNOWN_APP_UID
        val firstInstallTimeMs = pkgInfo?.firstInstallTime ?: 0L
        return DiscoveredPluginDescriptor(
            component = PluginComponentId(pkgName, serviceInfo.name),
            displayName = label,
            versionName = pkgInfo?.versionName.orEmpty(),
            versionCode = pkgInfo?.longVersionCode ?: 0L,
            signingCertSha256s = signatures,
            minProtocolMajor = minMajor,
            maxProtocolMajor = maxMajor,
            protocolMinor = minor,
            complianceIssues = issues,
            sourceApkPath = sourceApk,
            requestedPermissions = requestedPermissions,
            licenseSummary = licenseSummary,
            nativeAbis = nativeAbis,
            declaredAudioMimes = declaredAudioMimes,
            declaredVideoMimes = declaredVideoMimes,
            installedAppUid = installedAppUid,
            firstInstallTimeEpochMs = firstInstallTimeMs,
        )
    }

    private fun parseStaticMimeList(
        raw: String?,
        requiredPrefix: String,
    ): List<String> =
        raw
            .orEmpty()
            .split(',', ';', ' ')
            .map { it.trim().lowercase() }
            .filter { it.startsWith(requiredPrefix) && it.length <= DecoderPluginContract.MAX_BOUNDED_STRING_LENGTH }
            .distinct()

    private fun isServiceEffectivelyEnabled(serviceInfo: ServiceInfo): Boolean {
        val appEnabled = serviceInfo.applicationInfo?.enabled == true
        if (!appEnabled) return false
        val compName = android.content.ComponentName(serviceInfo.packageName, serviceInfo.name)
        val state = packageManager.getComponentEnabledSetting(compName)
        return when (state) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED,
            -> false

            else -> serviceInfo.enabled
        }
    }

    private fun queryPackageWithSigning(packageName: String): PackageInfo? =
        runCatching {
            val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_PERMISSIONS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, flags)
            }
        }.getOrNull()

    private fun extractSigningCertSha256s(pkgInfo: PackageInfo): Set<String> {
        val signingInfo = pkgInfo.signingInfo ?: return emptySet()
        val rawSigners =
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }.orEmpty()
        return rawSigners.map { sig -> sha256Hex(sig.toByteArray()) }.toSet()
    }

    /** 提供纯 Kotlin 合规判定与 SHA-256 摘要辅助函数，便于 JVM 单元测试直接覆盖所有分支。 */
    internal companion object {
        /**
         * 按阶段 1.1 安全规则汇总单个插件服务的静态合规问题集合。
         *
         * @param enabled 应用与服务组件是否处于启用状态。
         * @param exported 服务是否声明 `exported="true"`。
         * @param isolatedProcess 服务是否声明 `isolatedProcess="true"`。
         * @param requiredPermission 服务额外挂载的访问权限，非空时视为会阻塞独立第三方宿主。
         * @param signingCertSha256s 签名证书 SHA-256 摘要集合。
         * @param minProtocolMajor 清单声明最低协议主版本。
         * @param maxProtocolMajor 清单声明最高协议主版本。
         * @param hostProtocolMajor 宿主当前支持的协议主版本。
         * @param nativeIssues 原生库 ABI 与 16 KB 页对齐检查结果。
         * @return 全部不合规项集合；空集合表示全部通过。
         */
        @Suppress("LongParameterList") // 集中评估全部 8 项静态准入条件，避免分散逻辑。
        fun evaluateComplianceIssues(
            enabled: Boolean,
            exported: Boolean,
            isolatedProcess: Boolean,
            requiredPermission: String?,
            signingCertSha256s: Set<String>,
            minProtocolMajor: Int,
            maxProtocolMajor: Int,
            hostProtocolMajor: Int,
            nativeIssues: Set<PluginComplianceIssue>,
        ): Set<PluginComplianceIssue> =
            buildSet {
                if (!enabled) add(PluginComplianceIssue.DISABLED)
                if (!exported) add(PluginComplianceIssue.NOT_EXPORTED)
                if (!isolatedProcess) add(PluginComplianceIssue.NOT_ISOLATED_PROCESS)
                if (!requiredPermission.isNullOrBlank()) add(PluginComplianceIssue.BLOCKING_PERMISSION)
                if (signingCertSha256s.isEmpty()) add(PluginComplianceIssue.SIGNATURE_UNAVAILABLE)
                val protocolCompatible =
                    minProtocolMajor > 0 &&
                        maxProtocolMajor >= minProtocolMajor &&
                        hostProtocolMajor in minProtocolMajor..maxProtocolMajor
                if (!protocolCompatible) add(PluginComplianceIssue.PROTOCOL_MAJOR_INCOMPATIBLE)
                addAll(nativeIssues)
            }

        /**
         * 计算字节数组的 SHA-256 小写十六进制摘要字符串。
         *
         * @param bytes 原始证书 DER 字节数组。
         * @return 64 字符小写十六进制摘要。
         */
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
