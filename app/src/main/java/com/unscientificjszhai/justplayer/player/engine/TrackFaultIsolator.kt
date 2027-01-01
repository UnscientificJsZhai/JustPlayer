package com.unscientificjszhai.justplayer.player.engine

import androidx.media3.common.PlaybackException
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import com.unscientificjszhai.justplayer.player.plugin.DecoderBackendId
import com.unscientificjszhai.justplayer.player.plugin.FailedBackendKey

/**
 * 描述多流故障隔离状态机在检测到单轨或容器异常后建议执行的恢复动作。
 */
internal sealed interface TrackFaultRecovery {
    /**
     * 同轨按后端重试：当前音轨仍有其他未失败的解码后端（系统、内置 FFmpeg 或其余健康插件），
     * 拉黑当前失败后端后原位切至下一后端，不提前放弃当前音轨。
     *
     * @property failedBackend 刚刚被拉黑的失败后端标识。
     */
    data class RetryAudioWithNextBackend(
        val failedBackend: DecoderBackendId,
    ) : TrackFaultRecovery

    /** 一级音频降级：系统音频解码失败后，当前会话静默切换至优先 FFmpeg 音频软解。 */
    data object FallbackAudioToFfmpeg : TrackFaultRecovery

    /**
     * 二级音频降级：拉黑故障音轨并切换至容器内下一条健康音轨。
     *
     * @property nextTrackId 待切换的目标健康音轨标识。
     */
    data class SwitchAudioTrack(
        val nextTrackId: String,
    ) : TrackFaultRecovery

    /** 三级音频降级：所有候选音轨均不可解码时，静默禁用音频输出以保障画面与字幕继续播放。 */
    data object DisableAudioTrack : TrackFaultRecovery

    /** 字幕零传播隔离：拉黑故障字幕轨并禁用内嵌字幕输出，防止损坏字幕中断音视频播放。 */
    data object DisableSubtitleTrack : TrackFaultRecovery

    /**
     * 同轨视频后端降级重试：当前视频轨仍有其他未失败的健康解码后端（内置 FFmpeg、其余健康插件或系统兜底），
     * 拉黑当前失败视频后端后原位重建切至下一后端，不提前放弃当前视频轨。
     *
     * @property failedBackend 刚刚被拉黑的失败视频后端标识。
     */
    data class RetryVideoWithNextBackend(
        val failedBackend: DecoderBackendId,
    ) : TrackFaultRecovery

    /**
     * 多视频轨故障转移：当前视频轨在硬解与软解均失败后，拉黑故障轨并切换至下一条健康视频轨。
     *
     * @property nextTrackId 待切换的目标健康视频轨标识。
     * @property resetVideoFallback 切换至新视频轨后是否重置会话级视频软解退避标记，以便重新尝试硬件解码。
     */
    data class SwitchVideoTrack(
        val nextTrackId: String,
        val resetVideoFallback: Boolean,
    ) : TrackFaultRecovery

    /** 容器解复用兜底：默认提取器解析畸形容器失败后，当前会话一次性提升 FFmpeg 容器解复用器优先级重试。 */
    data object FallbackToFfmpegExtractor : TrackFaultRecovery
}

/**
 * 单次播放会话的多流故障隔离与逐轨降级状态机。
 *
 * 维护当前媒体会话内已拉黑的故障音频、视频、字幕轨道标识及会话级回退标记，确保单个损坏流
 * 不会中断其余健康流的正常播放，同时严格保证所有恢复动作均有界，不会产生无限重试循环。
 */
internal class TrackFaultIsolator {
    private val failedAudioIds = linkedSetOf<String>()
    private val failedAudioBackends = linkedSetOf<FailedBackendKey>()
    private val failedVideoIds = linkedSetOf<String>()
    private val failedVideoBackends = linkedSetOf<FailedBackendKey>()
    private val failedSubtitleIds = linkedSetOf<String>()

    /** 当前会话是否已触发系统音频向 FFmpeg 音频软解的静默回退。 */
    var audioFallbackToFfmpeg: Boolean = false
        private set

