package com.unscientificjszhai.justplayer.player.engine

import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.data.subtitle.SubtitleEncodingConverter
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassBridge
import com.unscientificjszhai.justplayer.player.ffmpeg.LibassSystemFontConfig
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.util.Locale

/** 在真实 Android JNI `libass` 环境下验证磁盘窗口化 ASS 渲染、共享会话脏区隔离与内封 `[Fonts]` 跨 flush 保活。 */
@RunWith(AndroidJUnit4::class)
class WindowedLibassEngineTest {
    /** 每个测试独立的临时目录，运行结束后自动清理。 */
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 构造超过 2,600 条事件的自定义列序窗口化 ASS 文件，含全片常驻顶部红色矢量横幅与四个不同时间点/位置的锚点色块，
     * 依次执行起播、正向滑窗、大跨度 Seek 与反向回退渲染，像素级验证常驻横幅与当前锚点准确绘制且旧位置零残影。
     */
    @Test
    fun windowedIndexedAss_rendersPersistentBannerAndAnchorsAcrossSlideSeekAndReverse() {
        assumeTrue("需要原生 libass 可用", LibassBridge.isAvailable())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val assFile = createCustomFormatWindowedAssFile()
        val doc = SubtitleParser.loadExternalDocument(assFile, "ass", libassAvailable = true)
        assertNotNull(doc.indexedAssTrack)
        assertTrue(checkNotNull(doc.indexedAssTrack).eventCount > 2_600)

        SubtitleOverlayRenderer(context).use { renderer ->
            // 1. 起播 T=2s：顶部常驻红块 + 绿色锚点
            val rStart = renderer.renderAssReusableFrame(doc, timeMs = 2_000L, frameWidth = 640, frameHeight = 360)
            assertEquals(LibassBridge.RENDER_DRAWN, rStart.status)
            val bmpStart = requireNotNull(rStart.bitmap)
            assertColorNear(bmpStart.getPixel(100, 40), expectRed = true, expectGreen = false, expectBlue = false)
            assertColorNear(bmpStart.getPixel(100, 160), expectRed = false, expectGreen = true, expectBlue = false)
            assertEquals(0, Color.alpha(bmpStart.getPixel(260, 160)))

            // 2. 正向滑窗至 T=25s：顶部常驻红块仍有效 + 蓝色锚点绘制 + 旧绿色锚点零残影
            val rSlide = renderer.renderAssReusableFrame(doc, timeMs = 25_000L, frameWidth = 640, frameHeight = 360)
            assertEquals(LibassBridge.RENDER_DRAWN, rSlide.status)
            val bmpSlide = requireNotNull(rSlide.bitmap)
            assertColorNear(bmpSlide.getPixel(100, 40), expectRed = true, expectGreen = false, expectBlue = false)
            assertColorNear(bmpSlide.getPixel(260, 160), expectRed = false, expectGreen = false, expectBlue = true)
            assertEquals("旧绿色锚点区域必须零残影", 0, Color.alpha(bmpSlide.getPixel(100, 160)))

            // 3. 大跨度正向 Seek 至 T=95s（触发 flushEvents 重装）：常驻红块 100% 保活 + 黄色锚点绘制
            val rSeek = renderer.renderAssReusableFrame(doc, timeMs = 95_000L, frameWidth = 640, frameHeight = 360)
            assertEquals(LibassBridge.RENDER_DRAWN, rSeek.status)
            val bmpSeek = requireNotNull(rSeek.bitmap)
            assertColorNear(bmpSeek.getPixel(100, 40), expectRed = true, expectGreen = false, expectBlue = false)
            assertColorNear(bmpSeek.getPixel(420, 160), expectRed = true, expectGreen = true, expectBlue = false)
            assertEquals("旧蓝色锚点区域必须零残影", 0, Color.alpha(bmpSeek.getPixel(260, 160)))

            // 4. 反向大跨度回退至 T=5s（触发 flushEvents 重装）：常驻红块保活 + 青色锚点绘制
            val rReverse = renderer.renderAssReusableFrame(doc, timeMs = 5_000L, frameWidth = 640, frameHeight = 360)
            assertEquals(LibassBridge.RENDER_DRAWN, rReverse.status)
            val bmpReverse = requireNotNull(rReverse.bitmap)
            assertColorNear(bmpReverse.getPixel(100, 40), expectRed = true, expectGreen = false, expectBlue = false)
            assertColorNear(bmpReverse.getPixel(100, 260), expectRed = false, expectGreen = true, expectBlue = true)
            assertEquals("旧黄色锚点区域必须零残影", 0, Color.alpha(bmpReverse.getPixel(420, 160)))
        }
    }

