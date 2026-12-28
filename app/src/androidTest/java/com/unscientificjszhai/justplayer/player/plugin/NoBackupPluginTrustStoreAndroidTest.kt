package com.unscientificjszhai.justplayer.player.plugin

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 单组件插桩单元测试：验证 [NoBackupPluginTrustStore] 物理存储在 `Context.getNoBackupFilesDir()` 下，
 * 与 Auto Backup / 设备迁移白名单中的 `datastore/settings.preferences_pb` 物理分离，
 * 且模拟云备份恢复（不包含 `noBackupFilesDir`）后绝不会继承任何历史插件信任。
 */
@RunWith(AndroidJUnit4::class)
class NoBackupPluginTrustStoreAndroidTest {
    /**
     * 测试场景：检查防备份信任存储的实际磁盘路径、持久化写入/读取以及模拟备份恢复后的状态隔离。
     * 触发操作：写入信任记录至 [NoBackupPluginTrustStore]，校验其绝对路径位于 `noBackupFilesDir` 下且不与 `filesDir/datastore` 重叠，随后清空 `noBackupFilesDir` 模拟新机备份恢复。
     * 预期结果：路径严格落在 `noBackupFilesDir/decoder-plugins/trust-store.json`；写入后可准确读回；模拟备份恢复后已信任记录数归零。
     */
    @Test
    fun trustStore_residesInNoBackupFilesDirAndDoesNotSurviveSimulatedBackupRestore() {
        val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
        val storeFile = NoBackupPluginTrustStore.resolveTrustStoreFile(context)
        val noBackupRoot = context.noBackupFilesDir.canonicalPath
        val filesRoot = context.filesDir.canonicalPath

        assertTrue(
            "信任文件必须位于 Context.noBackupFilesDir 下，实际=${storeFile.canonicalPath}",
            storeFile.canonicalPath.startsWith(noBackupRoot),
        )
        assertFalse(
            "信任文件不得存放在受备份白名单覆盖的 filesDir 下",
            storeFile.canonicalPath.startsWith(filesRoot),
        )

        val store = NoBackupPluginTrustStore.create(context)
        store.clearAll()
        try {
            val comp = PluginComponentId("com.example.ref", "com.example.ref.DecoderService")
            val record =
                TrustedPluginRecord(
                    trustKey = PluginTrustKey(comp, setOf("deadbeef0123456789")),
                    enabled = true,
                    priority = 10,
                    installedVersionCode = 5L,
                )
            store.upsert(record)
            assertTrue("写入后防备份文件应存在于磁盘", storeFile.exists())
            assertEquals(record, store.loadAll()[comp])

            // 模拟云备份/换机恢复：仅恢复 filesDir 下的白名单文件，noBackupFilesDir 为空
            storeFile.delete()
            assertTrue("模拟备份恢复后不得继承任何插件信任记录", store.loadAll().isEmpty())
        } finally {
            store.clearAll()
        }
    }
}
