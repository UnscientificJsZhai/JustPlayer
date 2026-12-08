package com.unscientificjszhai.justplayer.domain.model

/** 标识本地文件或文件夹跨目录操作的方式。 */
enum class FileTransferMode {
    MOVE,
    COPY,
}

/**
 * 表示目标目录选择器中可浏览或选中的单个本地目录节点。
 *
 * @property id 目录在存储卷或授权文档树中的稳定标识。
 * @property displayName 在界面展示的目录名称。
 * @property subtitle 可选的来源或路径说明，无需区分时为空。
 */
data class LocalDirectoryNode(
    val id: LocalFolderId,
    val displayName: String,
    val subtitle: String? = null,
)

/** 描述本地文件或文件夹管理操作失败的具体原因。 */
sealed interface FileOperationError {
    /** 缺少目标存储源或父目录的写权限，需要用户授予文件管理权限。 */
    data object PermissionRequired : FileOperationError

    /** 用户输入的文件或文件夹名称为空、为点目录或包含非法分隔符。 */
    data object InvalidName : FileOperationError

    /** 目标目录下已存在同名文件或文件夹，拒绝静默覆盖。 */
    data object AlreadyExists : FileOperationError

    /** 移动操作的目标父目录与源文件或文件夹当前所在目录相同。 */
    data object SameDestination : FileOperationError

    /** 试图将文件夹移动或复制到其自身或任意子目录内。 */
    data object SubdirectoryConflict : FileOperationError

    /** 待操作的源文件或文件夹已不存在或无法访问。 */
    data object SourceNotFound : FileOperationError

    /** 底层文件系统或文档提供方读写失败（如空间不足或 I/O 异常）。 */
    data object IoFailed : FileOperationError
}

/** 表示一次本地文件或文件夹管理操作的执行结果。 */
sealed interface FileOperationResult {
    /** 操作已成功完成并通知媒体索引刷新。 */
    data object Success : FileOperationResult

    /**
     * 操作未完成，携带具体错误类型供界面反馈。
     *
     * @property error 失败原因分类。
     */
    data class Failure(
        val error: FileOperationError,
    ) : FileOperationResult
}

/**
 * 聚合文件浏览页展示的媒体文件属性与探测到的容器和轨道详情。
 *
 * @property displayName 媒体文件名。
 * @property location 便于用户识别的文件路径或服务器共享位置。
 * @property sizeBytes 文件大小，单位为字节，未知时为非正数。
 * @property lastModifiedEpochMs 文件最后修改时间戳，单位为毫秒，未知时为非正数。
 * @property durationMs 媒体总时长，单位为毫秒，未知或尚未探测完成时为空。
 * @property containerFormat 格式化后的容器格式名称，未知时为空。
 * @property videoTracks 各条视频轨的中文摘要列表。
 * @property audioTracks 各条音频轨的中文摘要列表。
 * @property subtitleTracks 各条内置字幕轨的中文摘要列表。
 */
data class MediaDetailsInfo(
    val displayName: String,
    val location: String,
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long,
    val durationMs: Long? = null,
    val containerFormat: String? = null,
    val videoTracks: List<String> = emptyList(),
    val audioTracks: List<String> = emptyList(),
    val subtitleTracks: List<String> = emptyList(),
)
