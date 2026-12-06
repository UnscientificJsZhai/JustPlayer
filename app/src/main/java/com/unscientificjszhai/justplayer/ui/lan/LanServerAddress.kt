package com.unscientificjszhai.justplayer.ui.lan

import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import java.net.URI
import java.net.URLDecoder

/**
 * 表示地址和可选连接字段合并后的结果。
 *
 * @property protocol 用于连接的协议。
 * @property host 主机名或无方括号的 IP 地址。
 * @property port 实际连接端口，包含协议默认值。
 * @property path 相对服务器根的共享名或起始路径。
 * @property explicitPort 地址或端口字段是否明确指定了端口。
 */
internal data class LanServerAddress(
    val protocol: LanProtocol,
    val host: String,
    val port: Int,
    val path: String,
    val explicitPort: Boolean,
)

/**
 * 分解服务器地址，在未提供协议或端口时补上表单所选协议及默认端口。
 * @param address 服务器主机名、IP 地址或完整 URL。
 * @param protocol 裸地址使用的协议。
 * @return 分解后的连接地址，输入不合法时为空。
 */
internal fun parseLanServerAddress(
    address: String,
    protocol: LanProtocol,
): LanServerAddress? {
    val input = address.trim()
    val schemeEnd = input.indexOf("://")
    val scheme = parseScheme(input, schemeEnd, protocol) ?: return null
    val authorityAndPath = input.substring(if (schemeEnd < 0) 0 else schemeEnd + SCHEME_SEPARATOR_LENGTH)
    val authority = authorityAndPath.substringBefore('/')
    val path = decodeAddressPath(authorityAndPath.substringAfter('/', "")) ?: return null
    val (host, rawPort) = splitHostAndPort(authority, allowBareIpv6 = schemeEnd < 0) ?: return null
    val port = if (rawPort == null) scheme.defaultPort else parseLanServerPort(rawPort)
    return port?.let { LanServerAddress(scheme, host, it, path, explicitPort = rawPort != null) }
}

private const val SCHEME_SEPARATOR_LENGTH = 3

private fun parseScheme(
    input: String,
    split: Int,
    fallback: LanProtocol,
): LanProtocol? {
    val addressStart = if (split < 0) 0 else split + SCHEME_SEPARATOR_LENGTH
    if (input.substring(addressStart).any { it == '?' || it == '#' || it.isISOControl() }) return null
    return if (split < 0) {
        fallback
    } else {
        when (input.substring(0, split).lowercase()) {
            "smb" -> LanProtocol.SMB
            "ftp" -> LanProtocol.FTP
            "http" -> LanProtocol.WEBDAV_HTTP
            "https" -> LanProtocol.WEBDAV_HTTPS
            else -> null
        }
    }
}

/**
 * 将服务器地址与更多选项中的显式端口、路径合并为实际连接配置。
 * @param address 服务器主机名、IP 地址或完整 URL。
 * @param protocol 裸地址使用的协议。
 * @param port 显式填写的端口，留空时沿用地址或协议默认值。
 * @param path 显式填写的共享名或路径，留空时沿用地址中的路径。
 * @return 应用覆盖选项后的连接地址，任一输入无效时为空。
 */
internal fun resolveLanServerAddress(
    address: String,
    protocol: LanProtocol,
    port: String,
    path: String,
): LanServerAddress? {
    val parsed = parseLanServerAddress(address, protocol) ?: return null
    val customPort = port.trim().takeIf(String::isNotEmpty)
    val resolvedPort = if (customPort == null) parsed.port else parseLanServerPort(customPort) ?: return null
    val resolvedPath = path.trim().takeIf(String::isNotEmpty) ?: parsed.path
    if (resolvedPath.split('/').any { !validPathSegment(it) }) return null
    return parsed.copy(port = resolvedPort, path = resolvedPath.trim('/'), explicitPort = customPort != null || parsed.explicitPort)
}

/**
 * 检查用户输入能否作为连接端口。
 * @param port 去除首尾空白的十进制端口号。
 * @return 端口号，超出 1 至 65535 或输入无效时为空。
 */
internal fun parseLanServerPort(port: String): Int? =
    port.takeIf { it.isNotEmpty() && it.all { digit -> digit in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..UShort.MAX_VALUE.toInt() }

private fun splitHostAndPort(
    authority: String,
    allowBareIpv6: Boolean,
): Pair<String, String?>? {
    if (authority.isEmpty() || authority.any { it.isWhitespace() || it in "@\\" }) return null
    if (authority.startsWith('[') || authority.count { it == ':' } > 1) {
        return splitIpv6(authority, allowBareIpv6)
    }
    val host = authority.substringBefore(':')
    if (host.isEmpty() || host.any { !(it.isLetterOrDigit() || it in "-_.") }) return null
    val port = authority.substringAfter(':', "").takeIf { ':' in authority }
    return host to port
}

private fun splitIpv6(
    authority: String,
    allowBare: Boolean,
): Pair<String, String?>? {
    val close = authority.indexOf(']')
    val bracketed = authority.startsWith('[') && close > 0
    if (!bracketed && !allowBare) return null
    val host = if (bracketed) authority.substring(1, close) else authority
    val suffix = if (bracketed) authority.substring(close + 1) else ""
    if (suffix.isNotEmpty() && !suffix.startsWith(':')) return null
    val ipv6 = runCatching { URI("http://[$host]").host }.getOrNull()
    if (':' !in host || ipv6 != "[$host]") return null
    return host to suffix.takeIf(String::isNotEmpty)?.substring(1)
}

private fun decodeAddressPath(path: String): String? =
    path
        .trim('/')
        .split('/')
        .map { raw ->
            val decoded = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), Charsets.UTF_8.name()) }.getOrNull() ?: return null
            if (!validPathSegment(decoded)) return null
            decoded
        }.joinToString("/")

private fun validPathSegment(segment: String): Boolean =
    segment != "." && segment != ".." && segment.none { it == '/' || it == '\\' || it.isISOControl() }
