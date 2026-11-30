package com.unscientificjszhai.justplayer.core.logging

import org.slf4j.ILoggerFactory
import org.slf4j.Marker
import org.slf4j.event.Level
import org.slf4j.helpers.BasicMarkerFactory
import org.slf4j.helpers.LegacyAbstractLogger
import org.slf4j.helpers.NOPMDCAdapter
import org.slf4j.spi.SLF4JServiceProvider

/** 将协议库的 SLF4J 日志接入应用脱敏日志。 */
class ProtocolLogProvider : SLF4JServiceProvider {
    private val factory = ILoggerFactory { loggerName -> ProtocolLogger(loggerName) }
    private val markers = BasicMarkerFactory()
    private val mdc = NOPMDCAdapter()

    /** 满足 SLF4J 初始化约定；日志工厂和适配器已随提供方创建。 */
    override fun initialize() = Unit

    /**
     * 声明此提供方支持的 SLF4J API 版本。
     *
     * @return 用于 SLF4J 兼容性检查的版本字符串。
     */
    override fun getRequestedApiVersion() = "2.0.99"

    /**
     * 提供创建协议日志记录器的工厂。
     *
     * @return 仅输出有限诊断信息的日志工厂。
     */
    override fun getLoggerFactory() = factory

    /**
     * 提供 SLF4J 标记对象的工厂。
     *
     * @return 供协议库使用的基础标记工厂。
     */
    override fun getMarkerFactory() = markers

    /**
     * 提供协议库所需的日志上下文适配器。
     *
     * @return 忽略映射诊断上下文的适配器。
     */
    override fun getMDCAdapter() = mdc
}

/**
 * 记录协议组件和异常类型，避免将第三方消息或格式化参数写入系统日志。
 *
 * @param loggerName SLF4J 请求的协议组件名称。
 */
private class ProtocolLogger(
    loggerName: String,
) : LegacyAbstractLogger() {
    init {
        name = loggerName
    }

    /**
     * 决定是否接收协议跟踪日志。
     *
     * @return 始终为假。
     */
    override fun isTraceEnabled() = false

    /**
     * 决定是否接收协议调试日志。
     *
     * @return 始终为假。
     */
    override fun isDebugEnabled() = false

    /**
     * 决定是否接收协议普通日志。
     *
     * @return 始终为假。
     */
    override fun isInfoEnabled() = false

    /**
     * 决定是否接收协议警告日志。
     *
     * @return 始终为真。
     */
    override fun isWarnEnabled() = true

    /**
     * 决定是否接收协议错误日志。
     *
     * @return 始终为真。
     */
    override fun isErrorEnabled() = true

    /**
     * 向 SLF4J 提供日志适配器的调用者类名。
     *
     * @return 适配器的完整类名。
     */
    override fun getFullyQualifiedCallerName(): String = ProtocolLogger::class.java.name

    /**
     * 只记录组件名称和异常类型，并按错误或警告级别输出。
     *
     * @param level 第三方日志的严重级别。
     * @param marker 第三方日志标记，输出时忽略。
     * @param message 可能包含敏感数据的消息模板，输出时忽略。
     * @param arguments 可能包含凭据的格式化参数，输出时忽略。
     * @param throwable 仅提取类型名称的异常。
     */
    override fun handleNormalizedLoggingCall(
        level: Level,
        marker: Marker?,
        message: String?,
        arguments: Array<out Any?>?,
        throwable: Throwable?,
    ) {
        // 第三方日志参数可能直接携带口令、会话令牌或完整请求。仅记录组件与异常种类。
        val diagnostic = listOfNotNull(name, throwable?.javaClass?.simpleName).joinToString(" ")
        if (level == Level.ERROR) RedactingLogger.e("LanProtocol", diagnostic) else RedactingLogger.w("LanProtocol", diagnostic)
    }
}
