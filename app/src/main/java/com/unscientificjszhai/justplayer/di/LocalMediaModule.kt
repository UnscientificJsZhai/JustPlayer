package com.unscientificjszhai.justplayer.di

import com.unscientificjszhai.justplayer.data.local.mediastore.AndroidLocalFileManagementRepository
import com.unscientificjszhai.justplayer.data.local.mediastore.AndroidLocalMediaRepository
import com.unscientificjszhai.justplayer.data.local.mediastore.PersistedDirectoryRepository
import com.unscientificjszhai.justplayer.data.playback.FfmpegMediaInfoRepository
import com.unscientificjszhai.justplayer.data.playback.MediaResolver
import com.unscientificjszhai.justplayer.data.playback.WatchProgressRepository
import com.unscientificjszhai.justplayer.data.subtitle.SubtitleLoader
import com.unscientificjszhai.justplayer.data.thumbnail.LocalVideoThumbnailLoader
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import com.unscientificjszhai.justplayer.domain.repository.ExternalSubtitleRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalFileManagementRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalThumbnailRepository
import com.unscientificjszhai.justplayer.domain.repository.MediaInfoRepository
import com.unscientificjszhai.justplayer.domain.repository.MediaSourceResolver
import com.unscientificjszhai.justplayer.domain.repository.WatchHistoryRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** 绑定本地媒体索引、文档树授权、缩略图、字幕及播放记录的仓库实现。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class LocalMediaModule {
    /**
     * 绑定组合系统媒体库和 SAF 扫描的仓库。
     *
     * @param repository Android 平台的本地媒体仓库实现。
     * @return 用于浏览本地媒体的仓库。
     */
    @Binds
    abstract fun localMedia(repository: AndroidLocalMediaRepository): LocalMediaRepository

    /**
     * 绑定管理持久 SAF 授权的仓库。
     *
     * @param repository 协调系统授权与数据库的目录仓库实现。
     * @return 授权目录仓库接口。
     */
    @Binds
    abstract fun directories(repository: PersistedDirectoryRepository): AuthorizedDirectoryRepository

    /**
     * 绑定本地视频缩略图仓库接口。
     *
     * @param repository 基于媒体库与元数据读取器的本地缩略图实现。
     * @return 本地缩略图加载接口。
     */
    @Binds
    abstract fun localThumbnails(repository: LocalVideoThumbnailLoader): LocalThumbnailRepository

    /**
     * 绑定外挂字幕扫描与加载仓库接口。
     *
     * @param repository 读取并转码本地与共享字幕的实现。
     * @return 外挂字幕仓库接口。
     */
    @Binds
    abstract fun externalSubtitles(repository: SubtitleLoader): ExternalSubtitleRepository

    /**
     * 绑定媒体来源解析仓库接口。
     *
     * @param repository 按媒体键解析本地与共享来源的实现。
     * @return 媒体来源解析接口。
     */
    @Binds
    abstract fun mediaResolver(repository: MediaResolver): MediaSourceResolver

    /**
     * 绑定观看进度与逐媒体设置仓库接口。
     *
     * @param repository 基于 Room 持久化观看历史的实现。
     * @return 观看历史仓库接口。
     */
    @Binds
    abstract fun watchHistory(repository: WatchProgressRepository): WatchHistoryRepository

    /**
     * 绑定本地视频文件与文件夹管理仓库接口。
     *
     * @param repository 协调物理存储卷与 SAF 文档树的文件管理实现。
     * @return 本地文件管理仓库接口。
     */
    @Binds
    abstract fun localFileManagement(repository: AndroidLocalFileManagementRepository): LocalFileManagementRepository

    /**
     * 绑定媒体容器与轨道信息探测仓库接口。
     *
     * @param repository 基于 FFmpeg 解复用器与系统元数据读取器的实现。
     * @return 媒体信息探测仓库接口。
     */
    @Binds
    abstract fun mediaInfo(repository: FfmpegMediaInfoRepository): MediaInfoRepository
}
