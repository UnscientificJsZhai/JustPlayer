package com.unscientificjszhai.justplayer.core.logging

import android.util.Log

/** 写入 Android 日志前统一遮盖 URL 凭据、认证头和密钥字段。 */
object RedactingLogger {
    private val userInfo = Regex("""([a-zA-Z][a-zA-Z0-9+.\-]*://)[^/\s?#]*@""")
    private val authorization = Regex("""(?im)\b((?:proxy-)?authorization\s*[:=]\s*)([^\r\n]+)""")
    private val secret =
        Regex(
            """(?i)(["']?\b(?:password|passwd|pwd|secret|(?:access_|refresh_)?token)\b["']?\s*[:=]\s*)(?:"[^"]*"|'[^']*'|[^\s&;,}]+)""",
        )

    /**
     * 替换诊断文字中可识别的认证信息。
     *
     * @param raw 可能包含凭据的原始文字。
     * @return 保留上下文并遮盖敏感值的文字。
     */
    fun sanitize(raw: String): String =
        raw
            .replace(userInfo) { it.groupValues[1] + "***:***@" }
            .replace(authorization) { it.groupValues[1] + "[REDACTED]" }
            .replace(secret) { it.groupValues[1] + "[REDACTED]" }

    /**
     * 将脱敏后的普通消息写入信息级日志。
     *
     * @param tag Android 日志标签。
     * @param message 要记录的事件。
     */
    fun i(
        tag: String,
        message: String,
    ) {
        runCatching {
            if (Log.isLoggable(tag, Log.INFO)) Log.i(tag, sanitize(message))
        }
    }

    /**
     * 将消息及可选异常栈脱敏后写入警告日志。
     *
     * @param tag Android 日志标签。
     * @param message 警告说明。
     * @param throwable 触发警告的异常。
     */
    fun w(
        tag: String,
        message: String,
        throwable: Throwable? = null,
    ) {
        runCatching { Log.w(tag, diagnostic(message, throwable)) }
    }

    /**
     * 将消息及可选异常栈脱敏后写入错误日志。
     *
     * @param tag Android 日志标签。
     * @param message 错误说明。
     * @param throwable 导致错误的异常。
     */
    fun e(
        tag: String,
        message: String,
        throwable: Throwable? = null,
    ) {
        runCatching { Log.e(tag, diagnostic(message, throwable)) }
    }

    /**
     * 合并消息与异常栈后一次性脱敏，覆盖嵌套异常中的认证信息。
     *
     * @param message 诊断事件说明。
     * @param throwable 需附加堆栈的异常，可为空。
     * @return 可写入日志的诊断文字。
     */
    internal fun diagnostic(
        message: String,
        throwable: Throwable?,
    ): String = sanitize(if (throwable == null) message else message + "\n" + throwable.stackTraceToString())
}
