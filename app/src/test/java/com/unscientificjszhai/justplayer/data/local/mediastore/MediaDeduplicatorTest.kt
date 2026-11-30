package com.unscientificjszhai.justplayer.data.local.mediastore

import com.unscientificjszhai.justplayer.domain.model.CanonicalFileIdentity
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.LocalFolderId
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 验证媒体库与 SAF 文件的身份匹配、合并结果和目录入口。 */
class MediaDeduplicatorTest {
    private val external = "com.android.externalstorage.documents"
    private val system = MediaDeduplicator.identity("external_primary", "Movies/", "Clip.mp4")
    private val folder = LocalFolderId("primary", "Movies")

    /** 按相同卷和路径合并媒体库与 SAF 记录，确认无需打开文件即可保留媒体库播放地址、时长和 SAF 字幕访问权限。 */
    @Test
    fun systemAndAuthorizedCopy_keepSystemPlaybackAndSubtitleAccessWithoutOpeningFiles() {
        val media = entry("content://media/7", system)
        val documentFolder = requireNotNull(MediaDeduplicator.externalFolder(external, "primary:Movies"))
        val documentIdentity = CanonicalFileIdentity(documentFolder.bucketKey, documentFolder.relativePath, "Clip.mp4")
        val saf = entry("content://docs/a", documentIdentity, "content://tree/Movies")
        val result = MediaDeduplicator.merge(listOf(media), listOf(saf)) { error("精确路径匹配无需打开文件") }.single()

        assertEquals(media.video.playbackUri, result.video.playbackUri)
        assertEquals(media.video.mediaKey, result.video.mediaKey)
        assertEquals(media.video.durationMs, result.video.durationMs)
        assertEquals(saf.video.safParentTreeUri, result.video.safParentTreeUri)
        assertEquals(saf.video.safParentDocumentId, result.video.safParentDocumentId)
    }

    /** 对第三方文档提供方使用文件节点识别重复项目，检查合并后保留额外目录入口，无法确定节点的文件则分别展示。 */
    @Test
    fun thirdPartyProvider_usesFileNodeAndPreservesBothFolderEntrypoints() {
        assertNull(MediaDeduplicator.externalFolder("example.documents", "primary:Movies"))
        val provider = LocalFolderId("content://tree/example", "")
        val first = entry("content://media/7", system)
        val same = entry("content://docs/1", null, "content://tree/example").copy(folder = provider)
        val different = entry("content://docs/2", null, "content://tree/example").copy(folder = provider)
        val result =
            MediaDeduplicator.merge(listOf(first), listOf(same, different)) {
                if (it.endsWith("2")) FileNode(4, 90) else FileNode(4, 80)
            }
        assertEquals(2, result.size)
        assertEquals(setOf(provider), result.first().otherFolders)
        val inaccessible = MediaDeduplicator.merge(listOf(first), listOf(same)) { null }
        assertEquals(2, inaccessible.size)
    }

    /** 为不同大小写的卷号和文件名生成标识，确认卷号归一化而文件名区分大小写。 */
    @Test
    fun externalVolume_normalizesUuidWithoutFoldingFilenameCase() {
        val upper = MediaDeduplicator.identity("1A2B-3C4D", "/Movies/", "A.MKV")
        val lower = MediaDeduplicator.identity("1a2b-3c4d", "Movies", "a.mkv")
        assertEquals("local://1a2b-3c4d/Movies/A.MKV", upper.key())
        assertEquals("local://1a2b-3c4d/Movies/a.mkv", lower.key())
    }

    private fun entry(
        uri: String,
        id: CanonicalFileIdentity?,
        tree: String? = null,
    ): LocatedVideo =
        LocatedVideo(
            MediaSource.LocalVideo(
                mediaKey = id?.key() ?: uri,
                displayName = "Clip.mp4",
                signature = ContentSignature(100, 1000),
                playbackUri = uri,
                canonicalIdentity = id,
                safParentTreeUri = tree,
                durationMs = if (tree == null) 1000 else null,
                safParentDocumentId = tree?.let { "provider-directory-id" },
            ),
            folder,
        )
}
