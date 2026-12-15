package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassSystemFontConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 在真实 Android 设备上验证原生 `libass` 对 ASS 字体、多段字号、内封字体附件、动画与碰撞堆叠的像素级还原。 */
@RunWith(AndroidJUnit4::class)
class LibassSubtitleRenderingTest {
    /** 渲染含大字号主行与 `\rEng` 小字号黄字副行的单条双语对白，验证两行高度比例与各自颜色均被正确还原。 */
    @Test
    fun renderAss_bilingualSingleDialogue_preservesPerSpanFontSizeAndColor() {
        assertTrue("原生 libass 应可用", LibassBridge.isAvailable())
        assertTrue("原生 libass 版本号应大于 0", LibassBridge.version() > 0)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val renderer = SubtitleOverlayRenderer(context)
        try {
            val script =
                """
                [Script Info]
                ScriptType: v4.00+
                PlayResX: 1280
                PlayResY: 720
                [V4+ Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                Style: Default,Roboto,90,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,-1,0,0,0,100,100,0,0,1,0,0,2,20,20,30,1
                Style: Eng,Roboto,28,&H0000FFFF,&H0000FFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,2,20,20,30,1
                [Events]
                Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,HHHHHH\N{\rEng}HHHHHH
                """.trimIndent()
            val doc = SubtitleParser.parse(script, "ass")
            val bitmap =
                requireNotNull(
                    renderer.renderToBitmap(
                        width = 1280,
                        height = 720,
                        payload =
                            SubtitleRenderPayload(
                                document = doc,
                                activeCues = doc.activeCues(1_000_000L),
                                bitmapCues = emptyList(),
                                sampleTimeUs = 1_000_000L,
                                settings = SubtitleSettings(),
                                storageWidth = 1280,
                                storageHeight = 720,
                            ),
                    ),
                )
            try {
                val whiteBounds = findPixelBounds(bitmap) { r, g, b, a -> a > 120 && r > 180 && g > 180 && b > 180 }
                val yellowBounds = findPixelBounds(bitmap) { r, g, b, a -> a > 120 && r > 180 && g > 180 && b < 80 }
                assertTrue("主行白字与副行黄字均应渲染：$whiteBounds / $yellowBounds", !whiteBounds.isEmpty && !yellowBounds.isEmpty)
                assertTrue("主行与副行应上下分离：$whiteBounds / $yellowBounds", whiteBounds.bottom <= yellowBounds.top)
                assertTrue(
                    "主行高度(${whiteBounds.height()})应显著大于副行高度(${yellowBounds.height()})",
                    whiteBounds.height() > yellowBounds.height() * 1.8f,
                )
            } finally {
                bitmap.recycle()
            }
        } finally {
            renderer.close()
        }
    }

