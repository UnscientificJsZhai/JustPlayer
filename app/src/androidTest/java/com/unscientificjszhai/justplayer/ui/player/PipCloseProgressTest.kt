package com.unscientificjszhai.justplayer.ui.player

import android.content.Context
import android.net.Uri
import android.view.SurfaceView
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.data.local.db.PlaylistRepositoryImpl
import com.unscientificjszhai.justplayer.data.playback.WatchProgressRepository
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.BackgroundPlayAction
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.SubtitleScan
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import com.unscientificjszhai.justplayer.domain.repository.ExternalSubtitleRepository
import com.unscientificjszhai.justplayer.domain.repository.MediaSourceResolver
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResumeDecision
import com.unscientificjszhai.justplayer.player.background.BackgroundAudioSession
import com.unscientificjszhai.justplayer.player.engine.EqualizerManager
import com.unscientificjszhai.justplayer.player.engine.FrameStepDirection
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.FrameStepUnavailableReason
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.videolan.libvlc.LibVLC
import java.io.File
import java.nio.file.Files

/**
 * 端到端验证关闭系统画中画小窗时结束播放器并持久化观看进度，覆盖先停生命周期与先退画中画两种系统回调顺序。
 */
@RunWith(AndroidJUnit4::class)
class PipCloseProgressTest {
    /**
     * 在内存 Room 数据库和模拟引擎上记录与保存测试播放状态。
     *
     * @property initialPositionMs 打开媒体后模拟引擎上报的已确认播放位置，单位为毫秒。
     */
    private class FakePipEngine(
        private val initialPositionMs: Long,
    ) : PlayerEngine {
        private val mutable = MutableStateFlow(PlaybackSessionState())
        override val state = mutable.asStateFlow()
        override val softwareVolumePercent = 100
        var stopCalls = 0
            private set

        override suspend fun open(
            source: MediaSource,
            settings: AppSettings,
            positionMs: Long,
            startPaused: Boolean,
        ) {
            mutable.value =
                PlaybackSessionState(
                    status = PlaybackStatus.PLAYING,
                    positionMs = initialPositionMs,
                    durationMs = 150_000L,
                    seekable = true,
                    videoWidth = 1920,
                    videoHeight = 1080,
                    confirmedPositionMs = initialPositionMs,
                )
        }

        override fun attach(
            video: SurfaceView,
            subtitles: SurfaceView,
        ) = Unit

        override fun detach() = Unit

        override fun setAudioOnly(enabled: Boolean) = Unit

        override fun play() = Unit

        override fun restart() = true

        override fun pause() {
            if (mutable.value.status == PlaybackStatus.PLAYING) {
                mutable.value = mutable.value.copy(status = PlaybackStatus.PAUSED)
            }
        }

        override fun seek(
            positionMs: Long,
            precise: Boolean,
        ) = Unit

        override fun selectAudio(id: String) = Unit

        override fun selectSubtitle(id: String?) = Unit

        override suspend fun step(direction: FrameStepDirection) =
            FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)

        override suspend fun setSpeed(speed: Float) = true

        override fun setTimeStretching(enabled: Boolean) = true

        override fun setVolume(percent: Int) = Unit

        override fun setAudioDelay(delayUs: Long) = Unit

        override fun setSubtitleDelay(delayUs: Long) = Unit

        override fun setScale(mode: VideoScaleMode) = Unit

        override fun setEqualizer(curve: EqualizerCurve?) = Unit

        override fun mediaInfo() = ""

        override suspend fun addSubtitle(uri: Uri): String? = null

        override fun stop() {
            stopCalls++
            mutable.value = PlaybackSessionState(status = PlaybackStatus.IDLE)
        }

