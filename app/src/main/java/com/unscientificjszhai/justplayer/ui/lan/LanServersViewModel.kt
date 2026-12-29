package com.unscientificjszhai.justplayer.ui.lan

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.core.permissions.LanAccessChecker
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionRequired
import com.unscientificjszhai.justplayer.core.permissions.LanPermissionState
import com.unscientificjszhai.justplayer.core.permissions.isLanHost
import com.unscientificjszhai.justplayer.core.withOperationFailure
import com.unscientificjszhai.justplayer.data.lan.ShareUnavailable
import com.unscientificjszhai.justplayer.domain.model.AuthStatus
import com.unscientificjszhai.justplayer.domain.model.AuthenticationRequired
import com.unscientificjszhai.justplayer.domain.model.LanLoginTarget
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MonitoredServer
import com.unscientificjszhai.justplayer.domain.model.ProbeResult
import com.unscientificjszhai.justplayer.domain.model.SmbShareEnumerationUnavailable
import com.unscientificjszhai.justplayer.domain.repository.LanServerMonitor
import com.unscientificjszhai.justplayer.domain.repository.LanServerRepository
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.LanFolderRoute
import com.unscientificjszhai.justplayer.ui.navigation.LanServersManageRoute
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject
import javax.net.ssl.SSLException

/**
 * 描述已配置服务器的探活结果及当前进行中的管理操作。
 *
 * @property permission 当前局域网访问权限。
 * @property servers 已配置服务器及各自的连通性检测结果。
 * @property editing 正在新增或编辑的服务器配置，未编辑时为空。
 * @property login 当前需要输入登录凭据的配置。
 * @property loginTarget 当前需要认证的目录或文件。
 * @property remove 等待用户确认移除的配置。
 * @property busy 正在提交配置或登录操作时为真。
 * @property canCancel 在请求验证期间允许取消，写入配置时为假。
 * @property error 最近操作失败时显示的字符串资源，成功时为空。
 * @property showPermissionPrompt 当系统未授予局域网访问权限且无法继续弹窗时展示设置引导对话框。
 * @property offlineServerIds 最近一次完成的探测判定为离线的服务器标识，等待重新探测期间保留。
 */
@Immutable
data class ServersState(
    val permission: LanPermissionState,
    val servers: List<MonitoredServer> = emptyList(),
    val editing: LanServerConfig? = null,
    val login: LanServerConfig? = null,
    val loginTarget: LanLoginTarget = LanLoginTarget(),
    val remove: LanServerConfig? = null,
    val busy: Boolean = false,
    val canCancel: Boolean = true,
    val error: Int? = null,
    val showPermissionPrompt: Boolean = false,
    val offlineServerIds: Set<String> = emptySet(),
) : UiState {
    /**
     * 判断指定已探测服务器当前是否需要向用户请求局域网访问权限。
     *
     * @param server 待判断的已保存服务器及其最近一次探测结果。
     * @return 当局域网权限未授予，且该服务器为局域网主机或探测被权限拦截时返回真。
     */
    fun needsPermission(server: MonitoredServer): Boolean =
        permission != LanPermissionState.GRANTED &&
            (server.status == ProbeResult.PermissionRequired || isLanHost(server.config.host))

    /**
     * 判断正在浏览的共享目录当前是否需要向用户请求局域网访问权限。
     *
     * @param serverId 当前打开目录所属的服务器标识。
     * @param error 目录读取返回的错误提示资源，无错误时为空。
     * @return 当局域网权限未授予，且目录已报缺权限错误或对应服务器需局域网权限时返回真。
     */
    fun needsPermission(
        serverId: String,
        error: Int?,
    ): Boolean =
        permission != LanPermissionState.GRANTED &&
            (error == R.string.lan_permission_needed || servers.any { it.config.serverId == serverId && needsPermission(it) })
}

/** 表示服务器管理、访问授权和共享浏览操作。 */
sealed interface ServersIntent : UiIntent {
    /** 页面可见时同步局域网权限状态，仅当权限相较最近一次探测发生变化时重新探测已保存服务器。 */
    data object SyncPermission : ServersIntent

    /** 检查局域网权限并重新探测已保存服务器。 */
    data object Refresh : ServersIntent

