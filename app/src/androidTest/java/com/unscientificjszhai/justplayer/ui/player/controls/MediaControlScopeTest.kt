package com.unscientificjszhai.justplayer.ui.player.controls

import com.unscientificjszhai.justplayer.player.engine.EngineTrack
import com.unscientificjszhai.justplayer.player.engine.ExoFfmpegPlayerEngine
import com.unscientificjszhai.justplayer.player.engine.FrameStepDirection
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlaybackTestEnvironment
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

/** 在播放引擎会话与控制面板间验证视频换轨后的逐帧状态重置。 */
class MediaControlScopeTest {
    /** 暂停换轨前后沿用真实控制层，确认原轨尾帧不会锁住新轨的前进一步。 */
    @Test
    fun pausedVideoSwitchClearsPreviousTrackFrame() =
        runBlocking {
            withContext(Dispatchers.Main) {
                val env = PlaybackTestEnvironment()
                val engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, env.remote)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                val first = EngineTrack("video/1", "主画面", selected = true)
                val second = EngineTrack("video/2", "第二角度", selected = false)
                val playback = PlaybackSessionState(status = PlaybackStatus.PAUSED, videoTracks = listOf(first, second))
                val lastFrame = FrameStepResult.Success(1_000_000, atFirstFrame = false, atLastFrame = true)
                val steppingEngine =
                    object : PlayerEngine by engine {
                        override val state = MutableStateFlow(playback)

                        override suspend fun step(direction: FrameStepDirection) = lastFrame
                    }
                try {
                    PlaybackControlsFixture(env.context, steppingEngine, scope).use { fixture ->
                        val control = fixture.controls
                        control.onPlayback(playback)
                        control.dispatch(ControlAction.Step(FrameStepDirection.FORWARD))
                        withTimeout(5000.milliseconds) { control.state.first { !it.stepping && it.frame == lastFrame } }

                        control.onPlayback(playback.copy(videoTracks = listOf(first.copy(selected = false), second)))
                        assertEquals(lastFrame, control.state.value.frame)

                        control.onPlayback(playback.copy(videoTracks = listOf(first.copy(selected = false), second.copy(selected = true))))
                        assertNull(control.state.value.frame)
                        assertFalse(control.state.value.stepping)
                    }
                } finally {
                    scope.cancel()
                    engine.close()
                }
            }
        }
}
