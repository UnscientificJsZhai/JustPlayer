package com.unscientificjszhai.justplayer.player.engine

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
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
import com.unscientificjszhai.justplayer.core.withOperationFailure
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
import kotlinx.coroutines.CoroutineStart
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
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.cancel as cancelScope

private const val MICROS_PER_MILLISECOND = 1_000L
private const val NATIVE_PAUSE_POLL_INTERVAL_MS = 4L
private const val PAUSED_FRAME_TOLERANCE_US = 1_500L
private const val FORWARD_SAMPLE_WINDOW_US = 1_000_000L
private const val SAMPLE_PROBE_RADIUS_US = 500_000L
private const val MIN_PLAYBACK_SPEED = 0.25f
private const val MAX_PLAYBACK_SPEED = 4f

internal const val UNITY_VOLUME_PERCENT = 100
private const val MAX_SOFTWARE_VOLUME_PERCENT = 200
private const val RESUME_SEEK_WAIT_MS = 1_000L
private const val NATIVE_POSITION_TOLERANCE_MS = 250L
private val FRAME_STEP_BLOCKED_EVENTS =
    setOf(
        MediaPlayer.Event.TimeChanged,
        MediaPlayer.Event.PositionChanged,
        MediaPlayer.Event.Buffering,
        MediaPlayer.Event.Playing,
        MediaPlayer.Event.Paused,
        MediaPlayer.Event.EndReached,
    )
