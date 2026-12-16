package com.unscientificjszhai.justplayer.ui.browser

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 对无状态 [VideoThumbnail] 与目录条目验证观看进度条宽度比例与无障碍进度播报。 */
@RunWith(AndroidJUnit4::class)
class VideoWatchProgressIndicatorTest {
    @get:Rule
    val compose = createComposeRule()

    /** 观看进度为 50% 时，色条宽度应占轨道一半，且整行无障碍状态描述为“已观看 50%”。 */
    @Test
    fun videoThumbnail_halfProgress_fillsHalfTrackWidthAndAnnouncesFiftyPercent() {
        val entry = BrowserEntry("video-1", "episode.mp4", PlayerRoute("video-1"), watchProgress = 0.5f)
        compose.setContent {
            FolderScreen(
                state = FolderState(title = "电影", entries = listOf(entry)),
                leadingContent = { item -> VideoThumbnail(bitmap = null, progress = item.watchProgress) },
                onIntent = {},
            )
        }

        compose.onNode(hasText("episode.mp4") and stateDescription("已观看 50%")).assertIsDisplayed()
        val track = compose.onNodeWithTag(
            VIDEO_THUMBNAIL_PROGRESS_TRACK_TAG,
            useUnmergedTree = true,
        ).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val fill = compose.onNodeWithTag(
            VIDEO_THUMBNAIL_PROGRESS_INDICATOR_TAG,
            useUnmergedTree = true,
        ).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals(track.width * 0.5f, fill.width, 1f)
        assertEquals(track.height, fill.height, 1f)
    }

    /** 未观看或无进度记录时，不渲染进度轨道节点且条目不附带观看状态描述。 */
    @Test
    fun videoThumbnail_nullProgress_hidesProgressTrack() {
        val entry = BrowserEntry("video-1", "episode.mp4", PlayerRoute("video-1"), watchProgress = null)
        compose.setContent {
            FolderScreen(
                state = FolderState(title = "电影", entries = listOf(entry)),
                leadingContent = { item -> VideoThumbnail(bitmap = null, progress = item.watchProgress) },
                onIntent = {},
            )
        }

        compose.onNode(hasText("episode.mp4") and SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)).assertIsDisplayed()
        compose.onNodeWithTag(VIDEO_THUMBNAIL_PROGRESS_TRACK_TAG, useUnmergedTree = true).assertDoesNotExist()
    }

    /** 极小正进度（低于 1%）时，状态播报应下限钳位到“已观看 1%”且色条保留最小可见宽度。 */
    @Test
    fun videoThumbnail_subOnePercentProgress_clampsStateDescriptionToOnePercent() {
        compose.setContent { VideoThumbnail(bitmap = null, progress = 0.002f) }

        compose.onNode(stateDescription("已观看 1%"), useUnmergedTree = true).assertIsDisplayed()
        val fill = compose.onNodeWithTag(
            VIDEO_THUMBNAIL_PROGRESS_INDICATOR_TAG,
            useUnmergedTree = true,
        ).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val minWidthPx = with(compose.density) { 2.dp.toPx() }
        assertTrue("极小进度应保留至少 2 dp 的可见宽度，实际为 ${fill.width}", fill.width >= minWidthPx - 0.5f)
    }

    private fun stateDescription(text: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text)
}