    /**
     * 在单一 [SubtitleOverlayRenderer] 实例上交替执行实时复用位图渲染、不同尺寸的一次性 `renderToBitmap`（暂停路径）
     * 与空白区间 `RENDER_EMPTY`，像素级验证脏矩形无跨位图污染、无 `RENDER_UNCHANGED` 漏绘且空白过渡后旧区域彻底擦除。
     */
    @Test
    fun sharedSession_alternatesReusableAndFreshBitmapWithoutDirtyRectPollution() {
        assumeTrue("需要原生 libass 可用", LibassBridge.isAvailable())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val script =
            """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 640
            PlayResY: 360
            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Box,sans-serif,36,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:01.00,0:00:03.00,Box,,0,0,0,,{\an7\pos(40,20)\1c&H0000FF&\p1}m 0 0 l 120 0 120 60 0 60
            Dialogue: 0,0:00:07.00,0:00:09.00,Box,,0,0,0,,{\an7\pos(40,260)\1c&H00FF00&\p1}m 0 0 l 120 0 120 60 0 60
            """.trimIndent()
        val file = tempFolder.newFile("dirty_rect.ass").apply { writeText(script) }
        val doc = SubtitleParser.loadExternalDocument(file, "ass", libassAvailable = true)

        SubtitleOverlayRenderer(context).use { renderer ->
            // 1. 实时复用渲染顶部红块
            val first = renderer.renderAssReusableFrame(doc, timeMs = 2_000L, frameWidth = 640, frameHeight = 360)
            assertEquals(LibassBridge.RENDER_DRAWN, first.status)
            assertColorNear(requireNotNull(first.bitmap).getPixel(100, 50), expectRed = true, expectGreen = false, expectBlue = false)

            // 2. 暂停路径：不同尺寸一次性新位图渲染底部绿块
            val pausedBitmap =
                renderer.renderToBitmap(
                    width = 320,
                    height = 180,
                    payload =
                        SubtitleRenderPayload(
                            document = doc,
                            activeCues = emptyList(),
                            bitmapCues = emptyList(),
                            sampleTimeUs = 8_000_000L,
                            settings = SubtitleSettings(),
                            storageWidth = 640,
                            storageHeight = 360,
                        ),
                )
            assertNotNull(pausedBitmap)
            try {
                assertColorNear(requireNotNull(pausedBitmap).getPixel(50, 145), expectRed = false, expectGreen = true, expectBlue = false)
                assertEquals(0, Color.alpha(pausedBitmap.getPixel(50, 25)))
            } finally {
                pausedBitmap?.recycle()
            }

            // 3. 恢复实时复用渲染同一时刻 T=2s：不得误判 RENDER_UNCHANGED，必须重绘顶部红块
            val afterPause =
                renderer.renderAssReusableFrame(
                    doc,
                    timeMs = 2_000L,
                    frameWidth = 640,
                    frameHeight = 360,
                    forceRedraw = false,
                )
            assertEquals(LibassBridge.RENDER_DRAWN, afterPause.status)
            assertColorNear(requireNotNull(afterPause.bitmap).getPixel(100, 50), expectRed = true, expectGreen = false, expectBlue = false)

            // 4. 经过空白段 T=5s（RENDER_EMPTY）后渲染底部绿块 T=8s：顶部旧脏区必须被准确擦除，无红块残影
            val emptyFrame = renderer.renderAssReusableFrame(doc, timeMs = 5_000L, frameWidth = 640, frameHeight = 360)
            assertEquals(LibassBridge.RENDER_EMPTY, emptyFrame.status)

            val bottomFrame = renderer.renderAssReusableFrame(doc, timeMs = 8_000L, frameWidth = 640, frameHeight = 360)
            assertEquals(LibassBridge.RENDER_DRAWN, bottomFrame.status)
            val bmpBottom = requireNotNull(bottomFrame.bitmap)
            assertColorNear(bmpBottom.getPixel(100, 290), expectRed = false, expectGreen = true, expectBlue = false)
            assertEquals("经过 RENDER_EMPTY 后旧顶部红块脏区必须被彻底擦除", 0, Color.alpha(bmpBottom.getPixel(100, 50)))
        }
    }

