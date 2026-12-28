package com.unscientificjszhai.justplayer.ui.settings

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.di.ApplicationScope
import com.unscientificjszhai.justplayer.domain.model.AdvancedPlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ControlSettings
import com.unscientificjszhai.justplayer.domain.model.PlaybackSettings
import com.unscientificjszhai.justplayer.domain.model.SubtitleSettings
import com.unscientificjszhai.justplayer.domain.model.ThemeMode
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.domain.repository.WatchHistoryRepository
import com.unscientificjszhai.justplayer.player.plugin.PluginRuntimeCoordinator
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 保存设置页当前可展示的偏好及写入反馈。
 *
 * @property settings 当前已加载的设置，首次读取完成前为空。
 * @property enabledPluginCount 当前处于可用或使用中状态的第三方解码器插件数量。
 * @property writeFailed 最近一次保存设置是否失败。
 */
@Immutable
data class SettingsState(
    val settings: AppSettings? = null,
    val enabledPluginCount: Int = 0,
    val writeFailed: Boolean = false,
) : UiState

/** 描述用户希望修改或清理的全局设置。 */
sealed interface SettingsIntent : UiIntent {
    /**
     * 更新播放器手势及控制入口的全局偏好。
     *
     * @param change 根据当前控制设置构造替换值的变换。
     */
    class Controls(
        val change: (ControlSettings) -> ControlSettings,
    ) : SettingsIntent

    /**
     * 更新影响解码、音频处理或网络读取的高级选项。
     *
     * @param change 根据当前高级设置构造替换值的变换。
     */
    class Advanced(
        val change: (AdvancedPlaybackSettings) -> AdvancedPlaybackSettings,
    ) : SettingsIntent

    /**
     * 在最新全局设置上更新播放偏好。
     *
     * @param change 根据当前播放偏好构造下一份偏好的变换。
     */
    class Playback(
        val change: (PlaybackSettings) -> PlaybackSettings,
    ) : SettingsIntent

    /**
     * 更新外挂字幕加载、语言或显示偏好。
     *
     * @param change 根据当前字幕偏好构造替换值的变换。
     */
    class Subtitles(
        val change: (SubtitleSettings) -> SubtitleSettings,
    ) : SettingsIntent

    /** 清除观看进度记录，保留按媒体记住的其他选项。 */
    data object ClearHistory : SettingsIntent

    /** 应用回到前台或用户手动触发时对账已安装的解码器插件列表。 */
    data object RefreshPlugins : SettingsIntent

    /**
     * 切换应用的浅色、深色或跟随系统主题。
     *
     * @property mode 用户选择的主题模式。
     */
    data class SetTheme(
        val mode: ThemeMode,
    ) : SettingsIntent

    /**
     * 更改是否使用系统动态配色。
     *
     * @property enabled 为真时在支持的系统版本上使用动态配色。
     */
    data class UseDynamicColor(
        val enabled: Boolean,
    ) : SettingsIntent

    /**
     * 更改是否在本地文件夹视图中显示所有目录（包括空目录和包含 .nomedia 的目录）。
     *
     * @property enabled 为真时展示所有扫描到的目录入口。
     */
    data class ShowAllFolders(
        val enabled: Boolean,
    ) : SettingsIntent
}

/**
 * 观察持久化设置并处理页面发起的偏好更新与维护操作。
 *
 * @param repository 提供当前偏好并保存修改的仓库。
 * @param history 负责清除观看进度并保留其他按媒体设置的仓库。
 * @param pluginCoordinator 应用级解码器插件运行时协调器。
 * @param appScope 用于持久化设置修改的应用级作用域，防止退出设置页时取消写入。
 */
@HiltViewModel
class SettingsViewModel
    @Inject
    constructor(
        private val repository: SettingsRepository,
        private val history: WatchHistoryRepository,
        private val pluginCoordinator: PluginRuntimeCoordinator,
        @param:ApplicationScope private val appScope: CoroutineScope,
    ) : MviViewModel<SettingsState, SettingsIntent, UiEffect>(SettingsState()) {
        init {
            viewModelScope.launch {
                repository.settings.collect { loaded -> updateState { it.copy(settings = loaded) } }
            }
            viewModelScope.launch {
                pluginCoordinator.snapshot.collect { runtime ->
                    updateState { it.copy(enabledPluginCount = runtime.enabledCount) }
                }
            }
        }

        /**
         * 应用所选设置操作，并将保存结果反馈给页面。
         *
         * @param intent 用户选择的设置操作。
         */
        override fun dispatch(intent: SettingsIntent) {
            if (intent == SettingsIntent.RefreshPlugins) {
                appScope.launch { pluginCoordinator.refreshInstalledPlugins() }
                return
            }
            appScope.launch {
                try {
                    if (intent == SettingsIntent.ClearHistory) {
                        history.clearProgress()
                    } else {
                        repository.update { current ->
                            when (intent) {
                                is SettingsIntent.SetTheme -> {
                                    current.copy(appearance = current.appearance.copy(themeMode = intent.mode))
                                }

                                is SettingsIntent.UseDynamicColor -> {
                                    current.copy(
                                        appearance = current.appearance.copy(useDynamicColor = intent.enabled),
                                    )
                                }

                                is SettingsIntent.ShowAllFolders -> {
                                    current.copy(
                                        appearance = current.appearance.copy(showAllFolders = intent.enabled),
                                    )
                                }

                                is SettingsIntent.Controls -> {
                                    current.copy(control = intent.change(current.control))
                                }

                                is SettingsIntent.Advanced -> {
                                    current.copy(advanced = intent.change(current.advanced))
                                }

                                is SettingsIntent.Playback -> {
                                    current.copy(playback = intent.change(current.playback))
                                }

                                is SettingsIntent.Subtitles -> {
                                    current.copy(subtitle = intent.change(current.subtitle))
                                }

                                SettingsIntent.ClearHistory,
                                SettingsIntent.RefreshPlugins,
                                -> {
                                    current
                                }
                            }
                        }
                    }
                    updateState { it.copy(writeFailed = false) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    updateState { it.copy(writeFailed = true) }
                }
            }
        }
    }
