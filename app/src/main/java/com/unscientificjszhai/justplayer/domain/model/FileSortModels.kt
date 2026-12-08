package com.unscientificjszhai.justplayer.domain.model

import kotlinx.serialization.Serializable

/** 文件列表支持的排序字段。 */
@Serializable
enum class FileSortField {
    /** 按显示名称排序。 */
    NAME,

    /** 按文件字节大小排序。 */
    SIZE,

    /** 按文件或目录创建时间排序。 */
    CREATED_TIME,
}

/** 文件列表的排序方向。 */
@Serializable
enum class FileSortDirection {
    /** 正序（名称 A→Z、大小从小到大、创建时间从早到晚）。 */
    ASCENDING,

    /** 倒序（名称 Z→A、大小从大到小、创建时间从晚到早）。 */
    DESCENDING,
}

/**
 * 文件列表的排序字段与正倒序配置。
 *
 * @property field 排序依据字段，默认为按名称。
 * @property direction 排序方向，默认为正序。
 */
@Serializable
data class FileSortOption(
    val field: FileSortField = FileSortField.NAME,
    val direction: FileSortDirection = FileSortDirection.ASCENDING,
)

/** 集中管理本地目录、本地视频及局域网节点的文件列表排序规则。 */
object FileSorter {
    /**
     * 以大小写不敏感为主、区分大小写为辅的确定性规则比较两个文件或目录名称。
     *
     * @param first 第一个名称。
     * @param second 第二个名称。
     * @return 小于零表示前者在前，等于零表示完全相同，大于零表示后者在前。
     */
    fun compareFileNames(
        first: String,
        second: String,
    ): Int {
        val insensitive = String.CASE_INSENSITIVE_ORDER.compare(first, second)
        return if (insensitive != 0) insensitive else first.compareTo(second)
    }

    /**
     * 按选定排序规则排列本地目录；按名称或创建时间排序时同步跟随正倒序，按大小排序时保持名称正序。
     *
     * @param folders 待排序的本地目录列表。
     * @param option 当前生效的排序配置。
     * @return 排序后的本地目录列表。
     */
    fun sortFolders(
        folders: List<LocalFolderSummary>,
        option: FileSortOption,
    ): List<LocalFolderSummary> =
        folders.sortedWith { first, second ->
            val primary =
                when (option.field) {
                    FileSortField.NAME -> {
                        directed(compareFileNames(first.title, second.title), option.direction)
                    }

                    FileSortField.CREATED_TIME -> {
                        directed(first.createdAtEpochMs.compareTo(second.createdAtEpochMs), option.direction)
                    }

                    FileSortField.SIZE -> {
                        compareFileNames(first.title, second.title)
                    }
                }
            if (primary != 0) {
                primary
            } else {
                val byName = compareFileNames(first.title, second.title)
                if (byName != 0) {
                    byName
                } else {
                    val byBucket = first.id.bucketKey.compareTo(second.id.bucketKey)
                    if (byBucket != 0) byBucket else first.id.relativePath.compareTo(second.id.relativePath)
                }
            }
        }

    /**
     * 按选定排序规则排列本地视频列表，主字段相等时按名称正序及媒体键兜底。
     *
     * @param videos 待排序的本地视频列表。
     * @param option 当前生效的排序配置。
     * @return 排序后的本地视频列表。
     */
    fun sortLocalVideos(
        videos: List<MediaSource.LocalVideo>,
        option: FileSortOption,
    ): List<MediaSource.LocalVideo> =
        videos.sortedWith { first, second ->
            val primary =
                when (option.field) {
                    FileSortField.NAME -> {
                        directed(compareFileNames(first.displayName, second.displayName), option.direction)
                    }

                    FileSortField.SIZE -> {
                        directed(
                            first.signature.sizeBytes.coerceAtLeast(0L).compareTo(second.signature.sizeBytes.coerceAtLeast(0L)),
                            option.direction,
                        )
                    }

                    FileSortField.CREATED_TIME -> {
                        directed(first.createdAtEpochMs.compareTo(second.createdAtEpochMs), option.direction)
                    }
                }
            if (primary != 0) {
                primary
            } else {
                val byName = compareFileNames(first.displayName, second.displayName)
                if (byName != 0) byName else first.mediaKey.compareTo(second.mediaKey)
            }
        }

    /**
     * 按选定排序规则排列局域网目录与视频节点：目录始终置顶，按名称或创建时间时跟随正倒序，按大小时目录保持名称正序。
     *
     * @param nodes 待排序的局域网远程节点列表。
     * @param option 当前生效的排序配置。
     * @return 排序后的远程节点列表。
     */
    fun sortLanNodes(
        nodes: List<LanRemoteNode>,
        option: FileSortOption,
    ): List<LanRemoteNode> =
        nodes.sortedWith { first, second ->
            when {
                first.directory != second.directory -> {
                    if (first.directory) -1 else 1
                }

                first.directory -> {
                    compareLanDirectories(first, second, option)
                }

                else -> {
                    compareLanFiles(first, second, option)
                }
            }
        }

    private fun compareLanDirectories(
        first: LanRemoteNode,
        second: LanRemoteNode,
        option: FileSortOption,
    ): Int {
        val primary =
            when (option.field) {
                FileSortField.NAME -> directed(compareFileNames(first.name, second.name), option.direction)
                FileSortField.CREATED_TIME -> directed(first.createdAtEpochMs.compareTo(second.createdAtEpochMs), option.direction)
                FileSortField.SIZE -> compareFileNames(first.name, second.name)
            }
        if (primary != 0) return primary
        val byName = compareFileNames(first.name, second.name)
        return if (byName != 0) byName else first.relativePath.compareTo(second.relativePath)
    }

    private fun compareLanFiles(
        first: LanRemoteNode,
        second: LanRemoteNode,
        option: FileSortOption,
    ): Int {
        val primary =
            when (option.field) {
                FileSortField.NAME -> {
                    directed(compareFileNames(first.name, second.name), option.direction)
                }

                FileSortField.SIZE -> {
                    directed(
                        first.sizeBytes.coerceAtLeast(0L).compareTo(second.sizeBytes.coerceAtLeast(0L)),
                        option.direction,
                    )
                }

                FileSortField.CREATED_TIME -> {
                    directed(first.createdAtEpochMs.compareTo(second.createdAtEpochMs), option.direction)
                }
            }
        if (primary != 0) return primary
        val byName = compareFileNames(first.name, second.name)
        return if (byName != 0) byName else first.relativePath.compareTo(second.relativePath)
    }

    private fun directed(
        comparison: Int,
        direction: FileSortDirection,
    ): Int = if (direction == FileSortDirection.ASCENDING) comparison else -comparison
}
