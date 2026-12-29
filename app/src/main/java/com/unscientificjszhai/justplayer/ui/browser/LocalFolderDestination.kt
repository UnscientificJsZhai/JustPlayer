package com.unscientificjszhai.justplayer.ui.browser

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.navigation.AppDestination
import kotlin.math.roundToInt

private const val THUMBNAIL_PROGRESS_TRACK_ALPHA = 0.85f
private const val PERCENT_MULTIPLIER = 100f
private const val MIN_WATCHED_PERCENT = 1
private const val MAX_IN_PROGRESS_PERCENT = 99
private val ThumbnailProgressBarHeight = 3.dp
private val ThumbnailProgressMinIndicatorWidth = 2.dp
internal const val VIDEO_THUMBNAIL_PROGRESS_TRACK_TAG = "video_thumbnail_progress_track"
internal const val VIDEO_THUMBNAIL_PROGRESS_INDICATOR_TAG = "video_thumbnail_progress_indicator"

/**
 * 订阅当前目录内容，在页面可见且权限变化时按需刷新本地媒体索引，并加载视频缩略图。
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
                    VideoThumbnail(bitmap, progress = entry.watchProgress)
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
 * 在与目录图标等大的正方形预览区域显示视频帧，尚无图像时显示视频图标，并在底部内侧按需叠加观看进度条。
 *
 * @param bitmap 已生成的缩略图，加载中或读取失败时可为空。
 * @param progress 归一化到 `(0f, 1f]` 的观看进度比例，为空或非正数时不显示进度条。
 */
@Composable
fun VideoThumbnail(
    bitmap: Bitmap?,
    progress: Float? = null,
) {
    val activeProgress = progress?.takeIf { !it.isNaN() && it > 0f }?.coerceAtMost(1f)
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
        if (activeProgress != null) {
            val percent =
                (activeProgress * PERCENT_MULTIPLIER)
                    .roundToInt()
                    .coerceIn(MIN_WATCHED_PERCENT, MAX_IN_PROGRESS_PERCENT)
            val watchedText = stringResource(R.string.watched_progress_percent, percent)
            val minFraction = ThumbnailProgressMinIndicatorWidth / MediaBrowserLeadingSize
            val indicatorFraction = activeProgress.coerceIn(minFraction, 1f)
            Box(
                modifier =
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(ThumbnailProgressBarHeight)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = THUMBNAIL_PROGRESS_TRACK_ALPHA))
                        .testTag(VIDEO_THUMBNAIL_PROGRESS_TRACK_TAG)
                        .semantics {
                            stateDescription = watchedText
                            progressBarRangeInfo = ProgressBarRangeInfo(activeProgress, 0f..1f)
                        },
            ) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(indicatorFraction)
                            .background(MaterialTheme.colorScheme.primary)
                            .testTag(VIDEO_THUMBNAIL_PROGRESS_INDICATOR_TAG),
                )
            }
        }
    }
}
