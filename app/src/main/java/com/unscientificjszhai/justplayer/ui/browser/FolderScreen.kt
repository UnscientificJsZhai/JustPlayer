package com.unscientificjszhai.justplayer.ui.browser

import androidx.annotation.StringRes
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.FileSortOption
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.FileListRefresh
import com.unscientificjszhai.justplayer.ui.components.FileSortMenuButton
import com.unscientificjszhai.justplayer.ui.components.LocalBottomSystemInset
import com.unscientificjszhai.justplayer.ui.components.ObserveSortScrollReset
import com.unscientificjszhai.justplayer.ui.components.rememberFileListRefresh
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination

/**
 * 表示文件夹列表中可打开的一个项目。
 *
 * @property key 用于在列表重组时识别项目的稳定键。
 * @property title 列表行上显示的名称。
 * @property destination 用户点击该行后打开的目的地。
 * @property subtitle 列表行的补充说明，无需说明时为空。
 * @property video 本地视频的播放来源，目录或远程条目为空。
 * @property actionTarget 长按该行时可执行管理操作的目标描述，不支持长按时为空。
 * @property watchProgress 归一化到 `(0f, 1f]` 的当前文件观看进度，目录、未观看或已播完时为空。
 */
data class BrowserEntry(
    val key: String,
    val title: String,
    val destination: AppDestination,
    val subtitle: String? = null,
    val video: MediaSource.LocalVideo? = null,
    val actionTarget: BrowserActionTarget? = null,
    val watchProgress: Float? = null,
)

/**
 * 描述文件夹浏览页的标题、刷新态、排序方式与当前可见项目。
 *
 * @property title 文件夹标题。
 * @property entries 按显示顺序排列的项目，空列表显示空目录或 `.nomedia` 提示。
 * @property loading 正在等待目录的首批数据时为真。
 * @property refreshing 正在扫描本地索引或刷新共享目录时为真。
 * @property isNomedia 当前目录是否因包含 `.nomedia` 而未扫描内部。
 * @property sortOption 当前生效的文件列表排序字段与方向。
 * @property isLoadingOrRefreshing 目录首批数据尚未到达或后续刷新仍在进行时为真。
 */
@Immutable
data class FolderState(
    val title: String,
    val entries: List<BrowserEntry> = emptyList(),
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val isNomedia: Boolean = false,
    val sortOption: FileSortOption = FileSortOption(),
) : UiState {
    val isLoadingOrRefreshing: Boolean get() = loading || refreshing
}

/** 表示用户在文件夹浏览页发起的导航、排序与刷新操作。 */
sealed interface FolderIntent : UiIntent {
    /** 返回此文件夹的上一层导航页面。 */
    data object Back : FolderIntent

    /** 仅在尚未加载或权限变化时加载当前目录，从播放器返回时保留现有内容。 */
    data object EnsureLoaded : FolderIntent

    /** 请求重新读取当前目录内容。 */
    data object Refresh : FolderIntent

    /**
     * 更新全局文件列表排序方式。
     *
     * @property sort 用户新选择的排序字段与方向。
     */
    data class ChangeSort(
        val sort: FileSortOption,
    ) : FolderIntent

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
 * 以无卡片整行水波纹样式渲染文件夹和视频列表，并通过下拉刷新重新扫描目录。
 *
 * @param state 当前目录的标题、刷新状态和项目。
 * @param listState 列表滚动状态，也供调用方判断哪些远程缩略图进入视口。
 * @param leadingContent 绘制在各行名称之前的缩略图或目录图标。
 * @param loadingMessage 等待目录数据时显示的提示资源。
 * @param onLongPressEntry 长按支持管理操作的条目时触发的回调，为空时禁用长按菜单。
 * @param refresh 共享目录可传入与错误页共用的刷新反馈，未传入时按当前目录状态处理。
 * @param onIntent 接收用户返回、下拉刷新或打开项目的操作。
 */
@Composable
internal fun FolderScreen(
    state: FolderState,
    listState: LazyListState = rememberLazyListState(),
    leadingContent: @Composable (BrowserEntry) -> Unit = {},
    @StringRes loadingMessage: Int = R.string.scanning_local,
    onLongPressEntry: ((BrowserActionTarget) -> Unit)? = null,
    refresh: FileListRefresh? = null,
    onIntent: (FolderIntent) -> Unit,
) {
    val listRefresh = refresh ?: rememberFileListRefresh(state.isLoadingOrRefreshing) { onIntent(FolderIntent.Refresh) }
    ObserveSortScrollReset(
        listState = listState,
        loading = state.loading,
        hasItems = state.entries.isNotEmpty(),
        sortOption = state.sortOption,
    )
    AppPage(
        state.title,
        onBack = { onIntent(FolderIntent.Back) },
        actions = {
            FileSortMenuButton(
                sortOption = state.sortOption,
                onSortChange = { onIntent(FolderIntent.ChangeSort(it)) },
            )
        },
    ) {
        PullToRefreshBox(
            isRefreshing = listRefresh.isRefreshing,
            onRefresh = listRefresh.onRefresh,
            modifier = Modifier.fillMaxSize(),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding =
                    PaddingValues(
                        top = 8.dp,
                        bottom = LocalBottomSystemInset.current + 24.dp,
                    ),
            ) {
                if (state.entries.isEmpty()) {
                    item(key = "empty") {
                        Box(
                            modifier =
                                Modifier
                                    .fillParentMaxSize()
                                    .padding(24.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            val message =
                                when {
                                    state.loading -> loadingMessage
                                    state.isNomedia -> R.string.nomedia_folder_empty
                                    else -> R.string.empty_folder
                                }
                            Text(
                                stringResource(message),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    items(state.entries, key = { it.key }) { entry ->
                        val longPress =
                            entry.actionTarget?.let { target ->
                                onLongPressEntry?.let { callback -> { callback(target) } }
                            }
                        MediaBrowserRow(
                            title = entry.title,
                            subtitle = entry.subtitle,
                            leading = { leadingContent(entry) },
                            onClick = { onIntent(FolderIntent.Open(entry.destination)) },
                            onLongClick = longPress,
                        )
                    }
                }
            }
        }
    }
}

/** 文件浏览列表行左侧图标容器与视频缩略图的统一边长，确保各行文字左边缘对齐。 */
internal val MediaBrowserLeadingSize = 54.dp

/**
 * 渲染无卡片背景的全宽可点击列表行，保留整行触摸水波纹反馈并支持可选长按及尾部操作。
 *
 * @param title 主标题文本。
 * @param leading 左侧图标或缩略图内容。
 * @param onClick 点击整行时执行的回调。
 * @param modifier 附加到整行根布局的修饰符。
 * @param subtitle 可选副标题文本。
 * @param trailing 可选右侧附加控件。
 * @param enabled 是否允许点击触发操作。
 * @param onLongClick 可选长按整行时执行的回调。
 */
@Composable
internal fun MediaBrowserRow(
    title: String,
    leading: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    onLongClick: (() -> Unit)? = null,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .combinedClickable(
                    enabled = enabled,
                    onClick = onClick,
                    onLongClick = onLongClick,
                ).heightIn(min = 64.dp)
                .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            subtitle?.takeIf(String::isNotEmpty)?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        trailing?.invoke()
    }
}
