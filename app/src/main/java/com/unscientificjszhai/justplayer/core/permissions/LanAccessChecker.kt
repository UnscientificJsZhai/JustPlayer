package com.unscientificjszhai.justplayer.core.permissions

import android.system.ErrnoException
import android.system.OsConstants
import com.unscientificjszhai.justplayer.core.withOperationFailure
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/** 查询局域网授权并记录系统权限请求。 */
interface LanAccessChecker {
    /**
     * 读取当前应用的局域网访问权限状态。
     *
     * @return 区分已授予、尚未请求以及被拒绝或撤销的权限状态。
     */
    fun currentState(): LanPermissionState

    /** 记录应用已向系统发起过局域网访问权限请求。 */
    fun markRequested()
}

/**
 * 仅表示连接被本地网络权限拦截，避免对认证、证书或凭据存储失败请求授权。
 *
 * @param cause 触发本地网络权限判定的底层异常，由前置检查拦截时为空。
 */
internal class LanPermissionRequired(
    cause: Throwable? = null,
) : SecurityException("需要局域网访问权限", cause)

/**
 * 只检查主机名和 IP 字面量，输入期间不查询 DNS。回环连接不经过局域网。
 *
 * @param host 去除协议和端口后的主机名或 IP 地址字面量。
 * @return 主机明显指向局域网地址或本地主机名时返回真。
 */
internal fun isLanHost(host: String): Boolean {
    val name = host.removeSuffix(".").lowercase()
    return when {
        name.isEmpty() || name == "localhost" || name.endsWith(".localhost") -> false
        name.endsWith(".local") || name.endsWith(".lan") || name.endsWith(".home.arpa") -> true
        ':' in name -> isLanIpv6(name)
        '.' !in name -> name.any(Char::isLetter)
        else -> isLanIpv4(name)
    }
}

// 只把包含冒号的 IPv6 字面量传入解析器，避免非法 IPv4 回退到 DNS。
private fun isLanIpv6(name: String): Boolean =
    try {
        InetAddress.getByName(name.substringBefore('%')).isLanAddress()
    } catch (_: UnknownHostException) {
        false
    }

private fun isLanIpv4(name: String): Boolean {
    val parts = name.split('.')
    if (parts.size != IPV4_OCTETS) return false
    val bytes = ByteArray(IPV4_OCTETS)
    for ((index, part) in parts.withIndex()) {
        bytes[index] = part.toUByteOrNull()?.toByte() ?: return false
    }
    return InetAddress.getByAddress(bytes).isLanAddress()
}

private const val IPV4_OCTETS = 4
private const val ULA_MASK = 0xfe
private const val ULA_PREFIX = 0xfc

private fun InetAddress.isLanAddress(): Boolean =
    isSiteLocalAddress || isLinkLocalAddress || isMulticastAddress ||
        (this is Inet6Address && address.first().toInt() and ULA_MASK == ULA_PREFIX)

/**
 * 在实际连接的 I/O 线程校验局域网访问权限并按需解析主机名。混合公网和内网的多地址主机仍允许尝试连接。
 *
 * @param host 待连接服务器的主机名或 IP 地址。
 * @param resolve 将主机名解析为目标地址列表的函数，默认使用系统 DNS 解析。
 */
internal fun LanAccessChecker.requireAccess(
    host: String,
    resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) {
    if (currentState() == LanPermissionState.GRANTED) return
    if (isLanHost(host)) throw LanPermissionRequired()
    val addresses = resolve(host)
    if (addresses.isNotEmpty() && addresses.all { it.isLanAddress() }) throw LanPermissionRequired()
}

/**
 * 在执行服务器连接前后检查局域网权限，并识别协议库包装的系统权限错误；一般连接超时、拒绝连接等仍由原有流程处理。
 *
 * @param host 目标服务器的主机名或 IP 地址。
 * @param connect 实际发起协议连接或请求的操作。
 * @return 连接操作成功时返回其结果。
 */
internal inline fun <T> LanAccessChecker.withServerAccess(
    host: String,
    connect: () -> T,
): T =
    withOperationFailure(
        recover = { failure ->
            val denied = generateSequence<Throwable>(failure) { it.cause }.any {
                when (it) {
                    is ErrnoException -> it.errno == OsConstants.EPERM || it.errno == OsConstants.EACCES
                    is SecurityException -> it.message?.contains(LanPermissionManager.PERMISSION) == true
                    else -> false
                }
            }
            if (denied && currentState() != LanPermissionState.GRANTED) throw LanPermissionRequired(failure)
            throw failure
        },
    ) {
        requireAccess(host)
        connect()
    }