    /** 注入容器内封字体附件并在脚本中分别指定等宽字体与比例字体渲染同串窄字符，验证字体族切换真正生效。 */
    @Test
    fun renderAss_containerFontAttachmentAndFnTag_switchesActualGlyphMetrics() {
        val monoFont =
            listOf(
                File("/system/fonts/DroidSansMono.ttf"),
                File("/system/fonts/CutiveMono.ttf"),
            ).firstOrNull(File::isFile)
        val sansFont =
            listOf(
                File("/system/fonts/Roboto-Regular.ttf"),
                File("/system/fonts/RobotoStatic-Regular.ttf"),
            ).firstOrNull(File::isFile)
        checkNotNull(monoFont) { "缺少等宽测试字体" }
        checkNotNull(sansFont) { "缺少无衬线回退字体" }

        // 本会话只允许回退到 Roboto，避免等宽字体从系统目录加载、掩盖附件注入故障。
        val renderer = SubtitleOverlayRenderer { LibassSystemFontConfig(null, sansFont.absolutePath, "Roboto") }
        try {
            val monoFamily = if (monoFont.name.contains("Cutive", ignoreCase = true)) "Cutive Mono" else "Droid Sans Mono"

            fun renderWidthForFont(fontName: String, overrideTag: String = ""): Int {
                val script =
                    """
                    [Script Info]
                    ScriptType: v4.00+
                    PlayResX: 1280
                    PlayResY: 720
                    [V4+ Styles]
                    Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                    Style: Default,$fontName,64,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,5,20,20,20,1
                    [Events]
                    Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                    Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,${overrideTag}iiiiiiiiiiiiii
                    """.trimIndent()
                val doc = SubtitleParser.parse(script, "ass")
                val bmp =
                    requireNotNull(
                        renderer.renderToBitmap(
                            width = 1280,
                            height = 720,
                            payload =
                                SubtitleRenderPayload(
                                    document = doc,
                                    activeCues = doc.activeCues(500_000L),
                                    bitmapCues = emptyList(),
                                    sampleTimeUs = 500_000L,
                                    settings = SubtitleSettings(),
                                    storageWidth = 1280,
                                    storageHeight = 720,
                                ),
                        ),
                    )
                return try {
                    findOpaqueBounds(bmp).width()
                } finally {
                    bmp.recycle()
                }
            }

            val fallbackWidth = renderWidthForFont(monoFamily)
            assertTrue("回退字体应能渲染窄字符", fallbackWidth > 0)
            renderer.setContainerFonts(listOf(EmbeddedFontAttachment(name = monoFont.name, data = monoFont.readBytes())))
            val monoWidth = renderWidthForFont(monoFamily)
            assertTrue("注入等宽字体应使宽度从 $fallbackWidth 增大，实际 $monoWidth", monoWidth > fallbackWidth * 1.4f)
            val sansWidth = renderWidthForFont("Roboto")
            assertEquals(fallbackWidth, sansWidth)
            assertEquals(monoWidth, renderWidthForFont("Roboto", "{\\fn$monoFamily}"))
        } finally {
            renderer.close()
        }
    }

