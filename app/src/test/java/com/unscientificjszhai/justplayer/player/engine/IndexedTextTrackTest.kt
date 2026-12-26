package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.domain.model.SubtitleTooLarge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Locale

/** 验证 [TextSubtitleFileIndexer] 与 [IndexedTextTrack] 的零全量内存索引、WebVTT 特性支持及零 I/O 实时窗口查询。 */
class IndexedTextTrackTest {
    /** 每个测试独立的临时目录，结束后自动清理。 */
    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * 生成包含 50,000 条对白与 1 条全片常驻字幕的超大 SRT 文件，使用流式磁盘索引加载，
     * 验证主内存 `doc.cues` 保持为空、未预热时 `queryActiveCuesMemoryOnly` 零触盘返回 `cacheMiss = true`、
     * `prewarmWindow` 后即便删除底层文件仍可零 I/O 精确命中窗口与微缓存。
     */
    @Test
    fun largeSrt50000Cues_usesDiskIndexWithoutHeapCuesAndServesPrewarmedWindowZeroIo() {
        val srtFile = tempFolder.newFile("large_50k.srt")
        srtFile.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.append("1\n00:00:00,000 --> 15:00:00,000\n<i>PERSISTENT_SRT</i>\n\n")
            for (i in 1..50_000) {
                val startSec = i
                val endSec = i + 1
                writer.append("${i + 1}\n")
                writer.append("${formatSrtTime(startSec, 100)} --> ${formatSrtTime(endSec, 0)}\n")
                writer.append("{\\an8}LINE_$i\n\n")
            }
        }

        val doc = SubtitleParser.loadExternalDocument(srtFile, "srt", libassAvailable = false)
        assertEquals(SubtitleFormatKind.PLAIN_TEXT, doc.format)
        assertTrue("超大 SRT 不得将 50,000 条对象全部驻留内存 cues", doc.cues.isEmpty())
        assertTrue(doc.hasAnyEvents)
        val track = requireNotNull(doc.indexedTextTrack)
        assertEquals(50_001, track.eventCount)

        // 未预热时实时查询必须零磁盘 I/O 返回 cacheMiss = true。
        val beforePrewarm = doc.activeCuesForRealtimeSurface(25_000_500_000L)
        assertTrue("未预热窗口时实时路径必须标记 cacheMiss", beforePrewarm.cacheMiss)
        assertTrue(beforePrewarm.cues.isEmpty())

        // 后台预热 25,000s 窗口后，直接删除底层磁盘文件以证明后续命中完全零磁盘 I/O。
        assertTrue(track.prewarmWindow(25_000_500L))
        assertFalse(track.needsPrewarm(25_000_500L))
        assertTrue("删除底层文件验证纯内存命中", srtFile.delete())

        val afterPrewarm = doc.activeCuesForRealtimeSurface(25_000_500_000L)
        assertFalse("预热窗口命中时 cacheMiss 必须为假", afterPrewarm.cacheMiss)
        assertEquals(listOf("PERSISTENT_SRT", "LINE_25000"), afterPrewarm.cues.map { it.spans.single().text })

