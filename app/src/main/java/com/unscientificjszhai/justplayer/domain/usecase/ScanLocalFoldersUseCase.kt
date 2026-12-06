package com.unscientificjszhai.justplayer.domain.usecase

import com.unscientificjszhai.justplayer.domain.model.LocalBrowserContents
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.LocatedVideo
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.treeLocation

/** 将去重后的本地视频和目录结构整理成按文件树逐级浏览的索引。 */
internal object ScanLocalFoldersUseCase {
    private const val PRIMARY_BUCKET = "primary"
    private const val NOMEDIA_SUBTITLE = "包含 .nomedia · 未扫描此目录"

    /**
     * 建立本地文件树，按直接视频数与含视频直接子目录数汇总目录计数，并按需隐藏空目录及遵守 `.nomedia`。
     *
     * @param files 已去重的视频及其目录入口。
     * @param authorizedRoots 用户授权的根目录及对应显示名。
     * @param discoveredFolders 扫描到的物理或 SAF 目录集合。
     * @param nomediaFolders 因包含 `.nomedia` 而跳过内部扫描的目录集合。
     * @param showAllFolders 是否显示不含视频的目录及 `.nomedia` 目录入口。
     * @return 用于首页及本地目录逐级导航的扫描快照。
     */
    fun build(
        files: List<LocatedVideo>,
        authorizedRoots: Map<LocalFolderId, String>,
        discoveredFolders: Set<LocalFolderId> = emptySet(),
        nomediaFolders: Set<LocalFolderId> = emptySet(),
        showAllFolders: Boolean = false,
    ): LocalLibrary {
        fun isSelfOrDescendantOfNomedia(id: LocalFolderId): Boolean =
            generateSequence(id, LocalFolderId::parent).any { it in nomediaFolders }

        fun isStrictDescendantOfNomedia(id: LocalFolderId): Boolean =
            generateSequence(id.parent, LocalFolderId::parent).any { it in nomediaFolders }

        val (visibleVideos, directVideos) = indexVisibleVideos(files, ::isSelfOrDescendantOfNomedia)

        val hasVideosInSubtree =
            directVideos.keys
                .flatMapTo(linkedSetOf()) { folder ->
                    generateSequence(folder, LocalFolderId::parent).toList()
                }.filterNotTo(linkedSetOf(), ::isSelfOrDescendantOfNomedia)

        val candidateFolders =
            if (showAllFolders) {
                (hasVideosInSubtree + discoveredFolders + authorizedRoots.keys + nomediaFolders)
                    .filterNot(::isStrictDescendantOfNomedia)
            } else {
                hasVideosInSubtree
            }
        val allFolders =
            candidateFolders
                .flatMapTo(linkedSetOf()) { generateSequence(it, LocalFolderId::parent).toList() }
                .filterNotTo(linkedSetOf(), ::isStrictDescendantOfNomedia)

        val children = allFolders.groupBy(LocalFolderId::parent)

        fun volumeTitle(id: LocalFolderId): String =
            when {
                id.bucketKey == PRIMARY_BUCKET -> "内置存储"
                id.bucketKey.startsWith("content://") -> treeLocation(id.bucketKey)
                else -> "外部存储（${id.bucketKey.uppercase()}）"
            }

        fun title(id: LocalFolderId): String = authorizedRoots[id] ?: id.name.ifEmpty { volumeTitle(id) }

        fun countSummary(id: LocalFolderId): String {
            if (id in nomediaFolders) return NOMEDIA_SUBTITLE
            val directVideoCount = directVideos[id].orEmpty().size
            val videoSubdirCount = children[id].orEmpty().count { it in hasVideosInSubtree }
            val parts =
                buildList {
                    if (videoSubdirCount > 0) add("$videoSubdirCount 个子目录")
                    if (directVideoCount > 0) add("$directVideoCount 个视频")
                }
            return if (parts.isEmpty()) "0 个视频" else parts.joinToString(" · ")
        }

        fun summarize(ids: Collection<LocalFolderId>): List<LocalFolderSummary> {
            val names = ids.groupingBy { title(it).lowercase() }.eachCount()
            return ids
                .map { id ->
                    val name = title(id)
                    val summary = countSummary(id)
                    val isNomedia = id in nomediaFolders
                    val needsLocation = names.getValue(name.lowercase()) > 1 || id.bucketKey.startsWith("content://")
                    val subtitle =
                        if (needsLocation) {
                            listOf(volumeTitle(id), id.relativePath, summary).filter(String::isNotEmpty).joinToString(" · ")
                        } else {
                            summary
                        }
                    LocalFolderSummary(id, name, subtitle, isNomedia = isNomedia)
                }.sortedWith(compareBy({ it.title.lowercase() }, { it.id.bucketKey }, { it.id.relativePath }))
        }

        val primaryRoot = LocalFolderId(PRIMARY_BUCKET, "")
        val hiddenPrimary = primaryRoot in nomediaFolders
        val homeFoldersSource = homeFolderIds(primaryRoot, children, hiddenPrimary, showAllFolders)
        val homeContents =
            LocalBrowserContents(
                folders = summarize(homeFoldersSource),
                videos = if (hiddenPrimary) emptyList() else directVideos[primaryRoot].orEmpty(),
                isNomedia = hiddenPrimary,
            )

        val contents =
            allFolders.associateWith { id ->
                if (id in nomediaFolders) {
                    LocalBrowserContents(isNomedia = true)
                } else {
                    LocalBrowserContents(
                        folders = summarize(children[id].orEmpty()),
                        videos = directVideos[id].orEmpty(),
                        isNomedia = false,
                    )
                }
            }
        return LocalLibrary(homeContents, contents, visibleVideos.associateBy(MediaSource.LocalVideo::mediaKey))
    }

