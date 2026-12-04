package com.unscientificjszhai.justplayer.player.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.net.Uri
import android.os.Build
import android.view.Display
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.LanAccessIssue
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResolveResumeActionUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.interfaces.IVLCVout
import java.io.File
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.cancel as cancelScope

/**
 * 将编码尺寸转换为竖横方向、画中画与暂停帧共用的显示尺寸。
 *
 * @param width 视频轨编码宽度。
 * @param height 视频轨编码高度。
 * @param sarNum 像素宽高比分子。
 * @param sarDen 像素宽高比分母。
 * @param orientation VLC 报告的八种旋转和镜像方向之一。
 * @return 计入非方形像素与旋转后的显示宽高，尺寸不可用时为空。
 */
internal fun displaySize(
    width: Int,
    height: Int,
    sarNum: Int,
    sarDen: Int,
    orientation: Int,
): Pair<Int, Int>? {
    if (width <= 0 || height <= 0) return null
    val displayWidth = if (sarNum > 0 && sarDen > 0) (width.toDouble() * sarNum / sarDen).roundToInt().coerceAtLeast(1) else width
    return if (orientation in IMedia.VideoTrack.Orientation.LeftTop..IMedia.VideoTrack.Orientation.RightBottom) {
        height to displayWidth
    } else {
        displayWidth to height
    }
}

/**
 * 管理单个 VLC 播放会话，将本地与共享视频的播放事件转成可观察状态。
 *
 * @param context 用于创建 VLC 和访问系统媒体服务的应用上下文。
 * @param io 用于准备输入和读取媒体的调度器。
 * @param browser 提供共享视频数据的仓库。
 */
