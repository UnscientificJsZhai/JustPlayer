package com.unscientificjszhai.justplayer.ui.lan

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.ui.browser.BrowserEntry
import com.unscientificjszhai.justplayer.ui.browser.FolderState
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 在无状态 [LanFolderGrid] 上验证视口可见项高优先级请求、后四项预取及滚动后的过期任务取消。 */
@RunWith(AndroidJUnit4::class)
class LanFolderThumbnailTest {
    @get:Rule
    val compose = createComposeRule()

    /** 初始组合时应仅为当前可见视频发起可见请求，并为后续 4 项发起预取请求。 */
    @Test
    fun lanFolderGrid_initialViewport_requestsVisibleThumbnailsAndFourPrefetchItems() {
        val active = mutableSetOf<Pair<String, Boolean>>()
        lateinit var listState: LazyListState
        compose.setContent {
            listState = rememberLazyListState()
            LanFolderGrid(
                state = sampleDirectory(),
                listState = listState,
                thumbnail = { node, visible -> trackRequest(active, node.relativePath to visible) },
                onIntent = {},
            )
        }

        compose.runOnIdle { assertEquals(expectedWindowRequests(listState), active) }
    }

    /** 滚动到远处条目后，已离开视口的旧缩略图请求被取消，活跃集合仅包含新视口及后续 4 个预取项。 */
    @Test
    fun lanFolderGrid_scrollToDistantIndex_cancelsPreviousRequestsAndUpdatesActiveSet() {
        val active = mutableSetOf<Pair<String, Boolean>>()
        lateinit var listState: LazyListState
        compose.setContent {
            listState = rememberLazyListState()
            LanFolderGrid(
                state = sampleDirectory(),
                listState = listState,
                thumbnail = { node, visible -> trackRequest(active, node.relativePath to visible) },
                onIntent = {},
            )
        }

        compose.onNode(hasScrollAction()).performScrollToIndex(70)

        compose.runOnIdle { assertEquals(expectedWindowRequests(listState), active) }
    }

    private fun sampleDirectory(): LanDirectoryState {
        val files = (0..99).map { LanRemoteNode("$it", "$it.mp4", directory = false, sizeBytes = 100L, lastModifiedEpochMs = 0L) }
        val entries = files.map { BrowserEntry(it.relativePath, it.name, PlayerRoute(it.relativePath)) }
        return LanDirectoryState(FolderState("影片", entries), files.associateBy { it.relativePath })
    }

    private suspend fun trackRequest(
        active: MutableSet<Pair<String, Boolean>>,
        request: Pair<String, Boolean>,
    ): Nothing {
        active += request
        try {
            awaitCancellation()
        } finally {
            active -= request
        }
    }

    private fun expectedWindowRequests(listState: LazyListState): Set<Pair<String, Boolean>> {
        val visible = listState.layoutInfo.visibleItemsInfo.map { it.index }
        return (visible.map { "$it" to true } + (visible.last() + 1..visible.last() + 4).map { "$it" to false }).toSet()
    }
}
