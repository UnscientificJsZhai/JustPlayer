package com.unscientificjszhai.justplayer.ui.playlist

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.LocalBottomSystemInset
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination

/**
 * 连接独立播放列表视图模型与导航回调。
 *
 * @param onOpen 打开选中的视频进入播放器。
 * @param onBack 返回上一级页面。
 * @param model 管理全部播放列表与队列条目的视图模型。
 */
@Composable
fun PlaylistsDestination(
    onOpen: (AppDestination) -> Unit,
    onBack: () -> Unit,
    model: PlaylistsViewModel = hiltViewModel(),
) {
    val state by model.uiState.collectAsStateWithLifecycle()
    val navigate by rememberUpdatedState(onOpen)
    LaunchedEffect(model) {
        model.effect.collect { effect ->
            when (effect) {
                is PlaylistsEffect.Open -> navigate(effect.destination)
            }
        }
    }
    PlaylistsScreen(state, model::dispatch, onBack)
}

/**
 * 展示全部已保存播放列表及其内部队列，提供重命名、删除列表、重排与移除条目的完整管理界面。
 *
 * @param state 当前播放列表摘要、选中列表及条目队列。
 * @param onIntent 接收切换列表、编辑和起播请求。
 * @param onBack 返回上一页的回调。
 */
@Composable
fun PlaylistsScreen(
    state: PlaylistsState,
    onIntent: (PlaylistsIntent) -> Unit,
    onBack: () -> Unit,
) {
    var renamingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var renamingText by rememberSaveable { mutableStateOf("") }
    var deletingId by rememberSaveable { mutableStateOf<Long?>(null) }

    AppPage(stringResource(R.string.playlists), onBack) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding =
                PaddingValues(
                    start = 16.dp,
                    top = 16.dp,
                    end = 16.dp,
                    bottom = LocalBottomSystemInset.current + 24.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.error?.let { message ->
                item { Text(stringResource(message), color = MaterialTheme.colorScheme.error) }
            }
            if (state.playlists.isEmpty()) {
                item { Text(stringResource(R.string.no_playlists)) }
            } else {
                itemsIndexed(state.playlists, key = { _, list -> "list-${list.playlistId}" }) { _, list ->
                    val selected = list.playlistId == state.selectedId
                    ElevatedCard(
                        onClick = { onIntent(PlaylistsIntent.Select(list.playlistId)) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                list.name,
                                style = if (selected) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (selected && state.items.isNotEmpty()) {
                                    Button({ onIntent(PlaylistsIntent.PlayItem(state.items.first())) }) {
                                        Icon(
                                            painterResource(R.drawable.ic_play),
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.play_playlist))
                                    }
                                }
                                OutlinedButton({
                                    renamingId = list.playlistId
                                    renamingText = list.name
                                }) {
                                    Text(stringResource(R.string.rename_playlist))
                                }
                                TextButton({ deletingId = list.playlistId }) {
                                    Icon(painterResource(R.drawable.ic_delete), contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.delete_playlist))
                                }
                            }
                        }
                    }
                }
                val selectedPlaylist = state.playlists.find { it.playlistId == state.selectedId }
                if (selectedPlaylist != null) {
                    item {
                        Text(
                            selectedPlaylist.name,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    if (state.items.isEmpty()) {
                        item { Text(stringResource(R.string.empty_playlist)) }
                    } else {
                        itemsIndexed(state.items, key = { _, item -> "item-${item.itemId}" }) { index, item ->
                            ListItem(
                                headlineContent = { Text(item.source.displayName) },
                                modifier = Modifier.fillMaxWidth().clickable { onIntent(PlaylistsIntent.PlayItem(item)) },
                                trailingContent = {
                                    Row {
                                        IconButton(
                                            onClick = { onIntent(PlaylistsIntent.MoveItem(item.playlistId, item.itemId, index - 1)) },
                                            enabled = index > 0,
                                        ) {
                                            Icon(
                                                painterResource(R.drawable.ic_arrow_upward),
                                                contentDescription = stringResource(R.string.move_up),
                                            )
                                        }
                                        IconButton(
                                            onClick = { onIntent(PlaylistsIntent.MoveItem(item.playlistId, item.itemId, index + 1)) },
                                            enabled = index < state.items.lastIndex,
                                        ) {
                                            Icon(
                                                painterResource(R.drawable.ic_arrow_downward),
                                                contentDescription = stringResource(R.string.move_down),
                                            )
                                        }
                                        IconButton(onClick = { onIntent(PlaylistsIntent.RemoveItem(item.itemId)) }) {
                                            Icon(
                                                painterResource(R.drawable.ic_delete),
                                                contentDescription = stringResource(R.string.remove_playlist_item),
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    renamingId?.let { id ->
        val valid = renamingText.trim().isNotEmpty()
        AlertDialog(
            onDismissRequest = { renamingId = null },
            title = { Text(stringResource(R.string.rename_playlist)) },
            text = {
                OutlinedTextField(
                    value = renamingText,
                    onValueChange = { renamingText = it },
                    singleLine = true,
                    label = { Text(stringResource(R.string.playlist_name)) },
                )
            },
            confirmButton = {
                TextButton(
                    {
                        onIntent(PlaylistsIntent.Rename(id, renamingText))
                        renamingId = null
                    },
                    enabled = valid,
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton({ renamingId = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    deletingId?.let { id ->
        val targetName =
            state.playlists
                .find { it.playlistId == id }
                ?.name
                .orEmpty()
        AlertDialog(
            onDismissRequest = { deletingId = null },
            title = { Text(stringResource(R.string.delete_playlist)) },
            text = { Text(stringResource(R.string.delete_playlist_confirm, targetName)) },
            confirmButton = {
                TextButton({
                    onIntent(PlaylistsIntent.Delete(id))
                    deletingId = null
                }) { Text(stringResource(R.string.delete_playlist)) }
            },
            dismissButton = { TextButton({ deletingId = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
