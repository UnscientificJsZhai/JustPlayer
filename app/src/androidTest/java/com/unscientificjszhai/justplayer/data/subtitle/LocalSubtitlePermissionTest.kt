package com.unscientificjszhai.justplayer.data.subtitle

import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import com.unscientificjszhai.justplayer.data.local.mediastore.MediaDeduplicator
import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LanRemoteNode
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.repository.LanFileBrowserRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** 验证本地同目录外挂字幕扫描在应用私有目录与未授权外部共享存储下的权限边界。 */
class LocalSubtitlePermissionTest {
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

    /** 应用私有缓存目录下的视频与同目录字幕无需额外外部存储权限即可直接扫描匹配。 */
    @Test fun privateCacheDirectory_scansSiblingSubtitlesWithoutAllFilesAccess() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val dir = File(context.cacheDir, "subtitle-permission-test").apply { mkdirs() }
            val videoFile = File(dir, "sample.mkv").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
            val subtitleFile = File(dir, "sample.srt").apply { writeText("1\n00:00:00,000 --> 00:00:01,000\n你好\n") }
            try {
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
                val scan = SubtitleLoader(context, emptyRemote, Dispatchers.IO).scan(source, "zh-Hans")
                assertFalse(scan.needsDirectoryPermission)
                assertEquals(listOf("sample.srt"), scan.matches.map { it.displayName })
            } finally {
                subtitleFile.delete()
                videoFile.delete()
                dir.delete()
            }
        }

    /** Android 11+ 未授予所有文件访问权限且无 SAF 授权时，外部共享存储上的 file:// 视频应准确报告缺少目录权限。 */
    @Test fun externalSharedStorageFileUri_requiresDirectoryPermissionWithoutAllFilesAccess() =
        runBlocking {
            assumeFalse(Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager())
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            assumeTrue(moviesDir.isDirectory)
            assumeTrue(
                context.contentResolver.persistedUriPermissions.none { permission ->
                    if (!permission.isReadPermission || !DocumentsContract.isTreeUri(permission.uri)) {
                        return@none false
                    }
                    val rootId = DocumentsContract.getTreeDocumentId(permission.uri)
                    val folder =
                        MediaDeduplicator.externalFolder(permission.uri.authority, rootId)
                            ?: return@none false
                    folder.bucketKey == "primary" &&
                        (folder.relativePath.isEmpty() || folder.relativePath == "Movies")
                },
            )
            val videoFile = File(moviesDir, "no-all-files-sample.mkv")
            val source =
                MediaSource.LocalVideo(
                    mediaKey = "local://primary/Movies/${videoFile.name}",
                    displayName = videoFile.name,
                    signature = ContentSignature(128L, 1_000L),
                    playbackUri = Uri.fromFile(videoFile).toString(),
                    canonicalIdentity = CanonicalFileIdentity("primary", "Movies", videoFile.name),
                    safParentTreeUri = null,
                    durationMs = null,
                )
            val scan = SubtitleLoader(context, emptyRemote, Dispatchers.IO).scan(source, "zh-Hans")
            assertTrue(scan.needsDirectoryPermission)
            assertTrue(scan.all.isEmpty())
        }
}