        override fun close() = Unit
    }

    /** 系统先回调窗口停止再回调退出画中画（如经典系统分支）时，结束引擎、发出离开事件并保存观看位置。 */
    @Test
    fun closingPip_stopBeforePipExit_endsSessionAndPersistsResumePosition() {
        verifyPipClose(
            positionMs = 42_000L,
            backgroundAction = BackgroundPlayAction.AUTO_PIP,
            stopFirst = true,
        )
    }

    /** 系统先回调退出画中画再停止窗口（如 Android 14 及以上，含后台音频策略）时，不拉起音频服务并持久化最新进度。 */
    @Test
    fun closingPip_pipExitBeforeStop_endsSessionWithoutStartingBackgroundAudio() {
        verifyPipClose(
            positionMs = 48_000L,
            backgroundAction = BackgroundPlayAction.BACKGROUND_AUDIO,
            stopFirst = false,
        )
    }

    private fun verifyPipClose(
        positionMs: Long,
        backgroundAction: BackgroundPlayAction,
        stopFirst: Boolean,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "pip-close-").toFile()
        val db = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
        val history = WatchProgressRepository(db)
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val native = LibVLC(context, arrayListOf())
        val eqStore = PreferenceDataStoreFactory.create(scope = appScope) { File(directory, "eq.preferences_pb") }
        val backgroundAudio = BackgroundAudioSession(context)
        val source =
            MediaSource.LocalVideo(
                "local://primary/pip-close.mp4",
                "pip-close.mp4",
                ContentSignature(4096L, 1_700_000_000_000L),
                "content://media/external/video/media/999",
                null,
                null,
                null,
            )
        val engine = FakePipEngine(positionMs)
        val settingsRepo =
            object : SettingsRepository {
                override val settings: Flow<AppSettings> =
                    flowOf(AppSettings(playback = PlaybackSettings(backgroundAction = backgroundAction)))

                override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
            }
        val resolver =
            object : MediaSourceResolver {
                override suspend fun resolve(mediaKey: String): MediaSource = source
            }
        val subtitlesRepo =
            object : ExternalSubtitleRepository {
                override suspend fun scan(
                    source: MediaSource,
                    preferredLanguageTag: String,
                ): SubtitleScan = SubtitleScan()

                override suspend fun load(
                    key: String,
                    displayName: String?,
                    encoding: String,
                ): File = error("未使用")
            }
        val directoriesRepo =
            object : AuthorizedDirectoryRepository {
                override val directories = flowOf(emptyList<com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory>())

                override suspend fun add(treeUri: String) = Unit

                override suspend fun remove(treeUri: String) = Unit
            }

        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var model: PlayerViewModel
                lateinit var window: PlayerWindow
                lateinit var observer: LifecycleEventObserver
                scenario.onActivity { host ->
                    model =
                        PlayerViewModel(
                            SavedStateHandle(mapOf("activeMedia" to source.mediaKey)),
                            context,
                            backgroundAudio,
                            PlaylistRepositoryImpl(db),
                            EqualizerManager(eqStore),
                            engine,
                            resolver,
                            history,
                            settingsRepo,
                            subtitlesRepo,
                            directoriesRepo,
                            appScope,
                        )
                    window = PlayerWindow(host, model)
                    observer =
                        LifecycleEventObserver { _, event ->
                            when (event) {
                                Lifecycle.Event.ON_STOP -> window.onStop()
                                Lifecycle.Event.ON_START -> model.dispatch(PlayerIntent.Foreground)
                                Lifecycle.Event.ON_RESUME -> window.onResume()
                                else -> Unit
                            }
                        }
                    host.lifecycle.addObserver(observer)
                }

                try {
                    runBlocking {
                        withTimeout(8_000) {
                            model.uiState.first {
                                it.playback.status == PlaybackStatus.PLAYING && it.playback.confirmedPositionMs == positionMs
                            }
                        }
                        scenario.onActivity { window.onPipChanged(true) }
                        if (stopFirst) {
                            scenario.moveToState(Lifecycle.State.CREATED)
                            scenario.onActivity { window.onPipChanged(false) }
                        } else {
                            scenario.moveToState(Lifecycle.State.STARTED)
                            scenario.onActivity { window.onPipChanged(false) }
                            scenario.moveToState(Lifecycle.State.CREATED)
                        }
                        val effect = withTimeout(8_000) { model.effect.first() }
                        assertEquals(PlayerEffect.Leave, effect)
                        assertEquals(1, engine.stopCalls)
                        assertNull(backgroundAudio.actions)
                        val reopened = history.open(source, ResumePolicy.DIRECT_RESUME)
                        assertTrue(reopened.decision is ResumeDecision.AutoResume)
                        assertEquals(positionMs, (reopened.decision as ResumeDecision.AutoResume).positionMs)
                    }
                } finally {
                    scenario.onActivity { host ->
                        host.lifecycle.removeObserver(observer)
                        backgroundAudio.stop(model)
                    }
                }
            }
        } finally {
            appScope.cancel()
            native.release()
            db.close()
            directory.deleteRecursively()
        }
    }
}
