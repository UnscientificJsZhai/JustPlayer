package com.unscientificjszhai.justplayer.domain.model

import java.nio.charset.Charset

/** 定义设置界面和持久化设置共同使用的取值范围，并校正旧设置。 */
object SettingsValues {
    val networkCachingMs = 100..60_000
    val subtitleSizeSp = 2..100

    /**
     * 校正网络缓存、字幕字号和颜色，无法识别的字幕编码回退为 UTF-8。
     *
     * @param value 需要校正的应用设置，可能来自旧版 DataStore。
     * @return 保留其余字段、并将上述字段校正到有效范围的设置。
     */
    fun normalize(value: AppSettings): AppSettings {
        val encoding = value.subtitle.defaultTextEncoding
        val validEncoding = runCatching { Charset.isSupported(encoding) }.getOrDefault(false)
        val normalizedPluginPrefs =
            value.advanced.pluginPreferences.let { prefs ->
                prefs.copy(
                    audioPluginOrder = prefs.audioPluginOrder.map(String::trim).filter(String::isNotEmpty).distinct(),
                    audioFormatPreferred =
                        prefs.audioFormatPreferred
                            .entries
                            .mapNotNull { (k, v) ->
                                val normKey = k.trim().lowercase()
                                val normVal = v.trim()
                                if (normKey.startsWith("audio/") && normVal.isNotEmpty()) normKey to normVal else null
                            }.toMap(),
                    videoPluginOrder = prefs.videoPluginOrder.map(String::trim).filter(String::isNotEmpty).distinct(),
                    videoFormatPreferred =
                        prefs.videoFormatPreferred
                            .entries
                            .mapNotNull { (k, v) ->
                                val normKey = k.trim().lowercase()
                                val normVal = v.trim()
                                if (normKey.startsWith("video/") && normVal.isNotEmpty()) normKey to normVal else null
                            }.toMap(),
                )
            }
        return value.copy(
            advanced =
                value.advanced.copy(
                    networkCachingMs = value.advanced.networkCachingMs.coerceIn(networkCachingMs),
                    pluginPreferences = normalizedPluginPrefs,
                ),
            subtitle =
                value.subtitle.copy(
                    fontSizeSp = value.subtitle.fontSizeSp.coerceIn(subtitleSizeSp),
                    textColorArgb = value.subtitle.textColorArgb and 0xffffffffL,
                    defaultTextEncoding = if (validEncoding) encoding else "UTF-8",
                ),
        )
    }
}