    /** 当前会话是否因全部候选音轨失败而被迫静音隔离音频输出。 */
    var audioDisabledByFault: Boolean = false
        private set

    /** 当前会话是否因字幕渲染器异常而静默隔离内嵌字幕输出。 */
    var subtitlesDisabledByFault: Boolean = false
        private set

    /** 当前会话是否已将 FFmpeg 容器解复用器提升至默认提取器之前。 */
    var preferFfmpegExtractor: Boolean = false
        private set

    /** 当前会话已拉黑的故障音频轨标识集合（只读快照）。 */
    val failedAudioTrackIds: Set<String>
        get() = failedAudioIds.toSet()

    /** 当前媒体会话内已拉黑的音频后端键集合（重建 ExoPlayer 不清空，切换媒体或停止后重置）。 */
    val failedAudioBackendKeys: Set<FailedBackendKey>
        get() = failedAudioBackends.toSet()

    /**
     * 记录当前媒体会话内指定音轨上的单个失败音频后端（供插件一级热切或二级异常上报调用）。
     *
     * @param trackId 稳定轨道标识，未知时使用 [FailedBackendKey.ANY_TRACK_ID]。
     * @param backendId 失败的音频后端标识。
     * @param pluginVersionCode 插件版本号；非插件后端固定为 `0L`。
     */
    fun recordFailedAudioBackend(
        trackId: String?,
        backendId: DecoderBackendId,
        pluginVersionCode: Long = 0L,
    ) {
        val normalizedTrack = trackId?.takeIf(String::isNotBlank) ?: FailedBackendKey.ANY_TRACK_ID
        failedAudioBackends +=
            FailedBackendKey(
                trackId = normalizedTrack,
                backendId = backendId,
                pluginVersionCode = pluginVersionCode,
            )
    }

    /** 当前会话已拉黑的故障视频轨标识集合（只读快照）。 */
    val failedVideoTrackIds: Set<String>
        get() = failedVideoIds.toSet()

    /** 当前媒体会话内已拉黑的视频后端键集合（重建 ExoPlayer 不清空，切换媒体或停止后重置）。 */
    val failedVideoBackendKeys: Set<FailedBackendKey>
        get() = failedVideoBackends.toSet()

    /**
     * 记录当前媒体会话内指定视频轨上的单个失败视频后端（供芯片硬解、内置 FFmpeg、视频插件与系统兜底隔离使用）。
     *
     * @param trackId 稳定轨道标识，未知时使用 [FailedBackendKey.ANY_TRACK_ID]。
     * @param backendId 失败的视频后端标识。
     * @param pluginVersionCode 插件版本号；非插件后端固定为 `0L`。
     */
    fun recordFailedVideoBackend(
        trackId: String?,
        backendId: DecoderBackendId,
        pluginVersionCode: Long = 0L,
    ) {
        val normalizedTrack = trackId?.takeIf(String::isNotBlank) ?: FailedBackendKey.ANY_TRACK_ID
        failedVideoBackends +=
            FailedBackendKey(
                trackId = normalizedTrack,
                backendId = backendId,
                pluginVersionCode = pluginVersionCode,
            )
    }

    /** 当前会话已拉黑的故障字幕轨标识集合（只读快照）。 */
    val failedSubtitleTrackIds: Set<String>
        get() = failedSubtitleIds.toSet()

