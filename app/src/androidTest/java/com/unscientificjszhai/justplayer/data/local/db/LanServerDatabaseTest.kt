package com.unscientificjszhai.justplayer.data.local.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.unscientificjszhai.justplayer.domain.model.LanProtocol
import com.unscientificjszhai.justplayer.domain.model.LanServerConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** 使用设备上的 Room 数据库验证局域网服务器配置的持久化。 */
@RunWith(AndroidJUnit4::class)
class LanServerDatabaseTest {
    /** 在全新数据库中写入局域网服务器配置，关闭并重新打开数据库后确认能读回原配置。 */
    @Test
    fun serverConfigSurvivesReopen() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val databaseName = "lan-server-test-${UUID.randomUUID()}.db"
            val config = LanServerConfig(displayName = "FT", protocol = LanProtocol.FTP, host = "local", shareOrBasePath = "")

            fun open() = Room.databaseBuilder(context, JustPlayerDatabase::class.java, databaseName).build()

            try {
                val writer = open()
                try {
                    writer.lanServers().upsert(config.toEntity(999))
                } finally {
                    writer.close()
                }

                val reader = open()
                try {
                    assertEquals(config, reader.lanServers().get(config.serverId)?.config())
                } finally {
                    reader.close()
                }
            } finally {
                context.deleteDatabase(databaseName)
            }
        }
}
