package com.unscientificjszhai.justplayer.ui.player

import android.net.Uri
import android.provider.DocumentsContract
import android.view.SurfaceView
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.data.playback.MediaResolver
import com.unscientificjszhai.justplayer.data.playback.PlaybackRecord
import com.unscientificjszhai.justplayer.data.playback.WatchProgressRepository
import com.unscientificjszhai.justplayer.data.subtitle.SubtitleLoader
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ExternalSubtitle
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 描述当前视频、原生播放状态以及可供用户选择的字幕与续播操作。
 *
 * @property source 当前已解析的媒体来源，打开前为空。
 * @property settings 打开当前媒体时采用的全局偏好。
 * @property playback 引擎发布的状态、进度、时长及轨道。
 * @property error 阻止正常播放的错误提示资源，无错误时为空。
 * @property notice 不阻断视频播放的提示资源。
 * @property askResumeMs 等待用户确认的上次位置，单位为毫秒，无需询问时为空。
 * @property canRestart 是否提供从头播放入口。
 * @property matches 同目录下与当前视频名匹配的外挂字幕。
 * @property directorySubtitles 同目录下可手动选择的所有支持格式的字幕。
 * @property needsDirectory 是否需要获取当前目录的读取权限才能扫描外挂字幕。
 * @property chosenSubtitle 已应用的字幕选择键，可表示关闭、内置轨或外挂来源。
 * @property chosenExternalTrackId 已确认选中的外挂字幕原生轨道 ID。
 * @property chosenExternalName 已知的外挂字幕显示名称，来源未提供名称时为空。
 */
@Immutable
data class PlayerUiState(
    val source: MediaSource? = null,
    val settings: AppSettings = AppSettings(),
    val playback: PlaybackSessionState = PlaybackSessionState(),
    val error: Int? = null,
    val notice: Int? = null,
    val askResumeMs: Long? = null,
    val canRestart: Boolean = false,
    val matches: List<ExternalSubtitle> = emptyList(),
    val directorySubtitles: List<ExternalSubtitle> = emptyList(),
    val needsDirectory: Boolean = false,
    val chosenSubtitle: String? = null,
    val chosenExternalTrackId: String? = null,
    val chosenExternalName: String? = null,
) : UiState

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

    /** 标记播放器再次进入前台，处理尚未完成的选择器返回。 */
    data object Foreground : PlayerIntent

    /** 通知播放器系统选择器已关闭，用于恢复打开前的播放意图。 */
    data object PickerReturned : PlayerIntent

    /** 请求使用系统文档选择器手动打开字幕文件。 */
    data object PickSubtitleFile : PlayerIntent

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
     */
    data class Seek(
        val position: Long,
    ) : PlayerIntent

    /**
     * 选择当前媒体中的一条音轨或关闭声音轨道。
     *
     * @property id LibVLC 音轨 ID，关闭音轨时为 -1。
     */
    data class Audio(
        val id: String,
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
}

/** 由播放页面执行的一次性导航或 Android 文档选择操作。 */
sealed interface PlayerEffect : UiEffect {
    /** 在进度保存后退出播放器。 */
    data object Leave : PlayerEffect

