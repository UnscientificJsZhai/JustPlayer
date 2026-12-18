package com.unscientificjszhai.justplayer.ui.player.controls

import android.net.Uri
import android.view.SurfaceView
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import com.unscientificjszhai.justplayer.player.engine.ActiveDecoderInfo
import com.unscientificjszhai.justplayer.player.engine.EqualizerManager
import com.unscientificjszhai.justplayer.player.engine.FrameStepDirection
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.FrameStepUnavailableReason
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证单会话解码模式实时副标题格式化与 [PlaybackControls] 派发单会话解码模式命令的行为。 */
class SessionDecodeModeControlTest {
    /** 硬件优先模式下命中硬件视频解码与 FFmpeg 音频解码时，应展示完整三段实时副标题。 */
    @Test
    fun formatSessionDecodeModeSummary_hardwareHitWithFfmpegAudio_formatsExpectedSummary() {
        val info =
            ActiveDecoderInfo(
                effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                videoDecoderName = "c2.qti.hevc.decoder",
                videoIsHardware = true,
                audioDecoderName = "FFmpeg (eac3)",
                audioIsFfmpeg = true,
            )

        assertEquals(
            "硬件优先 · 视频：硬件 (c2.qti.hevc.decoder) · 音频：FFmpeg (eac3)",
            formatSessionDecodeModeSummary(info),
        )
    }

    /** 硬件优先模式下静默退避至 FFmpeg 视频软解且音频由系统解码时，应如实呈现实际解码器。 */
    @Test
    fun formatSessionDecodeModeSummary_hardwarePreferSilentFallbackWithSystemAudio_formatsExpectedSummary() {
        val info =
            ActiveDecoderInfo(
                effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                autoFallbackTriggered = true,
                videoDecoderName = "FFmpeg (libdav1d)",
                videoIsHardware = false,
                audioDecoderName = "c2.android.opus.decoder",
                audioIsFfmpeg = false,
            )

        assertEquals(
            "硬件优先 · 视频：FFmpeg (libdav1d) · 音频：系统 (c2.android.opus.decoder)",
            formatSessionDecodeModeSummary(info),
        )
    }

    /** 软件解码模式下音视频均由 FFmpeg 解码时，应展示软件模式与双 FFmpeg 编解码简称。 */
    @Test
    fun formatSessionDecodeModeSummary_softwareOnlyWithFfmpegVideoAndAudio_formatsExpectedSummary() {
        val info =
            ActiveDecoderInfo(
                effectiveMode = VideoDecodeMode.SOFTWARE_ONLY,
                isSessionOverridden = true,
                videoDecoderName = "FFmpeg (h264)",
                videoIsHardware = false,
                audioDecoderName = "FFmpeg (aac)",
                audioIsFfmpeg = true,
            )

        assertEquals(
            "软件解码 · 视频：FFmpeg (h264) · 音频：FFmpeg (aac)",
            formatSessionDecodeModeSummary(info),
        )
    }

    /** 未就绪、缺少视频或音轨、空白名称或空括号时，应优雅省略无效段并避免杂乱分隔符与空括号。 */
    @Test
    fun formatSessionDecodeModeSummary_partialTracksAndEdgeDecoderNames_omitsUnavailableSegmentsCleanly() {
        assertEquals(
            "硬件优先",
            formatSessionDecodeModeSummary(ActiveDecoderInfo(effectiveMode = VideoDecodeMode.HARDWARE_PREFER)),
        )
        assertEquals(
            "软件解码",
            formatSessionDecodeModeSummary(
                ActiveDecoderInfo(
                    effectiveMode = VideoDecodeMode.SOFTWARE_ONLY,
                    videoDecoderName = "   ",
                    audioDecoderName = "",
                ),
            ),
        )
        assertEquals(
            "硬件优先 · 视频：硬件 (c2.qti.avc.decoder)",
            formatSessionDecodeModeSummary(
                ActiveDecoderInfo(
                    effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                    videoDecoderName = "c2.qti.avc.decoder",
                    videoIsHardware = true,
                    audioDecoderName = null,
                ),
            ),
        )
        assertEquals(
            "硬件优先 · 音频：FFmpeg (flac)",
            formatSessionDecodeModeSummary(
                ActiveDecoderInfo(
                    effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                    videoDecoderName = null,
                    audioDecoderName = "FFmpeg (flac)",
                    audioIsFfmpeg = true,
                ),
            ),
        )
        assertEquals(
            "硬件优先 · 视频：FFmpeg · 音频：FFmpeg (eac3)",
            formatSessionDecodeModeSummary(
                ActiveDecoderInfo(
                    effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                    videoDecoderName = "FFmpeg ()",
                    videoIsHardware = false,
                    audioDecoderName = "eac3",
                    audioIsFfmpeg = true,
                ),
            ),
        )
        assertEquals(
            "硬件优先 · 视频：软件 (c2.android.avc.decoder)",
            formatSessionDecodeModeSummary(
                ActiveDecoderInfo(
                    effectiveMode = VideoDecodeMode.HARDWARE_PREFER,
                    videoDecoderName = "c2.android.avc.decoder",
                    videoIsHardware = false,
                    audioDecoderName = null,
                ),
            ),
        )
    }

