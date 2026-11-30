package com.unscientificjszhai.justplayer.data.lan

import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

/** 描述远程文件的长度、精确定位能力和按偏移读取的入口。 */
interface RandomAccessRemoteStream : Closeable {
    val totalLengthBytes: Long
    val isExactSeekSupported: Boolean

    /**
     * 从指定字节偏移打开独立数据流，调用方负责关闭。
     *
     * @param byteOffset 相对文件起点的字节偏移，不支持随机读取时须为零。
     * @return 从请求位置开始读取的输入流。
     */
    fun openAt(byteOffset: Long): InputStream

    /**
     * 读取索引所需的一小段数据；支持区间请求的协议可同时指定结束偏移。
     *
     * @param byteOffset 首字节的绝对偏移。
     * @param count 必须完整返回的字节数。
     * @return 精确区间内的字节，提前结束时抛出读取错误。
     */
    fun readRange(
        byteOffset: Long,
        count: Int,
    ): ByteArray = ByteArray(count).also { bytes -> openAt(byteOffset).use { DataInputStream(it).readFully(bytes) } }

    /**
     * 在同一短时元数据查询内复用连续的协议请求，读取器仅在回调期间有效。
     *
     * @param block 接收按绝对位置读取指定字节数的函数。
     * @return 调用方生成的索引或字幕结果。
     */
    fun <T> withRangeReader(block: ((Long, Int) -> ByteArray) -> T): T = block(::readRange)

    /** 释放远程文件句柄持有的共享资源，默认无需额外清理。 */
    override fun close() = Unit
}

/** 描述服务器在线时当前凭据的验证结果。 */
enum class AuthStatus { AUTHENTICATED, REQUIRED, REJECTED, SHARE_UNAVAILABLE }

/** 对已添加共享服务器进行连通性及凭据探测的结果。 */
sealed interface ProbeResult {
    /**
     * 已与服务器通信，可根据认证状态决定是否提示登录。
     *
     * @property authStatus 已验证、需要凭据或凭据被拒绝。
     */
    data class Online(
        val authStatus: AuthStatus,
    ) : ProbeResult

    /**
     * 共享目录当前无法访问。
     *
     * @property reason 向用户显示的连接失败原因。
     */
    data class Offline(
        val reason: String,
    ) : ProbeResult
}

/** 标记服务器要求登录或拒绝当前凭据的 I/O 异常。 */
class AuthenticationRequired : IOException("服务器需要有效凭据")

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
     * 区分共享可访问、需要登录、认证被拒绝以及离线等探测结果。
     *
     * @param server 待探测的已保存服务器。
     * @param credentials 探测时使用的登录凭据，可为空。
     * @return 服务器连通性及相应的认证状态或失败原因。
     */
    fun probe(
        server: LanServerConfig,
        credentials: LanCredentials?,
    ): ProbeResult =
        try {
            list(server, credentials, "")
            ProbeResult.Online(AuthStatus.AUTHENTICATED)
        } catch (_: AuthenticationRequired) {
            ProbeResult.Online(if (credentials == null) AuthStatus.REQUIRED else AuthStatus.REJECTED)
        } catch (_: ShareUnavailable) {
            ProbeResult.Online(AuthStatus.SHARE_UNAVAILABLE)
        } catch (_: javax.net.ssl.SSLException) {
            ProbeResult.Offline("证书不受信任或主机名不匹配")
        } catch (_: Exception) {
            ProbeResult.Offline("无法连接到共享目录")
        }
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
    if (name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name || name.any(Char::isISOControl)) return null
    return (cleanPath(parent) + name).joinToString("/")
}
