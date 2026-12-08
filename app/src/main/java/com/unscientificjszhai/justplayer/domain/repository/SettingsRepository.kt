package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.AppSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 提供全局设置的观察与原子更新接口。 */
interface SettingsRepository {
    val settings: Flow<AppSettings>

    /**
     * 针对最近一次已提交的全局设置执行原子更新。
     *
     * @param transform 从最新设置生成待保存设置的变换。
     */
    suspend fun update(transform: (AppSettings) -> AppSettings)

    /** 提供便于测试或隔离场景使用的内存实现工厂。 */
    companion object {
        /**
         * 创建一个仅驻留在内存中的设置仓库，用于单测与界面夹具。
         *
         * @param initial 仓库的初始全局设置快照。
         * @return 支持实时观察与原子更新的内存设置仓库。
         */
        fun inMemory(initial: AppSettings = AppSettings()): SettingsRepository =
            object : SettingsRepository {
                private val state = MutableStateFlow(initial)
                override val settings: Flow<AppSettings> = state.asStateFlow()

                override suspend fun update(transform: (AppSettings) -> AppSettings) {
                    state.update(transform)
                }
            }
    }
}
