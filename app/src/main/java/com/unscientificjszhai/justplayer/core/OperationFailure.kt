package com.unscientificjszhai.justplayer.core

import kotlinx.coroutines.CancellationException

/**
 * 处理 Android 提供者和协议实现返回的操作失败，保留协程的取消语义。
 *
 * @param recover 将操作异常转换成调用方所需的返回结果或错误状态。
 * @param operation 可能读取或写入外部资源的操作。
 * @return 操作结果，或恢复回调提供的结果。
 */
@Suppress("TooGenericExceptionCaught")
internal inline fun <T> withOperationFailure(
    recover: (Exception) -> T,
    operation: () -> T,
): T =
    try {
        operation()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        recover(failure)
    }