    /**
     * 处理来自音频渲染器的播放异常，按「切 FFmpeg 软解 -> 切下一健康音轨 -> 静音保画面」三级决策恢复动作。
     *
     * @param errorCode Media3 [PlaybackException.errorCode]。
     * @param isFfmpegRenderer 异常来源是否已为 FFmpeg 音频渲染器。
     * @param alreadyPreferFfmpegAudio 当前会话选项是否已启用优先 FFmpeg 音频。
     * @param ffmpegAvailable 本机原生 FFmpeg 软解库是否可用。
     * @param currentTrackId 当前正在解码的音轨标识，未知时可为空。
     * @param candidateTrackIds 容器与外挂来源提供的全部候选音轨标识（按优先级排序）。
     * @param canMuteAudio 无可用健康音轨时是否允许静音保视频；纯音频模式下应传假。
     * @param failedBackend 可选的精确失败音频后端标识（用于区分系统、内置 FFmpeg 与具体插件后端）。
     * @param pluginVersionCode 若失败后端为插件，则携带对应插件版本号。
     * @param hasRemainingBackendForCurrentTrack 当前音轨在拉黑 [failedBackend] 后是否仍有健康可用后端。
     * @return 建议执行的恢复动作；已无进一步安全降级路径时返回空。
     */
    @Suppress("LongParameterList", "ReturnCount") // 统一决策同轨换后端、FFmpeg 回退、切健康音轨与故障静音。
    fun onAudioRendererError(
        errorCode: Int,
        isFfmpegRenderer: Boolean,
        alreadyPreferFfmpegAudio: Boolean,
        ffmpegAvailable: Boolean,
        currentTrackId: String?,
        candidateTrackIds: List<String>,
        canMuteAudio: Boolean = true,
        failedBackend: DecoderBackendId? = null,
        pluginVersionCode: Long = 0L,
        hasRemainingBackendForCurrentTrack: Boolean = false,
    ): TrackFaultRecovery? {
        if (failedBackend != null) {
            recordFailedAudioBackend(currentTrackId, failedBackend, pluginVersionCode)
            if (hasRemainingBackendForCurrentTrack) {
                return TrackFaultRecovery.RetryAudioWithNextBackend(failedBackend)
            }
        }
        val shouldTryFfmpeg =
            !isFfmpegRenderer &&
                failedBackend !is DecoderBackendId.Plugin &&
                !audioFallbackToFfmpeg &&
                !alreadyPreferFfmpegAudio &&
                ffmpegAvailable &&
                errorCode in AUDIO_FFMPEG_FALLBACK_ERROR_CODES
        if (shouldTryFfmpeg) {
            audioFallbackToFfmpeg = true
            return TrackFaultRecovery.FallbackAudioToFfmpeg
        }
        currentTrackId?.let(failedAudioIds::add)
        val nextHealthy = candidateTrackIds.firstOrNull { id -> id != currentTrackId && id !in failedAudioIds }
        return when {
            nextHealthy != null -> {
                audioDisabledByFault = false
                TrackFaultRecovery.SwitchAudioTrack(nextHealthy)
            }

            canMuteAudio && !audioDisabledByFault -> {
                audioDisabledByFault = true
                TrackFaultRecovery.DisableAudioTrack
            }

            else -> null
        }
    }

    /**
     * 处理来自字幕渲染器的播放异常，立即拉黑故障字幕轨并隔离内嵌字幕输出，防止影响音视频播放。
     *
     * @param currentTrackId 当前激活的内嵌字幕轨标识，未知时可为空。
     * @return 建议执行的字幕隔离动作；若已处于隔离状态且未切换新轨则返回空以避免死循环。
     */
    fun onSubtitleRendererError(currentTrackId: String?): TrackFaultRecovery? {
        if (subtitlesDisabledByFault && (currentTrackId == null || currentTrackId in failedSubtitleIds)) {
            return null
        }
        currentTrackId?.let(failedSubtitleIds::add)
        subtitlesDisabledByFault = true
        return TrackFaultRecovery.DisableSubtitleTrack
    }

