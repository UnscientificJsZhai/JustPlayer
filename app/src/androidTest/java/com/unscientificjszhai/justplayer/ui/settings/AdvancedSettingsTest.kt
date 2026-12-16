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
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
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
        compose.onNode(hasClickAction() and hasText("高级播放")).performScrollTo().performClick()
        compose.onNodeWithText("局域网播放缓冲").performScrollTo().performClick()
        val field = compose.onNode(hasSetTextAction())
        val original = field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        val target = if (original == "2850") "2851" else "2850"

        fun awaitBuffer(value: String) {
            val row = hasText("局域网播放缓冲") and hasText("$value 毫秒")
            compose.waitUntil(5_000) {
                compose.onAllNodes(row).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNode(row).performScrollTo().assertIsDisplayed()
        }

        try {
            field.performTextReplacement((SettingsValues.networkCachingMs.first - 1).toString())
            compose.onNodeWithText("保存").assertIsNotEnabled()
            field.performTextReplacement((SettingsValues.networkCachingMs.last + 1).toString())
            compose.onNodeWithText("保存").assertIsNotEnabled()
            field.performTextReplacement(target)
            closeSoftKeyboard()
            compose.onNodeWithText("保存").assertIsEnabled().performClick()
            awaitBuffer(target)
            compose.activityRule.scenario.recreate()
            awaitBuffer(target)
        } finally {
            val ready = hasText("局域网播放缓冲") or hasSetTextAction()
            compose.waitUntil(8_000) {
                compose.onAllNodes(ready).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            if (compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()) {
                compose.onNodeWithText("局域网播放缓冲").performScrollTo().performClick()
            }
            field.performTextReplacement(original)
            closeSoftKeyboard()
            compose.onNodeWithText("保存").performClick()
            awaitBuffer(original)
        }
    }

    /** 展开与收起 FFmpeg 的离线许可卡片，确认使用声明始终可见、展开显示许可证正文、收起后隐藏正文。 */
    @Test fun ffmpegUseNoticeAndOfflineLicense_expandAndCollapseTerms() {
        openSettings()
        compose.onNode(hasClickAction() and hasText("开源组件许可与归属声明")).performScrollTo().performClick()
        val name = hasText("FFmpeg")
        val useNotice = compose.onNodeWithText("JustPlayer 动态链接以严格 LGPL-2.1 模式编译的 FFmpeg", substring = true, useUnmergedTree = true)
        val heading = hasText("GNU LESSER GENERAL PUBLIC LICENSE", substring = true)
        val terms = compose.onNode(heading)
        val list = compose.onNode(hasScrollToNodeAction())
        compose.waitUntil(8_000) { compose.onAllNodes(name).fetchSemanticsNodes().isNotEmpty() }
        useNotice.assertIsDisplayed()
        terms.assertDoesNotExist()
        compose.onNode(name and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已收起许可正文")).performClick()
        list.performScrollToNode(heading)
        terms.assertIsDisplayed()
        list.performScrollToNode(name)
        compose.onNode(name and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开许可正文")).performClick()
        compose.onNode(name and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已收起许可正文")).assertIsDisplayed()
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
