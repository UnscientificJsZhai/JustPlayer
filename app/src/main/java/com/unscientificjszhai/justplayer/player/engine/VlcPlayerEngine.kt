package com.unscientificjszhai.justplayer.player.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.core.graphics.createBitmap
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
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.math.abs
import kotlin.math.max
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
        private val activeSeekGuard = ActiveSeekGuard()
        private var initialPausedPositionMs: Long? = null
        private var pausedVideoSwitchTimeUs: Long? = null
        private var audioOnly = false
        private var videoDisabledForBackground = false
        private var videoRecoveryJob: Job? = null
        private var resumeRevealJob: Job? = null
        private var exitFrameStepJob: Job? = null
        private var progressWatchdogJob: Job? = null
        private var lastTimeChangedElapsedMs = 0L
        private var lastDisplayedPictures = 0L
        private var lastPlayedAudioBuffers = 0L
        private val frames = FrameStepController(this)
        private var frameRequest: Job? = null
        private var frameStepModeActive = false
        private var steppedFromPauseAnchor = false
        private var initialFrameAnchorUs: Long? = null
        private var entryPausedPositionMs: Long? = null
        private var seekBaselineResetAfterBuffer = false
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
            cancelPreviewTransitions()
            if (!frameStepModeActive && frameRequest == null && !showingSingleFrame && pausedLayer == null) return
            frameRequest?.cancel()
            if (frameStepModeActive &&
                !playRequested &&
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
            cancelPreviewTransitions()
            activeSeekGuard.clear()
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            seekBaselineResetAfterBuffer = false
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
                    prepared.prepare(
                        context = context,
                        source = source,
                        browser = browser,
                        resume = positionMs > 0,
                        networkCachingMs = settings.advanced.networkCachingMs,
                    ) { failure ->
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
            cancelPreviewTransitions()
            activeSeekGuard.clear()
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            seekBaselineResetAfterBuffer = false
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
            lastTimeChangedElapsedMs = 0L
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
            startProgressWatchdog(session)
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
                if (frameStepModeActive &&
                    restorePausedFrameOnSurface &&
                    pendingTimeUs != null &&
                    frames.presented == null &&
                    frameRequest?.isActive != true
                ) {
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
            cancelPreviewTransitions()
            frameRequest?.cancel()
            if (current.value.preparingPausedFrame) {
                initialPausedPositionMs = pausedSeekMs ?: current.value.positionMs
                restorePausedFrameOnSurface = frameStepModeActive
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
            // 逐帧查看激活或单帧覆盖层显示期间屏蔽 VLC 异步时钟与缓冲事件，防止进出逐帧时进度抖动。
            val blockVlcEvents = (showingSingleFrame || frameStepModeActive) && pendingStartMs == 0L && awaitingStartOutputMs == null
            if (blockVlcEvents && event.type in
                setOf(
                    MediaPlayer.Event.TimeChanged,
                    MediaPlayer.Event.PositionChanged,
                    MediaPlayer.Event.Buffering,
                    MediaPlayer.Event.Playing,
                    MediaPlayer.Event.Paused,
                    MediaPlayer.Event.EndReached,
                )
            ) {
                if (!playRequested && event.type == MediaPlayer.Event.Playing && session.isPlaying) {
                    session.pause()
                }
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
                        if (activeSeekGuard.isActive) {
                            activeSeekGuard.onBuffering(event.buffering)
                            if (event.buffering >= 100f && !seekBaselineResetAfterBuffer) {
                                seekBaselineResetAfterBuffer = true
                                refreshOutputBaseline(session)
                            }
                        }
                        previous.copy(
                            status =
                                when {
                                    event.buffering < 100f && previous.status != PlaybackStatus.PAUSED -> {
                                        PlaybackStatus.BUFFERING
                                    }

                                    event.buffering >= 100f &&
                                        previous.status == PlaybackStatus.BUFFERING &&
                                        playRequested &&
                                        (videoView != null || audioOnly) &&
                                        session.isPlaying -> {
                                        PlaybackStatus.PLAYING
                                    }

                                    else -> {
                                        previous.status
                                    }
                                },
                            buffering = event.buffering,
                            positionMs = if (activeSeekGuard.isActive) activeSeekGuard.targetMs else previous.positionMs,
                        )
                    }

                    MediaPlayer.Event.LengthChanged -> {
                        previous.copy(durationMs = event.lengthChanged.coerceAtLeast(0))
                    }

                    MediaPlayer.Event.TimeChanged -> {
                        lastTimeChangedElapsedMs = SystemClock.elapsedRealtime()
                        val reported = event.timeChanged.takeIf { it >= 0L } ?: session.time
                        reportedTimeMs = reported
                        val duration = if (previous.durationMs > 0L) previous.durationMs else maxOf(0L, session.length)
                        val staticPaused = !playRequested && pausedSeekMs == null && pendingStartMs == 0L && awaitingStartOutputMs == null
                        val status =
                            if (playRequested && (previous.status == PlaybackStatus.PLAYING || session.isPlaying)) {
                                PlaybackStatus.PLAYING
                            } else {
                                previous.status
                            }
                        previous.copy(
                            positionMs = if (staticPaused) previous.positionMs else reported.takeIf { it >= 0L } ?: previous.positionMs,
                            durationMs = duration,
                            status = status,
                        )
                    }

                    MediaPlayer.Event.PositionChanged -> {
                        if (activeSeekGuard.isActive) {
                            current.value = previous.copy(positionMs = activeSeekGuard.targetMs)
                            return
                        }
                        if (!playRequested && pausedSeekMs == null && pendingStartMs == 0L && awaitingStartOutputMs == null) {
                            return
                        }
                        // 正常播放期间已有 TimeChanged 驱动进度，忽略微小的位置抖动以避免高频主线程 JNI 阻塞。
                        if (previous.status == PlaybackStatus.PLAYING &&
                            pendingStartMs == 0L &&
                            awaitingStartOutputMs == null &&
                            previous.durationMs > 0L
                        ) {
                            val approxMs = (event.positionChanged * previous.durationMs).toLong()
                            if (abs(approxMs - previous.positionMs) < 250L) return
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
                        activeSeekGuard.clear()
                        previous.copy(status = PlaybackStatus.COMPLETED)
                    }

                    MediaPlayer.Event.EncounteredError -> {
                        activeSeekGuard.clear()
                        failed()
                        return
                    }

                    else -> {
                        return
                    }
                }
            // 暂停定位后，VLC 可能只上报旧时钟的 Buffering(100)，直到解码输出新帧。
            val preview = pausedSeekMs
            if (preview != null && !playRequested) {
                if (!frameStepModeActive &&
                    !showingSingleFrame &&
                    (event.type == MediaPlayer.Event.Paused || (event.type == MediaPlayer.Event.Buffering && event.buffering >= 100f)) &&
                    recordOutput(session)
                ) {
                    val landed = session.time.takeIf { it >= 0L && abs(it - preview) <= 250L } ?: preview
                    pausedSeekMs = null
                    current.value = next.copy(status = PlaybackStatus.PAUSED, positionMs = landed, confirmedPositionMs = landed)
                    return
                }
                current.value = next.copy(positionMs = preview)
                return
            }
            if (activeSeekGuard.isActive && playRequested) {
                val now = SystemClock.elapsedRealtime()
                val time = reportedTimeMs ?: session.time
                val readyForOutput = activeSeekGuard.isReadyForOutputConfirmation(now)
                val hasPostBufferOutput =
                    readyForOutput &&
                        (
                            event.type == MediaPlayer.Event.TimeChanged ||
                                (event.type == MediaPlayer.Event.Buffering && event.buffering >= 100f)
                        ) &&
                        pendingStartMs == 0L &&
                        recordOutput(session)
                val resolved =
                    if (time >= 0L && (event.type == MediaPlayer.Event.TimeChanged || hasPostBufferOutput)) {
                        activeSeekGuard.resolveTimeChanged(time, hasPostBufferOutput, now)
                    } else {
                        activeSeekGuard.targetMs
                    }
                current.value =
                    if (!activeSeekGuard.isActive) {
                        next.copy(positionMs = resolved, confirmedPositionMs = resolved)
                    } else {
                        next.copy(positionMs = resolved)
                    }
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
                        val confirmedTime = if (!playRequested && pausedSeekMs == null && target == null) previous.positionMs else time
                        current.value = next.copy(positionMs = confirmedTime, confirmedPositionMs = confirmedTime)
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

        private fun refreshOutputBaseline(session: MediaPlayer) {
            val stats = readMediaStats(session) ?: return
            lastDisplayedPictures = stats.displayedPictures
            lastPlayedAudioBuffers = stats.playedAbuffers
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
            activeSeekGuard.clear()
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            seekBaselineResetAfterBuffer = false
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
            cancelPreviewTransitions()
            val wasSingleFrame = showingSingleFrame
            val wasRevealed = pausedLayer?.isRevealed == true
            val moved = steppedFromPauseAnchor
            val displayed = frames.presented
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            pausedSeekMs = null
            if (wasSingleFrame && displayed == null && switchTimeUs == null) {
                showingSingleFrame = false
                releasePreview()
            }
            val desiredStretch = timeStretchOverride ?: settings.advanced.timeStretchingAudio
            if (wasSingleFrame && (!moved || !wasRevealed) && switchTimeUs == null) {
                frames.reset()
                showingSingleFrame = false
                releasePreview()
                val session = player
                if (session != null && appliedTimeStretch == desiredStretch) {
                    playRequested = true
                    if (videoView != null || audioOnly) session.play()
                    current.value = current.value.copy(status = PlaybackStatus.PLAYING)
                    return
                }
                val resume = displayed?.div(1_000L) ?: current.value.positionMs
                current.value = current.value.copy(status = PlaybackStatus.OPENING)
                startPlayer(resume, paused = false)
                return
            }
            if (wasSingleFrame || switchTimeUs != null) {
                frames.reset()
                val targetUs = switchTimeUs ?: displayed
                val targetMs = targetUs?.div(1_000L) ?: current.value.positionMs
                val nextPts = targetUs?.let { pts -> windowPts.firstOrNull { it > pts } }
                val seekMs = targetUs?.let { calibratedFrameSeekMs(it, nextPts) } ?: targetMs
                val session = player
                if (session != null && appliedTimeStretch == desiredStretch) {
                    // 先释放预载解码器，保留静态画面图层遮挡底层旧暂停帧，待 VLC 完成缓冲并输出新位置首帧后再揭开。
                    releaseRendererOnly()
                    showingSingleFrame = false
                    playRequested = true
                    seekBaselineResetAfterBuffer = false
                    val origin = session.time.takeIf { it >= 0L } ?: current.value.positionMs
                    refreshOutputBaseline(session)
                    if (session.setTime(seekMs, false) >= 0) {
                        activeSeekGuard.start(
                            targetMs = targetMs,
                            originMs = origin,
                            precise = true,
                            nowElapsedMs = SystemClock.elapsedRealtime(),
                            monotonicFromTarget = true,
                        )
                        if (videoView != null || audioOnly) session.play()
                        current.value = current.value.copy(positionMs = targetMs, status = PlaybackStatus.PLAYING)
                        scheduleResumeReveal(session)
                        return
                    }
                }
                showingSingleFrame = false
                releasePreview()
                current.value = current.value.copy(status = PlaybackStatus.OPENING)
                startPlayer(targetMs, paused = false)
            } else {
                releasePreview()
                playRequested = true
                if (videoView != null || audioOnly) player?.play()
            }
        }

        private fun scheduleResumeReveal(session: MediaPlayer) {
            if (pausedLayer == null) return
            resumeRevealJob?.cancel()
            val job =
                previewScope.launch {
                    val startTime = SystemClock.elapsedRealtime()
                    val bufferWaitDeadline = startTime + RESUME_BUFFER_WAIT_MS
                    while (player === session &&
                        playRequested &&
                        !activeSeekGuard.isBufferingCompleted &&
                        SystemClock.elapsedRealtime() < bufferWaitDeadline
                    ) {
                        delay(16.milliseconds)
                    }
                    val postBufferBaseline = readMediaStats(session)?.displayedPictures ?: lastDisplayedPictures
                    val revealDeadline = startTime + RESUME_REVEAL_TIMEOUT_MS
                    while (player === session && playRequested && SystemClock.elapsedRealtime() < revealDeadline) {
                        val displayed = readMediaStats(session)?.displayedPictures ?: postBufferBaseline
                        if (displayed > postBufferBaseline) break
                        delay(16.milliseconds)
                    }
                    if (!showingSingleFrame && pausedRenderer == null) {
                        releasePreviewLayerOnly()
                    }
                }
            resumeRevealJob = job
            job.invokeOnCompletion { if (resumeRevealJob === job) resumeRevealJob = null }
        }

        override fun restart(): Boolean {
            if (openedSource == null || input?.canResume != true) return false
            frameRequest?.cancel()
            cancelPreviewTransitions()
            activeSeekGuard.clear()
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            seekBaselineResetAfterBuffer = false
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
            cancelPreviewTransitions()
            if (!showingSingleFrame && pausedLayer != null) releasePreviewLayerOnly()
            val activeSeekTarget = if (activeSeekGuard.isActive) activeSeekGuard.targetMs else null
            activeSeekGuard.clear()
            val pendingTarget = pendingStartMs.takeIf { it > 0L } ?: awaitingStartOutputMs
            if (pendingTarget != null) {
                initialPausedPositionMs = pendingTarget
                if (player?.isPlaying == true) player?.pause()
                return
            }
            val session = player ?: return
            if (session.isPlaying) {
                pauseSession(session, activeSeekTarget)
            } else {
                val pausePos = activeSeekTarget ?: session.time.takeIf { it >= 0L } ?: current.value.positionMs
                initialPausedPositionMs = pausePos
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, positionMs = pausePos, preparingPausedFrame = false)
            }
        }

        private fun pauseSession(
            session: MediaPlayer,
            seekTargetMs: Long? = null,
        ) {
            session.pause()
            val pausePos = seekTargetMs ?: session.time.takeIf { it >= 0L } ?: current.value.positionMs
            initialPausedPositionMs = pausePos
            restorePausedFrameOnSurface = false
            current.value = current.value.copy(status = PlaybackStatus.PAUSED, positionMs = pausePos, preparingPausedFrame = false)
        }

        /**
         * 取消在途逐帧请求，然后执行定位；播放中立即保持目标位置并屏蔽旧时钟回跳，仅在已启用逐帧查看模式时刷新逐帧覆盖层。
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
            cancelPreviewTransitions()
            if (!showingSingleFrame && pausedLayer != null) releasePreviewLayerOnly()
            frameRequest?.cancel()
            frames.reset()
            if (!current.value.seekable) return
            pendingStartMs = 0
            awaitingStartOutputMs = null
            val time = positionMs.coerceIn(0, current.value.durationMs.coerceAtLeast(0))
            val origin = if (activeSeekGuard.isActive) activeSeekGuard.currentOriginMs else current.value.positionMs
            val session = player
            if (session != null) {
                recordOutput(session)
                if (session.setTime(time, !precise && settings.playback.fastSeekEnabled) < 0) return
            }
            if (playRequested) {
                seekBaselineResetAfterBuffer = false
                activeSeekGuard.start(time, origin, precise || !settings.playback.fastSeekEnabled, SystemClock.elapsedRealtime())
                current.value = current.value.copy(positionMs = time)
                return
            }
            activeSeekGuard.clear()
            seekBaselineResetAfterBuffer = false
            initialPausedPositionMs = null
            initialFrameAnchorUs = null
            entryPausedPositionMs = time
            restorePausedFrameOnSurface = false
            pausedVideoSwitchTimeUs = null
            pausedSeekMs = time
            current.value = current.value.copy(positionMs = time)
            if (!frameStepModeActive || videoView == null || audioOnly || !canStep) return
            steppedFromPauseAnchor = true
            showPausedFrame(time * 1_000L + 1_500L)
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
            val lower = (start - SAMPLE_PREFETCH_MARGIN_US).coerceAtLeast(0)
            val upper = (end + SAMPLE_PREFETCH_MARGIN_US).coerceAtMost(durationUs + 1)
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
                        pts.distinct().sorted()
                    } finally {
                        extractor.release()
                    }
                }
            if (generation != opening || activeVideoId != videoId) return emptyList()
            sampleWindow = lower until upper
            windowPts = times
            pausedTargetUs?.let { anchor -> pausedRenderer?.updatePreloadWindow(anchor, times) }
            return times.filter { it in start until end }
        }

        private fun ensurePausedRenderer(): PausedFrameRenderer? {
            pausedRenderer?.let { return it }
            val source = openedSource ?: return null
            val sourceInput = input ?: return null
            val view = videoView ?: return null
            if (!view.holder.surface.isValid) return null
            val track = player?.getSelectedTrack(IMedia.Track.Type.Video) as? IMedia.VideoTrack
            val raw = track?.let { displaySize(it.width, it.height, 1, 1, it.orientation) }
            val rawW = raw?.first ?: sourceInput.videoBufferWidth.takeIf { it > 0 } ?: current.value.videoWidth
            val rawH = raw?.second ?: sourceInput.videoBufferHeight.takeIf { it > 0 } ?: current.value.videoHeight
            val targetMaxEdge = max(view.width, view.height).takeIf { it > 0 }?.coerceIn(640, 1600) ?: 1280
            val layerSize =
                if (rawW > 0 && rawH > 0) {
                    val maxDim = max(rawW, rawH)
                    val scale = if (maxDim > targetMaxEdge) targetMaxEdge.toDouble() / maxDim else 1.0
                    val w = ((rawW * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
                    val h = ((rawH * scale).roundToInt() and 1.inv()).coerceAtLeast(2)
                    w to h
                } else {
                    640 to 360
                }
            val videoId = activeVideoId
            val videoTrackCount = current.value.videoTracks.size
            val layer = PausedVideoLayer(subtitleView ?: view, layerSize.first, layerSize.second)
            pausedLayer = layer
            showingSingleFrame = true
            return PausedFrameRenderer(layer, targetMaxEdge) { extractor ->
                sourceInput.configureExtractor(context, source, extractor)
                sourceInput.videoTrackIndex(extractor, videoId, videoTrackCount)
            }.also { pausedRenderer = it }
        }

        override suspend fun render(
            target: Long,
            next: Long?,
            fast: Boolean,
        ): Boolean {
            val view = videoView ?: return false
            if (!view.holder.surface.isValid) return false
            val renderer = ensurePausedRenderer() ?: return false
            // 确保当前帧前后均有样本时间表，驱动预载器双向预读。
            if (target !in sampleWindow || (target + 1_000_000L).coerceAtMost(durationUs) !in sampleWindow) {
                samples((target - 500_000L).coerceAtLeast(0L), (target + 500_000L).coerceAtMost(durationUs + 1L))
            }
            val success = renderer.show(target, windowPts)
            if (renderer !== pausedRenderer) return false
            if (!success) {
                if (frames.presented == null) {
                    releasePreview()
                    showingSingleFrame = false
                }
                return false
            }
            val layer = pausedLayer ?: return false
            val stateWidth = current.value.videoWidth
            val stateHeight = current.value.videoHeight
            val fallbackSize = if (stateWidth > 0 && stateHeight > 0) null else renderer.decodedVideoSize
            val revealWidth = if (stateWidth > 0 && stateHeight > 0) stateWidth else fallbackSize?.first ?: 0
            val revealHeight = if (stateWidth > 0 && stateHeight > 0) stateHeight else fallbackSize?.second ?: 0
            if (!layer.isRevealed && !layer.reveal(revealWidth, revealHeight, videoScale)) {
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

        override suspend fun enterFrameStepMode(): FrameStepResult =
            coroutineScope {
                cancelPreviewTransitions()
                if (!showingSingleFrame && pausedLayer != null) releasePreviewLayerOnly()
                if (playRequested || player?.isPlaying == true) {
                    pause()
                    val deadline = SystemClock.elapsedRealtime() + PAUSE_SETTLE_TIMEOUT_MS
                    while (player?.isPlaying == true && SystemClock.elapsedRealtime() < deadline) {
                        delay(10.milliseconds)
                    }
                }
                if (!canStep) {
                    return@coroutineScope FrameStepResult.Unavailable(
                        FrameStepDirection.FORWARD,
                        FrameStepUnavailableReason.STREAM_NOT_SEEKABLE,
                    )
                }
                if (durationUs <= 0L || audioOnly || videoView?.holder?.surface?.isValid != true) {
                    return@coroutineScope FrameStepResult.Unavailable(
                        FrameStepDirection.FORWARD,
                        FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED,
                    )
                }
                val existingPresented = frames.presented
                if (frameStepModeActive && showingSingleFrame && existingPresented != null) {
                    return@coroutineScope frames.bindInitialAnchor(existingPresented)
                }
                val pendingFrame = frameRequest
                val request = coroutineContext.job
                frameRequest = request
                frameStepModeActive = true
                steppedFromPauseAnchor = false
                val entryMs = pausedSeekMs ?: initialPausedPositionMs ?: current.value.positionMs
                entryPausedPositionMs = entryMs
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, positionMs = entryMs, preparingPausedFrame = true)
                var screenThumb: Bitmap? = null
                try {
                    pendingFrame?.join()
                    val awaitingInitialStart = pendingStartMs > 0L || awaitingStartOutputMs != null
                    // 直接对纯净的视频 SurfaceView 截帧，避免顶底黑色控制层遮罩干扰像素锚点匹配。
                    if (!showingSingleFrame && !awaitingInitialStart) {
                        screenThumb = captureVisibleVideoThumbnail()
                    }
                    val exactSwitchUs = pausedVideoSwitchTimeUs
                    val baseMs =
                        exactSwitchUs?.div(1_000L)
                            ?: pausedSeekMs
                            ?: initialPausedPositionMs.takeIf { awaitingInitialStart }
                            ?: player?.time?.takeIf { it >= 0L }
                            ?: initialPausedPositionMs
                            ?: entryMs
                    val anchorUs = resolveInitialFrameAnchor(baseMs, exactSwitchUs, screenThumb)
                    if (anchorUs == null) {
                        frameStepModeActive = false
                        current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                        return@coroutineScope FrameStepResult.Unavailable(
                            FrameStepDirection.FORWARD,
                            FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED,
                        )
                    }
                    val renderer = ensurePausedRenderer()
                    if (renderer == null || !renderer.prepareInitialPreload(anchorUs, windowPts)) {
                        frameStepModeActive = false
                        releasePreview()
                        showingSingleFrame = false
                        current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                        return@coroutineScope FrameStepResult.Unavailable(
                            FrameStepDirection.FORWARD,
                            FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED,
                        )
                    }
                    initialFrameAnchorUs = anchorUs
                    frames.bindInitialAnchor(anchorUs).also { result ->
                        if (result is FrameStepResult.Success) {
                            pausedSeekMs = null
                            // 未触发步进前保持原有暂停画面与主进度条位置不动，消除启用瞬间的进度和画面抖动。
                            current.value =
                                current.value.copy(status = PlaybackStatus.PAUSED, positionMs = entryMs, preparingPausedFrame = false)
                        } else {
                            frameStepModeActive = false
                            releasePreview()
                            showingSingleFrame = false
                            current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    if (frameRequest === request) {
                        frameStepModeActive = false
                        if (!playRequested) {
                            current.value = current.value.copy(preparingPausedFrame = false)
                        }
                    }
                    throw cancelled
                } catch (_: Exception) {
                    frameStepModeActive = false
                    current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                    FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
                } finally {
                    screenThumb?.recycle()
                    pendingFrame?.cancel()
                    if (frameRequest === request) frameRequest = null
                }
            }

        override fun exitFrameStepMode() {
            frameStepModeActive = false
            frameRequest?.cancel()
            cancelPreviewTransitions()
            val displayed = frames.presented
            val moved = steppedFromPauseAnchor
            val wasRevealed = pausedLayer?.isRevealed == true
            val entryMs = entryPausedPositionMs
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            frames.reset()
            if (current.value.preparingPausedFrame) {
                current.value = current.value.copy(preparingPausedFrame = false)
            }
            if (!showingSingleFrame) {
                releasePreview()
                return
            }
            val session = player
            if (!moved || !wasRevealed || displayed == null || session == null) {
                showingSingleFrame = false
                releasePreview()
                val stableMs = entryMs ?: current.value.positionMs
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, positionMs = stableMs)
                return
            }
            val nextPts = windowPts.firstOrNull { it > displayed }
            val seekMs = calibratedFrameSeekMs(displayed, nextPts)
            val targetMs = displayed / 1_000L
            releaseRendererOnly()
            pausedSeekMs = targetMs
            initialPausedPositionMs = targetMs
            val baseline = readMediaStats(session)?.displayedPictures ?: lastDisplayedPictures
            session.setTime(seekMs, false)
            current.value = current.value.copy(status = PlaybackStatus.PAUSED, positionMs = targetMs, confirmedPositionMs = targetMs)
            val job =
                previewScope.launch {
                    delay(EXIT_FRAME_SETTLE_DELAY_MS.milliseconds)
                    val deadline = SystemClock.elapsedRealtime() + EXIT_FRAME_SYNC_TIMEOUT_MS
                    while (player === session && !playRequested && !frameStepModeActive && SystemClock.elapsedRealtime() < deadline) {
                        val pictures = readMediaStats(session)?.displayedPictures ?: baseline
                        if (pictures > baseline) break
                        delay(16.milliseconds)
                    }
                    if (!frameStepModeActive && !playRequested) {
                        refreshOutputBaseline(session)
                        pausedSeekMs = null
                        showingSingleFrame = false
                        releasePreviewLayerOnly()
                        current.value =
                            current.value.copy(
                                status = PlaybackStatus.PAUSED,
                                positionMs = targetMs,
                                confirmedPositionMs = targetMs,
                            )
                    }
                }
            exitFrameStepJob = job
            job.invokeOnCompletion { if (exitFrameStepJob === job) exitFrameStepJob = null }
        }

        private suspend fun resolveInitialFrameAnchor(
            baseMs: Long,
            exactTimeUs: Long?,
            screenThumb: Bitmap?,
        ): Long? {
            val duration = durationUs
            if (duration <= 0L) return null
            val pivotUs = (exactTimeUs ?: (baseMs.coerceAtLeast(0L) * 1_000L)).coerceIn(0L, duration)
            var searchWindow = 500_000L
            var localSamples = emptyList<Long>()
            while (localSamples.isEmpty()) {
                val start = (pivotUs - searchWindow).coerceAtLeast(0L)
                val end = (pivotUs + searchWindow).coerceAtMost(duration + 1L)
                localSamples = samples(start, end).distinct().sorted()
                if (localSamples.isNotEmpty() || (start == 0L && end > duration)) break
                searchWindow = (searchWindow * 2L).coerceAtMost(duration + 1L)
            }
            if (localSamples.isEmpty()) return null
            val defaultAnchor =
                if (exactTimeUs != null) {
                    localSamples.lastOrNull { it <= exactTimeUs } ?: localSamples.first()
                } else {
                    resolvePauseAnchorPtsUs(localSamples, baseMs, duration) ?: return null
                }
            if (screenThumb == null || exactTimeUs != null) return defaultAnchor
            val fullList = windowPts.ifEmpty { localSamples }
            val idx = fullList.indexOf(defaultAnchor)
            if (idx < 0) return defaultAnchor
            val fromIdx = (idx - 5).coerceAtLeast(0)
            val toIdx = (idx + 3).coerceAtMost(fullList.lastIndex)
            val candidates = fullList.subList(fromIdx, toIdx + 1)
            if (candidates.size <= 1) return defaultAnchor
            val renderer = ensurePausedRenderer() ?: return defaultAnchor
            return renderer.resolveInitialAnchor(candidates, defaultAnchor, fullList, screenThumb)
        }

        private suspend fun captureVisibleVideoThumbnail(): Bitmap? {
            val view = videoView ?: return null
            if (!view.isAttachedToWindow || !view.holder.surface.isValid || view.width <= 0 || view.height <= 0) return null
            val dest = createBitmap(96, 54, Bitmap.Config.ARGB_8888)
            val result = CompletableDeferred<Int>()
            try {
                PixelCopy.request(view, dest, { code -> result.complete(code) }, Handler(Looper.getMainLooper()))
            } catch (_: Exception) {
                dest.recycle()
                return null
            }
            val code = withTimeoutOrNull(120.milliseconds) { result.await() }
            if (code == PixelCopy.SUCCESS) return dest
            dest.recycle()
            return null
        }

        override suspend fun step(direction: FrameStepDirection): FrameStepResult =
            coroutineScope {
                if (playRequested || player?.isPlaying == true) pause()
                if (!frameStepModeActive || frames.presented == null) {
                    val entered = enterFrameStepMode()
                    if (entered is FrameStepResult.Unavailable) {
                        return@coroutineScope FrameStepResult.Unavailable(direction, entered.reason)
                    }
                }
                val pendingFrame = frameRequest
                val request = coroutineContext.job
                frameRequest = request
                try {
                    pendingFrame?.join()
                    frames.step(direction).also {
                        if (it is FrameStepResult.Success) {
                            steppedFromPauseAnchor = it.presentedPtsUs != initialFrameAnchorUs
                            pausedVideoSwitchTimeUs = null
                        }
                    }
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

        private fun startProgressWatchdog(session: MediaPlayer) {
            progressWatchdogJob?.cancel()
            val job =
                previewScope.launch {
                    while (player === session) {
                        delay(PROGRESS_WATCHDOG_INTERVAL_MS.milliseconds)
                        if (player !== session) break
                        val previous = current.value
                        if (!playRequested ||
                            (videoView == null && !audioOnly) ||
                            showingSingleFrame ||
                            frameStepModeActive ||
                            pendingStartMs != 0L ||
                            pausedSeekMs != null ||
                            previous.status !in setOf(PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING)
                        ) {
                            continue
                        }
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastTimeChangedElapsedMs < PROGRESS_WATCHDOG_SILENCE_MS) {
                            continue
                        }
                        if (!session.isPlaying) continue
                        val time = session.time
                        if (time < 0L) continue
                        val duration = if (previous.durationMs > 0L) previous.durationMs else maxOf(0L, session.length)
                        if (activeSeekGuard.isActive) {
                            val readyForOutput = activeSeekGuard.isReadyForOutputConfirmation(now)
                            val hasPostBufferOutput = readyForOutput && recordOutput(session)
                            if (!hasPostBufferOutput) continue
                            val resolved = activeSeekGuard.resolveTimeChanged(time, hasPostBufferOutput = true, nowElapsedMs = now)
                            val nextStatus =
                                if (previous.status == PlaybackStatus.BUFFERING && previous.buffering >= 100f) {
                                    PlaybackStatus.PLAYING
                                } else {
                                    previous.status
                                }
                            current.value =
                                if (!activeSeekGuard.isActive) {
                                    previous.copy(
                                        status = nextStatus,
                                        durationMs = duration,
                                        positionMs = resolved,
                                        confirmedPositionMs = resolved,
                                    )
                                } else {
                                    previous.copy(
                                        status = nextStatus,
                                        durationMs = duration,
                                        positionMs = resolved,
                                    )
                                }
                            continue
                        }
                        if (recordOutput(session)) {
                            val target = awaitingStartOutputMs
                            if (target == null || time + 250 >= target) {
                                awaitingStartOutputMs = null
                                current.value =
                                    previous.copy(
                                        status = PlaybackStatus.PLAYING,
                                        durationMs = duration,
                                        positionMs = time,
                                        confirmedPositionMs = time,
                                    )
                            }
                        }
                    }
                }
            progressWatchdogJob = job
            job.invokeOnCompletion { if (progressWatchdogJob === job) progressWatchdogJob = null }
        }

        private fun releaseDecoder() {
            progressWatchdogJob?.cancel()
            progressWatchdogJob = null
            val session = player
            player = null
            session?.vlcVout?.removeCallback(onVoutCallback)
            val retiringLib = lib.also { lib = null }
            NativeReleaseQuarantine.stopAndQuarantine(session, retiringLib)
        }

        private fun cancelPreviewTransitions() {
            resumeRevealJob?.cancel()
            resumeRevealJob = null
            exitFrameStepJob?.cancel()
            exitFrameStepJob = null
        }

        private fun releaseRendererOnly() {
            pausedTargetUs = null
            captionCapture?.cancel()
            captionCapture = null
            pausedRenderer?.close()
            pausedRenderer = null
        }

        private fun releasePreviewLayerOnly() {
            pausedLayer?.close()
            pausedLayer = null
        }

        private fun releasePreview() {
            cancelPreviewTransitions()
            releaseRendererOnly()
            releasePreviewLayerOnly()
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
            cancelPreviewTransitions()
            activeSeekGuard.clear()
            frameStepModeActive = false
            steppedFromPauseAnchor = false
            initialFrameAnchorUs = null
            entryPausedPositionMs = null
            seekBaselineResetAfterBuffer = false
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

        /** 逐帧样本预读边距与过渡同步等待上限常量。 */
        private companion object {
            const val SAMPLE_PREFETCH_MARGIN_US = 2_500_000L
            const val PAUSE_SETTLE_TIMEOUT_MS = 180L
            const val RESUME_BUFFER_WAIT_MS = 250L
            const val RESUME_REVEAL_TIMEOUT_MS = 800L
            const val EXIT_FRAME_SETTLE_DELAY_MS = 50L
            const val EXIT_FRAME_SYNC_TIMEOUT_MS = 750L
            const val PROGRESS_WATCHDOG_INTERVAL_MS = 200L
            const val PROGRESS_WATCHDOG_SILENCE_MS = 350L
        }
    }
