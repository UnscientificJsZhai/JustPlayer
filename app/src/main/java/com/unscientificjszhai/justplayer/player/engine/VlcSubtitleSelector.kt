package com.unscientificjszhai.justplayer.player.engine

import android.net.Uri
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCUtil
import java.security.MessageDigest

/** 按 VLC 4 外挂轨道 ID 中源 MRL 的 MD5 前缀区分外挂字幕与内置字幕。 */
internal class VlcSubtitleSelector {
    private val sources = mutableSetOf<String>()

    /**
     * 检查轨道是否来自本次会话已登记的外挂字幕源。
     *
     * @param id VLC 报告的轨道标识。
     * @return 轨道前缀与已登记字幕源匹配时为真。
     */
    fun isExternal(id: String): Boolean = id.substringBefore('/') in sources

    /** 清除上一次会话登记的字幕源前缀。 */
    fun reset() = sources.clear()

    /**
     * 等待播放器就绪，加载外挂字幕并确认 VLC 只选中了该轨道。
     *
     * @param session 接收字幕的 VLC 播放会话。
     * @param state 用于等待引擎就绪和轨道选择生效的状态流。
     * @param uri 外挂字幕文件地址。
     * @return 实际选中的轨道标识；出错或等待超时时为空。
     */
    suspend fun add(
        session: MediaPlayer,
        state: StateFlow<PlaybackSessionState>,
        uri: Uri,
    ): String? =
        withTimeoutOrNull(8000) {
            val ready = state.first { it.status in setOf(PlaybackStatus.PLAYING, PlaybackStatus.PAUSED, PlaybackStatus.ERROR) }
            if (ready.status == PlaybackStatus.ERROR) return@withTimeoutOrNull null
            val url = VLCUtil.encodeVLCUri(uri)
            val prefix = MessageDigest.getInstance("MD5").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
            sources.add(prefix)

            fun track() = session.getTracks(IMedia.Track.Type.Text).orEmpty().firstOrNull { it.id.substringBefore('/') == prefix }
            if (track() == null) {
                if (!session.addSlave(IMedia.Slave.Type.Subtitle, uri, false)) return@withTimeoutOrNull null
                state.first { it.status == PlaybackStatus.ERROR || track() != null }
            }
            val id = track()?.id ?: return@withTimeoutOrNull null
            session.selectTracks(IMedia.Track.Type.Text, id)
            val selected =
                state.first { playback ->
                    playback.status == PlaybackStatus.ERROR || playback.subtitleTracks.filter { it.selected }.map { it.id } == listOf(id)
                }
            id.takeUnless { selected.status == PlaybackStatus.ERROR }
        }
}
