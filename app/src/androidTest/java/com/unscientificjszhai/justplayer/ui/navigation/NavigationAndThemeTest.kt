package com.unscientificjszhai.justplayer.ui.navigation

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ThemeMode
import com.unscientificjszhai.justplayer.ui.settings.SettingsCategory
import com.unscientificjszhai.justplayer.ui.settings.SettingsIntent
import com.unscientificjszhai.justplayer.ui.settings.SettingsScreen
import com.unscientificjszhai.justplayer.ui.settings.SettingsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态导航宿主与设置页面上验证转场方向、返回栈出栈、单双栏自适应及主题选择意图。 */
@RunWith(AndroidJUnit4::class)
class NavigationAndThemeTest {
    @get:Rule
    val compose = createComposeRule()

    /** 从起始页向前导航至目标页时，目标页在转场中途应从布局末端向最终位置移入。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.TIRAMISU)
    fun predictiveBackNavHost_navigateForward_slidesTargetPageFromEnd() {
        lateinit var navController: NavHostController
        var endDirection = 1
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                endDirection = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
                navController = rememberNavController()
                PredictiveBackNavHost(navController = navController, startDestination = HomeRoute) {
                    page<HomeRoute> { Box(Modifier.fillMaxSize()) { Text("首页示例") } }
                    page<SettingsRoute> { Box(Modifier.fillMaxSize()) { Text("目标页示例") } }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("首页示例").assertIsDisplayed()

            compose.runOnUiThread { navController.navigate(SettingsRoute) }
            compose.mainClock.advanceTimeBy(100L)
            val enteringLeft = compose.onNodeWithText("目标页示例").getUnclippedBoundsInRoot().left
            compose.mainClock.autoAdvance = true
            val settledLeft = compose.onNodeWithText("目标页示例").assertIsDisplayed().getUnclippedBoundsInRoot().left

            assertTrue("目标页应从布局末端移入", (enteringLeft.value - settledLeft.value) * endDirection > 0f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** 从二级页执行 `popBackStack` 后，起始页重新显示且二级页被卸载。 */
    @Test
    fun predictiveBackNavHost_popBackStack_restoresStartDestination() {
        lateinit var navController: NavHostController
        compose.setContent {
            navController = rememberNavController()
            PredictiveBackNavHost(navController = navController, startDestination = HomeRoute) {
                page<HomeRoute> { Box(Modifier.fillMaxSize()) { Text("首页示例") } }
                page<SettingsRoute> { Box(Modifier.fillMaxSize()) { Text("目标页示例") } }
            }
        }

        compose.runOnUiThread { navController.navigate(SettingsRoute) }
        compose.onNodeWithText("目标页示例").assertIsDisplayed()
        compose.runOnUiThread { navController.popBackStack() }

        compose.onNodeWithText("首页示例").assertIsDisplayed()
        compose.onNodeWithText("目标页示例").assertDoesNotExist()
    }

    /** 窄屏视口下未指定分类时仅显示分类列表，不展示右侧外观详情项。 */
    @Test
    fun settingsScreen_narrowViewport_showsCategoryListWithoutDetailPane() {
        compose.setContent {
            WithWindowSize(DpSize(360.dp, 640.dp)) {
                SettingsScreen(
                    state = SettingsState(settings = AppSettings()),
                    category = null,
                    onIntent = {},
                    onOpen = {},
                    onBack = {},
                    onSelectCategory = {},
                )
            }
        }

        compose.onNode(hasText("外观与媒体来源") and hasClickAction()).assertIsDisplayed()
        compose.onNodeWithText("深色").assertDoesNotExist()
    }

    /** 宽屏视口下设置页同时显示左侧选中分类与右侧详情内容。 */
    @Test
    fun settingsScreen_wideViewport_showsCategoriesAndSelectedDetailPaneTogether() {
        compose.setContent {
            WithWindowSize(DpSize(840.dp, 640.dp)) {
                SettingsScreen(
                    state = SettingsState(settings = AppSettings()),
                    category = SettingsCategory.APPEARANCE.name,
                    onIntent = {},
                    onOpen = {},
                    onBack = {},
                    onSelectCategory = {},
                )
            }
        }

        compose.onNode(hasText("外观与媒体来源") and isSelected()).assertIsDisplayed()
        compose.onNodeWithText("深色").assertIsDisplayed()
    }

    /** 在外观设置分类中点击“深色”选项，确认分发 `SettingsIntent.SetTheme(ThemeMode.DARK)`。 */
    @Test
    fun settingsScreen_clickDarkThemeOption_dispatchesSetThemeDark() {
        val intents = mutableListOf<SettingsIntent>()
        compose.setContent {
            SettingsScreen(
                state = SettingsState(settings = AppSettings()),
                category = SettingsCategory.APPEARANCE.name,
                onIntent = intents::add,
                onOpen = {},
                onBack = {},
                onSelectCategory = {},
            )
        }

        compose.onNodeWithText("深色").performScrollTo().performClick()

        compose.runOnIdle { assertEquals(listOf(SettingsIntent.SetTheme(ThemeMode.DARK)), intents) }
    }

    @Composable
    private fun WithWindowSize(
        size: DpSize,
        content: @Composable () -> Unit,
    ) {
        DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) {
            val windowInfo = LocalWindowInfo.current
            val pixelSize = with(LocalDensity.current) { IntSize(size.width.roundToPx(), size.height.roundToPx()) }
            val resized =
                object : WindowInfo by windowInfo {
                    override val containerSize: IntSize = pixelSize
                    override val containerDpSize: DpSize = size
                }
            CompositionLocalProvider(LocalWindowInfo provides resized) {
                Box(Modifier.size(size)) { content() }
            }
        }
    }
}
