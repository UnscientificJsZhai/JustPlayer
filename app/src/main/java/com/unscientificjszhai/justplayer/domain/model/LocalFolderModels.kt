package com.unscientificjszhai.justplayer.domain.model

import java.net.URI

/**
 * 由存储卷或授权文档树及相对路径确定的本地目录。
 *
 * @property bucketKey 区分存储卷或文档树的标识。
 * @property relativePath 相对卷根或文档树根的目录路径。
 * @property name 相对路径的最后一段。
 * @property parent 上级目录标识，当前目录为根时为空。
 */
data class LocalFolderId(
    val bucketKey: String,
    val relativePath: String,
) {
    val name: String get() = relativePath.substringAfterLast('/')
    val parent: LocalFolderId? get() = if (relativePath.isEmpty()) null else copy(relativePath = relativePath.substringBeforeLast('/', ""))

    /**
     * 判断当前目录是否与 [ancestor] 相同，或位于 [ancestor] 的任意层级子目录内。
     *
     * @param ancestor 作为比较基准的祖先目录标识。
     * @return 同存储源且当前目录等于或深于 [ancestor] 时为真。
     */
    fun isSelfOrDescendantOf(ancestor: LocalFolderId): Boolean {
        if (bucketKey != ancestor.bucketKey) return false
        if (ancestor.relativePath.isEmpty()) return true
        return relativePath == ancestor.relativePath || relativePath.startsWith("${ancestor.relativePath}/")
    }

    /**
     * 判断当前目录是否严格位于 [ancestor] 内部的下级目录中（不包含自身）。
     *
     * @param ancestor 作为比较基准的祖先目录标识。
     * @return 当前目录不等于 [ancestor] 且为其子孙目录时为真。
     */
    fun isStrictDescendantOf(ancestor: LocalFolderId): Boolean = this != ancestor && isSelfOrDescendantOf(ancestor)
}

/**
 * 从文档树 URI 提取提供方与已解码的根文档 ID，供同名目录显示来源。
 *
 * @param treeUri 系统文档选择器返回的树 URI。
 * @return 提供方和根位置，旧记录无法解析时返回原标识。
 */
internal fun treeLocation(treeUri: String): String {
    val uri = runCatching { URI(treeUri) }.getOrNull() ?: return treeUri
    val provider = uri.authority ?: return treeUri
    val root = uri.path?.substringAfter("/tree/", "")?.takeIf { it.isNotEmpty() } ?: return treeUri
    return "$provider · $root"
}

/**
 * 本地目录列表中展示的单个目录入口。
 *
 * @property id 打开该目录的标识。
 * @property title 显示给用户的目录名。
 * @property subtitle 视频与含视频子目录数量、来源提示或 `.nomedia` 未扫描说明。
 * @property isNomedia 该目录是否因包含 `.nomedia` 而跳过内部扫描。
 * @property createdAtEpochMs 目录创建时间戳，单位为毫秒，未知时为 0。
 */
data class LocalFolderSummary(
    val id: LocalFolderId,
    val title: String,
    val subtitle: String,
    val isNomedia: Boolean = false,
    val createdAtEpochMs: Long = 0L,
)

/**
 * 已持久授权的 SAF 目录。
 *
 * @property treeUri 用于访问文档树的 URI。
 * @property displayName 授权目录的显示名称。
 * @property displayPathHint 帮助区分同名目录的路径提示。
 * @property addedAtEpochMs 添加授权的时间戳，单位为毫秒。
 */
data class AuthorizedDirectory(
    val treeUri: String,
    val displayName: String,
    val displayPathHint: String,
    val addedAtEpochMs: Long,
)

/**
 * 本地目录中的直接子目录和视频。
 *
 * @property folders 可继续进入的子目录。
 * @property videos 直接位于本目录的视频。
 * @property isNomedia 当前目录是否包含 `.nomedia` 而未扫描内部。
 */
data class LocalBrowserContents(
    val folders: List<LocalFolderSummary> = emptyList(),
    val videos: List<MediaSource.LocalVideo> = emptyList(),
    val isNomedia: Boolean = false,
)

/**
 * 一次扫描生成的首页根内容、目录内容和媒体标识索引。
 *
 * @property homeContents 在首页本地根层级直接展示的子目录与直属视频。
 * @property byFolder 按目录标识索引的浏览内容。
 * @property byMediaKey 按稳定标识索引的视频。
 */
data class LocalLibrary(
    val homeContents: LocalBrowserContents = LocalBrowserContents(),
    private val byFolder: Map<LocalFolderId, LocalBrowserContents> = emptyMap(),
    private val byMediaKey: Map<String, MediaSource.LocalVideo> = emptyMap(),
) {
    /** 首页本地根层级显示的目录列表。 */
    val homeFolders: List<LocalFolderSummary> get() = homeContents.folders

    /**
     * 读取指定目录在当前扫描快照中的内容。
     *
     * @param id 要浏览的目录标识。
     * @return 该目录中的子目录和视频，无条目时返回空内容。
     */
    fun contents(id: LocalFolderId): LocalBrowserContents = byFolder[id] ?: LocalBrowserContents()

    /**
     * 在当前扫描快照中按稳定标识查找视频。
     *
     * @param mediaKey 目标视频的稳定标识。
     * @return 对应的本地视频，当前不可见时为空。
     */
    fun video(mediaKey: String): MediaSource.LocalVideo? = byMediaKey[mediaKey]

    /**
     * 查找当前扫描快照中与指定视频同处一个直接目录的有序视频列表。
     *
     * @param mediaKey 目标视频的稳定标识。
     * @return 同目录有序视频列表，未命中或无所属目录时返回空列表。
     */
    fun siblingsOf(mediaKey: String): List<MediaSource.LocalVideo> {
        if (homeContents.videos.any { it.mediaKey == mediaKey }) {
            return homeContents.videos
        }
        return byFolder.values
            .firstOrNull { folder -> folder.videos.any { it.mediaKey == mediaKey } }
            ?.videos
            .orEmpty()
    }
}

/**
 * 记录扫描所得视频以及可从哪些目录浏览到它。
 *
 * @property video 可播放的本地媒体源。
 * @property folder 视频主要归属的目录。
 * @property otherFolders 指向同一视频的其他目录入口。
 */
data class LocatedVideo(
    val video: MediaSource.LocalVideo,
    val folder: LocalFolderId,
    val otherFolders: Set<LocalFolderId> = emptySet(),
)
