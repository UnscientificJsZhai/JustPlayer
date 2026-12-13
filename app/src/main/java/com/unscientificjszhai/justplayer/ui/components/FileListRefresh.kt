package com.unscientificjszhai.justplayer.ui.components

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

internal const val AUTO_LOAD_INDICATOR_DELAY_MS = 500L
private const val MANUAL_REFRESH_START_TIMEOUT_MS = 2_000L

/**
 * 提供当前文件列表的下拉刷新反馈。
 *
 * @property isRefreshing 是否显示正在刷新的指示器。
 * @property onRefresh 用户下拉或点击重试时立即显示指示器，并请求刷新。
 */
internal data class FileListRefresh(
    val isRefreshing: Boolean,
    val onRefresh: () -> Unit,
)

/**
 * 自动触发的加载（首次进入、回到页面后的重扫等）每轮都先保留当前列表半秒，仍在加载才显示指示器；
 * 用户手动下拉或重试时立即显示，并保持到这次刷新结束。
 *
 * @param loading 当前列表是否仍在读取内容或等待相关服务器探测。
 * @param manuallyRefreshing 是否已通过其他用户操作触发了刷新，例如在共享目录完成登录。
 * @param onRefresh 发起当前列表的手动刷新。
 * @return 供下拉刷新容器和重试按钮使用的反馈状态与回调。
 */
@Composable
internal fun rememberFileListRefresh(
    loading: Boolean,
    manuallyRefreshing: Boolean = false,
    onRefresh: () -> Unit,
): FileListRefresh {
    // 本轮自动加载的开始时刻，页面重建时沿用，使半秒等待不会因重建而重新计时。
    var loadingSinceMs by rememberSaveable { mutableStateOf<Long?>(null) }
    var delayElapsed by remember { mutableStateOf(false) }
    var manualPending by rememberSaveable { mutableStateOf(false) }
    val currentLoading by rememberUpdatedState(loading)

    LaunchedEffect(loading) {
        if (!loading) {
            loadingSinceMs = null
            delayElapsed = false
            return@LaunchedEffect
        }
        val now = SystemClock.elapsedRealtime()
        val since = loadingSinceMs ?: now.also { loadingSinceMs = it }
        delay((since + AUTO_LOAD_INDICATOR_DELAY_MS - now).coerceIn(0L, AUTO_LOAD_INDICATOR_DELAY_MS).milliseconds)
        delayElapsed = true
    }
    LaunchedEffect(manualPending) {
        if (!manualPending) return@LaunchedEffect
        // 刷新可能稍后才真正开始，等不到开始时视为无需刷新；开始后保持指示器直到这次加载结束。
        val started = withTimeoutOrNull(MANUAL_REFRESH_START_TIMEOUT_MS.milliseconds) { snapshotFlow { currentLoading }.first { it } }
        if (started != null) snapshotFlow { currentLoading }.first { !it }
        manualPending = false
    }
    return FileListRefresh(isRefreshing = manualPending || (loading && (manuallyRefreshing || delayElapsed))) {
        manualPending = true
        onRefresh()
    }
}
