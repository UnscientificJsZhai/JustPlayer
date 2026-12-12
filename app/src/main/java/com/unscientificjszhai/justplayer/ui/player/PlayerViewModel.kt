package com.unscientificjszhai.justplayer.ui.player

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.view.SurfaceView
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.core.withOperationFailure
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.AuthenticationRequired
import com.unscientificjszhai.justplayer.domain.model.ExternalSubtitle
import com.unscientificjszhai.justplayer.domain.model.InvalidSubtitleFormat
import com.unscientificjszhai.justplayer.domain.model.LanAccessIssue
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.MissingExternalSubtitle
import com.unscientificjszhai.justplayer.domain.model.SubtitleScan
import com.unscientificjszhai.justplayer.domain.model.SubtitleTooLarge
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import com.unscientificjszhai.justplayer.domain.repository.ExternalSubtitleRepository
import com.unscientificjszhai.justplayer.domain.repository.MediaSourceResolver
import com.unscientificjszhai.justplayer.domain.repository.PlaybackSessionRecord
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.repository.WatchHistoryRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResolveResumeActionUseCase
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision
import com.unscientificjszhai.justplayer.player.background.AudioSessionActions
import com.unscientificjszhai.justplayer.player.background.BackgroundAudioSession
import com.unscientificjszhai.justplayer.player.background.BackgroundDecision
import com.unscientificjszhai.justplayer.player.background.PipAndBackgroundCoordinator
import com.unscientificjszhai.justplayer.player.engine.EqualizerManager
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import com.unscientificjszhai.justplayer.ui.player.controls.ControlAction
import com.unscientificjszhai.justplayer.ui.player.controls.PlaybackControlCallbacks
import com.unscientificjszhai.justplayer.ui.player.controls.PlaybackControls
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.nio.charset.CharacterCodingException
import java.nio.charset.IllegalCharsetNameException
import java.nio.charset.UnsupportedCharsetException
import javax.inject.Inject
import javax.net.ssl.SSLException
import kotlin.time.Duration.Companion.seconds

/**
 * 描述当前视频、原生播放状态以及可供用户选择的轨道与续播操作。
 *
 * @property source 当前已解析的媒体来源，打开前为空。
 * @property settings 打开当前媒体时采用的全局偏好。
 * @property playback 引擎发布的状态、进度、时长及轨道。
 * @property awaitingPlaybackAfterSwitch 已切换到队列或同目录中的另一项，仍在等待目标视频起播。
 * @property error 阻止正常播放的错误提示资源，无错误时为空。
 * @property notice 不阻断视频播放的提示资源。
 * @property askResumeMs 等待用户确认的上次位置，单位为毫秒，无需询问时为空。
 * @property matches 同目录下与当前视频名匹配的外挂字幕。
 * @property directorySubtitles 同目录下可手动选择的所有支持格式的字幕。
 * @property customSubtitles 用户通过文件选择器或局域网手动加载的外挂字幕列表。
 * @property loadedExternalSubtitles 已加载到播放引擎的外挂字幕键与引擎轨道 ID 映射。
 * @property needsDirectory 是否需要获取当前目录的读取权限才能扫描外挂字幕。
 * @property chosenSubtitle 已应用的字幕选择键，可表示关闭、内置轨或外挂来源。
 * @property chosenExternalTrackId 已确认选中的外挂字幕原生轨道 ID。
 * @property chosenExternalName 已知的外挂字幕显示名称，来源未提供名称时为空。
 * @property lanAccessTarget 需要重新授权或登录的共享文件，可在来源解析前取得。
 */
@Immutable
data class PlayerUiState(
    val source: MediaSource? = null,
    val settings: AppSettings = AppSettings(),
    val playback: PlaybackSessionState = PlaybackSessionState(),
    val awaitingPlaybackAfterSwitch: Boolean = false,
    val error: Int? = null,
    val notice: Int? = null,
    val askResumeMs: Long? = null,
    val matches: List<ExternalSubtitle> = emptyList(),
    val directorySubtitles: List<ExternalSubtitle> = emptyList(),
    val customSubtitles: List<ExternalSubtitle> = emptyList(),
    val loadedExternalSubtitles: Map<String, String> = emptyMap(),
    val needsDirectory: Boolean = false,
    val chosenSubtitle: String? = null,
    val chosenExternalTrackId: String? = null,
    val chosenExternalName: String? = null,
    val lanAccessTarget: LanMediaKey? = null,
) : UiState {
    internal val hasVideoTrackChoice: Boolean
        get() = playback.videoTracks.size > 1

    @get:StringRes
    internal val trackSelectionLabel: Int
        get() = if (hasVideoTrackChoice) R.string.video_audio_subtitles else R.string.audio_subtitles
}

/** 表示当前播放会话收到的播放命令、系统选择结果及生命周期事件。 */
sealed interface PlayerIntent : UiIntent {
    /** 按引擎当前状态暂停、继续或重新播放。 */
    data object TogglePlay : PlayerIntent

    /** 重新解析当前媒体并尝试从可恢复的位置播放。 */
    data object Retry : PlayerIntent

    /** 请求保存当前进度并返回来源页面。 */
    data object Leave : PlayerIntent

    /** 标记播放器已离开前台并保存观看位置。 */
    data object Background : PlayerIntent

    /**
     * 将控制面板或手势产生的操作交给当前播放会话。
     *
     * @property action 待执行的播放控制命令。
     */
    data class Control(
        val action: ControlAction,
    ) : PlayerIntent

    /** 标记播放器再次进入前台，处理尚未完成的窗口返回。 */
    data object Foreground : PlayerIntent

    /** 通知播放器设置或系统选择器已关闭，用于恢复打开前的播放状态。 */
    data object SecondaryActivityReturned : PlayerIntent

