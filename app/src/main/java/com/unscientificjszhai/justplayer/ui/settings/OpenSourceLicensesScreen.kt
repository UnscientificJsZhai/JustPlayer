package com.unscientificjszhai.justplayer.ui.settings

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.LocalBottomSystemInset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val LICENSE_TEXT_CHUNK_LINES = 18

/**
 * 进程级缓存离线解析后的开源许可目录，避免 Activity 重建或旋转时首帧退回加载态而丢失展开状态与滚动位置。
 */
private object LicenseCatalogCache {
    @Volatile
    var cached: Result<LicenseCatalog>? = null
        private set

    /**
     * 读取并解析打包的开源许可目录资产，成功解析后写入进程缓存以供后续重组直接读取。
     *
     * @param context 用于访问打包资产目录的应用上下文。
     * @return 解析成功的许可目录或捕获的读取异常。
     */
    fun load(context: Context): Result<LicenseCatalog> {
        cached?.let { return it }
        val loaded =
            runCatching {
                context.assets.open("open_source_licenses.json").bufferedReader().use {
                    Json.decodeFromString<LicenseCatalog>(it.readText())
                }
            }
        if (loaded.isSuccess) cached = loaded
        return loaded
    }
}

/**
 * 描述随应用打包的第三方组件清单及可复用的许可证正文。
 *
 * @property licenses 以许可证键索引的完整正文。
 * @property components 附带归属与许可信息的组件条目。
 */
@Serializable
private data class LicenseCatalog(
    val licenses: Map<String, String>,
    val components: List<LicenseComponent>,
)

/**
 * 记录一个开源组件的许可材料。
 *
 * @property name 组件显示名称。
 * @property licenses 用于在目录中查找对应正文的许可证键。
 * @property notices 随组件展示的版权和归属声明原文。
 * @property usageNotice 是否展示该组件随应用分发的使用声明。
 */
@Serializable
private data class LicenseComponent(
    val name: String,
    val licenses: List<String>,
    val notices: List<String> = emptyList(),
    val usageNotice: Boolean = false,
)

/**
 * 离线读取应用附带的许可目录，支持从组件列表查看版权声明与许可证全文。
 *
 * @param onBack 返回上一级设置页面。
 */
@Composable
fun OpenSourceLicensesScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val result by produceState(LicenseCatalogCache.cached, context) {
        if (value == null) {
            value = withContext(Dispatchers.IO) { LicenseCatalogCache.load(context) }
        }
    }
    var expandedName by rememberSaveable { mutableStateOf<String?>(null) }
    AppPage(stringResource(R.string.licenses), onBack) {
        val catalog = result?.getOrNull()
        if (catalog == null) {
            Text(stringResource(if (result == null) R.string.licenses_loading else R.string.licenses_load_error), Modifier.padding(16.dp))
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = LocalBottomSystemInset.current + 24.dp),
            ) {
                for (component in catalog.components) {
                    val name = component.name
                    val expanded = name == expandedName
                    item(key = name) {
                        val description = stringResource(if (expanded) R.string.license_expanded else R.string.license_collapsed)
                        ListItem(
                            headlineContent = { Text(name) },
                            supportingContent =
                                if (component.usageNotice) ({ Text(stringResource(R.string.ffmpeg_usage_notice)) }) else null,
                            modifier =
                                Modifier.fillMaxWidth().semantics { stateDescription = description }.clickable {
                                    expandedName = if (expanded) null else name
                                },
                        )
                        HorizontalDivider()
                    }
                    if (expanded) {
                        val documents = component.licenses.map(catalog.licenses::getValue) + component.notices
                        documents.forEachIndexed { documentIndex, document ->
                            val chunks =
                                document
                                    .lineSequence()
                                    .chunked(LICENSE_TEXT_CHUNK_LINES)
                                    .map { it.joinToString("\n") }
                                    .toList()
                            itemsIndexed(
                                chunks,
                                key = { chunkIndex, _ -> "$name:document:$documentIndex:$chunkIndex" },
                            ) { _, chunk -> LicenseText(chunk) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LicenseText(text: String) {
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
}
