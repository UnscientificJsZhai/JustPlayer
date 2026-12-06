package com.unscientificjszhai.justplayer.ui.components

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.window.core.layout.WindowSizeClass
import com.unscientificjszhai.justplayer.R

/** 向页面内部滚动容器提供底部系统导航栏/手势条的安全高度。 */
val LocalBottomSystemInset = compositionLocalOf { 0.dp }

/**
 * 检查当前窗口是否达到 Material 自适应布局的中等宽度断点。
 *
 * @return 窗口可容纳宽屏布局时为真。
 */
@Composable
fun isWideWindow(): Boolean =
    currentWindowAdaptiveInfoV2().windowSizeClass.isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND)

/**
 * 显示可供辅助服务朗读动作名称和当前状态的图标按钮。
 *
 * @param icon 图标的 drawable 资源。
 * @param contentDescription 向辅助服务说明按钮用途的文本。
 * @param onClick 用户激活按钮时执行的操作。
 * @param modifier 控制按钮的布局及额外语义。
 * @param stateLabel 可选的状态说明，未指定时仅朗读动作名称。
 * @param enabled 是否允许点击按钮。
 * @param iconSize 内部图标的绘制尺寸。
 * @param colors 按钮在不同交互状态下的配色方案，为空时使用默认配色。
 */
@Composable
fun AccessibleIconButton(
    @DrawableRes icon: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    stateLabel: String? = null,
    enabled: Boolean = true,
    iconSize: Dp = 24.dp,
    colors: IconButtonColors? = null,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        colors = colors ?: IconButtonDefaults.iconButtonColors(),
        modifier = modifier.semantics { stateLabel?.let { stateDescription = it } },
    ) {
        Icon(painterResource(icon), contentDescription = contentDescription, modifier = Modifier.size(iconSize))
    }
}

/**
 * 使用本地化的操作名称显示图标按钮。
 *
 * @param icon 图标的 drawable 资源。
 * @param label 按钮用途的字符串资源。
 * @param modifier 控制按钮的布局及额外语义。
 * @param enabled 是否允许点击按钮。
 * @param stateLabel 可选的状态说明，未指定时仅朗读动作名称。
 * @param iconSize 内部图标的绘制尺寸。
 * @param colors 按钮在不同交互状态下的配色方案，为空时使用默认配色。
 * @param onClick 用户激活按钮时执行的操作。
 */
@Composable
internal fun AccessibleIconButton(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    stateLabel: String? = null,
    iconSize: Dp = 24.dp,
    colors: IconButtonColors? = null,
    onClick: () -> Unit,
) {
    AccessibleIconButton(
        icon = icon,
        contentDescription = stringResource(label),
        onClick = onClick,
        modifier = modifier,
        stateLabel = stateLabel,
        enabled = enabled,
        iconSize = iconSize,
        colors = colors,
    )
}

/**
 * 提供带标题栏的页面框架，保留顶部应用栏与水平安全边距，并将底部系统栏或底部栏避让高度透传给内部滚动内容实现边到边渲染。
 *
 * @param title 顶部应用栏中的页面名称。
 * @param onBack 返回回调，为空时隐藏返回按钮。
 * @param actions 顶部应用栏末端的操作。
 * @param bottomBar 固定于屏幕底部并延伸至系统导航栏区域的底部栏内容，默认不显示。
 * @param floatingActionButton 悬浮操作按钮，默认不显示。
 * @param content 在页面内容区域绘制的纵向布局。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppPage(
    title: String,
    onBack: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val direction = LocalLayoutDirection.current
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (onBack != null) {
                        AccessibleIconButton(R.drawable.ic_back, stringResource(R.string.back), onBack)
                    }
                },
                actions = { actions() },
            )
        },
        bottomBar = bottomBar,
        floatingActionButton = floatingActionButton,
    ) { insets ->
        CompositionLocalProvider(LocalBottomSystemInset provides insets.calculateBottomPadding()) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(
                        start = insets.calculateStartPadding(direction),
                        top = insets.calculateTopPadding(),
                        end = insets.calculateEndPadding(direction),
                    ),
                content = content,
            )
        }
    }
}