class VlcPlayerEngine
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        @param:IoDispatcher private val io: CoroutineDispatcher,
        private val browser: LanFileBrowserRepository,
    ) : PlayerEngine,
        FrameStepBackend {
        private val subtitleSelector = VlcSubtitleSelector()
        private val current = MutableStateFlow(PlaybackSessionState())
        override val state = current.asStateFlow()
        private var lib: LibVLC? = null
        private var instanceOptions: List<String> = emptyList()
        private var player: MediaPlayer? = null
        private var input: PlaybackInput? = null
        private var videoView: SurfaceView? = null
        private var subtitleView: SurfaceView? = null
        private var settings = AppSettings()
        private var generation = 0
        private var openedSource: MediaSource? = null
        private var pendingStartMs = 0L
        private var awaitingStartOutputMs: Long? = null
        private var playRequested = false
        private val previewScope = CoroutineScope(Dispatchers.Main.immediate)
        private var pausedSeekMs: Long? = null
        private var initialPausedPositionMs: Long? = null
        private var pausedVideoSwitchTimeUs: Long? = null
        private var audioOnly = false
        private var videoDisabledForBackground = false
        private var videoRecoveryJob: Job? = null
        private var lastDisplayedPictures = 0L
        private var lastPlayedAudioBuffers = 0L
        private val frames = FrameStepController(this)
        private var frameRequest: Job? = null
        private var pausedRenderer: PausedFrameRenderer? = null
        private var pausedLayer: PausedVideoLayer? = null
        private var captionCapture: Job? = null
        private var pausedTargetUs: Long? = null
        private var showingSingleFrame = false
        private var sampleWindow: LongRange = LongRange.EMPTY
        private var windowPts: List<Long> = emptyList()
        private var speed = 1f
        private var requestedSpeed: Float? = null
        private var speedRequest = 0L
        private var timeStretchOverride: Boolean? = null
        private var appliedTimeStretch: Boolean? = null
        override var softwareVolumePercent = 100
            private set
        private var audioDelay = 0L
        private var subtitleDelay = 0L
        private var videoScale = VideoScaleMode.BEST_FIT
        private var equalizer: EqualizerCurve? = null
        private var selectedAudioId: String? = null
        private var selectedVideoId: String? = null
        private var activeVideoId: String? = null
        private var selectedSubtitleId: String? = null
        private var explicitSubtitle = false
        private var restorePausedFrameOnSurface = false
        private val externalSubtitles = linkedSetOf<Uri>()
        private val externalTimelines = mutableMapOf<Uri, ExternalSubtitleTimeline?>()
        private val onLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> resize() }

        // 回调需要通知引擎的私有状态机，保留编译器生成的访问桥接。
        @SuppressLint("SyntheticAccessor")
        private val onVoutCallback =
            object : IVLCVout.Callback {
                override fun onSurfacesCreated(vlcVout: IVLCVout) {
                    onVoutSurfacesReady()
                }

                override fun onSurfacesDestroyed(vlcVout: IVLCVout) = Unit
            }

        @SuppressLint("SyntheticAccessor")
        private val onSubtitleSurface =
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    ensureVoutAttached()
                }

                override fun surfaceChanged(
                    holder: SurfaceHolder,
                    format: Int,
                    width: Int,
                    height: Int,
                ) = Unit

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    onPausedSurfaceDestroyed()
                }
            }

        @SuppressLint("SyntheticAccessor")
        private val onVideoSurface =
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    ensureVoutAttached()
                    val vout = player?.vlcVout
                    if (vout?.areViewsAttached() == true &&
                        holder.surface.isValid &&
                        subtitleView?.holder?.surface?.isValid == true
                    ) {
                        onVoutSurfacesReady()
                    }
                }

                override fun surfaceChanged(
                    holder: SurfaceHolder,
                    format: Int,
                    width: Int,
                    height: Int,
                ) = Unit

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    onPausedSurfaceDestroyed()
                }
            }

        private fun onPausedSurfaceDestroyed() {
            videoRecoveryJob?.cancel()
            videoRecoveryJob = null
            if (frameRequest == null && !showingSingleFrame) return
            frameRequest?.cancel()
            if (!playRequested &&
                current.value.status !in
                setOf(
                    PlaybackStatus.IDLE,
                    PlaybackStatus.OPENING,
                    PlaybackStatus.COMPLETED,
                    PlaybackStatus.ERROR,
                )
            ) {
                initialPausedPositionMs =
                    frames.presented?.let { (it + 999) / 1000 }
                        ?: pausedSeekMs
                        ?: initialPausedPositionMs
                        ?: current.value.positionMs
                restorePausedFrameOnSurface = true
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
            } else if (current.value.preparingPausedFrame) {
                current.value = current.value.copy(preparingPausedFrame = false)
            }
            frames.reset()
            showingSingleFrame = false
            releasePreview()
        }

        override suspend fun open(
            source: MediaSource,
            settings: AppSettings,
            positionMs: Long,
            startPaused: Boolean,
        ) {
            videoRecoveryJob?.cancel()
            videoRecoveryJob = null
            resetFrameTrack()
            subtitleSelector.reset()
            val opening = ++generation
            releaseSession()
            pausedSeekMs = null
            videoDisabledForBackground = false
            restorePausedFrameOnSurface = false
            playRequested = !startPaused
            this.settings = settings
            showingSingleFrame = false
            val previous = openedSource
            if (previous == null || previous.mediaKey != source.mediaKey ||
                ResolveResumeActionUseCase.replaced(previous.signature, source.signature)
            ) {
                externalSubtitles.clear()
                externalTimelines.clear()
                selectedAudioId = null
                selectedVideoId = null
                selectedSubtitleId = null
                explicitSubtitle = false
                softwareVolumePercent = 100
                speed = 1f
                requestedSpeed = null
                timeStretchOverride = null
                audioDelay = 0L
                subtitleDelay = 0L
                videoScale = VideoScaleMode.BEST_FIT
                equalizer = null
            }
            openedSource = source
            current.value = PlaybackSessionState(PlaybackStatus.OPENING, positionMs = positionMs)
            val prepared = PlaybackInput()
            try {
                withContext(io) {
                    prepared.prepare(context, source, browser, resume = positionMs > 0) { failure ->
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            if (generation == opening && input === prepared) {
                                pause()
                                failed(failure)
                            }
                        }
                    }
                }
                if (opening != generation) return
                input = prepared
                if (prepared.videoDisplayWidth > 0 && prepared.videoDisplayHeight > 0 && current.value.videoWidth == 0) {
                    current.value =
                        current.value.copy(
                            videoWidth = prepared.videoDisplayWidth,
                            videoHeight = prepared.videoDisplayHeight,
                        )
                }
                startPlayer(positionMs, paused = !playRequested)
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                if (generation == opening) failed(failure)
            } finally {
                if (input !== prepared) prepared.close()
            }
        }

        private fun startPlayer(
            positionMs: Long,
            paused: Boolean,
        ) {
            val input = checkNotNull(input)
            val reopening = player != null || showingSingleFrame
            videoRecoveryJob?.cancel()
            videoRecoveryJob = null
            videoDisabledForBackground = false
            restorePausedFrameOnSurface = false
            if (current.value.preparingPausedFrame) current.value = current.value.copy(preparingPausedFrame = false)
            releasePreview()
            showingSingleFrame = false
            activeVideoId = null
            resetFrameTrack()
            playRequested = !paused
            lastDisplayedPictures = 0L
            lastPlayedAudioBuffers = 0L
            pendingStartMs = positionMs
            initialPausedPositionMs = positionMs.takeIf { paused }
            pausedVideoSwitchTimeUs = null
            awaitingStartOutputMs = null
            if (positionMs > 0 && !input.canResume) {
                resumeUnavailable()
                return
            }
            val automaticDecoder =
                input.videoMime?.let { mime ->
                    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                        !codec.isEncoder && codec.isHardwareAccelerated &&
                            !codec.name.contains("goldfish", true) && !codec.name.contains("ranchu", true) &&
                            codec.supportedTypes.any { it.equals(mime, true) }
                    }
                } ?: true
            val desiredStretch = timeStretchOverride ?: settings.advanced.timeStretchingAudio
            appliedTimeStretch = desiredStretch
            val options =
                VlcEngineOptionsMapper.map(
                    settings = settings.copy(advanced = settings.advanced.copy(timeStretchingAudio = desiredStretch)),
                    isLan = openedSource is MediaSource.LanVideo,
                    hdrDisplay = hdrDisplay(),
                    precise = false,
                    hdrContent = input.hdrSource || (!input.exact && input.videoMime == null),
                    automaticHardwareAvailable = automaticDecoder,
                )
            releaseDecoder()
            if (reopening) input.fd?.let { android.system.Os.lseek(it.fileDescriptor, 0L, android.system.OsConstants.SEEK_SET) }
            instanceOptions = options.instanceOptions
            val vlc = LibVLC(context, ArrayList(instanceOptions)).also { lib = it }
            val session = MediaPlayer(vlc)
            player = session
            session.vlcVout.addCallback(onVoutCallback)
            session.setEventListener { event -> if (player === session) onEvent(session, event) }
            val media = input.fd?.let { Media(vlc, it.fileDescriptor) } ?: Media(vlc, checkNotNull(input.location))
            try {
                media.setHWDecoderEnabled(options.hardwareEnabled, options.forceHardware)
                options.mediaOptions.forEach(media::addOption)
                if (openedSource !is MediaSource.LanVideo && input.fd == null) {
                    media.addOption(":network-caching=${VlcEngineOptionsMapper.LOCAL_FILE_CACHING_MS}")
                }
                if (paused) media.addOption(":start-paused")
                externalSubtitles.forEach { uri ->
                    media.addSlave(
                        IMedia.Slave(
                            IMedia.Slave.Type.Subtitle,
                            2,
                            org.videolan.libvlc.util.VLCUtil
                                .encodeVLCUri(uri),
                        ),
                    )
                }
                // VLC 的 audio-track=-1 表示自动选轨；不匹配任何原生 ID 才会在重建时保持关闭。
                selectedAudioId?.let { media.addOption(":audio-track-id=$it") }
                selectedVideoId?.let { media.addOption(":video-track-id=$it") }
                if (explicitSubtitle) media.addOption(":sub-track-id=" + selectedSubtitleId.orEmpty())
                session.media = media
            } finally {
                media.release()
            }
            attachViews()
            if (videoView != null || audioOnly) session.play()
        }

        private fun hdrDisplay(): Boolean {
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return false
            if (!display.isHdr) return false
            @Suppress("DEPRECATION")
            val types =
                if (Build.VERSION.SDK_INT >=
                    34
                ) {
                    display.mode.supportedHdrTypes
                } else {
                    display.hdrCapabilities?.supportedHdrTypes ?: intArrayOf()
                }
            return Display.HdrCapabilities.HDR_TYPE_HDR10 in types
        }

        override fun attach(
            video: SurfaceView,
            subtitles: SurfaceView,
        ) {
            if (videoView === video && subtitleView === subtitles) {
                ensureVoutAttached()
                if (player?.vlcVout?.areViewsAttached() == true &&
                    video.holder.surface.isValid &&
                    subtitles.holder.surface.isValid
                ) {
                    onVoutSurfacesReady()
                }
                return
            }
            detach()
            videoView = video
            subtitleView = subtitles
            subtitles.setZOrderMediaOverlay(true)
            subtitles.holder.setFormat(PixelFormat.TRANSLUCENT)
            video.addOnLayoutChangeListener(onLayout)
            if (showingSingleFrame) {
                video.holder.addCallback(onVideoSurface)
                subtitles.holder.addCallback(onSubtitleSurface)
                val position = (pausedVideoSwitchTimeUs ?: frames.presented)?.let { (it + 999) / 1000 } ?: current.value.positionMs
                frames.reset()
                releasePreview()
                showingSingleFrame = false
                startPlayer(position, paused = !playRequested)
                return
            }
            // 先挂载 vlcVout 确保 AWindow 先于引擎回调注册 SurfaceHolder.Callback。
            if (!audioOnly) attachViews()
            video.holder.addCallback(onVideoSurface)
            subtitles.holder.addCallback(onSubtitleSurface)
            if (current.value.status == PlaybackStatus.OPENING && playRequested) player?.play()
        }

        private fun attachViews() {
            if (audioOnly) return
            val session = player ?: return
            val vout = session.vlcVout
            val video = videoView ?: return
            val subtitles = subtitleView ?: return
            if (!vout.areViewsAttached()) {
                vout.setVideoView(video)
                vout.setSubtitlesView(subtitles)
                vout.attachViews()
                selectedVideoId?.let(session::selectTrack)
            }
            resize()
        }

        private fun ensureVoutAttached() {
            if (!audioOnly &&
                !showingSingleFrame &&
                videoView != null &&
                subtitleView != null &&
                player?.vlcVout?.areViewsAttached() == false
            ) {
                attachViews()
            }
        }

        private fun restoreVideoTrack(session: MediaPlayer) {
            if (session.getSelectedTrack(IMedia.Track.Type.Video) == null) {
                val restoredById = selectedVideoId?.let(session::selectTrack) == true
                if (!restoredById) session.setVideoTrackEnabled(true)
            }
            videoDisabledForBackground = false
        }

        private fun onVoutSurfacesReady() {
            if (audioOnly || showingSingleFrame) return
            val session = player ?: return
            val video = videoView ?: return
            val subtitles = subtitleView ?: return
            if (!video.holder.surface.isValid || !subtitles.holder.surface.isValid) return
            resize()
            if (!playRequested && current.value.status == PlaybackStatus.PAUSED && canStep) {
                if (videoDisabledForBackground) restoreVideoTrack(session)
                val pendingTimeUs = pausedVideoSwitchTimeUs ?: initialPausedPositionMs?.times(1000)
                if (restorePausedFrameOnSurface && pendingTimeUs != null && frames.presented == null && frameRequest?.isActive != true) {
                    showPausedFrame(pendingTimeUs)
                }
                return
            }
            if (current.value.status !in setOf(PlaybackStatus.IDLE, PlaybackStatus.COMPLETED, PlaybackStatus.ERROR)) {
                if (videoDisabledForBackground || session.getSelectedTrack(IMedia.Track.Type.Video) == null) {
                    val wasBackgroundDisabled = videoDisabledForBackground
                    restoreVideoTrack(session)
                    resize()
                    if (wasBackgroundDisabled && playRequested) {
                        videoRecoveryJob?.cancel()
                        val baseline = readMediaStats(session)?.displayedPictures ?: lastDisplayedPictures
                        val job =
                            previewScope.launch {
                                delay(650.milliseconds)
                                if (player !== session ||
                                    !playRequested ||
                                    audioOnly ||
                                    showingSingleFrame ||
                                    videoView !== video ||
                                    !video.holder.surface.isValid ||
                                    current.value.status != PlaybackStatus.PLAYING
                                ) {
                                    return@launch
                                }
                                val latest = readMediaStats(session)?.displayedPictures ?: baseline
                                if (latest <= baseline && input?.canResume == true) {
                                    val resumePos =
                                        session.time.takeIf { it >= 0L }
                                            ?: current.value.confirmedPositionMs
                                            ?: current.value.positionMs
                                    startPlayer(resumePos, paused = false)
                                }
                            }
                        videoRecoveryJob = job
                        job.invokeOnCompletion { if (videoRecoveryJob === job) videoRecoveryJob = null }
                    }
                }
            }
            if (current.value.status == PlaybackStatus.OPENING && playRequested) {
                session.play()
            }
        }

        private fun resize() {
            val view = videoView ?: return
            if (view.width > 0 && view.height > 0) {
                player?.vlcVout?.setWindowSize(view.width, view.height)
                setScale(videoScale)
            }
        }

        override fun setAudioOnly(enabled: Boolean) {
            if (audioOnly == enabled) return
            audioOnly = enabled
            if (enabled) {
                videoRecoveryJob?.cancel()
                videoRecoveryJob = null
                selectedVideoId = selectedVideoId ?: player?.getSelectedTrack(IMedia.Track.Type.Video)?.id
                videoDisabledForBackground = true
                player?.setVideoTrackEnabled(false)
                detach()
                if (current.value.status == PlaybackStatus.OPENING && playRequested) player?.play()
            } else {
                ensureVoutAttached()
                val video = videoView
                val subtitles = subtitleView
                if (video != null &&
                    subtitles != null &&
                    video.holder.surface.isValid &&
                    subtitles.holder.surface.isValid &&
                    player?.vlcVout?.areViewsAttached() == true
                ) {
                    onVoutSurfacesReady()
                }
            }
        }

        override fun detach() {
            videoRecoveryJob?.cancel()
            videoRecoveryJob = null
            frameRequest?.cancel()
            if (current.value.preparingPausedFrame) {
                initialPausedPositionMs = pausedSeekMs ?: current.value.positionMs
                restorePausedFrameOnSurface = true
                current.value = current.value.copy(preparingPausedFrame = false)
            }
            releasePreview()
            videoView?.holder?.removeCallback(onVideoSurface)
            subtitleView?.holder?.removeCallback(onSubtitleSurface)
            videoView?.removeOnLayoutChangeListener(onLayout)
            player?.vlcVout?.let { if (it.areViewsAttached()) it.detachViews() }
            videoView = null
            subtitleView = null
        }

        private fun tracks(
            session: MediaPlayer,
            type: Int,
        ): List<EngineTrack> = tracks(session.getTracks(type).orEmpty())

        private fun tracks(nativeTracks: Array<out IMedia.Track>): List<EngineTrack> =
            nativeTracks.map {
                EngineTrack(
                    it.id,
                    listOf(it.name, it.description, it.language, it.id).first { label ->
                        !label.isNullOrBlank()
                    },
                    it.selected,
                    it.language,
                    subtitleSelector.isExternal(it.id),
                )
            }

        private fun onTracksChanged(session: MediaPlayer) {
            val videoTracks = session.getTracks(IMedia.Track.Type.Video).orEmpty()
            val video = videoTracks.firstOrNull { it.selected } as? IMedia.VideoTrack
            val size = video?.let { displaySize(it.width, it.height, it.sarNum, it.sarDen, it.orientation) }
            val previous = current.value
            val changed =
                video != null && video.id != activeVideoId &&
                    (activeVideoId != null || videoTracks.size > 1)
            val paused = changed && !playRequested && previous.status == PlaybackStatus.PAUSED && !audioOnly
            // 同一暂停时刻反复切换不同帧率的轨道时，保留原始时刻，避免逐次向前一帧偏移。
            val timeUs =
                pausedSeekMs?.times(1000) ?: pausedVideoSwitchTimeUs ?: frames.presented
                    ?: (previous.positionMs * 1000)
            if (video != null) activeVideoId = video.id
            if (changed) {
                resetFrameTrack()
                releasePreview()
                showingSingleFrame = false
            }
            val restorePausedFrame = paused && canStep
            val redraw =
                restorePausedFrame && videoView?.holder?.surface?.isValid == true && subtitleView?.holder?.surface?.isValid == true
            if (restorePausedFrame) {
                pausedVideoSwitchTimeUs = timeUs
                initialPausedPositionMs = (timeUs + 999) / 1000
                restorePausedFrameOnSurface = true
            }
            current.value =
                previous.copy(
                    audioTracks = tracks(session, IMedia.Track.Type.Audio),
                    subtitleTracks = tracks(session, IMedia.Track.Type.Text),
                    videoTracks = tracks(videoTracks),
                    videoWidth = size?.first ?: previous.videoWidth,
                    videoHeight = size?.second ?: previous.videoHeight,
                    preparingPausedFrame = if (changed) redraw else previous.preparingPausedFrame,
                )
            if (size != null && (size.first != previous.videoWidth || size.second != previous.videoHeight)) setScale(videoScale)
            if (redraw && !playRequested) showPausedFrame(timeUs)
        }

        private fun resetFrameTrack() {
            frameRequest?.cancel()
            frames.reset()
            sampleWindow = LongRange.EMPTY
            windowPts = emptyList()
        }

        private fun onEvent(
            session: MediaPlayer,
            event: MediaPlayer.Event,
        ) {
            val previous = current.value
            if (previous.status == PlaybackStatus.ERROR) return
            // VLC 在暂停帧底层继续按时间绘制字幕；画面与进度由精确解码器确认。
            if (showingSingleFrame && event.type in
                setOf(
                    MediaPlayer.Event.TimeChanged,
                    MediaPlayer.Event.PositionChanged,
                    MediaPlayer.Event.Buffering,
                    MediaPlayer.Event.Playing,
                    MediaPlayer.Event.Paused,
                    MediaPlayer.Event.EndReached,
                )
            ) {
                return
            }
            if (pendingStartMs > 0 && session.isSeekable &&
                (
                    event.type == MediaPlayer.Event.SeekableChanged || event.type == MediaPlayer.Event.Playing ||
                        event.type == MediaPlayer.Event.Paused || event.type == MediaPlayer.Event.TimeChanged
                )
            ) {
                val target = pendingStartMs
                pendingStartMs = 0
                recordOutput(session)
                if (session.setTime(target, false) < 0) {
                    resumeUnavailable()
                    return
                }
                awaitingStartOutputMs = target
            } else if (pendingStartMs > 0 && !session.isSeekable && event.type == MediaPlayer.Event.TimeChanged && session.time > 1000) {
                resumeUnavailable()
                return
            }
            var reportedTimeMs: Long? = null
            val next =
                when (event.type) {
                    MediaPlayer.Event.Playing -> {
                        if (!playRequested) {
                            if (initialPausedPositionMs != null || pendingStartMs > 0L || awaitingStartOutputMs != null) {
                                if (initialPausedPositionMs == null) {
                                    initialPausedPositionMs = pendingStartMs.takeIf { it > 0L } ?: awaitingStartOutputMs
                                }
                                if (session.isPlaying) session.pause()
                            } else if (session.isPlaying) {
                                pauseSession(session)
                            }
                            return
                        }
                        if (audioOnly) {
                            selectedVideoId = selectedVideoId ?: session.getSelectedTrack(IMedia.Track.Type.Video)?.id
                            videoDisabledForBackground = true
                            session.setVideoTrackEnabled(false)
                        }
                        restoreControls(session)
                        previous.copy(status = PlaybackStatus.PLAYING, buffering = 100f)
                    }

                    MediaPlayer.Event.Paused -> {
                        previous.copy(status = PlaybackStatus.PAUSED)
                    }

                    MediaPlayer.Event.Buffering -> {
                        previous.copy(
                            status =
                                if (event.buffering < 100 &&
                                    previous.status != PlaybackStatus.PAUSED
                                ) {
                                    PlaybackStatus.BUFFERING
                                } else {
                                    previous.status
                                },
                            buffering = event.buffering,
                        )
                    }

                    MediaPlayer.Event.LengthChanged -> {
                        previous.copy(durationMs = event.lengthChanged.coerceAtLeast(0))
                    }

                    MediaPlayer.Event.TimeChanged -> {
                        val reported = event.timeChanged.takeIf { it >= 0L } ?: session.time
                        reportedTimeMs = reported
                        val duration = if (previous.durationMs > 0L) previous.durationMs else maxOf(0L, session.length)
                        val status =
                            if (playRequested && (previous.status == PlaybackStatus.PLAYING || session.isPlaying)) {
                                PlaybackStatus.PLAYING
                            } else {
                                previous.status
                            }
                        previous.copy(
                            positionMs = reported.takeIf { it >= 0L } ?: previous.positionMs,
                            durationMs = duration,
                            status = status,
                        )
                    }

                    MediaPlayer.Event.PositionChanged -> {
                        // 正常播放期间已有 TimeChanged 驱动进度，忽略微小的位置抖动以避免高频主线程 JNI 阻塞。
                        if (previous.status == PlaybackStatus.PLAYING &&
                            pendingStartMs == 0L &&
                            awaitingStartOutputMs == null &&
                            previous.durationMs > 0L
                        ) {
                            val approxMs = (event.positionChanged * previous.durationMs).toLong()
                            if (kotlin.math.abs(approxMs - previous.positionMs) < 250L) return
                        }
                        previous.copy(
                            positionMs = session.time.takeIf { it >= 0 } ?: previous.positionMs,
                            durationMs = maxOf(previous.durationMs, session.length),
                            status = if (playRequested && session.isPlaying) PlaybackStatus.PLAYING else previous.status,
                        )
                    }

                    MediaPlayer.Event.SeekableChanged -> {
                        previous.copy(seekable = event.seekable && input?.exact == true)
                    }

                    MediaPlayer.Event.Vout -> {
                        if (event.voutCount > 0) setScale(videoScale)
                        return
                    }

                    MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted, MediaPlayer.Event.ESSelected -> {
                        onTracksChanged(session)
                        return
                    }

                    MediaPlayer.Event.EndReached -> {
                        previous.copy(status = PlaybackStatus.COMPLETED)
                    }

                    MediaPlayer.Event.EncounteredError -> {
                        failed()
                        return
                    }

                    else -> {
                        return
                    }
                }
            // 暂停定位后，VLC 可能只上报旧时钟的 Buffering(100)，直到恢复播放。
            val preview = pausedSeekMs
            if (preview != null && !playRequested) {
                current.value = next.copy(positionMs = preview)
                return
            }
            if (event.type == MediaPlayer.Event.TimeChanged || event.type == MediaPlayer.Event.Paused ||
                (event.type == MediaPlayer.Event.Buffering && event.buffering >= 100f)
            ) {
                val time = reportedTimeMs ?: session.time
                if (time >= 0 && pendingStartMs == 0L && recordOutput(session)) {
                    val target = awaitingStartOutputMs
                    if (target == null || time + 250 >= target) {
                        awaitingStartOutputMs = null
                        current.value = next.copy(positionMs = time, confirmedPositionMs = time)
                        return
                    }
                }
            }
            current.value = if (pendingStartMs > 0 || awaitingStartOutputMs != null) next.copy(positionMs = previous.positionMs) else next
        }

        private fun readMediaStats(session: MediaPlayer): IMedia.Stats? {
            val media = session.media ?: return null
            return try {
                media.stats
            } finally {
                media.release()
            }
        }

        /**
         * 比较前后两次 VLC 输出计数，让进度保存等待实际输出而非仅依据定位时钟。
         *
         * @param session 读取媒体输出统计的 VLC 会话。
         * @return 自上次采样以来是否有新的媒体输出。
         */
        private fun recordOutput(session: MediaPlayer): Boolean {
            if (showingSingleFrame) return false
            val stats = readMediaStats(session) ?: return false
            val advanced =
                if (audioOnly) {
                    stats.playedAbuffers > lastPlayedAudioBuffers
                } else {
                    stats.displayedPictures > lastDisplayedPictures
                }
            lastDisplayedPictures = stats.displayedPictures
            lastPlayedAudioBuffers = stats.playedAbuffers
            return advanced
        }

        private fun resumeUnavailable() {
            playRequested = false
            frameRequest?.cancel()
            if (player?.isPlaying == true) player?.pause()
            current.value =
                current.value.copy(
                    status = PlaybackStatus.ERROR,
                    preparingPausedFrame = false,
                    message = "此文件无法恢复到已保存的位置，可选择从头播放。",
                )
        }

        private fun failed(failure: Exception? = null) {
            frameRequest?.cancel()
            showingSingleFrame = false
            releasePreview()
            val remote = openedSource as? MediaSource.LanVideo
            val issue =
                current.value.lanAccessIssue ?: remote?.let {
                    LanAccessIssue.from(failure, LanLoginTarget(it.relativePath, isFile = true))
                }
            val message =
                when {
                    issue != null -> null
                    remote != null -> "共享连接中断，请检查网络后重试"
                    else -> "无法读取视频，请检查文件及访问权限"
                }
            current.value =
                current.value.copy(
                    status = PlaybackStatus.ERROR,
                    message = message,
                    lanAccessIssue = issue,
                    preparingPausedFrame = false,
                )
        }

        override fun play() {
            initialPausedPositionMs = null
            restorePausedFrameOnSurface = false
            val switchTimeUs = pausedVideoSwitchTimeUs
            pausedVideoSwitchTimeUs = null
            if (current.value.preparingPausedFrame) current.value = current.value.copy(preparingPausedFrame = false)
            frameRequest?.cancel()
            val displayed = frames.presented
            pausedSeekMs = null
            if (showingSingleFrame && displayed == null && switchTimeUs == null) {
                showingSingleFrame = false
                releasePreview()
            }
            if (showingSingleFrame || switchTimeUs != null) {
                frames.reset()
                val resume = (switchTimeUs ?: displayed)?.let { (it + 999) / 1000 } ?: current.value.positionMs
                val session = player
                val desiredStretch = timeStretchOverride ?: settings.advanced.timeStretchingAudio
                if (session != null && appliedTimeStretch == desiredStretch) {
                    showingSingleFrame = false
                    releasePreview()
                    playRequested = true
                    recordOutput(session)
                    if (session.setTime(resume, false) >= 0) {
                        if (videoView != null || audioOnly) session.play()
                        current.value = current.value.copy(positionMs = resume, status = PlaybackStatus.PLAYING)
                        return
                    }
                }
                current.value = current.value.copy(status = PlaybackStatus.OPENING)
                startPlayer(resume, paused = false)
            } else {
                playRequested = true
                if (videoView != null || audioOnly) player?.play()
            }
        }

        override fun restart(): Boolean {
            if (openedSource == null || input?.canResume != true) return false
            frameRequest?.cancel()
            frames.reset()
            pausedSeekMs = null
            pausedVideoSwitchTimeUs = null
            val session = player
            initialPausedPositionMs = null
            restorePausedFrameOnSurface = false
            val status = current.value.status
            if (session != null && current.value.seekable && status !in setOf(PlaybackStatus.COMPLETED, PlaybackStatus.ERROR)) {
                showingSingleFrame = false
                releasePreview()
                playRequested = true
                recordOutput(session)
                if (session.setTime(0L, false) >= 0) {
                    if (videoView != null || audioOnly) session.play()
                    current.value = current.value.copy(positionMs = 0L, status = PlaybackStatus.PLAYING)
                    return true
                }
            }
            current.value = current.value.copy(status = PlaybackStatus.OPENING, positionMs = 0L, preparingPausedFrame = false)
            startPlayer(0L, paused = false)
            return current.value.status != PlaybackStatus.ERROR
        }

        override fun pause() {
            if (!playRequested) return
            playRequested = false
            videoRecoveryJob?.cancel()
            videoRecoveryJob = null
            val pendingTarget = pendingStartMs.takeIf { it > 0L } ?: awaitingStartOutputMs
            if (pendingTarget != null) {
                initialPausedPositionMs = pendingTarget
                if (player?.isPlaying == true) player?.pause()
                return
            }
            val session = player ?: return
            if (session.isPlaying) pauseSession(session)
        }

        private fun pauseSession(session: MediaPlayer) {
            session.pause()
            val time = session.time
            if (time >= 0 && canStep && durationUs > 0 && !audioOnly && videoView?.holder?.surface?.isValid == true) {
                // VLC 的时钟可能领先屏幕。实际呈现覆盖暂停时刻的帧后，才开放以此为起点的步进。
                showPausedFrame(time * 1000)
            } else {
                initialPausedPositionMs = time.takeIf { it >= 0 }
                restorePausedFrameOnSurface = initialPausedPositionMs != null
            }
        }

        /**
         * 取消在途逐帧请求，然后执行定位；暂停且有视频输出时，尝试显示覆盖目标时刻的实际帧，成功后确认其呈现时间。
         *
         * @param positionMs 请求定位的媒体时刻，单位为毫秒。
         * @param precise 为真时忽略当前快速定位设置。
         */
        override fun seek(
            positionMs: Long,
            precise: Boolean,
        ) {
            videoRecoveryJob?.cancel()
            videoRecoveryJob = null
            frameRequest?.cancel()
            frames.reset()
            if (!current.value.seekable) return
            pendingStartMs = 0
            awaitingStartOutputMs = null
            val time = positionMs.coerceIn(0, current.value.durationMs.coerceAtLeast(0))
            val session = player
            if (session != null) {
                recordOutput(session)
                if (session.setTime(time, !precise && settings.playback.fastSeekEnabled) < 0) return
            }
            if (playRequested) return
            initialPausedPositionMs = null
            restorePausedFrameOnSurface = false
            pausedVideoSwitchTimeUs = null
            pausedSeekMs = time
            current.value = current.value.copy(positionMs = time)
            if (videoView == null || audioOnly || !canStep) return
            showPausedFrame(time * 1000)
        }

        private fun showPausedFrame(timeUs: Long) {
            restorePausedFrameOnSurface = false
            frameRequest?.cancel()
            current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = true)
            val job =
                previewScope.launch {
                    val rendered =
                        try {
                            frames.showAt(timeUs)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                    if (rendered) {
                        pausedSeekMs = null
                    } else if (showingSingleFrame) {
                        startPlayer(timeUs / 1000, paused = true)
                    } else if (!playRequested) {
                        current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                    }
                }
            frameRequest = job
            job.invokeOnCompletion { if (frameRequest === job) frameRequest = null }
        }

        override fun selectAudio(id: String) {
            selectedAudioId = id
            if (id == "-1") player?.unselectTrackType(IMedia.Track.Type.Audio) else player?.selectTrack(id)
        }

        override fun selectSubtitle(id: String?) {
            explicitSubtitle = true
            selectedSubtitleId = id
            player?.selectTracks(IMedia.Track.Type.Text, id.orEmpty())
            refreshPausedSubtitles()
        }

        override fun selectVideo(id: String) {
            val session = player ?: return
            if (!audioOnly && id != "-1" && current.value.videoTracks.any { it.id == id } && session.selectTrack(id)) selectedVideoId = id
        }

        override suspend fun addSubtitle(uri: Uri): String? {
            val session = player ?: return null
            val id = subtitleSelector.add(session, state, uri) ?: return null
            if (uri !in externalSubtitles) externalSubtitles.add(uri)
            explicitSubtitle = true
            selectedSubtitleId = id
            refreshPausedSubtitles()
            return id
        }

        override val canStep: Boolean get() = current.value.seekable && (input?.exact == true || input?.fd != null)
        override val durationUs: Long get() = current.value.durationMs * 1000

        override suspend fun samples(
            start: Long,
            end: Long,
        ): List<Long> {
            val source = openedSource ?: return emptyList()
            val sourceInput = input ?: return emptyList()
            if (start in sampleWindow && end - 1 in sampleWindow) return windowPts.filter { it in start until end }
            val lower = (start - 500_000).coerceAtLeast(0)
            val upper = (end + 500_000).coerceAtMost(durationUs + 1)
            val opening = generation
            val videoId = activeVideoId
            val videoTrackCount = current.value.videoTracks.size
            val times =
                withContext(io) {
                    val extractor = MediaExtractor()
                    try {
                        sourceInput.configureExtractor(context, source, extractor)
                        val track = sourceInput.videoTrackIndex(extractor, videoId, videoTrackCount) ?: return@withContext emptyList()
                        extractor.selectTrack(track)
                        extractor.seekTo(lower, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        val pts = mutableListOf<Long>()
                        var trailing = 0
                        while (extractor.sampleTime >= 0) {
                            val time = extractor.sampleTime
                            if (time in lower until upper) pts.add(time)
                            if (time >= upper && ++trailing > 16) break
                            if (!extractor.advance()) break
                        }
                        pts
                    } finally {
                        extractor.release()
                    }
                }
            if (generation != opening || activeVideoId != videoId) return emptyList()
            sampleWindow = lower until upper
            windowPts = times
            return times.filter { it in start until end }
        }

        override suspend fun render(
            target: Long,
            next: Long?,
            fast: Boolean,
        ): Boolean {
            val source = openedSource ?: return false
            val sourceInput = input ?: return false
            val view = videoView ?: return false
            if (!view.holder.surface.isValid) return false
            val track = player?.getSelectedTrack(IMedia.Track.Type.Video) as? IMedia.VideoTrack
            val raw = track?.let { displaySize(it.width, it.height, 1, 1, it.orientation) }
            val renderer =
                pausedRenderer ?: run {
                    val videoId = activeVideoId
                    val videoTrackCount = current.value.videoTracks.size
                    val layer =
                        PausedVideoLayer(
                            subtitleView ?: view,
                            raw?.first ?: sourceInput.videoBufferWidth.takeIf { it > 0 } ?: current.value.videoWidth,
                            raw?.second ?: sourceInput.videoBufferHeight.takeIf { it > 0 } ?: current.value.videoHeight,
                        )
                    pausedLayer = layer
                    showingSingleFrame = true
                    PausedFrameRenderer(layer.surface) { extractor ->
                        sourceInput.configureExtractor(context, source, extractor)
                        sourceInput.videoTrackIndex(extractor, videoId, videoTrackCount)
                    }.also { pausedRenderer = it }
                }
            val success = renderer.show(target)
            if (renderer !== pausedRenderer) return false
            if (!success) {
                if (frames.presented == null) {
                    releasePreview()
                    showingSingleFrame = false
                }
                return false
            }
            val layer = pausedLayer ?: return false
            if (raw == null && pausedTargetUs == null) {
                renderer.decodedVideoSize?.let { (bw, bh) -> layer.updateBufferSize(bw, bh) }
            }
            val stateWidth = current.value.videoWidth
            val stateHeight = current.value.videoHeight
            val fallbackSize = if (stateWidth > 0 && stateHeight > 0) null else renderer.decodedVideoSize
            val revealWidth = if (stateWidth > 0 && stateHeight > 0) stateWidth else fallbackSize?.first ?: 0
            val revealHeight = if (stateWidth > 0 && stateHeight > 0) stateHeight else fallbackSize?.second ?: 0
            if (pausedTargetUs == null && !layer.reveal(revealWidth, revealHeight, videoScale)) {
                releasePreview()
                showingSingleFrame = false
                return false
            }
            pausedTargetUs = target
            refreshPausedSubtitles()
            if (renderer !== pausedRenderer) return false
            current.value =
                current.value.copy(
                    positionMs = target / 1000,
                    confirmedPositionMs = target / 1000,
                    status = PlaybackStatus.PAUSED,
                    preparingPausedFrame = false,
                    videoWidth = if (current.value.videoWidth > 0) current.value.videoWidth else revealWidth,
                    videoHeight = if (current.value.videoHeight > 0) current.value.videoHeight else revealHeight,
                )
            return true
        }

        /** 等待当前暂停帧的异步字幕采样任务结束，仅供设备验收测试在截图前同步图层。 */
        internal suspend fun awaitPausedCaptionForTest() {
            captionCapture?.join()
        }

        /** 读取当前原生媒体累计输出的音频缓冲块数，仅供设备验收测试核对切轨恢复耗时。 */
        internal fun playedAudioBuffersForTest(): Long? {
            val media = player?.media ?: return null
            return try {
                media.stats?.playedAbuffers
            } finally {
                media.release()
            }
        }

        override suspend fun step(direction: FrameStepDirection): FrameStepResult =
            coroutineScope {
                pause()
                val pendingFrame = frameRequest
                val request = coroutineContext.job
                frameRequest = request
                try {
                    pendingFrame?.join()
                    if (frames.presented == null) {
                        (pausedVideoSwitchTimeUs ?: initialPausedPositionMs?.times(1000))?.let { frames.showAt(it) }
                    }
                    frames.step(direction).also { if (it is FrameStepResult.Success) pausedVideoSwitchTimeUs = null }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
                } finally {
                    pendingFrame?.cancel()
                    if (frameRequest === request) frameRequest = null
                }
            }

        private fun restoreControls(session: MediaPlayer) {
            session.rate = requestedSpeed ?: speed
            session.volume = softwareVolumePercent
            session.audioDelay = audioDelay
            session.spuDelay = subtitleDelay
            setScale(videoScale)
            if (equalizer != null) EqualizerManager.apply(session, equalizer)
            selectedAudioId?.let { id ->
                val active = session.getSelectedTrack(IMedia.Track.Type.Audio)?.id
                if ((id == "-1" && active != null) || (id != "-1" && active != id)) {
                    selectAudio(id)
                }
            }
            if (explicitSubtitle) selectSubtitle(selectedSubtitleId)
        }

        override suspend fun setSpeed(speed: Float): Boolean {
            if (speed !in 0.25f..4f) return false
            val session = player ?: return false
            val request = ++speedRequest
            val ready =
                withTimeoutOrNull(5.seconds) {
                    state.first { it.status !in setOf(PlaybackStatus.OPENING, PlaybackStatus.BUFFERING) }
                }
            if (request != speedRequest || session !== player ||
                ready?.status !in setOf(PlaybackStatus.PLAYING, PlaybackStatus.PAUSED)
            ) {
                return false
            }
            requestedSpeed = speed
            try {
                session.rate = speed
                // VLC 4 把变速命令提交给输入线程；立即读取通常仍是旧速率。
                val accepted =
                    withTimeoutOrNull(1500.milliseconds) {
                        while (request == speedRequest && player === session &&
                            kotlin.math.abs(session.rate - speed) > .005f
                        ) {
                            delay(25.milliseconds)
                        }
                        request == speedRequest && player === session && kotlin.math.abs(session.rate - speed) <= .005f
                    } == true
                if (accepted) this.speed = speed
                return accepted
            } finally {
                if (request == speedRequest) {
                    requestedSpeed = null
                    if (player === session && this.speed != speed) session.rate = this.speed
                }
            }
        }

        override fun setTimeStretching(enabled: Boolean): Boolean {
            val data = input ?: return false
            val previous = timeStretchOverride
            if ((previous ?: settings.advanced.timeStretchingAudio) == enabled) return true
            if (current.value.status !in setOf(PlaybackStatus.PLAYING, PlaybackStatus.PAUSED)) return false
            val position = current.value.confirmedPositionMs ?: current.value.positionMs
            if (!showingSingleFrame && !data.canResume && position > 0) return false
            timeStretchOverride = enabled
            if (showingSingleFrame) return true
            val paused = !playRequested
            frameRequest?.cancel()
            current.value = current.value.copy(status = PlaybackStatus.OPENING)
            return try {
                startPlayer(position, paused)
                current.value.status != PlaybackStatus.ERROR
            } catch (_: Exception) {
                timeStretchOverride = previous
                runCatching { startPlayer(position, paused) }.onFailure { failed() }
                false
            }
        }

        override fun setVolume(percent: Int) {
            softwareVolumePercent = percent.coerceIn(0, 200)
            player?.volume = softwareVolumePercent
        }

        override fun setAudioDelay(delayUs: Long) {
            audioDelay = delayUs
            player?.audioDelay = delayUs
        }

        override fun setSubtitleDelay(delayUs: Long) {
            subtitleDelay = delayUs
            player?.spuDelay = delayUs
            refreshPausedSubtitles()
        }

        private fun refreshPausedSubtitles() {
            captionCapture?.cancel()
            captionCapture = null
            val target = pausedTargetUs ?: return
            val view = videoView ?: return
            val layer = pausedLayer ?: return
            val track =
                if (explicitSubtitle) {
                    selectedSubtitleId
                } else {
                    current.value.subtitleTracks
                        .firstOrNull { it.selected }
                        ?.id
                }
            layer.showCaptions(null)
            if (track == null) return
            val native = lib ?: return
            val external = subtitleSelector.externalUri(track)
            val sourceInput = input
            val uri = external ?: sourceInput?.location ?: (openedSource as? MediaSource.LocalVideo)?.playbackUri?.toUri()
            if (uri == null) return
            val state = current.value
            val timeUs = target - subtitleDelay
            if (timeUs < 0 || (external == null && state.durationMs > 0 && timeUs >= state.durationMs * 1000)) return
            val factor =
                minOf(
                    1.0,
                    view.width.toDouble() / state.videoWidth,
                    view.height.toDouble() / state.videoHeight,
                    1920.0 / maxOf(state.videoWidth, state.videoHeight),
                )
            val w = (state.videoWidth * factor).roundToInt().coerceAtLeast(1)
            val h = (state.videoHeight * factor).roundToInt().coerceAtLeast(1)
            val job =
                previewScope.launch {
                    var sidecarFile: File? = null
                    val mask =
                        try {
                            var knownExternalCue = false
                            if (external != null) {
                                val timeline =
                                    withContext(io) {
                                        externalTimelines[external]
                                            ?: ExternalSubtitleTimeline.load(context, external).also { externalTimelines[external] = it }
                                    }
                                if (timeline != null && !timeline.hasActiveCue(timeUs)) return@launch
                                knownExternalCue = timeline != null
                            }
                            val indexed = if (external == null) withContext(io) { sourceInput?.indexedCaption(track, timeUs) } else null

                            // 当前任务创建前已清除上一次字幕；完整核实的空档不再触发原生时钟采样。
                            if (indexed?.text?.isEmpty() == true) return@launch

                            suspend fun capture(
                                uri: Uri,
                                id: String?,
                                embedded: Boolean,
                                position: Long,
                                expectCue: Boolean,
                            ) = PausedCaptionMask.capture(
                                context,
                                view.surfaceControl,
                                native,
                                instanceOptions,
                                uri,
                                id,
                                embedded,
                                position,
                                w,
                                h,
                                expectCue = expectCue,
                            )

                            val fromIndex =
                                if (indexed == null) {
                                    null
                                } else {
                                    try {
                                        withContext(io) {
                                            val file = File.createTempFile("paused-indexed-", "." + indexed.extension, context.cacheDir)
                                            sidecarFile = file
                                            file.writeText(indexed.text)
                                        }
                                        capture(Uri.fromFile(checkNotNull(sidecarFile)), null, false, indexed.renderTimeUs, true)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        null
                                    }
                                }
                            fromIndex ?: capture(uri, track, external == null, timeUs, knownExternalCue || indexed != null)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            RedactingLogger.w("FrameStep", "无法绘制当前字幕：" + e.javaClass.simpleName)
                            null
                        } finally {
                            sidecarFile?.let { file ->
                                withContext(kotlinx.coroutines.NonCancellable + io) { file.delete() }
                            }
                        }
                    try {
                        if (pausedLayer === layer) layer.showCaptions(mask)
                    } finally {
                        mask?.recycle()
                    }
                }
            captionCapture = job
            job.invokeOnCompletion { if (captionCapture === job) captionCapture = null }
        }

        override fun setEqualizer(curve: EqualizerCurve?) {
            equalizer = curve
            player?.let { EqualizerManager.apply(it, curve) }
        }

        override fun setScale(mode: VideoScaleMode) {
            videoScale = mode
            if (pausedTargetUs != null) pausedLayer?.layout(current.value.videoWidth, current.value.videoHeight, mode)
            val session = player ?: return
            session.aspectRatio =
                when (mode) {
                    VideoScaleMode.RATIO_16_9 -> "16:9"
                    VideoScaleMode.RATIO_4_3 -> "4:3"
                    else -> null
                }
            val view = videoView
            val w = state.value.videoWidth
            val h = state.value.videoHeight
            session.scale =
                when {
                    mode == VideoScaleMode.ORIGINAL_CENTER -> {
                        1f
                    }

                    view != null && w > 0 && h > 0 && mode == VideoScaleMode.FILL_CROP -> {
                        maxOf(
                            view.width.toFloat() / w,
                            view.height.toFloat() / h,
                        )
                    }

                    view != null && w > 0 && h > 0 && mode == VideoScaleMode.FIT_SCREEN -> {
                        minOf(
                            view.width.toFloat() / w,
                            view.height.toFloat() / h,
                        )
                    }

                    else -> {
                        0f
                    }
                }
        }

        override fun mediaInfo(): String {
            val session = player ?: return ""
            val media = session.media ?: return ""
            try {
                val container = input?.containerMime?.takeIf(String::isNotBlank) ?: "未知"
                val format = listOfNotNull("容器：$container", input?.colorDescription)
                val tracks =
                    media.tracks.orEmpty().map { track ->
                        when (track) {
                            is IMedia.VideoTrack -> {
                                "视频 ${track.codec} · ${track.width} × ${track.height}" +
                                    if (track.frameRateDen > 0) " · ${track.frameRateNum.toFloat() / track.frameRateDen} fps" else ""
                            }

                            is IMedia.AudioTrack -> {
                                "音频 ${track.codec} · ${track.rate} Hz · ${track.channels} 声道"
                            }

                            else -> {
                                "字幕 ${track.codec} · ${track.language.orEmpty()}"
                            }
                        }
                    }
                return (format + tracks).joinToString("\n")
            } finally {
                media.release()
            }
        }

        private fun releaseDecoder() {
            val session = player
            player = null
            session?.vlcVout?.removeCallback(onVoutCallback)
            val retiringLib = lib.also { lib = null }
            NativeReleaseQuarantine.stopAndQuarantine(session, retiringLib)
        }

        private fun releasePreview() {
            pausedTargetUs = null
            captionCapture?.cancel()
            captionCapture = null
            pausedRenderer?.close()
            pausedRenderer = null
            pausedLayer?.close()
            pausedLayer = null
        }

        private fun releaseSession() {
            pausedVideoSwitchTimeUs = null
            releasePreview()
            input?.stopBridge()
            releaseDecoder()
            input?.close()
            input = null
            playRequested = false
        }

        override fun stop() {
            generation++
            openedSource = null
            videoRecoveryJob?.cancel()
            videoRecoveryJob = null
            videoDisabledForBackground = false
            restorePausedFrameOnSurface = false
            selectedVideoId = null
            frameRequest?.cancel()
            frames.reset()
            showingSingleFrame = false
            externalTimelines.clear()
            releaseSession()
            current.value = PlaybackSessionState()
        }

        override fun close() {
            videoRecoveryJob?.cancel()
            videoRecoveryJob = null
            stop()
            previewScope.cancelScope()
            detach()
        }
    }