    /**
     * 仅重新探测指定的离线服务器，不影响其他已在线服务器的当前状态。
     *
     * @property serverId 需要单独重试连接的服务器配置标识。
     */
    data class Retry(
        val serverId: String,
    ) : ServersIntent

    /** 请求 Android 局域网访问权限。 */
    data object Authorize : ServersIntent

    /**
     * 接收系统局域网权限对话框的授权结果。
     *
     * @property granted 系统回调是否已授予局域网权限。
     */
    data class PermissionResult(
        val granted: Boolean,
    ) : ServersIntent

    /** 关闭局域网权限引导提示弹窗。 */
    data object DismissPermissionPrompt : ServersIntent

    /** 前往系统应用详情页调整权限。 */
    data object OpenSettings : ServersIntent

    /** 进入服务器管理列表。 */
    data object Manage : ServersIntent

    /** 直接打开新增表单，在填写地址后按需提示授权。 */
    data object RequestAdd : ServersIntent

    /** 关闭当前可取消的编辑、登录或移除对话框。 */
    data object Dismiss : ServersIntent

    /**
     * 根据探活结果打开共享，或要求补充登录凭据。
     *
     * @property server 用户希望访问的已配置服务器及其状态。
     */
    data class Browse(
        val server: MonitoredServer,
    ) : ServersIntent

    /**
     * 为指定服务器显示登录表单。
     *
     * @property config 需要验证访问凭据的配置。
     * @property target 实际要求认证的目录或文件。
     */
    data class Authenticate(
        val config: LanServerConfig,
        val target: LanLoginTarget,
    ) : ServersIntent

    /**
     * 打开已保存配置的编辑表单。
     *
     * @property config 用户选中的服务器配置。
     */
    data class Edit(
        val config: LanServerConfig,
    ) : ServersIntent

    /**
     * 提交服务器表单，并按调用场景决定是否在验证成功后打开共享。
     *
     * @param config 待保存或验证的服务器配置。
     * @param password 本次输入的密码，未输入时为空。
     * @param openAfter 验证通过后是否导航到该共享。
     * @param existing 是否从已存在的配置打开本次表单。
     */
    class Save(
        val config: LanServerConfig,
        val password: String?,
        val openAfter: Boolean,
        val existing: Boolean,
    ) : ServersIntent

    /**
     * 清除指定服务器已保存的密码。
     *
     * @property id 服务器配置标识。
     */
    data class Forget(
        val id: String,
    ) : ServersIntent

    /**
     * 关闭服务器的密码保存选项并清理已有凭据。
     *
     * @property config 待更新密码保存策略的配置。
     */
    data class DisableSaving(
        val config: LanServerConfig,
    ) : ServersIntent

    /**
     * 要求用户确认删除服务器及其凭据。
     *
     * @property config 待移除的服务器。
     */
    data class Remove(
        val config: LanServerConfig,
    ) : ServersIntent

    /** 执行已确认的服务器删除操作。 */
    data object ConfirmRemove : ServersIntent
}

/** 由页面执行的局域网授权、系统设置及导航操作。 */
sealed interface ServersEffect : UiEffect {
    /** 显示局域网访问权限申请。 */
    data object Permission : ServersEffect

    /** 打开本应用的系统详情页以调整局域网访问权限。 */
    data object SystemSettings : ServersEffect

    /**
     * 打开已解析的共享目录或管理页面。
     *
     * @property destination 下一页面的路由。
     */
    data class Navigate(
        val destination: AppDestination,
    ) : ServersEffect
}

/**
 * 协调权限检查、服务器探活、配置编辑及身份验证。
 *
 * @param monitor 提供已保存服务器的可用状态并执行重新探测。
 * @param repository 管理连接配置和凭据。
 * @param permissions 检查并记录局域网权限请求。
 */
