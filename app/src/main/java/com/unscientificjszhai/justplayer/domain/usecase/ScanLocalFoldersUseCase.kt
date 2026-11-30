package com.unscientificjszhai.justplayer.domain.usecase

import com.unscientificjszhai.justplayer.data.local.mediastore.LocatedVideo
import com.unscientificjszhai.justplayer.domain.model.LocalBrowserContents
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.LocalFolderSummary
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.treeLocation

/** 将去重后的本地视频整理成可从首页和目录层级访问的索引。 */
internal object ScanLocalFoldersUseCase {
    /**
     * 建立目录树、汇总各目录的视频数，并按媒体标识建立索引。
     *
     * @param files 已去重的视频及其目录入口。
     * @param authorizedRoots 用户授权的根目录及对应显示名。
     * @return 用于本地媒体导航与查找的扫描快照。
     */
    fun build(
        files: List<LocatedVideo>,
        authorizedRoots: Map<LocalFolderId, String>,
    ): LocalLibrary {
        val byFolder = files.flatMap { file -> (file.otherFolders + file.folder).map { it to file } }.groupBy({ it.first }, { it.second })
        val homeIds = files.map(LocatedVideo::folder).toSet() + authorizedRoots.keys
        val allFolders = (byFolder.keys + homeIds).flatMapTo(linkedSetOf()) { generateSequence(it, LocalFolderId::parent).toList() }
        val children = allFolders.groupBy(LocalFolderId::parent)
        val counts = mutableMapOf<LocalFolderId, Int>()
        byFolder.forEach { (folder, videos) ->
            generateSequence(folder, LocalFolderId::parent).forEach { counts[it] = counts.getOrDefault(it, 0) + videos.size }
        }

        fun volumeTitle(id: LocalFolderId): String =
            when {
                id.bucketKey == "primary" -> "内置存储"
                id.bucketKey.startsWith("content://") -> treeLocation(id.bucketKey)
                else -> "外部存储（${id.bucketKey.uppercase()}）"
            }

        fun title(id: LocalFolderId): String = authorizedRoots[id] ?: id.name.ifEmpty { volumeTitle(id) }

        fun summarize(ids: Collection<LocalFolderId>): List<LocalFolderSummary> {
            val names = ids.groupingBy { title(it).lowercase() }.eachCount()
            return ids
                .map { id ->
                    val name = title(id)
                    val count = "${counts.getOrDefault(id, 0)} 个视频"
                    val suffix =
                        if (names.getValue(name.lowercase()) > 1 || id.bucketKey != "primary") {
                            listOf(volumeTitle(id), id.relativePath, count).filter(String::isNotEmpty).joinToString(" · ")
                        } else {
                            count
                        }
                    LocalFolderSummary(id, name, suffix)
                }.sortedWith(compareBy({ it.title.lowercase() }, { it.id.bucketKey }, { it.id.relativePath }))
        }

        val contents =
            allFolders.associateWith { id ->
                LocalBrowserContents(
                    folders = summarize(children[id].orEmpty()),
                    videos = byFolder[id].orEmpty().map { it.video }.sortedBy { it.displayName.lowercase() },
                )
            }
        return LocalLibrary(summarize(homeIds), contents, files.associate { it.video.mediaKey to it.video })
    }
}
