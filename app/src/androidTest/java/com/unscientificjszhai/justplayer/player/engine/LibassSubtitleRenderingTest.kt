package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
                val bands = findHorizontalInkBands(bitmap)
                assertTrue("双语字幕应渲染出上下两个分离的文字像素带，实际检测到 ${bands.size} 个：$bands", bands.size >= 2)
                val primaryBand = bands.first()
                val secondaryBand = bands.last()
                val primaryHeight = primaryBand.height()
                val secondaryHeight = secondaryBand.height()
                assertTrue(
                    "主行高度($primaryHeight)应显著大于副行高度($secondaryHeight)",
                    primaryHeight > secondaryHeight * 1.8f,
                )
                val yellowPixels = countPixelsInRect(bitmap, secondaryBand) { r, g, b, a -> a > 120 && r > 180 && g > 180 && b < 80 }
                val whitePixels = countPixelsInRect(bitmap, primaryBand) { r, g, b, a -> a > 120 && r > 180 && g > 180 && b > 180 }
                assertTrue("主行应为白色像素，实际 $whitePixels", whitePixels > 200)
                assertTrue("副行通过 \\rEng 切换后应为黄色像素，实际 $yellowPixels", yellowPixels > 80)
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
        val context = InstrumentationRegistry.getInstrumentation().targetContext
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
        assertNotNull("Android 系统应提供等宽字体用于验证", monoFont)
        assertNotNull("Android 系统应提供无衬线字体用于验证", sansFont)

        val renderer = SubtitleOverlayRenderer(context)
        try {
            renderer.setContainerFonts(
                listOf(
                    EmbeddedFontAttachment(name = monoFont!!.name, data = monoFont.readBytes()),
                    EmbeddedFontAttachment(name = sansFont!!.name, data = sansFont.readBytes()),
                ),
            )
            val monoFamily = if (monoFont.name.contains("Cutive", ignoreCase = true)) "Cutive Mono" else "Droid Sans Mono"

            fun renderWidthForFont(fontName: String): Int {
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
                    Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,iiiiiiiiiiiiii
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

            val sansWidth = renderWidthForFont("Roboto")
            val monoWidth = renderWidthForFont(monoFamily)
            assertTrue(
                "等宽字体 '$monoFamily' 渲染窄字符 'i' 串的宽度($monoWidth)应明显大于比例字体 Roboto($sansWidth)",
                monoWidth > sansWidth * 1.4f,
            )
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
                    val opaqueAtZero = countPixelsInRect(atStart, Rect(0, 0, 640, 360)) { _, _, _, a -> a > 20 }
                    assertTrue("fad(500,0) 在 t=0ms 时应透明，实际不透明像素 $opaqueAtZero", opaqueAtZero == 0)
                } finally {
                    atStart.recycle()
                }
            } else {
                assertNull(atStart)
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
                val opaqueAt700 = countPixelsInRect(atFull, Rect(0, 0, 640, 360)) { _, _, _, a -> a > 200 }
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
            val beforeTransform =
                requireNotNull(
                    renderer.renderToBitmap(
                        width = 640,
                        height = 360,
                        payload =
                            SubtitleRenderPayload(
                                transformDoc,
                                transformDoc.activeCues(100_000L),
                                emptyList(),
                                100_000L,
                                SubtitleSettings(),
                                640,
                                360,
                            ),
                    ),
                )
            try {
                val opaqueCount = countPixelsInRect(beforeTransform, Rect(0, 0, 640, 360)) { _, _, _, a -> a > 200 }
                assertTrue("\\t 终态 \\alpha&HFF& 不应污染 t=100ms 初始显示，实际不透明像素 $opaqueCount", opaqueCount > 200)
            } finally {
                beforeTransform.recycle()
            }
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
                Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,FIRST LINE
                Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,SECOND LINE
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
                val bands = findHorizontalInkBands(bitmap)
                assertTrue("两条并发底部对白应上下堆叠为 2 条分离像素带，实际检测到 ${bands.size} 条：$bands", bands.size >= 2)
                assertTrue(
                    "上下两条对白之间应存在垂直间距，实际 bands=$bands",
                    bands.last().top > bands.first().bottom,
                )
            } finally {
                bitmap.recycle()
            }
        } finally {
            renderer.close()
        }
    }

    private fun findOpaqueBounds(bitmap: Bitmap): Rect {
        var minX = bitmap.width
        var minY = bitmap.height
        var maxX = -1
        var maxY = -1
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices) {
                if (Color.alpha(row[x]) > 40) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX >= minX && maxY >= minY) Rect(minX, minY, maxX + 1, maxY + 1) else Rect()
    }

    private fun findHorizontalInkBands(bitmap: Bitmap): List<Rect> {
        val row = IntArray(bitmap.width)
        val bands = mutableListOf<Rect>()
        var inBand = false
        var bandTop = 0
        var bandMinX = bitmap.width
        var bandMaxX = -1
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            var rowMinX = bitmap.width
            var rowMaxX = -1
            for (x in row.indices) {
                if (Color.alpha(row[x]) > 40) {
                    if (x < rowMinX) rowMinX = x
                    if (x > rowMaxX) rowMaxX = x
                }
            }
            if (rowMaxX >= rowMinX) {
                if (!inBand) {
                    inBand = true
                    bandTop = y
                    bandMinX = rowMinX
                    bandMaxX = rowMaxX
                } else {
                    bandMinX = minOf(bandMinX, rowMinX)
                    bandMaxX = maxOf(bandMaxX, rowMaxX)
                }
            } else if (inBand) {
                bands += Rect(bandMinX, bandTop, bandMaxX + 1, y)
                inBand = false
            }
        }
        if (inBand) {
            bands += Rect(bandMinX, bandTop, bandMaxX + 1, bitmap.height)
        }
        return bands
    }

    private fun countPixelsInRect(
        bitmap: Bitmap,
        rect: Rect,
        predicate: (r: Int, g: Int, b: Int, a: Int) -> Boolean,
    ): Int {
        var count = 0
        val left = rect.left.coerceIn(0, bitmap.width)
        val right = rect.right.coerceIn(left, bitmap.width)
        val top = rect.top.coerceIn(0, bitmap.height)
        val bottom = rect.bottom.coerceIn(top, bitmap.height)
        val width = right - left
        if (width <= 0 || bottom <= top) return 0
        val row = IntArray(width)
        for (y in top until bottom) {
            bitmap.getPixels(row, 0, width, left, y, width, 1)
            for (pixel in row) {
                if (predicate(Color.red(pixel), Color.green(pixel), Color.blue(pixel), Color.alpha(pixel))) {
                    count++
                }
            }
        }
        return count
    }
}
