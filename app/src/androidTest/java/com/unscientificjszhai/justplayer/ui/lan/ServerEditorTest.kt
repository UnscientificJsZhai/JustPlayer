package com.unscientificjszhai.justplayer.ui.lan

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** 验证局域网服务器表单切换布局时的输入和操作。 */
class ServerEditorTest {
    @get:Rule
    val compose = createComposeRule()

    /** 窗口从高变矮后保留地址和登录信息，连接时阻止重复提交并保留取消操作。 */
    @Test
    fun shortWindow_preservesInputAndKeepsActionsReachable() {
        val initial =
            LanServerConfig(
                displayName = "",
                protocol = LanProtocol.SMB,
                host = "",
                shareOrBasePath = "",
            )
        val height = mutableIntStateOf(900)
        val busy = mutableStateOf(false)
        val intents = mutableListOf<ServersIntent>()

        compose.setContent {
            WithWindowHeight(height.intValue.dp) {
                ServerEditor(
                    initial,
                    login = false,
                    existing = false,
                    busy = busy.value,
                    error = null,
                    modifier = Modifier.heightIn(max = height.intValue.dp),
                    onIntent = intents::add,
                )
            }
        }

        compose.onNodeWithText("服务器地址").performTextReplacement("smb://nas.local")
        // 先收起输入法，避免键盘改变表单位置后，点击仍落在开关原来的坐标。
        closeSoftKeyboard()
        compose
            .onNode(hasText("匿名或访客访问") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .performScrollTo()
            .assertIsOn()
            .performClick()
            .assertIsOff()
        compose.onNodeWithText("用户名").performScrollTo().performTextReplacement("reader")
        compose.onNodeWithText("密码").performScrollTo().performTextReplacement("fixture-password")
        // 在模拟矮窗口前收起真实输入法，避免将竖屏键盘高度再次从 360 dp 中扣除。
        closeSoftKeyboard()
        compose.runOnIdle { height.intValue = 360 }
        compose.onNodeWithText("连接并添加").assertIsDisplayed().performClick()
        compose.runOnIdle {
            val submission = intents.single() as ServersIntent.Save
            assertEquals("nas.local", submission.config.host)
            assertEquals("reader", submission.config.username)
            assertEquals("fixture-password", submission.password)
            busy.value = true
        }
        compose.onNodeWithText("正在连接…").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("取消").assertIsDisplayed().performClick()
        compose.runOnIdle { assertSame(ServersIntent.Dismiss, intents.last()) }
    }

    /** 模拟键盘弹出后仅剩 152 dp 高度，确认表单可以滚动，右侧两个操作都能通过触摸触发。 */
    @Test
    fun compactWindow_keepsActionsBesideScrollableFields() {
        val initial = LanServerConfig(displayName = "", protocol = LanProtocol.SMB, host = "nas.local", shareOrBasePath = "")
        val intents = mutableListOf<ServersIntent>()
        compose.setContent {
            WithWindowHeight(152.dp) {
                ServerEditor(
                    initial,
                    login = false,
                    existing = false,
                    busy = false,
                    error = null,
                    modifier = Modifier.widthIn(max = 320.dp).heightIn(max = 152.dp),
                    onIntent = intents::add,
                )
            }
        }
        compose.onNodeWithText("更多选项").performScrollTo().assertIsDisplayed()
        val fields = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInRoot
        val cancel = compose.onNodeWithContentDescription("取消").assertIsDisplayed()
        val connect = compose.onNodeWithContentDescription("连接并添加").assertIsDisplayed()
        val left = cancel.fetchSemanticsNode().touchBoundsInRoot
        val right = connect.fetchSemanticsNode().touchBoundsInRoot
        assertTrue("操作应在表单右侧并排显示", fields.right <= left.left && left.right <= right.left + 1f)
        connect.performTouchInput { click() }
        cancel.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals("nas.local", (intents.first() as ServersIntent.Save).config.host)
            assertSame(ServersIntent.Dismiss, intents.last())
        }
    }

    /** 在较矮的账号表单中展开更多选项，首个字段自动滚到可见区域，再点一次可收起。 */
    @Test
    fun shortWindow_expandingMoreOptionsBringsFirstFieldIntoView() {
        val initial =
            LanServerConfig(
                displayName = "",
                protocol = LanProtocol.SMB,
                host = "nas.local",
                shareOrBasePath = "",
                anonymousAccess = false,
                username = "reader",
            )

        compose.setContent {
            WithWindowHeight(420.dp) {
                ServerEditor(
                    initial,
                    login = false,
                    existing = false,
                    busy = false,
                    error = null,
                    modifier = Modifier.heightIn(max = 420.dp),
                ) {}
            }
        }

        val moreOptions = compose.onNodeWithText("更多选项")
        val serverName = compose.onNodeWithText("服务器名称")
        serverName.assertDoesNotExist()
        moreOptions
            .performScrollTo()
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已折叠"))
            .performClick()
        serverName.assertIsDisplayed()
        moreOptions
            .performScrollTo()
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开"))
            .performClick()
        serverName.assertDoesNotExist()
        moreOptions.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已折叠"))
    }

    @Composable
    private fun WithWindowHeight(
        height: Dp,
        content: @Composable () -> Unit,
    ) {
        val windowInfo = LocalWindowInfo.current
        val resizedWindow =
            object : WindowInfo by windowInfo {
                override val containerDpSize = DpSize(windowInfo.containerDpSize.width, height)
            }
        CompositionLocalProvider(LocalWindowInfo provides resizedWindow, content = content)
    }
}
