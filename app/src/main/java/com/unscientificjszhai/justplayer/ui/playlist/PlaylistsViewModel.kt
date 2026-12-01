package com.unscientificjszhai.justplayer.ui.playlist

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 保存独立播放列表管理页的列表摘要、当前展开队列及错误反馈。
 *
 * @property playlists 已保存的播放列表摘要。
 * @property selectedId 当前选中的播放列表主键，无列表时为空。
 * @property items 当前选中列表内的有序条目。
 * @property error 最近一次列表操作失败时显示的提示资源，无错误时为空。
 */
@Immutable
data class PlaylistsState(
    val playlists: List<PlaylistSummary> = emptyList(),
    val selectedId: Long? = null,
    val items: List<PlaylistItem> = emptyList(),
    val error: Int? = null,
) : UiState

/** 表示用户在独立播放列表管理页发起的浏览与编辑操作。 */
sealed interface PlaylistsIntent : UiIntent {
    /**
     * 切换当前查看和编辑的播放列表。
     *
     * @property playlistId 目标播放列表主键。
     */
    data class Select(
        val playlistId: Long,
    ) : PlaylistsIntent

    /**
     * 从指定列表条目开始播放该队列。
     *
     * @property item 用户选择的起始条目。
     */
    data class PlayItem(
        val item: PlaylistItem,
    ) : PlaylistsIntent

    /**
     * 重命名已有播放列表。
     *
     * @property playlistId 目标播放列表主键。
     * @property name 用户输入的新名称。
     */
    data class Rename(
        val playlistId: Long,
        val name: String,
    ) : PlaylistsIntent

    /**
     * 删除指定播放列表及其全部条目。
     *
     * @property playlistId 待删除的播放列表主键。
     */
    data class Delete(
        val playlistId: Long,
    ) : PlaylistsIntent

    /**
     * 将条目移动到当前列表的新下标位置。
     *
     * @property playlistId 所属播放列表主键。
     * @property itemId 待移动条目的主键。
     * @property newIndex 目标零起始索引。
     */
    data class MoveItem(
        val playlistId: Long,
        val itemId: Long,
        val newIndex: Int,
    ) : PlaylistsIntent

    /**
     * 从播放列表中移除单个条目。
     *
     * @property itemId 待移除条目的主键。
     */
    data class RemoveItem(
        val itemId: Long,
    ) : PlaylistsIntent
}

/** 由播放列表管理页面执行的导航事件。 */
sealed interface PlaylistsEffect : UiEffect {
    /**
     * 导航至指定媒体及播放队列的播放器界面。
     *
     * @property destination 含媒体键和队列标识的播放器路由。
     */
    data class Open(
        val destination: AppDestination,
    ) : PlaylistsEffect
}

/**
 * 观察持久化的播放列表与条目，协调列表重命名、删除、条目排序及起播导航。
 *
 * @param repository 提供播放列表增删改查及条目重排的仓库。
 */
@HiltViewModel
class PlaylistsViewModel
    @Inject
    constructor(
        private val repository: PlaylistRepository,
    ) : MviViewModel<PlaylistsState, PlaylistsIntent, PlaylistsEffect>(PlaylistsState()) {
        private var itemsJob: Job? = null

        init {
            viewModelScope.launch {
                repository.playlists.collect { lists ->
                    val currentId = uiState.value.selectedId
                    val nextId = lists.firstOrNull { it.playlistId == currentId }?.playlistId ?: lists.firstOrNull()?.playlistId
                    val items = if (nextId == currentId) uiState.value.items else emptyList()
                    updateState { it.copy(playlists = lists, selectedId = nextId, items = items) }
                    if (nextId != currentId) observeItems(nextId)
                }
            }
        }

        /**
         * 分发播放列表的选择、编辑或起播请求。
         *
         * @param intent 页面提交的用户操作。
         */
        override fun dispatch(intent: PlaylistsIntent) {
            when (intent) {
                is PlaylistsIntent.Select -> {
                    if (uiState.value.selectedId != intent.playlistId) {
                        updateState { it.copy(selectedId = intent.playlistId, items = emptyList(), error = null) }
                        observeItems(intent.playlistId)
                    }
                }

                is PlaylistsIntent.PlayItem -> {
                    if (uiState.value.items.none { it.itemId == intent.item.itemId }) return
                    sendEffect(
                        PlaylistsEffect.Open(
                            PlayerRoute(
                                mediaKey = intent.item.source.mediaKey,
                                playlistId = intent.item.playlistId,
                                playlistItemId = intent.item.itemId,
                            ),
                        ),
                    )
                }

                is PlaylistsIntent.Rename -> {
                    edit { repository.rename(intent.playlistId, intent.name) }
                }

                is PlaylistsIntent.Delete -> {
                    edit { repository.remove(intent.playlistId) }
                }

                is PlaylistsIntent.MoveItem -> {
                    if (uiState.value.selectedId != intent.playlistId || uiState.value.items.none { it.itemId == intent.itemId }) return
                    edit { repository.moveItem(intent.playlistId, intent.itemId, intent.newIndex) }
                }

                is PlaylistsIntent.RemoveItem -> {
                    if (uiState.value.items.none { it.itemId == intent.itemId }) return
                    edit { repository.removeItem(intent.itemId) }
                }
            }
        }

        private fun observeItems(playlistId: Long?) {
            itemsJob?.cancel()
            if (playlistId == null) return
            itemsJob =
                viewModelScope.launch {
                    repository.items(playlistId).collect { rows ->
                        updateState { it.copy(items = rows) }
                    }
                }
        }

        private fun edit(operation: suspend () -> Unit) {
            viewModelScope.launch {
                try {
                    updateState { it.copy(error = null) }
                    operation()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    updateState { it.copy(error = R.string.player_operation_failed) }
                }
            }
        }
    }
