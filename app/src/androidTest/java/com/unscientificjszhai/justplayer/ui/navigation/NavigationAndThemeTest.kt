package com.unscientificjszhai.justplayer.ui.navigation

import android.os.Build
import android.view.View
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.browser.BrowserEntry
import com.unscientificjszhai.justplayer.ui.browser.FolderIntent
import com.unscientificjszhai.justplayer.ui.browser.FolderScreen
import com.unscientificjszhai.justplayer.ui.browser.FolderState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 通过真实 Activity 验证设置导航及界面重建后的外观选择。 */
@RunWith(AndroidJUnit4::class)
class NavigationAndThemeTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun awaitDarkSelection() {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(hasText("深色") and isSelected()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** 从真实首页打开设置再点击返回，验证两次切换中的目标页面分别从布局末端和起始端移入，且首页回到原位。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.TIRAMISU)
    fun settingsNavigation_slidesInOppositeDirectionsWhenOpeningAndReturning() {
        val activity = compose.activity
        val settingsLabel = activity.getString(R.string.settings)
        val homeTitle = compose.onNodeWithText(activity.getString(R.string.app_name))
        val settingsTitle = compose.onNodeWithText(settingsLabel)
        val homeLeft = homeTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left
        val endDirection = if (activity.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
        val sampleTimeMillis = 100L

        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription(settingsLabel).performClick()
        compose.mainClock.advanceTimeBy(sampleTimeMillis)
        val enteringSettingsLeft = settingsTitle.getUnclippedBoundsInRoot().left
        compose.mainClock.autoAdvance = true
        val settingsLeft = settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left
        assertTrue("设置页应从布局末端移入", (enteringSettingsLeft.value - settingsLeft.value) * endDirection > 0f)

        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription(activity.getString(R.string.back)).performClick()
        compose.mainClock.advanceTimeBy(sampleTimeMillis)
        val returningHomeLeft = homeTitle.getUnclippedBoundsInRoot().left
        compose.mainClock.autoAdvance = true
        assertEquals(homeLeft, homeTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left)
        assertTrue("首页应从布局起始端移入", (returningHomeLeft.value - homeLeft.value) * endDirection < 0f)
    }

    /** 在设置中选择深色主题并重建 Activity，检查主题得以保留，并按系统版本验证动态颜色开关的可用性和状态。 */
    @Test
    fun appearanceSelection_survivesActivityRecreation() {
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNode(hasClickAction() and hasText("外观与媒体来源")).performClick()
        compose.onNodeWithText("深色").performClick()
        awaitDarkSelection()
        val dynamic = compose.onNodeWithText("使用设备动态颜色")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            dynamic.assertIsEnabled()
            val wasOn =
                dynamic.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ToggleableState] ==
                    androidx.compose.ui.state.ToggleableState.On
            dynamic.performClick()
            compose.waitUntil(timeoutMillis = 5_000) {
                val toggled = dynamic.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ToggleableState]
                (toggled == androidx.compose.ui.state.ToggleableState.On) != wasOn
            }
            compose.activityRule.scenario.recreate()
            awaitDarkSelection()
            if (wasOn) dynamic.assertIsOff() else dynamic.assertIsOn()
            dynamic.performClick()
        } else {
            dynamic.assertIsNotEnabled().assertIsOff()
            compose.onNodeWithText("Android 12 及以上可用，当前使用应用配色。").assertExists()
            compose.activityRule.scenario.recreate()
            awaitDarkSelection()
        }
        compose.onNodeWithText("跟随系统").performClick()
    }
}

/** 验证从目录进入播放器再返回时，视频列表保留原来的滚动位置。 */
@RunWith(AndroidJUnit4::class)
class FolderReturnTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    /** 将目录滚到指定视频并额外偏移少量像素，进入播放器后返回，确认视频节点的完整边界与离开前相同。 */
    @Test
    fun playerBack_restoresScrolledVideoAtItsExactOffset() {
        val folder = LocalFolderRoute("test", "Movies", "影片")
        val state =
            FolderState(
                folder.title,
                (1..50).map { index -> BrowserEntry("video-$index", "视频 $index", PlayerRoute("local://test/$index")) },
            )
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val controller = rememberNavController()
                NavHost(controller, startDestination = folder) {
                    composable<LocalFolderRoute> {
                        FolderScreen(state) { action ->
                            when (action) {
                                is FolderIntent.Open -> controller.navigate(action.destination)

                                FolderIntent.Back -> controller.popBackStack()

                                FolderIntent.EnsureLoaded,
                                FolderIntent.Refresh,
                                -> Unit
                            }
                        }
                    }
                    playerDestination(controller)
                }
            }
        }
        val grid = compose.onNode(hasScrollAction())
        grid.performScrollToIndex(34)
        grid.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(0f, 23f) }
        val video = compose.onNodeWithText("视频 35")
        val before = video.assertIsDisplayed().getUnclippedBoundsInRoot()
        video.performClick()
        compose.onNodeWithText("播放器").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回").performClick()
        assertEquals(before, video.assertIsDisplayed().getUnclippedBoundsInRoot())
    }
}
