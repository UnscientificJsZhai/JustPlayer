package com.unscientificjszhai.justplayer.ui.player

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.PlayerActivity
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.player.engine.TestMediaAssets
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** 验证独立 [PlayerActivity] 对外部意图提取、`content://` 起播以及播放器内跳转设置后返回保持状态的完整行为。 */
@RunWith(AndroidJUnit4::class)
class PlayerActivityExternalIntentTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    /** 验证文件与内容协议的隐式 `ACTION_VIEW` 视频意图可由系统解析至独立的 [PlayerActivity]。 */
    @Test
    fun viewIntentFilter_resolvesToPlayerActivityForContentAndFileVideoUris() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.packageManager
        val cases =
            listOf(
                "content://com.example.files/movies/sample.mp4" to "video/mp4",
                "file:///sdcard/Movies/sample.mkv" to "video/x-matroska",
                "content://com.example.files/movies/clip.webm" to "video/webm",
            )
        for ((rawUri, mimeType) in cases) {
            val intent =
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(rawUri.toUri(), mimeType)
                    .setPackage(context.packageName)
            val resolved =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    manager.queryIntentActivities(
                        intent,
                        PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    manager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                }
            assertTrue(
                "未解析到 PlayerActivity: $rawUri ($mimeType)",
                resolved.any { it.activityInfo.name == PlayerActivity::class.java.name },
            )
        }
    }

    /** 验证请求提取器能解析应用内路由、外部内容 URI，并拒绝缺少或不支持协议的意图。 */
    @Test
    fun extractRequest_parsesRouteAndExternalUrisWhileRejectingUnsupportedIntents() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val routeIntent = PlayerActivity.createIntent(context, PlayerRoute("local://primary/Movies/a.mp4", 3L, 8L))
        val routeRequest = PlayerActivity.extractRequest(routeIntent)
        assertNotNull(routeRequest)
        assertEquals("local://primary/Movies/a.mp4", routeRequest?.mediaKey)
        assertEquals(3L, routeRequest?.playlistId)
        assertEquals(8L, routeRequest?.playlistItemId)
        assertNull(routeRequest?.externalUri)

        val clipUri = Uri.parse("content://com.example.provider/clip.mp4")
        val clipIntent =
            Intent(Intent.ACTION_VIEW).apply {
                clipData = ClipData.newRawUri("video", clipUri)
            }
        val clipRequest = PlayerActivity.extractRequest(clipIntent)
        assertEquals(clipUri.toString(), clipRequest?.mediaKey)
        assertEquals(clipUri, clipRequest?.externalUri)

        val httpIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/video.mp4"))
        assertNull(PlayerActivity.extractRequest(httpIntent))
        assertNull(PlayerActivity.extractRequest(Intent(context, PlayerActivity::class.java)))
    }

    /** 通过系统媒体库生成 `content://` URI 唤起独立播放窗口，验证真实内容提供方打开、起播及退出销毁。 */
    @Test
    fun externalContentViewIntent_opensMediaStoreVideoAndPlaysThenFinishesOnBack() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = context.contentResolver
        val sample = TestMediaAssets.copyTo(TestMediaAssets.CYAN_CFR30_12S, context.cacheDir, "content-${UUID.randomUUID()}.mp4")
        val displayName = "external-content-intent.mp4"
        val values =
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        val contentUri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values))
        try {
            resolver.openOutputStream(contentUri)?.use { out ->
                sample.inputStream().use { input -> input.copyTo(out) }
            }
            val publish = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(contentUri, publish, null, null)

            val intent =
                Intent(Intent.ACTION_VIEW)
                    .setClass(context, PlayerActivity::class.java)
                    .setDataAndType(contentUri, "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ActivityScenario.launch<PlayerActivity>(intent).use { scenario ->
                compose.waitUntil(timeoutMillis = 15_000) {
                    compose.onAllNodes(hasText(displayName)).fetchSemanticsNodes().isNotEmpty()
                }
                compose.waitUntil(timeoutMillis = 15_000) {
                    compose
                        .onAllNodes(hasContentDescription(context.getString(R.string.pause_video)))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                scenario.onActivity { activity -> activity.onBackPressedDispatcher.onBackPressed() }
                compose.waitUntil(timeoutMillis = 8_000) {
                    scenario.state == Lifecycle.State.DESTROYED
                }
            }
        } finally {
            resolver.delete(contentUri, null, null)
            sample.delete()
        }
    }

    /** 从外部视频的更多菜单进入设置，验证两种返回方式都保留原视频、进度和进入前的播放状态。 */
    @Test
    fun playbackSettings_returnsToSameVideoWithPreviousPlaybackState() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sample = TestMediaAssets.copyTo(TestMediaAssets.CYAN_CFR30_12S, context.cacheDir, "settings-${UUID.randomUUID()}.mp4")
        val intent =
            Intent(Intent.ACTION_VIEW)
                .setClass(context, PlayerActivity::class.java)
                .setDataAndType(Uri.fromFile(sample), "video/mp4")
        val settings = context.getString(R.string.settings)
        val appearance = context.getString(R.string.appearance)
        val play = context.getString(R.string.play_video)
        val pause = context.getString(R.string.pause_video)
        val progress = compose.onNodeWithContentDescription(context.getString(R.string.video_progress))

        fun openSettings() {
            compose.onNodeWithContentDescription(context.getString(R.string.more_player)).performClick()
            compose.onNodeWithText(settings).performScrollTo().performClick()
            compose.waitUntil(timeoutMillis = 8_000) { compose.onAllNodes(hasText(appearance)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(settings).assertIsDisplayed()
        }

        fun isPlaying() = compose.onAllNodes(hasContentDescription(pause)).fetchSemanticsNodes().isNotEmpty()

        fun position() = progress.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current

        try {
            ActivityScenario.launch<PlayerActivity>(intent).use { scenario ->
                compose.waitUntil(timeoutMillis = 15_000, condition = ::isPlaying)
                compose.waitUntil(timeoutMillis = 4_000) { position() > .1f }
                val initialPosition = position()
                openSettings()
                compose.onNodeWithText(context.getString(R.string.licenses)).performScrollTo().performClick()
                compose.onNodeWithText(settings).assertDoesNotExist()
                pressBack()
                compose.onNodeWithText(settings).assertIsDisplayed()
                compose.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
                compose.waitUntil(timeoutMillis = 8_000) { scenario.state == Lifecycle.State.RESUMED && isPlaying() }
                compose.onNodeWithText(sample.name).assertIsDisplayed()
                assertTrue(position() >= initialPosition)

                compose.onNodeWithContentDescription(pause).performClick()
                compose.onNodeWithContentDescription(play).assertIsDisplayed()
                val pausedPosition = position()
                openSettings()
                pressBack()
                compose.waitUntil(timeoutMillis = 8_000) { scenario.state == Lifecycle.State.RESUMED }
                compose.onNodeWithText(sample.name).assertIsDisplayed()
                compose.onNodeWithContentDescription(play).assertIsDisplayed()
                assertEquals(pausedPosition, position(), .01f)
            }
        } finally {
            sample.delete()
        }
    }
}
