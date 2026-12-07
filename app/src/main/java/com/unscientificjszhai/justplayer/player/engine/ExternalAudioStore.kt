package com.unscientificjszhai.justplayer.player.engine

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.data.lan.bridge.LoopbackRangeMediaServer
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * 描述一条已准备好的外挂音轨文件资源，持有本地文件描述符或局域网回环流桥接。
 *
 * @property key 外挂音轨来源的唯一键（本地 URI 字符串或编码后的局域网媒体键）。
 * @property sourceId 引擎内部分配的稳定外挂音轨来源标识（格式 `ext-audio:<序号>`）。
 * @property displayName 展示给用户的外挂音轨文件名。
 * @property fd 本地文件或内容 URI 打开的文件描述符，局域网来源为空。
 * @property loopbackUri 局域网音轨通过本地回环暴露的流地址，本地来源为空。
 * @property exactSeekable 当前外挂音轨来源是否支持精确随机定位。
 * @property remoteStream 局域网音轨对应的远程流，用于随会话关闭释放。
 * @property bridge 局域网音轨对应的回环 HTTP Range 服务，用于随会话关闭释放。
 */
internal class ExternalAudioEntry(
    val key: String,
    val sourceId: String,
    val displayName: String,
    val fd: ParcelFileDescriptor? = null,
    val loopbackUri: Uri? = null,
    val exactSeekable: Boolean = true,
    private val remoteStream: RandomAccessRemoteStream? = null,
    private val bridge: LoopbackRangeMediaServer? = null,
) : Closeable {
    /** 停止回环服务并释放持有的远程流与文件描述符。 */
    override fun close() {
        runCatching { bridge?.close() }
        runCatching { remoteStream?.close() }
        runCatching { fd?.close() }
    }
}

/**
 * 管理当前播放会话加载的外挂音轨来源，提供去重、打开与安全释放能力。
 */
internal class ExternalAudioStore : Closeable {
    private val entries = linkedMapOf<String, ExternalAudioEntry>()
    private var nextIndex = 1

    /** 返回当前已加载的全部外挂音轨来源，保持添加顺序。 */
    fun all(): List<ExternalAudioEntry> = entries.values.toList()

    /**
     * 按来源标识查找已加载的外挂音轨条目。
     *
     * @param sourceId 外挂音轨来源标识。
     * @return 匹配条目，未找到时为空。
     */
    fun findBySourceId(sourceId: String): ExternalAudioEntry? = entries.values.firstOrNull { it.sourceId == sourceId }

    /**
     * 从本地 URI 或局域网媒体键准备外挂音轨条目；若同键已加载则直接复用。
     *
     * @param context 用于打开本地文件描述符与查询文件名的上下文。
     * @param browser 用于读取局域网共享文件的仓库。
     * @param key 本地 URI 字符串或编码后的 [LanMediaKey]。
     * @param displayName 可选的展示文件名提示。
     * @return 注册成功的外挂音轨条目；打开失败时抛出异常。
     */
    suspend fun addOrGet(
        context: Context,
        browser: LanFileBrowserRepository,
        key: String,
        displayName: String? = null,
    ): ExternalAudioEntry {
        entries[key]?.let { return it }
        val sourceId = "ext-audio:${nextIndex++}"
        val lanKey = LanMediaKey.parse(key)
        val entry =
            if (lanKey != null) {
                openLanAudio(browser, lanKey, key, sourceId, displayName)
            } else {
                openLocalAudio(context, key, sourceId, displayName)
            }
        entries[key] = entry
        return entry
    }

    /**
     * 按来源标识移除并关闭对应的外挂音轨资源。
     *
     * @param sourceId 待移除的外挂音轨来源标识。
     * @return 成功找到并移除时为真。
     */
    fun removeBySourceId(sourceId: String): Boolean {
        val target = entries.values.firstOrNull { it.sourceId == sourceId } ?: return false
        entries.remove(target.key)
        target.close()
        return true
    }

    /** 释放并清空当前会话加载的全部外挂音轨。 */
    fun clear() {
        entries.values.forEach { it.close() }
        entries.clear()
        nextIndex = 1
    }

    override fun close() = clear()

    private suspend fun openLanAudio(
        browser: LanFileBrowserRepository,
        lanKey: LanMediaKey,
        rawKey: String,
        sourceId: String,
        displayName: String?,
    ): ExternalAudioEntry {
        val parent = lanKey.relativePath.substringBeforeLast('/', "")
        val node =
            browser.list(lanKey.serverId, parent).firstOrNull { !it.directory && it.relativePath == lanKey.relativePath }
                ?: LanRemoteNode(
                    relativePath = lanKey.relativePath,
                    name = displayName ?: lanKey.relativePath.substringAfterLast('/'),
                    directory = false,
                    sizeBytes = -1L,
                    lastModifiedEpochMs = 0L,
                )
        val remote = browser.open(lanKey.serverId, node)
        val served =
            object : RandomAccessRemoteStream by remote {
                override fun close() = Unit
            }
        val bridge = LoopbackRangeMediaServer {}
        return try {
            val url = bridge.registerSession { served }.loopbackUrl.toUri()
            ExternalAudioEntry(
                key = rawKey,
                sourceId = sourceId,
                displayName = displayName?.takeIf(String::isNotBlank) ?: node.name,
                loopbackUri = url,
                exactSeekable = remote.isExactSeekSupported,
                remoteStream = remote,
                bridge = bridge,
            )
        } catch (error: IOException) {
            runCatching { bridge.close() }
            runCatching { remote.close() }
            throw error
        } catch (error: IllegalStateException) {
            runCatching { bridge.close() }
            runCatching { remote.close() }
            throw error
        }
    }

    private fun openLocalAudio(
        context: Context,
        rawKey: String,
        sourceId: String,
        displayName: String?,
    ): ExternalAudioEntry {
        val uri = rawKey.toUri()
        val fd = openLocalDescriptor(context, uri) ?: throw IOException("无法打开本地音轨文件")
        val name = displayName?.takeIf(String::isNotBlank) ?: resolveLocalDisplayName(context, uri)
        return ExternalAudioEntry(
            key = rawKey,
            sourceId = sourceId,
            displayName = name,
            fd = fd,
            exactSeekable = true,
        )
    }

    private fun openLocalDescriptor(
        context: Context,
        uri: Uri,
    ): ParcelFileDescriptor? =
        when (uri.scheme) {
            ContentResolver.SCHEME_FILE -> {
                uri.path?.let(::File)?.takeIf(File::isFile)?.let { file ->
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                }
            }

            ContentResolver.SCHEME_CONTENT -> {
                context.contentResolver.openFileDescriptor(uri, "r")
            }

            else -> {
                null
            }
        }

    private fun resolveLocalDisplayName(
        context: Context,
        uri: Uri,
    ): String {
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
            val queried =
                runCatching {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { rows ->
                        if (rows.moveToFirst()) rows.getString(0) else null
                    }
                }.getOrNull()
            if (!queried.isNullOrBlank()) return queried
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank) ?: "外挂音轨"
    }
}