@HiltViewModel
class LanServersViewModel
    @Inject
    constructor(
        private val monitor: LanServerMonitor,
        private val repository: LanServerRepository,
        private val permissions: LanAccessChecker,
    ) : MviViewModel<ServersState, ServersIntent, ServersEffect>(ServersState(permissions.currentState())) {
        private var pendingPermission: CompletableDeferred<Boolean>? = null
        private var submission: Job? = null

        init {
            viewModelScope.launch {
                monitor.servers.collect { servers ->
                    updateState { state ->
                        val offlineIds =
                            servers.mapNotNullTo(mutableSetOf()) { server ->
                                val id = server.config.serverId
                                when (server.status) {
                                    is ProbeResult.Offline -> id
                                    is ProbeResult.Online, ProbeResult.PermissionRequired -> null
                                    null -> id.takeIf { it in state.offlineServerIds }
                                }
                            }
                        state.copy(servers = servers, offlineServerIds = offlineIds)
                    }
                }
            }
        }

        /**
         * 按管理或浏览请求修改服务器状态、提交仓库操作或发出导航事件。
         *
         * @param intent 来自首页或服务器管理页的操作。
         */
        override fun dispatch(intent: ServersIntent) {
            when (intent) {
                ServersIntent.SyncPermission -> {
                    val current = permissions.currentState()
                    updateState {
                        it.copy(
                            permission = current,
                            showPermissionPrompt = it.showPermissionPrompt && current != LanPermissionState.GRANTED,
                        )
                    }
                    monitor.refreshIfPermissionChanged()
                }

                ServersIntent.Refresh -> {
                    val current = permissions.currentState()
                    updateState {
                        it.copy(
                            permission = current,
                            showPermissionPrompt = it.showPermissionPrompt && current != LanPermissionState.GRANTED,
                        )
                    }
                    monitor.refresh()
                }

                is ServersIntent.Retry -> {
                    val current = permissions.currentState()
                    updateState {
                        it.copy(
                            permission = current,
                            showPermissionPrompt = it.showPermissionPrompt && current != LanPermissionState.GRANTED,
                        )
                    }
                    monitor.refreshServer(intent.serverId)
                }

                ServersIntent.Authorize -> {
                    permissions.markRequested()
                    sendEffect(ServersEffect.Permission)
                }

                is ServersIntent.PermissionResult -> onPermissionResult(intent)

                ServersIntent.DismissPermissionPrompt -> {
                    updateState { it.copy(showPermissionPrompt = false) }
                }

                ServersIntent.OpenSettings -> sendEffect(ServersEffect.SystemSettings)

                ServersIntent.Manage -> sendEffect(ServersEffect.Navigate(LanServersManageRoute))

                ServersIntent.RequestAdd -> beginAdd()

                ServersIntent.Dismiss -> dismissEditor()

                is ServersIntent.Authenticate -> updateState { it.copy(login = intent.config, loginTarget = intent.target, error = null) }

                is ServersIntent.Edit -> updateState { it.copy(editing = intent.config, error = null) }

                is ServersIntent.Browse -> browseServer(intent)

                is ServersIntent.Save -> saveServer(intent)

                is ServersIntent.DisableSaving -> mutate {
                    repository.save(
                    intent.config.copy(savePasswordEnabled = false),
                    requireExisting = true,
                )
                }

                is ServersIntent.Forget -> mutate { repository.clearPassword(intent.id) }

                is ServersIntent.Remove -> updateState { it.copy(remove = intent.config, error = null) }

                ServersIntent.ConfirmRemove -> confirmRemoval()
            }
        }

        private fun onPermissionResult(intent: ServersIntent.PermissionResult) {
            val currentPermission = permissions.currentState()
            val granted = intent.granted || currentPermission == LanPermissionState.GRANTED
            updateState {
                it.copy(
                    permission = if (granted) LanPermissionState.GRANTED else currentPermission,
                    showPermissionPrompt = !granted,
                )
            }
            monitor.refresh()
            pendingPermission?.complete(granted)
        }

        private suspend fun requestConnectionPermission(): Boolean {
            val result = CompletableDeferred<Boolean>()
            pendingPermission = result
            return try {
                dispatch(ServersIntent.Authorize)
                result.await()
            } finally {
                pendingPermission = null
            }
        }

        private fun beginAdd() {
            val permission = permissions.currentState()
            updateState {
                it.copy(
                    permission = permission,
                    editing =
                        LanServerConfig(
                            displayName = "",
                            protocol = LanProtocol.SMB,
                            host = "",
                            shareOrBasePath = "",
                            savePasswordEnabled = true,
                        ),
                    error = null,
                )
            }
        }

        private fun dismissEditor() {
            val pending = submission
            if (uiState.value.canCancel) {
                submission = null
                pending?.cancel()
                updateState {
                    it.copy(editing = null, login = null, loginTarget = LanLoginTarget(), remove = null, busy = false, error = null)
                }
            }
        }

        private fun browseServer(intent: ServersIntent.Browse) {
            val server = intent.server
            if (uiState.value.needsPermission(server)) {
                dispatch(ServersIntent.Authorize)
            } else if (server.status is ProbeResult.Online) {
                when (server.status.authStatus) {
                    AuthStatus.REQUIRED, AuthStatus.REJECTED -> {
                        updateState {
                            it.copy(
                                login = server.config,
                                loginTarget = LanLoginTarget(),
                                error = null,
                            )
                        }
                    }

                    AuthStatus.AUTHENTICATED, AuthStatus.SHARE_UNAVAILABLE -> {
                        browse(server.config)
                    }
                }
            }
        }

        private fun saveServer(intent: ServersIntent.Save) {
            val target = if (uiState.value.login != null) uiState.value.loginTarget else LanLoginTarget()
            mutate(cancellable = true, attemptingGuest = intent.config.anonymousAccess) {
                val beginCommit: suspend () -> Unit = {
                    withContext(Dispatchers.Main.immediate) { updateState { it.copy(canCancel = false) } }
                }
                suspend fun connect() =
                    if (intent.existing) {
                        repository.save(intent.config, intent.password, target, requireExisting = true, onCommit = beginCommit)
                    } else {
                        repository.add(intent.config, intent.password, onCommit = beginCommit)
                    }
                val saved =
                    try {
                        connect()
                    } catch (_: LanPermissionRequired) {
                        if (!requestConnectionPermission()) return@mutate
                        connect()
                    }
                updateState { it.copy(editing = null, login = null, loginTarget = LanLoginTarget()) }
                if (intent.openAfter) browse(saved, target.directoryPath)
            }
        }

        private fun confirmRemoval() {
            uiState.value.remove?.let { config ->
                mutate {
                    repository.remove(config.serverId)
                    updateState { it.copy(editing = null, remove = null) }
                }
            }
        }

        private fun browse(
            config: LanServerConfig,
            path: String = "",
        ) {
            sendEffect(
                ServersEffect.Navigate(LanFolderRoute(config.serverId, path, path.substringAfterLast('/').ifEmpty { config.displayName })),
            )
        }

        private fun mutate(
            cancellable: Boolean = false,
            attemptingGuest: Boolean = false,
            action: suspend () -> Unit,
        ) {
            if (uiState.value.busy) return
            updateState { it.copy(busy = true, canCancel = cancellable, error = null) }
            val job =
                viewModelScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        withOperationFailure(
                            recover = { failure ->
                                if (!cancellable || submission == coroutineContext.job) {
                                    val error =
                                        if (attemptingGuest && failure is AuthenticationRequired) {
                                            R.string.lan_authentication_required
                                        } else {
                                            connectionError(failure)
                                        }
                                    updateState { it.copy(error = error) }
                                }
                            },
                        ) {
                            action()
                            monitor.refresh()
                        }
                    } finally {
                        if (!cancellable || submission == coroutineContext.job) {
                            submission = null
                            updateState { it.copy(busy = false, canCancel = true) }
                        }
                    }
                }
            if (cancellable) submission = job
            job.start()
        }
    }

/**
 * 将连接和认证异常转换为可展示的错误提示。
 *
 * @param error 访问共享时遇到的异常。
 * @return 区分凭据、证书、权限、配置或连接失败的字符串资源。
 */
internal fun connectionError(error: Exception): Int =
    when (error) {
        is AuthenticationRequired -> R.string.lan_login_failed
        is SmbShareEnumerationUnavailable -> R.string.lan_smb_shares_unavailable
        is ShareUnavailable -> R.string.lan_browse_root_failed
        is SSLException -> R.string.lan_tls_error
        is SecurityException -> R.string.lan_permission_needed
        is IllegalArgumentException -> R.string.lan_invalid_config
        is IOException -> R.string.lan_connection_failed
        else -> R.string.lan_operation_failed
    }
