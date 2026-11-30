package com.unscientificjszhai.justplayer.ui.player

import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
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
import com.unscientificjszhai.justplayer.domain.model.LanMediaKey
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LocalLibrary
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import com.unscientificjszhai.justplayer.domain.repository.LocalMediaRepository
import com.unscientificjszhai.justplayer.player.background.BackgroundAudioSession
import com.unscientificjszhai.justplayer.player.engine.EqualizerManager
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import com.unscientificjszhai.justplayer.player.engine.VlcPlayerEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.videolan.libvlc.LibVLC
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** 验证播放会话的字幕恢复与手动选择能独立于目录扫描完成。 */
class SubtitleChoiceRaceTest {
    /** 续播曾关闭字幕的视频，在目录扫描期间手选异目录字幕，随后从头重开，检查新会话重新加载手选字幕。 */
    @Test fun savedChoiceAndPendingManualSelectionSurviveSlowDirectoryScan() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val db = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
            val job = SupervisorJob()
            val scope = CoroutineScope(job + Dispatchers.IO)
            val prefsFile = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
            val prefs = PreferenceDataStoreFactory.create(scope = scope) { prefsFile }
            val video = MediaSource.LanVideo("test-server", "film.mkv", "film.mkv", ContentSignature(120, 1000))
            val manualKey = LanMediaKey(video.serverId, "other/chosen.srt").encode()
            val history = WatchProgressRepository(db)
            val listingStarted = CompletableDeferred<Unit>()
            val releaseListing = CompletableDeferred<Unit>()
            val loadingStarted = CompletableDeferred<Unit>()
            val releaseLoad = CompletableDeferred<Unit>()
            val selectingTrack = CompletableDeferred<Unit>()
            val selections = AtomicInteger()
            val rootReads = AtomicInteger()
            val remote =
                object : LanFileBrowserRepository {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ): List<LanRemoteNode> {
                        if (relativePath == "other") return listOf(LanRemoteNode("other/chosen.srt", "chosen.srt", false, 100, 0))
                        if (rootReads.incrementAndGet() > 1) {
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
                        check(file.relativePath == "other/chosen.srt")
                        loadingStarted.complete(Unit)
                        releaseLoad.await()
                        return object : RandomAccessRemoteStream {
                            override val totalLengthBytes = -1L
                            override val isExactSeekSupported = false

                            override fun openAt(byteOffset: Long) = "1\n00:00:00,000 --> 00:00:01,000\n手选字幕\n".byteInputStream()
                        }
                    }
                }
            val local =
                object : LocalMediaRepository {
                    override val library = emptyFlow<LocalLibrary>()

                    override fun refresh() = Unit
                }
            val native = LibVLC(context, arrayListOf())
            val engine =
                object : PlayerEngine by VlcPlayerEngine(context, Dispatchers.IO, remote) {
                    override suspend fun open(
                        source: MediaSource,
                        settings: AppSettings,
                        positionMs: Long,
                        startPaused: Boolean,
                    ) = Unit

                    override suspend fun addSubtitle(uri: Uri): String {
                        if (selections.incrementAndGet() == 1) {
                            selectingTrack.complete(Unit)
                            awaitCancellation()
                        }
                        return "manual-track"
                    }
                }
            var model: PlayerViewModel? = null
            try {
                val saved = history.open(video, ResumePolicy.DIRECT_RESUME)
                history.save(saved, 5_000, 30_000)
                history.remember(saved) { it.copy(explicitSubtitleChoice = "OFF") }
                val player =
                    withContext(Dispatchers.Main) {
                        PlayerViewModel(
                            SavedStateHandle(mapOf("activeMedia" to video.mediaKey)),
                            context,
                            BackgroundAudioSession(context),
                            PlaylistRepositoryImpl(db),
                            EqualizerManager(prefs),
                            engine,
                            MediaResolver(local, remote),
                            history,
                            SettingsDataStore(prefs),
                            SubtitleLoader(context, remote, Dispatchers.IO),
                            PersistedDirectoryRepository(context, db.authorizedDirectories(), Dispatchers.IO),
                            scope,
                        )
                    }
                model = player
                withTimeout(10_000) {
                    listingStarted.await()
                    player.uiState.first { it.chosenSubtitle == "OFF" }
                    withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Subtitle(manualKey)) }
                    loadingStarted.await()
                    releaseListing.complete(Unit)
                    player.uiState.first { it.matches.isNotEmpty() }
                    releaseLoad.complete(Unit)
                    selectingTrack.await()
                    check(player.uiState.value.canRestart)
                    withContext(Dispatchers.Main) { player.dispatch(PlayerIntent.Resume(0)) }
                    val selected = player.uiState.first { it.chosenSubtitle == manualKey }
                    assertEquals("manual-track", selected.chosenExternalTrackId)
                    assertEquals(2, selections.get())
                }
            } finally {
                withContext(Dispatchers.Main) {
                    model?.viewModelScope?.cancel()
                    engine.close()
                    native.release()
                }
                job.cancelAndJoin()
                db.close()
                prefsFile.delete()
            }
        }
}
