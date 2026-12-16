package com.unscientificjszhai.justplayer.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** 在内存 Room 数据库上验证 [PlaylistRepositoryImpl] 的增删改排及坏数据容错。 */
@RunWith(AndroidJUnit4::class)
class PlaylistRepositoryTest {
    private lateinit var database: JustPlayerDatabase
    private lateinit var repository: PlaylistRepositoryImpl

    private val localVideo =
        MediaSource.LocalVideo(
            mediaKey = "local://primary/A/movie.mp4",
            displayName = "movie.mp4",
            signature = ContentSignature(192L, 180L),
            playbackUri = "content://media/7",
            canonicalIdentity = null,
            safParentTreeUri = null,
            durationMs = 200L,
        )

    private val lanVideo =
        MediaSource.LanVideo(
            serverId = "server-a",
            relativePath = "A/movie.mp4",
            displayName = "movie.mp4",
            signature = ContentSignature(192L, 180L),
        )

    /** 为每个测试创建独立的内存 Room 数据库与仓库实例。 */
    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).allowMainThreadQueries().build()
        repository = PlaylistRepositoryImpl(database)
    }

    /** 关闭当前用例使用的内存数据库。 */
    @After
    fun tearDown() {
        database.close()
    }

    /** 创建包含首尾空白字符的播放列表并加入首个视频，确认名称被裁剪且初始条目正确写入。 */
    @Test
    fun createAndAdd_nameWithSurroundingSpaces_trimsNameAndStoresInitialItem() =
        runTest {
            val playlistId = repository.createAndAdd("  稍后观看  ", localVideo)

            val summary = repository.playlists.first().single()
            val items = repository.items(playlistId).first()
            assertEquals("稍后观看", summary.name)
            assertEquals(listOf(localVideo), items.map { it.source })
        }

    /** 向同一播放列表先后写入本地和局域网视频，确认条目按插入顺序完整读回。 */
    @Test
    fun add_mixedLocalAndLanSources_preservesInsertionOrder() =
        runTest {
            val playlistId = repository.createAndAdd("混合片单", localVideo)

            repository.add(playlistId, lanVideo)

            val items = repository.items(playlistId).first()
            assertEquals(listOf(localVideo, lanVideo), items.map { it.source })
        }

    /** 将第二个条目移动到首位，确认列表顺序按目标索引更新。 */
    @Test
    fun moveItem_toFrontIndex_reordersPlaylistItems() =
        runTest {
            val playlistId = repository.createAndAdd("排序测试", localVideo)
            val secondItemId = repository.add(playlistId, lanVideo)

            repository.moveItem(playlistId, secondItemId, 0)

            val items = repository.items(playlistId).first()
            assertEquals(listOf(lanVideo, localVideo), items.map { it.source })
        }

    /** 移除指定条目主键，确认目标条目被删除且其余条目保持不变。 */
    @Test
    fun removeItem_existingItemId_removesTargetAndKeepsRemainingItems() =
        runTest {
            val playlistId = repository.createAndAdd("删项测试", localVideo)
            repository.add(playlistId, lanVideo)
            val firstItemId = repository.items(playlistId).first().first().itemId

            repository.removeItem(firstItemId)

            val items = repository.items(playlistId).first()
            assertEquals(listOf(lanVideo), items.map { it.source })
        }

    /** 对已有播放列表重命名并附带首尾空白，确认列表摘要更新为裁剪后的新名称。 */
    @Test
    fun rename_newTrimmedName_updatesPlaylistSummary() =
        runTest {
            val playlistId = repository.createAndAdd("旧名称", localVideo)

            repository.rename(playlistId, "  收藏  ")

            assertEquals("收藏", repository.playlists.first().single().name)
        }

    /** 删除整个播放列表，确认列表摘要和其包含的全部条目均被清空。 */
    @Test
    fun remove_existingPlaylist_deletesPlaylistAndCascadesItems() =
        runTest {
            val playlistId = repository.createAndAdd("待删除", localVideo)

            repository.remove(playlistId)

            assertTrue(repository.playlists.first().isEmpty())
            assertTrue(repository.items(playlistId).first().isEmpty())
        }

    /** 向播放列表条目表写入损坏的序列化 JSON 行，确认读取条目时跳过坏行并保留有效条目。 */
    @Test
    fun items_corruptedSerializedSourceRow_skipsBrokenRowAndReturnsValidItems() =
        runTest {
            val playlistId = repository.createAndAdd("容错列表", localVideo)
            database.openHelper.writableDatabase.execSQL(
                "INSERT INTO playlist_items (playlistId, sortOrder, mediaKey, title, serializedSourceJson) VALUES (?, ?, ?, ?, ?)",
                arrayOf<Any>(playlistId, 99, "bad-key", "broken.mp4", "{corrupted-json"),
            )

            val items = repository.items(playlistId).first()

            assertEquals(listOf(localVideo), items.map { it.source })
        }
}
