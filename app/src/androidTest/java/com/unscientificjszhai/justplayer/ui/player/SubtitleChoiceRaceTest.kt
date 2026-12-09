package com.unscientificjszhai.justplayer.ui.player

import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.data.lan.AuthenticationRequired
import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.data.local.datastore.SettingsDataStore
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.data.local.db.PlaylistRepositoryImpl
import com.unscientificjszhai.justplayer.data.local.mediastore.PersistedDirectoryRepository
import com.unscientificjszhai.justplayer.data.playback.MediaResolver
import com.unscientificjszhai.justplayer.data.playback.WatchProgressRepository
import com.unscientificjszhai.justplayer.data.subtitle.SubtitleLoader
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanAccessIssue
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision
import com.unscientificjszhai.justplayer.player.background.BackgroundAudioSession
import com.unscientificjszhai.justplayer.player.engine.EqualizerManager
import com.unscientificjszhai.justplayer.player.engine.ExoFfmpegPlayerEngine
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import com.unscientificjszhai.justplayer.ui.player.controls.ControlAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlin.time.Duration.Companion.milliseconds

/** 在受控的慢速与失效共享上验证字幕选择和播放列表切换。 */
class SubtitleChoiceRaceTest {
    /** 续播曾关闭字幕的视频，在目录扫描期间手选异目录字幕，随后从头重开，检查新会话重新加载手选字幕。 */
    @Test fun savedChoiceAndPendingManualSelectionSurviveSlowDirectoryScan() =
        runBlocking {
            val manualKey = LanMediaKey(video.serverId, "other/chosen.srt").encode()
            val listingStarted = CompletableDeferred<Unit>()
            val releaseListing = CompletableDeferred<Unit>()
            val loadingStarted = CompletableDeferred<Unit>()
            val releaseLoad = CompletableDeferred<Unit>()
            val selectingTrack = CompletableDeferred<Unit>()
            val selections = AtomicInteger()
            val blockFirstSubtitleScan = AtomicBoolean(true)
            val subtitleRemote =
                object : LanFileBrowserRepository {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ): List<LanRemoteNode> {
                        if (relativePath == "other") return listOf(LanRemoteNode("other/chosen.srt", "chosen.srt", false, 100, 0))
                        if (relativePath.isEmpty() && blockFirstSubtitleScan.compareAndSet(true, false)) {
                            listingStarted.complete(Unit)
                            releaseListing.await()
                        }
                        return listOf(
                            LanRemoteNode("film.mkv", "film.mkv", false, 120, 1000),
                            LanRemoteNode("film.srt", "film.srt", false, 100, 0),
                        )
                    }

                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream {
                        check(file.relativePath == "other/chosen.srt") { "不应读取非预期的共享文件：${file.relativePath}" }
                        loadingStarted.complete(Unit)
                        releaseLoad.await()
                        val bytes = "1\n00:00:00,000 --> 00:00:01,000\n手选字幕\n".toByteArray()
                        return object : RandomAccessRemoteStream {
                            override val totalLengthBytes = -1L
                            override val isExactSeekSupported = false

                            override fun openAt(byteOffset: Long) = bytes.inputStream()
                        }
                    }
                }
            withPlayer(
                remote = videoDirectory(),
                subtitleRemote = subtitleRemote,
                onSelect = {
                    if (selections.incrementAndGet() == 1) {
                        selectingTrack.complete(Unit)
                        awaitCancellation()
                    }
                    "manual-track"
                },
            ) { player, _ ->
                listingStarted.await()
                player.uiState.first { it.chosenSubtitle == "OFF" }
                withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Subtitle(manualKey)) }
                loadingStarted.await()
                releaseListing.complete(Unit)
                player.uiState.first { it.matches.isNotEmpty() }
                releaseLoad.complete(Unit)
                selectingTrack.await()
                withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Resume(0)) }
                val selected = player.uiState.first { it.chosenSubtitle == manualKey }
                assertEquals("manual-track", selected.chosenExternalTrackId)
                assertEquals(2, selections.get())
            }
        }

    /** 在已加载有效手选字幕后依次尝试加载各类异常外挂字幕，验证各自映射为准确的错误提示且保留原字幕选择与播放状态。 */
    @Test fun manualSubtitleLoadFailure_reportsSpecificReasonAndPreservesCurrentSelection() =
        runBlocking {
            val manualKey = LanMediaKey(video.serverId, "other/chosen.srt").encode()
            val remote =
                object : LanFileBrowserRepository {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ): List<LanRemoteNode> =
                        when (relativePath) {
                            "other" -> listOf(LanRemoteNode("other/chosen.srt", "chosen.srt", false, 100, 0))
                            "offline" -> throw SocketTimeoutException()
                            "denied" -> throw SecurityException()
                            "login" -> throw AuthenticationRequired()
                            "tls" -> throw SSLHandshakeException("test")
                            "bad" ->
                                listOf(
                                    LanRemoteNode("bad/encoding.srt", "encoding.srt", false, 16, 0),
                                    LanRemoteNode("bad/format.srt", "format.srt", false, 16, 0),
                                    LanRemoteNode("bad/large.srt", "large.srt", false, 20_000_000, 0),
                                )
                            else -> listOf(videoNode)
                        }

                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream {
                        val bytes =
                            when (file.relativePath) {
                                "other/chosen.srt" -> "1\n00:00:00,000 --> 00:00:01,000\n手选字幕\n".toByteArray()
                                "bad/encoding.srt" -> byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0, 0)
                                "bad/format.srt" -> "未包含时间轴".toByteArray()
                                else -> error("不应读取超大文件或不可访问的共享")
                            }
                        return object : RandomAccessRemoteStream {
                            override val totalLengthBytes = -1L
                            override val isExactSeekSupported = false

                            override fun openAt(byteOffset: Long) = bytes.inputStream()
                        }
                    }
                }
            withPlayer(remote) { player, _ ->
                player.uiState.first { it.playback.status == PlaybackStatus.PLAYING }
                withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Subtitle(manualKey)) }
                player.uiState.first { it.chosenSubtitle == manualKey }
                val errors =
                    mapOf(
                        "other/removed.srt" to R.string.subtitle_missing,
                        "offline/sub.srt" to R.string.subtitle_remote_read_failed,
                        "denied/sub.srt" to R.string.subtitle_lan_access_denied,
                        "login/sub.srt" to R.string.subtitle_login_required,
                        "tls/sub.srt" to R.string.subtitle_tls_failed,
                        "bad/encoding.srt" to R.string.subtitle_encoding_failed,
                        "bad/format.srt" to R.string.subtitle_invalid_format,
                        "bad/large.srt" to R.string.subtitle_too_large,
                    )
                for ((path, reason) in errors) {
                    val key = LanMediaKey(video.serverId, path).encode()
                    withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Subtitle(key)) }
                    val failed = player.uiState.first { it.notice == reason }
                    assertEquals(manualKey, failed.chosenSubtitle)
                    assertEquals(PlaybackStatus.PLAYING, failed.playback.status)
                    assertEquals(PlayerEffect.SubtitleFailed(reason), player.effect.first())
                }
            }
        }

    /** 已关闭字幕的视频起播后共享目录列举超时，验证提示来自扫描失败，显式关闭字幕生效且播放继续。 */
    @Test fun directoryFailureReportsScanCauseAndKeepsSavedSelection() =
        runBlocking {
            val reads = AtomicInteger()
            val remote =
                object : LanFileBrowserRepository {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ): List<LanRemoteNode> {
                        if (reads.incrementAndGet() > 1) throw SocketTimeoutException()
                        return listOf(LanRemoteNode("film.mkv", "film.mkv", false, 120, 1000))
                    }

                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream = error("无外挂字幕")
                }
            withPlayer(remote) { player, _ ->
                val state = player.uiState.first { it.chosenSubtitle == "OFF" && it.notice == R.string.subtitle_remote_scan_failed }
                assertEquals(PlaybackStatus.PLAYING, state.playback.status)
                assertEquals(PlayerEffect.SubtitleFailed(R.string.subtitle_remote_scan_failed), player.effect.first())
            }
        }

    /** 从可播放的列表项切至已移除文件，核对标题、轨道与播放状态，再返回有效项并检查切换成功的一次性提示。 */
    @Test fun switchingToDeletedFileClearsPreviousStateAndSuccessfulRetryNotifies() =
        runBlocking {
            val remote =
                object : LanFileBrowserRepository {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ) = listOf(LanRemoteNode("film.mkv", "film.mkv", false, 120, 1000))

                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream = error("无外挂字幕")
                }
            withPlayer(remote) { player, playlists ->
                player.uiState.first { it.playback.status == PlaybackStatus.PLAYING }
                val missing = video.copy(relativePath = "gone.mkv", displayName = "gone.mkv")
                val list = playlists.createAndAdd("测试", video)
                playlists.add(list, missing)
                withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Control(ControlAction.Queue(list))) }
                player.controlState.first { it.queue.size == 2 && it.itemId == it.queue.first().itemId }
                withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Control(ControlAction.Move(1))) }
                val failed = player.uiState.first { it.error == R.string.player_open_failed }
                assertEquals(missing.mediaKey, failed.source?.mediaKey)
                assertEquals(PlaybackStatus.ERROR, failed.playback.status)
                assertEquals(0L, failed.playback.durationMs)
                assertEquals(null, failed.chosenSubtitle)
                withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Control(ControlAction.Move(-1))) }
                player.uiState.first { it.source?.mediaKey == video.mediaKey && it.playback.status == PlaybackStatus.PLAYING }
                assertEquals(PlayerEffect.PlaylistChanged(video.displayName), player.effect.first())
            }
        }

    /** 记忆的外挂字幕文件在重启播放后缺失时，提示失败、清除陈旧的显式记忆并自动回退到同目录匹配字幕。 */
    @Test fun missingRememberedSubtitle_clearsExplicitChoiceAndFallsBackToMatchedSubtitle() =
        runBlocking {
            val missingKey = LanMediaKey(video.serverId, "expired.srt").encode()
            val matchedKey = LanMediaKey(video.serverId, "film.srt").encode()
            val remote =
                object : LanFileBrowserRepository {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ): List<LanRemoteNode> =
                        listOf(
                            LanRemoteNode("film.mkv", "film.mkv", false, 120, 1000),
                            LanRemoteNode("film.srt", "film.srt", false, 64, 0),
                        )

                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream {
                        val bytes = "1\n00:00:00,000 --> 00:00:02,000\n自动匹配字幕\n".toByteArray()
                        return object : RandomAccessRemoteStream {
                            override val totalLengthBytes = bytes.size.toLong()
                            override val isExactSeekSupported = false

                            override fun openAt(byteOffset: Long) = bytes.inputStream()
                        }
                    }
                }
            val historyDeferred = CompletableDeferred<WatchProgressRepository>()
            withPlayer(
                remote = remote,
                initialSubtitleChoice = missingKey,
                historyOut = historyDeferred,
                onSelect = { "matched-track" },
            ) { player, _ ->
                val state = player.uiState.first { it.chosenSubtitle == matchedKey }
                assertEquals("matched-track", state.chosenExternalTrackId)
                assertEquals(PlayerEffect.SubtitleFailed(R.string.subtitle_missing), player.effect.first())
                // 先退出播放会话以冲刷串行写入队列，再单次打开核对持久化记忆，避免 open() 覆写活跃会话引用。
                withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Leave) }
                assertEquals(PlayerEffect.Leave, player.effect.first())
                val history = historyDeferred.await()
                assertNull(history.open(video, ResumePolicy.DIRECT_RESUME).memory.explicitSubtitleChoice)
            }
        }

    private val video = MediaSource.LanVideo("test-server", "film.mkv", "film.mkv", ContentSignature(120, 1000))

    /** 续播至片尾后使用「从头播放」，退出时应保存第二次观看的位置。 */
    @Test fun restartingCompletedVideoPersistsNewProgress() =
        runBlocking {
            val playback = MutableStateFlow(PlaybackSessionState())
            val history = CompletableDeferred<WatchProgressRepository>()
            withPlayer(videoDirectory(), historyOut = history, playback = playback, seekable = true) { player, _ ->
                player.uiState.first { it.playback.status == PlaybackStatus.PLAYING }
                playback.value = playback.value.copy(status = PlaybackStatus.COMPLETED, confirmedPositionMs = 15_000)
                player.uiState.first { it.playback.status == PlaybackStatus.COMPLETED }
                withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Resume(0)) }
                player.uiState.first { it.playback.status == PlaybackStatus.PLAYING && it.playback.positionMs == 0L }
                playback.value = playback.value.copy(positionMs = 3100, confirmedPositionMs = 3100)
                player.uiState.first { it.playback.confirmedPositionMs == 3100L }
                withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Leave) }
                assertEquals(PlayerEffect.Leave, player.effect.first())
                assertEquals(ResumeDecision.AutoResume(3100), history.await().open(video, ResumePolicy.DIRECT_RESUME).decision)
            }
        }

    /** 播放列表直达共享时先遇到权限与凭据错误，逐步恢复后仍打开原文件。 */
    @Test fun sharedFileOffersPermissionThenLoginAndCanRetryInPlace() =
        runBlocking {
            val attempts = AtomicInteger()
            val remote =
                videoDirectory {
                    when (attempts.getAndIncrement()) {
                        0 -> throw SecurityException()
                        1 -> throw AuthenticationRequired()
                        else -> Unit
                    }
                }
            withPlayer(remote) { player, _ ->
                for (expected in listOf(R.string.lan_permission_needed, R.string.lan_login_failed)) {
                    val failed = player.uiState.first { it.error == expected }
                    assertEquals(video.mediaKey, failed.lanAccessTarget?.encode())
                    if (expected == R.string.lan_login_failed) {
                        assertEquals(LanAccessIssue.Login(LanLoginTarget()), failed.playback.lanAccessIssue)
                    }
                    withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Retry) }
                }
                val recovered = player.uiState.first { it.playback.status == PlaybackStatus.PLAYING }
                assertEquals(video.mediaKey, recovered.source?.mediaKey)
                assertNull(recovered.lanAccessTarget)
            }
        }

    /** 记住的异目录字幕因权限暂时不可读，恢复访问后重开视频会再次应用原选择。 */
    @Test fun rememberedSubtitleSurvivesTemporaryAccessFailure() =
        runBlocking {
            val available = AtomicBoolean(false)
            val key = LanMediaKey(video.serverId, "subs/custom.srt").encode()
            val remote =
                object : LanFileBrowserRepository by videoDirectory() {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ): List<LanRemoteNode> {
                        if (relativePath != "subs") return listOf(videoNode)
                        if (!available.get()) throw SecurityException()
                        return listOf(LanRemoteNode("subs/custom.srt", "custom.srt", false, 64, 0))
                    }

                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream =
                        object : RandomAccessRemoteStream {
                            override val totalLengthBytes = -1L
                            override val isExactSeekSupported = false

                            override fun openAt(byteOffset: Long) = "1\n00:00:00,000 --> 00:00:01,000\n重试字幕\n".byteInputStream()
                        }
                }
            withPlayer(remote, initialSubtitleChoice = key) { player, _ ->
                player.uiState.first { it.notice == R.string.subtitle_lan_access_denied }
                available.set(true)
                withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Retry) }
                assertEquals("manual-track", player.uiState.first { it.chosenSubtitle == key }.chosenExternalTrackId)
            }
        }

    /** 手动选择未附带调用方文件名的本地字幕时，轨道与自定义字幕列表应保留原始文件名而非缓存摘要哈希。 */
    @Test fun manualLocalSubtitleWithoutCallerName_preservesOriginalFileNameInsteadOfCacheHash() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val subtitleDir = File(context.cacheDir, "manual-subtitle-${UUID.randomUUID()}").apply { mkdirs() }
            val manualFile =
                File(subtitleDir, "QA-Manual.srt").apply {
                    writeText("1\n00:00:00,000 --> 00:00:01,500\n手动外挂字幕\n", Charsets.UTF_8)
                }
            val key = Uri.fromFile(manualFile).toString()
            var receivedDisplayName: String? = null
            try {
                withPlayer(
                    videoDirectory(),
                    onSelectWithName = { _, displayName ->
                        receivedDisplayName = displayName
                        "ext:1"
                    },
                ) { player, _ ->
                    player.uiState.first { it.playback.status == PlaybackStatus.PLAYING }
                    withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Subtitle(key)) }
                    val updated = player.uiState.first { it.chosenSubtitle == key }
                    assertEquals("QA-Manual.srt", receivedDisplayName)
                    assertEquals("QA-Manual.srt", updated.chosenExternalName)
                    assertEquals("QA-Manual.srt", updated.customSubtitles.single { it.key == key }.displayName)
                }
            } finally {
                subtitleDir.deleteRecursively()
            }
        }

    private val videoNode = LanRemoteNode("film.mkv", "film.mkv", false, 120, 1000)

    private fun videoDirectory(beforeList: () -> Unit = {}): LanFileBrowserRepository =
        object : LanFileBrowserRepository {
            override suspend fun list(
                serverId: String,
                relativePath: String,
            ): List<LanRemoteNode> {
                beforeList()
                return listOf(videoNode)
            }

            override suspend fun open(
                serverId: String,
                file: LanRemoteNode,
            ): RandomAccessRemoteStream = error("无外挂字幕")
        }

    private suspend fun withPlayer(
        remote: LanFileBrowserRepository,
        subtitleRemote: LanFileBrowserRepository = remote,
        initialSubtitleChoice: String = "OFF",
        historyOut: CompletableDeferred<WatchProgressRepository>? = null,
        settingsOut: CompletableDeferred<SettingsDataStore>? = null,
        playback: MutableStateFlow<PlaybackSessionState> = MutableStateFlow(PlaybackSessionState()),
        seekable: Boolean = false,
        onSelect: suspend () -> String = { "manual-track" },
        onSelectWithName: (suspend (Uri, String?) -> String)? = null,
        onUpdateSettings: (AppSettings) -> Unit = {},
        scenario: suspend (PlayerViewModel, PlaylistRepositoryImpl) -> Unit,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.IO)
        val prefsFile = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val prefs = PreferenceDataStoreFactory.create(scope = scope) { prefsFile }
        val history = WatchProgressRepository(db)
        val local =
            object : LocalMediaRepository {
                override val library = emptyFlow<LocalLibrary>()

                override suspend fun resolveVideo(mediaKey: String): MediaSource.LocalVideo? = null

                override fun refresh() = Unit
            }
        val playlists = PlaylistRepositoryImpl(db)
        val engine =
            object : PlayerEngine by ExoFfmpegPlayerEngine(context, Dispatchers.IO, remote) {
                override val state = playback

                override suspend fun open(
                    source: MediaSource,
                    settings: AppSettings,
                    positionMs: Long,
                    startPaused: Boolean,
                ) {
                    state.value =
                        PlaybackSessionState(PlaybackStatus.PLAYING, positionMs = positionMs, durationMs = 15_000, seekable = seekable)
                }

                override fun stop() {
                    state.value = PlaybackSessionState()
                }

                override suspend fun addSubtitle(
                    uri: Uri,
                    displayName: String?,
                ): String = onSelectWithName?.invoke(uri, displayName) ?: onSelect()

                override fun updateSettings(settings: AppSettings) {
                    onUpdateSettings(settings)
                }
            }
        var model: PlayerViewModel? = null
        try {
            val saved = history.open(video, ResumePolicy.DIRECT_RESUME)
            history.save(saved, 5_000, 30_000)
            history.remember(saved) { it.copy(explicitSubtitleChoice = initialSubtitleChoice) }
            historyOut?.complete(history)
            val settingsStore = SettingsDataStore(prefs)
            settingsOut?.complete(settingsStore)
            val player =
                withContext(Dispatchers.Main) {
                    PlayerViewModel(
                        SavedStateHandle(mapOf("activeMedia" to video.mediaKey)),
                        context,
                        BackgroundAudioSession(context),
                        playlists,
                        EqualizerManager(prefs),
                        engine,
                        MediaResolver(local, remote),
                        history,
                        settingsStore,
                        SubtitleLoader(context, subtitleRemote, Dispatchers.IO),
                        PersistedDirectoryRepository(context, db.authorizedDirectories(), Dispatchers.IO),
                        scope,
                    )
                }
            model = player
            withTimeout(10_000.milliseconds) { scenario(player, playlists) }
        } finally {
            withContext(Dispatchers.Main) {
                model?.viewModelScope?.cancel()
                engine.close()
            }
            job.cancelAndJoin()
            db.close()
            prefsFile.delete()
        }
    }
}
