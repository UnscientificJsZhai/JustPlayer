package com.unscientificjszhai.justplayer.player.engine

import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.data.lan.FtpProtocolClient
import com.unscientificjszhai.justplayer.data.lan.LanProtocolClient
import com.unscientificjszhai.justplayer.data.lan.SmbProtocolClient
import com.unscientificjszhai.justplayer.data.lan.testWebDavClient
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanCredentials
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * 跳过首页的首次权限申请，防止系统弹窗夺走视频窗口焦点。
 *
 * @return 保持亮屏的空白播放宿主，由调用方在测试结束时关闭。
 */
internal fun PlaybackTestEnvironment.launchHost(): ActivityScenario<PlayerActivity> {
    val intent = Intent(context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_HOST_ONLY, true)
    return ActivityScenario.launch<PlayerActivity>(intent).onActivity {
        it.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}

/** 在当前发布线程直接收集无挂起的状态变化，避免主线程消息队列合并连续的定位状态。 */
internal val immediateCollector = Executor { it.run() }.asCoroutineDispatcher()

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
            LanProtocol.WEBDAV_HTTP, LanProtocol.WEBDAV_HTTPS -> testWebDavClient()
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
                withTimeout(30.seconds) {
                    remote.list(config.serverId, path.substringBeforeLast('/', "")).single { it.relativePath == path }
                }
            MediaSource.LanVideo(
                config.serverId,
                path,
                node.name,
                ContentSignature(node.sizeBytes, node.lastModifiedEpochMs),
            )
        }
}

/**
 * 限制媒体准备阶段的耗时。真实协议客户端还分别设置了连接和读取超时。
 *
 * @param source 测试样片。
 * @param settings 本轮播放设置。
 * @param positionMs 起播位置，单位为毫秒。
 * @param startPaused 是否暂停起播。
 */
internal suspend fun ExoFfmpegPlayerEngine.openForTest(
    source: MediaSource,
    settings: AppSettings,
    positionMs: Long = 0L,
    startPaused: Boolean = false,
) {
    withTimeout(30.seconds) { open(source, settings, positionMs, startPaused) }
}

/** 从插桩线程发起主线程释放，独立限制等待时间，传播释放错误。 */
internal fun ExoFfmpegPlayerEngine.closeForTest() {
    check(Looper.myLooper() != Looper.getMainLooper())
    val released = FutureTask { close() }
    check(Handler(Looper.getMainLooper()).post(released))
    released.get(10, TimeUnit.SECONDS)
}

/**
 * 仅等待视频与可选叠加字幕视口生效，不提前等待目标帧，以保留起播期间首次步进的测试场景。
 *
 * @param overlay 可选的字幕叠加视图；传入时一并等待其 Surface 创建与布局尺寸就绪。
 */
internal suspend fun SurfaceView.awaitViewport(overlay: SurfaceView? = null) {
    withTimeout(5.seconds) {
        withContext(Dispatchers.Main.immediate) {
            while (!isViewportReady() || (overlay != null && !overlay.isViewportReady())) {
                delay(16.milliseconds)
            }
        }
    }
}

private fun SurfaceView.isViewportReady(): Boolean =
    hasWindowFocus() && isShown && holder.surface.isValid && minOf(width, height) > 0
