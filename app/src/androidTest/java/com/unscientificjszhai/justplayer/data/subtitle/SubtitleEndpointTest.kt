package com.unscientificjszhai.justplayer.data.subtitle

import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.RequiresLanEndpoint
import com.unscientificjszhai.justplayer.data.lan.FtpProtocolClient
import com.unscientificjszhai.justplayer.data.lan.LanClientRegistry
import com.unscientificjszhai.justplayer.data.lan.SmbProtocolClient
import com.unscientificjszhai.justplayer.data.lan.testWebDavClient
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.charset.CharacterCodingException

/** 通过插桩参数指定实际共享，验证同目录外挂字幕的匹配、加载和格式校验。使用 subtitleMatrix=true 启用，连接参数与 LanEndpointTest 相同。 */
@RequiresLanEndpoint
class SubtitleEndpointTest {
    /** 按不同语言扫描共享样片的字幕，检查无关文件仅供手选，带 UTF-32 标记的损坏字幕解码失败后仍能正确读取 SRT、ASS、WebVTT 和 GB18030 文本。 */
    @Test fun configuredShare_matchesLoadsAndRejectsMalformedSubtitles() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("subtitleMatrix") == "true")
        val protocol = LanProtocol.valueOf(checkNotNull(args.getString("lanProtocol")))
        val user = args.getString("lanUser")
        val server =
            LanServerConfig(
                displayName = "字幕验收",
                protocol = protocol,
                host = checkNotNull(args.getString("lanHost")),
                port = checkNotNull(args.getString("lanPort")).toInt(),
                shareOrBasePath = args.getString("lanRoot") ?: "/",
                anonymousAccess = user == null,
            )
        val credentials = user?.let { LanCredentials(it, checkNotNull(args.getString("lanPassword"))) }
        val client = LanClientRegistry(SmbProtocolClient(), FtpProtocolClient(), testWebDavClient())[protocol]
        val remote =
            object : LanFileBrowserRepository {
                override suspend fun list(
                    serverId: String,
                    relativePath: String,
                ) = client.list(server, credentials, relativePath)

                override suspend fun open(
                    serverId: String,
                    file: LanRemoteNode,
                ) = client.open(server, credentials, file)
            }
        val loader = SubtitleLoader(InstrumentationRegistry.getInstrumentation().targetContext, remote, Dispatchers.IO)
        runBlocking(Dispatchers.IO) {
            val film = remote.list(server.serverId, "subtitles").single { it.name == "影片.mkv" }
            val source =
                MediaSource.LanVideo(
                    server.serverId,
                    film.relativePath,
                    film.name,
                    ContentSignature(film.sizeBytes, film.lastModifiedEpochMs),
                )
            val chinese = loader.scan(source, "zh-Hans")
            val matching = chinese.matches.associateBy { it.displayName }
            assertEquals(setOf("影片.srt", "影片.zh-Hans.ass", "影片.en.vtt", "影片.zh-CN.srt"), matching.keys)
            assertTrue(chinese.matches.first().displayName in setOf("影片.zh-Hans.ass", "影片.zh-CN.srt"))
            assertEquals(
                "影片.srt",
                loader
                    .scan(source, "fr")
                    .matches
                    .first()
                    .displayName,
            )
            assertEquals(
                "影片.en.vtt",
                loader
                    .scan(source, "en")
                    .matches
                    .first()
                    .displayName,
            )
            assertTrue(chinese.all.any { it.displayName == "其他视频.srt" })

            val malformed = chinese.all.single { it.displayName == "损坏字幕.ass" }
            try {
                loader.load(malformed.key, malformed.displayName, "UTF-8")
                fail("损坏字幕应被拒绝")
            } catch (_: CharacterCodingException) {
                // 同一共享中的其他字幕仍要能够正常读取。
            }
            val expectedText =
                mapOf(
                    "影片.srt" to "默认无后缀同名字幕",
                    "影片.zh-Hans.ass" to "简体中文首选外挂字幕",
                    "影片.en.vtt" to "English External Subtitle",
                    "影片.zh-CN.srt" to "GB18030 中文编码字幕正常显示测试",
                )
            for ((name, content) in expectedText) {
                val subtitle = matching.getValue(name)
                val loaded = loader.load(subtitle.key, name, "UTF-8")
                assertEquals(name, loaded.displayName)
                assertTrue("字幕内容与编码 $name", content in loaded.file.readText(Charsets.UTF_8))
            }
        }
    }
}