private val STARTUP_SEEK_EVENTS =
    setOf(MediaPlayer.Event.SeekableChanged, MediaPlayer.Event.Playing, MediaPlayer.Event.Paused, MediaPlayer.Event.TimeChanged)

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
@Suppress("LargeClass") // 原生事件、会话替换和暂停图层由同一引擎协调，保持资源释放顺序。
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
        private var pauseCaptionRequest: Job? = null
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
        override var softwareVolumePercent = UNITY_VOLUME_PERCENT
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
        private var videoOutputSuspended = false
        private var suspendedPositionMs: Long? = null
        private var suspendedFrameUs: Long? = null
        private var rewindSuspendedInput = false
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
                    frames.presented?.let { (it + MICROS_PER_MILLISECOND - 1) / MICROS_PER_MILLISECOND }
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
                softwareVolumePercent = UNITY_VOLUME_PERCENT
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
                withOperationFailure(
                    recover = { failure ->
                        if (generation == opening) failed(failure)
                    },
                ) {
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
                }
            } finally {
                if (input !== prepared) prepared.close()
            }
        }

        private fun startPlayer(
            positionMs: Long,
            paused: Boolean,
        ) {
            val input = checkNotNull(input)
            if (videoOutputSuspended) {
                suspendedPositionMs = positionMs
                return
            }
            val reopening = player != null || showingSingleFrame || rewindSuspendedInput
            resetForNativeStart(positionMs, paused)
            if (positionMs > 0 && !input.canResume) {
                resumeUnavailable()
                return
            }
            val automaticDecoder = input.videoMime?.let(::hasHardwareDecoder) ?: true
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

        private fun resetForNativeStart(positionMs: Long, paused: Boolean) {
            suspendedPositionMs = null
            rewindSuspendedInput = false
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
        }

        private fun hasHardwareDecoder(mime: String): Boolean =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                !codec.isEncoder && codec.isHardwareAccelerated &&
                    !codec.name.contains("goldfish", true) && !codec.name.contains("ranchu", true) &&
                    codec.supportedTypes.any { it.equals(mime, true) }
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
                val position = (pausedVideoSwitchTimeUs ?: frames.presented)?.let {
                    (it + MICROS_PER_MILLISECOND - 1) / MICROS_PER_MILLISECOND
                } ?: current.value.positionMs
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
            if (audioOnly || videoOutputSuspended) return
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
            val hasSurfaces = videoView != null && subtitleView != null
            if (!audioOnly && !showingSingleFrame && hasSurfaces && player?.vlcVout?.areViewsAttached() == false) attachViews()
        }

        private fun restoreVideoTrack(session: MediaPlayer) {
            if (session.getSelectedTrack(IMedia.Track.Type.Video) == null) {
                val restoredById = selectedVideoId?.let(session::selectTrack) == true
                if (!restoredById) session.setVideoTrackEnabled(true)
            }
            videoDisabledForBackground = false
        }

        private fun onVoutSurfacesReady() {
            if (audioOnly || showingSingleFrame || videoOutputSuspended) return
            val session = player ?: return
            val video = videoView ?: return
            val subtitles = subtitleView ?: return
            if (!video.holder.surface.isValid || !subtitles.holder.surface.isValid) return
            resize()
            if (!playRequested && current.value.status == PlaybackStatus.PAUSED && canStep) {
                restorePausedOutput(session)
                return
            }
            restorePlayingOutput(session, video)
            if (current.value.status == PlaybackStatus.OPENING && playRequested) session.play()
        }

        private fun restorePausedOutput(session: MediaPlayer) {
            if (videoDisabledForBackground) restoreVideoTrack(session)
            val restoringVideoOutput = suspendedFrameUs != null
            val pendingTimeUs = pausedVideoSwitchTimeUs ?: suspendedFrameUs ?: initialPausedPositionMs?.times(MICROS_PER_MILLISECOND)
            val shouldRestore = (frameStepModeActive || restoringVideoOutput) && restorePausedFrameOnSurface
            val noFrame = frames.presented == null && frameRequest?.isActive != true
            if (shouldRestore && noFrame && pendingTimeUs != null) showPausedFrame(pendingTimeUs, restoringVideoOutput)
        }

        private fun restorePlayingOutput(
            session: MediaPlayer,
            video: SurfaceView,
        ) {
            if (current.value.status in setOf(PlaybackStatus.IDLE, PlaybackStatus.COMPLETED, PlaybackStatus.ERROR)) return
            if (!videoDisabledForBackground && session.getSelectedTrack(IMedia.Track.Type.Video) != null) return
            val wasBackgroundDisabled = videoDisabledForBackground
            restoreVideoTrack(session)
            resize()
            if (wasBackgroundDisabled && playRequested) scheduleVideoRecovery(session, video)
        }

        private fun scheduleVideoRecovery(
            session: MediaPlayer,
            video: SurfaceView,
        ) {
            videoRecoveryJob?.cancel()
            val baseline = readMediaStats(session)?.displayedPictures ?: lastDisplayedPictures
            val job =
                previewScope.launch {
                    delay(650.milliseconds)
                    if (!canRecoverOutput(session, video)) return@launch
                    val latest = readMediaStats(session)?.displayedPictures ?: baseline
                    if (latest <= baseline && input?.canResume == true) {
                        val position =
                            session.time.takeIf { it >= 0L } ?: current.value.confirmedPositionMs ?: current.value.positionMs
                        startPlayer(position, paused = false)
                    }
                }
            videoRecoveryJob = job
            job.invokeOnCompletion { if (videoRecoveryJob === job) videoRecoveryJob = null }
        }

        private fun canRecoverOutput(
            session: MediaPlayer,
            video: SurfaceView,
        ): Boolean {
            if (player !== session || !playRequested || audioOnly || showingSingleFrame) return false
            return videoView === video && video.holder.surface.isValid && current.value.status == PlaybackStatus.PLAYING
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
                val validSurfaces = video?.holder?.surface?.isValid == true && subtitles?.holder?.surface?.isValid == true
                if (validSurfaces && player?.vlcVout?.areViewsAttached() == true) onVoutSurfacesReady()
            }
        }

        override fun setVideoOutputSuspended(suspended: Boolean) {
            if (videoOutputSuspended == suspended) return
            videoOutputSuspended = suspended
            if (suspended) suspendVideoOutput() else resumeVideoOutput()
        }

        @Suppress("TooGenericExceptionCaught") // 窗口回调需将原生会话重建失败交给统一错误状态处理。
        private fun resumeVideoOutput() {
            val position = suspendedPositionMs
            if (position == null || input == null) {
                ensureVoutAttached()
                onVoutSurfacesReady()
                return
            }
            val exactFrame = suspendedFrameUs
            suspendedFrameUs = null
            try {
                startPlayer(position, paused = true)
                if (player != null && canStep) {
                    frameStepModeActive = exactFrame != null
                    // 新原生会话在暂停定位后可能迟迟没有画面。主动解码熄屏前的帧。
                    suspendedFrameUs = exactFrame ?: (position * MICROS_PER_MILLISECOND)
                    restorePausedFrameOnSurface = true
                    onVoutSurfacesReady()
                }
            } catch (failure: Exception) {
                failed(failure)
            }
        }

        private fun suspendVideoOutput() {
            val session = player ?: return
            val previous = current.value
            if (previous.status == PlaybackStatus.ERROR || previous.status == PlaybackStatus.COMPLETED) return
            val unconfirmedSeek = if (activeSeekGuard.isActive) activeSeekGuard.targetMs else null
            val exactFrame =
                (pausedVideoSwitchTimeUs ?: frames.presented ?: suspendedFrameUs)
                    .takeIf { frameStepModeActive && pausedSeekMs == null }
            val position = suspendedPosition(previous, unconfirmedSeek)
            playRequested = false
            frameRequest?.cancel()
            videoRecoveryJob?.cancel()
            videoRecoveryJob = null
            activeSeekGuard.clear()
            releasePreview()
            showingSingleFrame = false
            // 熄屏后 Surface 仍可能有效。需主动停止原生 vout，不能等待窗口销毁。
            if (canReopenSuspendedInput()) {
                suspendedPositionMs = position
                suspendedFrameUs = exactFrame
                rewindSuspendedInput = true
                pausedSeekMs = null
                releaseDecoder()
            } else {
                // 顺序流无法重新定位，暂停并解绑画面，但保留输入会话。
                selectedVideoId = selectedVideoId ?: session.getSelectedTrack(IMedia.Track.Type.Video)?.id
                videoDisabledForBackground = true
                session.setVideoTrackEnabled(false)
                if (session.isPlaying) session.pause()
                if (session.vlcVout.areViewsAttached()) session.vlcVout.detachViews()
            }
            current.value =
                previous.copy(
                    status = PlaybackStatus.PAUSED,
                    positionMs = position,
                    confirmedPositionMs =
                        resolvePausedConfirmedPositionMs(
                            previousConfirmedMs = previous.confirmedPositionMs,
                            pausePositionMs = position,
                            hasActiveUnconfirmedSeek = unconfirmedSeek != null || pendingStartMs > 0L || awaitingStartOutputMs != null,
                        ),
                    preparingPausedFrame = false,
                )
        }

        private fun suspendedPosition(previous: PlaybackSessionState, unconfirmedSeek: Long?): Long {
            return unconfirmedSeek ?: pendingStartMs.takeIf { it > 0L } ?: awaitingStartOutputMs ?: pausedSeekMs
                ?: (pausedVideoSwitchTimeUs ?: frames.presented)?.let { (it + MICROS_PER_MILLISECOND - 1) / MICROS_PER_MILLISECOND }
                ?: previous.confirmedPositionMs?.takeIf { playRequested } ?: previous.positionMs
        }

        private fun canReopenSuspendedInput(): Boolean {
            val playbackInput = input ?: return false
            if (!playbackInput.canResume) return false
            val descriptor = playbackInput.fd ?: return true
            return runCatching {
                android.system.Os.lseek(descriptor.fileDescriptor, 0L, android.system.OsConstants.SEEK_CUR)
            }.isSuccess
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
            val timeUs = trackSwitchTimeUs(previous.positionMs)
            if (video != null) activeVideoId = video.id
            if (changed) {
                resetFrameTrack()
                releasePreview()
                showingSingleFrame = false
            }
            val restorePausedFrame = paused && canStep
            val redraw = restorePausedFrame && hasValidVideoSurfaces()
            if (restorePausedFrame) {
                pausedVideoSwitchTimeUs = timeUs
                initialPausedPositionMs = (timeUs + MICROS_PER_MILLISECOND - 1) / MICROS_PER_MILLISECOND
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
            if (size != null && videoSizeChanged(size, previous)) setScale(videoScale)
            if (redraw && !playRequested) showPausedFrame(timeUs)
        }

        private fun trackSwitchTimeUs(previousPositionMs: Long): Long =
            pausedSeekMs?.times(MICROS_PER_MILLISECOND) ?: pausedVideoSwitchTimeUs
            ?: frames.presented
            ?: (previousPositionMs * MICROS_PER_MILLISECOND)

        private fun hasValidVideoSurfaces(): Boolean =
            videoView?.holder?.surface?.isValid == true && subtitleView?.holder?.surface?.isValid == true

        private fun videoSizeChanged(size: Pair<Int, Int>, previous: PlaybackSessionState): Boolean =
            size.first != previous.videoWidth || size.second != previous.videoHeight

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
            if (previous.status == PlaybackStatus.ERROR || ignoreNativeEvent(session, event.type)) return
            if (!applyPendingStart(session, event.type)) return
            val reportedTime =
                if (event.type == MediaPlayer.Event.TimeChanged) {
                    lastTimeChangedElapsedMs = SystemClock.elapsedRealtime()
                    event.timeChanged.takeIf { it >= 0L } ?: session.time
                } else {
                    null
                }
            val next = eventState(session, event, previous, reportedTime) ?: return
            val preview = pausedSeekMs
            current.value =
                when {
                    preview != null && !playRequested -> pausedSeekState(session, event, next, preview)
                    activeSeekGuard.isActive && playRequested -> guardedSeekState(session, event, next, reportedTime)
                    else -> confirmedOutputState(session, event, previous, next, reportedTime)
                }
        }

        private fun ignoreNativeEvent(
            session: MediaPlayer,
            eventType: Int,
        ): Boolean {
            // 单帧覆盖层期间由应用层掌握时钟。恢复已保存位置需要重新接收原生事件。
            val ownsFrame = showingSingleFrame || frameStepModeActive
            val waitingForResume = pendingStartMs != 0L || awaitingStartOutputMs != null
            if (!ownsFrame || waitingForResume || eventType !in FRAME_STEP_BLOCKED_EVENTS) return false
            if (!playRequested && eventType == MediaPlayer.Event.Playing && session.isPlaying) session.pause()
            return true
        }

        private fun applyPendingStart(
            session: MediaPlayer,
            eventType: Int,
        ): Boolean {
            val target = pendingStartMs
            if (target <= 0L) return true
            if (session.isSeekable && eventType in STARTUP_SEEK_EVENTS) {
                pendingStartMs = 0L
                recordOutput(session)
                if (session.setTime(target, false) < 0) {
                    resumeUnavailable()
                    return false
                }
                awaitingStartOutputMs = target
            } else if (!session.isSeekable && eventType == MediaPlayer.Event.TimeChanged && session.time > RESUME_SEEK_WAIT_MS) {
                resumeUnavailable()
                return false
            }
            return true
        }

        private fun eventState(
            session: MediaPlayer,
            event: MediaPlayer.Event,
            previous: PlaybackSessionState,
            reportedTime: Long?,
        ): PlaybackSessionState? =
            when (event.type) {
                MediaPlayer.Event.Playing -> playingState(session, previous)
                MediaPlayer.Event.Paused -> previous.copy(status = PlaybackStatus.PAUSED)
                MediaPlayer.Event.Buffering -> bufferingState(session, event.buffering, previous)
                MediaPlayer.Event.LengthChanged -> previous.copy(durationMs = event.lengthChanged.coerceAtLeast(0))
                MediaPlayer.Event.TimeChanged -> timeChangedState(session, previous, checkNotNull(reportedTime))
                MediaPlayer.Event.PositionChanged -> positionChangedState(session, event.positionChanged, previous)
                MediaPlayer.Event.SeekableChanged -> previous.copy(seekable = event.seekable && input?.exact == true)
                MediaPlayer.Event.Vout -> {
                    if (event.voutCount > 0) setScale(videoScale)
                    null
                }

                MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted, MediaPlayer.Event.ESSelected -> {
                    onTracksChanged(session)
                    null
                }

                MediaPlayer.Event.EndReached -> {
                    activeSeekGuard.clear()
                    previous.copy(status = PlaybackStatus.COMPLETED)
                }

                MediaPlayer.Event.EncounteredError -> {
                    activeSeekGuard.clear()
                    failed()
                    null
                }

                else -> null
            }

        private fun playingState(
            session: MediaPlayer,
            previous: PlaybackSessionState,
        ): PlaybackSessionState? {
            if (!playRequested) {
                if (initialPausedPositionMs != null || pendingStartMs > 0L || awaitingStartOutputMs != null) {
                    if (initialPausedPositionMs == null) {
                        initialPausedPositionMs = pendingStartMs.takeIf { it > 0L } ?: awaitingStartOutputMs
                    }
                    if (session.isPlaying) session.pause()
                } else if (session.isPlaying) {
                    pauseSession(session)
                }
                return null
            }
            if (audioOnly) {
                selectedVideoId = selectedVideoId ?: session.getSelectedTrack(IMedia.Track.Type.Video)?.id
                videoDisabledForBackground = true
                session.setVideoTrackEnabled(false)
            }
            restoreControls(session)
            return previous.copy(status = PlaybackStatus.PLAYING, buffering = BUFFERING_COMPLETE_PERCENT)
        }

        private fun bufferingState(
            session: MediaPlayer,
            percent: Float,
            previous: PlaybackSessionState,
        ): PlaybackSessionState {
            val complete = percent >= BUFFERING_COMPLETE_PERCENT
            if (activeSeekGuard.isActive) {
                activeSeekGuard.onBuffering(percent)
                if (complete && !seekBaselineResetAfterBuffer) {
                    seekBaselineResetAfterBuffer = true
                    refreshOutputBaseline(session)
                }
            }
            val resuming = complete && previous.status == PlaybackStatus.BUFFERING && playRequested
            val status =
                when {
                    percent < BUFFERING_COMPLETE_PERCENT && previous.status != PlaybackStatus.PAUSED -> PlaybackStatus.BUFFERING
                    resuming && (videoView != null || audioOnly) && session.isPlaying -> PlaybackStatus.PLAYING
                    else -> previous.status
                }
            val position = if (activeSeekGuard.isActive) activeSeekGuard.targetMs else previous.positionMs
            return previous.copy(status = status, buffering = percent, positionMs = position)
        }

        private fun timeChangedState(
            session: MediaPlayer,
            previous: PlaybackSessionState,
            reported: Long,
        ): PlaybackSessionState {
            val duration = if (previous.durationMs > 0L) previous.durationMs else maxOf(0L, session.length)
            val status =
                if (playRequested && (previous.status == PlaybackStatus.PLAYING || session.isPlaying)) {
                    PlaybackStatus.PLAYING
                } else {
                    previous.status
                }
            val position = if (staticNativePause() || reported < 0L) previous.positionMs else reported
            return previous.copy(positionMs = position, durationMs = duration, status = status)
        }

        private fun positionChangedState(
            session: MediaPlayer,
            fraction: Float,
            previous: PlaybackSessionState,
        ): PlaybackSessionState? {
            if (activeSeekGuard.isActive) {
                current.value = previous.copy(positionMs = activeSeekGuard.targetMs)
                return null
            }
            if (staticNativePause()) return null
            // 正常播放由 TimeChanged 驱动。忽略微小位置抖动可避免高频 JNI 调用。
            val trackingTime = previous.status == PlaybackStatus.PLAYING && previous.durationMs > 0L
            if (trackingTime && pendingStartMs == 0L && awaitingStartOutputMs == null) {
                val approxMs = (fraction * previous.durationMs).toLong()
                if (abs(approxMs - previous.positionMs) < NATIVE_POSITION_TOLERANCE_MS) return null
            }
            return previous.copy(
                positionMs = session.time.takeIf { it >= 0 } ?: previous.positionMs,
                durationMs = maxOf(previous.durationMs, session.length),
                status = if (playRequested && session.isPlaying) PlaybackStatus.PLAYING else previous.status,
            )
        }

        private fun staticNativePause() =
            !playRequested && pausedSeekMs == null && pendingStartMs == 0L && awaitingStartOutputMs == null

        private fun pausedSeekState(
            session: MediaPlayer,
            event: MediaPlayer.Event,
            next: PlaybackSessionState,
            preview: Long,
        ): PlaybackSessionState {
            // 暂停定位后旧的 Buffering(100) 可能先于解码输出。确认新帧之后再保存进度。
            val nativeOutputVisible = !frameStepModeActive && !showingSingleFrame
            if (nativeOutputVisible && (event.type == MediaPlayer.Event.Paused || event.bufferingComplete()) && recordOutput(session)) {
                val landed = session.time.takeIf { it >= 0L && abs(it - preview) <= NATIVE_POSITION_TOLERANCE_MS } ?: preview
                pausedSeekMs = null
                return next.copy(status = PlaybackStatus.PAUSED, positionMs = landed, confirmedPositionMs = landed)
            }
            return next.copy(positionMs = preview)
        }

        private fun guardedSeekState(
            session: MediaPlayer,
            event: MediaPlayer.Event,
            next: PlaybackSessionState,
            reportedTime: Long?,
        ): PlaybackSessionState {
            val now = SystemClock.elapsedRealtime()
            val time = reportedTime ?: session.time
            val clockChanged = event.type == MediaPlayer.Event.TimeChanged
            val hasOutput =
                activeSeekGuard.isReadyForOutputConfirmation(now) &&
                    (clockChanged || event.bufferingComplete()) &&
                    pendingStartMs == 0L && recordOutput(session)
            val resolved =
                if (time >= 0L && (clockChanged || hasOutput)) {
                    activeSeekGuard.resolveTimeChanged(time, hasOutput, now)
                } else {
                    activeSeekGuard.targetMs
                }
            return if (activeSeekGuard.isActive) {
                next.copy(positionMs = resolved)
            } else {
                next.copy(positionMs = resolved, confirmedPositionMs = resolved)
            }
        }

        private fun confirmedOutputState(
            session: MediaPlayer,
            event: MediaPlayer.Event,
            previous: PlaybackSessionState,
            next: PlaybackSessionState,
            reportedTime: Long?,
        ): PlaybackSessionState {
            if (event.type == MediaPlayer.Event.TimeChanged || event.type == MediaPlayer.Event.Paused || event.bufferingComplete()) {
                val time = reportedTime ?: session.time
                if (time >= 0 && pendingStartMs == 0L && recordOutput(session)) {
                    val target = awaitingStartOutputMs
                    if (target == null || time + NATIVE_POSITION_TOLERANCE_MS >= target) {
                        awaitingStartOutputMs = null
                        val confirmed = if (!playRequested && pausedSeekMs == null && target == null) previous.positionMs else time
                        return next.copy(positionMs = confirmed, confirmedPositionMs = confirmed)
                    }
                }
            }
            val waitingForResume = pendingStartMs > 0 || awaitingStartOutputMs != null
            return if (waitingForResume) next.copy(positionMs = previous.positionMs) else next
        }

        private fun MediaPlayer.Event.bufferingComplete() = type == MediaPlayer.Event.Buffering && buffering >= BUFFERING_COMPLETE_PERCENT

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
            suspendedPositionMs = null
            suspendedFrameUs = null
            rewindSuspendedInput = false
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
            val switchTimeUs = pausedVideoSwitchTimeUs ?: suspendedFrameUs
            pausedVideoSwitchTimeUs = null
            suspendedFrameUs = null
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
            when {
                wasSingleFrame && (!moved || !wasRevealed) && switchTimeUs == null -> resumeNativePause(displayed, desiredStretch)
                wasSingleFrame || switchTimeUs != null -> resumeFromPreview(switchTimeUs ?: displayed, desiredStretch)
                else -> {
                    releasePreview()
                    playRequested = true
                    if (videoView != null || audioOnly) player?.play()
                }
            }
        }

        private fun resumeNativePause(displayed: Long?, desiredStretch: Boolean) {
            frames.reset()
            showingSingleFrame = false
            releasePreview()
            val session = player
            if (session != null && appliedTimeStretch == desiredStretch) {
                playRequested = true
                if (videoView != null || audioOnly) session.play()
                current.value = current.value.copy(status = PlaybackStatus.PLAYING)
            } else {
                val resume = displayed?.div(MICROS_PER_MILLISECOND) ?: current.value.positionMs
                current.value = current.value.copy(status = PlaybackStatus.OPENING)
                startPlayer(resume, paused = false)
            }
        }

        private fun resumeFromPreview(targetUs: Long?, desiredStretch: Boolean) {
            frames.reset()
            val targetMs = targetUs?.div(MICROS_PER_MILLISECOND) ?: current.value.positionMs
            val nextPts = targetUs?.let { pts -> windowPts.firstOrNull { it > pts } }
            val seekMs = targetUs?.let { calibratedFrameSeekMs(it, nextPts) } ?: targetMs
            val session = player
            if (session != null && appliedTimeStretch == desiredStretch) {
                // 保留静态画面遮住底层，待 VLC 完成缓冲并输出新位置首帧后再揭开。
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
                if (activeSeekTarget != null) pausedSeekMs = activeSeekTarget
                val confirmed =
                    resolvePausedConfirmedPositionMs(
                        previousConfirmedMs = current.value.confirmedPositionMs,
                        pausePositionMs = pausePos,
                        hasActiveUnconfirmedSeek = activeSeekTarget != null,
                    )
                current.value =
                    current.value.copy(
                        status = PlaybackStatus.PAUSED,
                        positionMs = pausePos,
                        confirmedPositionMs = confirmed,
                        preparingPausedFrame = false,
                    )
            }
        }

        private fun pauseSession(
            session: MediaPlayer,
            seekTargetMs: Long? = null,
        ) {
            session.pause()
            val settleDeadline = SystemClock.elapsedRealtime() + PAUSE_SYNC_SETTLE_MAX_MS
            while (session.isPlaying && SystemClock.elapsedRealtime() < settleDeadline) {
                Thread.sleep(2L)
            }
            if (!audioOnly && videoView?.holder?.surface?.isValid == true) {
                // 等待 VLC RenderPicture 中最长 VOUT_REDISPLAY_DELAY (80ms) 的在途帧提交上屏并越过 VSync 合成。
                val baselinePictures = readMediaStats(session)?.displayedPictures ?: lastDisplayedPictures
                val drainDeadline = SystemClock.elapsedRealtime() + PAUSE_VOUT_DRAIN_MS
                while (SystemClock.elapsedRealtime() < drainDeadline) {
                    val currentPictures = readMediaStats(session)?.displayedPictures ?: baselinePictures
                    if (currentPictures > baselinePictures) break
                    Thread.sleep(NATIVE_PAUSE_POLL_INTERVAL_MS)
                }
                Thread.sleep(PAUSE_VSYNC_SETTLE_MS)
            }
            val pausePos = seekTargetMs ?: session.time.takeIf { it >= 0L } ?: current.value.positionMs
            initialPausedPositionMs = pausePos
            if (seekTargetMs != null) pausedSeekMs = seekTargetMs
            restorePausedFrameOnSurface = false
            val confirmed =
                resolvePausedConfirmedPositionMs(
                    previousConfirmedMs = current.value.confirmedPositionMs,
                    pausePositionMs = pausePos,
                    hasActiveUnconfirmedSeek = seekTargetMs != null,
                )
            current.value =
                current.value.copy(
                    status = PlaybackStatus.PAUSED,
                    positionMs = pausePos,
                    confirmedPositionMs = confirmed,
                    preparingPausedFrame = false,
                )
            if (seekTargetMs == null) restoreCaptionAtPause(pausePos)
        }

        private fun restoreCaptionAtPause(positionMs: Long) {
            val sourceInput = input ?: return
            if (!canRestoreCaptionAtPause(sourceInput)) return
            val track = current.value.subtitleTracks.firstOrNull { it.selected && !it.external } ?: return
            // VLC 暂停时改用暂停时钟绘制字幕。在相接对白切换处，此时钟可能没有覆盖实际留在屏幕上的帧。
            // 为能从 Matroska 索引确认对白的画面复用逐帧渲染，主播放器继续停在原位置。
            frameRequest?.cancel()
            val job =
                previewScope.launch(start = CoroutineStart.LAZY) {
                    var thumbnail: Bitmap? = null
                    var mask: Bitmap? = null
                    var rendered = false
                    try {
                        withOperationFailure(
                            recover = { _ ->
                                // 原生暂停画面仍可用，额外的字幕恢复失败时继续显示它。
                            },
                        ) {
                            thumbnail = captureVisibleVideoThumbnail() ?: return@launch
                            val anchorUs = resolveInitialFrameAnchor(positionMs, null, thumbnail, requirePixelMatch = true) ?: return@launch
                            val delayUs = subtitleDelay
                            val timeUs = anchorUs - delayUs
                            if (timeUs < 0) return@launch
                            val cue = withContext(io) { sourceInput.indexedCaption(track.id, timeUs) } ?: return@launch
                            if (cue.text.isEmpty()) return@launch
                            val preparedCaption = capturePausedCaption(track.id, anchorUs, cue) ?: return@launch
                            mask = preparedCaption
                            if (!matchesPausedSubtitle(track.id, delayUs)) return@launch
                            rendered = frames.showAt(anchorUs) { target ->
                                target == anchorUs && renderPausedFrame(target, preparedCaption)
                            }
                            if (rendered && !matchesPausedSubtitle(track.id, delayUs)) refreshPausedSubtitles()
                        }
                    } finally {
                        thumbnail?.recycle()
                        mask?.recycle()
                        if (frameRequest === coroutineContext.job) {
                            if (!rendered && frames.presented == null) {
                                releasePreview()
                                showingSingleFrame = false
                            }
                            current.value = current.value.copy(preparingPausedFrame = false)
                        }
                    }
                }
            frameRequest = job
            pauseCaptionRequest = job
            current.value = current.value.copy(preparingPausedFrame = true)
            job.invokeOnCompletion {
                if (pauseCaptionRequest === job) pauseCaptionRequest = null
                if (frameRequest === job) frameRequest = null
            }
            job.start()
        }

        private fun canRestoreCaptionAtPause(source: PlaybackInput): Boolean {
            val supportedVideo = source.containerMime == "video/x-matroska" && !source.hdrSource && !audioOnly
            val nativePause = !frameStepModeActive && !showingSingleFrame
            return supportedVideo && nativePause && canStep && hasValidVideoSurfaces()
        }

        private fun matchesPausedSubtitle(trackId: String, delayUs: Long): Boolean =
            subtitleDelay == delayUs && currentPausedSubtitle() == trackId

        /**
         * 取消在途逐帧请求后执行定位。播放中屏蔽旧时钟回跳，暂停时刷新已显示的覆盖层或逐帧查看画面。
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
            val hasFramePreview = frameStepModeActive || pausedLayer?.isRevealed == true
            if (!hasFramePreview || videoView == null || audioOnly || !canStep) return
            steppedFromPauseAnchor = true
            showPausedFrame(time * MICROS_PER_MILLISECOND + PAUSED_FRAME_TOLERANCE_US)
        }

        private fun showPausedFrame(
            timeUs: Long,
            restoringVideoOutput: Boolean = false,
        ) {
            restorePausedFrameOnSurface = false
            frameRequest?.cancel()
            current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = true)
            val job =
                previewScope.launch {
                    val rendered =
                        withOperationFailure(
                            recover = { _ ->
                                false
                            },
                        ) {
                            frames.showAt(timeUs)
                        }
                    if (rendered) {
                        pausedSeekMs = null
                        if (restoringVideoOutput) {
                            steppedFromPauseAnchor = true
                            suspendedFrameUs = null
                        }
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

        private fun ensurePausedRenderer(): PausedFrameRenderer? = pausedRenderer ?: createPausedRenderer()

        private fun createPausedRenderer(): PausedFrameRenderer? {
            val source = openedSource ?: return null
            val sourceInput = input ?: return null
            val view = videoView?.takeIf { it.holder.surface.isValid } ?: return null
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
        ): Boolean = renderPausedFrame(target)

        private suspend fun renderPausedFrame(
            target: Long,
            preparedCaption: Bitmap? = null,
        ): Boolean {
            if (videoView?.holder?.surface?.isValid != true) return false
            val renderer = ensurePausedRenderer() ?: return false
            val dimensions =
                if (preparePausedFrame(renderer, target)) revealPausedFrame(renderer, preparedCaption) else null
            if (dimensions == null) return false
            pausedTargetUs = target
            if (preparedCaption == null) refreshPausedSubtitles()
            val sameRenderer = renderer === pausedRenderer
            if (sameRenderer) updatePresentedFrame(target, dimensions)
            return sameRenderer
        }

        private suspend fun preparePausedFrame(renderer: PausedFrameRenderer, target: Long): Boolean {
            // 确保当前帧前后均有样本时间表，驱动预载器双向预读。
            if (target !in sampleWindow || (target + FORWARD_SAMPLE_WINDOW_US).coerceAtMost(durationUs) !in sampleWindow) {
                samples(
                    (target - SAMPLE_PROBE_RADIUS_US).coerceAtLeast(0L),
                    (target + SAMPLE_PROBE_RADIUS_US).coerceAtMost(durationUs + 1L),
                )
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
            return true
        }

        private suspend fun revealPausedFrame(renderer: PausedFrameRenderer, caption: Bitmap?): PixelDimensions? {
            val layer = pausedLayer ?: return null
            val stateWidth = current.value.videoWidth
            val stateHeight = current.value.videoHeight
            val (revealWidth, revealHeight) =
                if (stateWidth > 0 && stateHeight > 0) stateWidth to stateHeight else renderer.decodedVideoSize ?: (0 to 0)
            if (!layer.isRevealed && !layer.reveal(revealWidth, revealHeight, videoScale, caption)) {
                releasePreview()
                showingSingleFrame = false
                return null
            }
            return PixelDimensions(revealWidth, revealHeight)
        }

        private fun updatePresentedFrame(target: Long, dimensions: PixelDimensions) {
            current.value =
                current.value.copy(
                    positionMs = target / MICROS_PER_MILLISECOND,
                    confirmedPositionMs = target / MICROS_PER_MILLISECOND,
                    status = PlaybackStatus.PAUSED,
                    preparingPausedFrame = false,
                    videoWidth = if (current.value.videoWidth > 0) current.value.videoWidth else dimensions.width,
                    videoHeight = if (current.value.videoHeight > 0) current.value.videoHeight else dimensions.height,
                )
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
                pauseBeforeStepping()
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
                val existingPresented = frames.presented?.takeIf { pausedLayer?.isRevealed == true }
                if (frameStepModeActive && existingPresented != null) {
                    return@coroutineScope frames.bindInitialAnchor(existingPresented)
                }
                val optionalCaption = pauseCaptionRequest
                optionalCaption?.cancel()
                if (optionalCaption != null && existingPresented == null) {
                    releasePreview()
                    showingSingleFrame = false
                }
                val pendingFrame = frameRequest?.takeUnless { it === optionalCaption }
                val request = coroutineContext.job
                frameRequest = request
                frameStepModeActive = true
                steppedFromPauseAnchor = false
                val entryMs = pausedSeekMs ?: initialPausedPositionMs ?: current.value.positionMs
                entryPausedPositionMs = entryMs
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, positionMs = entryMs, preparingPausedFrame = true)
                resolveFrameStepRequest(request, pendingFrame, entryMs)
            }

        private suspend fun resolveFrameStepRequest(request: Job, pendingFrame: Job?, entryMs: Long): FrameStepResult {
            var screenThumb: Bitmap? = null
            return try {
                pendingFrame?.join()
                val awaitingInitialStart = pendingStartMs > 0L || awaitingStartOutputMs != null
                val presented = frames.presented?.takeIf { pausedLayer?.isRevealed == true }
                // 直接对纯净的视频 SurfaceView 截帧，避免顶底黑色控制层遮罩干扰像素锚点匹配。
                if (presented == null && !awaitingInitialStart) {
                    screenThumb = captureVisibleVideoThumbnail()
                }
                val exactSwitchUs = pausedVideoSwitchTimeUs ?: presented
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
                    return FrameStepResult.Unavailable(
                        FrameStepDirection.FORWARD,
                        FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED,
                    )
                }
                preloadFrameStepAnchor(anchorUs, entryMs)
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

        private suspend fun pauseBeforeStepping() {
            if (playRequested || player?.isPlaying == true) {
                pause()
                val deadline = SystemClock.elapsedRealtime() + PAUSE_SETTLE_TIMEOUT_MS
                while (player?.isPlaying == true && SystemClock.elapsedRealtime() < deadline) {
                    delay(10.milliseconds)
                }
            }
        }

        private suspend fun preloadFrameStepAnchor(anchorUs: Long, entryMs: Long): FrameStepResult {
            val renderer = ensurePausedRenderer()
            if (renderer == null || !renderer.prepareInitialPreload(anchorUs, windowPts)) {
                frameStepModeActive = false
                releasePreview()
                showingSingleFrame = false
                current.value = current.value.copy(status = PlaybackStatus.PAUSED, preparingPausedFrame = false)
                return FrameStepResult.Unavailable(
                    FrameStepDirection.FORWARD,
                    FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED,
                )
            }
            initialFrameAnchorUs = anchorUs
            return frames.bindInitialAnchor(anchorUs).also { result ->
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
            requirePixelMatch: Boolean = false,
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
            val defaultAnchor =
                if (exactTimeUs != null) {
                    localSamples.lastOrNull { it <= exactTimeUs } ?: localSamples.firstOrNull()
                } else {
                    resolvePauseAnchorPtsUs(localSamples, baseMs, duration)
                } ?: return null
            val fallback = defaultAnchor.takeUnless { requirePixelMatch }
            if (screenThumb == null || exactTimeUs != null) return fallback
            val fullList = windowPts.ifEmpty { localSamples }
            return refineFrameAnchor(defaultAnchor, fullList, screenThumb, requirePixelMatch)
        }

        private suspend fun refineFrameAnchor(
            defaultAnchor: Long,
            fullList: List<Long>,
            screenThumb: Bitmap,
            requirePixelMatch: Boolean,
        ): Long? {
            val fallback = defaultAnchor.takeUnless { requirePixelMatch }
            val candidates = frameAnchorCandidates(defaultAnchor, fullList)
            if (candidates.size <= 1) return fallback
            val renderer = ensurePausedRenderer() ?: return fallback
            return renderer.resolveInitialAnchor(candidates, defaultAnchor, fullList, screenThumb, requirePixelMatch)
        }

        private fun frameAnchorCandidates(defaultAnchor: Long, fullList: List<Long>): List<Long> {
            val idx = fullList.indexOf(defaultAnchor)
            if (idx < 0) return emptyList()
            val lookbackByTimeIdx = fullList.indexOfFirst { it >= defaultAnchor - CALIBRATION_LOOKBACK_US }
            val minFromIdx = (idx - CALIBRATION_MAX_BACKWARD_FRAMES).coerceAtLeast(0)
            val fromIdx =
                minOf(
                    if (lookbackByTimeIdx >= 0) lookbackByTimeIdx else idx,
                    idx - CALIBRATION_MIN_BACKWARD_FRAMES,
                ).coerceIn(minFromIdx, idx)
            val lookaheadByTimeIdx = fullList.indexOfLast { it <= defaultAnchor + CALIBRATION_LOOKAHEAD_US }
            val maxToIdx = (idx + CALIBRATION_MAX_FORWARD_FRAMES).coerceAtMost(fullList.lastIndex)
            val toIdx =
                maxOf(
                    if (lookaheadByTimeIdx >= 0) lookaheadByTimeIdx else idx,
                    idx + CALIBRATION_MIN_FORWARD_FRAMES,
                ).coerceIn(idx, maxToIdx)
            return fullList.subList(fromIdx, toIdx + 1)
        }

        private suspend fun captureVisibleVideoThumbnail(): Bitmap? {
            val view = videoView ?: return null
            if (!view.isAttachedToWindow || !view.holder.surface.isValid || view.width <= 0 || view.height <= 0) return null
            val surfaceFrame = view.holder.surfaceFrame
            val videoWidth = current.value.videoWidth.takeIf { it > 0 } ?: input?.videoDisplayWidth ?: 0
            val videoHeight = current.value.videoHeight.takeIf { it > 0 } ?: input?.videoDisplayHeight ?: 0
            val cropBounds =
                FrameAnchorCalibrator.computeVideoCaptureBounds(
                    view = PixelDimensions(view.width, view.height),
                    surface = PixelDimensions(surfaceFrame.width(), surfaceFrame.height()),
                    video = PixelDimensions(videoWidth, videoHeight),
                    mode = videoScale,
                )
            val srcRect = cropBounds?.let { Rect(it.left, it.top, it.right, it.bottom) }
            val surfaceCopy =
                requestPixelCopyBitmap { dest, listener, handler ->
                    if (srcRect != null) {
                        PixelCopy.request(view, srcRect, dest, listener, handler)
                    } else {
                        PixelCopy.request(view, dest, listener, handler)
                    }
                }
            if (surfaceCopy != null) {
                if (!isUniformThumbnail(surfaceCopy)) return surfaceCopy
                surfaceCopy.recycle()
            }
            return null
        }

        private suspend fun requestPixelCopyBitmap(
            requestBlock: (Bitmap, PixelCopy.OnPixelCopyFinishedListener, Handler) -> Unit,
        ): Bitmap? {
            val dest = createBitmap(FrameAnchorCalibrator.THUMB_WIDTH, FrameAnchorCalibrator.THUMB_HEIGHT, Bitmap.Config.ARGB_8888)
            val result = CompletableDeferred<Int>()
            val timedOut = AtomicBoolean(false)
            val listener =
                PixelCopy.OnPixelCopyFinishedListener { code ->
                    if (timedOut.get()) {
                        dest.recycle()
                    } else {
                        result.complete(code)
                    }
                }
            try {
                requestBlock(dest, listener, Handler(Looper.getMainLooper()))
            } catch (_: Exception) {
                dest.recycle()
                return null
            }
            val code = withTimeoutOrNull(PIXEL_COPY_TIMEOUT_MS.milliseconds) { result.await() }
            if (code == null) {
                // PixelCopy 无法取消，超时后交由回调收到结果时回收，避免原生层写入已回收位图。
                if (!result.isCompleted) {
                    timedOut.set(true)
                    if (result.isCompleted) dest.recycle()
                } else {
                    dest.recycle()
                }
                return null
            }
            if (code == PixelCopy.SUCCESS) return dest
            dest.recycle()
            return null
        }

        private fun isUniformThumbnail(bitmap: Bitmap): Boolean {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return FrameAnchorCalibrator.isUniformPixels(pixels, bitmap.width, bitmap.height)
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
                    withOperationFailure(
                        recover = { _ ->
                            FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
                        },
                    ) {
                        pendingFrame?.join()
                        frames.step(direction).also {
                            if (it is FrameStepResult.Success) {
                                steppedFromPauseAnchor = it.presentedPtsUs != initialFrameAnchorUs
                                pausedVideoSwitchTimeUs = null
                            }
                        }
                    }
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
            if (speed !in MIN_PLAYBACK_SPEED..MAX_PLAYBACK_SPEED) return false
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
            return showingSingleFrame || restartWithTimeStretch(position, previous)
        }

        private fun restartWithTimeStretch(
            position: Long,
            previous: Boolean?,
        ): Boolean {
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
            softwareVolumePercent = percent.coerceIn(0, MAX_SOFTWARE_VOLUME_PERCENT)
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

        private fun currentPausedSubtitle(): String? =
            if (explicitSubtitle) {
                selectedSubtitleId
            } else {
                current.value.subtitleTracks
                    .firstOrNull { it.selected }
                    ?.id
            }

        private fun refreshPausedSubtitles() {
            captionCapture?.cancel()
            captionCapture = null
            val target = pausedTargetUs ?: return
            val layer = pausedLayer ?: return
            layer.showCaptions(null)
            val track = currentPausedSubtitle() ?: return
            val job =
                previewScope.launch {
                    val mask = capturePausedCaption(track, target)
                    try {
                        if (pausedLayer === layer) layer.showCaptions(mask)
                    } finally {
                        mask?.recycle()
                    }
                }
            captionCapture = job
            job.invokeOnCompletion { if (captionCapture === job) captionCapture = null }
        }

        private suspend fun externalCaptionTimeline(uri: Uri): ExternalSubtitleTimeline? =
            withContext(io) {
                externalTimelines[uri]
                    ?: ExternalSubtitleTimeline.load(context, uri).also { externalTimelines[uri] = it }
            }

        private suspend fun readEmbeddedCaption(external: Uri?, source: PlaybackInput?, track: String, timeUs: Long) =
            if (external == null) withContext(io) { source?.indexedCaption(track, timeUs) } else null

        private suspend fun capturePausedCaption(
            track: String,
            target: Long,
            confirmedCue: IndexedMatroskaCaptions.Sidecar? = null,
        ): Bitmap? {
            val view = videoView ?: return null
            val native = lib ?: return null
            val external = subtitleSelector.externalUri(track)
            val sourceInput = input
            val uri = external ?: sourceInput?.location ?: (openedSource as? MediaSource.LocalVideo)?.playbackUri?.toUri()
            if (uri == null) return null
            val state = current.value
            val timeUs = target - subtitleDelay
            if (timeUs < 0 || (external == null && state.durationMs > 0 && timeUs >= state.durationMs * MICROS_PER_MILLISECOND)) return null
            val factor =
                minOf(
                    1.0,
                    view.width.toDouble() / state.videoWidth,
                    view.height.toDouble() / state.videoHeight,
                    1920.0 / maxOf(state.videoWidth, state.videoHeight),
                )
            val w = (state.videoWidth * factor).roundToInt().coerceAtLeast(1)
            val h = (state.videoHeight * factor).roundToInt().coerceAtLeast(1)
            var sidecarFile: File? = null
            return try {
                withOperationFailure(
                    recover = { failure ->
                        RedactingLogger.w("FrameStep", "无法绘制当前字幕：" + failure.javaClass.simpleName)
                        null
                    },
                ) {
                    val timeline = external?.let { externalCaptionTimeline(it) }
                    if (timeline?.hasActiveCue(timeUs) == false) return@withOperationFailure null
                    val indexed = confirmedCue ?: readEmbeddedCaption(external, sourceInput, track, timeUs)
                    if (indexed?.text?.isEmpty() == true) return@withOperationFailure null

                    suspend fun capture(
                        uri: Uri,
                        id: String?,
                        embedded: Boolean,
                        position: Long,
                        expectCue: Boolean,
                    ) = PausedCaptionMask.capture(
                        context,
                        native,
                        instanceOptions,
                        PausedCaptionMask.Target(view.surfaceControl, w, h),
                        PausedCaptionMask.Request(uri, id, embedded, position, expectCue),
                    )

                    val fromIndex =
                        indexed?.let {
                            try {
                                val file =
                                    withContext(io) {
                                        File.createTempFile("paused-indexed-", "." + it.extension, context.cacheDir).also { file ->
                                            sidecarFile = file
                                            file.writeText(it.text)
                                        }
                                    }
                                capture(Uri.fromFile(file), null, false, it.renderTimeUs, true)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                    if (confirmedCue != null) {
                        fromIndex
                    } else {
                        fromIndex ?: capture(uri, track, external == null, timeUs, timeline != null || indexed != null)
                    }
                }
            } finally {
                sidecarFile?.let { file ->
                    withContext(kotlinx.coroutines.NonCancellable + io) { file.delete() }
                }
            }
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
                        readWatchdogProgress(session)
                    }
                }
            progressWatchdogJob = job
            job.invokeOnCompletion { if (progressWatchdogJob === job) progressWatchdogJob = null }
        }

        private fun readWatchdogProgress(session: MediaPlayer) {
            val previous = current.value
            if (!canPollNativeProgress(previous.status)) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastTimeChangedElapsedMs < PROGRESS_WATCHDOG_SILENCE_MS || !session.isPlaying) return
            val time = session.time
            if (time < 0L) return
            val duration = if (previous.durationMs > 0L) previous.durationMs else maxOf(0L, session.length)
            if (activeSeekGuard.isActive) {
                pollGuardedSeek(session, previous, time, duration, now)
            } else if (recordOutput(session)) {
                val target = awaitingStartOutputMs
                if (target == null || time + NATIVE_POSITION_TOLERANCE_MS >= target) {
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

        private fun canPollNativeProgress(status: PlaybackStatus): Boolean {
            val hasOutput = videoView != null || audioOnly
            val ownsFrame = showingSingleFrame || frameStepModeActive
            val pendingSeek = pendingStartMs != 0L || pausedSeekMs != null
            if (!playRequested || !hasOutput || ownsFrame || pendingSeek) return false
            return status == PlaybackStatus.PLAYING || status == PlaybackStatus.BUFFERING
        }

        private fun pollGuardedSeek(
            session: MediaPlayer,
            previous: PlaybackSessionState,
            time: Long,
            duration: Long,
            now: Long,
        ) {
            if (!activeSeekGuard.isReadyForOutputConfirmation(now) || !recordOutput(session)) return
            val resolved = activeSeekGuard.resolveTimeChanged(time, hasPostBufferOutput = true, nowElapsedMs = now)
            val status =
                if (previous.status == PlaybackStatus.BUFFERING && previous.buffering >= BUFFERING_COMPLETE_PERCENT) {
                    PlaybackStatus.PLAYING
                } else {
                    previous.status
                }
            val next = previous.copy(status = status, durationMs = duration, positionMs = resolved)
            current.value = if (activeSeekGuard.isActive) next else next.copy(confirmedPositionMs = resolved)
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
            suspendedPositionMs = null
            suspendedFrameUs = null
            rewindSuspendedInput = false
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

        /** 逐帧样本预读边距、像素校准窗口与过渡同步等待上限常量。 */
        private companion object {
            const val SAMPLE_PREFETCH_MARGIN_US = 2_500_000L
            const val CALIBRATION_LOOKBACK_US = 220_000L
            const val CALIBRATION_LOOKAHEAD_US = 80_000L
            const val CALIBRATION_MIN_BACKWARD_FRAMES = 6
            const val CALIBRATION_MAX_BACKWARD_FRAMES = 14
            const val CALIBRATION_MIN_FORWARD_FRAMES = 3
            const val CALIBRATION_MAX_FORWARD_FRAMES = 6
            const val PIXEL_COPY_TIMEOUT_MS = 200L
            const val PAUSE_SYNC_SETTLE_MAX_MS = 60L
            const val PAUSE_VOUT_DRAIN_MS = 95L
            const val PAUSE_VSYNC_SETTLE_MS = 24L
            const val PAUSE_SETTLE_TIMEOUT_MS = 180L
            const val RESUME_BUFFER_WAIT_MS = 250L
            const val RESUME_REVEAL_TIMEOUT_MS = 800L
            const val EXIT_FRAME_SETTLE_DELAY_MS = 50L
            const val EXIT_FRAME_SYNC_TIMEOUT_MS = 750L
            const val PROGRESS_WATCHDOG_INTERVAL_MS = 200L
            const val PROGRESS_WATCHDOG_SILENCE_MS = 350L
        }
    }
