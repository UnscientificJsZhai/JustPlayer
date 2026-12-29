package com.unscientificjszhai.justplayer.data.lan

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.unscientificjszhai.justplayer.core.permissions.LanAccessChecker
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionRequired
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.withServerAccess
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.di.IoDispatcher
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.domain.repository.LanServerMonitor
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds

/** 兼容同包调用方的服务器探测条目别名。 */
typealias MonitoredServer = com.unscientificjszhai.justplayer.domain.model.MonitoredServer

/**
 * 先发布待探测列表，按服务器分别检查权限并并发探测。每得到一个结果便更新并发布快照，快照沿用原配置顺序，支持按标识单独重探。
 *
 * @param saved 需要探测的服务器列表。
 * @param retryServerIds 请求单独重新探测的服务器标识流。
 * @param probe 探测单台已保存服务器的操作。
 * @return 从待探测状态开始逐项更新的服务器列表流。
 */
internal fun probeSavedServers(
    saved: List<LanServerConfig>,
    retryServerIds: Flow<String> = emptyFlow(),
    probe: suspend (LanServerConfig) -> ProbeResult,
): Flow<List<MonitoredServer>> =
    channelFlow {
        var current = saved.map { MonitoredServer(it, null) }
        send(current)
        val limiter = Semaphore(4)
        val lock = Mutex()
        val jobs = mutableMapOf<String, Job>()

        fun launchProbe(
            index: Int,
            config: LanServerConfig,
        ) {
            jobs[config.serverId]?.cancel()
            val task =
                launch {
                    val result =
                        limiter.withPermit {
                            try {
                                probe(config)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: LanPermissionRequired) {
                                ProbeResult.PermissionRequired
                            } catch (_: Exception) {
                                ProbeResult.Offline("无法连接到共享目录")
                            }
                        }
                    lock.withLock {
                        if (jobs[config.serverId] === coroutineContext.job) {
                            current = current.toMutableList().apply { set(index, MonitoredServer(config, result)) }
                            send(current)
                        }
                    }
                }
            jobs[config.serverId] = task
        }

        saved.forEachIndexed(::launchProbe)
        launch {
            retryServerIds.collect { serverId ->
                val index = saved.indexOfFirst { it.serverId == serverId }
                if (index < 0) return@collect
                val config = saved[index]
                lock.withLock {
                    current = current.toMutableList().apply { set(index, MonitoredServer(config, null)) }
                    send(current)
                }
                launchProbe(index, config)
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
        private val permissions: LanAccessChecker,
        @IoDispatcher io: CoroutineDispatcher,
        @ApplicationScope scope: CoroutineScope,
    ) : LanServerMonitor {
        private val revision = MutableStateFlow(0L)
        private val lastProbedPermission = AtomicReference<LanPermissionState?>(null)
        private val serverRetries = MutableSharedFlow<String>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

        override val servers: Flow<List<MonitoredServer>> =
            combine(saved.servers, defaultNetworkChanges(context).debounce(200.milliseconds), revision) { configs, _, _ -> configs }
                .flatMapLatest { configs ->
                    lastProbedPermission.set(permissions.currentState())
                    probeSavedServers(
                        configs,
                        serverRetries,
                    ) { listed ->
                        val (config, credentials) = saved.access(listed.serverId)
                        val client = clients[config.protocol]
                        classifyProbe(credentials) {
                            permissions.withServerAccess(config.host) {
                                client.probeEndpoint(config, credentials)
                            }
                        }
                    }
                }.flowOn(io)
                .shareIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000, replayExpirationMillis = 0), replay = 1)

        /** 请求重新探测当前已添加的服务器。 */
        override fun refresh() {
            lastProbedPermission.set(permissions.currentState())
            revision.update { it + 1 }
        }

        override fun refreshIfPermissionChanged() {
            val current = permissions.currentState()
            val previous = lastProbedPermission.getAndSet(current)
            if (previous != null && previous != current) {
                revision.update { it + 1 }
            }
        }

        /**
         * 仅重新探测指定服务器，保留其余服务器的已有状态。
         *
         * @param serverId 待重试探测的服务器配置标识。
         */
        override fun refreshServer(serverId: String) {
            serverRetries.tryEmit(serverId)
        }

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
