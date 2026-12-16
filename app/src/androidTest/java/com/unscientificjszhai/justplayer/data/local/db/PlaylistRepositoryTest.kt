package com.unscientificjszhai.justplayer.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.ContentSignature
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 验证本地与局域网来源可混合保存到同一播放列表并保持条目顺序。 */
@RunWith(AndroidJUnit4::class)
class PlaylistRepositoryTest {
    /** 将同名本地及远程视频存入列表，检查读回和移动顺序、并发追加后的排序值唯一，以及移除条目、重命名和删除列表的结果。 */
    @Test
    fun mixedSources_roundTripAndRetainOrderThroughConcurrentAppendReorderingAndRemoval() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val db = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
            try {
                val repo = PlaylistRepositoryImpl(db)
                val sig = ContentSignature(192, 180)
                val local = MediaSource.LocalVideo("local://primary/A/movie.mp4", "movie.mp4", sig, "content://media/7", null, null, 200)
                val remote = MediaSource.LanVideo("server-a", "A/movie.mp4", "movie.mp4", sig)
                val id = repo.createAndAdd("  稍后观看  ", local)
                val remoteId = repo.add(id, remote)
                val original = repo.items(id).first()
                assertEquals(listOf(local, remote), original.map { it.source })
                assertEquals(
                    "稍后观看",
                    repo.playlists
                        .first()
                        .single()
                        .name,
                )
                repo.moveItem(id, remoteId, 0)
                assertEquals(listOf(remote, local), repo.items(id).first().map { it.source })
                repo.removeItem(original.first().itemId)
                coroutineScope { listOf(local, remote).map { async { repo.add(id, it) } }.awaitAll() }
                val items = repo.items(id).first()
                assertEquals(3, items.size)
                assertEquals(items.size, items.distinctBy { it.sortOrder }.size)
                repo.rename(id, "收藏")
                assertEquals(
                    "收藏",
                    repo.playlists
                        .first()
                        .single()
                        .name,
                )
                repo.remove(id)
                assertTrue(repo.items(id).first().isEmpty())
                assertTrue(repo.playlists.first().isEmpty())
            } finally {
                db.close()
            }
        }

    /** 向播放列表条目表插入损坏的 JSON 行后读取条目，确认坏数据被跳过且有效条目仍完整返回。 */
    @Test
    fun corruptedSerializedSourceRow_isSkippedWithoutBreakingValidItems() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val db = Room.inMemoryDatabaseBuilder(context, JustPlayerDatabase::class.java).build()
            try {
                val repo = PlaylistRepositoryImpl(db)
                val valid =
                    MediaSource.LocalVideo(
                        "local://primary/A/valid.mp4",
                        "valid.mp4",
                        ContentSignature(100, 200),
                        "content://media/9",
                        null,
                        null,
                        200,
                    )
                val id = repo.createAndAdd("容错列表", valid)
                db.openHelper.writableDatabase.execSQL(
                    "INSERT INTO playlist_items (playlistId, sortOrder, mediaKey, title, serializedSourceJson) VALUES (?, ?, ?, ?, ?)",
                    arrayOf<Any>(id, 99, "bad-key", "broken.mp4", "{corrupted-json"),
                )
                val items = repo.items(id).first()
                assertEquals(listOf(valid), items.map { it.source })
            } finally {
                db.close()
            }
        }
}