    /**
     * 将真实系统小型 TTF 字体 UUencode 嵌入超过 2,600 条事件的窗口化 ASS `[Fonts]` 段，
     * 在禁用系统字体目录的隔离会话中以该字体真实族名依次于起播与大跨度 Seek（`flushEvents`）后渲染文本，
     * 验证内封 `[Fonts]` 字体字节还原精确、隔离环境下成功匹配渲染且跨窗口 flush 后持续有效。
     */
    @Test
    fun embeddedScriptFonts_remainEffectiveAcrossWindowFlush() {
        assumeTrue("需要原生 libass 可用", LibassBridge.isAvailable())
        val systemFont = findCompactSystemTtfFont()
        assumeTrue("需要设备上存在小型系统 TTF 字体", systemFont != null)
        val (fontFile, fontFamily) = requireNotNull(systemFont)
        val fontBytes = fontFile.readBytes()

        val assFile = tempFolder.newFile("embedded_font_windowed.ass")
        assFile.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("[Script Info]\nScriptType: v4.00+\nPlayResX: 640\nPlayResY: 360\n")
            writer.append("[Fonts]\nfontname: ${fontFile.name}\n")
            writer.append(assUuencode(fontBytes)).append('\n')
            writer.append(
                "[V4+ Styles]\n" +
                    "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, " +
                    "Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, " +
                    "Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n" +
                    "Style: Custom,$fontFamily,56,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000," +
                    "0,0,0,0,100,100,0,0,1,2,0,5,10,10,10,1\n",
            )
            writer.append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
            writer.append("Dialogue: 1,0:00:01.00,0:00:03.00,Custom,,0,0,0,,FONT TEST A\n")
            for (i in 0 until 2_700) {
                val startMs = 4_000 + i * 30
                writer.append("Dialogue: 0,${formatAssMs(startMs)},${formatAssMs(startMs + 20)},Custom,,0,0,0,,\n")
            }
            writer.append("Dialogue: 1,0:01:35.00,0:01:37.00,Custom,,0,0,0,,FONT TEST B\n")
        }

        val doc = SubtitleParser.loadExternalDocument(assFile, "ass", libassAvailable = true)
        val track = requireNotNull(doc.indexedAssTrack)
        assertTrue(track.hasEmbeddedFonts)
        assertArrayEquals("流式 UUdecode 应字节级还原原始 TTF 字体", fontBytes, track.decodeEmbeddedFonts().single().data)

