package com.unscientificjszhai.justplayer.domain.model

import java.nio.charset.Charset

/** 定义设置界面和持久化设置共同使用的取值范围，并校正旧设置。 */
object SettingsValues {
    val networkCachingMs = 100..60_000
    val subtitleSizeSp = 2..100

    /**
     * 校正网络缓存、屏幕亮度、字幕字号和颜色，无法识别的字幕编码回退为 UTF-8。
     *
     * @param value 需要校正的应用设置，可能来自旧版 DataStore。
     * @return 保留其余字段、并将上述字段校正到有效范围的设置。
     */
    fun normalize(value: AppSettings): AppSettings {
        val brightness =
            value.playback.rememberedScreenBrightness
                ?.takeIf { it.isFinite() }
                ?.coerceIn(0f, 1f)
        val encoding = value.subtitle.defaultTextEncoding
        val validEncoding = runCatching { Charset.isSupported(encoding) }.getOrDefault(false)
        return value.copy(
            advanced = value.advanced.copy(networkCachingMs = value.advanced.networkCachingMs.coerceIn(networkCachingMs)),
            playback = value.playback.copy(rememberedScreenBrightness = brightness),
            subtitle =
                value.subtitle.copy(
                    fontSizeSp = value.subtitle.fontSizeSp.coerceIn(subtitleSizeSp),
                    textColorArgb = value.subtitle.textColorArgb and 0xffffffffL,
                    defaultTextEncoding = if (validEncoding) encoding else "UTF-8",
                ),
        )
    }
}
