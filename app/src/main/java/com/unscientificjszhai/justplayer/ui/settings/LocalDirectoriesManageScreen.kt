package com.unscientificjszhai.justplayer.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.repository.AuthorizedDirectoryRepository
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.LocalBottomSystemInset
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 保存已授权的目录和最近一次修改授权的结果。
 *
 * @property directories 仓库记录的 SAF 目录授权及其显示信息。
 * @property failed 最近一次添加或移除目录授权是否失败。
 */
@Immutable
data class DirectoryState(
    val directories: List<AuthorizedDirectory> = emptyList(),
    val failed: Boolean = false,
) : UiState

/** 表示用户对本地目录授权的选择或变更。 */
sealed interface DirectoryIntent : UiIntent {
    /** 请求通过系统文档选择器挑选目录。 */
    data object Pick : DirectoryIntent

    /**
     * 接收选择器返回的目录并保存读取授权。
     *
     * @property uri 已获授权的文档树 URI。
     */
    data class Add(
        val uri: String,
    ) : DirectoryIntent

    /**
     * 确认移除已选目录的授权记录。
     *
     * @property uri 待移除授权的文档树 URI。
     */
    data class Remove(
        val uri: String,
    ) : DirectoryIntent
}

/** 表示目录管理页需要借助系统界面完成的操作。 */
sealed interface DirectoryEffect : UiEffect {
    /** 启动 Android 文档树选择器。 */
    data object PickTree : DirectoryEffect
}

/**
 * 观察已授权目录并处理文档树授权的添加与移除。
 *
 * @param repository 管理持久读取权限及目录记录的仓库。
 */
@HiltViewModel
class DirectoryViewModel
    @Inject
    constructor(
        private val repository: AuthorizedDirectoryRepository,
    ) : MviViewModel<DirectoryState, DirectoryIntent, DirectoryEffect>(DirectoryState()) {
        init {
            viewModelScope.launch { repository.directories.collect { directories -> updateState { it.copy(directories = directories) } } }
        }

        /**
         * 按用户选择弹出目录选择器或更新授权记录，并反馈失败状态。
         *
         * @param intent 目录管理页提交的操作。
         */
        override fun dispatch(intent: DirectoryIntent) {
            if (intent == DirectoryIntent.Pick) {
                sendEffect(DirectoryEffect.PickTree)
                return
            }
            viewModelScope.launch {
                try {
                    when (intent) {
                        is DirectoryIntent.Add -> repository.add(intent.uri)
                        is DirectoryIntent.Remove -> repository.remove(intent.uri)
                        DirectoryIntent.Pick -> return@launch
                    }
                    updateState { it.copy(failed = false) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    updateState { it.copy(failed = true) }
                }
            }
        }
    }

/**
 * 连接系统目录选择器与授权管理页。
 *
 * @param onBack 退出目录管理的导航回调。
 * @param model 维护目录授权列表的视图模型。
 */
@Composable
fun LocalDirectoriesDestination(
    onBack: () -> Unit,
    model: DirectoryViewModel = hiltViewModel(),
) {
    val state by model.uiState.collectAsStateWithLifecycle()
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) model.dispatch(DirectoryIntent.Add(uri.toString()))
        }
    LaunchedEffect(model) { model.effect.collect { launcher.launch(null) } }
    AppPage(stringResource(R.string.manage_local), onBack) {
        LocalDirectoriesManageScreen(state, model::dispatch)
    }
}

/**
 * 列出已授权目录，并在移除选中目录前显示确认对话框。
 *
 * @param state 已授权目录及修改失败提示。
 * @param onIntent 接收添加目录或确认移除的请求。
 */
@Composable
fun LocalDirectoriesManageScreen(
    state: DirectoryState,
    onIntent: (DirectoryIntent) -> Unit,
) {
    var pendingRemoval by rememberSaveable { mutableStateOf<String?>(null) }
    val removal = state.directories.find { it.treeUri == pendingRemoval }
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
        item {
            Button({ onIntent(DirectoryIntent.Pick) }) { Text(stringResource(R.string.add_directory)) }
            if (state.failed) {
                Text(stringResource(R.string.directory_change_failed), color = MaterialTheme.colorScheme.error)
            }
            if (state.directories.isEmpty()) Text(stringResource(R.string.no_grants), Modifier.padding(vertical = 12.dp))
        }
        items(state.directories, key = { it.treeUri }) { directory ->
            ListItem(
                headlineContent = { Text(directory.displayName) },
                supportingContent = { Text(directory.displayPathHint) },
                trailingContent = {
                    TextButton({ pendingRemoval = directory.treeUri }) { Text(stringResource(R.string.remove_directory)) }
                },
            )
        }
    }
    if (removal != null) {
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            title = { Text(stringResource(R.string.remove_directory)) },
            text = { Text(stringResource(R.string.remove_directory_question, removal.displayName)) },
            confirmButton = {
                TextButton({
                    pendingRemoval = null
                    onIntent(DirectoryIntent.Remove(removal.treeUri))
                }) { Text(stringResource(R.string.remove_directory)) }
            },
            dismissButton = { TextButton({ pendingRemoval = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