    /** 打开应用的全局设置。 */
    data object OpenSettings : PlayerIntent

    /** 请求使用系统文档选择器手动打开字幕文件。 */
    data object PickSubtitleFile : PlayerIntent

    /** 请求使用系统文档选择器手动打开外挂音轨文件。 */
    data object PickAudioFile : PlayerIntent

    /** 请求打开系统所有文件访问权限设置页以解锁本地目录扫描。 */
    data object OpenAllFilesAccess : PlayerIntent

    /** 请求用系统文档树选择器授予当前视频目录的读取权限。 */
    data object PickDirectory : PlayerIntent

    /**
     * 将系统刚授予的目录权限用于重新扫描外挂字幕。
     *
     * @property tree 系统返回的文档树 URI。
     */
    data class GrantDirectory(
        val tree: String,
    ) : PlayerIntent

    /**
     * 确认从历史位置或开头开始播放。
     *
     * @property position 目标时间，单位为毫秒，从头播放时为零。
     */
    data class Resume(
        val position: Long,
    ) : PlayerIntent

    /**
     * 在可定位的当前视频中跳到指定时间。
     *
     * @property position 目标媒体时间，单位为毫秒。
     * @property resumePlayback 定位后是否立即继续播放；暂停态拖动进度时为假以保持暂停。
     */
    data class Seek(
        val position: Long,
        val resumePlayback: Boolean = false,
    ) : PlayerIntent

    /**
     * 切换本次播放使用的视频轨。
     *
     * @property id 目标视频轨的引擎标识。
     */
    data class Video(
        val id: String,
    ) : PlayerIntent

    /**
     * 选择当前媒体中的一条音轨或关闭声音轨道。
     *
     * @property id 引擎音轨标识，关闭音轨时为 -1。
     */
    data class Audio(
        val id: String,
    ) : PlayerIntent

    /**
     * 加载本地或局域网外挂音轨文件并在加载成功后自动切换至该音轨。
     *
     * @property key 本地内容 URI 或编码后的局域网文件键。
     * @property name 已知的外挂音轨文件名，可为空。
     */
    data class ExternalAudio(
        val key: String,
        val name: String? = null,
    ) : PlayerIntent

    /**
     * 卸载已加载的外挂音轨来源；若正在播放则切回默认音轨。
     *
     * @property sourceId 引擎分配的外挂音轨来源标识。
     */
    data class RemoveExternalAudio(
        val sourceId: String,
    ) : PlayerIntent

    /**
     * 选择内置字幕、外挂文件或关闭字幕，并记住用户的显式选择。
     *
     * @property key 选择标识，可为关闭标记、原生轨道键或外挂字幕 URI。
     * @property name 已知的外挂文件显示名，无文件名时为空。
     */
    data class Subtitle(
        val key: String,
        val name: String? = null,
    ) : PlayerIntent

    /**
     * 卸载已加载的外挂字幕；若当前正选中该字幕则关闭字幕显示。
     *
     * @property key 外挂字幕键或引擎外挂轨道标识。
     */
    data class RemoveExternalSubtitle(
        val key: String,
    ) : PlayerIntent
}

/** 由播放页面执行的一次性导航或 Android 文档选择操作。 */
sealed interface PlayerEffect : UiEffect {
    /** 在进度保存后退出播放器。 */
    data object Leave : PlayerEffect

    /** 在保留当前播放会话的同时打开全局设置。 */
    data object OpenSettings : PlayerEffect

    /**
     * 提示本次列表切换已成功打开目标视频。
     *
     * @property title 新视频的显示名称。
     */
    data class PlaylistChanged(
        val title: String,
    ) : PlayerEffect

    /**
     * 在控制层或选择面板已关闭时仍能向用户说明字幕操作失败的原因。
     *
     * @property reason 本次失败的提示文字资源。
     */
    data class SubtitleFailed(
        val reason: Int,
    ) : PlayerEffect

    /**
     * 向用户说明加载外挂音轨失败的原因。
     *
     * @property reason 本次失败的提示文字资源。
     */
    data class AudioFailed(
        val reason: Int,
    ) : PlayerEffect

    /**
     * 通过系统 Toast 向用户展示一次性控制反馈提示。
     *
     * @property message 要展示的字符串资源标识。
     */
    data class ShowToast(
        @param:StringRes val message: Int,
    ) : PlayerEffect

    /** 启动系统文件选择器以选择外挂字幕。 */
    data object PickFile : PlayerEffect

    /** 启动系统文件选择器以选择外挂音轨。 */
    data object PickAudioFile : PlayerEffect

    /** 启动系统所有文件访问权限授权页。 */
    data object OpenAllFilesAccess : PlayerEffect

    /**
     * 启动系统目录授权，并尽量定位到视频所在目录。
     *
     * @property initialUri 传给选择器的初始目录 URI，无法确定时为空。
     */
    data class PickTree(
        val initialUri: Uri?,
    ) : PlayerEffect
}

/**
 * 协调媒体打开、引擎状态、进度写入与字幕选择，并使一次播放会话跨页面重组持续存在。
 *
 * @param savedState 保存播放路由及需要恢复的媒体键。
 * @param context 供播放器控制层读取音量、亮度等系统设置。
 * @param backgroundAudio 连接后台音频服务及媒体会话的桥接对象。
 * @param playlists 提供播放列表、队列和条目存取。
 * @param equalizers 应用均衡器曲线并管理预设。
 * @param engine 解码媒体并发布播放状态的引擎。
 * @param resolver 将媒体键还原为可读的本地或远程来源。
 * @param history 管理观看记录、续播策略及逐片偏好。
 * @param repository 提供打开媒体所用的全局设置。
 * @param subtitles 扫描并准备可交给引擎的字幕文件。
 * @param directories 持久保存视频目录的读取授权。
 * @param appScope 允许最后一次进度写入在页面销毁后继续完成的应用级作用域。
 */
