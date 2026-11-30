package com.unscientificjszhai.justplayer.data.lan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionManager
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 组合已保存的服务器设置与当前探测结果。
 *
 * @property config 已保存的服务器连接配置。
 * @property status 当前探测结果，尚未探测时为空。
 */
data class MonitoredServer(
    val config: LanServerConfig,
    val status: ProbeResult?,
)

/**
 * 先发布待探测列表，取得权限后并发探测。每得到一个结果便更新并发布快照，快照沿用原配置顺序。
 *
 * @param saved 需要探测的服务器列表。
 * @param permitted 每次启动探测前检查局域网权限的函数。
 * @param probe 探测单台已保存服务器的操作。
 * @return 从待探测状态开始逐项更新的服务器列表流。
 */
internal fun probeSavedServers(
    saved: List<LanServerConfig>,
    permitted: () -> Boolean,
    probe: suspend (LanServerConfig) -> ProbeResult,
): Flow<List<MonitoredServer>> =
    channelFlow {
        var current = saved.map { MonitoredServer(it, null) }
        send(current)
        if (!permitted()) return@channelFlow
        val limiter = Semaphore(4)
        val lock = Mutex()
        saved.forEachIndexed { index, config ->
            launch {
                val result =
                    limiter.withPermit {
                        if (!permitted()) return@launch
                        try {
                            probe(config)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            ProbeResult.Offline("无法连接到共享目录")
                        }
                    }
                lock.withLock {
                    current = current.toMutableList().apply { set(index, MonitoredServer(config, result)) }
                    send(current)
                }
            }
        }
    }

/**
 * 在网络变化、服务器设置更新或主动刷新时重新探测已添加服务器。
 *
 * @param context 注册默认网络回调的应用上下文。
 * @param saved 提供已保存服务器及其凭据的仓库。
 * @param clients 提供协议探测实现的注册表。
 * @param permissions 判断能否访问局域网的权限管理器。
 * @param io 执行网络探测的 I/O 调度器。
 * @param scope 共享服务器状态流的应用级作用域。
 */
@Singleton
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class ServerStatusMonitor
    @Inject
    constructor(
        @ApplicationContext context: Context,
        saved: SavedLanServers,
        clients: LanClientRegistry,
        permissions: LanPermissionManager,
        @IoDispatcher io: CoroutineDispatcher,
        @ApplicationScope scope: CoroutineScope,
    ) {
        private val revision = MutableStateFlow(0L)

        val servers: Flow<List<MonitoredServer>> =
            combine(saved.servers, defaultNetworkChanges(context).debounce(200), revision) { configs, _, _ -> configs }
                .flatMapLatest { configs ->
                    probeSavedServers(configs, { permissions.currentState() == LanPermissionState.GRANTED }) { listed ->
                        val (config, credentials) = saved.access(listed.serverId)
                        permissions.requireAccess()
                        clients[config.protocol].probe(config, credentials)
                    }
                }.flowOn(io)
                .shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

        /** 请求重新探测当前已添加的服务器。 */
        fun refresh() = revision.update { it + 1 }

        private fun defaultNetworkChanges(context: Context): Flow<Unit> =
            callbackFlow {
                val manager = context.getSystemService(ConnectivityManager::class.java)
                val callback =
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            trySend(Unit)
                        }

                        override fun onLost(network: Network) {
                            trySend(Unit)
                        }

                        override fun onCapabilitiesChanged(
                            network: Network,
                            networkCapabilities: NetworkCapabilities,
                        ) {
                            trySend(Unit)
                        }
                    }
                manager.registerDefaultNetworkCallback(callback)
                trySend(Unit)
                awaitClose { manager.unregisterNetworkCallback(callback) }
            }
    }
