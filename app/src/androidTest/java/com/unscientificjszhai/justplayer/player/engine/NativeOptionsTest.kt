package com.unscientificjszhai.justplayer.player.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.MediaPlayer

/** 在设备上用随包提供的 LibVLC 验证播放选项与均衡器接口可实际使用。 */
@RunWith(AndroidJUnit4::class)
class NativeOptionsTest {
    /** 遍历硬件加速模式创建原生 VLC 实例，检查内置均衡预设可读，并在真实播放器上启用自定义十段曲线后成功关闭。 */
    @Test
    fun packagedNativeLibrary_acceptsPlaybackAndStepOptionsAndAppliesEditedEqualizerCurve() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (hardware in HardwareAccelerationMode.entries) {
            val settings =
                AppSettings(
                    playback = PlaybackSettings(hardwareAcceleration = hardware),
                    subtitle = SubtitleSettings(defaultTextEncoding = "GB18030"),
                )
            val options =
                VlcEngineOptionsMapper.map(
                    settings,
                    isLan = true,
                    hdrDisplay = true,
                    precise =
                        hardware == HardwareAccelerationMode.DISABLED,
                )
            val lib = LibVLC(context, options.instanceOptions)
            try {
                assertTrue(MediaPlayer.Equalizer.getPresetCount() > 0)
                assertNotNull(MediaPlayer.Equalizer.getPresetName(0))
                val player = MediaPlayer(lib)
                try {
                    assertTrue(EqualizerManager.apply(player, EqualizerCurve(preAmp = 1f, bands = List(10) { it * 0.5f })))
                    assertTrue(EqualizerManager.apply(player, null))
                } finally {
                    player.release()
                }
            } finally {
                lib.release()
            }
        }
    }
}
