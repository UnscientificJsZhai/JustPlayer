package com.unscientificjszhai.justplayer.data.local.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.AppearanceSettings
import com.unscientificjszhai.justplayer.domain.model.BackgroundPlayAction
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.DeblockingMode
import com.unscientificjszhai.justplayer.domain.model.DefaultScreenOrientation
import com.unscientificjszhai.justplayer.domain.model.FileSortDirection
import com.unscientificjszhai.justplayer.domain.model.FileSortField
import com.unscientificjszhai.justplayer.domain.model.FileSortOption
import com.unscientificjszhai.justplayer.domain.model.HardwareAccelerationMode
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.RecentPlaybackBrightness
import com.unscientificjszhai.justplayer.domain.model.ResumePolicy
import com.unscientificjszhai.justplayer.domain.model.SubtitleBackgroundStyle
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.domain.model.ThemeMode
import com.unscientificjszhai.justplayer.domain.model.VideoRendererOption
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

/** 验证全局设置落盘、并发更新与旧配置的兼容读取。 */
class SettingsDataStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val file get() = File(temp.root, "settings.preferences_pb")

    /** 向新建的设置存储写入五组非默认选项，关闭并重开同一文件，确认读回的设置与写入值一致。 */
    @Test
    fun allSettings_surviveClosingAndReopeningTheStore() =
        runTest {
            val expected =
                AppSettings(
                    appearance =
                        AppearanceSettings(
                            themeMode = ThemeMode.DARK,
                            useDynamicColor = false,
                            showAllFolders = true,
                            fileSort = FileSortOption(FileSortField.CREATED_TIME, FileSortDirection.DESCENDING),
                        ),
                    playback =
                        PlaybackSettings(
                            hardwareAcceleration = HardwareAccelerationMode.DECODING_ONLY,
                            defaultOrientation = DefaultScreenOrientation.LANDSCAPE,
                            backgroundAction = BackgroundPlayAction.BACKGROUND_AUDIO,
                            resumePolicy = ResumePolicy.ASK_ON_OPEN,
                            fastSeekEnabled = true,
                            playlistTransitionToastEnabled = false,
                            rememberAudioDelayPerMedia = true,
                            rememberPlaybackSpeedPerMedia = true,
                            recentBrightness = RecentPlaybackBrightness(.7f, 1_800_000_000_000L),
                        ),
                    control =
                        ControlSettings(
                            doubleTapGestureEnabled = false,
                            holdForDoubleSpeed = true,
                            tapPlaybackEnabled = true,
                            showSeekStepButtons = false,
                        ),
                    subtitle =
                        SubtitleSettings(
                            autoLoadExternalSubtitles = false,
                            preferredLanguageTag = "ja",
                            fontSizeSp = 28,
                            textColorArgb = 0xFFFFFF00,
                            backgroundStyle = SubtitleBackgroundStyle.OPAQUE_BOX,
                            boldText = true,
                            defaultTextEncoding = "SHIFT_JIS",
                        ),
                    advanced =
                        AdvancedPlaybackSettings(
                            networkCachingMs = 3000,
                            timeStretchingAudio = false,
                            videoRenderer = VideoRendererOption.ANDROID_SURFACE,
                            deblockingMode = DeblockingMode.FULL,
                            frameSkipEnabled = true,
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

    /** 读取含未知枚举、额外字段和缺失字段的配置，确认无效选项回退到默认值，已识别的动态颜色选项仍生效。 */
    @Test
    fun missingFieldsAndUnknownEnum_useDefaultsAndPreserveRecognizedOptions() =
        runTest {
            val data = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
            data.edit {
                it[stringPreferencesKey("global_settings")] =
                    """{"appearance":{"themeMode":"OLD_MODE","useDynamicColor":false},"unused":6}"""
            }

            val settings = SettingsDataStore(data).settings.first()
            assertEquals(AppSettings(appearance = AppearanceSettings(useDynamicColor = false)), settings)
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

    private fun createStore(scope: CoroutineScope) = SettingsDataStore(PreferenceDataStoreFactory.create(scope = scope) { file })
}
