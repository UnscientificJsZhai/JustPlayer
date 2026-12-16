package com.unscientificjszhai.justplayer.ui.player

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.view.SurfaceView
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.window.core.layout.WindowSizeClass
import com.unscientificjszhai.justplayer.PlayerActivity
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
import com.unscientificjszhai.justplayer.domain.repository.LoadedExternalSubtitle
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
import com.unscientificjszhai.justplayer.ui.player.controls.ControlAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/**
 * 验证播放器窗口的画中画退出、进度保存及队列切换行为。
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
        var openingState: PlaybackSessionState? = null
        var stopCalls = 0
            private set

        fun report(playback: PlaybackSessionState) {
            mutable.value = playback
        }

        override suspend fun open(
            source: MediaSource,
            settings: AppSettings,
            positionMs: Long,
            startPaused: Boolean,
        ) {
            openingState?.let { return report(it) }
            mutable.value =
                PlaybackSessionState(
                    status = if (startPaused) PlaybackStatus.PAUSED else PlaybackStatus.PLAYING,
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

        override fun play() {
            mutable.value = mutable.value.copy(status = PlaybackStatus.PLAYING)
        }

        override fun restart() = true

        override fun pause() {
            if (mutable.value.status == PlaybackStatus.PLAYING) {
                mutable.value = mutable.value.copy(status = PlaybackStatus.PAUSED)
            }
        }

        override fun seek(
            positionMs: Long,
            precise: Boolean,
        ) {
            mutable.value = mutable.value.copy(positionMs = positionMs, confirmedPositionMs = positionMs)
        }

        override fun selectAudio(id: String) = Unit

        override fun selectSubtitle(id: String?) = Unit

        override fun selectVideo(id: String) = Unit

        override suspend fun step(direction: FrameStepDirection) =
            FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)

        override suspend fun setSpeed(speed: Float) = true

        override fun setTimeStretching(enabled: Boolean) = true

        override fun setAudioDelay(delayUs: Long) = Unit

        override fun setSubtitleDelay(delayUs: Long) = Unit

        override fun setScale(mode: VideoScaleMode) = Unit

        override fun setEqualizer(curve: EqualizerCurve?) = Unit

        override fun mediaInfo() = ""

        override suspend fun addSubtitle(
            uri: Uri,
            displayName: String?,
        ): String? = null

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
    ) = withPipPlayer(positionMs, backgroundAction) {
        lateinit var window: PlayerWindow
        scenario.onActivity { host ->
            window = host.playerWindow as PlayerWindow
            // 由测试重放系统回调顺序，避免 moveToState 的后台切换另行触发一次真实小窗。
            host.playerWindow = null
            window.clearPipParams()
            window.onPipChanged(true)
        }
        if (stopFirst) {
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity { window.onPipChanged(false) }
        } else {
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.onActivity { window.onPipChanged(false) }
            scenario.moveToState(Lifecycle.State.CREATED)
        }
        assertEquals(PlayerEffect.Leave, withTimeout(8_000.milliseconds) { model.effect.first() })
        assertEquals(1, engine.stopCalls)
        assertEquals("关闭画中画期间不得启动音频服务", 0, audioContext.starts.get())
        assertNull(audioContext.session.actions)
        val reopened = history.open(source, ResumePolicy.DIRECT_RESUME)
        assertTrue(reopened.decision is ResumeDecision.AutoResume)
        assertEquals(positionMs, (reopened.decision as ResumeDecision.AutoResume).positionMs)
    }

    /** 手机全屏切换上下项时，无论先收到视频尺寸还是起播通知，窗口都要等两者就绪后才旋转。 */
    @Test
    fun adjacentVideos_keepOrientationUntilPlaybackStarts() =
        withPipPlayer(2_000L, BackgroundPlayAction.PAUSE_AND_SAVE) {
            scenario.onActivity {
                val compact = it.resources.configuration.smallestScreenWidthDp < WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND
                assumeTrue(compact && !it.isInMultiWindowMode)
            }
            val landscape = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            val portrait = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            val id = library.createAndAdd("方向切换", source)
            library.add(id, source.copy(mediaKey = "local://primary/portrait.mp4"))
            scenario.onActivity { model.dispatch(PlayerIntent.Control(ControlAction.Queue(id))) }
            withTimeout(8_000.milliseconds) { model.controlState.first { it.queue.size == 2 && it.itemId == it.queue.first().itemId } }

            val opening = PlaybackSessionState(PlaybackStatus.OPENING, ioBuffering = true)

            suspend fun move(step: Int) {
                scenario.onActivity {
                    engine.openingState = opening
                    model.dispatch(PlayerIntent.Control(ControlAction.Move(step)))
                }
                withTimeout(8_000.milliseconds) { engine.state.first { it == opening } }
            }

            suspend fun assertOrientation(expected: Int) {
                val playback = engine.state.value
                withTimeout(8_000.milliseconds) { windowPlayback.first { it == playback } }
                scenario.onActivity { assertEquals("播放状态为 ${playback.status}", expected, it.requestedOrientation) }
            }

            val wide = engine.state.value
            val tall = opening.copy(videoWidth = wide.videoHeight, videoHeight = wide.videoWidth)
            assertOrientation(landscape)
            move(1)
            assertOrientation(landscape)
            scenario.onActivity { engine.report(tall) }
            assertOrientation(landscape)
            scenario.onActivity { engine.report(tall.copy(status = PlaybackStatus.PAUSED, ioBuffering = false)) }
            assertOrientation(landscape)
            scenario.onActivity { engine.play() }
            assertOrientation(portrait)

            move(-1)
            assertOrientation(portrait)
            scenario.onActivity { engine.play() }
            assertOrientation(portrait)
            scenario.onActivity { engine.report(wide) }
            assertOrientation(landscape)
        }

    /** 在重复条目间发送系统小窗动作，验证画中画动作栏切换与续播确认状态同步。 */
    @Test
    @SdkSuppress(minSdkVersion = 33)
    fun pipActionsNavigateQueueAcrossDuplicateItems() =
        withPipPlayer(2_000L, BackgroundPlayAction.AUTO_PIP, ResumePolicy.ASK_ON_OPEN) {
            val context = ApplicationProvider.getApplicationContext<Context>()
            assumeTrue(context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE))
            val ops = context.getSystemService(AppOpsManager::class.java)
            val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_PICTURE_IN_PICTURE, Process.myUid(), context.packageName)
            assumeTrue(mode == AppOpsManager.MODE_ALLOWED || mode == AppOpsManager.MODE_DEFAULT)

            val id = library.createAndAdd("画中画队列", source)
            val nextId = library.add(id, source)
            scenario.onActivity { model.dispatch(PlayerIntent.Control(ControlAction.Queue(id))) }
            val first = withTimeout(8_000.milliseconds) { model.controlState.first { it.queue.size == 2 && it.itemId != null } }.itemId

            fun select(
                action: String,
                expected: List<String>,
                autoEnter: Boolean,
            ) {
                scenario.onActivity {
                    val window = it.playerWindow as PlayerWindow
                    assertTrue("系统允许且视频就绪时应支持画中画", window.canEnterPip())
                    val params = requireNotNull(window.buildPipParams())
                    assertEquals(autoEnter, params.isAutoEnterEnabled)
                    assertEquals(expected, params.actions.map { entry -> entry.title.toString() })
                    params.actions
                        .single { entry -> entry.title == action }
                        .actionIntent
                        .send()
                }
            }

            suspend fun confirm(
                itemId: Long?,
                action: String,
                targetMs: Long,
            ) {
                withTimeout(8_000.milliseconds) {
                    model.controlState.first { it.itemId == itemId }
                    model.uiState.first { it.askResumeMs == 2_000L && it.playback.status == PlaybackStatus.PAUSED }
                }
                select(action, listOf("继续播放", "从头播放"), autoEnter = false)
                withTimeout(8_000.milliseconds) {
                    model.uiState.first {
                        it.askResumeMs == null && it.playback.status == PlaybackStatus.PLAYING && it.playback.positionMs == targetMs
                    }
                }
            }
            select("下一项", listOf("暂停", "下一项"), autoEnter = true)
            confirm(nextId, "继续播放", 2_000L)
            select("上一项", listOf("上一项", "暂停"), autoEnter = true)
            confirm(first, "从头播放", 0L)
        }

    /**
     * 记录后台音频的所有启动请求，避免实际启动系统服务。
     *
     * @param context 提供应用包名等其余系统信息的上下文。
     */
    private class RecordingAudioContext(context: Context) : ContextWrapper(context) {
        val starts = AtomicInteger()
        val session = BackgroundAudioSession(this)

        override fun startForegroundService(service: Intent): ComponentName? {
            starts.incrementAndGet()
            return service.component
        }

        override fun stopService(name: Intent) = true
    }

    /**
     * 封装同一次画中画测试共用的窗口、播放器、媒体仓库与服务记录。
     *
     * @param scenario 承载空白播放页面的测试宿主场景。
     * @param model 受测播放器视图模型。
     * @param library 内存数据库驱动的播放列表仓库。
     * @param source 当前播放会话使用的测试媒体来源。
     * @param history 内存数据库驱动的观看历史仓库。
     * @param engine 可控的画中画模拟播放引擎。
     * @param audioContext 拦截前台音频服务启动调用的上下文包装器。
     */
    private class PipFixture(
        val scenario: ActivityScenario<PlayerActivity>,
        val model: PlayerViewModel,
        val library: PlaylistRepositoryImpl,
        val source: MediaSource.LocalVideo,
        val history: WatchProgressRepository,
        val engine: FakePipEngine,
        val audioContext: RecordingAudioContext,
    ) {
        val windowPlayback = MutableStateFlow<PlaybackSessionState?>(null)
    }

    private fun withPipPlayer(
        positionMs: Long,
        backgroundAction: BackgroundPlayAction,
        resumePolicy: ResumePolicy = ResumePolicy.DIRECT_RESUME,
        verify: suspend PipFixture.() -> Unit,
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "pip-close-").toFile()
        val db = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
        val history = WatchProgressRepository(db)
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val eqStore = PreferenceDataStoreFactory.create(scope = appScope) { File(directory, "eq.preferences_pb") }
        val audioContext = RecordingAudioContext(context)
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
                    flowOf(AppSettings(playback = PlaybackSettings(backgroundAction = backgroundAction, resumePolicy = resumePolicy)))

                override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
            }
        val resolver =
            object : MediaSourceResolver {
                override suspend fun resolve(mediaKey: String): MediaSource = source.copy(mediaKey = mediaKey)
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
                ): LoadedExternalSubtitle = error("未使用")
            }
        val directoriesRepo =
            object : AuthorizedDirectoryRepository {
                override val directories = flowOf(emptyList<com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory>())

                override suspend fun add(treeUri: String) = Unit

                override suspend fun remove(treeUri: String) = Unit
            }

        try {
            val hostIntent = Intent(context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_HOST_ONLY, true)
            ActivityScenario.launch<PlayerActivity>(hostIntent).use { scenario ->
                lateinit var fixture: PipFixture
                val library = PlaylistRepositoryImpl(db)
                scenario.onActivity { host ->
                    host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    val model =
                        PlayerViewModel(
                            SavedStateHandle(mapOf("activeMedia" to source.mediaKey)),
                            context,
                            audioContext.session,
                            library,
                            EqualizerManager(eqStore),
                            engine,
                            resolver,
                            history,
                            settingsRepo,
                            subtitlesRepo,
                            directoriesRepo,
                            appScope,
                        )
                    fixture = PipFixture(scenario, model, library, source, history, engine, audioContext)
                    host.setContent {
                        val state by model.uiState.collectAsState()
                        val controls by model.controlState.collectAsState()
                        val window = rememberPlayerWindow(host, model, state, controls)
                        LaunchedEffect(window, state.playback) { fixture.windowPlayback.value = state.playback }
                    }
                }

                try {
                    runBlocking {
                        withTimeout(8_000.milliseconds) {
                            fixture.windowPlayback.first {
                                it?.status == PlaybackStatus.PLAYING && it.confirmedPositionMs == positionMs
                            }
                        }
                        fixture.verify()
                    }
                } finally {
                    scenario.onActivity {
                        fixture.model.viewModelScope.cancel()
                        audioContext.session.stop(fixture.model)
                    }
                    runBlocking { fixture.model.viewModelScope.coroutineContext.job.join() }
                    // 先收起 AndroidX 为后台场景启动的占位窗口，避免 close 再次等待它的恢复回调。
                    if (scenario.state == Lifecycle.State.CREATED || scenario.state == Lifecycle.State.STARTED) {
                        scenario.moveToState(Lifecycle.State.RESUMED)
                    }
                }
            }
        } finally {
            runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
            db.close()
            directory.deleteRecursively()
        }
    }
}
