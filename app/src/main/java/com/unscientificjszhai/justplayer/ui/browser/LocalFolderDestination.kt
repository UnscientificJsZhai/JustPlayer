package com.unscientificjszhai.justplayer.ui.browser

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination

/**
 * 订阅当前目录内容，在页面可见时刷新本地媒体索引，并加载视频缩略图。
 *
 * @param onOpen 打开选择的子目录或视频。
 * @param onBack 返回上一级页面。
 * @param model 当前本地目录的视图模型。
 * @param onLongPressEntry 长按可管理条目时触发的菜单回调，为空时禁用长按菜单。
 */
@Composable
fun LocalFolderDestination(
    onOpen: (AppDestination) -> Unit,
    onBack: () -> Unit,
    model: LocalFolderViewModel = hiltViewModel(),
    onLongPressEntry: ((BrowserActionTarget) -> Unit)? = null,
) {
    val state by model.uiState.collectAsStateWithLifecycle()
    val navigate by rememberUpdatedState(onOpen)
    val back by rememberUpdatedState(onBack)
    LifecycleResumeEffect(model) {
        model.dispatch(FolderIntent.EnsureLoaded)
        onPauseOrDispose {}
    }
    LaunchedEffect(model) {
        model.effect.collect {
            when (it) {
                FolderEffect.Back -> back()
                is FolderEffect.Open -> navigate(it.destination)
            }
        }
    }
    FolderScreen(
        state,
        leadingContent = { entry ->
            val video = entry.video
            if (video != null) {
                key(video.mediaKey, video.signature) {
                    val bitmap by produceState<Bitmap?>(null) { value = model.thumbnail(video) }
                    VideoThumbnail(bitmap)
                }
            } else {
                FolderIcon()
            }
        },
        onLongPressEntry = onLongPressEntry,
        onIntent = model::dispatch,
    )
}

/** 在目录列表行前显示无底色的居中文件夹图标。 */
@Composable
fun FolderIcon() {
    Box(
        modifier = Modifier.size(MediaBrowserLeadingSize),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_folder), contentDescription = null)
    }
}

/**
 * 在与目录图标等大的正方形预览区域显示视频帧，尚无图像时显示视频图标。
 *
 * @param bitmap 已生成的缩略图，加载中或读取失败时可为空。
 */
@Composable
fun VideoThumbnail(bitmap: Bitmap?) {
    Box(
        modifier = Modifier.size(MediaBrowserLeadingSize).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap == null) {
            Icon(painterResource(R.drawable.ic_video), contentDescription = null)
        } else {
            Image(
                bitmap.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.matchParentSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}
