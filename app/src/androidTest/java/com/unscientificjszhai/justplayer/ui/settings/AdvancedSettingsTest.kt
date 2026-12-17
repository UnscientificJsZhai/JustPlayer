package com.unscientificjszhai.justplayer.ui.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在高级播放设置页面上验证局域网缓冲输入校验以及立体声下混、FFmpeg 音频优先开关交互与意图分发。 */
@RunWith(AndroidJUnit4::class)
class AdvancedSettingsTest {
    @get:Rule
    val compose = createComposeRule()

    /** 输入小于最小允许值的局域网缓冲毫秒数时，保存按钮应保持禁用。 */
    @Test
    fun networkBufferDialog_belowMinCachingMs_disablesSaveButton() {
        compose.setContent { AdvancedSettingsContent {} }

        compose.onNodeWithText("局域网播放缓冲").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement((SettingsValues.networkCachingMs.first - 1).toString())

        compose.onNodeWithText("保存").assertIsNotEnabled()
    }

    /** 输入大于最大允许值的局域网缓冲毫秒数时，保存按钮应保持禁用。 */
    @Test
    fun networkBufferDialog_aboveMaxCachingMs_disablesSaveButton() {
        compose.setContent { AdvancedSettingsContent {} }

        compose.onNodeWithText("局域网播放缓冲").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement((SettingsValues.networkCachingMs.last + 1).toString())

        compose.onNodeWithText("保存").assertIsNotEnabled()
    }

    /** 输入合法范围内的局域网缓冲毫秒数并点击保存时，分发更新该毫秒数的高级设置意图。 */
    @Test
    fun networkBufferDialog_validCachingMs_enablesSaveAndDispatchesAdvancedUpdate() {
        val intents = mutableListOf<SettingsIntent>()
        compose.setContent { AdvancedSettingsContent(intents::add) }

        compose.onNodeWithText("局域网播放缓冲").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("2850")
        compose.onNodeWithText("保存").assertIsEnabled().performClick()

        compose.runOnIdle {
            val intent = intents.single() as SettingsIntent.Advanced
            assertEquals(2850, intent.change(AdvancedPlaybackSettings()).networkCachingMs)
        }
    }

    /** 切换“多声道音频立体声下混”开关时，应同步更新开关状态并分发对应的 `stereoDownmixEnabled` 高级设置意图。 */
    @Test
    fun stereoDownmixToggle_clickUpdatesStateAndDispatchesAdvancedIntent() {
        val persisted = mutableListOf<Boolean>()
        compose.setContent {
            var advanced by remember { mutableStateOf(AdvancedPlaybackSettings()) }
            SettingsScreen(
                state = SettingsState(settings = AppSettings(advanced = advanced)),
                category = SettingsCategory.ADVANCED.name,
                onIntent = { intent ->
                    if (intent is SettingsIntent.Advanced) {
                        advanced = intent.change(advanced)
                        persisted += advanced.stereoDownmixEnabled
                    }
                },
                onOpen = {},
                onBack = {},
                onSelectCategory = {},
            )
        }

        val toggle = compose.onNodeWithText("多声道音频立体声下混").performScrollTo()
        toggle.assertIsOff().performClick()
        toggle.assertIsOn().performClick()
        toggle.assertIsOff()

        compose.runOnIdle {
            assertEquals(listOf(true, false), persisted)
        }
    }

    /** 切换“优先使用 FFmpeg 解码音频”开关时，应同步更新开关状态并分发对应的 `preferFfmpegAudio` 高级设置意图。 */
    @Test
    fun preferFfmpegAudioToggle_clickUpdatesStateAndDispatchesAdvancedIntent() {
        val persisted = mutableListOf<Boolean>()
        compose.setContent {
            var advanced by remember { mutableStateOf(AdvancedPlaybackSettings()) }
            SettingsScreen(
                state = SettingsState(settings = AppSettings(advanced = advanced)),
                category = SettingsCategory.ADVANCED.name,
                onIntent = { intent ->
                    if (intent is SettingsIntent.Advanced) {
                        advanced = intent.change(advanced)
                        persisted += advanced.preferFfmpegAudio
                    }
                },
                onOpen = {},
                onBack = {},
                onSelectCategory = {},
            )
        }

        val toggle = compose.onNodeWithText("优先使用 FFmpeg 解码音频").performScrollTo()
        toggle.assertIsOff().performClick()
        toggle.assertIsOn().performClick()
        toggle.assertIsOff()

        compose.runOnIdle {
            assertEquals(listOf(true, false), persisted)
        }
    }

    @androidx.compose.runtime.Composable
    private fun AdvancedSettingsContent(onIntent: (SettingsIntent) -> Unit) {
        SettingsScreen(
            state = SettingsState(settings = AppSettings()),
            category = SettingsCategory.ADVANCED.name,
            onIntent = onIntent,
            onOpen = {},
            onBack = {},
            onSelectCategory = {},
        )
    }
}
