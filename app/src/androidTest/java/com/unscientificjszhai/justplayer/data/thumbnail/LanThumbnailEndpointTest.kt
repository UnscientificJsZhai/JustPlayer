package com.unscientificjszhai.justplayer.data.thumbnail

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.RequiresLanEndpoint
import com.unscientificjszhai.justplayer.data.lan.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.data.lan.testWebDavClient
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** 使用真实 WebDAV 视频检查远程缩略图生成和磁盘缓存复用。 */
@RequiresLanEndpoint
class LanThumbnailEndpointTest {
    /** 从指定 WebDAV 端点为三段样片生成有效位图，再创建加载器重读各图，确认磁盘命中时不会再次打开远程媒体。 */
    @Test
    fun configuredWebDavVideo_returnsPixelsAndReopensFromDiskWithoutNetwork() =
        runBlocking {
            val args = InstrumentationRegistry.getArguments()
            assumeNotNull(args.getString("thumbnailHost"))
            val context = ApplicationProvider.getApplicationContext<Context>()
            val config =
                LanServerConfig(
                    displayName = "缩略图验收",
                    protocol = LanProtocol.WEBDAV_HTTP,
                    host = args.getString("thumbnailHost")!!,
                    port = args.getString("thumbnailPort")!!.toInt(),
                    shareOrBasePath = "/",
                )
            val credentials = LanCredentials(args.getString("thumbnailUser")!!, args.getString("thumbnailPassword")!!)
            val client = testWebDavClient()
            val calls = AtomicInteger()
            val browser =
                object : LanFileBrowserRepository {
                    override suspend fun list(
                        serverId: String,
                        relativePath: String,
                    ): List<LanRemoteNode> = withContext(Dispatchers.IO) { client.list(config, credentials, relativePath) }

                    override suspend fun open(
                        serverId: String,
                        file: LanRemoteNode,
                    ): RandomAccessRemoteStream {
                        calls.incrementAndGet()
                        return client.open(config, credentials, file)
                    }
                }
            val videos = browser.list(config.serverId, "local")
            val samples = listOf("frame_step_short_15frames.mp4", "frame_step_cfr_gop30.mp4", "h264_1080p_multi_audio.mp4")
            samples.forEach { name ->
                val file = videos.single { it.name == name }

                fun newLoader() = LanVideoThumbnailLoader(context, browser, LanViewportPriorityQueue(), Dispatchers.IO)
                val bitmap = newLoader().load(config.serverId, file)
                assertNotNull(name, bitmap)
                assertTrue(bitmap!!.width > 0 && bitmap.height > 0)
                val before = calls.get()
                val fromDisk = newLoader().load(config.serverId, file)
                assertNotNull(fromDisk)
                assertEquals(before, calls.get())
            }
        }
}
