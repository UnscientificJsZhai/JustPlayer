package com.unscientificjszhai.justplayer.ui.settings

import androidx.compose.runtime.Immutable
import androidx.lifecycle.viewModelScope
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.ThemeMode
import com.unscientificjszhai.justplayer.domain.repository.SettingsRepository
import com.unscientificjszhai.justplayer.ui.common.mvi.MviViewModel
import com.unscientificjszhai.justplayer.ui.common.mvi.UiEffect
import com.unscientificjszhai.justplayer.ui.common.mvi.UiIntent
import com.unscientificjszhai.justplayer.ui.common.mvi.UiState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject

/**
 * 保存设置页当前可展示的偏好及写入反馈。
 *
 * @property settings 当前已加载的设置，首次读取完成前为空。
 * @property writeFailed 最近一次保存设置是否失败。
 */
@Immutable
data class SettingsState(
    val settings: AppSettings? = null,
    val writeFailed: Boolean = false,
) : UiState

/** 表示用户对全局主题模式或动态配色的修改。 */
sealed interface SettingsIntent : UiIntent {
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
}

/**
 * 观察已持久化的外观偏好，并把主题或动态配色的修改结果反馈给设置页。
 *
 * @param repository 提供当前偏好并保存修改的仓库。
 */
@HiltViewModel
class SettingsViewModel
    @Inject
    constructor(
        private val repository: SettingsRepository,
    ) : MviViewModel<SettingsState, SettingsIntent, UiEffect>(SettingsState()) {
        init {
            viewModelScope.launch {
                repository.settings.collect { loaded -> updateState { it.copy(settings = loaded) } }
            }
        }

        /**
         * 应用所选设置操作，并将保存结果反馈给页面。
         *
         * @param intent 用户选择的设置操作。
         */
        override fun dispatch(intent: SettingsIntent) {
            viewModelScope.launch {
                try {
                    repository.update { current ->
                        val appearance =
                            when (intent) {
                                is SettingsIntent.SetTheme -> current.appearance.copy(themeMode = intent.mode)
                                is SettingsIntent.UseDynamicColor -> current.appearance.copy(useDynamicColor = intent.enabled)
                            }
                        current.copy(appearance = appearance)
                    }
                    updateState { it.copy(writeFailed = false) }
                } catch (_: IOException) {
                    updateState { it.copy(writeFailed = true) }
                }
            }
        }
    }
