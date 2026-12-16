package com.unscientificjszhai.justplayer.data.subtitle

import android.content.Context
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 验证 [SubtitleLoader] 对应用私有缓存目录与无授权外部内容 URI 的同目录字幕扫描边界。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class LocalSubtitlePermissionTest {
    private lateinit var context: Context
    private lateinit var privateDir: File

    private val emptyRemote =
        object : LanFileBrowserRepository {
            override suspend fun list(
                serverId: String,
                relativePath: String,
            ): List<LanRemoteNode> = emptyList()

            override suspend fun open(
                serverId: String,
                file: LanRemoteNode,
            ): RandomAccessRemoteStream = throw UnsupportedOperationException()
        }

    /** 准备独立的应用私有测试目录，避免残留文件干扰。 */
    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        privateDir = File(context.cacheDir, "subtitle-permission-unit-test").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    /** 清理当前用例创建的临时私有目录。 */
    @After
    fun tearDown() {
        privateDir.deleteRecursively()
    }

    /** 应用私有缓存目录下的视频与同目录字幕无需额外外部存储权限即可直接扫描匹配。 */
    @Test
    fun scan_videoInAppPrivateCacheDir_matchesSiblingSubtitleWithoutExtraPermission() =
        runTest {
            val videoFile = File(privateDir, "sample.mkv").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
            File(privateDir, "sample.srt").writeText("1\n00:00:00,000 --> 00:00:01,000\n你好\n")
            val source =
                MediaSource.LocalVideo(
                    mediaKey = Uri.fromFile(videoFile).toString(),
                    displayName = videoFile.name,
                    signature = ContentSignature(videoFile.length(), videoFile.lastModified()),
                    playbackUri = Uri.fromFile(videoFile).toString(),
                    canonicalIdentity = null,
                    safParentTreeUri = null,
                    durationMs = null,
                )
            val loader = SubtitleLoader(context, emptyRemote, UnconfinedTestDispatcher(testScheduler))

            val scan = loader.scan(source, "zh-Hans")

            assertFalse(scan.needsDirectoryPermission)
            assertEquals(listOf("sample.srt"), scan.matches.map { it.displayName })
        }

    /** 无法解析物理父目录且无 SAF 授权的外部 `content://` 视频，扫描时应报告需要目录权限。 */
    @Test
    fun scan_opaqueExternalContentUriWithoutSafGrant_reportsDirectoryPermissionNeeded() =
        runTest {
            val source =
                MediaSource.LocalVideo(
                    mediaKey = "content://com.example.external/video/42",
                    displayName = "external.mkv",
                    signature = ContentSignature(128L, 1_000L),
                    playbackUri = "content://com.example.external/video/42",
                    canonicalIdentity = null,
                    safParentTreeUri = null,
                    durationMs = null,
                )
            val loader = SubtitleLoader(context, emptyRemote, UnconfinedTestDispatcher(testScheduler))

            val scan = loader.scan(source, "zh-Hans")

            assertTrue(scan.needsDirectoryPermission)
            assertTrue(scan.all.isEmpty())
        }
}
