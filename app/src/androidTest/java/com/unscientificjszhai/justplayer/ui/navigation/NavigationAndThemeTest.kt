package com.unscientificjszhai.justplayer.ui.navigation

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.os.Build
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.window.core.layout.WindowSizeClass
import com.unscientificjszhai.justplayer.MainActivity
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.browser.BrowserEntry
import com.unscientificjszhai.justplayer.ui.browser.FolderIntent
import com.unscientificjszhai.justplayer.ui.browser.FolderScreen
import com.unscientificjszhai.justplayer.ui.browser.FolderState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith

private fun mediaPermissionRule(): ExternalResource =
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

/** 通过真实 Activity 验证设置导航、预测返回手势及界面重建后的外观选择。 */
@RunWith(AndroidJUnit4::class)
class NavigationAndThemeTest {
    @get:Rule(order = 0)
    val mediaPermission = mediaPermissionRule()

    @get:Rule(order = 1)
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

    /** 在首页与设置页之间发起预测返回手势，验证手势途中可预览上一页、取消后恢复当前页、提交后回到首页。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @SuppressLint("VisibleForTests")
    fun routePredictiveBack_previewsPreviousScreenCancelsAndCommits() {
        val activity = compose.activity
        val settingsLabel = activity.getString(R.string.settings)
        val homeTitle = compose.onNodeWithText(activity.getString(R.string.app_name))
        val settingsTitle = compose.onNodeWithText(settingsLabel)
        val homeBounds = homeTitle.assertIsDisplayed().getUnclippedBoundsInRoot()
        val homeLeft = homeBounds.left
        val homeHeight = homeTitle.fetchSemanticsNode().boundsInRoot.height
        val swipeEdge = BackEventCompat.EDGE_LEFT

        compose.onNodeWithContentDescription(settingsLabel).performClick()
        val settingsBounds = settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot()
        val settingsLeft = settingsBounds.left
        val settingsHeight = settingsTitle.fetchSemanticsNode().boundsInRoot.height

        compose.runOnUiThread {
            activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, swipeEdge))
            activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.45f, swipeEdge))
        }
        compose.waitForIdle()
        val previewHome = homeTitle.assertIsDisplayed().getUnclippedBoundsInRoot()
        val previewSettings = settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot()
        val previewHomeLeft = previewHome.left
        val previewSettingsLeft = previewSettings.left
        assertTrue("预测返回期间设置页在左缘起手时应向右缩小位移", previewSettingsLeft > settingsLeft)
        assertTrue("预测返回期间首页应从左侧露出", previewHomeLeft < homeLeft)
        assertTrue("前景设置页应缩小", settingsTitle.fetchSemanticsNode().boundsInRoot.height < settingsHeight)
        assertTrue("底层首页也应缩小", homeTitle.fetchSemanticsNode().boundsInRoot.height < homeHeight)

        compose.runOnUiThread {
            activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 500f, 0.45f, swipeEdge))
        }
        assertTrue("前后两页都应跟随手指向下移动", homeTitle.getUnclippedBoundsInRoot().top > previewHome.top)
        assertTrue(settingsTitle.getUnclippedBoundsInRoot().top > previewSettings.top)

        compose.runOnUiThread { activity.onBackPressedDispatcher.dispatchOnBackCancelled() }
        compose.waitForIdle()
        assertEquals(settingsLeft, settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left)
        homeTitle.assertDoesNotExist()

        compose.runOnUiThread {
            activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, swipeEdge))
            activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.45f, swipeEdge))
        }
        compose.waitForIdle()
        compose.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(homeLeft, homeTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left)
        settingsTitle.assertDoesNotExist()
    }

    /** 从设置向首页轻划时，验证退出卡片下方左右两侧的背景均匀变暗。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun routePredictiveBack_dimsExposedBackgroundEvenly() {
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.settings)).performClick()
        assertPredictiveBackBackgroundIsEvenlyDimmed()
    }

    /** 预测返回提交后验证退出页先淡出，落位期间再次滑动返回仍停在首页。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @SuppressLint("VisibleForTests")
    fun routePredictiveBack_exitingScreenFadesOutQuicklyAfterCommit() {
        val activity = compose.activity
        val settingsLabel = activity.getString(R.string.settings)
        val homeTitle = compose.onNodeWithText(activity.getString(R.string.app_name))
        val settingsTitle = compose.onNodeWithText(settingsLabel)
        val homeLeft = homeTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left
        val swipeEdge = BackEventCompat.EDGE_LEFT

        compose.onNodeWithContentDescription(settingsLabel).performClick()
        settingsTitle.assertIsDisplayed()

        compose.runOnUiThread {
            activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, swipeEdge))
            activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.25f, swipeEdge))
        }
        compose.waitForIdle()
        settingsTitle.assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        compose.mainClock.advanceTimeBy(200L)
        settingsTitle.assertDoesNotExist()
        homeTitle.assertIsDisplayed()

        compose.runOnUiThread {
            val dispatcher = activity.onBackPressedDispatcher
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, swipeEdge))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.35f, swipeEdge))
            dispatcher.onBackPressed()
        }
        compose.mainClock.autoAdvance = true
        assertEquals(homeLeft, homeTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left)
    }

    /** 在设置页仍在进入时开始预测返回，验证两页都参与预览且取消能停留在设置。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @SuppressLint("VisibleForTests")
    fun routePredictiveBack_duringOpeningPreviewsBothPagesAndCanCancel() {
        val activity = compose.activity
        val settingsLabel = activity.getString(R.string.settings)
        val homeTitle = compose.onNodeWithText(activity.getString(R.string.app_name))
        val settingsTitle = compose.onNodeWithText(settingsLabel)
        val dispatcher = compose.runOnIdle { activity.onBackPressedDispatcher }
        val edge = BackEventCompat.EDGE_LEFT

        compose.mainClock.autoAdvance = false
        compose.onNodeWithContentDescription(settingsLabel).performClick()
        compose.mainClock.advanceTimeBy(100L)
        compose.runOnUiThread {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, edge))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.5f, edge))
        }
        compose.mainClock.advanceTimeBy(64L)
        homeTitle.assertIsDisplayed()
        settingsTitle.assertIsDisplayed()

        compose.runOnUiThread { dispatcher.dispatchOnBackCancelled() }
        compose.mainClock.autoAdvance = true
        settingsTitle.assertIsDisplayed()
        homeTitle.assertDoesNotExist()
    }

    /** 在窄屏打开设置分类，检查前进和返回方向以及工具栏返回。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.TIRAMISU)
    fun settingsCategoryNavigation_slidesInOppositeDirectionsWhenOpeningAndReturning() {
        val activity = compose.activity
        val configuration = activity.resources.configuration
        assumeTrue(configuration.screenWidthDp < WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
        val settingsLabel = activity.getString(R.string.settings)
        val categoryLabel = activity.getString(R.string.appearance)
        val settingsTitle = compose.onNodeWithText(settingsLabel)
        val categoryRow = compose.onNode(hasText(categoryLabel) and hasClickAction())
        val categoryTitle = compose.onNode(hasText(categoryLabel) and !hasClickAction())
        val endDirection = if (configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL) -1 else 1
        val sampleTimeMillis = 100L

        compose.onNodeWithContentDescription(settingsLabel).performClick()
        val settingsLeft = settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left

        compose.mainClock.autoAdvance = false
        categoryRow.performClick()
        compose.mainClock.advanceTimeBy(sampleTimeMillis)
        val enteringCategoryLeft = categoryTitle.getUnclippedBoundsInRoot().left
        compose.mainClock.autoAdvance = true
        val categoryLeft = categoryTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left
        assertTrue("分类详情应从布局末端移入", (enteringCategoryLeft.value - categoryLeft.value) * endDirection > 0f)

        compose.mainClock.autoAdvance = false
        compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
        compose.mainClock.advanceTimeBy(sampleTimeMillis)
        val returningSettingsLeft = settingsTitle.getUnclippedBoundsInRoot().left
        compose.mainClock.autoAdvance = true
        assertEquals(settingsLeft, settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left)
        assertTrue("分类列表应从布局起始端移入", (returningSettingsLeft.value - settingsLeft.value) * endDirection < 0f)

        categoryRow.performClick()
        categoryTitle.assertIsDisplayed()
        compose.onNodeWithContentDescription(activity.getString(R.string.back)).performClick()
        settingsTitle.assertIsDisplayed()
    }

    /** 在窄屏设置分类详情发起预测返回手势，验证列表预览、手势取消恢复以及提交返回分类列表。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @SuppressLint("VisibleForTests")
    fun settingsCategoryPredictiveBack_previewsListCancelsAndCommits() {
        val activity = compose.activity
        val configuration = activity.resources.configuration
        assumeTrue(configuration.screenWidthDp < WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
        val settingsLabel = activity.getString(R.string.settings)
        val categoryLabel = activity.getString(R.string.appearance)
        val settingsTitle = compose.onNodeWithText(settingsLabel)
        val categoryRow = compose.onNode(hasText(categoryLabel) and hasClickAction())
        val categoryTitle = compose.onNode(hasText(categoryLabel) and !hasClickAction())
        val swipeEdge = BackEventCompat.EDGE_LEFT

        compose.onNodeWithContentDescription(settingsLabel).performClick()
        val settingsLeft = settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left
        categoryRow.performClick()
        val categoryLeft = categoryTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left

        compose.runOnUiThread {
            activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, swipeEdge))
            activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.45f, swipeEdge))
        }
        compose.waitForIdle()
        val previewSettingsLeft = settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left
        val previewCategoryLeft = categoryTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left
        assertTrue("预测返回期间分类详情在左缘起手时应向右缩小位移", previewCategoryLeft > categoryLeft)
        assertTrue("预测返回期间分类列表应从左侧露出", previewSettingsLeft < settingsLeft)

        compose.runOnUiThread { activity.onBackPressedDispatcher.dispatchOnBackCancelled() }
        compose.waitForIdle()
        assertEquals(categoryLeft, categoryTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left)
        settingsTitle.assertDoesNotExist()

        compose.runOnUiThread {
            activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, swipeEdge))
            activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.45f, swipeEdge))
        }
        compose.waitForIdle()
        compose.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(settingsLeft, settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left)
        categoryTitle.assertDoesNotExist()
    }

    /** 从窄屏设置详情向分类列表轻划时，验证列表滑动露出的边缘与页面背景一起变暗。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun settingsCategoryPredictiveBack_dimsExposedBackgroundEvenly() {
        val activity = compose.activity
        assumeTrue(activity.resources.configuration.screenWidthDp < WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
        compose.onNodeWithContentDescription(activity.getString(R.string.settings)).performClick()
        compose.onNode(hasText(activity.getString(R.string.appearance)) and hasClickAction()).performClick()
        assertPredictiveBackBackgroundIsEvenlyDimmed()
    }

    @SuppressLint("VisibleForTests")
    private fun assertPredictiveBackBackgroundIsEvenlyDimmed() {
        val root = compose.onRoot()
        val idle = root.captureToImage().toPixelMap()
        val dispatcher = compose.activity.onBackPressedDispatcher
        compose.runOnUiThread {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_RIGHT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.2f, BackEventCompat.EDGE_RIGHT))
        }
        try {
            val preview = root.captureToImage().toPixelMap()
            // 采样退出卡片下方的空白区域，避开底部居中的系统手势提示条。
            val sampleY = preview.height - preview.height / 120
            val leftX = preview.width / 20
            val rightX = preview.width - leftX
            val left = preview[leftX, sampleY]
            val right = preview[rightX, sampleY]
            assertEquals("手势预览底部两侧的背景颜色应一致", left, right)
            assertTrue("预览背景应比静止时更暗", left.luminance() < idle[leftX, sampleY].luminance())
        } finally {
            compose.runOnUiThread { dispatcher.dispatchOnBackCancelled() }
        }
    }

    /** 在窄屏设置分类详情轻划预测返回后提交，验证详情页在分类列表归位前淡出，归位后的分类列表可交互。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @SuppressLint("VisibleForTests")
    fun settingsCategoryPredictiveBack_exitingDetailFadesOutQuicklyAfterCommit() {
        val activity = compose.activity
        val configuration = activity.resources.configuration
        assumeTrue(configuration.screenWidthDp < WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)
        val settingsLabel = activity.getString(R.string.settings)
        val categoryLabel = activity.getString(R.string.appearance)
        val settingsTitle = compose.onNodeWithText(settingsLabel)
        val categoryRow = compose.onNode(hasText(categoryLabel) and hasClickAction())
        val categoryTitle = compose.onNode(hasText(categoryLabel) and !hasClickAction())
        val swipeEdge = BackEventCompat.EDGE_LEFT

        compose.onNodeWithContentDescription(settingsLabel).performClick()
        val settingsLeft = settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left
        categoryRow.performClick()
        categoryTitle.assertIsDisplayed()

        compose.runOnUiThread {
            activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, swipeEdge))
            activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.25f, swipeEdge))
        }
        compose.waitForIdle()
        categoryTitle.assertIsDisplayed()

        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        compose.mainClock.advanceTimeBy(200L)
        categoryTitle.assertDoesNotExist()
        settingsTitle.assertIsDisplayed()
        categoryRow.assertIsDisplayed()

        compose.mainClock.autoAdvance = true
        assertEquals(settingsLeft, settingsTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left)
        categoryRow.assertIsEnabled().performClick()
        categoryTitle.assertIsDisplayed()
    }

    /** 设置在单栏与双栏间切换时保留分类，双栏中按一次返回即可回到首页。 */
    @Test
    fun settingsCategory_adaptsToWideWindowAndKeepsSelectionWhenNarrowed() {
        val activity = compose.activity
        val configuration = activity.resources.configuration
        val wideBreakpoint = WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND
        assumeTrue(configuration.screenWidthDp < wideBreakpoint && configuration.screenHeightDp >= wideBreakpoint)
        val settingsLabel = activity.getString(R.string.settings)
        val backLabel = activity.getString(R.string.back)
        val appearance = activity.getString(R.string.appearance)
        val playback = activity.getString(R.string.play_video)
        val originalOrientation = activity.requestedOrientation

        fun rotate(
            orientation: Int,
            wide: Boolean,
        ) {
            compose.runOnUiThread { activity.requestedOrientation = orientation }
            compose.waitUntil(timeoutMillis = 5_000) {
                (activity.resources.configuration.screenWidthDp >= wideBreakpoint) == wide
            }
        }

        try {
            compose.onNodeWithContentDescription(settingsLabel).performClick()
            compose.onNode(hasText(appearance) and hasClickAction()).performClick()
            rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, wide = true)
            compose.onNode(hasText(appearance) and isSelected()).assertIsDisplayed()
            compose.onNode(hasText(playback) and hasClickAction()).performClick()
            compose.onNode(hasText(playback) and isSelected()).assertIsDisplayed()

            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, wide = false)
            compose.onNode(hasText(playback) and !hasClickAction()).assertIsDisplayed()

            rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, wide = true)
            compose.onNode(hasText(playback) and isSelected()).assertIsDisplayed()
            compose.onNodeWithContentDescription(backLabel).performClick()
            compose.onNodeWithText(activity.getString(R.string.app_name)).assertIsDisplayed()
        } finally {
            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, wide = false)
            compose.runOnUiThread { activity.requestedOrientation = originalOrientation }
        }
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

/** 验证从目录进入独立播放器再返回，以及文件夹层级间预测返回的行为与滚动位置恢复。 */
@RunWith(AndroidJUnit4::class)
class FolderReturnTest {
    @get:Rule(order = 0)
    val mediaPermission = mediaPermissionRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<MainActivity>()

    /** 将目录滚到指定视频并额外偏移少量像素，打开独立的 PlayerActivity 后返回，确认视频节点的完整边界与离开前相同。 */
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
                PredictiveBackNavHost(controller, startDestination = folder) {
                    page<LocalFolderRoute> {
                        FolderScreen(state) { action ->
                            when (action) {
                                is FolderIntent.Open -> {
                                    val target = action.destination
                                    if (target is PlayerRoute) {
                                        activity.startActivity(PlayerActivity.createIntent(activity, target))
                                    } else {
                                        controller.navigate(target)
                                    }
                                }

                                FolderIntent.Back -> {
                                    controller.popBackStack()
                                }

                                FolderIntent.EnsureLoaded,
                                FolderIntent.Refresh,
                                is FolderIntent.ChangeSort,
                                -> {}
                            }
                        }
                    }
                }
            }
        }
        val grid = compose.onNode(hasScrollAction())
        grid.performScrollToIndex(34)
        grid.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(0f, 23f) }
        val video = compose.onNodeWithText("视频 35")
        val before = video.assertIsDisplayed().getUnclippedBoundsInRoot()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(PlayerActivity::class.java.name, null, false)
        try {
            video.performClick()
            val playerActivity = monitor.waitForActivityWithTimeout(5_000) as? PlayerActivity
            assertTrue("应打开独立 PlayerActivity", playerActivity != null)
            val player = checkNotNull(playerActivity)
            compose.waitUntil(timeoutMillis = 5_000) {
                player.lifecycle.currentState == Lifecycle.State.RESUMED
            }
            instrumentation.runOnMainSync { player.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntil(timeoutMillis = 5_000) {
                player.isDestroyed && compose.activity.lifecycle.currentState == Lifecycle.State.RESUMED
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        assertEquals(before, video.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    /** 在父目录与子目录之间发起预测返回手势，验证手势途中可预览父目录、取消后恢复子目录、提交后返回父目录。 */
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @SuppressLint("VisibleForTests")
    fun folderHierarchyPredictiveBack_previewsParentCancelsAndCommits() {
        val parent = LocalFolderRoute("test", "Parent", "父目录")
        val child = LocalFolderRoute("test", "Parent/Child", "子目录")
        val activity = compose.activity
        val swipeEdge = BackEventCompat.EDGE_LEFT
        compose.activityRule.scenario.onActivity { host ->
            host.setContent {
                val controller = rememberNavController()
                PredictiveBackNavHost(controller, parent) {
                    page<LocalFolderRoute> { entry ->
                        val route = entry.toRoute<LocalFolderRoute>()
                        val entries =
                            if (route.currentRelativePath == parent.currentRelativePath) {
                                listOf(BrowserEntry("child", "进入子目录", child))
                            } else {
                                emptyList()
                            }
                        FolderScreen(FolderState(route.title, entries)) { action ->
                            when (action) {
                                is FolderIntent.Open -> controller.navigate(action.destination)
                                FolderIntent.Back -> controller.popBackStack()
                                FolderIntent.EnsureLoaded,
                                FolderIntent.Refresh,
                                is FolderIntent.ChangeSort,
                                -> Unit
                            }
                        }
                    }
                }
            }
        }

        val parentTitle = compose.onNodeWithText("父目录")
        val childTitle = compose.onNodeWithText("子目录")
        val parentLeft = parentTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left

        compose.onNodeWithText("进入子目录").performClick()
        val childLeft = childTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left

        compose.runOnUiThread {
            activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, swipeEdge))
            activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.45f, swipeEdge))
        }
        compose.waitForIdle()
        val previewParentLeft = parentTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left
        val previewChildLeft = childTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left
        assertTrue("预测返回期间子目录在左缘起手时应向右缩小位移", previewChildLeft > childLeft)
        assertTrue("预测返回期间父目录应从左侧露出", previewParentLeft < parentLeft)

        compose.runOnUiThread { activity.onBackPressedDispatcher.dispatchOnBackCancelled() }
        compose.waitForIdle()
        assertEquals(childLeft, childTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left)
        parentTitle.assertDoesNotExist()

        compose.runOnUiThread {
            activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, swipeEdge))
            activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, 0.45f, swipeEdge))
        }
        compose.waitForIdle()
        compose.runOnUiThread { activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(parentLeft, parentTitle.assertIsDisplayed().getUnclippedBoundsInRoot().left)
        childTitle.assertDoesNotExist()
    }
}
