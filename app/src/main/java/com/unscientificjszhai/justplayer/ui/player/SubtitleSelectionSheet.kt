package com.unscientificjszhai.justplayer.ui.player

import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.ExternalSubtitle
import com.unscientificjszhai.justplayer.player.engine.TrackMetadataFormatter
import com.unscientificjszhai.justplayer.ui.components.AccessibleIconButton
import kotlinx.coroutines.launch

internal val PlayerSheetEasing = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1.0f)

private val CompactSheetWindowHeight = 480.dp
private val CompactSheetTopMargin = 8.dp
private val RegularSheetTopMargin = 24.dp
private val PlayerSheetMaxWidth = 640.dp
private const val DARK_CONTENT_LUMINANCE_THRESHOLD = 0.5f

/**
 * 根据宿主窗口高度计算播放页底部面板在系统状态栏下沿之外保留的顶部间距。
 *
 * @param windowHeight 当前宿主窗口的总高度。
 * @return 紧凑横屏或小窗下返回较小留白以兼顾可视列表空间，常规竖屏与大屏下返回标准留白。
 */
internal fun playerSheetTopMargin(windowHeight: Dp): Dp =
    if (windowHeight < CompactSheetWindowHeight) CompactSheetTopMargin else RegularSheetTopMargin

/**
 * 统一承载播放页模态底部面板，预先按宿主静态安全区限制顶部边界并消除展开进入状态栏时的动态重排。
 *
 * @param onDismissRequest 面板关闭并完成退场动画后触发的回调。
 * @param sheetState 控制底部面板展开与收起动画的状态对象。
 * @param modifier 作用于底部面板外层容器的修饰符。
 * @param content 面板内部显示的纵向内容。
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun PlayerModalBottomSheet(
    onDismissRequest: () -> Unit,
    sheetState: SheetState,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    // 必须在 ModalBottomSheet 创建新 Dialog View 之前，从已就绪的宿主窗口读取静态安全区边距，
    // 避免新 Dialog 窗口挂载后异步收到 WindowInsets 在展开动画中途引发高度跳变重排。
    val hostSafeDrawing =
        LocalPlayerSafeDrawingInsets.current
            ?: WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
    val topMargin = playerSheetTopMargin(LocalWindowInfo.current.containerDpSize.height)
    val topInsets = hostSafeDrawing.only(WindowInsetsSides.Top)
    val bottomInsets = hostSafeDrawing.only(WindowInsetsSides.Bottom)
    val containerColor = BottomSheetDefaults.ContainerColor
    val contentColor = contentColorFor(containerColor)
    val darkNavigationIcons =
        contentColor != Color.Transparent && contentColor.luminance() <= DARK_CONTENT_LUMINANCE_THRESHOLD
    val properties =
        remember(darkNavigationIcons) {
            ModalBottomSheetProperties(
                isAppearanceLightStatusBars = false,
                isAppearanceLightNavigationBars = darkNavigationIcons,
            )
        }
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier =
            modifier
                .windowInsetsPadding(topInsets)
                .padding(top = topMargin),
        sheetState = sheetState,
        sheetMaxWidth = PlayerSheetMaxWidth,
        containerColor = containerColor,
        contentColor = contentColor,
        // 顶部安全区已由外层静态修饰符一次性约束，此处仅保留底部安全区（不含 Horizontal 以保持 640dp 面板严格居中），
        // 彻底切断 ModalBottomSheet 内部随 sheetState.offset 动态消费 Top Insets 导致的逐帧重排与锚点漂移。
        contentWindowInsets = { bottomInsets },
        properties = properties,
        content = content,
    )
}

/** 标识音轨与字幕面板当前展示的主页或局域网外挂文件浏览子页。 */
private enum class TrackSheetPage {
    MAIN,
    REMOTE_AUDIO,
    REMOTE_SUBTITLE,
}