    /** 在解锁状态下连续派发单会话解码模式命令，确认仅调用引擎会话覆盖且不触发任何持久化回调。 */
    @Test
    fun playbackControls_dispatchSessionDecodeMode_forwardsToEngineWithoutPersistenceCallbacks() =
        runTest {
            val engine = FakePlayerEngine()
            var persistenceCallbackCount = 0
            val controls = createControls(engine, backgroundScope) { persistenceCallbackCount++ }

            controls.dispatch(
                ControlAction.UpdateSettings(
                    AppSettings(playback = PlaybackSettings(decodeMode = VideoDecodeMode.HARDWARE_PREFER)),
                ),
            )
            controls.dispatch(ControlAction.SessionDecodeMode(VideoDecodeMode.SOFTWARE_ONLY))
            controls.dispatch(ControlAction.SessionDecodeMode(VideoDecodeMode.HARDWARE_PREFER))

            assertEquals(
                listOf(VideoDecodeMode.SOFTWARE_ONLY, VideoDecodeMode.HARDWARE_PREFER),
                engine.sessionDecodeModeCalls,
            )
            assertEquals(0, persistenceCallbackCount)
        }

    /** 控制层处于锁定状态时派发单会话解码模式命令，确认该命令被忽略且不会调用引擎切换解码器。 */
    @Test
    fun playbackControls_whenLocked_ignoresSessionDecodeModeAction() =
        runTest {
            val engine = FakePlayerEngine()
            val controls = createControls(engine, backgroundScope)

            controls.dispatch(ControlAction.ToggleLock)
            controls.dispatch(ControlAction.SessionDecodeMode(VideoDecodeMode.SOFTWARE_ONLY))

            assertTrue(engine.sessionDecodeModeCalls.isEmpty())
        }

    /** 派发刷新媒体信息命令后，确认控制状态同步为引擎返回的最新解码管线文本。 */
    @Test
    fun playbackControls_dispatchMediaInfo_updatesControlStateWithLatestPipelineInfo() =
        runTest {
            val engine = FakePlayerEngine()
            val controls = createControls(engine, backgroundScope)

            engine.currentMediaInfo = "当前解码管线：\n视频解码：FFmpeg (libdav1d) · FFmpeg 软件解码 · 渲染：OpenGL ES 2.0"
            controls.dispatch(ControlAction.MediaInfo)

            assertEquals(engine.currentMediaInfo, controls.state.value.info)
        }

    /** 顺序流且播放位置大于零时派发单会话解码模式命令，确认控制层拦截该命令以防中断播放。 */
    @Test
    fun playbackControls_sequentialNonResumableStreamAfterStart_blocksSessionDecodeModeAction() =
        runTest {
            val engine = FakePlayerEngine()
            engine.state.value = PlaybackSessionState(status = PlaybackStatus.PLAYING, positionMs = 3_000L, canResume = false)
            val controls = createControls(engine, backgroundScope)

            controls.dispatch(ControlAction.SessionDecodeMode(VideoDecodeMode.SOFTWARE_ONLY))

            assertTrue(engine.sessionDecodeModeCalls.isEmpty())
        }