    private fun homeFolderIds(
        primaryRoot: LocalFolderId,
        children: Map<LocalFolderId?, List<LocalFolderId>>,
        hiddenPrimary: Boolean,
        showAllFolders: Boolean,
    ): List<LocalFolderId> {
        return if (hiddenPrimary) {
                if (showAllFolders) listOf(primaryRoot) + children[null].orEmpty().filter { it != primaryRoot } else emptyList()
            } else {
                children[primaryRoot].orEmpty() + children[null].orEmpty().filter { it.bucketKey != PRIMARY_BUCKET }
            }
    }

    /**
     * 所有可见视频及它们在文件树中的直接父目录映射。
     *
     * @property videos 忽略隐藏目录后可浏览的视频。
     * @property directVideos 各目录直接包含并去重排序的视频。
     */
    private data class VideoIndex(
        val videos: List<MediaSource.LocalVideo>,
        val directVideos: Map<LocalFolderId, List<MediaSource.LocalVideo>>,
    )

    private fun indexVisibleVideos(files: List<LocatedVideo>, hidden: (LocalFolderId) -> Boolean): VideoIndex {
        val visibleVideos = mutableListOf<MediaSource.LocalVideo>()
        val directVideoBuckets = mutableMapOf<LocalFolderId, MutableList<MediaSource.LocalVideo>>()
        for ((video, folder, otherFolders) in files) {
            val folders = (otherFolders + folder).filterNot(hidden)
            if (folders.isEmpty()) continue
            visibleVideos += video
            folders.forEach { folder ->
                directVideoBuckets.getOrPut(folder) { mutableListOf() } += video
            }
        }
        val directVideos: Map<LocalFolderId, List<MediaSource.LocalVideo>> =
            directVideoBuckets.mapValues { (_, list) ->
                list.distinctBy(MediaSource.LocalVideo::mediaKey).sortedBy { it.displayName.lowercase() }
            }
        return VideoIndex(visibleVideos, directVideos)
    }
}
