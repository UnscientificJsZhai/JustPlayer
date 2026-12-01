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
import org.videolan.libvlc.MediaPlayer
import java.io.IOException
import javax.inject.Inject

/**
 * 读取 VLC 的频段与内置预设，并持久化用户命名的均衡器曲线。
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
         * 读取原生均衡器各频段的中心频率。
         *
         * @return 按频段索引排列的中心频率，单位为 Hz。
         */
        fun bandFrequenciesHz(): List<Float> = List(MediaPlayer.Equalizer.getBandCount(), MediaPlayer.Equalizer::getBandFrequency)

        /**
         * 将 VLC 内置均衡器预设转换为可编辑的曲线。
         *
         * @return 按 VLC 预设顺序排列的名称、前置增益及频段增益。
         */
        fun builtInPresets(): List<EqualizerPreset> =
            List(MediaPlayer.Equalizer.getPresetCount()) { index ->
                val eq = MediaPlayer.Equalizer.createFromPreset(index)
                EqualizerPreset(
                    MediaPlayer.Equalizer.getPresetName(index),
                    EqualizerCurve(eq.preAmp, List(MediaPlayer.Equalizer.getBandCount(), eq::getAmp)),
                    builtIn = true,
                )
            }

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

        /** 提供将应用均衡器曲线写入 VLC 播放器的入口。 */
        companion object {
            /**
             * 按频段设置原生均衡器，并将其应用于播放器。
             *
             * @param player 接收均衡器设置的 VLC 播放器。
             * @param curve 要应用的曲线，空值关闭均衡器。
             * @return VLC 是否接受本次均衡器设置。
             */
            fun apply(
                player: MediaPlayer,
                curve: EqualizerCurve?,
            ): Boolean {
                val native =
                    curve?.let { values ->
                        MediaPlayer.Equalizer.create().apply {
                            setPreAmp(values.preAmp)
                            values.bands.forEachIndexed(::setAmp)
                        }
                    }
                return player.setEqualizer(native)
            }
        }
    }