/**
 * 列出可切换的视频轨、音轨、内置和外挂字幕，并提供外挂音轨/字幕加载与卸载入口。
 *
 * @param state 提供原生轨道、目录匹配与已确认的字幕选择。
 * @param onIntent 接收轨道切换、卸载及文件选择请求。
 * @param onDismiss 关闭轨道选择面板。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubtitleSelectionSheet(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
    onDismiss: () -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(TrackSheetPage.MAIN) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val dismissWithAnimation: () -> Unit = {
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            if (!sheetState.isVisible) onDismiss()
        }
    }
    PlayerModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        AnimatedContent(
            targetState = page,
            transitionSpec = {
                fadeIn(
                    animationSpec =
                        tween(
                            durationMillis = 180,
                            easing = PlayerSheetEasing,
                        ),
                ) togetherWith
                    fadeOut(animationSpec = tween(durationMillis = 120, easing = LinearEasing))
            },
            label = "subtitle-selection-content",
        ) { currentPage ->
            val title =
                when (currentPage) {
                    TrackSheetPage.MAIN -> stringResource(state.trackSelectionLabel)
                    TrackSheetPage.REMOTE_AUDIO -> stringResource(R.string.pick_lan_audio)
                    TrackSheetPage.REMOTE_SUBTITLE -> stringResource(R.string.pick_lan_subtitle)
                }
            Column(Modifier.fillMaxWidth().semantics { paneTitle = title }) {
                TrackSheetHeader(title, showBack = currentPage != TrackSheetPage.MAIN) { page = TrackSheetPage.MAIN }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    when (currentPage) {
                        TrackSheetPage.MAIN -> {
                            TrackChoices(
                                state = state,
                                onIntent = onIntent,
                                onOpenRemoteAudio = { page = TrackSheetPage.REMOTE_AUDIO },
                                onOpenRemoteSubtitle = { page = TrackSheetPage.REMOTE_SUBTITLE },
                            )
                        }

                        TrackSheetPage.REMOTE_AUDIO -> {
                            RemoteSubtitlePicker(
                                onSelect = { key, name ->
                                    onIntent(PlayerIntent.ExternalAudio(key, name))
                                    dismissWithAnimation()
                                },
                                onClose = { page = TrackSheetPage.MAIN },
                                kind = RemoteTrackKind.AUDIO,
                                showRootBack = false,
                            )
                        }

                        TrackSheetPage.REMOTE_SUBTITLE -> {
                            RemoteSubtitlePicker(
                                onSelect = { key, name ->
                                    onIntent(PlayerIntent.Subtitle(key, name))
                                    dismissWithAnimation()
                                },
                                onClose = { page = TrackSheetPage.MAIN },
                                kind = RemoteTrackKind.SUBTITLE,
                                showRootBack = false,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackSheetHeader(
    title: String,
    showBack: Boolean,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) {
            AccessibleIconButton(R.drawable.ic_back, R.string.back, onClick = onBack)
        }
        Text(
            text = title,
            modifier = Modifier.padding(vertical = 8.dp).semantics { heading() },
            style = MaterialTheme.typography.titleLarge,
        )
    }
}

@Composable
private fun TrackChoices(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
    onOpenRemoteAudio: () -> Unit,
    onOpenRemoteSubtitle: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        if (state.hasVideoTrackChoice) {
            Column(Modifier.selectableGroup()) {
                TrackSectionTitle(R.string.video_tracks)
                state.playback.videoTracks.forEach { track ->
                    TrackChoice(
                        title = track.label,
                        selected = track.selected,
                        supportingText = track.supportingText,
                    ) { onIntent(PlayerIntent.Video(track.id)) }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
        }
        AudioTrackSection(state, onIntent, onOpenRemoteAudio)
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        SubtitleChoices(state, onIntent, onOpenRemoteSubtitle)
    }
}

@Composable
private fun AudioTrackSection(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
    onOpenRemoteAudio: () -> Unit,
) {
    TrackSectionTitle(R.string.audio_tracks)
    val audio = state.playback.audioTracks
    if (audio.isEmpty()) {
        Text(
            stringResource(R.string.no_audio),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    } else {
        Column(Modifier.selectableGroup()) {
            TrackChoice(
                title = stringResource(R.string.audio_off),
                selected = audio.none { it.selected && it.id != "-1" },
            ) { onIntent(PlayerIntent.Audio("-1")) }
            audio.filter { it.id != "-1" }.forEach { track ->
                val removeId = track.externalSourceId.takeIf { track.external }
                TrackChoice(
                    title = track.label,
                    selected = track.selected,
                    supportingText = track.supportingText,
                    onRemove = removeId?.let { id -> { onIntent(PlayerIntent.RemoveExternalAudio(id)) } },
                ) { onIntent(PlayerIntent.Audio(track.id)) }
            }
        }
    }
    TrackActionItem(R.drawable.ic_audiotrack, R.string.pick_local_audio) {
        onIntent(PlayerIntent.PickAudioFile)
    }
    TrackActionItem(R.drawable.ic_server, R.string.pick_lan_audio, onClick = onOpenRemoteAudio)
}

@Composable
private fun SubtitleChoices(
    state: PlayerUiState,
    onIntent: (PlayerIntent) -> Unit,
    onOpenRemoteSubtitle: () -> Unit,
) {
    TrackSectionTitle(R.string.subtitles)
    val selected = state.playback.subtitleTracks.filter { it.selected }
    val off = selected.isEmpty()
    val externalActive = selected.any { it.external && it.id == state.chosenExternalTrackId }
    val sameDirTag = stringResource(R.string.same_dir_track_tag)
    val externalTag = stringResource(R.string.external_track_tag)
    Column(Modifier.selectableGroup()) {
        TrackChoice(stringResource(R.string.subtitle_off), off) { onIntent(PlayerIntent.Subtitle("OFF")) }
        state.playback.subtitleTracks.filter { it.id != "-1" && !it.external }.forEach { track ->
            TrackChoice(
                title = track.label,
                selected = track.selected,
                supportingText = track.supportingText,
            ) { onIntent(PlayerIntent.Subtitle("track:" + track.id)) }
        }
        state.matches.forEach { item ->
            ExternalSubtitleChoice(
                item = item,
                selected = externalActive && state.chosenSubtitle == item.key,
                loaded = item.key in state.loadedExternalSubtitles,
                sourceTag = sameDirTag,
                onIntent = onIntent,
            )
        }
        state.customSubtitles.forEach { item ->
            ExternalSubtitleChoice(
                item = item,
                selected = externalActive && state.chosenSubtitle == item.key,
                loaded = true,
                sourceTag = externalTag,
                onIntent = onIntent,
            )
        }
        val chosen = state.chosenSubtitle
        val listedExternally =
            chosen != null &&
                (state.directorySubtitles.any { it.key == chosen } || state.customSubtitles.any { it.key == chosen })
        if (externalActive && chosen != null && !listedExternally) {
            val fallbackName = state.chosenExternalName ?: stringResource(R.string.manual_subtitle)
            TrackChoice(
                title = fallbackName,
                selected = true,
                supportingText = externalSubtitleMetadata(null, fallbackName, externalTag),
                onRemove = { onIntent(PlayerIntent.RemoveExternalSubtitle(chosen)) },
            ) {
                onIntent(PlayerIntent.Subtitle(chosen, state.chosenExternalName))
            }
        }
        val other = state.directorySubtitles.filter { sub -> state.matches.none { it.key == sub.key } }
        if (other.isNotEmpty()) {
            Text(
                stringResource(R.string.other_subtitles),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            other.forEach { item ->
                ExternalSubtitleChoice(
                    item = item,
                    selected = externalActive && state.chosenSubtitle == item.key,
                    loaded = item.key in state.loadedExternalSubtitles,
                    sourceTag = sameDirTag,
                    onIntent = onIntent,
                )
            }
        }
    }
    if (state.needsDirectory) {
        Text(
            stringResource(R.string.no_subtitle_directory),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            TrackActionItem(R.drawable.ic_lock_open, R.string.grant_all_files_access) {
                onIntent(PlayerIntent.OpenAllFilesAccess)
            }
        }
        TrackActionItem(R.drawable.ic_folder, R.string.grant_subtitle_directory) {
            onIntent(PlayerIntent.PickDirectory)
        }
    }
    TrackActionItem(R.drawable.ic_subtitles, R.string.pick_local_subtitle) {
        onIntent(PlayerIntent.PickSubtitleFile)
    }
    TrackActionItem(R.drawable.ic_server, R.string.pick_lan_subtitle, onClick = onOpenRemoteSubtitle)
    state.notice?.let {
        Text(
            stringResource(it),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun ExternalSubtitleChoice(
    item: ExternalSubtitle,
    selected: Boolean,
    loaded: Boolean,
    sourceTag: String,
    onIntent: (PlayerIntent) -> Unit,
) {
    TrackChoice(
        title = item.displayName,
        selected = selected,
        supportingText = externalSubtitleMetadata(item.languageTag, item.displayName, sourceTag),
        onRemove = if (loaded) ({ onIntent(PlayerIntent.RemoveExternalSubtitle(item.key)) }) else null,
    ) {
        onIntent(PlayerIntent.Subtitle(item.key, item.displayName))
    }
}

private fun externalSubtitleMetadata(
    languageTag: String?,
    displayName: String,
    sourceTag: String,
): String? {
    val ext = displayName.substringAfterLast('.', "").takeIf { it != displayName }
    return TrackMetadataFormatter.formatExternalSubtitleMetadata(languageTag, ext, sourceTag)
}

@Composable
private fun TrackSectionTitle(@StringRes title: Int) {
    Text(
        text = stringResource(title),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).semantics { heading() },
    )
}

@Composable
private fun TrackActionItem(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(stringResource(label)) },
        leadingContent = { Icon(painterResource(icon), contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun TrackChoice(
    title: String,
    selected: Boolean,
    supportingText: String? = null,
    onRemove: (() -> Unit)? = null,
    select: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ListItem(
            headlineContent = { Text(title) },
            supportingContent = supportingText?.let { text -> { Text(text) } },
            leadingContent = { RadioButton(selected, onClick = null) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.weight(1f).selectable(selected, role = Role.RadioButton, onClick = select),
        )
        if (onRemove != null) {
            AccessibleIconButton(
                icon = R.drawable.ic_close,
                contentDescription = stringResource(R.string.remove_external_track, title),
                onClick = onRemove,
            )
        }
    }
}
