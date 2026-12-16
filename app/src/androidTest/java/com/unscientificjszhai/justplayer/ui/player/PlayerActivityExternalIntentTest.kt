package com.unscientificjszhai.justplayer.ui.player

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** 验证 [PlayerActivity.createIntent] 与 [PlayerActivity.extractRequest] 对应用内路由与外部 URI 意图的解析规则。 */
@RunWith(AndroidJUnit4::class)
class PlayerActivityExternalIntentTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    /** 使用应用内路由构造的显式意图应完整解析媒体键与播放列表队列标识，且外部 URI 为空。 */
    @Test
    fun extractRequest_inAppRouteIntent_parsesMediaKeyAndQueueIds() {
        val routeIntent = PlayerActivity.createIntent(context, PlayerRoute("local://primary/Movies/a.mp4", 3L, 8L))

        val request = PlayerActivity.extractRequest(routeIntent)

        assertNotNull(request)
        assertEquals("local://primary/Movies/a.mp4", request?.mediaKey)
        assertEquals(3L, request?.playlistId)
        assertEquals(8L, request?.playlistItemId)
        assertNull(request?.externalUri)
    }

    /** 携带 `content://` 数据 URI 的 `ACTION_VIEW` 意图应提取出对应的媒体键与外部 URI。 */
    @Test
    fun extractRequest_actionViewDataContentUri_parsesExternalUri() {
        val contentUri = "content://com.example.provider/video.mp4".toUri()
        val viewIntent = Intent(Intent.ACTION_VIEW, contentUri)

        val request = PlayerActivity.extractRequest(viewIntent)

        assertEquals(contentUri.toString(), request?.mediaKey)
        assertEquals(contentUri, request?.externalUri)
    }

    /** 仅通过 `ClipData` 传入 `content://` URI 的 `ACTION_VIEW` 意图应提取出首项外部 URI。 */
    @Test
    fun extractRequest_actionViewClipDataContentUri_parsesExternalUri() {
        val clipUri = "content://com.example.provider/clip.mp4".toUri()
        val clipIntent = Intent(Intent.ACTION_VIEW).apply { clipData = ClipData.newRawUri("video", clipUri) }

        val request = PlayerActivity.extractRequest(clipIntent)

        assertEquals(clipUri.toString(), request?.mediaKey)
        assertEquals(clipUri, request?.externalUri)
    }

    /** 不支持的 `https://` 协议 `ACTION_VIEW` 意图应被拒绝并返回空值。 */
    @Test
    fun extractRequest_httpsUriIntent_returnsNull() {
        val httpIntent = Intent(Intent.ACTION_VIEW, "https://example.com/video.mp4".toUri())

        assertNull(PlayerActivity.extractRequest(httpIntent))
    }

    /** 未携带媒体键和 URI 的空白播放器启动意图应返回空值。 */
    @Test
    fun extractRequest_emptyActionIntent_returnsNull() {
        val emptyIntent = Intent(context, PlayerActivity::class.java)

        assertNull(PlayerActivity.extractRequest(emptyIntent))
    }
}
