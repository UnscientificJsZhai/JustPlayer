package com.unscientificjszhai.justplayer.data.local.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 使用 Preferences DataStore 持久化全局设置，并提供去重的设置流。
 *
 * @param store 保存全局设置 JSON 的偏好存储。
 */
@Singleton
class SettingsDataStore
    @Inject
    constructor(
        private val store: DataStore<Preferences>,
    ) : SettingsRepository {
        private val settingsKey = stringPreferencesKey("global_settings")
        private val json =
            Json {
                ignoreUnknownKeys = true
                coerceInputValues = true
                encodeDefaults = true
            }

        override val settings: Flow<AppSettings> = store.data.map(::decode).distinctUntilChanged()

        /**
         * 在 DataStore 的同一次编辑事务中读取当前设置并保存变换结果。
         *
         * @param transform 根据最新已提交设置生成新值的变换。
         */
        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            store.edit { preferences ->
                preferences[settingsKey] = json.encodeToString(transform(decode(preferences)))
            }
        }

        /**
         * 从偏好快照还原全局设置，首次读取时使用默认值。
         *
         * @param preferences 本次读取的偏好快照。
         * @return 快照对应的应用设置。
         */
        private fun decode(preferences: Preferences): AppSettings =
            preferences[settingsKey]?.let { json.decodeFromString(it) } ?: AppSettings()
    }
