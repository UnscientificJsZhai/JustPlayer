package com.unscientificjszhai.justplayer.data.local.db

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.unscientificjszhai.justplayer.domain.model.AuthorizedDirectory
import com.unscientificjszhai.justplayer.domain.model.treeLocation

/**
 * 持久保存 SAF 目录的授权入口及显示信息。
 *
 * @property treeUri 系统文档选择器授予的树 URI，也是记录主键。
 * @property displayName 用于目录列表的名称。
 * @property displayPathHint 帮助用户区分目录的路径提示。
 * @property addedAtEpochMs 添加授权的时间戳，单位为毫秒。
 */
@Entity(tableName = "authorized_directories")
data class AuthorizedDirectoryEntity(
    @PrimaryKey val treeUri: String,
    val displayName: String,
    val displayPathHint: String,
    val addedAtEpochMs: Long,
) {
    /**
     * 将数据库中的目录记录转换为授权目录模型。
     *
     * @return 供媒体扫描及目录管理使用的授权目录。
     */
    fun toDomain(): AuthorizedDirectory =
        AuthorizedDirectory(
            treeUri,
            displayName,
            if (treeUri.startsWith("content://com.android.externalstorage.documents/")) displayPathHint else treeLocation(treeUri),
            addedAtEpochMs,
        )
}
