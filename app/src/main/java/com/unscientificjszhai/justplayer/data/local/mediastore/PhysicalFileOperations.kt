package com.unscientificjszhai.justplayer.data.local.mediastore

import com.unscientificjszhai.justplayer.domain.model.FileOperationError
import com.unscientificjszhai.justplayer.domain.model.FileOperationResult
import com.unscientificjszhai.justplayer.domain.model.FileTransferMode
import com.unscientificjszhai.justplayer.domain.model.LocalDirectoryNode
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

private const val PHYSICAL_COPY_BUFFER_BYTES = 64 * 1024

/** 封装基于 `java.io.File` 与 `java.nio.file.Files` 的安全本地文件系统读写操作。 */
internal object PhysicalFileOperations {
    /**
     * 校验用户输入的单个文件或文件夹名称，拒绝空白、点目录及路径分隔符。
     *
     * @param rawName 原始输入名称。
     * @return 去除首尾空白后的合法名称，非法时返回空。
     */
    fun validateEntryName(rawName: String): String? {
        val name = rawName.trim()
        val isDot = name == "." || name == ".."
        val hasIllegalChar = name.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }
        return if (name.isEmpty() || isDot || hasIllegalChar) null else name
    }

    /**
     * 列举指定物理目录下的直接子目录（跳过 Android 受限目录，包含空文件夹）。
     *
     * @param dir 物理父目录。
     * @param parentId 对应的逻辑目录标识。
     * @return 按名称排序的子目录节点列表。
     */
    fun listSubdirectories(
        dir: File,
        parentId: LocalFolderId,
    ): List<LocalDirectoryNode> {
        if (!dir.isDirectory || !dir.canRead()) return emptyList()
        val children =
            try {
                dir.listFiles().orEmpty()
            } catch (_: SecurityException) {
                emptyArray()
            }
        return children
            .filter { child ->
                child.isDirectory && !isRestrictedDirectory(parentId.relativePath, child.name)
            }.sortedBy { it.name.lowercase() }
            .map { child ->
                val rel = listOf(parentId.relativePath, child.name).filter(String::isNotEmpty).joinToString("/")
                LocalDirectoryNode(parentId.copy(relativePath = rel), child.name)
            }
    }

    /**
     * 在指定物理目录内创建新的子目录。
     *
     * @param parentDir 物理父目录。
     * @param validName 已通过合法性校验的目录名。
     * @return 创建结果。
     */
    fun createDirectory(
        parentDir: File,
        validName: String,
    ): FileOperationResult {
        if (!parentDir.isDirectory) return FileOperationResult.Failure(FileOperationError.SourceNotFound)
        val target = File(parentDir, validName)
        if (target.exists()) return FileOperationResult.Failure(FileOperationError.AlreadyExists)
        return try {
            Files.createDirectory(target.toPath())
            FileOperationResult.Success
        } catch (_: SecurityException) {
            FileOperationResult.Failure(FileOperationError.PermissionRequired)
        } catch (_: IOException) {
            FileOperationResult.Failure(FileOperationError.IoFailed)
        }
    }

    /**
     * 安全重命名物理文件或文件夹，兼容大小写不敏感文件系统中的仅大小写修改。
     *
     * @param source 待重命名的物理文件或目录。
     * @param validName 已通过合法性校验的新名称。
     * @return 包含操作结果及受影响物理路径列表的二元组。
     */
    fun rename(
        source: File,
        validName: String,
    ): Pair<FileOperationResult, List<String>> {
        if (!source.exists()) return FileOperationResult.Failure(FileOperationError.SourceNotFound) to emptyList()
        if (source.name == validName) return FileOperationResult.Success to emptyList()
        val parent = source.parentFile ?: return FileOperationResult.Failure(FileOperationError.IoFailed) to emptyList()
        val target = File(parent, validName)
        val caseOnlyChange = isSamePhysicalEntry(source, target) && source.name.equals(validName, ignoreCase = true)
        if (!caseOnlyChange && target.exists()) {
            return FileOperationResult.Failure(FileOperationError.AlreadyExists) to emptyList()
        }
        return try {
            if (caseOnlyChange) {
                renameCaseOnly(source, parent, target)
            } else {
                Files.move(source.toPath(), target.toPath())
            }
            FileOperationResult.Success to listOf(source.absolutePath, target.absolutePath)
        } catch (_: SecurityException) {
            FileOperationResult.Failure(FileOperationError.PermissionRequired) to emptyList()
        } catch (_: IOException) {
            FileOperationResult.Failure(FileOperationError.IoFailed) to emptyList()
        }
    }

    /**
     * 永久删除物理文件或递归删除物理目录（绝不跟随符号链接）。
     *
     * @param target 待删除的物理文件或目录。
     * @return 包含操作结果及受影响物理路径列表的二元组。
     */
    fun delete(target: File): Pair<FileOperationResult, List<String>> {
        if (!target.exists() && !Files.isSymbolicLink(target.toPath())) {
            return FileOperationResult.Failure(FileOperationError.SourceNotFound) to emptyList()
        }
        val affectedPaths = mutableListOf<String>()
        return try {
            if (target.isDirectory && !Files.isSymbolicLink(target.toPath())) {
                deleteDirectoryRecursively(target.toPath(), affectedPaths)
            } else {
                affectedPaths += target.absolutePath
                Files.delete(target.toPath())
            }
            FileOperationResult.Success to affectedPaths
        } catch (_: SecurityException) {
            FileOperationResult.Failure(FileOperationError.PermissionRequired) to emptyList()
        } catch (_: IOException) {
            FileOperationResult.Failure(FileOperationError.IoFailed) to emptyList()
        }
    }

    /**
     * 移动或复制物理文件或文件夹至目标物理父目录。
     *
     * @param source 源文件或文件夹。
     * @param destParent 目标物理父目录。
     * @param mode 移动或复制模式。
     * @param checkActive 在分块读写或目录遍历期间检查取消状态的回调。
     * @return 包含操作结果及受影响物理路径列表的二元组。
     */
    fun transfer(
        source: File,
        destParent: File,
        mode: FileTransferMode,
        checkActive: () -> Unit = {},
    ): Pair<FileOperationResult, List<String>> {
        val validationError = validateTransferPreconditions(source, destParent, mode)
        if (validationError != null) return FileOperationResult.Failure(validationError) to emptyList()
        val target = File(destParent, source.name)
        return try {
            if (mode == FileTransferMode.MOVE) {
                moveEntry(source, target, checkActive)
            } else {
                copyEntry(source, target, checkActive)
            }
        } catch (_: SecurityException) {
            FileOperationResult.Failure(FileOperationError.PermissionRequired) to emptyList()
        } catch (_: IOException) {
            FileOperationResult.Failure(FileOperationError.IoFailed) to emptyList()
        }
    }

    /**
     * 将任意输入流安全写入目标物理文件，先写入同目录临时文件并在完成后原子重命名，失败时清理残余。
     *
     * @param input 源输入流。
     * @param destDir 目标物理目录。
     * @param fileName 目标文件名。
     * @param checkActive 在分块读写或目录遍历期间检查取消状态的回调。
     * @return 包含操作结果及受影响物理路径列表的二元组。
     */
    fun copyStreamToFile(
        input: InputStream,
        destDir: File,
        fileName: String,
        checkActive: () -> Unit = {},
    ): Pair<FileOperationResult, List<String>> {
        if (!destDir.isDirectory) return FileOperationResult.Failure(FileOperationError.SourceNotFound) to emptyList()
        val target = File(destDir, fileName)
        if (target.exists()) return FileOperationResult.Failure(FileOperationError.AlreadyExists) to emptyList()
        val temp = File(destDir, ".justplayer_copy_${UUID.randomUUID()}.part")
        var completed = false
        return try {
            temp.outputStream().use { out ->
                val buffer = ByteArray(PHYSICAL_COPY_BUFFER_BYTES)
                while (true) {
                    checkActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                }
                out.flush()
            }
            Files.move(temp.toPath(), target.toPath())
            completed = true
            FileOperationResult.Success to listOf(target.absolutePath)
        } catch (_: SecurityException) {
            FileOperationResult.Failure(FileOperationError.PermissionRequired) to emptyList()
        } catch (_: IOException) {
            FileOperationResult.Failure(FileOperationError.IoFailed) to emptyList()
        } finally {
            if (!completed) runCatching { temp.delete() }
        }
    }

    private fun validateTransferPreconditions(
        source: File,
        destParent: File,
        mode: FileTransferMode,
    ): FileOperationError? {
        if (!source.exists() || !destParent.isDirectory) return FileOperationError.SourceNotFound
        if (source.isDirectory && isSelfOrDescendantPath(source, destParent)) {
            return FileOperationError.SubdirectoryConflict
        }
        val sourceParent = source.parentFile
        if (mode == FileTransferMode.MOVE && sourceParent != null && isSamePhysicalEntry(sourceParent, destParent)) {
            return FileOperationError.SameDestination
        }
        if (File(destParent, source.name).exists()) {
            return FileOperationResult.Failure(FileOperationError.AlreadyExists).error
        }
        return null
    }

    private fun moveEntry(
        source: File,
        target: File,
        checkActive: () -> Unit,
    ): Pair<FileOperationResult, List<String>> {
        val fastMoved =
            runCatching {
                Files.move(source.toPath(), target.toPath())
                true
            }.getOrDefault(false)
        if (fastMoved) {
            return FileOperationResult.Success to listOf(source.absolutePath, target.absolutePath)
        }
        val (copyResult, copiedPaths) = copyEntry(source, target, checkActive)
        if (copyResult is FileOperationResult.Failure) return copyResult to emptyList()
        val (deleteResult, deletedPaths) = delete(source)
        return if (deleteResult is FileOperationResult.Success) {
            FileOperationResult.Success to (deletedPaths + copiedPaths)
        } else {
            deleteResult to copiedPaths
        }
    }

    private fun copyEntry(
        source: File,
        target: File,
        checkActive: () -> Unit,
    ): Pair<FileOperationResult, List<String>> =
        if (source.isDirectory) {
            copyDirectory(source, target, checkActive)
        } else {
            source.inputStream().use { input ->
                copyStreamToFile(input, requireNotNull(target.parentFile), target.name, checkActive)
            }
        }

    private fun copyDirectory(
        sourceDir: File,
        targetDir: File,
        checkActive: () -> Unit,
    ): Pair<FileOperationResult, List<String>> {
        val createdPaths = mutableListOf<String>()
        var completed = false
        try {
            Files.createDirectory(targetDir.toPath())
            createdPaths += targetDir.absolutePath
            val children = sourceDir.listFiles().orEmpty()
            for (child in children) {
                checkActive()
                val childTarget = File(targetDir, child.name)
                val (step, stepPaths) = copyEntry(child, childTarget, checkActive)
                if (step is FileOperationResult.Failure) return step to emptyList()
                createdPaths += stepPaths
            }
            completed = true
            return FileOperationResult.Success to createdPaths
        } finally {
            if (!completed && targetDir.exists()) {
                runCatching { deleteDirectoryRecursively(targetDir.toPath(), mutableListOf()) }
            }
        }
    }

    private fun renameCaseOnly(
        source: File,
        parent: File,
        target: File,
    ) {
        val temp = File(parent, ".justplayer_rename_${UUID.randomUUID()}")
        Files.move(source.toPath(), temp.toPath(), StandardCopyOption.REPLACE_EXISTING)
        try {
            Files.move(temp.toPath(), target.toPath())
        } catch (error: IOException) {
            runCatching { Files.move(temp.toPath(), source.toPath()) }
            throw error
        }
    }

    private fun deleteDirectoryRecursively(
        root: Path,
        affectedPaths: MutableList<String>,
    ) {
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    affectedPaths += file.toAbsolutePath().toString()
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    dir: Path,
                    exc: IOException?,
                ): FileVisitResult {
                    if (exc != null) throw exc
                    affectedPaths += dir.toAbsolutePath().toString()
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun isSamePhysicalEntry(
        first: File,
        second: File,
    ): Boolean {
        val firstPath = runCatching { first.canonicalPath }.getOrDefault(first.absolutePath)
        val secondPath = runCatching { second.canonicalPath }.getOrDefault(second.absolutePath)
        return firstPath == secondPath
    }

    private fun isSelfOrDescendantPath(
        ancestor: File,
        candidate: File,
    ): Boolean {
        val ancestorPath = runCatching { ancestor.canonicalPath }.getOrDefault(ancestor.absolutePath)
        val candidatePath = runCatching { candidate.canonicalPath }.getOrDefault(candidate.absolutePath)
        return candidatePath == ancestorPath || candidatePath.startsWith("$ancestorPath${File.separator}")
    }

    private fun isRestrictedDirectory(
        parentRelativePath: String,
        name: String,
    ): Boolean = parentRelativePath == "Android" && (name.equals("data", ignoreCase = true) || name.equals("obb", ignoreCase = true))
}
