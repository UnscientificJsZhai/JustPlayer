package com.unscientificjszhai.justplayer.player.engine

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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

/** 用片尾 moov 的实际音视频检查顺序共享首播、索引识别及续播。 */
class SequentialMp4PlaybackTest {
    /** 总长未知的共享只接受从零读。首播及续播各顺读一次，原生输出确认时间且能区分 SDR 与可选的 HDR10 样片。 */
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

                        override fun openAt(byteOffset: Long) =
                            File(directory, file.name).inputStream().also {
                                assertEquals(0L, byteOffset)
                                opens.incrementAndGet()
                            }
                    }
                }
            val hdrFile = env.args.getString("tailMp4")
            val engine = ExoFfmpegPlayerEngine(env.context, Dispatchers.IO, remote)
            withContext(Dispatchers.Main) {
                engine.use { engine ->
                    engine.setAudioOnly(true)
                    for (name in listOfNotNull("h264_1080p_multi_audio.mp4", hdrFile)) {
                        assertTrue("缺少含片尾索引的大文件 $name", File(directory, name).length() > 1024 * 1024)
                        val source = MediaSource.LanVideo("test", name, name, ContentSignature(-1, 1_000))
                        for (position in listOf(0L, 4_000L)) {
                            opens.set(0)
                            engine.open(source, AppSettings(), position)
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
                            assertEquals(details, name == hdrFile, details.contains("HDR10"))
                            if (name == hdrFile) {
                                assertTrue(details, details.contains("MaxCLL 1000 cd/m²"))
                                assertTrue(details, details.contains("MaxFALL 400 cd/m²"))
                            }
                            assertEquals(1, opens.get())
                        }
                    }
                }
            }
        }

    /** 从实际 HEVC 的传递函数和静态信息区分 HDR10、仅 PQ 和 HLG。 */
    @Test fun colorTransferWithoutStaticMetadataIsNotLabelledHdr10() =
        runBlocking {
            val env = PlaybackTestEnvironment()
            assumeTrue(env.args.containsKey("colorMatrix"))
            val cases =
                listOf(
                    "local/4k_hdr10_tail.mp4" to "HDR10",
                    "local/hdr_pq_only.mp4" to "PQ / ST 2084",
                    "local/hdr_hlg.mp4" to "HLG",
                )
            for ((path, transfer) in cases) {
                PlaybackInput().use { input ->
                    input.prepare(env.context, env.source(path), env.remote, false) {}
                    val description = input.colorDescription.orEmpty()
                    assertTrue("$path：$description", description.contains(transfer))
                    assertEquals(description, transfer == "HDR10", description.contains("HDR10"))
                    assertEquals(description, transfer == "HDR10", description.contains("MaxCLL"))
                }
            }
        }
}
