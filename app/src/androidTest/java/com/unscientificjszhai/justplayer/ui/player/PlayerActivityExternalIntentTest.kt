package com.unscientificjszhai.justplayer.ui.player

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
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
import com.unscientificjszhai.justplayer.player.engine.copyFixtureSample
import com.unscientificjszhai.justplayer.ui.navigation.PlayerRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer

/** 验证独立播放窗口的外部视频 URI 解析、清单 Intent 过滤以及返回销毁生命周期。 */
@RunWith(AndroidJUnit4::class)
class PlayerActivityExternalIntentTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    /** 验证文件与内容协议的 `ACTION_VIEW` 视频意图可由系统解析至独立的 [PlayerActivity]。 */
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
                    manager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    manager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                }
            assertTrue(
                "未匹配到 PlayerActivity：$rawUri ($mimeType)",
                resolved.any { it.activityInfo.name == PlayerActivity::class.java.name },
            )
        }
    }

    /** 验证请求提取器能解析应用内路由、外部文件与内容 URI，并拒绝缺少或不支持协议的意图。 */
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

    /** 使用外部 `file://` URI 唤起独立播放窗口，确认显示文件名并正常起播，点击返回后销毁播放窗口。 */
    @Test
    fun externalFileViewIntent_opensAndPlaysVideoThenFinishesOnBack() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sample = createTestMp4(context.cacheDir, "external-file-intent.mp4")
        val intent =
            Intent(Intent.ACTION_VIEW)
                .setClass(context, PlayerActivity::class.java)
                .setDataAndType(Uri.fromFile(sample), "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            ActivityScenario.launch<PlayerActivity>(intent).use { scenario ->
                compose.waitUntil(timeoutMillis = 15_000) {
                    compose.onAllNodes(hasText(sample.name)).fetchSemanticsNodes().isNotEmpty()
                }
                compose.waitUntil(timeoutMillis = 15_000) {
                    compose
                        .onAllNodes(hasContentDescription(context.getString(R.string.pause_video)))
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
                compose.onNodeWithText(sample.name).assertIsDisplayed()
                compose.onNodeWithContentDescription(context.getString(R.string.back)).performClick()
                compose.waitUntil(timeoutMillis = 8_000) {
                    scenario.state == Lifecycle.State.DESTROYED
                }
            }
        } finally {
            sample.delete()
        }
    }

    /** 通过系统媒体库生成 `content://` URI 唤起独立播放窗口，验证真实内容提供方打开、起播及退出销毁。 */
    @Test
    fun externalContentViewIntent_opensMediaStoreVideoAndPlaysThenFinishesOnBack() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = context.contentResolver
        val sample = createTestMp4(context.cacheDir, "external-content-intent.mp4")
        val values =
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, sample.name)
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
                    compose.onAllNodes(hasText(sample.name)).fetchSemanticsNodes().isNotEmpty()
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
        val sample = createTestMp4(context.cacheDir, "settings-return.mp4", totalFrames = 360)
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

    /** 缺少媒体键与有效 URI 时直接启动独立播放窗口，验证窗口安全结束而不发生异常。 */
    @Test
    fun launchWithoutMediaTarget_finishesSafelyWithoutCrash() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ActivityScenario.launch<PlayerActivity>(Intent(context, PlayerActivity::class.java)).use { scenario ->
            compose.waitUntil(timeoutMillis = 5_000) {
                scenario.state == Lifecycle.State.DESTROYED
            }
            assertEquals(Lifecycle.State.DESTROYED, scenario.state)
        }
    }

    private fun createTestMp4(
        cacheDir: File,
        fileName: String,
        totalFrames: Int = 120,
    ): File {
        val width = 320
        val height = 192
        val fps = 30
        val output = File(cacheDir, fileName).apply { delete() }
        val format =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, 500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val samples = mutableListOf<Pair<ByteArray, MediaCodec.BufferInfo>>()
        var outputFormat: MediaFormat? = null
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var frame = 0
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                val inIndex = if (inputDone) -1 else codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    if (frame >= totalFrames) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val size = writeSolidYuvFrame(codec, inIndex, width, height)
                        codec.queueInputBuffer(inIndex, 0, size, frame * 1_000_000L / fps, 0)
                        frame++
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outputFormat = codec.outputFormat
                } else if (outIndex >= 0) {
                    codec.copyFixtureSample(outIndex, info)?.let { samples += it }
                    codec.releaseOutputBuffer(outIndex, false)
                    outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                }
            }
        } finally {
            codec.stop()
            codec.release()
        }
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val track = muxer.addTrack(checkNotNull(outputFormat))
            muxer.start()
            for ((bytes, sampleInfo) in samples) {
                muxer.writeSampleData(track, ByteBuffer.wrap(bytes), sampleInfo)
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
        return output
    }

    private fun writeSolidYuvFrame(
        codec: MediaCodec,
        index: Int,
        width: Int,
        height: Int,
    ): Int {
        val image = codec.getInputImage(index)
        if (image != null) {
            image.use {
                val planes = it.planes
                fillPlane(planes[0].buffer, width, height, planes[0].rowStride, planes[0].pixelStride, 120.toByte())
                fillPlane(planes[1].buffer, width / 2, height / 2, planes[1].rowStride, planes[1].pixelStride, 200.toByte())
                fillPlane(planes[2].buffer, width / 2, height / 2, planes[2].rowStride, planes[2].pixelStride, 90.toByte())
            }
            return width * height * 3 / 2
        }
        val buffer = checkNotNull(codec.getInputBuffer(index))
        buffer.clear()
        val ySize = width * height
        val uvSize = ySize / 4
        buffer.put(ByteArray(ySize) { 120.toByte() })
        buffer.put(ByteArray(uvSize) { 200.toByte() })
        buffer.put(ByteArray(uvSize) { 90.toByte() })
        return ySize + uvSize * 2
    }

    private fun fillPlane(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        value: Byte,
    ) {
        if (pixelStride == 1 && rowStride == width) {
            buffer.position(0)
            buffer.put(ByteArray(width * height) { value })
            return
        }
        for (row in 0 until height) {
            val base = row * rowStride
            for (col in 0 until width) {
                buffer.put(base + col * pixelStride, value)
            }
        }
    }
}
