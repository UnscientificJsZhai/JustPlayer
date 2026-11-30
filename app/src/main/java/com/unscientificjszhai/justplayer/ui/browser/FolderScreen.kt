package com.unscientificjszhai.justplayer.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.isWideWindow
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination

/**
 * 表示文件夹网格中可打开的一个项目。
 *
 * @property key 用于在网格重组时识别项目的稳定键。
 * @property title 卡片上显示的名称。
 * @property destination 用户点击卡片后打开的目的地。
 */
data class BrowserEntry(
    val key: String,
    val title: String,
    val destination: AppDestination,
)

/**
 * 描述文件夹浏览页的标题及可打开的卡片。
 *
 * @property title 文件夹标题。
 * @property entries 按显示顺序排列的项目，空列表显示空目录文案。
 */
@Immutable
data class FolderState(
    val title: String,
    val entries: List<BrowserEntry> = emptyList(),
) : UiState

/** 表示用户在文件夹浏览页发起的导航操作。 */
sealed interface FolderIntent : UiIntent {
    /** 返回此文件夹的上一层导航页面。 */
    data object Back : FolderIntent

    /**
     * 请求打开所选文件夹或媒体。
     *
     * @property destination 所选项目关联的导航目的地。
     */
    data class Open(
        val destination: AppDestination,
    ) : FolderIntent
}

/**
 * 按窗口宽度排列可浏览项目，并将返回和打开操作交给导航层。
 *
 * @param state 当前目录的标题和项目。
 * @param onIntent 接收用户返回或打开项目的操作。
 */
@Composable
fun FolderScreen(
    state: FolderState,
    onIntent: (FolderIntent) -> Unit,
) {
    AppPage(state.title, onBack = { onIntent(FolderIntent.Back) }) {
        if (state.entries.isEmpty()) {
            Text(stringResource(R.string.no_videos), Modifier.padding(16.dp))
        } else {
            LazyVerticalGrid(
                columns = if (isWideWindow()) GridCells.Adaptive(240.dp) else GridCells.Fixed(1),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.entries, key = { it.key }) { entry ->
                    ElevatedCard(onClick = { onIntent(FolderIntent.Open(entry.destination)) }) {
                        Text(entry.title, Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(16.dp))
                    }
                }
            }
        }
    }
}