    /** 处于逐帧查看模式并呈现某帧时切换解码模式，确认保持逐帧模式并清除旧帧快照以与重建位置同步。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun playbackControls_sessionDecodeModeDuringFrameStep_keepsModeAndClearsStaleFrameLabel() =
        runTest {
            val engine = FakePlayerEngine()
            engine.state.value =
                PlaybackSessionState(
                    status = PlaybackStatus.PAUSED,
                    positionMs = 4_000L,
                    durationMs = 10_000L,
                    seekable = true,
                    canResume = true,
                )
            engine.enterFrameStepResult =
                FrameStepResult.Success(presentedPtsUs = 4_000_000L, atFirstFrame = false, atLastFrame = false)
            val controlScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
            try {
                val controls = createControls(engine, controlScope)

                controls.dispatch(ControlAction.ToggleFrameStepMode)
                assertTrue(controls.state.value.frameStepEnabled)
                assertEquals(engine.enterFrameStepResult, controls.state.value.frame)

                controls.dispatch(ControlAction.SessionDecodeMode(VideoDecodeMode.SOFTWARE_ONLY))

                assertEquals(listOf(VideoDecodeMode.SOFTWARE_ONLY), engine.sessionDecodeModeCalls)
                assertTrue(controls.state.value.frameStepEnabled)
                assertNull(controls.state.value.frame)
            } finally {
                controlScope.cancel()
            }
        }

    private fun createControls(
        engine: FakePlayerEngine,
        scope: CoroutineScope,
        onCallback: () -> Unit = {},
    ): PlaybackControls =
        PlaybackControls(
            system = FakeSystemControlGateway(),
            engine = engine,
            library = EmptyPlaylistRepository,
            equalizers = EqualizerManager(InMemoryPreferencesDataStore()),
            scope = scope,
            callbacks =
                PlaybackControlCallbacks(
                    mediaChanged = { onCallback() },
                    reopenForLoop = { onCallback() },
                    pauseAndSave = { onCallback() },
                    rememberAudio = { onCallback() },
                    rememberSpeed = { onCallback() },
                    rememberBrightness = { onCallback() },
                ),
            elapsedRealtime = { 0L },
        )

    /** 零磁盘 IO 的纯内存偏好存储替身，确保控制层单元测试毫秒级完成且彼此独立。 */
    private class InMemoryPreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())

        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            transform(state.value).also { state.value = it }
    }

    /** 提供固定亮度与音量且不触发外部系统设置事件的纯 JVM 测试网关。 */
    private class FakeSystemControlGateway : SystemControlGateway {
        override fun readBrightnessFloat(): Float = 0.5f

        override fun readBrightnessInt(): Int = 128

        override fun readMediaVolumePercent(): Int = 50

        override fun setMediaVolumePercent(percent: Int) = Unit

        override fun recommendedUnlockTimeoutMs(): Long = 5_000L

        override fun observeSystemSettingsChanges(): Flow<Unit> = emptyFlow()
    }

    /** 返回空播放列表的轻量仓库替身，供控制层单测隔离播放列表依赖。 */
    private object EmptyPlaylistRepository : PlaylistRepository {
        override val playlists: Flow<List<PlaylistSummary>> = flowOf(emptyList())

        override fun items(playlistId: Long): Flow<List<PlaylistItem>> = flowOf(emptyList())

        override suspend fun createAndAdd(
            name: String,
            source: MediaSource,
        ): Long = 0L

        override suspend fun add(
            playlistId: Long,
            source: MediaSource,
        ): Long = 0L

        override suspend fun rename(
            playlistId: Long,
            name: String,
        ) = Unit

        override suspend fun remove(playlistId: Long) = Unit

        override suspend fun removeItem(itemId: Long) = Unit

        override suspend fun moveItem(
            playlistId: Long,
            itemId: Long,
            newIndex: Int,
        ) = Unit
    }

    /** 记录单会话解码模式调用并提供可配置媒体信息文本的播放引擎替身。 */
    private class FakePlayerEngine : PlayerEngine {
        override val state = MutableStateFlow(PlaybackSessionState())
        val sessionDecodeModeCalls = mutableListOf<VideoDecodeMode?>()
        var currentMediaInfo: String = ""
        var enterFrameStepResult: FrameStepResult =
            FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)

        override suspend fun enterFrameStepMode(): FrameStepResult = enterFrameStepResult

        override fun setSessionDecodeMode(mode: VideoDecodeMode?) {
            sessionDecodeModeCalls += mode
        }

        override fun mediaInfo(): String = currentMediaInfo

        override suspend fun open(
            source: MediaSource,
            settings: AppSettings,
            positionMs: Long,
            startPaused: Boolean,
        ) = Unit

        override fun play() = Unit

        override fun restart(): Boolean = false

        override fun pause() = Unit

        override fun seek(
            positionMs: Long,
            precise: Boolean,
        ) = Unit

        override suspend fun step(direction: FrameStepDirection): FrameStepResult = enterFrameStepResult

        override fun stop() = Unit

        override fun attach(
            video: SurfaceView,
            subtitles: SurfaceView,
        ) = Unit

        override fun detach() = Unit

        override fun setAudioOnly(enabled: Boolean) = Unit

        override fun selectAudio(id: String) = Unit

        override fun selectSubtitle(id: String?) = Unit

        override fun selectVideo(id: String) = Unit

        override fun setScale(mode: VideoScaleMode) = Unit

        override suspend fun addSubtitle(
            uri: Uri,
            displayName: String?,
        ): String? = null

        override suspend fun setSpeed(speed: Float): Boolean = true

        override fun setTimeStretching(enabled: Boolean): Boolean = true

        override fun setAudioDelay(delayUs: Long) = Unit

        override fun setSubtitleDelay(delayUs: Long) = Unit

        override fun setEqualizer(curve: EqualizerCurve?) = Unit

        override fun close() = Unit
    }
}
