package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** 提供可观察的本地媒体索引以及主动刷新入口。 */
interface LocalMediaRepository {
    val library: Flow<LocalLibrary>

    /** 当前是否正在执行本地媒体索引扫描。 */
    val scanning: StateFlow<Boolean> get() = IdleScanningState

    /**
     * 根据索引定位视频，并在打开时向提供方读取当前文件签名。
     *
     * @param mediaKey 视频的稳定标识。
     * @return 当前仍可访问的视频，文件已移除时为空。
     */
    suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo?

    /**
     * 读取当前媒体索引中与目标视频同处一个目录的有序视频列表。
     *
     * @param mediaKey 目标视频的稳定标识。
     * @return 同目录视频列表；未收录或外部单文件时返回空列表。
     */
    suspend fun siblingVideos(mediaKey: String): List<MediaSource.LocalVideo> = emptyList()

    /** 请求根据当前存储与授权状态重新扫描媒体库。 */
    fun refresh()

    /** 仅当系统当前授予的文件或媒体访问权限相较最近一次扫描发生变化时，请求重新扫描媒体库。 */
    fun refreshIfPermissionChanged() = Unit

    /** 提供本地媒体仓库接口默认属性的共享空闲状态流。 */
    companion object {
        private val IdleScanningState: StateFlow<Boolean> = MutableStateFlow(false)
    }
}
