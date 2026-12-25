package com.unscientificjszhai.justplayer.ui.lan

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态 [ServerEditor] 上验证账号表单提交、连接忙碌态、超矮窗口双栏布局与高级选项折叠。 */
@RunWith(AndroidJUnit4::class)
class ServerEditorTest {
    @get:Rule
    val compose = createComposeRule()

    /** 只有未授权的局域网地址显示按钮，授予权限后仍保留正在编辑的地址。 */
    @Test
    fun serverEditor_permissionHintTracksAddressAndGrant() {
        val initial = LanServerConfig(displayName = "", protocol = LanProtocol.SMB, host = "", shareOrBasePath = "")
        val intents = mutableListOf<ServersIntent>()
        val granted = mutableStateOf(false)
        compose.setContent {
            ServerEditor(initial, false, false, false, null, hasLanPermission = granted.value, onIntent = intents::add)
        }

        val address = compose.onNodeWithText("服务器地址")
        val authorize = compose.onNodeWithText("授权")
        authorize.assertDoesNotExist()
        address.performTextReplacement("smb://192.168.1.5/video")
        authorize.assertIsDisplayed()
        address.performTextReplacement("https://files.example.com/nas.local")
        authorize.assertDoesNotExist()
        address.performTextReplacement("ftp://[fd00::42]:21")
        compose.runOnIdle { assertTrue(intents.isEmpty()) }
        authorize.assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(listOf(ServersIntent.Authorize), intents)
            granted.value = true
        }
        authorize.assertDoesNotExist()
        compose.onNodeWithText("ftp://[fd00::42]:21").assertIsDisplayed()
    }

    /** 输入 SMB 地址、关闭匿名开关并填写账号密码后提交，确认分发解析后的主机与账号凭据。 */
    @Test
    fun serverEditor_accountCredentialsSubmitted_dispatchesSaveWithParsedHostAndUser() {
        val initial = LanServerConfig(displayName = "", protocol = LanProtocol.SMB, host = "", shareOrBasePath = "")
        val intents = mutableListOf<ServersIntent>()
        compose.setContent {
            WithWindowHeight(900.dp) {
                ServerEditor(initial, login = false, existing = false, busy = false, error = null, onIntent = intents::add)
            }
        }

        compose.onNodeWithText("服务器地址").performTextReplacement("smb://nas.local")
        compose
            .onNode(hasText("匿名或访客访问") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .performScrollTo()
            .assertIsOn()
            .performClick()
            .assertIsOff()
        compose.onNodeWithText("用户名").performScrollTo().performTextReplacement("reader")
        compose.onNodeWithText("密码").performScrollTo().performTextReplacement("fixture-password")
        closeSoftKeyboard()
        compose.onNodeWithText("连接并添加").assertIsDisplayed().performClick()

        compose.runOnIdle {
            val submission = intents.single() as ServersIntent.Save
            assertEquals("nas.local", submission.config.host)
            assertEquals("reader", submission.config.username)
            assertEquals("fixture-password", submission.password)
        }
    }

    /** 连接忙碌状态下提交按钮禁用且文案变为“正在连接…”，点击取消仍可分发 `Dismiss`。 */
    @Test
    fun serverEditor_busyTrue_disablesConnectButtonAndAllowsCancel() {
        val initial = LanServerConfig(displayName = "", protocol = LanProtocol.SMB, host = "nas.local", shareOrBasePath = "")
        val intents = mutableListOf<ServersIntent>()
        compose.setContent {
            WithWindowHeight(420.dp) {
                ServerEditor(
                    initial = initial,
                    login = false,
                    existing = false,
                    busy = true,
                    error = null,
                    modifier = Modifier.heightIn(max = 420.dp),
                    onIntent = intents::add,
                )
            }
        }

        compose.onNodeWithText("正在连接…").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("取消").assertIsDisplayed().performClick()

        compose.runOnIdle { assertSame(ServersIntent.Dismiss, intents.single()) }
    }

    /** 高度压缩至 152 dp 时，操作图标按钮并排位于滚动表单右侧，且均可正常点击触发意图。 */
    @Test
    fun serverEditor_compactHeightWindow_placesActionButtonsBesideScrollableFields() {
        val initial = LanServerConfig(displayName = "", protocol = LanProtocol.SMB, host = "nas.local", shareOrBasePath = "")
        val intents = mutableListOf<ServersIntent>()
        compose.setContent {
            WithWindowHeight(152.dp) {
                ServerEditor(
                    initial = initial,
                    login = false,
                    existing = false,
                    busy = false,
                    error = null,
                    modifier = Modifier.widthIn(max = 320.dp).heightIn(max = 152.dp),
                    onIntent = intents::add,
                )
            }
        }

        val fields = compose.onNode(hasScrollAction()).fetchSemanticsNode().boundsInRoot
        val cancel = compose.onNodeWithContentDescription("取消").assertIsDisplayed()
        val connect = compose.onNodeWithContentDescription("连接并添加").assertIsDisplayed()
        val left = cancel.fetchSemanticsNode().touchBoundsInRoot
        val right = connect.fetchSemanticsNode().touchBoundsInRoot
        assertTrue("操作应在表单右侧并排显示", fields.right <= left.left && left.right <= right.left + 1f)

        connect.performTouchInput { click() }
        compose.runOnIdle { assertEquals("nas.local", (intents.single() as ServersIntent.Save).config.host) }
    }

    /** 点击“更多选项”展开时显示服务器名称输入框并更新为已展开状态，再次点击后收起隐藏。 */
    @Test
    fun serverEditor_clickMoreOptions_togglesAdvancedServerNameField() {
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
                    initial = initial,
                    login = false,
                    existing = false,
                    busy = false,
                    error = null,
                    modifier = Modifier.heightIn(max = 420.dp),
                    onIntent = {},
                )
            }
        }

        val moreOptions = compose.onNodeWithText("更多选项")
        val serverName = compose.onNodeWithText("服务器名称")
        serverName.assertDoesNotExist()
        moreOptions.performScrollTo().assert(stateDescription("已折叠")).performClick()
        serverName.assertIsDisplayed()
        moreOptions.performScrollTo().assert(stateDescription("已展开")).performClick()
        serverName.assertDoesNotExist()
        moreOptions.assert(stateDescription("已折叠"))
    }

    private fun stateDescription(text: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)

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
