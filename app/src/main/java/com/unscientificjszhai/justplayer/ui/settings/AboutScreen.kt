package com.unscientificjszhai.justplayer.ui.settings

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.LocalBottomSystemInset
import kotlin.math.roundToInt

private const val DEBUG_VERSION_SUFFIX = "-debug"
private val ABOUT_ICON_SIZE = 72.dp

/**
 * 描述关于页面下方基本信息区域中的单个条目。
 *
 * @property label 条目标题。
 * @property value 条目内容。
 */
internal data class AboutInfoEntry(
    val label: String,
    val value: String,
)

/**
 * 规范化关于页面展示的版本号，在调试构建中确保附带 `-debug` 后缀且不重复追加。
 *
 * @param rawVersionName 从应用包信息读取的原始版本名。
 * @param isDebug 当前应用是否为调试构建。
 * @return 适合在关于页面展示的版本号文本。
 */
internal fun formatAboutVersionName(
    rawVersionName: String,
    isDebug: Boolean,
): String {
    val normalized = rawVersionName.trim()
    if (!isDebug) return normalized
    return if (normalized.endsWith(DEBUG_VERSION_SUFFIX)) normalized else "$normalized$DEBUG_VERSION_SUFFIX"
}

/**
 * 展示应用图标、项目名、版本号及预留基本信息区域的关于页面。
 *
 * @param onBack 返回上一级设置页面。
 */
@Composable
fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val versionName = remember(context) { readAboutVersionName(context) }
    val infoEntries = remember { emptyList<AboutInfoEntry>() }
    val iconSizePx = with(LocalDensity.current) { ABOUT_ICON_SIZE.toPx().roundToInt().coerceAtLeast(1) }
    val appIconBitmap =
        remember(context, iconSizePx) {
            context.packageManager
                .getApplicationIcon(context.applicationInfo)
                .toBitmap(iconSizePx, iconSizePx)
                .asImageBitmap()
        }
    AppPage(title = stringResource(R.string.about), onBack = onBack) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Image(
                    bitmap = appIconBitmap,
                    contentDescription = stringResource(R.string.about_icon_description),
                    modifier = Modifier.size(ABOUT_ICON_SIZE),
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = versionName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AboutInfoSection(infoEntries)
            Spacer(Modifier.height(LocalBottomSystemInset.current + 24.dp))
        }
    }
}

@Composable
private fun AboutInfoSection(entries: List<AboutInfoEntry>) {
    if (entries.isEmpty()) return
    HorizontalDivider()
    entries.forEach { entry ->
        AboutInfoItem(
            label = entry.label,
            value = entry.value,
        )
    }
}

@Composable
private fun AboutInfoItem(
    label: String,
    value: String,
) {
    ListItem(
        headlineContent = { Text(label) },
        supportingContent = { Text(value) },
    )
}

private fun readAboutVersionName(context: Context): String {
    val packageInfo = loadPackageInfo(context)
    val isDebug = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    return formatAboutVersionName(packageInfo?.versionName.orEmpty(), isDebug)
}

@Suppress("DEPRECATION")
private fun loadPackageInfo(context: Context): PackageInfo? =
    runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(0),
            )
        } else {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
    }.getOrNull()
