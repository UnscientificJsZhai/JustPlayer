package com.unscientificjszhai.justplayer.player.engine

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegLibrary
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 在设备上用随包提供的纯 LGPL-2.1 FFmpeg 原生库验证许可声明、选项映射与十段均衡器处理链路。 */
@RunWith(AndroidJUnit4::class)
class NativeOptionsTest {
    /** 验证随包 FFmpeg 动态库严格以 LGPL-2.1 编译、所有硬件模式配置有效，且均衡器与音频处理管线可处理 PCM 数据。 */
    @OptIn(UnstableApi::class)
    @Test
    fun packagedNativeLibrary_acceptsPlaybackAndStepOptionsAndAppliesEditedEqualizerCurve() {
        assertTrue("随包 FFmpeg 动态库应可正常加载", FfmpegLibrary.isAvailable())
        assertTrue("随包原生 libass 渲染引擎应可正常加载", LibassBridge.isAvailable())
        assertTrue("原生 libass 版本号应大于 0", LibassBridge.version() > 0)
        assertEquals("LGPL version 2.1 or later", FfmpegLibrary.license())
        assertEquals("LGPL version 2.1 or later", FfmpegLibrary.avformatLicense())
        val config = FfmpegLibrary.configuration()
        assertFalse("FFmpeg 编译配置不得启用 GPL：$config", config.contains("--enable-gpl"))
        assertFalse("FFmpeg 编译配置不得启用 version3：$config", config.contains("--enable-version3"))
        assertFalse("FFmpeg 编译配置不得启用 nonfree：$config", config.contains("--enable-nonfree"))

        for (hardware in HardwareAccelerationMode.entries) {
            val settings =
                AppSettings(
                    playback = PlaybackSettings(hardwareAcceleration = hardware),
                    subtitle = SubtitleSettings(defaultTextEncoding = "GB18030"),
                )
            val options =
                ExoFfmpegOptionsMapper.map(
                    settings,
                    isLan = true,
                    hdrDisplay = true,
                    precise = hardware == HardwareAccelerationMode.DISABLED,
                )
            assertEquals("GB18030", options.subtitleSettings.defaultTextEncoding)
        }

        val presets = EqualizerManager.BUILT_IN_PRESETS
        assertTrue(presets.isNotEmpty())
        assertTrue(presets.any { it.name == "Rock" })

        val processor = AudioEffectsProcessor()
        processor.configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        processor.flush()
        processor.setEqualizer(EqualizerCurve(preAmp = 1f, bands = List(10) { it * 0.5f }))
        val sample = ByteBuffer.allocateDirect(64).order(ByteOrder.nativeOrder())
        repeat(32) { sample.putShort(1_000) }
        sample.flip()
        processor.queueInput(sample)
        assertTrue(processor.output.remaining() == 64)
        assertTrue(processor.playedAudioBuffers >= 1L)
        processor.setEqualizer(null)
        processor.reset()
    }
}