    /** 启动系统文件选择器以选择外挂字幕。 */
    data object PickFile : PlayerEffect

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
 * @param engine 解码媒体并发布播放状态的引擎。
 * @param resolver 将媒体键还原为可读的本地或远程来源。
 * @param history 管理观看记录、续播策略及逐片偏好。
 * @param repository 提供打开媒体所用的全局设置。
 * @param subtitles 扫描并准备可交给引擎的字幕文件。
 * @param directories 持久保存视频目录的读取授权。
 * @param appScope 允许最后一次进度写入在页面销毁后继续完成的应用级作用域。
 */
@HiltViewModel
class PlayerViewModel
    @Inject
    constructor(
        savedState: SavedStateHandle,
        private val engine: PlayerEngine,
        private val resolver: MediaResolver,
        private val history: WatchProgressRepository,
        private val repository: SettingsRepository,
        private val subtitles: SubtitleLoader,
        private val directories: AuthorizedDirectoryRepository,
        @param:ApplicationScope private val appScope: CoroutineScope,
    ) : MviViewModel<PlayerUiState, PlayerIntent, PlayerEffect>(PlayerUiState()) {
        private val mediaKey = savedState.toRoute<PlayerRoute>().mediaKey
        private var record: PlaybackRecord? = null
        private var lastPosition = 0L
        private var hasPosition = false
        private var completed = false
        private var leaving = false
        private var inBackground = false
        private var pickerWasPlaying: Boolean? = null
        private var pickerReturned = false
        private var manualSubtitle: String? = null
        private var pendingTrack: String? = null
        private var preferredInternalLanguage: String? = null
        private var subtitleJob: Job? = null
        private var scanJob: Job? = null
        private var writeJob: Job? = null
        private var openJob: Job? = null

        init {
            viewModelScope.launch { engine.state.collect(::onPlayback) }
            viewModelScope.launch {
                while (true) {
                    delay(3000)
                    if (engine.state.value.status == PlaybackStatus.PLAYING) save()
                }
            }
            open()
        }

        private fun open(retry: Boolean = false) {
            openJob?.cancel()
            scanJob?.cancel()
            subtitleJob?.cancel()
            openJob =
                viewModelScope.launch {
                    try {
                        val previous = record
                        val source = resolver.resolve(mediaKey)
                        val settings = repository.settings.first()
                        writeJob?.join()
                        val next = history.open(source, settings.playback.resumePolicy)
                        val resumingError = retry && previous?.source?.signature == source.signature && hasPosition
                        record = next
                        completed = false
                        val decision = next.decision
                        val offset = if (resumingError) lastPosition else (decision as? ResumeDecision.AutoResume)?.positionMs ?: 0
                        val ask = if (resumingError) null else (decision as? ResumeDecision.AskUser)?.savedPositionMs
                        hasPosition = offset > 0
                        lastPosition = offset
                        manualSubtitle = next.memory.explicitSubtitleChoice
                        pendingTrack = null
                        preferredInternalLanguage = null
                        updateState {
                            PlayerUiState(
                                source,
                                settings,
                                PlaybackSessionState(status = PlaybackStatus.OPENING),
                                askResumeMs = ask,
                                canRestart = offset > 0,
                            )
                        }
                        engine.open(source, settings, offset, startPaused = ask != null || inBackground)
                        if (inBackground) engine.pause()
                        scanSubtitles()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        RedactingLogger.w("Player", "无法打开视频", error)
                        updateState { it.copy(error = R.string.player_open_failed) }
                    }
                }
        }

        private fun onPlayback(playback: PlaybackSessionState) {
            if (leaving || record == null) return
            val previous = uiState.value.playback.status
            val ready = playback.status == PlaybackStatus.PLAYING || playback.status == PlaybackStatus.PAUSED
            val confirmed = playback.confirmedPositionMs
            if (confirmed != null && uiState.value.askResumeMs == null) {
                lastPosition = confirmed
                hasPosition = true
            }
            updateState {
                it.copy(
                    playback = playback,
                    error = if (playback.status == PlaybackStatus.ERROR) R.string.player_network_or_file_error else it.error,
                )
            }
            if (playback.status == PlaybackStatus.COMPLETED && !completed) {
                completed = true
                save()
            } else if (previous != playback.status &&
                (playback.status == PlaybackStatus.ERROR || playback.status == PlaybackStatus.PAUSED)
            ) {
                save()
            }
            if (ready && playback.subtitleTracks.isNotEmpty()) preferredInternalLanguage?.let(::preferInternal)
            val pending = pendingTrack
            if (pending != null && ready && (pending == "OFF" || playback.subtitleTracks.any { it.id == pending })) {
                pendingTrack = null
                engine.selectSubtitle(pending.takeUnless { it == "OFF" })
            }
        }

        /**
         * 将用户和系统事件应用到当前会话，并按需保存进度或发起系统选择。
         *
         * @param intent 需要处理的播放事件。
         */
        override fun dispatch(intent: PlayerIntent) {
            when (intent) {
                PlayerIntent.TogglePlay -> {
                    when (engine.state.value.status) {
                        PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING -> {
                            engine.pause()
                            save()
                        }

                        PlaybackStatus.COMPLETED -> {
                            completed = false
                            open()
                        }

                        PlaybackStatus.PAUSED -> {
                            engine.play()
                        }

                        else -> {
                            Unit
                        }
                    }
                }

                is PlayerIntent.Seek -> {
                    seek(intent.position)
                }

                is PlayerIntent.Resume -> {
                    resumeAt(intent.position)
                }

                PlayerIntent.Retry -> {
                    open(retry = true)
                }

                PlayerIntent.Background -> {
                    inBackground = true
                    engine.pause()
                    save()
                }

                PlayerIntent.Foreground -> {
                    inBackground = false
                    finishPickerIfForeground()
                }

                PlayerIntent.Leave -> {
                    leave()
                }

                is PlayerIntent.Audio -> {
                    engine.selectAudio(intent.id)
                }

                is PlayerIntent.Subtitle -> {
                    selectSubtitle(intent.key, intent.name, persist = true)
                }

                PlayerIntent.PickerReturned -> {
                    pickerReturned = true
                    finishPickerIfForeground()
                }

                PlayerIntent.PickSubtitleFile -> {
                    beginPicker(PlayerEffect.PickFile)
                }

                PlayerIntent.PickDirectory -> {
                    val identity = (uiState.value.source as? MediaSource.LocalVideo)?.canonicalIdentity
                    val initial =
                        identity?.let {
                            DocumentsContract.buildDocumentUri(
                                "com.android.externalstorage.documents",
                                it.normalizedVolumeId + ":" + it.normalizedRelativeDir,
                            )
                        }
                    beginPicker(PlayerEffect.PickTree(initial))
                }

                is PlayerIntent.GrantDirectory -> {
                    viewModelScope.launch {
                        try {
                            directories.add(intent.tree)
                            scanSubtitles()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            updateState { it.copy(notice = R.string.subtitle_grant_failed) }
                        }
                    }
                }
            }
        }

        private fun beginPicker(effect: PlayerEffect) {
            pickerWasPlaying = engine.state.value.status in setOf(PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING)
            pickerReturned = false
            engine.pause()
            save()
            sendEffect(effect)
        }

        private fun finishPickerIfForeground() {
            if (inBackground || !pickerReturned) return
            val resume = pickerWasPlaying == true
            pickerWasPlaying = null
            pickerReturned = false
            if (resume && !leaving && engine.state.value.status !in setOf(PlaybackStatus.ERROR, PlaybackStatus.COMPLETED)) {
                engine.play()
            }
        }

        private fun resumeAt(position: Long) {
            val current = record ?: return
            updateState { it.copy(askResumeMs = null, canRestart = false) }
            if (engine.state.value.seekable) {
                seek(position)
                engine.play()
            } else {
                openJob?.cancel()
                openJob =
                    viewModelScope.launch {
                        try {
                            engine.open(current.source, uiState.value.settings, position, startPaused = inBackground)
                            scanSubtitles()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            updateState { it.copy(error = R.string.player_open_failed) }
                        }
                    }
            }
        }

        private fun seek(target: Long) {
            if (engine.state.value.seekable) {
                val position =
                    target.coerceIn(
                        0,
                        engine.state.value.durationMs
                            .coerceAtLeast(0),
                    )
                engine.seek(position)
                completed = false
            }
        }

        private fun save(): Job? {
            val current = record ?: return null
            if ((!hasPosition && !completed) || uiState.value.askResumeMs != null) return null
            val position = lastPosition
            val duration = uiState.value.playback.durationMs
            val finished = completed
            return enqueueWrite { history.save(current, position, duration, finished) }
        }

        private fun enqueueWrite(block: suspend () -> Unit): Job {
            val previous = writeJob
            return appScope
                .launch {
                    previous?.join()
                    try {
                        block()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        RedactingLogger.w("Player", "观看记录保存失败", error)
                    }
                }.also { writeJob = it }
        }

        private fun leave() {
            if (leaving) return
            leaving = true
            openJob?.cancel()
            engine.pause()
            val finalWrite = save() ?: writeJob
            viewModelScope.launch {
                finalWrite?.join()
                sendEffect(PlayerEffect.Leave)
            }
        }

        private fun scanSubtitles() {
            val current = record ?: return
            val preferences = uiState.value.settings.subtitle
            scanJob?.cancel()
            scanJob =
                viewModelScope.launch {
                    try {
                        val scan = subtitles.scan(current.source, preferences.preferredLanguageTag)
                        updateState {
                            it.copy(
                                matches = scan.matches,
                                directorySubtitles = scan.all,
                                needsDirectory = scan.needsDirectoryPermission,
                            )
                        }
                        val saved = manualSubtitle
                        val candidate = scan.matches.firstOrNull().takeIf { preferences.autoLoadExternalSubtitles }
                        when {
                            saved != null -> selectSubtitle(saved, scan.all.find { it.key == saved }?.displayName, false)
                            candidate != null -> selectSubtitle(candidate.key, candidate.displayName, false)
                            else -> preferInternal(preferences.preferredLanguageTag)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        updateState { it.copy(notice = R.string.subtitle_load_failed) }
                    }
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
            subtitleJob?.cancel()
            subtitleJob =
                viewModelScope.launch {
                    try {
                        pendingTrack = null
                        preferredInternalLanguage = null
                        var externalId: String? = null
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
                                val file = subtitles.load(key, name, uiState.value.settings.subtitle.defaultTextEncoding)
                                externalId = checkNotNull(engine.addSubtitle(Uri.fromFile(file)))
                            }
                        }
                        if (persist) manualSubtitle = key
                        updateState {
                            it.copy(
                                chosenSubtitle = key,
                                chosenExternalTrackId = externalId,
                                chosenExternalName = name,
                                notice = null,
                            )
                        }
                        if (persist) enqueueWrite { history.remember(current) { it.copy(explicitSubtitleChoice = key) } }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        updateState { it.copy(notice = R.string.subtitle_load_failed) }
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
        ) = engine.attach(video, subtitles)

        /** 解绑当前页面的显示表面，保留视图模型持有的会话。 */
        fun detach() = engine.detach()

        /** 保存尚未提交的播放进度并释放引擎和当前会话资源。 */
        override fun onCleared() {
            if (!leaving) save()
            engine.close()
            super.onCleared()
        }
    }
