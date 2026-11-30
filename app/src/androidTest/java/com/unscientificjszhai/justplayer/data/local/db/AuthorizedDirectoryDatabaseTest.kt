package com.unscientificjszhai.justplayer.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** 使用设备上的 Room 数据库验证已授权目录的持久化及移除。 */
@RunWith(AndroidJUnit4::class)
class AuthorizedDirectoryDatabaseTest {
    /** 重复插入同一目录树后重新打开数据库，确认首次授权时间得以保留，并验证删除后观察到空列表。 */
    @Test
    fun directorySurvivesReopen_andRepeatedGrantPreservesOriginalEntry() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val databaseName = "directory-test-${UUID.randomUUID()}.db"
            val item = AuthorizedDirectoryEntity("content://provider/tree/sample", "样片", "Movies/样片", 100)

            fun open() = Room.databaseBuilder(context, JustPlayerDatabase::class.java, databaseName).build()

            try {
                val writer = open()
                try {
                    writer.authorizedDirectories().insert(item)
                    writer.authorizedDirectories().insert(item.copy(addedAtEpochMs = 200))
                } finally {
                    writer.close()
                }
                val db = open()
                try {
                    val dao = db.authorizedDirectories()
                    assertEquals(listOf(item), dao.observe().first())
                    dao.delete(item.treeUri)
                    assertTrue(dao.observe().first().isEmpty())
                } finally {
                    db.close()
                }
            } finally {
                context.deleteDatabase(databaseName)
            }
        }
}
