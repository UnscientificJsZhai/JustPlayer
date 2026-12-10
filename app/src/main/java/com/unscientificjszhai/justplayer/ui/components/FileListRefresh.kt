package com.unscientificjszhai.justplayer.ui.components

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

private const val INITIAL_LOAD_INDICATOR_DELAY_MS = 500L

/**
 * 提供当前文件列表的下拉刷新反馈。
 *
 * @property isRefreshing 是否显示正在刷新的指示器。
 * @property onRefresh 用户下拉或点击重试时立即允许显示指示器，并请求刷新。
 */
internal data class FileListRefresh(
    val isRefreshing: Boolean,
    val onRefresh: () -> Unit,
)

/**
 * 首次自动加载开始后的半秒内保留当前列表，之后随实际加载状态显示指示器，手动刷新直接跳过等待。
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
    var skipInitialDelay by rememberSaveable { mutableStateOf(false) }
    var initialDeadlineMs by rememberSaveable { mutableStateOf<Long?>(null) }
    if (!skipInitialDelay && (loading || initialDeadlineMs != null)) {
        LaunchedEffect(manuallyRefreshing) {
            if (!manuallyRefreshing) {
                // 本地扫描与服务器探测可先后开始，页面重建时也沿用首次加载的截止时间。
                val now = SystemClock.elapsedRealtime()
                val deadline = initialDeadlineMs ?: (now + INITIAL_LOAD_INDICATOR_DELAY_MS)
                initialDeadlineMs = deadline
                delay((deadline - now).coerceIn(0L, INITIAL_LOAD_INDICATOR_DELAY_MS).milliseconds)
            }
            skipInitialDelay = true
        }
    }
    return FileListRefresh(isRefreshing = loading && (skipInitialDelay || manuallyRefreshing)) {
        skipInitialDelay = true
        onRefresh()
    }
}
