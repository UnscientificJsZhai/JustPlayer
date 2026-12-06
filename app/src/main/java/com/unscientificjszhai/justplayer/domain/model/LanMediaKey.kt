package com.unscientificjszhai.justplayer.domain.model

import java.net.URI

/**
 * 用服务器标识和共享内路径区分远端媒体。
 *
 * @property serverId 配置所属的服务器标识。
 * @property relativePath 文件相对于共享根的路径。
 */
data class LanMediaKey(
    val serverId: String,
    val relativePath: String,
) {
    /**
     * 把服务器标识和文件路径编码为可持久保存的媒体键。
     *
     * @return 采用 lan 协议前缀的媒体标识。
     */
    fun encode(): String = URI("lan", serverId, "/${relativePath.trim('/')}", null, null).toASCIIString()

    /** 解析共享媒体标识。 */
    companion object {
        /**
         * 解析编码后的共享媒体键并验证路径格式。
         *
         * @param key 可能表示远端媒体的稳定标识。
         * @return 还原的服务器和相对路径，无效或非共享标识返回空。
         */
        fun parse(key: String): LanMediaKey? {
            val uri = runCatching { URI(key) }.getOrNull() ?: return null
            val hasExtraComponents = uri.userInfo != null || uri.port != -1 || uri.query != null || uri.fragment != null
            if (uri.scheme != "lan" || uri.host == null || hasExtraComponents) return null
            val path = uri.path?.removePrefix("/") ?: return null
            if (path.split('/').any { !isMediaPathSegment(it) }) return null
            return LanMediaKey(uri.host, path)
        }

        private fun isMediaPathSegment(segment: String): Boolean {
            val dotEntry = segment == "." || segment == ".."
            return segment.isNotEmpty() && !dotEntry && segment.none { it == '\\' || it.isISOControl() }
        }
    }
}
