package com.unscientificjszhai.justplayer.data.playback

import com.unscientificjszhai.justplayer.domain.model.AuthenticationRequired
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.FileSorter
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.isVideoFileName
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.MediaSourceResolver
import com.unscientificjszhai.justplayer.domain.repository.ResolvedMedia
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.first
import java.io.FileNotFoundException
import javax.inject.Inject

/**
 * 从本地媒体库或共享文件所在目录重新查找媒体并读取当前文件签名。
 *
 * @param local 提供本地媒体库快照的仓库。
 * @param remote 枚举局域网共享目录的仓库。
 * @param settings 提供当前全局文件排序偏好的设置仓库。
 */
class MediaResolver
    @Inject
    constructor(
        private val local: LocalMediaRepository,
        private val remote: LanFileBrowserRepository,
        private val settings: SettingsRepository,
    ) : MediaSourceResolver {
        /**
         * 使用默认内存排序设置的构造入口，便于不涉及持久化设置的调用方与测试构造。
         *
         * @param local 提供本地媒体库快照的仓库。
         * @param remote 枚举局域网共享目录的仓库。
         */
        constructor(
            local: LocalMediaRepository,
            remote: LanFileBrowserRepository,
        ) : this(local, remote, SettingsRepository.inMemory())

    /**
     * 按稳定媒体键查找可打开的文件，文件已移除时抛出异常。
     *
     * @param mediaKey 本地媒体键或编码后的共享文件键。
     * @return 含当前文件签名的本地或局域网媒体来源。
     */
    override suspend fun resolve(mediaKey: String): MediaSource = resolveWithSiblings(mediaKey).source

    /**
     * 按稳定媒体键查找可打开的文件，并复用单次目录列表读取同目录有序视频。
     *
     * @param mediaKey 本地媒体键或编码后的共享文件键。
     * @return 含当前文件签名及同目录相邻视频列表的解析结果。
     */
    override suspend fun resolveWithSiblings(mediaKey: String): ResolvedMedia {
        val key = LanMediaKey.parse(mediaKey)
        if (key == null) {
            val video =
                local.resolveVideo(mediaKey)
                    ?: throw FileNotFoundException("本地视频已移除或访问权限已变更")
            return ResolvedMedia(video, local.siblingVideos(video.mediaKey))
        }
        val parent = key.relativePath.substringBeforeLast('/', "")
        val siblings =
            try {
                remote.list(key.serverId, parent)
            } catch (failure: AuthenticationRequired) {
                throw AuthenticationRequired(LanLoginTarget(parent), failure)
            }
        val file =
            siblings.firstOrNull { !it.directory && it.relativePath == key.relativePath }
                ?: throw FileNotFoundException("共享视频已移除")
        val current =
            MediaSource.LanVideo(
                key.serverId,
                key.relativePath,
                file.name,
                ContentSignature(file.sizeBytes, file.lastModifiedEpochMs),
                createdAtEpochMs = file.createdAtEpochMs,
            )
        val sort = settings.settings.first().appearance.fileSort
        val siblingVideos =
            FileSorter
                .sortLanNodes(
                    siblings.filter { !it.directory && isVideoFileName(it.name) },
                    sort,
                ).map { node ->
                    MediaSource.LanVideo(
                        key.serverId,
                        node.relativePath,
                        node.name,
                        ContentSignature(node.sizeBytes, node.lastModifiedEpochMs),
                        createdAtEpochMs = node.createdAtEpochMs,
                    )
                }
        return ResolvedMedia(current, siblingVideos)
    }
}
