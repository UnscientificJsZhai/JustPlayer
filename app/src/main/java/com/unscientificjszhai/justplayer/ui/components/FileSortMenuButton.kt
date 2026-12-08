package com.unscientificjszhai.justplayer.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.FileSortDirection
import com.unscientificjszhai.justplayer.domain.model.FileSortField
import com.unscientificjszhai.justplayer.domain.model.FileSortOption

private val CheckIconSize = 20.dp

/**
 * 在顶部应用栏右侧渲染排序按钮及分组下拉菜单，用于切换文件列表的排序依据与正倒序。
 *
 * @param sortOption 当前生效的排序字段与方向。
 * @param onSortChange 用户选择新排序依据或方向时的回调。
 * @param modifier 附加到外层锚点容器的修饰符。
 */
@Composable
fun FileSortMenuButton(
    sortOption: FileSortOption,
    onSortChange: (FileSortOption) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val currentStateLabel =
        stringResource(
            R.string.sort_state_summary,
            sortFieldLabel(sortOption.field),
            sortDirectionLabel(sortOption.direction),
        )
    Box(modifier = modifier) {
        AccessibleIconButton(
            icon = R.drawable.ic_sort,
            contentDescription = stringResource(R.string.sort_files),
            stateLabel = currentStateLabel,
            onClick = { expanded = true },
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            FileSortField.entries.forEach { field ->
                val isSelected = sortOption.field == field
                DropdownMenuItem(
                    text = { Text(sortFieldLabel(field)) },
                    leadingIcon = { SortCheckMark(isSelected) },
                    modifier = Modifier.semantics { selected = isSelected },
                    onClick = {
                        expanded = false
                        if (!isSelected) {
                            onSortChange(sortOption.copy(field = field))
                        }
                    },
                )
            }
            HorizontalDivider()
            FileSortDirection.entries.forEach { direction ->
                val isSelected = sortOption.direction == direction
                DropdownMenuItem(
                    text = { Text(sortDirectionLabel(direction)) },
                    leadingIcon = { SortCheckMark(isSelected) },
                    modifier = Modifier.semantics { selected = isSelected },
                    onClick = {
                        expanded = false
                        if (!isSelected) {
                            onSortChange(sortOption.copy(direction = direction))
                        }
                    },
                )
            }
        }
    }
}

/**
 * 当文件列表完成初始加载后，仅在排序配置发生实际变化时将列表滚回顶部，避免因追踪旧首项键跳至底部，同时保留首次进入与播放器返回时的滚动偏移。
 *
 * @param listState 要控制的列表滚动状态。
 * @param loading 列表是否仍在等待首批数据加载。
 * @param hasItems 当前列表是否存在至少一个可展示条目。
 * @param sortOption 当前生效的文件排序配置。
 */
@Composable
internal fun ObserveSortScrollReset(
    listState: LazyListState,
    loading: Boolean,
    hasItems: Boolean,
    sortOption: FileSortOption,
) {
    var settledField by rememberSaveable { mutableStateOf<FileSortField?>(null) }
    var settledDirection by rememberSaveable { mutableStateOf<FileSortDirection?>(null) }
    LaunchedEffect(loading, sortOption) {
        if (loading) return@LaunchedEffect
        val previousField = settledField
        val previousDirection = settledDirection
        if (previousField == null || previousDirection == null) {
            settledField = sortOption.field
            settledDirection = sortOption.direction
            return@LaunchedEffect
        }
        if (previousField != sortOption.field || previousDirection != sortOption.direction) {
            settledField = sortOption.field
            settledDirection = sortOption.direction
            if (hasItems) {
                listState.scrollToItem(0)
            }
        }
    }
}

@Composable
private fun SortCheckMark(selected: Boolean) {
    if (selected) {
        Icon(
            painterResource(R.drawable.ic_check),
            contentDescription = null,
            modifier = Modifier.size(CheckIconSize),
        )
    } else {
        Spacer(modifier = Modifier.size(CheckIconSize))
    }
}

@Composable
private fun sortFieldLabel(field: FileSortField): String =
    stringResource(
        when (field) {
            FileSortField.NAME -> R.string.sort_by_name
            FileSortField.SIZE -> R.string.sort_by_size
            FileSortField.CREATED_TIME -> R.string.sort_by_created_time
        },
    )

@Composable
private fun sortDirectionLabel(direction: FileSortDirection): String =
    stringResource(
        when (direction) {
            FileSortDirection.ASCENDING -> R.string.sort_ascending
            FileSortDirection.DESCENDING -> R.string.sort_descending
        },
    )