        // 同一活跃集合微缓存二次命中，返回一致结果且零磁盘访问。
        val microCacheHit = doc.activeCuesForRealtimeSurface(25_000_600_000L)
        assertFalse(microCacheHit.cacheMiss)
        assertEquals(listOf("PERSISTENT_SRT", "LINE_25000"), microCacheHit.cues.map { it.spans.single().text })
    }

    /**
     * 解析包含 UTF-8 BOM、`NOTE` 注释、`STYLE`、`REGION`、`MM:SS.mmm` 短时间戳、Cue settings 尾部设置及多行标签的 WebVTT 文件，
     * 验证流式字节索引准确跳过元数据块、解析短/长时间戳并按需清除 HTML 与花括号标签。
     */
    @Test
    fun webVtt_skipsMetadataBlocksAndParsesShortTimestampsCueSettingsAndTags() {
        val vtt =
            """
            WEBVTT - Example Track

            NOTE
            这是一段包含 00:00:01.000 --> 00:00:02.000 伪时间戳的注释块

            STYLE
            ::cue { color: white; }

            REGION
            id:top width:40%

            cue-short
            01:02.500 --> 01:05.250 align:start line:0%
            <b>短时间戳</b> 第一行
            第二行 {\an8}文本

            00:02:10.000 --> 00:02:12.500 position:50%
            <c.yellow>长时间戳内容</c>
            """.trimIndent()
        val file = tempFolder.newFile("sample.vtt")
        file.writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + vtt.toByteArray(Charsets.UTF_8))

        val doc = SubtitleParser.loadExternalDocument(file, "vtt", libassAvailable = false)
        assertTrue(doc.cues.isEmpty())
        val track = assertNotNull(doc.indexedTextTrack).let { requireNotNull(doc.indexedTextTrack) }
        assertEquals("NOTE/STYLE/REGION 均不得被计入有效对白", 2, track.eventCount)

        val shortCues = doc.activeCues(63_000_000L)
        assertEquals(1, shortCues.size)
        assertEquals(62_500_000L, shortCues.single().startUs)
        assertEquals(65_250_000L, shortCues.single().endUs)
        assertEquals("短时间戳 第一行\n第二行 文本", shortCues.single().spans.single().text)

        val longCues = doc.activeCues(131_000_000L)
        assertEquals(1, longCues.size)
        assertEquals("长时间戳内容", longCues.single().spans.single().text)
    }

    /**
     * 向 [TextSubtitleFileIndexer.index] 注入极小确定性堆预算（`4 MiB`）索引 65,000 行 SRT，
     * 验证流式扫描扩容阶段即精准受控抛出 [SubtitleTooLarge] 而绝不触发 `OutOfMemoryError`。
     */
    @Test
    fun index_exceedingInjectedMaxHeapBudget_throwsSubtitleTooLargeWithoutOom() {
        val srtFile = tempFolder.newFile("budget_overflow.srt")
        srtFile.bufferedWriter(Charsets.UTF_8).use { writer ->
            for (i in 0 until 65_000) {
                val startSec = i / 100
                val startMs = (i % 100) * 10
                val endSec = (i + 1) / 100
                val endMs = ((i + 1) % 100) * 10
                writer.append("${i + 1}\n")
                writer.append("${formatSrtTime(startSec, startMs)} --> ${formatSrtTime(endSec, endMs)}\n")
                writer.append("X\n\n")
            }
        }
        assertThrows(SubtitleTooLarge::class.java) {
            TextSubtitleFileIndexer.index(srtFile, maxHeapBytes = 4L * 1024L * 1024L)
        }
    }

    /**
     * 复现 `0..30s` 每 `10ms` 一条的 3,000 条密集 SRT，在第 `10s` 执行一次 `prewarmWindow(10_000L)` 触发 512 条截断，
     * 验证在同一采样时刻 `10,000ms` 及微小停顿区 `needsPrewarm` 恒返回 `false` 打破自激循环，
     * 当播放推进至窗口后段有效预热区 `12,000ms` 时正常恢复为 `true` 并平滑前移预热窗口。
     */
    @Test
    fun denseSrtEvery10ms_prewarmAt10s_stopsAtSameTimestampAndAdvancesSmoothly() {
        val srtFile = tempFolder.newFile("dense_10ms.srt")
        srtFile.bufferedWriter(Charsets.UTF_8).use { writer ->
            for (i in 0 until 3_000) {
                val startTotalMs = i * 10
                val endTotalMs = startTotalMs + 10
                writer.append("${i + 1}\n")
                writer.append(
                    "${formatSrtTime(startTotalMs / 1_000, startTotalMs % 1_000)} --> " +
                        "${formatSrtTime(endTotalMs / 1_000, endTotalMs % 1_000)}\n",
                )
                writer.append("DENSE_$i\n\n")
            }
        }
        val track = TextSubtitleFileIndexer.index(srtFile)
        assertEquals(3_000, track.eventCount)
        assertTrue(track.needsPrewarm(10_000L))

        assertTrue(track.prewarmWindow(10_000L))
        assertFalse("在同一采样时刻 10,000ms 再次检查必须返回 false，杜绝自激循环", track.needsPrewarm(10_000L))
        assertFalse("锚点微前移但未达前向预热阈值时保持 false", track.needsPrewarm(10_100L))

        val lookupAt10s = track.queryActiveCuesMemoryOnly(10_000_000L)
        assertFalse(lookupAt10s.cacheMiss)
        assertEquals("DENSE_1000", lookupAt10s.cues.single().spans.single().text)

        assertTrue("播放推进至截断窗口后段预热区 12,000ms 时应恢复预热", track.needsPrewarm(12_000L))
        assertTrue(track.prewarmWindow(12_000L))
        assertFalse("推进后的新锚点 12,000ms 同样不得自激重试", track.needsPrewarm(12_000L))
    }

    private fun formatSrtTime(
        totalSeconds: Int,
        millis: Int,
    ): String =
        String.format(
            Locale.ROOT,
            "%02d:%02d:%02d,%03d",
            totalSeconds / 3600,
            (totalSeconds / 60) % 60,
            totalSeconds % 60,
            millis,
        )
}
