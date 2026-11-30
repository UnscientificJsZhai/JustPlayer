package com.unscientificjszhai.justplayer.player.engine

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.Display
import android.view.SurfaceView
import android.view.View
import androidx.core.net.toUri
import com.unscientificjszhai.justplayer.data.lan.bridge.LoopbackRangeMediaServer
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResolveResumeActionUseCase
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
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
import java.io.Closeable
import java.io.IOException
import javax.inject.Inject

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
        private var audioOnly = false
        private var lastDisplayedPictures = 0L
        private var lastPlayedAudioBuffers = 0L
        private val frames = FrameStepController(this)
        private var frameRequest: Job? = null
        private var pausedRenderer: PausedFrameRenderer? = null
        private var showingSingleFrame = false
        private var lastMediaInfo = ""
        private var sampleWindow: LongRange = LongRange.EMPTY
        private var windowPts: List<Long> = emptyList()
        private var speed = 1f
        private var volume = 100
        private var audioDelay = 0L
        private var subtitleDelay = 0L
        private var videoScale = VideoScaleMode.BEST_FIT
        private var equalizer: EqualizerCurve? = null
        private var selectedAudioId: String? = null
        private var selectedSubtitleId: String? = null
        private var explicitSubtitle = false
        private val externalSubtitles = linkedSetOf<Uri>()
        private val onLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> resize() }

        override suspend fun open(
            source: MediaSource,
            settings: AppSettings,
            positionMs: Long,
            startPaused: Boolean,
        ) {
            frameRequest?.cancel()
            subtitleSelector.reset()
            sampleWindow = LongRange.EMPTY
            windowPts = emptyList()
            lastMediaInfo = ""
            val opening = ++generation
            releaseSession()
            pausedSeekMs = null
            playRequested = !startPaused
            this.settings = settings
            frames.reset()
            showingSingleFrame = false
            val previous = openedSource
            if (previous == null || previous.mediaKey != source.mediaKey ||
                ResolveResumeActionUseCase.replaced(previous.signature, source.signature)
            ) {
                externalSubtitles.clear()
                selectedAudioId = null
                selectedSubtitleId = null
                explicitSubtitle = false
                speed = 1f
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
                    prepared.prepare(context, source, browser, resume = positionMs > 0) {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            if (generation == opening && input === prepared) {
                                pause()
                                failed()
                            }
                        }
                    }
                }
                if (opening != generation) return
                input = prepared
                startPlayer(positionMs, paused = !playRequested)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (generation == opening) failed()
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
            pausedRenderer?.close()
            pausedRenderer = null
            showingSingleFrame = false
            playRequested = !paused
            lastDisplayedPictures = 0L
            lastPlayedAudioBuffers = 0L
            pendingStartMs = positionMs
            awaitingStartOutputMs = null
            if (positionMs > 0 && !input.canResume) {
                resumeUnavailable()
                return
            }
            releaseDecoder()
            if (reopening) input.fd?.let { android.system.Os.lseek(it.fileDescriptor, 0L, android.system.OsConstants.SEEK_SET) }
            val automaticDecoder =
                input.videoMime?.let { mime ->
                    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                        !codec.isEncoder && codec.isHardwareAccelerated &&
                            !codec.name.contains("goldfish", true) && !codec.name.contains("ranchu", true) &&
                            codec.supportedTypes.any { it.equals(mime, true) }
                    }
                } ?: true
            val options =
                VlcEngineOptionsMapper.map(
                    settings = settings,
                    isLan = openedSource is MediaSource.LanVideo,
                    hdrDisplay = hdrDisplay(),
                    precise = false,
                    hdrContent = input.hdrSource || (!input.exact && input.videoMime == null),
                    automaticHardwareAvailable = automaticDecoder,
                )
            val vlc = LibVLC(context, ArrayList(options.instanceOptions))
            lib = vlc
            val session = MediaPlayer(vlc)
            player = session
            session.setEventListener { event -> if (player === session) onEvent(session, event) }
            val media = input.fd?.let { Media(vlc, it.fileDescriptor) } ?: Media(vlc, checkNotNull(input.location))
            try {
                media.setHWDecoderEnabled(options.hardwareEnabled, options.forceHardware)
                options.mediaOptions.forEach(media::addOption)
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
            if (videoView === video && subtitleView === subtitles) return
            detach()
            videoView = video
            subtitleView = subtitles
            subtitles.setZOrderMediaOverlay(true)
            subtitles.holder.setFormat(PixelFormat.TRANSLUCENT)
            video.addOnLayoutChangeListener(onLayout)
            if (showingSingleFrame) {
                restorePausedPlayer()
                return
            }
            attachViews()
            if (current.value.status == PlaybackStatus.OPENING) player?.play()
        }

        private fun attachViews() {
            val vout = player?.vlcVout ?: return
            val video = videoView ?: return
            val subtitles = subtitleView ?: return
            vout.setVideoView(video)
            vout.setSubtitlesView(subtitles)
            resize()
            vout.attachViews()
        }

        private fun resize() {
            val view = videoView ?: return
            if (view.width > 0 && view.height > 0) player?.vlcVout?.setWindowSize(view.width, view.height)
        }

        override fun setAudioOnly(enabled: Boolean) {
            if (audioOnly == enabled) return
            audioOnly = enabled
            if (enabled) {
                detach()
                if (current.value.status == PlaybackStatus.OPENING && playRequested) player?.play()
            }
        }

        override fun detach() {
            frameRequest?.cancel()
            pausedRenderer?.close()
            pausedRenderer = null
            videoView?.removeOnLayoutChangeListener(onLayout)
            player?.vlcVout?.let { if (it.areViewsAttached()) it.detachViews() }
            videoView = null
            subtitleView = null
        }

        private fun tracks(
            session: MediaPlayer,
            type: Int,
        ): List<EngineTrack> =
            session.getTracks(type).orEmpty().map {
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

        private fun onEvent(
            session: MediaPlayer,
            event: MediaPlayer.Event,
        ) {
            val previous = current.value
            if (previous.status == PlaybackStatus.ERROR) return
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
            val next =
                when (event.type) {
                    MediaPlayer.Event.Playing -> {
                        if (!playRequested) {
                            if (session.isPlaying) session.pause()
                            return
                        }
                        if (audioOnly) session.setVideoTrackEnabled(false)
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

                    MediaPlayer.Event.TimeChanged, MediaPlayer.Event.PositionChanged -> {
                        previous.copy(
                            positionMs = session.time.takeIf { it >= 0 } ?: previous.positionMs,
                            durationMs = maxOf(previous.durationMs, session.length),
                            status = if (playRequested && session.isPlaying) PlaybackStatus.PLAYING else previous.status,
                        )
                    }

                    MediaPlayer.Event.SeekableChanged -> {
                        previous.copy(seekable = event.seekable && input?.exact == true)
                    }

                    MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted, MediaPlayer.Event.ESSelected -> {
                        previous.copy(
                            audioTracks = tracks(session, IMedia.Track.Type.Audio),
                            subtitleTracks = tracks(session, IMedia.Track.Type.Text),
                            videoWidth =
                                (session.getSelectedTrack(IMedia.Track.Type.Video) as? IMedia.VideoTrack)?.width ?: previous.videoWidth,
                            videoHeight =
                                (session.getSelectedTrack(IMedia.Track.Type.Video) as? IMedia.VideoTrack)?.height ?: previous.videoHeight,
                        )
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
                val time = session.time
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

        /**
         * 比较前后两次 VLC 输出计数，让进度保存等待实际输出而非仅依据定位时钟。
         *
         * @param session 读取媒体输出统计的 VLC 会话。
         * @return 自上次采样以来是否有新的媒体输出。
         */
        private fun recordOutput(session: MediaPlayer): Boolean {
            val media = session.media ?: return false
            val stats =
                try {
                    media.stats
                } finally {
                    media.release()
                } ?: return false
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
            pause()
            current.value = current.value.copy(status = PlaybackStatus.ERROR, message = "此文件无法恢复到已保存的位置，可选择从头播放。")
        }

        private fun failed() {
            val message = if (openedSource is MediaSource.LanVideo) "共享连接中断，请检查网络后重试" else "无法读取视频，请检查文件及访问权限"
            current.value = current.value.copy(status = PlaybackStatus.ERROR, message = message)
        }

        override fun play() {
            frameRequest?.cancel()
            val displayed = frames.presented
            pausedSeekMs = null
            if (showingSingleFrame) {
                frames.reset()
                val resume = displayed?.let { (it + 999) / 1000 } ?: current.value.positionMs
                current.value = current.value.copy(status = PlaybackStatus.OPENING)
                startPlayer(resume, paused = false)
            } else {
                playRequested = true
                if (videoView != null || audioOnly) player?.play()
            }
        }

        override fun pause() {
            frameRequest?.cancel()
            playRequested = false
            if (player?.isPlaying == true) player?.pause()
        }

        /**
         * 取消在途逐帧请求，然后执行定位；暂停且有视频输出时，尝试显示覆盖目标时刻的实际帧，成功后确认其呈现时间。
         *
         * @param positionMs 请求定位的媒体时刻，单位为毫秒。
         */
        override fun seek(positionMs: Long) {
            frameRequest?.cancel()
            frames.reset()
            if (!current.value.seekable) return
            pendingStartMs = 0
            awaitingStartOutputMs = null
            val time = positionMs.coerceIn(0, current.value.durationMs.coerceAtLeast(0))
            val session = player
            if (session != null) {
                recordOutput(session)
                if (session.setTime(time, settings.playback.fastSeekEnabled) < 0) return
            }
            if (current.value.status != PlaybackStatus.PAUSED) return
            pausedSeekMs = time
            current.value = current.value.copy(positionMs = time)
            if (videoView == null || audioOnly) return
            val job =
                previewScope.launch {
                    val rendered =
                        try {
                            frames.showAt(time * 1000)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                    if (rendered) {
                        pausedSeekMs = null
                    } else if (showingSingleFrame) {
                        startPlayer(time, paused = true)
                    }
                }
            frameRequest = job
            job.invokeOnCompletion { if (frameRequest === job) frameRequest = null }
        }

        override fun selectAudio(id: String) {
            selectedAudioId = id
            restorePausedPlayer()
            if (id == "-1") player?.unselectTrackType(IMedia.Track.Type.Audio) else player?.selectTrack(id)
        }

        override fun selectSubtitle(id: String?) {
            explicitSubtitle = true
            selectedSubtitleId = id
            restorePausedPlayer()
            player?.selectTracks(IMedia.Track.Type.Text, id.orEmpty())
        }

        private fun restorePausedPlayer() {
            if (!showingSingleFrame) return
            frameRequest?.cancel()
            val position = frames.presented?.let { (it + 999) / 1000 } ?: current.value.positionMs
            frames.reset()
            current.value = current.value.copy(status = PlaybackStatus.OPENING)
            startPlayer(position, paused = true)
        }

        override suspend fun addSubtitle(uri: Uri): String? {
            restorePausedPlayer()
            val session = player ?: return null
            val id = subtitleSelector.add(session, state, uri) ?: return null
            externalSubtitles.clear()
            externalSubtitles.add(uri)
            explicitSubtitle = true
            selectedSubtitleId = id
            return id
        }

        override val canStep: Boolean get() = current.value.seekable && input?.exact == true
        override val durationUs: Long get() = current.value.durationMs * 1000

        override fun currentPositionUs(): Long = current.value.positionMs * 1000

        override suspend fun samples(
            start: Long,
            end: Long,
        ): List<Long> {
            val source = openedSource ?: return emptyList()
            val url = input?.location
            if (start in sampleWindow && end - 1 in sampleWindow) return windowPts.filter { it in start until end }
            val lower = (start - 500_000).coerceAtLeast(0)
            val upper = (end + 500_000).coerceAtMost(durationUs + 1)
            val opening = generation
            val times =
                withContext(io) {
                    val extractor = MediaExtractor()
                    try {
                        if (source is MediaSource.LocalVideo) {
                            extractor.setDataSource(context, source.playbackUri.toUri(), null)
                        } else {
                            extractor.setDataSource(checkNotNull(url).toString())
                        }
                        val track =
                            (0 until extractor.trackCount).firstOrNull {
                                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                            } ?: return@withContext emptyList()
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
            if (generation != opening) return emptyList()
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
            val surface = videoView?.holder?.surface ?: return false
            val url = input?.location
            val renderer =
                pausedRenderer ?: run {
                    if (player != null) lastMediaInfo = mediaInfo()
                    releaseDecoder()
                    showingSingleFrame = true
                    PausedFrameRenderer(surface) { extractor ->
                        if (url != null) {
                            extractor.setDataSource(url.toString())
                        } else {
                            val uri = (source as MediaSource.LocalVideo).playbackUri.toUri()
                            context.contentResolver.openFileDescriptor(uri, "r")?.use { extractor.setDataSource(it.fileDescriptor) }
                                ?: throw IOException()
                        }
                    }.also { pausedRenderer = it }
                }
            val success = renderer.show(target)
            if (!success || renderer !== pausedRenderer) return false
            current.value =
                current.value.copy(positionMs = target / 1000, confirmedPositionMs = target / 1000, status = PlaybackStatus.PAUSED)
            return true
        }

        override suspend fun step(direction: FrameStepDirection): FrameStepResult =
            coroutineScope {
                pause()
                val request = coroutineContext.job
                frameRequest = request
                try {
                    frames.step(direction)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)
                } finally {
                    if (frameRequest === request) frameRequest = null
                }
            }

        private fun restoreControls(session: MediaPlayer) {
            session.rate = speed
            session.volume = volume
            session.setAudioDelay(audioDelay)
            session.setSpuDelay(subtitleDelay)
            setScale(videoScale)
            if (equalizer != null) EqualizerManager.apply(session, equalizer)
            selectedAudioId?.let(::selectAudio)
            if (explicitSubtitle) selectSubtitle(selectedSubtitleId)
        }

        override fun setSpeed(speed: Float) {
            this.speed = speed.coerceIn(0.25f, 4f)
            player?.rate = this.speed
        }

        override fun setVolume(percent: Int) {
            volume = percent.coerceIn(0, 200)
            player?.volume = volume
        }

        override fun setAudioDelay(delayUs: Long) {
            audioDelay = delayUs
            player?.setAudioDelay(delayUs)
        }

        override fun setSubtitleDelay(delayUs: Long) {
            subtitleDelay = delayUs
            player?.setSpuDelay(delayUs)
        }

        override fun setEqualizer(curve: EqualizerCurve?) {
            equalizer = curve
            player?.let { EqualizerManager.apply(it, curve) }
        }

        override fun setScale(mode: VideoScaleMode) {
            videoScale = mode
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
            val session = player ?: return lastMediaInfo
            val media = session.media ?: return lastMediaInfo
            try {
                val container =
                    openedSource
                        ?.displayName
                        ?.substringAfterLast('.', "")
                        ?.uppercase()
                        .orEmpty()
                val format = listOfNotNull(container.takeIf { it.isNotBlank() }, "HDR10 · BT.2020 / PQ".takeIf { input?.hdrSource == true })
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
            session?.setEventListener(null)
            if (session?.vlcVout?.areViewsAttached() == true) session.vlcVout.detachViews()
            session?.stop()
            session?.release()
            lib?.release()
            lib = null
        }

        private fun releaseSession() {
            pausedRenderer?.close()
            pausedRenderer = null
            input?.stopBridge()
            releaseDecoder()
            input?.close()
            input = null
            playRequested = false
        }

        override fun close() {
            generation++
            previewScope.cancel()
            detach()
            releaseSession()
        }
    }
