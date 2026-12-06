package com.unscientificjszhai.justplayer.player.engine

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.EqualizerPreset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject

/**
 * 提供标准十频段均衡器的中心频率和内置预设，并持久化用户命名的自定义均衡器曲线。
 *
 * @param store 保存自定义预设列表的偏好存储。
 */
class EqualizerManager
    @Inject
    constructor(
        private val store: DataStore<Preferences>,
    ) {
        private val key = stringPreferencesKey("custom_equalizer_presets")
        private val json = Json { ignoreUnknownKeys = true }

        val customPresets: Flow<List<EqualizerPreset>> =
            store.data
                .catch { error ->
                    if (error is IOException) {
                        RedactingLogger.w("EqualizerManager", "读取均衡器预设失败，已回退为空列表", error)
                        emit(emptyPreferences())
                    } else {
                        throw error
                    }
                }.map(::decode)

        /**
         * 读取十段均衡器各频段的中心频率。
         *
         * @return 按频段索引排列的十个中心频率，单位为 Hz。
         */
        fun bandFrequenciesHz(): List<Float> = STANDARD_BAND_FREQUENCIES_HZ

        /**
         * 返回内置均衡器预设列表，供控制面板直接选用或二次微调。
         *
         * @return 按默认顺序排列的内置预设名称、前置增益及十频段增益。
         */
        fun builtInPresets(): List<EqualizerPreset> = BUILT_IN_PRESETS

        /**
         * 保存命名预设；已有同名预设时原位替换其曲线。
         *
         * @param name 用户输入的预设名称，去除首尾空白后必须非空。
         * @param curve 需要持久化的前置增益与频段增益。
         */
        suspend fun saveCustom(
            name: String,
            curve: EqualizerCurve,
        ) {
            val label = name.trim()
            require(label.isNotEmpty()) { "请输入均衡器预设名称" }
            store.edit { prefs ->
                val current = decode(prefs)
                val updated = EqualizerPreset(label, curve)
                val result =
                    if (current.any { it.name == label }) current.map { if (it.name == label) updated else it } else current + updated
                prefs[key] = json.encodeToString(result)
            }
        }

        /**
         * 从持久存储中删除指定名称的自定义均衡器预设。
         *
         * @param name 要删除的自定义预设名称。
         */
        suspend fun deleteCustom(name: String) {
            val label = name.trim()
            if (label.isEmpty()) return
            store.edit { prefs ->
                val result = decode(prefs).filterNot { it.name == label }
                prefs[key] = json.encodeToString(result)
            }
        }

        private fun decode(prefs: Preferences): List<EqualizerPreset> =
            prefs[key]?.let { raw ->
                runCatching { json.decodeFromString<List<EqualizerPreset>>(raw) }
                    .getOrElse { error ->
                        RedactingLogger.w("EqualizerManager", "解析自定义均衡器预设失败，已忽略损坏数据", error)
                        emptyList()
                    }
            } ?: emptyList()

        /** 存放标准 ISO 十段中心频率与经典内置预设曲线。 */
        companion object {
            /** 标准十段均衡器各频段中心频率，单位为 Hz。 */
            val STANDARD_BAND_FREQUENCIES_HZ: List<Float> =
                listOf(31.25f, 62.5f, 125f, 250f, 500f, 1_000f, 2_000f, 4_000f, 8_000f, 16_000f)

            internal val BUILT_IN_PRESETS: List<EqualizerPreset> =
                listOf(
                    preset("Flat", 0f, listOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
                    preset("Classical", 0f, listOf(0f, 0f, 0f, 0f, 0f, 0f, -4.5f, -4.5f, -4.5f, -6f)),
                    preset("Club", 0f, listOf(0f, 0f, 4.8f, 3.3f, 3.3f, 3.3f, 1.9f, 0f, 0f, 0f)),
                    preset("Dance", 0f, listOf(5.7f, 4.3f, 1.4f, 0f, 0f, -3.3f, -4.3f, -4.3f, 0f, 0f)),
                    preset("Full Bass", 0f, listOf(-4.8f, 5.7f, 5.7f, 3.3f, 1.0f, -2.4f, -4.8f, -6.2f, -6.7f, -6.7f)),
                    preset("Full Bass and Treble", 0f, listOf(4.3f, 3.3f, 0f, -4.3f, -2.9f, 1.0f, 4.8f, 6.7f, 7.2f, 7.2f)),
                    preset("Full Treble", 0f, listOf(-5.7f, -5.7f, -5.7f, -2.4f, 1.4f, 6.7f, 9.6f, 9.6f, 9.6f, 10.1f)),
                    preset("Headphones", 0f, listOf(2.9f, 6.7f, 3.3f, -1.9f, -1.4f, 1.0f, 2.9f, 5.7f, 7.6f, 8.6f)),
                    preset("Large Hall", 0f, listOf(6.2f, 6.2f, 3.3f, 3.3f, 0f, -2.9f, -2.9f, -2.9f, 0f, 0f)),
                    preset("Live", 0f, listOf(-2.9f, 0f, 2.4f, 3.3f, 3.3f, 3.3f, 2.4f, 1.4f, 1.4f, 1.4f)),
                    preset("Party", 0f, listOf(4.3f, 4.3f, 0f, 0f, 0f, 0f, 0f, 0f, 4.3f, 4.3f)),
                    preset("Pop", 0f, listOf(-1.0f, 2.9f, 4.3f, 4.8f, 3.3f, 0f, -1.4f, -1.4f, -1.0f, -1.0f)),
                    preset("Reggae", 0f, listOf(0f, 0f, 0f, -3.3f, 0f, 3.8f, 3.8f, 0f, 0f, 0f)),
                    preset("Rock", 0f, listOf(4.8f, 2.9f, -3.3f, -4.8f, -1.9f, 2.4f, 5.3f, 6.7f, 6.7f, 6.7f)),
                    preset("Ska", 0f, listOf(-1.4f, -2.9f, -2.4f, 0f, 2.4f, 3.3f, 5.3f, 5.7f, 6.7f, 5.7f)),
                    preset("Soft", 0f, listOf(2.9f, 1.0f, 0f, -1.4f, 0f, 2.4f, 4.8f, 5.7f, 6.7f, 7.2f)),
                    preset("Soft Rock", 0f, listOf(2.4f, 2.4f, 1.4f, 0f, -2.4f, -3.3f, -1.9f, 0f, 1.4f, 5.3f)),
                    preset("Techno", 0f, listOf(4.8f, 3.3f, 0f, -3.3f, -2.9f, 0f, 4.8f, 5.7f, 5.7f, 5.3f)),
                )

            private fun preset(
                name: String,
                preAmp: Float,
                bands: List<Float>,
            ): EqualizerPreset = EqualizerPreset(name, EqualizerCurve(preAmp, bands), builtIn = true)
        }
    }
