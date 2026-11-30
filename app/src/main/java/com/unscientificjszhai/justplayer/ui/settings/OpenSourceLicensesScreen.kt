package com.unscientificjszhai.justplayer.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.components.AppPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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
 * 记录一个开源组件的依赖坐标、归属、许可证及来源。
 *
 * @property name 组件显示名称。
 * @property attribution 作者、版权或组织归属说明。
 * @property artifacts 属于该组件的构件及依赖坐标。
 * @property spdx 清单列出的 SPDX 许可证标识。
 * @property licenses 用于在目录中查找对应正文的许可证键。
 * @property notices 随组件展示的第三方声明。
 * @property links 用户可打开的项目或来源链接。
 */
@Serializable
private data class LicenseComponent(
    val name: String,
    val attribution: String,
    val artifacts: List<String>,
    val spdx: List<String>,
    val licenses: List<String>,
    val notices: List<String>,
    val links: List<String>,
)

/**
 * 离线读取应用附带的许可目录，支持从组件列表查看版权、来源与许可证全文。
 *
 * @param onBack 返回上一级设置页面。
 */
@Composable
fun OpenSourceLicensesScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val result by produceState<Result<LicenseCatalog>?>(null, context) {
        value =
            withContext(Dispatchers.IO) {
                runCatching {
                    context.assets.open("open_source_licenses.json").bufferedReader().use {
                        Json.decodeFromString<LicenseCatalog>(it.readText())
                    }
                }
            }
    }
    var expandedName by rememberSaveable { mutableStateOf<String?>(null) }
    AppPage(stringResource(R.string.licenses), onBack) {
        val catalog = result?.getOrNull()
        if (catalog == null) {
            Text(stringResource(if (result == null) R.string.licenses_loading else R.string.licenses_load_error), Modifier.padding(16.dp))
        } else {
            LazyColumn {
                for (component in catalog.components) {
                    val expanded = component.name == expandedName
                    item(key = component.name) {
                        val description = stringResource(if (expanded) R.string.license_expanded else R.string.license_collapsed)
                        ListItem(
                            headlineContent = { Text(component.name) },
                            supportingContent = { Text(component.attribution) },
                            modifier =
                                Modifier.fillMaxWidth().semantics { stateDescription = description }.clickable {
                                    expandedName = if (expanded) null else component.name
                                },
                        )
                        HorizontalDivider()
                    }
                    if (expanded) {
                        item { LicenseText(component.artifacts.joinToString("\n")) }
                        item { LicenseText(component.spdx.joinToString(" · ")) }
                        for (notice in component.notices) {
                            items(
                                notice
                                    .lineSequence()
                                    .chunked(18)
                                    .map { it.joinToString("\n") }
                                    .toList(),
                            ) { LicenseText(it) }
                        }
                        if (component.links.isNotEmpty()) {
                            item {
                                Text(
                                    stringResource(R.string.component_sources),
                                    Modifier.padding(16.dp),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            }
                            items(component.links) { url ->
                                val link = buildAnnotatedString { withLink(LinkAnnotation.Url(url)) { append(url) } }
                                Text(link, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        for (license in component.licenses) {
                            item { Text(license, Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium) }
                            items(
                                catalog.licenses
                                    .getValue(license)
                                    .trim()
                                    .split("\n\n"),
                            ) { LicenseText(it) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LicenseText(text: String) {
    SelectionContainer { Text(text, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall) }
}