    /**
     * 处理视频渲染器异常：先尝试同轨下一健康视频后端（插件耗尽后自动回落内置/系统兜底），
     * 仅当同轨全部视频后端耗尽后才切换至容器内下一条健康视频轨。
     *
     * @param currentTrackId 当前解码失败的视频轨标识，未知时可为空。
     * @param candidateTrackIds 容器内全部候选视频轨标识（按优先级排序）。
     * @param effectiveMode 当前会话生效的主解码模式。
     * @param failedBackend 可选的精确失败视频后端标识。
     * @param pluginVersionCode 若失败后端为插件，携带对应插件版本号。
     * @param hasRemainingBackendForCurrentTrack 当前视频轨在拉黑 [failedBackend] 后是否仍有健康可用后端。
     * @return 同轨切换后端或跨轨切换动作；无可用降级路径时返回空。
     */
    @Suppress("LongParameterList") // 统一决策同轨视频换后端与多视频轨故障转移。
    fun onVideoRendererError(
        currentTrackId: String?,
        candidateTrackIds: List<String>,
        effectiveMode: VideoDecodeMode,
        failedBackend: DecoderBackendId? = null,
        pluginVersionCode: Long = 0L,
        hasRemainingBackendForCurrentTrack: Boolean = false,
    ): TrackFaultRecovery? {
        if (failedBackend != null) {
            recordFailedVideoBackend(currentTrackId, failedBackend, pluginVersionCode)
            if (hasRemainingBackendForCurrentTrack) {
                return TrackFaultRecovery.RetryVideoWithNextBackend(failedBackend)
            }
        }
        currentTrackId?.let(failedVideoIds::add)
        val nextHealthy = candidateTrackIds.firstOrNull { id -> id != currentTrackId && id !in failedVideoIds } ?: return null
        return TrackFaultRecovery.SwitchVideoTrack(
            nextTrackId = nextHealthy,
            resetVideoFallback = effectiveMode == VideoDecodeMode.HARDWARE_PREFER,
        )
    }

    /**
     * 处理容器解析异常，决定是否一次性切换为优先使用 FFmpeg 容器解复用器重试。
     *
     * @param errorCode Media3 [PlaybackException.errorCode]。
     * @param ffmpegAvailable 本机原生 FFmpeg 软解库是否可用。
     * @return 属于畸形/不支持容器解析异常且尚未重试过时返回兜底动作，否则返回空。
     */
    fun onContainerParseError(
        errorCode: Int,
        ffmpegAvailable: Boolean,
    ): TrackFaultRecovery? {
        if (preferFfmpegExtractor || !ffmpegAvailable || errorCode !in CONTAINER_FALLBACK_ERROR_CODES) {
            return null
        }
        preferFfmpegExtractor = true
        return TrackFaultRecovery.FallbackToFfmpegExtractor
    }

    /**
     * 记录用户主动选择音轨的操作；若选择了具体音轨则解除故障静音锁定，允许重新输出音频。
     *
     * @param trackId 用户选择的音轨标识，关闭音轨时为 `"-1"`。
     */
    fun onUserSelectedAudio(trackId: String) {
        if (trackId != DISABLED_TRACK_ID) {
            audioDisabledByFault = false
        }
    }

    /**
     * 记录用户主动选择字幕轨的操作；若选择了具体字幕轨则解除故障字幕隔离锁定。
     *
     * @param trackId 用户选择的字幕轨标识，关闭字幕时为空。
     */
    fun onUserSelectedSubtitle(trackId: String?) {
        if (trackId != null) {
            subtitlesDisabledByFault = false
        }
    }

    /** 清空全部会话级故障黑名单与回退状态（切换媒体、停止播放或错误后手动重试时调用）。 */
    fun reset() {
        failedAudioIds.clear()
        failedAudioBackends.clear()
        failedVideoIds.clear()
        failedVideoBackends.clear()
        failedSubtitleIds.clear()
        audioFallbackToFfmpeg = false
        audioDisabledByFault = false
        subtitlesDisabledByFault = false
        preferFfmpegExtractor = false
    }

    /** 定义触发音频 FFmpeg 软解回退与容器解复用兜底的 Media3 错误码集合。 */
    internal companion object {
        private const val DISABLED_TRACK_ID = "-1"

        /** 触发系统音频解码向 FFmpeg 音频软解一级静默回退的错误码集合。 */
        internal val AUDIO_FFMPEG_FALLBACK_ERROR_CODES =
            setOf(
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
            )

        /** 触发默认提取器向 FFmpeg 容器解复用器兜底切换的错误码集合。 */
        internal val CONTAINER_FALLBACK_ERROR_CODES =
            setOf(
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            )
    }
}
