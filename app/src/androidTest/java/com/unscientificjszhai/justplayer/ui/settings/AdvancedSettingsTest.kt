package com.unscientificjszhai.justplayer.ui.settings

import android.Manifest
import android.os.Build
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.MainActivity
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource

/** 通过真实 Activity 验证高级缓冲设置的输入限制以及离线许可页面的展开状态。 */
class AdvancedSettingsTest {
    @get:Rule(order = 0)
    val mediaPermission =
        object : ExternalResource() {
            override fun before() {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val permission =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        Manifest.permission.READ_MEDIA_VIDEO
                    } else {
                        Manifest.permission.READ_EXTERNAL_STORAGE
                    }
                instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, permission)
            }
        }

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<MainActivity>()

    /** 分别输入过小、过大和有效的局域网缓冲值，确认仅有效值可保存，重建 Activity 后仍显示已保存的毫秒数。 */
    @Test fun invalidBuffersCannotBeSavedAndValidChangesSurviveRecreation() {
        openSettings()
        compose.onNode(hasClickAction() and hasText("高级播放")).performClick()
        compose.onNodeWithText("局域网播放缓冲").performScrollTo().performClick()
        val field = compose.onNode(hasSetTextAction())
        val original = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        try {
            field.performTextReplacement("99")
            compose.onNodeWithText("保存").assertIsNotEnabled()
            field.performTextReplacement("60001")
            compose.onNodeWithText("保存").assertIsNotEnabled()
            field.performTextReplacement("2850")
            compose.onNodeWithText("保存").assertIsEnabled().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("2850 毫秒"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.activityRule.scenario.recreate()
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("2850 毫秒"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("2850 毫秒", useUnmergedTree = true).assertIsDisplayed()
        } finally {
            compose.onNodeWithText("局域网播放缓冲").performClick()
            field.performTextReplacement(original)
            compose.onNodeWithText("保存").performClick()
        }
    }

    /** 从设置进入关于页面，确认入口位于开源组件许可上方并展示应用图标、项目名与带 `-debug` 后缀的版本号。 */
    @Test fun aboutScreenDisplaysIconAppNameAndDebugVersion() {
        openSettings()
        val aboutNode = compose.onNode(hasClickAction() and hasText("关于")).performScrollTo()
        val licensesNode = compose.onNode(hasClickAction() and hasText("开源组件许可与归属声明")).performScrollTo()
        val aboutTop = aboutNode.fetchSemanticsNode().boundsInRoot.top
        val licensesTop = licensesNode.fetchSemanticsNode().boundsInRoot.top
        assertTrue("关于入口应位于开源组件许可上方", aboutTop < licensesTop)
        aboutNode.performClick()
        compose.onNode(hasContentDescription("应用图标")).assertIsDisplayed()
        compose.onNodeWithText("JustPlayer").assertIsDisplayed()
        compose.onNodeWithText("0.1.0-debug").assertIsDisplayed()
    }

    /** 展开 FFmpeg 的离线许可，确认使用声明可见、重建 Activity 后保持展开，收起后隐藏许可证正文。 */
    @Test fun ffmpegUseNoticeAndOfflineLicenseSurviveActivityRecreation() {
        openSettings()
        compose.onNode(hasClickAction() and hasText("开源组件许可与归属声明")).performScrollTo().performClick()
        val name = hasText("FFmpeg")
        val useNotice = compose.onNodeWithText("JustPlayer 动态链接以严格 LGPL-2.1 模式编译的 FFmpeg", substring = true, useUnmergedTree = true)
        val terms = compose.onNodeWithText("GNU LESSER GENERAL PUBLIC LICENSE", substring = true)
        compose.waitUntil(8_000) { compose.onAllNodes(name).fetchSemanticsNodes().isNotEmpty() }
        useNotice.assertIsDisplayed()
        compose.onNode(name and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已收起许可正文")).performClick()
        terms.assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        compose.onNode(name and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开许可正文")).assertExists().performClick()
        terms.assertDoesNotExist()
        useNotice.assertIsDisplayed()
    }

    private fun openSettings() {
        val settings = hasContentDescription("设置")
        compose.waitUntil(8_000) {
            compose.onAllNodes(settings).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNode(settings).performClick()
    }
}