    /** 验证 `\fad` 淡入与 `\t(...)` 渐隐动画按采样时间戳准确插值，且 `\t` 终态不会反向污染初始帧。 */
    @Test
    fun renderAss_fadeAndTransformAnimation_interpolatesWithoutPollutingInitialState() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val renderer = SubtitleOverlayRenderer(context)
        try {
            val fadeScript =
                """
                [Script Info]
                ScriptType: v4.00+
                PlayResX: 640
                PlayResY: 360
                [V4+ Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                Style: Default,Roboto,56,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,-1,0,0,0,100,100,0,0,1,0,0,5,10,10,10,1
                [Events]
                Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                Dialogue: 0,0:00:00.00,0:00:03.00,Default,,0,0,0,,{\fad(500,0)}FADE
                """.trimIndent()
            val fadeDoc = SubtitleParser.parse(fadeScript, "ass")
            val atStart =
                renderer.renderToBitmap(
                    width = 640,
                    height = 360,
                    payload = SubtitleRenderPayload(fadeDoc, fadeDoc.activeCues(0L), emptyList(), 0L, SubtitleSettings(), 640, 360),
                )
            if (atStart != null) {
                try {
                    val opaqueAtZero = countAlphaAbove(atStart, 20)
                    assertTrue("fad(500,0) 在 t=0ms 时应透明，实际不透明像素 $opaqueAtZero", opaqueAtZero == 0)
                } finally {
                    atStart.recycle()
                }
            }
            val atFull =
                requireNotNull(
                    renderer.renderToBitmap(
                        width = 640,
                        height = 360,
                        payload =
                            SubtitleRenderPayload(
                                fadeDoc,
                                fadeDoc.activeCues(700_000L),
                                emptyList(),
                                700_000L,
                                SubtitleSettings(),
                                640,
                                360,
                            ),
                    ),
                )
            try {
                val opaqueAt700 = countAlphaAbove(atFull, 200)
                assertTrue("fad(500,0) 在 t=700ms 时应完全显示，实际不透明像素 $opaqueAt700", opaqueAt700 > 200)
            } finally {
                atFull.recycle()
            }

            val transformScript =
                """
                [Script Info]
                ScriptType: v4.00+
                PlayResX: 640
                PlayResY: 360
                [V4+ Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                Style: Default,Roboto,56,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,-1,0,0,0,100,100,0,0,1,0,0,5,10,10,10,1
                [Events]
                Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                Dialogue: 0,0:00:00.00,0:00:03.00,Default,,0,0,0,,{\fs60\t(1000,1500,\alpha&HFF&\blur2)}VISIBLE
                """.trimIndent()
            val transformDoc = SubtitleParser.parse(transformScript, "ass")
            fun peakAlpha(timeUs: Long): Int {
                val payload =
                    SubtitleRenderPayload(transformDoc, transformDoc.activeCues(timeUs), emptyList(), timeUs, SubtitleSettings(), 640, 360)
                val frame = renderer.renderToBitmap(640, 360, payload) ?: return 0
                return try {
                    val pixels = IntArray(frame.width * frame.height)
                    frame.getPixels(pixels, 0, frame.width, 0, 0, frame.width, frame.height)
                    pixels.maxOf { Color.alpha(it) }
                } finally {
                    frame.recycle()
                }
            }

            assertTrue("动画前应完全显示", peakAlpha(100_000L) > 200)
            assertTrue("动画中点应半透明", peakAlpha(1_250_000L) in 90..160)
            assertEquals("动画结束后应透明", 0, peakAlpha(1_600_000L))
            assertTrue("回到动画前应恢复初始状态", peakAlpha(100_000L) > 200)
        } finally {
            renderer.close()
        }
    }

    /** 渲染两条同时生效且未指定 `\pos` 的底部 `\an2` 对白，验证 `libass` 自动碰撞避让并形成上下分离的两条文字带。 */
    @Test
    fun renderAss_concurrentBottomDialogues_stackWithoutOverlapping() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val renderer = SubtitleOverlayRenderer(context)
        try {
            val script =
                """
                [Script Info]
                ScriptType: v4.00+
                PlayResX: 1280
                PlayResY: 720
                [V4+ Styles]
                Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
                Style: Default,Roboto,52,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,-1,0,0,0,100,100,0,0,1,0,0,2,20,20,30,1
                [Events]
                Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
                Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,{\c&H00FFFFFF&}FIRST LINE
                Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,{\c&H0000FFFF&}SECOND LINE
                """.trimIndent()
            val doc = SubtitleParser.parse(script, "ass")
            val bitmap =
                requireNotNull(
                    renderer.renderToBitmap(
                        width = 1280,
                        height = 720,
                        payload =
                            SubtitleRenderPayload(
                                document = doc,
                                activeCues = doc.activeCues(1_000_000L),
                                bitmapCues = emptyList(),
                                sampleTimeUs = 1_000_000L,
                                settings = SubtitleSettings(),
                                storageWidth = 1280,
                                storageHeight = 720,
                            ),
                    ),
                )
            try {
                val firstBounds = findPixelBounds(bitmap) { r, g, b, a -> a > 120 && r > 180 && g > 180 && b > 180 }
                val secondBounds = findPixelBounds(bitmap) { r, g, b, a -> a > 120 && r > 180 && g > 180 && b < 80 }
                assertTrue("两条并发对白均应渲染：$firstBounds / $secondBounds", !firstBounds.isEmpty && !secondBounds.isEmpty)
                assertTrue(
                    "两条并发底部对白应位于下半屏且互不重叠：$firstBounds / $secondBounds",
                    minOf(firstBounds.top, secondBounds.top) > bitmap.height / 2 && !Rect.intersects(firstBounds, secondBounds),
                )
            } finally {
                bitmap.recycle()
            }
        } finally {
            renderer.close()
        }
    }

    private fun countAlphaAbove(
        bitmap: Bitmap,
        minAlpha: Int,
    ): Int {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.count { Color.alpha(it) > minAlpha }
    }

    private fun findOpaqueBounds(bitmap: Bitmap): Rect = findPixelBounds(bitmap) { _, _, _, a -> a > 40 }

    private fun findPixelBounds(
        bitmap: Bitmap,
        predicate: (r: Int, g: Int, b: Int, a: Int) -> Boolean,
    ): Rect {
        var minX = bitmap.width
        var minY = bitmap.height
        var maxX = -1
        var maxY = -1
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices) {
                val pixel = row[x]
                if (predicate(Color.red(pixel), Color.green(pixel), Color.blue(pixel), Color.alpha(pixel))) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX >= minX && maxY >= minY) Rect(minX, minY, maxX + 1, maxY + 1) else Rect()
    }
}
