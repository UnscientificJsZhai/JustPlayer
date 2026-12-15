package com.unscientificjszhai.justplayer.ui.player.controls

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.view.SurfaceView
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import com.unscientificjszhai.justplayer.data.local.db.JustPlayerDatabase
import com.unscientificjszhai.justplayer.data.local.db.PlaylistRepositoryImpl
import com.unscientificjszhai.justplayer.data.playback.WatchProgressRepository
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.RecentPlaybackBrightness
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.player.engine.EqualizerManager
import com.unscientificjszhai.justplayer.player.engine.FrameStepDirection
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.FrameStepUnavailableReason
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.io.File
import java.nio.file.Files

/**
 * 不分配原生解码与渲染资源的轻量播放引擎测试桩基类，供控制层和视图模型测试按需覆写特定命令。
 *
 * @param engineState 由测试用例直接驱动的可变播放会话状态流。
 */
internal open class StubPlayerEngine(
    protected val engineState: MutableStateFlow<PlaybackSessionState> = MutableStateFlow(PlaybackSessionState()),
) : PlayerEngine {
    override val state: StateFlow<PlaybackSessionState> = engineState.asStateFlow()

    override suspend fun open(
        source: MediaSource,
        settings: AppSettings,
        positionMs: Long,
        startPaused: Boolean,
    ) = Unit

    override fun attach(
        video: SurfaceView,
        subtitles: SurfaceView,
    ) = Unit

    override fun detach() = Unit

    override fun setAudioOnly(enabled: Boolean) = Unit

    override fun play() = Unit

    override fun restart(): Boolean = false

    override fun pause() = Unit

    override fun seek(
        positionMs: Long,
        precise: Boolean,
    ) {
        engineState.value = engineState.value.copy(positionMs = positionMs)
    }

    override fun selectVideo(id: String) = Unit

    override fun selectAudio(id: String) = Unit

    override fun selectSubtitle(id: String?) = Unit

    override suspend fun step(direction: FrameStepDirection): FrameStepResult =
        FrameStepResult.Unavailable(direction, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)

    override suspend fun setSpeed(speed: Float): Boolean = true

    override fun setTimeStretching(enabled: Boolean): Boolean = true

    override fun setAudioDelay(delayUs: Long) = Unit

    override fun setSubtitleDelay(delayUs: Long) = Unit

    override fun setScale(mode: VideoScaleMode) = Unit

    override fun setEqualizer(curve: EqualizerCurve?) = Unit

    override fun mediaInfo(): String = ""

    override suspend fun addSubtitle(
        uri: Uri,
        displayName: String?,
    ): String? = null

    override fun stop() = Unit

    override fun close() = Unit
}

/**
 * 以真实的 Room、音量服务、均衡器和 DataStore 构造播放器控制层，记录媒体切换与记忆回调。
 *
 * @param context 设备测试上下文。
 * @param engine 负责执行或模拟播放命令的引擎。
 * @param scope 当前测试所在的协程作用域。
 * @param elapsedRealtime 睡眠定时器使用的单调时钟，单位为毫秒。
 */
internal class PlaybackControlsFixture(
    context: Context,
    engine: PlayerEngine = StubPlayerEngine(),
    scope: CoroutineScope,
    elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
) : Closeable {
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val child = CoroutineScope(scope.coroutineContext + job)
    private val directory = Files.createTempDirectory(context.cacheDir.toPath(), "controls-").toFile()
    private val db = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
    private val history = WatchProgressRepository(db)
    private val store =
        PreferenceDataStoreFactory.create(
            scope = CoroutineScope(job + Dispatchers.IO),
        ) { File(directory, "eq.preferences_pb") }
    val library = PlaylistRepositoryImpl(db)
    val equalizers = EqualizerManager(store)
    val recordedSpeeds = mutableListOf<Float>()
    val recordedBrightness = mutableListOf<RecentPlaybackBrightness?>()
    val shownToasts = mutableListOf<Int>()
    val switchedMedia = mutableListOf<MediaSource>()
    var loopReopens = 0
        private set
    val controls =
        PlaybackControls(
            context,
            engine,
            library,
            equalizers,
            child,
            PlaybackControlCallbacks(
                mediaChanged = { source -> switchedMedia.add(source) },
                reopenForLoop = { loopReopens++ },
                pauseAndSave = {},
                rememberAudio = {},
                rememberSpeed = { recordedSpeeds.add(it) },
                rememberBrightness = { recordedBrightness.add(it) },
                showToast = { shownToasts.add(it) },
            ),
            elapsedRealtime,
        )

    /**
     * 使用指定来源、设置与同目录列表打开控制层，会话和进度通过真实仓库创建。
     *
     * @param source 本次打开的媒体。
     * @param settings 控制层应该应用的全局设置。
     * @param siblings 与当前媒体位于同一目录的有序视频列表。
     */
    suspend fun open(
        source: MediaSource,
        settings: AppSettings = AppSettings(),
        siblings: List<MediaSource> = emptyList(),
    ) {
        controls.opened(history.open(source, settings.playback.resumePolicy), settings, siblings)
    }

    /** 注销观察任务，并在任务结束时关闭私有测试库及移除其设置文件。 */
    override fun close() {
        job.invokeOnCompletion {
            db.close()
            directory.deleteRecursively()
        }
        job.cancel()
    }
}
