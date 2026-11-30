package com.unscientificjszhai.justplayer.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import com.unscientificjszhai.justplayer.ui.components.AppPage
import com.unscientificjszhai.justplayer.ui.components.isWideWindow
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import com.unscientificjszhai.justplayer.ui.navigation.LanServersManageRoute
import com.unscientificjszhai.justplayer.ui.navigation.LocalDirectoriesManageRoute
import com.unscientificjszhai.justplayer.ui.navigation.SettingsRoute

/**
 * 展示本地与局域网两张来源卡片，提供设置以及两类来源的管理入口。
 *
 * @param onOpen 打开用户选中的目的地。
 */
@Composable
fun HomeScreen(onOpen: (AppDestination) -> Unit) {
    AppPage(
        stringResource(R.string.app_name),
        actions = {
            AccessibleIconButton(R.drawable.ic_settings, stringResource(R.string.settings), { onOpen(SettingsRoute()) })
        },
    ) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(if (isWideWindow()) 2 else 1),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SourceCard(R.string.local_media, R.string.no_folders, R.string.manage_local) { onOpen(LocalDirectoriesManageRoute) }
            }
            item {
                SourceCard(R.string.lan_servers, R.string.no_servers, R.string.manage_lan) { onOpen(LanServersManageRoute) }
            }
        }
    }
}

@Composable
private fun SourceCard(
    title: Int,
    summary: Int,
    action: Int,
    onClick: () -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(summary), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick) { Text(stringResource(action)) }
        }
    }
}
