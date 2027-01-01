package com.unscientificjszhai.justplayer.di

import android.app.ActivityManager
import android.content.Context
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.player.plugin.AndroidIsolatedPluginBinderConnector
import com.unscientificjszhai.justplayer.player.plugin.AndroidPluginDiscoveryScanner
import com.unscientificjszhai.justplayer.player.plugin.NoBackupPluginTrustStore
import com.unscientificjszhai.justplayer.player.plugin.PluginConnectionManager
import com.unscientificjszhai.justplayer.player.plugin.PluginMemoryBudgetGuard
import com.unscientificjszhai.justplayer.player.plugin.PluginPreferenceCodec
import com.unscientificjszhai.justplayer.player.plugin.PluginRegistryManager
import com.unscientificjszhai.justplayer.player.plugin.PluginRuntimeCoordinator
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import javax.inject.Singleton

/**
 * 为应用级作用域提供解码器插件的发现扫描、防备份信任库、连接管理器与统一运行时协调器。
 */
@Module
@InstallIn(SingletonComponent::class)
object DecoderPluginModule {
    /**
     * 构造全局唯一的 [PluginRuntimeCoordinator]，共享 `noBackupFilesDir` 信任存储、
     * 隔离进程连接管理器与共享内存预算守卫，并在插件被卸载、重装或签名变更撤销信任时同步清理残留路由偏好引用。
     *
     * @param context 应用级上下文。
     * @param appScope 应用级协程作用域。
     * @param settingsRepository 应用设置仓库，用于清理被撤销/卸载重装插件的可备份路由偏好引用。
     * @return 全局单例 [PluginRuntimeCoordinator]。
     */
    @Provides
    @Singleton
    fun providePluginRuntimeCoordinator(
        @ApplicationContext context: Context,
        @ApplicationScope appScope: CoroutineScope,
        settingsRepository: SettingsRepository,
    ): PluginRuntimeCoordinator {
        val appContext = context.applicationContext
        val discoveryScanner = AndroidPluginDiscoveryScanner(appContext)
        val trustStore = NoBackupPluginTrustStore.create(appContext)
        val registryManager = PluginRegistryManager(discoveryScanner, trustStore)
        registryManager.addInvalidationListener { component, reason ->
            if (PluginRegistryManager.shouldPurgeRoutingReferencesForReason(reason)) {
                appScope.launch(Dispatchers.IO) {
                    settingsRepository.update { current ->
                        val cleaned =
                            PluginPreferenceCodec.removePluginReferences(
                                current.advanced.pluginPreferences,
                                setOf(component.flattenedKey),
                            )
                        current.copy(advanced = current.advanced.copy(pluginPreferences = cleaned))
                    }
                }
            }
        }
        val bindCallbackExecutor = Executors.newCachedThreadPool()
        val binderConnector = AndroidIsolatedPluginBinderConnector(appContext, bindCallbackExecutor)
        val connectionManager = PluginConnectionManager(registryManager, binderConnector)
        val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val maxBudgetBytes =
            if (activityManager?.isLowRamDevice == true) {
                PluginMemoryBudgetGuard.LOW_RAM_HOST_BUDGET_BYTES
            } else {
                PluginMemoryBudgetGuard.STANDARD_HOST_BUDGET_BYTES
            }
        val budgetGuard = PluginMemoryBudgetGuard(maxBudgetBytes)
        return PluginRuntimeCoordinator(
            registryManager = registryManager,
            connectionManager = connectionManager,
            budgetGuard = budgetGuard,
            appScope = appScope,
            registerPackageReceiver = { registryManager.registerPackageChangeReceiver(appContext) },
        )
    }
}
