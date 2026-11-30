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
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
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
    ) : PlayerEngine {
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
        private var playRequested = false
        private var lastDisplayedPictures = 0L
        private var lastPlayedAudioBuffers = 0L
        private val onLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> resize() }

        override suspend fun open(
            source: MediaSource,
            settings: AppSettings,
            positionMs: Long,
            startPaused: Boolean,
        ) {
            subtitleSelector.reset()
            val opening = ++generation
            releaseSession()
            playRequested = !startPaused
            this.settings = settings
            openedSource = source
            current.value = PlaybackSessionState(PlaybackStatus.OPENING, positionMs = positionMs)
            val prepared = PlaybackInput()
            try {
                withContext(io) {
                    prepared.prepare(context, source, browser) {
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
                startPlayer(positionMs, paused = !playRequested, precise = false)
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
            precise: Boolean,
        ) {
            val input = checkNotNull(input)
            playRequested = !paused
            lastDisplayedPictures = 0L
            lastPlayedAudioBuffers = 0L
            pendingStartMs = if (input.exact) positionMs else 0L
            releaseDecoder()
            val useGles =
                when (settings.advanced.videoRenderer) {
                    VideoRendererOption.AUTO -> input.hdrSource && !hdrDisplay()
                    VideoRendererOption.OPENGL_ES2 -> true
                    VideoRendererOption.ANDROID_SURFACE -> false
                }
            val options =
                arrayListOf(
                    "--avcodec-threads=1",
                    "--no-video-title-show",
                    "--subsdec-encoding=UTF-8",
                    if (useGles) "--vout=gles2,android_display" else "--vout=android_display,gles2",
                )
            val vlc = LibVLC(context, options)
            lib = vlc
            val session = MediaPlayer(vlc)
            player = session
            session.setEventListener { event -> if (player === session) onEvent(session, event) }
            val media = input.fd?.let { Media(vlc, it.fileDescriptor) } ?: Media(vlc, checkNotNull(input.location))
            try {
                val automaticDecoder =
                    input.videoMime?.let { mime ->
                        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                            !codec.isEncoder && codec.isHardwareAccelerated &&
                                !codec.name.contains("goldfish", true) && !codec.name.contains("ranchu", true) &&
                                codec.supportedTypes.any { it.equals(mime, true) }
                        }
                    } ?: true
                val hardware =
                    when (settings.playback.hardwareAcceleration) {
                        HardwareAccelerationMode.DISABLED -> false
                        HardwareAccelerationMode.AUTOMATIC -> automaticDecoder
                        else -> true
                    }
                media.setHWDecoderEnabled(!precise && hardware, false)
                media.addOption(":network-caching=${settings.advanced.networkCachingMs}")
                media.addOption(":no-sub-autodetect-file")
                if (precise) media.addOption(":codec=avcodec,dav1d,all")
                if (paused) media.addOption(":start-paused")
                session.media = media
            } finally {
                media.release()
            }
            attachViews()
            if (videoView != null) session.play()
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

        override fun detach() {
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
            if (pendingStartMs > 0 && session.isSeekable &&
                (
                    event.type == MediaPlayer.Event.SeekableChanged || event.type == MediaPlayer.Event.Playing ||
                        event.type == MediaPlayer.Event.Paused
                )
            ) {
                val target = pendingStartMs
                pendingStartMs = 0
                recordOutput(session)
                session.setTime(target, false)
            }
            val next =
                when (event.type) {
                    MediaPlayer.Event.Playing -> {
                        if (!playRequested) {
                            if (session.isPlaying) session.pause()
                            return
                        }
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
            if (previous.status == PlaybackStatus.ERROR) return
            if (event.type == MediaPlayer.Event.TimeChanged || event.type == MediaPlayer.Event.Paused ||
                (event.type == MediaPlayer.Event.Buffering && event.buffering >= 100f)
            ) {
                val time = session.time
                if (time >= 0 && pendingStartMs == 0L && recordOutput(session)) {
                    current.value = next.copy(positionMs = time, confirmedPositionMs = time)
                    return
                }
            }
            current.value = next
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
                if (videoView == null) {
                    stats.playedAbuffers > lastPlayedAudioBuffers
                } else {
                    stats.displayedPictures > lastDisplayedPictures
                }
            lastDisplayedPictures = stats.displayedPictures
            lastPlayedAudioBuffers = stats.playedAbuffers
            return advanced
        }

        private fun failed() {
            val message = if (openedSource is MediaSource.LanVideo) "共享连接中断，请检查网络后重试" else "无法读取视频，请检查文件及访问权限"
            current.value = current.value.copy(status = PlaybackStatus.ERROR, message = message)
        }

        override fun play() {
            playRequested = true
            player?.play()
        }

        override fun pause() {
            playRequested = false
            if (player?.isPlaying == true) player?.pause()
        }

        /**
         * 仅对可定位的输入请求 VLC 按毫秒定位；暂停时先更新界面位置，保留已确认的输出位置。
         *
         * @param positionMs 请求定位的媒体时刻，单位为毫秒。
         */
        override fun seek(positionMs: Long) {
            if (current.value.seekable) {
                val time = positionMs.coerceIn(0, current.value.durationMs.coerceAtLeast(0))
                val session = player ?: return
                recordOutput(session)
                val accepted = session.setTime(time, settings.playback.fastSeekEnabled)
                if (accepted >= 0 && current.value.status == PlaybackStatus.PAUSED) {
                    current.value = current.value.copy(positionMs = time)
                }
            }
        }

        override fun selectAudio(id: String) {
            if (id == "-1") player?.unselectTrackType(IMedia.Track.Type.Audio) else player?.selectTrack(id)
        }

        override fun selectSubtitle(id: String?) {
            player?.selectTracks(IMedia.Track.Type.Text, id.orEmpty())
        }

        override suspend fun addSubtitle(uri: Uri): String? = player?.let { subtitleSelector.add(it, state, uri) }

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
            input?.stopBridge()
            releaseDecoder()
            input?.close()
            input = null
            playRequested = false
        }

        override fun close() {
            generation++
            detach()
            releaseSession()
        }
    }