        // 传入空系统字体配置，确保渲染完全依赖从 [Fonts] 提取的内存字体精确命中 fontFamily。
        val isolatedConfig = LibassSystemFontConfig(fontsDir = null, defaultFontPath = null, defaultFamily = "NonExistentFamily")
        SubtitleOverlayRenderer(context = null, systemFonts = { isolatedConfig }).use { renderer ->
            val beforeFlush = renderer.renderAssReusableFrame(doc, timeMs = 2_000L, frameWidth = 640, frameHeight = 360)
            assertEquals(LibassBridge.RENDER_DRAWN, beforeFlush.status)
            assertTrue("Seek 前内封字体应成功渲染可见字形像素", countOpaquePixels(requireNotNull(beforeFlush.bitmap)) > 100)

            val afterFlush = renderer.renderAssReusableFrame(doc, timeMs = 96_000L, frameWidth = 640, frameHeight = 360)
            assertEquals(LibassBridge.RENDER_DRAWN, afterFlush.status)
            assertTrue("Seek flushEvents 后内封字体必须继续有效渲染可见字形像素", countOpaquePixels(requireNotNull(afterFlush.bitmap)) > 100)
        }
    }

    /**
     * 通过 [ExternalSubtitleStore] 注册两条外挂 ASS 字幕，验证其底层缓存文件自动进入 pin 保护状态，
     * 移除单条轨道与清空存储后对应缓存文件对称释放 pin 引用计数。
     */
    @Test
    fun externalSubtitleStore_pinsActiveCacheFilesAndUnpinsOnRemoveAndClear() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = ExternalSubtitleStore()
        val file1 = tempFolder.newFile("pin_store_1.ass").apply {
            writeText(
                "[Script Info]\nScriptType: v4.00+\n[Events]\n" +
                    "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                    "Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,PIN_TRACK_1\n",
            )
        }
        val file2 = tempFolder.newFile("pin_store_2.ass").apply {
            writeText(
                "[Script Info]\nScriptType: v4.00+\n[Events]\n" +
                    "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                    "Dialogue: 0,0:00:01.00,0:00:03.00,Default,,0,0,0,,PIN_TRACK_2\n",
            )
        }
        try {
            val entry1 = requireNotNull(store.addOrGet(context, Uri.fromFile(file1), Charsets.UTF_8, file1.name))
            val entry2 = requireNotNull(store.addOrGet(context, Uri.fromFile(file2), Charsets.UTF_8, file2.name))
            val cached1 = requireNotNull(entry1.document.indexedAssTrack).file
            val cached2 = requireNotNull(entry2.document.indexedAssTrack).file

            assertTrue("已加载轨道 1 缓存文件必须受 pin 保护", SubtitleEncodingConverter.isCacheFilePinned(cached1))
            assertTrue("已加载轨道 2 缓存文件必须受 pin 保护", SubtitleEncodingConverter.isCacheFilePinned(cached2))

            assertTrue(store.removeById(entry1.id))
            assertFalse("移除轨道 1 后应释放其 pin 引用", SubtitleEncodingConverter.isCacheFilePinned(cached1))
            assertTrue("未移除轨道 2 应继续保持 pin 保护", SubtitleEncodingConverter.isCacheFilePinned(cached2))

            store.clear()
            assertFalse("清空存储后应释放全部 pin 引用", SubtitleEncodingConverter.isCacheFilePinned(cached2))
        } finally {
            store.clear()
        }
    }

    /**
     * 通过 [ExternalSubtitleStore] 注册外挂 `.srt` 文件，验证其通过 `hasAnyEvents` 与磁盘索引 [IndexedTextTrack] 正常挂载、
     * 主内存 `cues` 保持为空、底层缓存文件进入 pin 保护状态且在移除与清空后对称释放。
     */
    @Test
    fun externalSubtitleStore_mountsIndexedSrtWithPinProtectionAndUnpinsOnRemoveAndClear() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = ExternalSubtitleStore()
        val srtFile =
            tempFolder.newFile("pin_store_indexed.srt").apply {
                writeText("1\n00:00:01,000 --> 00:00:03,000\nINDEXED_SRT_LINE\n")
            }
        try {
            val entry = requireNotNull(store.addOrGet(context, Uri.fromFile(srtFile), Charsets.UTF_8, srtFile.name))
            assertTrue("外挂 SRT 应改用磁盘索引，内存 cues 列表为空", entry.document.cues.isEmpty())
            assertTrue(entry.document.hasAnyEvents)
            val textTrack = requireNotNull(entry.document.indexedTextTrack)
            assertEquals(1, textTrack.eventCount)
            assertTrue("已挂载 SRT 缓存文件必须受 pin 保护", SubtitleEncodingConverter.isCacheFilePinned(textTrack.file))

            assertTrue(store.removeById(entry.id))
            assertFalse("移除 SRT 轨道后必须对称释放 pin 引用", SubtitleEncodingConverter.isCacheFilePinned(textTrack.file))
        } finally {
            store.clear()
        }
    }

    /**
     * 在真实 Android 环境下验证 [SubtitleOverlayRenderer.setContainerFonts] 对相等字体列表（含空列表）短路不递增版本号，
     * 并在新容器字体到达后使 `needsAssWindowPrewarm` 自动变真触发重载。
     */
    @Test
    fun setContainerFonts_skipsNoOpBumpAndTriggersPrewarmOnLateFonts() {
        assumeTrue("需要原生 libass 可用", LibassBridge.isAvailable())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val assFile =
            tempFolder.newFile("late_fonts_android.ass").apply {
                writeText(
                    "[Script Info]\nScriptType: v4.00+\n[Events]\n" +
                        "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                        "Dialogue: 0,0:00:00.00,0:00:05.00,Default,,0,0,0,,ANDROID_FONT_TEST\n",
                )
            }
        val doc = SubtitleParser.loadExternalDocument(assFile, "ass", libassAvailable = true)
        val lateFont = EmbeddedFontAttachment("late.ttf", byteArrayOf(1, 2, 3))

        SubtitleOverlayRenderer(context).use { renderer ->
            val v0 = renderer.currentFontsVersion()
            renderer.setContainerFonts(emptyList())
            assertEquals("相同空字体列表不得无谓递增版本号", v0, renderer.currentFontsVersion())

            assertTrue(renderer.prewarmAssWindow(doc, timeMs = 1_000L))
            assertFalse(renderer.needsAssWindowPrewarm(doc, timeMs = 1_000L))

            renderer.setContainerFonts(listOf(lateFont))
            val v1 = renderer.currentFontsVersion()
            assertTrue("新容器字体到达必须递增版本号", v1 > v0)
            assertTrue("容器字体晚到后已预热小脚本必须重新触发预热", renderer.needsAssWindowPrewarm(doc, timeMs = 1_000L))

            renderer.setContainerFonts(listOf(lateFont))
            assertEquals("重复设置相同字体列表不得再次递增版本号", v1, renderer.currentFontsVersion())
        }
    }

    private fun createCustomFormatWindowedAssFile(): File {
        val file = tempFolder.newFile("custom_windowed.ass")
        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("[Script Info]\nScriptType: v4.00+\nPlayResX: 640\nPlayResY: 360\n")
            writer.append(
                "[V4+ Styles]\n" +
                    "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, " +
                    "Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, " +
                    "Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n" +
                    "Style: Vec,sans-serif,36,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1\n",
            )
            // 使用自定义重排且精简的 5 列 Format，验证列映射与 9 字段 Matroska Chunk 规范化。
            writer.append("[Events]\nFormat: End, Start, Style, Layer, Text\n")
            // 0: 全片常驻顶部红块 (40..160, 20..60)
            writer.append("Dialogue: 0:02:00.00,0:00:00.00,Vec,2,{\\an7\\pos(40,20)\\1c&H0000FF&\\p1}m 0 0 l 120 0 120 40 0 40\n")
            // 锚点 1 (T=1..3s)：绿块 (40..160, 140..180)
            writer.append("Dialogue: 0:00:03.00,0:00:01.00,Vec,1,{\\an7\\pos(40,140)\\1c&H00FF00&\\p1}m 0 0 l 120 0 120 40 0 40\n")
            // 锚点 4 (T=4..6s)：青块 (40..160, 240..280)
            writer.append("Dialogue: 0:00:06.00,0:00:04.00,Vec,1,{\\an7\\pos(40,240)\\1c&HFFFF00&\\p1}m 0 0 l 120 0 120 40 0 40\n")
            // 锚点 2 (T=24..26s)：蓝块 (200..320, 140..180)
            writer.append("Dialogue: 0:00:26.00,0:00:24.00,Vec,1,{\\an7\\pos(200,140)\\1c&HFF0000&\\p1}m 0 0 l 120 0 120 40 0 40\n")
            // 锚点 3 (T=94..96s)：黄块 (360..480, 140..180)
            writer.append("Dialogue: 0:01:36.00,0:01:34.00,Vec,1,{\\an7\\pos(360,140)\\1c&H00FFFF&\\p1}m 0 0 l 120 0 120 40 0 40\n")
            // 填充 2,700 条时间线事件以启用磁盘窗口化模式。
            for (i in 0 until 2_700) {
                val startMs = (i * 118_000L / 2_700L).toInt()
                val endMs = startMs + 40
                writer.append("Dialogue: ${formatAssMs(endMs)},${formatAssMs(startMs)},Vec,0,{\\an7\\pos(600,340)\\alpha&HFF&}x\n")
            }
        }
        return file
    }

    private fun findCompactSystemTtfFont(): Pair<File, String>? {
        val dir = File("/system/fonts")
        if (!dir.isDirectory) return null
        val preferred =
            listOf(
                "DroidSansMono.ttf" to "Droid Sans Mono",
                "Roboto-Regular.ttf" to "Roboto",
                "NotoSans-Regular.ttf" to "Noto Sans",
                "CutiveMono.ttf" to "Cutive Mono",
            )
        for ((name, fallbackFamily) in preferred) {
            val candidate = File(dir, name)
            if (candidate.isFile && candidate.length() in 10_000L..2_000_000L) {
                val parsedFamily = readTtfFamilyName(candidate.readBytes()) ?: fallbackFamily
                return candidate to parsedFamily
            }
        }
        return null
    }

    private fun readTtfFamilyName(bytes: ByteArray): String? {
        val nameTableOffset = findTtfNameTableOffset(bytes)
        if (nameTableOffset < 0 || nameTableOffset + 6 > bytes.size) return null
        val count = readU16Be(bytes, nameTableOffset + 2)
        val stringStorage = nameTableOffset + readU16Be(bytes, nameTableOffset + 4)
        var fallbackAscii: String? = null
        for (i in 0 until count) {
            val rec = nameTableOffset + 6 + i * 12
            if (rec + 12 > bytes.size) break
            val platformId = readU16Be(bytes, rec)
            val nameId = readU16Be(bytes, rec + 6)
            val length = readU16Be(bytes, rec + 8)
            val offset = stringStorage + readU16Be(bytes, rec + 10)
            if (nameId != 1 || offset < 0 || offset + length > bytes.size) continue
            if (platformId == 3) {
                return String(bytes, offset, length, Charsets.UTF_16BE).trim().takeIf(String::isNotEmpty)
            } else if (platformId == 1 && fallbackAscii == null) {
                fallbackAscii = String(bytes, offset, length, Charsets.ISO_8859_1).trim().takeIf(String::isNotEmpty)
            }
        }
        return fallbackAscii
    }

    private fun findTtfNameTableOffset(bytes: ByteArray): Int {
        if (bytes.size < 12) return -1
        val numTables = readU16Be(bytes, 4)
        for (i in 0 until numTables) {
            val entry = 12 + i * 16
            if (entry + 16 > bytes.size) break
            val isNameTag =
                bytes[entry] == 'n'.code.toByte() &&
                    bytes[entry + 1] == 'a'.code.toByte() &&
                    bytes[entry + 2] == 'm'.code.toByte() &&
                    bytes[entry + 3] == 'e'.code.toByte()
            if (isNameTag) return readS32Be(bytes, entry + 8)
        }
        return -1
    }

    private fun readU16Be(
        bytes: ByteArray,
        offset: Int,
    ): Int = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun readS32Be(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun countOpaquePixels(bitmap: android.graphics.Bitmap): Int {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return pixels.count { Color.alpha(it) > 128 }
    }

    private fun assertColorNear(
        argb: Int,
        expectRed: Boolean,
        expectGreen: Boolean,
        expectBlue: Boolean,
    ) {
        assertTrue("像素应可见，实际 alpha=${Color.alpha(argb)}", Color.alpha(argb) > 200)
        if (expectRed) assertTrue("期望高红通道，实际=${Color.red(argb)}", Color.red(argb) > 200) else assertTrue(Color.red(argb) < 40)
        if (expectGreen) assertTrue("期望高绿通道，实际=${Color.green(argb)}", Color.green(argb) > 200) else assertTrue(Color.green(argb) < 40)
        if (expectBlue) assertTrue("期望高蓝通道，实际=${Color.blue(argb)}", Color.blue(argb) > 200) else assertTrue(Color.blue(argb) < 40)
    }

    private fun formatAssMs(ms: Int): String {
        val cs = ms / 10
        val sec = cs / 100
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d", sec / 3600, (sec / 60) % 60, sec % 60, cs % 100)
    }

    private fun assUuencode(data: ByteArray): String {
        val out = StringBuilder((data.size * 4) / 3 + data.size / 60 + 16)
        var lineChars = 0
        fun emitChar(c: Char) {
            out.append(c)
            if (++lineChars == 80) {
                out.append('\n')
                lineChars = 0
            }
        }
        var i = 0
        while (i + 3 <= data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = data[i + 1].toInt() and 0xFF
            val b2 = data[i + 2].toInt() and 0xFF
            emitChar(((b0 ushr 2) + 33).toChar())
            emitChar(((((b0 and 0x03) shl 4) or (b1 ushr 4)) + 33).toChar())
            emitChar(((((b1 and 0x0F) shl 2) or (b2 ushr 6)) + 33).toChar())
            emitChar(((b2 and 0x3F) + 33).toChar())
            i += 3
        }
        val rem = data.size - i
        if (rem == 1) {
            val b0 = data[i].toInt() and 0xFF
            emitChar(((b0 ushr 2) + 33).toChar())
            emitChar((((b0 and 0x03) shl 4) + 33).toChar())
        } else if (rem == 2) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = data[i + 1].toInt() and 0xFF
            emitChar(((b0 ushr 2) + 33).toChar())
            emitChar(((((b0 and 0x03) shl 4) or (b1 ushr 4)) + 33).toChar())
            emitChar((((b1 and 0x0F) shl 2) + 33).toChar())
        }
        return out.toString()
    }
}
