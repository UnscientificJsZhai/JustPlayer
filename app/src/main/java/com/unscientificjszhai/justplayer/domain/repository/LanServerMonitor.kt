package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import kotlinx.coroutines.flow.Flow

/** 持续观察已添加服务器的在线状态，并支持全部或按单台触发重新探测。 */
interface LanServerMonitor {
    val servers: Flow<List<MonitoredServer>>

    /** 请求重新探测当前已添加的全部服务器。 */
    fun refresh()

    /** 仅当局域网访问权限相较最近一次探测发生变化时，请求重新探测当前已添加的全部服务器。 */
    fun refreshIfPermissionChanged() = Unit

    /**
     * 仅重新探测指定服务器，保留其余服务器的已有在线状态快照。
     *
     * @param serverId 待重试探测的服务器配置标识。
     */
    fun refreshServer(serverId: String)
}
