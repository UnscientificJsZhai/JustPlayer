package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.FileOperationResult
import com.unscientificjszhai.justplayer.domain.model.FileTransferMode
import com.unscientificjszhai.justplayer.domain.model.LocalDirectoryNode
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource

/** 提供本地视频文件与文件夹的权限检查、目录列举、重命名、删除、移动和复制能力。 */
interface LocalFileManagementRepository {
    /**
     * 判断当前是否可在 [directory] 内部修改文件、新建子目录或写入目标文件。
     *
     * @param directory 目标目录标识。
     * @return 具备该目录内部写权限时返回真。
     */
    suspend fun canWriteInto(directory: LocalFolderId): Boolean

    /**
     * 判断当前是否可修改 [folder] 目录本身（重命名、删除或移动）。
     *
     * @param folder 待修改的目录标识，根目录不可直接修改自身。
     * @return 目录非根且其父目录具备写权限时返回真。
     */
    suspend fun canModifyFolder(folder: LocalFolderId): Boolean

    /**
     * 列出当前可作为移动或复制目标的本地存储根入口。
     *
     * @return 可写入的存储卷与已授权文档树根列表。
     */
    suspend fun listWritableRoots(): List<LocalDirectoryNode>

    /**
     * 实时列出指定本地目录下的直接子目录（包含空文件夹）。
     *
     * @param parent 父目录标识。
     * @return 按名称排序的直接子目录节点列表。
     */
    suspend fun listSubdirectories(parent: LocalFolderId): List<LocalDirectoryNode>

    /**
     * 在指定本地目录内创建新的子目录。
     *
     * @param parent 父目录标识。
     * @param name 新子目录名称。
     * @return 操作结果，包含名称校验、冲突或权限错误。
     */
    suspend fun createDirectory(
        parent: LocalFolderId,
        name: String,
    ): FileOperationResult

    /**
     * 重命名指定本地视频文件。
     *
     * @param video 待重命名的本地视频。
     * @param parentFolder 视频所在的直接父目录。
     * @param newName 用户输入的新文件名。
     * @return 重命名结果。
     */
    suspend fun renameVideo(
        video: MediaSource.LocalVideo,
        parentFolder: LocalFolderId,
        newName: String,
    ): FileOperationResult

    /**
     * 重命名指定本地文件夹。
     *
     * @param folder 待重命名的目录标识。
     * @param newName 用户输入的新目录名。
     * @return 重命名结果。
     */
    suspend fun renameFolder(
        folder: LocalFolderId,
        newName: String,
    ): FileOperationResult

    /**
     * 永久删除指定本地视频文件。
     *
     * @param video 待删除的本地视频。
     * @param parentFolder 视频所在的直接父目录。
     * @return 删除结果。
     */
    suspend fun deleteVideo(
        video: MediaSource.LocalVideo,
        parentFolder: LocalFolderId,
    ): FileOperationResult

    /**
     * 递归永久删除指定本地文件夹及其全部内部内容。
     *
     * @param folder 待删除的目录标识。
     * @return 删除结果。
     */
    suspend fun deleteFolder(folder: LocalFolderId): FileOperationResult

    /**
     * 将本地视频文件移动或复制到目标目录。
     *
     * @param video 待处理的本地视频。
     * @param sourceParent 视频当前所在的父目录。
     * @param destinationFolder 目标目录标识。
     * @param mode 移动或复制模式。
     * @return 传输结果。
     */
    suspend fun transferVideo(
        video: MediaSource.LocalVideo,
        sourceParent: LocalFolderId,
        destinationFolder: LocalFolderId,
        mode: FileTransferMode,
    ): FileOperationResult

    /**
     * 将本地文件夹及其全部内容移动或复制到目标父目录。
     *
     * @param sourceFolder 待处理的源目录标识。
     * @param destinationParentFolder 目标父目录标识。
     * @param mode 移动或复制模式。
     * @return 传输结果。
     */
    suspend fun transferFolder(
        sourceFolder: LocalFolderId,
        destinationParentFolder: LocalFolderId,
        mode: FileTransferMode,
    ): FileOperationResult
}
