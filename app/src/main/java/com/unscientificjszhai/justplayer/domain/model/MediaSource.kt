package com.unscientificjszhai.justplayer.domain.model

import kotlinx.serialization.Serializable

/**
 * 以文件大小和最后修改时间判断媒体内容是否已被替换。
 *
 * @property sizeBytes 文件大小，单位为字节。
 * @property lastModifiedEpochMs 文件最后修改时间戳，单位为毫秒。
 */
@Serializable
data class ContentSignature(
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long,
)

/**
 * 跨 MediaStore 和 SAF 识别本地文件的卷、相对目录与文件名。
 *
 * @property normalizedVolumeId 已规范化的存储卷标识。
 * @property normalizedRelativeDir 卷下不含首尾分隔符的相对目录。
 * @property fileName 保留扩展名的文件名。
 */
@Serializable
data class CanonicalFileIdentity(
    val normalizedVolumeId: String,
    val normalizedRelativeDir: String,
    val fileName: String,
) {
    /**
     * 将卷、相对目录和文件名组合为本地媒体键。
     *
     * @return 带 local 协议前缀的稳定标识。
     */
    fun key(): String =
        "local://$normalizedVolumeId/" + listOf(normalizedRelativeDir, fileName).filter(String::isNotEmpty).joinToString("/")
}

/** 描述可播放媒体的稳定标识、显示名及内容签名。 */
@Serializable
sealed interface MediaSource {
    val mediaKey: String
    val displayName: String
    val signature: ContentSignature
    val createdAtEpochMs: Long get() = signature.lastModifiedEpochMs

    /**
     * 记录本地视频的稳定标识、播放 URI、文件签名及已知的父目录授权信息。
     *
     * @property mediaKey 视频的稳定标识。
     * @property displayName 界面显示的文件名。
     * @property signature 检测文件替换的大小与修改时间。
     * @property playbackUri 播放器可读取的本地 URI。
     * @property canonicalIdentity 可解析时的卷和文件路径标识。
     * @property safParentTreeUri 授予父目录读取权限的文档树 URI。
     * @property durationMs 已知视频时长，单位为毫秒。
     * @property safParentDocumentId 树内实际父目录的文档 ID。
     * @property createdAtEpochMs 文件创建或入库时间戳，单位为毫秒，不可获取时回退为最后修改时间。
     */
    @Serializable
    data class LocalVideo(
        override val mediaKey: String,
        override val displayName: String,
        override val signature: ContentSignature,
        val playbackUri: String,
        val canonicalIdentity: CanonicalFileIdentity?,
        val safParentTreeUri: String?,
        val durationMs: Long?,
        val safParentDocumentId: String? = null,
        override val createdAtEpochMs: Long = signature.lastModifiedEpochMs,
    ) : MediaSource

    /**
     * 通过已保存服务器和共享内路径定位的远程视频。
     *
     * @property serverId 视频所在服务器的稳定标识。
     * @property relativePath 视频相对共享根的路径。
     * @property displayName 播放器显示的文件名。
     * @property signature 用于识别内容替换的文件签名。
     * @property createdAtEpochMs 远端报告的文件创建时间戳，单位为毫秒，不可获取时回退为最后修改时间。
     * @property mediaKey 由服务器和相对路径生成的稳定媒体键。
     */
    @Serializable
    data class LanVideo(
        val serverId: String,
        val relativePath: String,
        override val displayName: String,
        override val signature: ContentSignature,
        override val createdAtEpochMs: Long = signature.lastModifiedEpochMs,
    ) : MediaSource {
        override val mediaKey: String get() = LanMediaKey(serverId, relativePath).encode()
    }
}