@HiltViewModel
@Suppress("LargeClass") // 同一会话负责媒体替换、播放进度与页面生命周期，保持这些状态的写入顺序。
class PlayerViewModel
    @Inject
    @Suppress("LongParameterList") // 显式声明 Hilt 注入依赖，便于区分各仓库的职责和生命周期。
    constructor(
        private val savedState: SavedStateHandle,
        @ApplicationContext context: Context,
        private val backgroundAudio: BackgroundAudioSession,
        playlists: PlaylistRepository,
        equalizers: EqualizerManager,
        private val engine: PlayerEngine,
        private val resolver: MediaSourceResolver,
        private val history: WatchHistoryRepository,
        private val repository: SettingsRepository,
        private val subtitles: ExternalSubtitleRepository,
        private val directories: AuthorizedDirectoryRepository,
        @param:ApplicationScope private val appScope: CoroutineScope,
    ) : MviViewModel<PlayerUiState, PlayerIntent, PlayerEffect>(PlayerUiState()),
        AudioSessionActions {
        private val initialRoute = runCatching { savedState.toRoute<PlayerRoute>() }.getOrNull()
        private var mediaKey = savedState.get<String>("activeMedia") ?: checkNotNull(initialRoute).mediaKey
        private val initialQueueId =
            savedState.get<Long>("activeQueueId")?.takeIf { it > 0L } ?: initialRoute?.playlistId?.takeIf { it > 0L }
        private val initialQueueItemId =
            savedState.get<Long>("activeQueueItemId")?.takeIf { it > 0L } ?: initialRoute?.playlistItemId?.takeIf { it > 0L }
        private var record: PlaybackSessionRecord? = null
        private var lastPosition = 0L
        private var hasPosition = false
        private var completed = false
        private var leaving = false
        private var inBackground = false
        private var secondaryActivityWasPlaying: Boolean? = null
        private var secondaryActivityReturned = false
        private var videoSurface: java.lang.ref.WeakReference<SurfaceView>? = null
        private var subtitleSurface: java.lang.ref.WeakReference<SurfaceView>? = null
        private var audioOnly = false
        private var manualSubtitle: String? = null
        private var pendingManualSubtitle: Pair<String, String?>? = null
        private var userRequestedSubtitle = false
        private var pendingTrack: String? = null
        private var preferredInternalLanguage: String? = null
        private var subtitleJob: Job? = null
        private var scanJob: Job? = null
        private var lastScan: SubtitleScan? = null
        private var writeJob: Job? = null
        private var openJob: Job? = null
        private var audioJob: Job? = null
        private var announceSwitch = false
        private var hasObservedSettings = false

        private val commands =
            PlaybackControls(
                context,
                engine,
                playlists,
                equalizers,
                viewModelScope,
                callbacks = PlaybackControlCallbacks(
                    mediaChanged = { media, announce ->
                        save()
                        record = null
                        announceSwitch = announce
                        mediaKey = media.mediaKey
                        savedState["activeMedia"] = mediaKey
                        updateState {
                            PlayerUiState(
                                source = media,
                                settings = it.settings,
                                playback = PlaybackSessionState(PlaybackStatus.OPENING),
                                awaitingPlaybackAfterSwitch = true,
                            )
                        }
                        engine.stop()
                        backgroundAudio.changed(this)
                        open()
                    },
                    reopenForLoop = { open(startPosition = 0L) },
                    pauseAndSave = ::pauseAudio,
                    rememberAudio = { delay ->
                        record?.let { current -> enqueueWrite { history.remember(current) { it.copy(audioDelayUs = delay) } } }
                    },
                    rememberSpeed = { speed ->
                        record?.let { current -> enqueueWrite { history.remember(current) { it.copy(playbackSpeed = speed) } } }
                    },
                    rememberBrightness = { recent ->
                        enqueueWrite { repository.update { it.copy(playback = it.playback.copy(recentBrightness = recent)) } }
                    },
                    showToast = { message ->
                        if (!inBackground) sendEffect(PlayerEffect.ShowToast(message))
                    },
                ),
            )
        val controlState = commands.state
        override val mediaTitle: String get() =
            uiState.value.source
                ?.displayName
                .orEmpty()
        override val isPlaying: Boolean get() = engine.state.value.status in setOf(PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING)

        /** 响应系统媒体会话的继续播放命令。 */
        override fun playAudio() {
            if (!leaving && record != null && uiState.value.error == null) engine.play()
        }

        /** 暂停引擎并保存当前位置，供系统通知或后台策略调用。 */
        override fun pauseAudio() {
            engine.pause()
            if (!leaving && record != null && uiState.value.error == null) {
                val snapshot = engine.state.value
                commands.onPlayback(snapshot)
                updateState { it.copy(playback = snapshot) }
            }
            save()
        }

        /** 响应系统媒体会话的结束命令，保存进度并退出当前媒体。 */
        override fun closeAudio() = leave()

        /**
         * 复用当前播放窗口切换到新的媒体键或外部 URI，必要时同步替换关联的播放队列。
         *
         * @param nextMediaKey 目标媒体键或外部内容/文件 URI。
         * @param playlistId 关联的播放列表主键，未指定列表时为负一。
         * @param playlistItemId 当前队列条目的主键，未知时为负一。
         */
        fun openMedia(
            nextMediaKey: String,
            playlistId: Long = -1L,
            playlistItemId: Long = -1L,
        ) {
            if (leaving) return
            val normalizedQueueId = playlistId.takeIf { it > 0L }
            val normalizedItemId = playlistItemId.takeIf { it > 0L }
            val sameMedia =
                mediaKey == nextMediaKey &&
                    controlState.value.queueId == normalizedQueueId &&
                    (normalizedItemId == null || controlState.value.itemId == normalizedItemId)
            if (sameMedia && uiState.value.error == null) return
            save()
            record = null
            announceSwitch = false
            mediaKey = nextMediaKey
            savedState["activeMedia"] = mediaKey
            savedState["activeQueueId"] = playlistId
            savedState["activeQueueItemId"] = playlistItemId
            commands.replaceQueue(playlistId, normalizedItemId)
            updateState {
                PlayerUiState(
                    settings = it.settings,
                    playback = PlaybackSessionState(PlaybackStatus.OPENING),
                )
            }
            engine.stop()
            backgroundAudio.changed(this)
            open()
        }

        /** 在其他任务栈启动新的播放窗口时，保存进度并停止后台音频和解码引擎。 */
        fun closeForReplacement() {
            if (leaving) return
            leaving = true
            backgroundAudio.stop(this)
            openJob?.cancel()
            engine.pause()
            save()
            engine.stop()
        }

        /**
         * 结合锁屏、系统画中画和用户策略，决定暂停、继续音频或申请小窗。
         *
         * @param locked 设备当前是否处于锁屏状态。
         * @param inPip 当前或即将生效的窗口是否为画中画。
         * @param allowPip 这一生命周期回调是否允许发起新的画中画请求。
         * @param enter 尝试进入系统画中画并报告系统是否接受。
         */
        fun background(
            locked: Boolean,
            inPip: Boolean,
            allowPip: Boolean,
            enter: () -> Boolean,
        ) {
            if (secondaryActivityWasPlaying != null) return
            if (leaving) return
            val choice =
                PipAndBackgroundCoordinator.leaving(
                    uiState.value.settings.playback.backgroundAction,
                    isPlaying,
                    locked,
                    inPip,
                    allowPip,
                )
            when (choice) {
                BackgroundDecision.PAUSE -> {
                    backgroundAudio.stop(this)
                    if (locked) engine.setVideoOutputSuspended(true)
                    pauseAudio()
                }

                BackgroundDecision.REQUEST_PIP -> {
                    if (!enter()) pauseAudio()
                }

                BackgroundDecision.CONTINUE_AUDIO -> {
                    if (backgroundAudio.actions !== this && !backgroundAudio.start(this)) {
                        pauseAudio()
                    } else if (!audioOnly) {
                        audioOnly = true
                        engine.setAudioOnly(true)
                    }
                }

                BackgroundDecision.KEEP_PLAYING -> {}

                BackgroundDecision.END_SESSION -> {
                    leave()
                }
            }
        }

        /**
         * 同步系统小窗状态，并在用户关闭小窗时结束会话。
         *
         * @param active 切换后是否处于画中画。
         * @param started 宿主 Activity 是否仍至少处于已启动状态，用于区分展开与关闭。
         */
        fun pipChanged(
            active: Boolean,
            started: Boolean,
        ) {
            commands.pip(active)
            if (PipAndBackgroundCoordinator.pipChanged(active, started) == BackgroundDecision.END_SESSION) leave()
        }

        init {
            initialQueueId?.let { commands.bindInitialQueue(it, initialQueueItemId) }
            viewModelScope.launch {
                controlState.collect { control ->
                    savedState["activeQueueId"] = control.queueId ?: -1L
                    savedState["activeQueueItemId"] = control.itemId ?: -1L
                }
            }
            viewModelScope.launch { engine.state.collect(::onPlayback) }
            viewModelScope.launch { repository.settings.collect(::onSettingsChanged) }
            viewModelScope.launch {
                while (true) {
                    delay(3.seconds)
                    if (engine.state.value.status == PlaybackStatus.PLAYING) save()
                }
            }
            open()
        }

        private fun onSettingsChanged(updated: AppSettings) {
            val previous = uiState.value.settings
            if (hasObservedSettings && previous == updated) return
            hasObservedSettings = true
            updateState { it.copy(settings = updated) }
            commands.dispatch(ControlAction.UpdateSettings(updated))
            engine.updateSettings(updated)
            val subtitlePrefsChanged =
                previous.subtitle.autoLoadExternalSubtitles != updated.subtitle.autoLoadExternalSubtitles ||
                    previous.subtitle.preferredLanguageTag != updated.subtitle.preferredLanguageTag
            if (record != null && subtitlePrefsChanged) {
                scanSubtitles()
            }
        }

        private fun pauseForBackground(): Boolean = inBackground && backgroundAudio.actions !== this && !controlState.value.inPip

        private fun open(
            retry: Boolean = false,
            startPosition: Long? = null,
        ) {
            openJob?.cancel()
            scanJob?.cancel()
            subtitleJob?.cancel()
            openJob =
                viewModelScope.launch {
                    withOperationFailure(
                        recover = { error ->
                            RedactingLogger.w("Player", "无法打开视频", error)
                            backgroundAudio.stop(this@PlayerViewModel)
                            val issue =
                                LanMediaKey.parse(mediaKey)?.let { key ->
                                    LanAccessIssue.from(error, LanLoginTarget(key.relativePath, isFile = true))
                                }
                            reportPlaybackError(
                                PlaybackSessionState(PlaybackStatus.ERROR, lanAccessIssue = issue),
                                R.string.player_open_failed,
                            )
                        },
                    ) {
                        val previous = record
                        val resolved = resolver.resolveWithSiblings(mediaKey)
                        val source = resolved.source
                        val settings = repository.settings.first()
                        writeJob?.join()
                        val next = history.open(source, settings.playback.resumePolicy)
                        val resumingError =
                            retry && previous != null && hasPosition &&
                                !ResolveResumeActionUseCase.replaced(previous.source.signature, next.source.signature)
                        record = next
                        completed = false
                        val decision = next.decision
                        val offset =
                            startPosition ?: if (resumingError) lastPosition else (decision as? ResumeDecision.AutoResume)?.positionMs ?: 0
                        val ask = (decision as? ResumeDecision.AskUser)?.savedPositionMs?.takeIf { startPosition == null && !resumingError }
                        hasPosition = offset > 0
                        lastPosition = offset
                        manualSubtitle = next.memory.explicitSubtitleChoice
                        if (!resumingError) pendingManualSubtitle = null
                        userRequestedSubtitle = false
                        pendingTrack = null
                        preferredInternalLanguage = null
                        lastScan = null
                        updateState {
                            PlayerUiState(
                                source = next.source,
                                settings = settings,
                                playback = PlaybackSessionState(status = PlaybackStatus.OPENING, ioBuffering = true),
                                awaitingPlaybackAfterSwitch = it.awaitingPlaybackAfterSwitch,
                                askResumeMs = ask,
                            )
                        }
                        engine.open(next.source, settings, offset, startPaused = ask != null || pauseForBackground())
                        if (engine.state.value.status == PlaybackStatus.ERROR) return@launch
                        commands.opened(next, settings, resolved.siblings)
                        if (pauseForBackground()) engine.pause()
                        startSubtitles()
                    }
                }
        }

        private fun onPlayback(playback: PlaybackSessionState) {
            if (leaving || record == null) return
            commands.onPlayback(playback)
            val previousPlayback = uiState.value.playback
            val previous = previousPlayback.status
            if (previous != playback.status) backgroundAudio.changed(this)
            val ready = playback.status == PlaybackStatus.PLAYING || playback.status == PlaybackStatus.PAUSED
            if (ready && announceSwitch) {
                announceSwitch = false
                if (!inBackground) sendEffect(PlayerEffect.PlaylistChanged(mediaTitle))
            }
            if (playback.status == PlaybackStatus.ERROR) backgroundAudio.stop(this)
            val confirmed = playback.confirmedPositionMs
            if (confirmed != null && uiState.value.askResumeMs == null) {
                lastPosition = confirmed
                hasPosition = true
            }
            if (playback.status == PlaybackStatus.ERROR) {
                reportPlaybackError(playback, R.string.player_network_or_file_error)
            } else {
                updateState {
                    it.copy(
                        playback = playback,
                        awaitingPlaybackAfterSwitch = it.awaitingPlaybackAfterSwitch && playback.status != PlaybackStatus.PLAYING,
                    )
                }
            }
            val newlyCompleted = playback.status == PlaybackStatus.COMPLETED && !completed
            if (newlyCompleted) {
                if (finishPlayback(playback)) return
            } else if (shouldSavePlayback(playback, previousPlayback)) {
                save()
            }
            if (ready) restoreSubtitleSelection(playback)
        }

        private fun finishPlayback(playback: PlaybackSessionState): Boolean {
            val controls = controlState.value
            if (controls.loop && !controls.stopAfterCurrent && commands.nextAtEnd()) {
                lastPosition = 0L
                hasPosition = false
                completed = false
                record?.let { active -> enqueueWrite { history.save(active, 0L, playback.durationMs, completed = false) } }
                return true
            }
            completed = true
            save()
            return commands.nextAtEnd()
        }

        private fun shouldSavePlayback(
            playback: PlaybackSessionState,
            previous: PlaybackSessionState,
        ): Boolean =
            when (playback.status) {
                PlaybackStatus.ERROR -> previous.status != PlaybackStatus.ERROR
                PlaybackStatus.PAUSED ->
                    previous.status != PlaybackStatus.PAUSED ||
                    playback.confirmedPositionMs != previous.confirmedPositionMs
                else -> false
            }

        private fun restoreSubtitleSelection(playback: PlaybackSessionState) {
            if (playback.subtitleTracks.isNotEmpty()) preferredInternalLanguage?.let(::preferInternal)
            val pending = pendingTrack
            if (pending != null && playback.subtitleTracks.any { pending == "OFF" || it.id == pending }) {
                pendingTrack = null
                engine.selectSubtitle(pending.takeUnless { it == "OFF" })
            }
        }

        private fun reportPlaybackError(
            playback: PlaybackSessionState,
            defaultMessage: Int,
        ) {
            val issue = playback.lanAccessIssue
            val message =
                when (issue) {
                    LanAccessIssue.Permission -> R.string.lan_permission_needed
                    is LanAccessIssue.Login -> R.string.lan_login_failed
                    null -> defaultMessage
                }
            updateState { it.copy(playback = playback, error = message, lanAccessTarget = issue?.let { LanMediaKey.parse(mediaKey) }) }
        }

        /**
         * 将用户和系统事件应用到当前会话，并按需保存进度或发起系统选择。
         *
         * @param intent 需要处理的播放事件。
         */
        override fun dispatch(intent: PlayerIntent) {
            when (intent) {
                is PlayerIntent.Control -> commands.dispatch(intent.action)

                PlayerIntent.TogglePlay -> togglePlayback()

                is PlayerIntent.Seek -> seek(intent.position, intent.resumePlayback)

                is PlayerIntent.Resume -> resumeAt(intent.position)

                PlayerIntent.Retry -> open(retry = true)

                PlayerIntent.Background -> {
                    commands.dispatch(ControlAction.HoldDoubleSpeed(false))
                    commands.onWindowInactive()
                    inBackground = true
                    save()
                }

                PlayerIntent.Foreground -> onForeground()

                PlayerIntent.Leave -> if (controlState.value.locked) commands.dispatch(ControlAction.ShowLocked) else leave()

                is PlayerIntent.Video -> engine.selectVideo(intent.id)

                is PlayerIntent.Audio -> engine.selectAudio(intent.id)

                is PlayerIntent.ExternalAudio -> addExternalAudio(intent.key, intent.name)

                is PlayerIntent.RemoveExternalAudio -> removeExternalAudio(intent.sourceId)

                is PlayerIntent.Subtitle -> selectSubtitle(intent.key, intent.name, persist = true)

                is PlayerIntent.RemoveExternalSubtitle -> removeExternalSubtitle(intent.key)

                PlayerIntent.SecondaryActivityReturned -> {
                    secondaryActivityReturned = true
                    finishSecondaryActivityIfForeground()
                    if (record != null && uiState.value.needsDirectory) scanSubtitles()
                }

                PlayerIntent.OpenSettings -> openSecondaryActivity(PlayerEffect.OpenSettings)

                PlayerIntent.PickSubtitleFile -> openSecondaryActivity(PlayerEffect.PickFile)

                PlayerIntent.PickAudioFile -> openSecondaryActivity(PlayerEffect.PickAudioFile)

                PlayerIntent.OpenAllFilesAccess -> openSecondaryActivity(PlayerEffect.OpenAllFilesAccess)

                PlayerIntent.PickDirectory -> pickSubtitleDirectory()

                is PlayerIntent.GrantDirectory -> grantSubtitleDirectory(intent)
            }
        }

        private fun togglePlayback() {
            when (engine.state.value.status) {
                PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING -> {
                    engine.pause()
                    val snapshot = engine.state.value
                    commands.onPlayback(snapshot)
                    updateState { it.copy(playback = snapshot) }
                    save()
                }

                PlaybackStatus.COMPLETED -> {
                    resumeAt(0)
                }

                PlaybackStatus.PAUSED -> {
                    engine.play()
                    val snapshot = engine.state.value
                    commands.onPlayback(snapshot)
                    updateState { it.copy(playback = snapshot) }
                }

                else -> {}
            }
        }

        private fun onForeground() {
            commands.onWindowActive()
            inBackground = false
            finishSecondaryActivityIfForeground()
            backgroundAudio.stop(this)
            engine.setVideoOutputSuspended(false)
            if (audioOnly) {
                audioOnly = false
                engine.setAudioOnly(false)
                videoSurface?.get()?.let { video -> subtitleSurface?.get()?.let { captions -> engine.attach(video, captions) } }
            }
            if (record != null && uiState.value.needsDirectory) {
                scanSubtitles()
            }
        }

        private fun pickSubtitleDirectory() {
            val identity = (uiState.value.source as? MediaSource.LocalVideo)?.canonicalIdentity
            val initial =
                identity?.let {
                    DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents",
                        it.normalizedVolumeId + ":" + it.normalizedRelativeDir,
                    )
                }
            openSecondaryActivity(PlayerEffect.PickTree(initial))
        }

        private fun grantSubtitleDirectory(intent: PlayerIntent.GrantDirectory) {
            viewModelScope.launch {
                withOperationFailure(
                    recover = { _ ->
                        updateState { it.copy(notice = R.string.subtitle_grant_failed) }
                    },
                ) {
                    directories.add(intent.tree)
                    scanSubtitles()
                }
            }
        }

        private fun openSecondaryActivity(effect: PlayerEffect) {
            if (secondaryActivityWasPlaying != null) return
            secondaryActivityWasPlaying = engine.state.value.status in setOf(PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING)
            secondaryActivityReturned = false
            engine.pause()
            save()
            sendEffect(effect)
        }

        private fun finishSecondaryActivityIfForeground() {
            if (inBackground || !secondaryActivityReturned) return
            val resume = secondaryActivityWasPlaying == true
            secondaryActivityWasPlaying = null
            secondaryActivityReturned = false
            if (resume && !leaving && engine.state.value.status !in setOf(PlaybackStatus.ERROR, PlaybackStatus.COMPLETED)) {
                engine.play()
            }
        }

        private fun resumeAt(position: Long) {
            val current = record ?: return
            if (completed || engine.state.value.status == PlaybackStatus.COMPLETED) {
                open(startPosition = position)
                return
            }
            updateState { it.copy(askResumeMs = null, error = null) }
            if (engine.state.value.seekable) {
                seek(position)
                engine.play()
            } else {
                openJob?.cancel()
                subtitleJob?.cancel()
                openJob =
                    viewModelScope.launch {
                        withOperationFailure(
                            recover = { _ ->
                                updateState { it.copy(error = R.string.player_open_failed) }
                            },
                        ) {
                            engine.open(current.source, uiState.value.settings, position, startPaused = pauseForBackground())
                            startSubtitles()
                        }
                    }
            }
        }

        private fun seek(
            target: Long,
            resumePlayback: Boolean = false,
        ) {
            if (engine.state.value.seekable) {
                val position =
                    target.coerceIn(
                        0,
                        engine.state.value.durationMs
                            .coerceAtLeast(0),
                    )
                if (resumePlayback && controlState.value.frameStepEnabled) {
                    commands.dispatch(ControlAction.ToggleFrameStepMode)
                }
                val keepFrameMode =
                    !resumePlayback &&
                        controlState.value.frameStepEnabled &&
                        engine.state.value.status == PlaybackStatus.PAUSED
                commands.resetFrame(keepMode = keepFrameMode)
                if (completed || engine.state.value.status == PlaybackStatus.COMPLETED) {
                    open(startPosition = position)
                    return
                }
                engine.seek(position)
                if (resumePlayback) engine.play()
                updateState { it.copy(playback = engine.state.value) }
                completed = false
            }
        }

        private fun save(): Job? {
            val current = record ?: return null
            if ((!hasPosition && !completed) || uiState.value.askResumeMs != null) return null
            val position = (controlState.value.frame as? FrameStepResult.Success)?.presentedPtsUs?.div(1000) ?: lastPosition
            val duration = uiState.value.playback.durationMs
            val finished = completed
            return enqueueWrite { history.save(current, position, duration, finished) }
        }

        private fun enqueueWrite(block: suspend () -> Unit): Job {
            val previous = writeJob
            return appScope
                .launch {
                    previous?.join()
                    withOperationFailure(
                        recover = { error ->
                            RedactingLogger.w("Player", "观看记录保存失败", error)
                        },
                    ) {
                        block()
                    }
                }.also { writeJob = it }
        }

        private fun leave() {
            if (leaving) return
            leaving = true
            commands.onWindowInactive()
            backgroundAudio.stop(this)
            openJob?.cancel()
            engine.pause()
            val finalWrite = save() ?: writeJob
            engine.stop()
            viewModelScope.launch {
                finalWrite?.join()
                sendEffect(PlayerEffect.Leave)
            }
        }

        private fun startSubtitles() {
            val pending = pendingManualSubtitle
            if (pending != null) {
                selectSubtitle(pending.first, pending.second, persist = true)
            } else {
                manualSubtitle?.let { selectSubtitle(it, null, persist = false) }
            }
            scanSubtitles()
        }

        private fun scanSubtitles() {
            val current = record ?: return
            val preferences = uiState.value.settings.subtitle
            scanJob?.cancel()
            scanJob =
                viewModelScope.launch {
                    withOperationFailure(
                        recover = { error ->
                            if (manualSubtitle == null && !userRequestedSubtitle) preferInternal(preferences.preferredLanguageTag)
                            subtitleNotice(subtitleFailure(error, remote = current.source is MediaSource.LanVideo, scanning = true))
                        },
                    ) {
                        val scan = subtitles.scan(current.source, preferences.preferredLanguageTag)
                        lastScan = scan
                        updateState {
                            it.copy(
                                matches = scan.matches,
                                directorySubtitles = scan.all,
                                needsDirectory = scan.needsDirectoryPermission,
                            )
                        }
                        if (manualSubtitle != null || userRequestedSubtitle) return@launch
                        applyAutoSubtitleFallback()
                    }
                }
        }

        private fun applyAutoSubtitleFallback() {
            val preferences = uiState.value.settings.subtitle
            val candidate = lastScan?.matches?.firstOrNull().takeIf { preferences.autoLoadExternalSubtitles }
            if (candidate != null) {
                selectSubtitle(candidate.key, candidate.displayName, false)
            } else {
                preferInternal(preferences.preferredLanguageTag)
            }
        }

        private fun handleSubtitleLoadFailure(
            current: PlaybackSessionRecord,
            key: String,
            persist: Boolean,
            reason: Int,
            missing: Boolean = false,
        ) {
            subtitleNotice(reason)
            if (persist) {
                pendingManualSubtitle = null
            } else if (key == manualSubtitle && key != "OFF") {
                manualSubtitle = null
                if (missing) {
                    enqueueWrite { history.remember(current) { it.copy(explicitSubtitleChoice = null) } }
                }
                if (!userRequestedSubtitle) applyAutoSubtitleFallback()
            }
        }

        private fun preferInternal(languageTag: String) {
            preferredInternalLanguage = languageTag
            val choice = preferredInternalSubtitle(engine.state.value.subtitleTracks, languageTag)
            choice?.let {
                preferredInternalLanguage = null
                engine.selectSubtitle(it.id)
            }
        }

        private fun selectSubtitle(
            key: String,
            name: String?,
            persist: Boolean,
        ) {
            val current = record ?: return
            if (persist) {
                userRequestedSubtitle = true
                pendingManualSubtitle = key to name
            }
            subtitleJob?.cancel()
            subtitleJob =
                viewModelScope.launch {
                    withOperationFailure(
                        recover = { error ->
                            handleSubtitleLoadFailure(
                                current,
                                key,
                                persist,
                                subtitleFailure(error, remote = LanMediaKey.parse(key) != null),
                                missing = error is MissingExternalSubtitle,
                            )
                        },
                    ) {
                        pendingTrack = null
                        preferredInternalLanguage = null
                        var externalId: String? = null
                        var resolvedExternalName = name?.takeIf(String::isNotBlank)
                        when {
                            key == "OFF" -> {
                                engine.selectSubtitle(null)
                                pendingTrack = "OFF"
                            }

                            key.startsWith("track:") -> {
                                val id = key.removePrefix("track:")
                                if (engine.state.value.subtitleTracks
                                        .any { it.id == id }
                                ) {
                                    engine.selectSubtitle(id)
                                } else {
                                    pendingTrack = id
                                }
                            }

                            else -> {
                                val loaded = subtitles.load(key, name, uiState.value.settings.subtitle.defaultTextEncoding)
                                resolvedExternalName = resolvedExternalName ?: loaded.displayName.takeIf(String::isNotBlank)
                                externalId = engine.addSubtitle(Uri.fromFile(loaded.file), resolvedExternalName)
                                if (externalId == null) {
                                    handleSubtitleLoadFailure(current, key, persist, R.string.subtitle_engine_failed)
                                    return@launch
                                }
                            }
                        }
                        if (persist) {
                            manualSubtitle = key
                            pendingManualSubtitle = null
                        }
                        updateState { state ->
                            val nextLoaded =
                                if (externalId != null) {
                                    state.loadedExternalSubtitles + (key to externalId)
                                } else {
                                    state.loadedExternalSubtitles
                                }
                            val knownInDirectory = state.directorySubtitles.any { it.key == key }
                            val alreadyInCustom = state.customSubtitles.any { it.key == key }
                            val nextCustom =
                                if (externalId != null && !knownInDirectory && !alreadyInCustom) {
                                    val resolvedName =
                                        resolvedExternalName
                                            ?: state.playback.subtitleTracks.firstOrNull { it.id == externalId }?.label
                                            ?: key.substringAfterLast('/')
                                    state.customSubtitles + ExternalSubtitle(key = key, displayName = resolvedName)
                                } else {
                                    state.customSubtitles
                                }
                            state.copy(
                                chosenSubtitle = key,
                                chosenExternalTrackId = externalId,
                                chosenExternalName = resolvedExternalName,
                                customSubtitles = nextCustom,
                                loadedExternalSubtitles = nextLoaded,
                                notice = null,
                            )
                        }
                        if (persist) enqueueWrite { history.remember(current) { it.copy(explicitSubtitleChoice = key) } }
                    }
                }
        }

        private fun removeExternalSubtitle(key: String) {
            val current = record ?: return
            val state = uiState.value
            val mappedTrackId = state.loadedExternalSubtitles[key]
            val trackId = mappedTrackId ?: key
            engine.removeExternalSubtitle(trackId)
            val wasSelected = state.chosenSubtitle == key || state.chosenExternalTrackId == trackId
            if (wasSelected) {
                userRequestedSubtitle = true
                manualSubtitle = "OFF"
                pendingManualSubtitle = null
                pendingTrack = "OFF"
                engine.selectSubtitle(null)
                enqueueWrite { history.remember(current) { it.copy(explicitSubtitleChoice = "OFF") } }
            }
            updateState { currentUi ->
                val remainingLoaded = currentUi.loadedExternalSubtitles.filterNot { (k, v) -> k == key || v == trackId }
                val remainingCustom = currentUi.customSubtitles.filterNot { it.key == key }
                currentUi.copy(
                    customSubtitles = remainingCustom,
                    loadedExternalSubtitles = remainingLoaded,
                    chosenSubtitle = if (wasSelected) "OFF" else currentUi.chosenSubtitle,
                    chosenExternalTrackId = if (wasSelected) null else currentUi.chosenExternalTrackId,
                    chosenExternalName = if (wasSelected) null else currentUi.chosenExternalName,
                    playback = engine.state.value,
                )
            }
        }

        private fun addExternalAudio(
            key: String,
            name: String?,
        ) {
            if (record == null) return
            audioJob?.cancel()
            audioJob =
                viewModelScope.launch {
                    val trackId =
                        withOperationFailure(recover = { null }) {
                            engine.addExternalAudio(key, name)
                        }
                    if (trackId == null) {
                        updateState { it.copy(notice = R.string.audio_load_failed) }
                        if (!inBackground) sendEffect(PlayerEffect.AudioFailed(R.string.audio_load_failed))
                    } else {
                        updateState { it.copy(notice = null, playback = engine.state.value) }
                    }
                }
        }

        private fun removeExternalAudio(sourceId: String) {
            if (record == null) return
            audioJob?.cancel()
            audioJob =
                viewModelScope.launch {
                    engine.removeExternalAudio(sourceId)
                    updateState { it.copy(playback = engine.state.value) }
                }
        }

        private fun subtitleNotice(reason: Int) {
            updateState { it.copy(notice = reason) }
            if (!inBackground) sendEffect(PlayerEffect.SubtitleFailed(reason))
        }

        private fun subtitleFailure(
            error: Exception,
            remote: Boolean,
            scanning: Boolean = false,
        ): Int =
            when (error) {
                is SecurityException -> {
                    if (remote) R.string.subtitle_lan_access_denied else R.string.subtitle_access_denied
                }

                is AuthenticationRequired -> {
                    R.string.subtitle_login_required
                }

                is SSLException -> {
                    R.string.subtitle_tls_failed
                }

                is FileNotFoundException -> {
                    R.string.subtitle_missing
                }

                is CharacterCodingException, is UnsupportedCharsetException, is IllegalCharsetNameException -> {
                    R.string.subtitle_encoding_failed
                }

                is SubtitleTooLarge -> {
                    R.string.subtitle_too_large
                }

                is InvalidSubtitleFormat -> {
                    R.string.subtitle_invalid_format
                }

                else -> {
                    when {
                        remote && scanning -> R.string.subtitle_remote_scan_failed
                        scanning -> R.string.subtitle_local_scan_failed
                        remote -> R.string.subtitle_remote_read_failed
                        else -> R.string.subtitle_load_failed
                    }
                }
            }

        /**
         * 将视频与字幕的显示表面绑定到当前引擎。
         *
         * @param video 接收视频画面的 SurfaceView。
         * @param subtitles 叠加透明字幕的 SurfaceView。
         */
        fun attach(
            video: SurfaceView,
            subtitles: SurfaceView,
        ) {
            videoSurface = java.lang.ref.WeakReference(video)
            subtitleSurface = java.lang.ref.WeakReference(subtitles)
            if (!audioOnly) engine.attach(video, subtitles)
        }

        /** 解绑当前页面的显示表面，保留视图模型持有的会话。 */
        fun detach() {
            videoSurface = null
            subtitleSurface = null
            engine.detach()
        }

        /** 保存尚未提交的播放进度并释放引擎和当前会话资源。 */
        override fun onCleared() {
            if (!leaving) save()
            backgroundAudio.stop(this)
            engine.close()
        }
    }
