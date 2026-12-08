package com.unscientificjszhai.justplayer.player.engine

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.data.lan.FtpProtocolClient
import com.unscientificjszhai.justplayer.data.lan.LanProtocolClient
import com.unscientificjszhai.justplayer.data.lan.SmbProtocolClient
import com.unscientificjszhai.justplayer.data.lan.WebDavProtocolClient
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import java.io.File

/** 根据插桩参数为设备播放测试连接指定共享；未配置协议时从应用私有目录取样片。 */
internal class PlaybackTestEnvironment {
    val args = InstrumentationRegistry.getArguments()
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val protocol = args.getString("lanProtocol")?.let(LanProtocol::valueOf)
    private val config =
        protocol?.let {
            LanServerConfig(
                displayName = "验收",
                protocol = it,
                host = args.getString("lanHost")!!,
                port = args.getString("lanPort")!!.toInt(),
                shareOrBasePath = args.getString("lanRoot") ?: "/",
                anonymousAccess = !args.containsKey("lanUser"),
            )
        }
    private val client: LanProtocolClient? =
        when (protocol) {
            LanProtocol.WEBDAV_HTTP, LanProtocol.WEBDAV_HTTPS -> WebDavProtocolClient()
            LanProtocol.SMB -> SmbProtocolClient()
            LanProtocol.FTP -> FtpProtocolClient()
            null -> null
        }
    private val credentials = args.getString("lanUser")?.let { LanCredentials(it, args.getString("lanPassword")!!) }
    val remote =
        object : LanFileBrowserRepository {
            override suspend fun list(
                serverId: String,
                relativePath: String,
            ) = withContext(Dispatchers.IO) { client!!.list(config!!, credentials, relativePath) }

            override suspend fun open(
                serverId: String,
                file: LanRemoteNode,
            ) = withContext(Dispatchers.IO) {
                client!!.open(config!!, credentials, file)
            }
        }

    /**
     * 解析样片的相对路径，创建带文件大小与修改时间的本地或局域网媒体来源。
     *
     * @param path 相对于本地验收目录或远程共享根目录的样片路径。
     * @return 可直接交给播放引擎的样片来源。
     */
    suspend fun source(path: String): MediaSource =
        if (config == null) {
            val file = File(context.filesDir, "acceptance/$path")
            assertTrue("缺少样片 $path", file.isFile)
            MediaSource.LocalVideo(
                file.path,
                file.name,
                ContentSignature(file.length(), file.lastModified()),
                Uri.fromFile(file).toString(),
                null,
                null,
                null,
            )
        } else {
            val node =
                remote.list(config.serverId, path.substringBeforeLast('/', "")).single { it.relativePath == path }
            MediaSource.LanVideo(
                config.serverId,
                path,
                node.name,
                ContentSignature(node.sizeBytes, node.lastModifiedEpochMs),
            )
        }
}
