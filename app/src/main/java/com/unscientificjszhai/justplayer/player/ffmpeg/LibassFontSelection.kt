package com.unscientificjszhai.justplayer.player.ffmpeg

import java.io.File
import java.util.Locale

private val FONT_EXTENSIONS = setOf(".ttf", ".otf", ".ttc", ".otc")

private val CURATED_FONT_PREFIXES =
    listOf(
        "notosanscjk",
        "notoserifcjk",
        "notosanssc",
        "notosanstc",
        "notosansjp",
        "notosanskr",
        "notoserifsc",
        "notoseriftc",
        "droidsansfallback",
        "roboto",
        "notoserif-",
        "droidsansmono",
        "cutivemono",
        "sourcesans",
        "misans",
        "harmonyos",
        "pingfang",
        "vivo",
        "opposans",
    )

private val PREFERRED_DEFAULT_FONT_NAMES =
    listOf(
        "NotoSansCJK-Regular.ttc",
        "NotoSansSC-Regular.otf",
        "NotoSansSC-Regular.ttf",
        "DroidSansFallback.ttf",
        "MiSans-Regular.ttf",
        "HarmonyOS_Sans_SC_Regular.ttf",
        "Roboto-Regular.ttf",
    )

private val CJK_NAME_HINTS = listOf("cjk", "hans", "sanssc", "fallback")

/**
 * 判断系统字体文件是否属于供 `libass` 使用的精选集合：核心西文 Sans/Serif/Mono 与常见中日韩字体。
 *
 * 排除表情与彩色字体，以及非 TrueType/OpenType 扩展名的文件。
 *
 * @param fileName 字体文件名，不含目录。
 * @return 属于精选集合时返回真。
 */
internal fun isCuratedSystemFontFile(fileName: String): Boolean {
    val lower = fileName.lowercase(Locale.ROOT)
    if ("emoji" in lower || "color" in lower) return false
    if (FONT_EXTENSIONS.none(lower::endsWith)) return false
    return CURATED_FONT_PREFIXES.any(lower::startsWith)
}

/**
 * 从精选字体中挑选 `libass` 的默认回退字体，优先覆盖 CJK 字形。
 *
 * 依次尝试预设的首选文件名、名称中带 CJK 提示的字体、Roboto 字体，最后退回第一个候选。
 *
 * @param candidates 已筛选的精选字体文件，按发现顺序排列。
 * @return 选中的默认字体；没有候选时为空。
 */
internal fun pickDefaultFallbackFont(candidates: List<File>): File? {
    for (preferredName in PREFERRED_DEFAULT_FONT_NAMES) {
        candidates.firstOrNull { it.name.equals(preferredName, ignoreCase = true) }?.let { return it }
    }
    return candidates.firstOrNull { file -> CJK_NAME_HINTS.any(file.name.lowercase(Locale.ROOT)::contains) }
        ?: candidates.firstOrNull { it.name.lowercase(Locale.ROOT).startsWith("roboto") }
        ?: candidates.firstOrNull()
}
