package com.unscientificjszhai.justplayer.data.local.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.SettingsValues
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import java.io.IOException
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

        override val settings: Flow<AppSettings> =
            store.data
                .catch { error ->
                    if (error is IOException) {
                        RedactingLogger.w("SettingsDataStore", "读取偏好设置失败，已回退默认设置", error)
                        emit(emptyPreferences())
                    } else {
                        throw error
                    }
                }.map(::decode)
                .distinctUntilChanged()

        /**
         * 在 DataStore 的同一次编辑事务中读取最新设置，应用变换并校正取值后保存。
         *
         * @param transform 根据最新已提交设置生成新值的变换。
         */
        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            store.edit { preferences ->
                preferences[settingsKey] = json.encodeToString(SettingsValues.normalize(transform(decode(preferences))))
            }
        }

        /**
         * 解码并校正已保存的设置值，首次读取或 JSON 损坏时使用默认值。
         *
         * @param preferences 本次读取的偏好快照。
         * @return 快照对应的应用设置。
         */
        private fun decode(preferences: Preferences): AppSettings =
            preferences[settingsKey]?.let { raw ->
                runCatching { SettingsValues.normalize(json.decodeFromString<AppSettings>(raw)) }
                    .getOrElse { error ->
                        RedactingLogger.w("SettingsDataStore", "解析全局设置失败，已回退默认设置", error)
                        AppSettings()
                    }
            } ?: AppSettings()
    }
