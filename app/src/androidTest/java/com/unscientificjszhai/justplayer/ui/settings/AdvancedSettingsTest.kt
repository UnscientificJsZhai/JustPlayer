package com.unscientificjszhai.justplayer.ui.settings

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.unscientificjszhai.justplayer.MainActivity
import org.junit.Rule
import org.junit.Test

/** 通过真实 Activity 验证高级缓冲设置的输入限制以及离线许可页面的展开状态。 */
class AdvancedSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    /** 分别输入过小、过大和有效的局域网缓冲值，确认仅有效值可保存，重建 Activity 后仍显示已保存的毫秒数。 */
    @Test fun invalidBuffersCannotBeSavedAndValidChangesSurviveRecreation() {
        compose.onNodeWithContentDescription("设置").performClick()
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

    /** 在设置中展开 LibVLC 的离线许可，核对确切构件版本，确认重建 Activity 后保持展开，收起后隐藏版本详情。 */
    @Test fun offlineLicenseDisclosureIncludesExactVersionAndExpandableText() {
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNode(hasClickAction() and hasText("开源组件许可与归属声明")).performScrollTo().performClick()
        val name = hasText("LibVLC for Android")
        compose.waitUntil(8_000) { compose.onAllNodes(name).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(name and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已收起许可正文")).performClick()
        compose.onNodeWithText("org.videolan.android:libvlc-all:4.0.0-eap29").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        compose.onNode(name and SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开许可正文")).assertExists().performClick()
        compose.onNodeWithText("org.videolan.android:libvlc-all:4.0.0-eap29").assertDoesNotExist()
    }
}
