package com.unscientificjszhai.justplayer.ui.lan

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performScrollToIndex
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.ui.browser.BrowserEntry
import com.unscientificjszhai.justplayer.ui.browser.FolderState
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** 使用实际滚动的目录列表检查远程缩略图的可见优先级和请求生命周期。 */
class LanFolderThumbnailTest {
    @get:Rule
    val compose = createComposeRule()

    /** 将首个预取视频滚入视口，再跳到远处，检查提升后的请求优先级和已离开视口的任务释放。 */
    @Test fun scrollingPromotesPrefetchAndCancelsObsoleteRequests() {
        val files = (0..99).map { LanRemoteNode("$it", "$it.mp4", false, 100, 0) }
        val entries = files.map { BrowserEntry(it.relativePath, it.name, PlayerRoute(it.relativePath)) }
        val state = LanDirectoryState(FolderState("影片", entries), files.associateBy { it.relativePath })
        val active = mutableSetOf<Pair<String, Boolean>>()
        lateinit var listState: LazyListState
        compose.setContent {
            listState = rememberLazyListState()
            LanFolderGrid(state, listState, { node, visible ->
                val request = node.relativePath to visible
                active += request
                try {
                    awaitCancellation()
                } finally {
                    active -= request
                }
            }, {})
        }

        fun assertViewport() {
            val visible = listState.layoutInfo.visibleItemsInfo.map { it.index }
            val expected = visible.map { "$it" to true } + (visible.last() + 1..visible.last() + 4).map { "$it" to false }
            assertEquals(expected.toSet(), active)
        }
        val firstPrefetch =
            compose.runOnIdle {
                assertViewport()
                active.filter { !it.second }.minOf { it.first.toInt() }
            }
        compose.onNode(hasScrollAction()).performScrollToIndex(firstPrefetch)
        compose.runOnIdle {
            assertTrue("$firstPrefetch" to true in active)
            assertViewport()
        }
        compose.onNode(hasScrollAction()).performScrollToIndex(70)
        compose.runOnIdle { assertViewport() }
    }
}
