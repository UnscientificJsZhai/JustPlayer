package com.unscientificjszhai.justplayer.player.plugin

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 物理隔离于 `Context.getNoBackupFilesDir()` 下的插件信任与健康记录存储接口。
 *
 * 严禁将插件信任记录写入受 Auto Backup / 设备迁移白名单覆盖的 `settings.preferences_pb`，
 * 确保换机恢复或云备份恢复后绝不会静默继承第三方插件信任。
 */
internal interface PluginTrustStore {
    /**
     * 读取全部已保存的插件信任记录。
     *
     * @return 按组件键索引的不可变映射快照。
     */
    fun loadAll(): Map<PluginComponentId, TrustedPluginRecord>

    /**
     * 原子写入或更新单条插件信任记录。
     *
     * @param record 待保存的信任与健康记录。
     */
    fun upsert(record: TrustedPluginRecord)

    /**
     * 撤销并删除指定组件的信任记录。
     *
     * @param component 目标插件服务组件标识。
     * @return 若存在对应记录并已移除则返回真。
     */
    fun remove(component: PluginComponentId): Boolean

    /**
     * 按包名批量撤销并删除该包下所有组件的信任记录（用于包卸载或异签名重装清理）。
     *
     * @param packageName 目标插件包名。
     * @return 被移除的组件标识列表。
     */
    fun removeByPackage(packageName: String): List<PluginComponentId>

    /** 清空全部已保存信任记录。 */
    fun clearAll()
}

/**
 * 基于 `Context.getNoBackupFilesDir()` 本地 JSON 文件原子落盘的 [PluginTrustStore] 默认实现。
 *
 * 通过写入同目录临时文件再原子 `renameTo` 覆盖，避免异常中断造成信任文件损坏；
 * 损坏或格式异常文件会被安全视为空表，绝不授予未验证信任。
 *
 * @param storageFile 指向 `noBackupFilesDir` 下的独立信任文件路径。
 */
internal class NoBackupPluginTrustStore(
    private val storageFile: File,
) : PluginTrustStore {
    private val lock = Any()
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
        }

    override fun loadAll(): Map<PluginComponentId, TrustedPluginRecord> =
        synchronized(lock) {
            readPayloadLocked().records.associateBy { it.trustKey.component }
        }

    override fun upsert(record: TrustedPluginRecord) {
        synchronized(lock) {
            val current = readPayloadLocked().records.associateBy { it.trustKey.component }.toMutableMap()
            current[record.trustKey.component] = record
            writePayloadLocked(TrustStoreFilePayload(schemaVersion = SCHEMA_VERSION, records = current.values.toList()))
        }
    }

    override fun remove(component: PluginComponentId): Boolean =
        synchronized(lock) {
            val current = readPayloadLocked().records.associateBy { it.trustKey.component }.toMutableMap()
            val removed = current.remove(component) != null
            if (removed) {
                writePayloadLocked(TrustStoreFilePayload(schemaVersion = SCHEMA_VERSION, records = current.values.toList()))
            }
            removed
        }

    override fun removeByPackage(packageName: String): List<PluginComponentId> =
        synchronized(lock) {
            val existing = readPayloadLocked().records
            val removed = existing.filter { it.trustKey.component.packageName == packageName }.map { it.trustKey.component }
            if (removed.isNotEmpty()) {
                val retained = existing.filterNot { it.trustKey.component.packageName == packageName }
                writePayloadLocked(TrustStoreFilePayload(schemaVersion = SCHEMA_VERSION, records = retained))
            }
            removed
        }

    override fun clearAll() {
        synchronized(lock) {
            if (storageFile.exists()) {
                storageFile.delete()
            }
        }
    }

    private fun readPayloadLocked(): TrustStoreFilePayload {
        if (!storageFile.exists() || !storageFile.isFile) {
            return TrustStoreFilePayload(schemaVersion = SCHEMA_VERSION, records = emptyList())
        }
        return runCatching {
            val text = storageFile.readText(Charsets.UTF_8)
            val parsed = json.decodeFromString(TrustStoreFilePayload.serializer(), text)
            if (parsed.schemaVersion != SCHEMA_VERSION) {
                TrustStoreFilePayload(schemaVersion = SCHEMA_VERSION, records = emptyList())
            } else {
                parsed
            }
        }.getOrElse {
            TrustStoreFilePayload(schemaVersion = SCHEMA_VERSION, records = emptyList())
        }
    }

    private fun writePayloadLocked(payload: TrustStoreFilePayload) {
        val parent = storageFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(storageFile.parentFile, "${storageFile.name}.tmp")
        val serialized = json.encodeToString(TrustStoreFilePayload.serializer(), payload)
        tmpFile.writeText(serialized, Charsets.UTF_8)
        if (!tmpFile.renameTo(storageFile)) {
            storageFile.writeText(serialized, Charsets.UTF_8)
            tmpFile.delete()
        }
    }

    /**
     * 磁盘信任存储顶层序列化封包。
     *
     * @property schemaVersion 存储结构版本号，不匹配时拒绝继承旧数据。
     * @property records 已保存的插件信任记录列表。
     */
    @Serializable
    private data class TrustStoreFilePayload(
        val schemaVersion: Int,
        val records: List<TrustedPluginRecord>,
    )

    /** 提供解析 `noBackupFilesDir` 物理防备份存储路径的工厂方法。 */
    internal companion object {
        private const val SCHEMA_VERSION = 1
        internal const val RELATIVE_SUBDIR = "decoder-plugins"
        internal const val FILE_NAME = "trust-store.json"

        /**
         * 返回宿主在 [Context.getNoBackupFilesDir] 下的防备份信任存储文件位置。
         *
         * @param context 应用上下文。
         * @return 位于 `noBackupFilesDir/decoder-plugins/trust-store.json` 的物理文件对象。
         */
        fun resolveTrustStoreFile(context: Context): File =
            File(File(context.noBackupFilesDir, RELATIVE_SUBDIR), FILE_NAME)

        /**
         * 基于 [Context.getNoBackupFilesDir] 创建默认防备份信任存储实例。
         *
         * @param context 应用上下文。
         * @return [NoBackupPluginTrustStore] 实例。
         */
        fun create(context: Context): NoBackupPluginTrustStore =
            NoBackupPluginTrustStore(resolveTrustStoreFile(context.applicationContext))
    }
}
