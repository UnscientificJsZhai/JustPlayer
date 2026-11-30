package com.unscientificjszhai.justplayer.domain.repository

import com.unscientificjszhai.justplayer.domain.model.AppSettings
import kotlinx.coroutines.flow.Flow

/** 提供全局设置的观察与原子更新接口。 */
interface SettingsRepository {
    val settings: Flow<AppSettings>

    /**
     * 针对最近一次已提交的全局设置执行原子更新。
     *
     * @param transform 从最新设置生成待保存设置的变换。
     */
    suspend fun update(transform: (AppSettings) -> AppSettings)
}
