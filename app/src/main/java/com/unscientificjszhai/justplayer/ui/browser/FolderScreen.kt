package com.unscientificjszhai.justplayer.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.isWideWindow
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination

/**
 * 表示文件夹网格中可打开的一个项目。
 *
 * @property key 用于在网格重组时识别项目的稳定键。
 * @property title 卡片上显示的名称。
 * @property destination 用户点击卡片后打开的目的地。
 * @property subtitle 卡片的补充说明，无需说明时为空。
 * @property video 本地视频的播放来源，目录或远程条目为空。
 */
data class BrowserEntry(
    val key: String,
    val title: String,
    val destination: AppDestination,
    val subtitle: String? = null,
    val video: MediaSource.LocalVideo? = null,
)

/**
 * 描述文件夹浏览页的标题与当前可见项目。
 *
 * @property title 文件夹标题。
 * @property entries 按显示顺序排列的项目，空列表显示空目录文案。
 * @property loading 正在等待目录的首批数据时为真。
 */
@Immutable
data class FolderState(
    val title: String,
    val entries: List<BrowserEntry> = emptyList(),
    val loading: Boolean = false,
) : UiState

/** 表示用户在文件夹浏览页发起的导航操作。 */
sealed interface FolderIntent : UiIntent {
    /** 返回此文件夹的上一层导航页面。 */
    data object Back : FolderIntent

    /** 仅在尚未加载或权限变化时加载当前目录，从播放器返回时保留现有内容。 */
    data object EnsureLoaded : FolderIntent

    /** 请求重新读取当前目录内容。 */
    data object Refresh : FolderIntent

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
 * @param gridState 网格滚动状态，也供调用方判断哪些远程缩略图进入视口。
 * @param leadingContent 绘制在各卡片名称之前的缩略图或目录图标。
 * @param onIntent 接收用户返回或打开项目的操作。
 */
@Composable
fun FolderScreen(
    state: FolderState,
    gridState: LazyGridState = rememberLazyGridState(),
    leadingContent: @Composable (BrowserEntry) -> Unit = {},
    onIntent: (FolderIntent) -> Unit,
) {
    AppPage(
        state.title,
        onBack = { onIntent(FolderIntent.Back) },
        actions = {
            AccessibleIconButton(
                R.drawable.ic_refresh,
                stringResource(R.string.refresh_folder),
                onClick = { onIntent(FolderIntent.Refresh) },
            )
        },
    ) {
        if (state.entries.isEmpty()) {
            Text(stringResource(if (state.loading) R.string.scanning_local else R.string.no_videos), Modifier.padding(16.dp))
        } else {
            LazyVerticalGrid(
                state = gridState,
                columns = if (isWideWindow()) GridCells.Adaptive(240.dp) else GridCells.Fixed(1),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.entries, key = { it.key }) { entry ->
                    ElevatedCard(onClick = { onIntent(FolderIntent.Open(entry.destination)) }) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            leadingContent(entry)
                            Column {
                                Text(entry.title)
                                entry.subtitle?.let { Text(it, style = androidx.compose.material3.MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                }
            }
        }
    }
}
