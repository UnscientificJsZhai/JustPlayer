package com.unscientificjszhai.justplayer.data.playback

import com.unscientificjszhai.justplayer.domain.model.AuthenticationRequired
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.MediaSourceResolver
import java.io.FileNotFoundException
import javax.inject.Inject

/**
 * 从本地媒体库或共享文件所在目录重新查找媒体并读取当前文件签名。
 *
 * @param local 提供本地媒体库快照的仓库。
 * @param remote 枚举局域网共享目录的仓库。
 */
class MediaResolver
    @Inject
    constructor(
        private val local: LocalMediaRepository,
        private val remote: LanFileBrowserRepository,
    ) : MediaSourceResolver {
        /**
         * 按稳定媒体键查找可打开的文件，文件已移除时抛出异常。
         *
         * @param mediaKey 本地媒体键或编码后的共享文件键。
         * @return 含当前文件签名的本地或局域网媒体来源。
         */
        override suspend fun resolve(mediaKey: String): MediaSource {
            val key =
                LanMediaKey.parse(mediaKey) ?: return local.resolveVideo(mediaKey)
                    ?: throw FileNotFoundException("本地视频已移除或访问权限已变更")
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
            return MediaSource.LanVideo(
                key.serverId,
                key.relativePath,
                file.name,
                ContentSignature(file.sizeBytes, file.lastModifiedEpochMs),
            )
        }
    }
