package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.core.permissions.LanPermissionRequired
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.SmbShareEnumerationUnavailable
import kotlinx.coroutines.CancellationException
import java.io.IOException

/** 兼容同包调用方的远程随机访问流别名。 */
typealias RandomAccessRemoteStream = com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream

/** 兼容同包调用方的认证状态别名。 */
typealias AuthStatus = com.unscientificjszhai.justplayer.domain.model.AuthStatus

/** 兼容同包调用方的探活结果别名。 */
typealias ProbeResult = com.unscientificjszhai.justplayer.domain.model.ProbeResult

/** 兼容同包调用方的认证异常别名。 */
typealias AuthenticationRequired = com.unscientificjszhai.justplayer.domain.model.AuthenticationRequired

/** 服务器已返回协议响应，但配置的共享路径或当前操作不可用。 */
internal class ShareUnavailable(
    message: String,
) : IOException(message)

/** 在 I/O 调度器中调用的共享协议接口。验证凭据、列目录和打开文件时遇到协议或网络错误会抛出异常。 */
interface LanProtocolClient {
    /**
     * 列出共享根路径下指定目录的直接子项。
     *
     * @param server 连接配置和共享根路径。
     * @param credentials 登录凭据，匿名访问时可为空。
     * @param relativePath 相对共享根路径的目录。
     * @return 目录中可供浏览的远程节点。
     */
    fun list(
        server: LanServerConfig,
        credentials: LanCredentials?,
        relativePath: String,
    ): List<LanRemoteNode>

    /**
     * 为远端文件建立按偏移读取的访问入口。
     *
     * @param server 连接配置和共享根路径。
     * @param credentials 登录凭据，匿名访问时可为空。
     * @param file 需读取的远程文件节点。
     * @return 包含文件长度和定位能力的远程流。
     */
    fun open(
        server: LanServerConfig,
        credentials: LanCredentials?,
        file: LanRemoteNode,
    ): RandomAccessRemoteStream

    /**
     * 验证当前凭据能否访问配置的共享根路径，失败时抛出异常。
     *
     * @param server 需验证的共享配置。
     * @param credentials 用于验证的登录凭据，可为空。
     * @param relativePath 实际要求认证的目录，相对共享根。
     */
    fun verify(
        server: LanServerConfig,
        credentials: LanCredentials?,
        relativePath: String = "",
    ) {
        list(server, credentials, relativePath)
    }

    /**
     * 验证凭据可读取指定文件，适用于按会话登录的共享协议。
     *
     * @param server 配置的服务器与共享根。
     * @param credentials 本次登录表单提交的凭据。
     * @param relativePath 实际要求认证的文件相对路径。
     */
    fun verifyFile(
        server: LanServerConfig,
        credentials: LanCredentials,
        relativePath: String,
    ) {
        val file = LanRemoteNode(relativePath, relativePath.substringAfterLast('/'), false, -1, 0)
        open(server, credentials, file).use { stream -> stream.openAt(0).use { it.read() } }
    }

    /**
     * 对配置的共享根执行轻量连通性与凭据探测，默认委托给 [verify]。
     *
     * @param server 待探测的共享配置。
     * @param credentials 探测时使用的登录凭据，可为空。
     */
    fun probeEndpoint(
        server: LanServerConfig,
        credentials: LanCredentials?,
    ) {
        verify(server, credentials, "")
    }

    /**
     * 区分共享可访问、需要登录、认证被拒绝以及离线等探测结果。
     *
     * @param server 待探测的已保存服务器。
     * @param credentials 探测时使用的登录凭据，可为空。
     * @return 服务器连通性及相应的认证状态或失败原因。
     */
    fun probe(
        server: LanServerConfig,
        credentials: LanCredentials?,
    ): ProbeResult = classifyProbe(credentials) { probeEndpoint(server, credentials) }
}

/**
 * 执行探测操作并将结果或协议异常归类为对应的 [ProbeResult]。
 *
 * @param credentials 本次探测使用的登录凭据，匿名或未保存密码时为空。
 * @param probe 实际发起协议连通性与认证检查的操作。
 * @return 区分在线认证状态、需要局域网权限或离线的探测结果。
 */
internal inline fun classifyProbe(
    credentials: LanCredentials?,
    probe: () -> Unit,
): ProbeResult =
    try {
        probe()
        com.unscientificjszhai.justplayer.domain.model.ProbeResult
            .Online(AuthStatus.AUTHENTICATED)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: LanPermissionRequired) {
        com.unscientificjszhai.justplayer.domain.model.ProbeResult.PermissionRequired
    } catch (_: AuthenticationRequired) {
        com.unscientificjszhai.justplayer.domain.model.ProbeResult
            .Online(if (credentials == null) AuthStatus.REQUIRED else AuthStatus.REJECTED)
    } catch (_: ShareUnavailable) {
        com.unscientificjszhai.justplayer.domain.model.ProbeResult
            .Online(AuthStatus.SHARE_UNAVAILABLE)
    } catch (_: SmbShareEnumerationUnavailable) {
        com.unscientificjszhai.justplayer.domain.model.ProbeResult
            .Online(AuthStatus.SHARE_UNAVAILABLE)
    } catch (_: javax.net.ssl.SSLException) {
        com.unscientificjszhai.justplayer.domain.model.ProbeResult
            .Offline("证书不受信任或主机名不匹配")
    } catch (_: Exception) {
        com.unscientificjszhai.justplayer.domain.model.ProbeResult
            .Offline("无法连接到共享目录")
    }

/**
 * 按斜杠拆分共享相对路径，拒绝目录跳转、反斜杠及控制字符。
 *
 * @param path 相对于配置根路径的待校验路径。
 * @return 可安全组合的路径段。
 */
internal fun cleanPath(path: String): List<String> =
    path.trim('/').split('/').filter(String::isNotEmpty).onEach {
        require(it != "." && it != ".." && '\\' !in it && it.none(Char::isISOControl)) { "无效的共享目录路径" }
    }

/**
 * 校验单个子项名称并拼接相对于共享根的路径。
 *
 * @param parent 父目录的相对路径。
 * @param name 目录列表返回的子项名。
 * @return 子项的相对路径，名称无效时为空。
 */
internal fun childPath(
    parent: String,
    name: String,
): String? {
    val dotEntry = name == "." || name == ".."
    val hasInvalidCharacter = name.any { it == '/' || it == '\\' || it.isISOControl() }
    if (name.isBlank() || dotEntry || hasInvalidCharacter) return null
    return (cleanPath(parent) + name).joinToString("/")
}
