package com.unscientificjszhai.justplayer.player.engine

import com.unscientificjszhai.justplayer.RequiresVideoPlayback
import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/** 用片尾 moov 的实际音视频检查顺序共享首播、索引识别及续播。 */
@RequiresVideoPlayback
class SequentialMp4PlaybackTest {
    /**
     * 总长未知的共享仅允许从零偏移读取。验证默认 SDR 样片（以及通过 `tailMp4` 参数可选传入的 HDR10 片尾索引样片）
     * 在首播与 4 秒续播时均仅顺序打开一次，原生输出确认时间且准确区分 HDR10 与静态元数据。
     */
    @Test fun trailingIndexPlaysFromUnknownLengthStreamAndRestoresSavedPosition() =
        runBlocking {
            val env = PlaybackTestEnvironment()
            assumeTrue(env.args.containsKey("matrix") && !env.args.containsKey("lanProtocol"))
            val directory = File(env.context.filesDir, "acceptance/local")
            val opens = AtomicInteger()
            val remote =
                object : LanFileBrowserRepository by env.remote {
                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ) = object : RandomAccessRemoteStream {
                        override val totalLengthBytes = -1L
                        override val isExactSeekSupported = false

                        override fun openAt(byteOffset: Long): InputStream {
                            check(byteOffset == 0L) { "顺序流不允许非零偏移读取: $byteOffset" }
                            opens.incrementAndGet()
                            return File(directory, file.name).inputStream()
                        }
                    }
                }
            val hdrFile = env.args.getString("tailMp4")?.takeIf { it.isNotBlank() }
            val engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, remote)
            try {
                withContext(Dispatchers.Main) {
                    engine.setAudioOnly(true)
                    for (name in listOfNotNull("h264_1080p_multi_audio.mp4", hdrFile)) {
                        assertTrue("缺少含片尾索引的大文件 $name", File(directory, name).length() > 1024 * 1024)
                        val source = MediaSource.LanVideo("test", name, name, ContentSignature(-1, 1_000))
                        for (position in listOf(0L, 4_000L)) {
                            opens.set(0)
                            engine.openForTest(source, AppSettings(), position)
                            val state =
                                withTimeout(20_000.milliseconds) {
                                    engine.state.first { it.confirmedPositionMs != null || it.status == PlaybackStatus.ERROR }
                                }
                            assertTrue(
                                "$name 起播或恢复失败：$state",
                                (state.confirmedPositionMs ?: -1) in (position - 250).coerceAtLeast(0)..position + 2_500,
                            )
                            assertFalse(state.seekable)
                            val details = engine.mediaInfo()
                            if (hdrFile != null && name == hdrFile) {
                                assertTrue(details, details.contains("HDR10"))
                                assertTrue(details, details.contains("MaxCLL 1000 cd/m²"))
                                assertTrue(details, details.contains("MaxFALL 400 cd/m²"))
                            } else {
                                assertFalse(details, details.contains("HDR10"))
                            }
                            assertEquals(1, opens.get())
                        }
                    }
                }
            } finally {
                engine.closeForTest()
            }
        }
}
