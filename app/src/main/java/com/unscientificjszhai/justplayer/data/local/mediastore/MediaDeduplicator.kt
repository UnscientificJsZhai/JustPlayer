package com.unscientificjszhai.justplayer.data.local.mediastore

import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource

/**
 * 记录扫描所得视频以及可从哪些目录浏览到它。
 *
 * @property video 可播放的本地媒体源。
 * @property folder 视频主要归属的目录。
 * @property otherFolders 指向同一视频的其他目录入口。
 */
internal data class LocatedVideo(
    val video: MediaSource.LocalVideo,
    val folder: LocalFolderId,
    val otherFolders: Set<LocalFolderId> = emptySet(),
)

/**
 * 使用设备号和 inode 识别指向同一文件的不同 URI。
 *
 * @property device 文件系统的设备号。
 * @property inode 文件在该设备中的 inode 编号。
 */
internal data class FileNode(
    val device: Long,
    val inode: Long,
)

/** 协调 MediaStore 与 SAF 的标识，合并指向同一文件的扫描结果。 */
internal object MediaDeduplicator {
    /**
     * 将主共享存储卷别名 external_primary 映射为 primary，并将其他卷名转为小写。
     *
     * @param volume 媒体库或文档提供方返回的卷名。
     * @return 用于目录和媒体标识的规范化卷名。
     */
    fun volumeId(volume: String): String = if (volume.equals("external_primary", ignoreCase = true)) "primary" else volume.lowercase()

    /**
     * 规范化卷名并移除目录首尾的斜杠，再与文件名组合为本地文件标识。
     *
     * @param volume 文件所在存储卷。
     * @param directory 相对存储卷的目录路径。
     * @param name 保留扩展名的文件名。
     * @return 可跨扫描来源比较的文件标识。
     */
    fun identity(
        volume: String,
        directory: String,
        name: String,
    ) = CanonicalFileIdentity(volumeId(volume), directory.trim('/'), name)

    /**
     * 从系统外部存储提供方的文档 ID 解析目录标识。
     *
     * @param authority 文档提供方的 authority。
     * @param documentId 提供方返回的文档 ID。
     * @return 可识别的卷和相对目录，其他提供方或无效格式返回空。
     */
    fun externalFolder(
        authority: String?,
        documentId: String,
    ): LocalFolderId? {
        if (authority != "com.android.externalstorage.documents" || ':' !in documentId) return null
        val volume = documentId.substringBefore(':')
        if (volume.isEmpty()) return null
        return LocalFolderId(volumeId(volume), documentId.substringAfter(':').trim('/'))
    }

    /**
     * 按媒体标识或文件节点合并系统库与 SAF 视频，保留每个文件的目录归属。
     *
     * @param mediaStore 系统媒体库扫描结果。
     * @param documents 已授权文档树的扫描结果。
     * @param nodeOf 查询 URI 对应设备号与 inode 的函数。
     * @return 合并重复文件后的本地视频列表。
     */
    fun merge(
        mediaStore: List<LocatedVideo>,
        documents: List<LocatedVideo>,
        nodeOf: (String) -> FileNode?,
    ): List<LocatedVideo> {
        val merged = mediaStore.associateByTo(linkedMapOf()) { it.video.mediaKey }
        val possibleMatches = (mediaStore + documents).groupBy { it.video.displayName to it.video.signature.sizeBytes }
        val nodes = mutableMapOf<String, FileNode?>()

        fun node(uri: String): FileNode? {
            if (uri !in nodes) nodes[uri] = nodeOf(uri)
            return nodes[uri]
        }

        documents.forEach { document ->
            val file = document.video
            val prior = merged[file.mediaKey]
            val match =
                when {
                    prior != null -> {
                        prior
                    }

                    else -> {
                        val group = possibleMatches.getValue(file.displayName to file.signature.sizeBytes)
                        val candidates =
                            group.filter {
                                it.video.mediaKey in merged && (file.canonicalIdentity == null || it.video.canonicalIdentity == null)
                            }
                        if (candidates.isEmpty()) {
                            null
                        } else {
                            node(file.playbackUri)?.let { id -> candidates.firstOrNull { node(it.video.playbackUri) == id } }
                        }
                    }
                }
            if (match == null) {
                merged[file.mediaKey] = document
            } else {
                val existing = merged.getValue(match.video.mediaKey)
                merged[match.video.mediaKey] =
                    existing.copy(
                        video =
                            existing.video.copy(
                                safParentTreeUri = file.safParentTreeUri,
                                safParentDocumentId = file.safParentDocumentId,
                            ),
                        otherFolders = (existing.otherFolders + document.folder) - existing.folder,
                    )
            }
        }
        return merged.values.toList()
    }
}
