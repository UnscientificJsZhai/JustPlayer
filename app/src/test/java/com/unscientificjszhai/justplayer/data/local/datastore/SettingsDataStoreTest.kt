package com.unscientificjszhai.justplayer.data.local.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.AppearanceSettings
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.DefaultScreenOrientation
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.RecentPlaybackBrightness
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.domain.model.ThemeMode
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 验证全局设置落盘、取值归一化、并发更新与异常配置处理。 */
class SettingsDataStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val file get() = File(temp.root, "settings.preferences_pb")

    /** 向新建的设置存储写入非默认选项，关闭并重开同一文件，确认读回的设置与写入值一致。 */
    @Test
    fun savedSettings_surviveClosingAndReopeningTheStore() =
        runTest {
            val expected =
                AppSettings(
                    appearance = AppearanceSettings(themeMode = ThemeMode.DARK, showAllFolders = true),
                    playback =
                        PlaybackSettings(
                            decodeMode = VideoDecodeMode.SOFTWARE_ONLY,
                            defaultOrientation = DefaultScreenOrientation.LANDSCAPE,
                            fastSeekEnabled = true,
                        ),
                    control = ControlSettings(holdForDoubleSpeed = true),
                    subtitle = SubtitleSettings(preferredLanguageTag = "ja", fontSizeSp = 24),
                    advanced =
                        AdvancedPlaybackSettings(
                            networkCachingMs = 3000,
                            stereoDownmixEnabled = true,
                            preferFfmpegAudio = true,
                        ),
                )
            val writerJob = SupervisorJob()
            val writer = createStore(CoroutineScope(writerJob + Dispatchers.IO))
            try {
                assertEquals(AppSettings(), writer.settings.first())
                writer.update { expected }
            } finally {
                writerJob.cancelAndJoin()
            }

            assertEquals(expected, createStore(backgroundScope).settings.first())
        }

    /** 读取或更新含越界缓冲时长、越界字幕字号及未知编码的设置时，自动钳制至合法区间并回退 UTF-8。 */
    @Test
    fun outOfRangeValues_areNormalizedOnReadAndUpdate() =
        runTest {
            val data = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
            data.edit {
                it[stringPreferencesKey("global_settings")] =
                    """{"subtitle":{"fontSizeSp":2,"defaultTextEncoding":"INVALID-CHARSET"},"advanced":{"networkCachingMs":999999}}"""
            }
            val store = SettingsDataStore(data)
            val loaded = store.settings.first()
            assertEquals(SettingsValues.subtitleSizeSp.first, loaded.subtitle.fontSizeSp)
            assertEquals("UTF-8", loaded.subtitle.defaultTextEncoding)
            assertEquals(SettingsValues.networkCachingMs.last, loaded.advanced.networkCachingMs)

            store.update {
                it.copy(
                    subtitle = it.subtitle.copy(fontSizeSp = 999, defaultTextEncoding = "unknown!"),
                    advanced = it.advanced.copy(networkCachingMs = 1),
                )
            }
            val updated = store.settings.first()
            assertEquals(SettingsValues.subtitleSizeSp.last, updated.subtitle.fontSizeSp)
            assertEquals("UTF-8", updated.subtitle.defaultTextEncoding)
            assertEquals(SettingsValues.networkCachingMs.first, updated.advanced.networkCachingMs)
        }

    /** 用调整时间前后及过期边界查询记忆亮度，确认仅在 30 分钟有效期内恢复。 */
    @Test
    fun recentBrightness_isRestoredOnlyWithinItsInactivityWindow() {
        val savedAt = 1_800_000_000_000L
        val brightness = RecentPlaybackBrightness(.7f, savedAt)
        val thirtyMinutes = 30 * 60_000L
        assertEquals(.7f, brightness.valueAt(savedAt + thirtyMinutes - 1))
        assertEquals(null, brightness.valueAt(savedAt + thirtyMinutes))
        assertEquals(null, brightness.valueAt(savedAt - 1))
    }

    /** 并发更新主题和长按倍速手势，等待两个更新完成，确认两项修改均被保留。 */
    @Test
    fun concurrentUpdates_preserveBothChanges() =
        runTest {
            val store = createStore(backgroundScope)
            val changeTheme =
                launch { store.update { it.copy(appearance = it.appearance.copy(themeMode = ThemeMode.LIGHT)) } }
            val changeGesture =
                launch { store.update { it.copy(control = it.control.copy(holdForDoubleSpeed = true)) } }

            changeTheme.join()
            changeGesture.join()

            val saved = store.settings.first()
            assertEquals(ThemeMode.LIGHT, saved.appearance.themeMode)
            assertEquals(true, saved.control.holdForDoubleSpeed)
        }

    /** 写入损坏的设置 JSON 后读取设置流并执行一次更新，确认读到默认值且后续保存可恢复正常。 */
    @Test
    fun corruptedJson_fallsBackToDefaultSettingsAndRecoversOnUpdate() =
        runTest {
            val data = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
            data.edit { it[stringPreferencesKey("global_settings")] = "{corrupted" }

            val store = SettingsDataStore(data)
            assertEquals(AppSettings(), store.settings.first())

            store.update { it.copy(appearance = it.appearance.copy(themeMode = ThemeMode.DARK)) }
            assertEquals(
                ThemeMode.DARK,
                store.settings
                    .first()
                    .appearance.themeMode,
            )
        }

    /** 读取仅包含旧字段名且缺失新解码模式与音频开关的 JSON 时，安全忽略未知键并回退默认值。 */
    @Test
    fun legacyJsonWithRemovedHardwareField_fallsBackToNewDefaultsCleanly() =
        runTest {
            val data = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
            data.edit {
                it[stringPreferencesKey("global_settings")] =
                    """{"playback":{"hardwareAcceleration":"FULL","fastSeekEnabled":true},"advanced":{"networkCachingMs":800}}"""
            }

            val store = SettingsDataStore(data)
            val loaded = store.settings.first()
            assertEquals(VideoDecodeMode.HARDWARE_PREFER, loaded.playback.decodeMode)
            assertEquals(true, loaded.playback.fastSeekEnabled)
            assertEquals(800, loaded.advanced.networkCachingMs)
            assertEquals(false, loaded.advanced.stereoDownmixEnabled)
            assertEquals(false, loaded.advanced.preferFfmpegAudio)
        }

    private fun createStore(scope: CoroutineScope) = SettingsDataStore(PreferenceDataStoreFactory.create(scope = scope) { file })
}
