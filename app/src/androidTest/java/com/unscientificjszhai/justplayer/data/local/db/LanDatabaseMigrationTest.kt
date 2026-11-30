package com.unscientificjszhai.justplayer.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** 验证旧版目录数据库升级后仍能读取原目录并保存局域网配置。 */
@RunWith(AndroidJUnit4::class)
class LanDatabaseMigrationTest {
    /** 打开含旧目录记录的版本 1 数据库，确认迁移保留目录树 URI，且服务器配置能通过新增的表写入和读回。 */
    @Test
    fun versionOneDirectory_isPreservedWhenOpeningServerTable() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val name = "migration-${UUID.randomUUID()}.db"
            try {
                context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                    old.execSQL(
                        """CREATE TABLE authorized_directories (
                        treeUri TEXT NOT NULL PRIMARY KEY, displayName TEXT NOT NULL, displayPathHint TEXT NOT NULL, addedAtEpochMs INTEGER NOT NULL)""",
                    )
                    old.execSQL("INSERT INTO authorized_directories VALUES ('old-tree', '目录', 'Movies', 123)")
                    old.version = 1
                }
                val database = Room.databaseBuilder(context, JustPlayerDatabase::class.java, name).build()
                try {
                    assertEquals(
                        "old-tree",
                        database
                            .authorizedDirectories()
                            .observe()
                            .first()
                            .single()
                            .treeUri,
                    )
                    val config = LanServerConfig(displayName = "FT", protocol = LanProtocol.FTP, host = "local", shareOrBasePath = "")
                    database.lanServers().upsert(config.toEntity(999))
                    assertEquals(config, database.lanServers().get(config.serverId)?.config())
                } finally {
                    database.close()
                }
            } finally {
                context.deleteDatabase(name)
            }
        }
}
