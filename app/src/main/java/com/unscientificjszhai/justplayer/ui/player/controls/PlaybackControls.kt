package com.unscientificjszhai.justplayer.ui.player.controls

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Immutable
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.EqualizerPreset
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.PlaylistItem
import com.unscientificjszhai.justplayer.domain.model.PlaylistSummary
import com.unscientificjszhai.justplayer.domain.model.RecentPlaybackBrightness
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import com.unscientificjszhai.justplayer.domain.repository.PlaybackSessionRecord
import com.unscientificjszhai.justplayer.domain.repository.PlaylistRepository
import com.unscientificjszhai.justplayer.domain.usecase.ResolveResumeActionUseCase
import com.unscientificjszhai.justplayer.player.engine.EqualizerManager
import com.unscientificjszhai.justplayer.player.engine.FrameStepDirection
import com.unscientificjszhai.justplayer.player.engine.FrameStepResult
import com.unscientificjszhai.justplayer.player.engine.HybridDecodePolicy
import com.unscientificjszhai.justplayer.player.engine.PlaybackSessionState
import com.unscientificjszhai.justplayer.player.engine.PlaybackStatus
import com.unscientificjszhai.justplayer.player.engine.PlayerEngine
import com.unscientificjszhai.justplayer.player.engine.UNITY_VOLUME_PERCENT
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

private const val SCREEN_BRIGHTNESS_FLOAT_KEY = "screen_brightness_float"
private const val MIN_WINDOW_BRIGHTNESS = 0.01f
private const val EXTERNAL_BRIGHTNESS_EPSILON = 0.005f
private const val UNFOCUSED_BRIGHTNESS_SETTLE_MS = 80L
private const val DEFAULT_SYSTEM_BRIGHTNESS_INT = 128
private const val MAX_SYSTEM_BRIGHTNESS_INT = 255
private const val MAX_SYSTEM_BRIGHTNESS_FLOAT = 255f
private const val UNLOCK_CONTROLS_TIMEOUT_MS = 5_000

/**
 * 读取系统当前的屏幕亮度值，优先使用线性浮点亮度，不可用时回退到整型系统亮度。
 *
 * @param resolver 用于查询系统设置的内容解析器。
 * @return 归一化到 `[0.01f, 1f]` 范围内的系统屏幕亮度。
 */
internal fun readSystemScreenBrightness(resolver: ContentResolver): Float {
    val floatValue = runCatching { Settings.System.getFloat(resolver, SCREEN_BRIGHTNESS_FLOAT_KEY) }.getOrNull()
    if (floatValue != null && !floatValue.isNaN() && floatValue in 0f..1f) {
        return floatValue.coerceIn(MIN_WINDOW_BRIGHTNESS, 1f)
    }
    return (readSystemScreenBrightnessInt(resolver) / MAX_SYSTEM_BRIGHTNESS_FLOAT).coerceIn(MIN_WINDOW_BRIGHTNESS, 1f)
}

private fun readSystemScreenBrightnessInt(resolver: ContentResolver): Int =
    Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, DEFAULT_SYSTEM_BRIGHTNESS_INT).coerceIn(
        1,
        MAX_SYSTEM_BRIGHTNESS_INT,
    )

/**
 * 读取当前输出设备上的系统媒体音量。
 * @param audio 设备音频服务。
 * @return 音量在当前设备音量范围内的百分比。
 */
internal fun systemMediaVolume(audio: AudioManager): Int {
    val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    return if (maximum > 0) {
        (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * UNITY_VOLUME_PERCENT.toFloat() / maximum).roundToInt()
    } else {
        0
    }
}

/** 记录用户在当前播放会话中主动切换的屏幕方向。 */
enum class SessionOrientation {
    LANDSCAPE,
    PORTRAIT,
}

private val CYCLE_SCALE_MODES =
    listOf(
        VideoScaleMode.BEST_FIT,
        VideoScaleMode.RATIO_16_9,
        VideoScaleMode.RATIO_4_3,
        VideoScaleMode.FIT_SCREEN,
    )

private const val MIN_ZOOM_FACTOR = 0.25f
private const val MAX_ZOOM_FACTOR = 4.0f

/**
 * 保存当前播放会话的控制层、音画调节、循环及队列状态。
 *
 * @property locked 是否锁住控制层以防误触。
 * @property visible 当前是否显示控制层或解锁入口。
 * @property inPip 是否正在系统画中画中显示。
 * @property hud 控制手势临时反馈的文本资源，未显示时为空。
 * @property scaleHudMode 切换画面比例时在中央 HUD 临时展示的比例模式，未展示时为空。
 * @property orientationLocked 当前是否锁定屏幕方向。
 * @property sessionOrientation 当前会话通过旋转按钮手动指定的横竖屏方向，为空时遵循全局偏好。
 * @property scale 当前视频缩放或宽高比模式。
 * @property zoom 当前视频画面的双指自由缩放倍率，默认 `1f`。
 * @property pinchingZoom 是否正处于双指缩放手势过程中。
 * @property speed 当前媒体确认生效的播放倍率。
 * @property timeStretching 倍速时是否保持原音调。
 * @property audioDelayUs 音轨相对于画面的延迟，单位为微秒。
 * @property subtitleDelayUs 字幕相对于画面的延迟，单位为微秒。
 * @property brightness 播放窗口显示的亮度，范围为零到一。
 * @property windowBrightness 当前窗口的亮度覆盖值，为空时跟随系统。
 * @property volume 系统媒体音量百分比。
 * @property loop 是否在当前媒体结束时重复播放。
 * @property a A–B 循环的起点毫秒位置，未标记时为空。
 * @property b A–B 循环的终点毫秒位置，未标记时为空。
 * @property sleepUntil 定时暂停的单调时钟截止时间，单位为毫秒，未设定时为空。
 * @property sleepMinutes 定时开始时选定的总分钟数，零表示未启用。
 * @property holdingDoubleSpeed 是否已开始长按加速，播放引擎可能尚未确认倍速。
 * @property stopAfterCurrent 当前视频自然结束后是否停止。
 * @property selectedPreset 当前选中的内置或自定义均衡器预设。
 * @property scrubPreviewMs 横向手势拖动预览的目标播放位置，未拖动时为空。
 * @property scrubDeltaMs 横向手势拖动相对于起跳点的有符号偏移，单位为毫秒。
 * @property frame 最近一次逐帧操作的结果。
 * @property frameStepEnabled 当前是否启用逐帧查看模式。
 * @property stepping 是否正在等待一次逐帧操作返回。
 * @property equalizer 当前均衡器曲线，为空表示关闭。
 * @property presets 可选择的引擎内置及自定义均衡器预设。
 * @property frequencies 均衡器各频段的中心频率，单位为 Hz。
 * @property playlists 已保存的播放列表摘要。
 * @property queue 当前选中列表中的有序条目。
 * @property itemId 当前条目标识，未在列表中选播时可为空。
 * @property queueId 当前选中的列表标识，未选列表时为空。
 * @property siblings 与当前视频位于同一目录的有序视频列表，未绑定队列时用于相邻切换。
 * @property currentMediaKey 当前正在播放或打开的媒体键，用于定位同目录列表中的位置。
 * @property message 控制操作反馈的字符串资源，无消息时为空。
 * @property info 当前媒体的信息面板文本。
 */
@Immutable
data class ControlState(
    val locked: Boolean = false,
    val visible: Boolean = true,
    val inPip: Boolean = false,
    val hud: Int? = null,
    val scaleHudMode: VideoScaleMode? = null,
    val orientationLocked: Boolean = false,
    val sessionOrientation: SessionOrientation? = null,
    val scale: VideoScaleMode = VideoScaleMode.BEST_FIT,
    val zoom: Float = 1f,
    val pinchingZoom: Boolean = false,
    val speed: Float = 1f,
    val timeStretching: Boolean = true,
    val audioDelayUs: Long = 0,
    val subtitleDelayUs: Long = 0,
    val brightness: Float? = null,
    val windowBrightness: Float? = null,
    val volume: Int = 100,
    val loop: Boolean = false,
    val a: Long? = null,
    val b: Long? = null,
    val sleepUntil: Long? = null,
    val sleepMinutes: Int = 0,
    val holdingDoubleSpeed: Boolean = false,
    val stopAfterCurrent: Boolean = false,
    val frame: FrameStepResult? = null,
    val frameStepEnabled: Boolean = false,
    val stepping: Boolean = false,
    val equalizer: EqualizerCurve? = null,
    val presets: List<EqualizerPreset> = emptyList(),
    val selectedPreset: EqualizerPreset? = null,
    val scrubPreviewMs: Long? = null,
    val scrubDeltaMs: Long = 0L,
    val frequencies: List<Float> = emptyList(),
    val playlists: List<PlaylistSummary> = emptyList(),
    val queue: List<PlaylistItem> = emptyList(),
    val itemId: Long? = null,
    val queueId: Long? = null,
    val siblings: List<MediaSource> = emptyList(),
    val currentMediaKey: String? = null,
    val message: Int? = null,
    val info: String = "",
) {
    /** 长按两倍速已生效，此时显示倍速提示并触发按键触感。 */
    val isHoldDoubleSpeedActive: Boolean
        get() = holdingDoubleSpeed && speed == 2f

    /** 按当前条目的主键寻找相邻视频，同一视频可在队列中出现多次。 */
    fun adjacentItem(offset: Int): PlaylistItem? {
        val index = queue.indexOfFirst { it.itemId == itemId }
        return if (index < 0) null else queue.getOrNull(index + offset)
    }

    /**
     * 按当前播放队列或同目录相邻媒体列表寻找相对偏移的视频来源。
     *
     * @param offset 有符号的条目偏移，上一项为 -1，下一项为 1。
     * @return 相邻的媒体来源；已到边界或无上下文列表时为空。
     */
    fun adjacentMedia(offset: Int): MediaSource? {
        if (queueId != null || itemId != null) {
            return adjacentItem(offset)?.source
        }
        val key = currentMediaKey ?: return null
        val index = siblings.indexOfFirst { it.mediaKey == key }
        return if (index < 0) null else siblings.getOrNull(index + offset)
    }
}

/** 表示当前媒体控制层、手势或选项面板提交的命令。 */
sealed interface ControlAction {
    /** 切换控制层的可见性，锁定时仅临时显示解锁入口。 */
    data object ToggleVisible : ControlAction

    /**
     * 显式设定控制层或锁屏解锁入口的可见状态，供双击手势在确认第二击后无闪烁还原首击切换。
     *
     * @property visible 为真时显示控制层（锁定时唤出临时解锁入口），为假时隐藏。
     */
    data class SetVisible(
        val visible: Boolean,
    ) : ControlAction

    /** 锁定或解锁当前媒体的触控操作。 */
    data object ToggleLock : ControlAction

    /** 切换对当前屏幕方向的锁定。 */
    data object ToggleOrientation : ControlAction

    /**
     * 选择视频的缩放或固定宽高比。
     *
     * @property mode 要应用的画面显示模式。
     */
    data class Scale(
        val mode: VideoScaleMode,
    ) : ControlAction

    /** 在原始比例、16:9、4:3 与拉伸到屏幕比例之间循环切换。 */
    data object CycleScale : ControlAction

    /**
     * 更新视频画面的双指自由缩放倍率。
     *
     * @property factor 目标缩放倍率。
     * @property pinching 是否仍处于双指缩放手势过程中。
     */
    data class Zoom(
        val factor: Float,
        val pinching: Boolean,
    ) : ControlAction

    /**
     * 在横屏与竖屏之间切换当前播放会话的屏幕方向。
     *
     * @property currentlyLandscape 触发旋转时当前窗口是否处于横屏。
     */
    data class RotateScreen(
        val currentlyLandscape: Boolean,
    ) : ControlAction

    /**
     * 在暂停的媒体上向前或向后移动一帧。
     *
     * @property direction 相对当前呈现帧的步进方向。
     */
    data class Step(
        val direction: FrameStepDirection,
    ) : ControlAction

    /** 开启或关闭逐帧查看模式。 */
    data object ToggleFrameStepMode : ControlAction

    /**
     * 改变当前媒体的播放速率。
     *
     * @property value 相对于原速的倍率。
     * @property persist 是否按用户偏好记忆本次倍率。
     */
    data class Speed(
        val value: Float,
        val persist: Boolean = true,
    ) : ControlAction

    /**
     * 开始或结束按住画面时的临时两倍速播放。
     *
     * @property active 为真时开始，为假时恢复按住之前的播放速度。
     */
    data class HoldDoubleSpeed(
        val active: Boolean,
    ) : ControlAction

    /**
     * 设置音轨和画面的时间偏移。
     *
     * @property us 音频延迟，单位为微秒，零表示清除偏移。
     */
    data class AudioDelay(
        val us: Long,
    ) : ControlAction

    /**
     * 设置字幕相对于画面的时间偏移。
     *
     * @property us 字幕延迟，单位为微秒，零表示清除偏移。
     */
    data class SubtitleDelay(
        val us: Long,
    ) : ControlAction

    /**
     * 调整系统媒体音量。
     *
     * @property percent 目标音量百分比，范围为零到一百。
     */
    data class Volume(
        val percent: Int,
    ) : ControlAction

    /**
     * 调整当前播放窗口的亮度。
     *
     * @property value 目标相对亮度，零最暗，一最亮。
     */
    data class Brightness(
        val value: Float,
    ) : ControlAction

    /**
     * 切换此片倍速播放时的音调保持。
     *
     * @property enabled 是否保留原音调。
     */
    data class TimeStretch(
        val enabled: Boolean,
    ) : ControlAction

    /** 当前视频自然结束时停止，优先于单片循环、A–B 循环和列表续播。 */
    data object SleepAfterCurrent : ControlAction

    /** 切换当前视频的单片循环。 */
    data object ToggleLoop : ControlAction

    /**
     * 用当前进度标记指定端点，已有标记时清除它。
     *
     * @property point 要操作的 A 点或 B 点。
     */
    data class LoopMarker(
        val point: LoopPoint,
    ) : ControlAction

    /**
     * 设置定时暂停或取消正在等待的定时器。
     *
     * @property minutes 距离暂停的分钟数，非正值表示取消。
     */
    data class Sleep(
        val minutes: Int,
    ) : ControlAction

    /**
     * 更新当前播放会话的均衡器曲线。
     *
     * @property curve 待应用的增益曲线，为空时关闭均衡器。
     * @property preset 选择预设时的完整标识，手工调节时为空。
     */
    data class Equalize(
        val curve: EqualizerCurve?,
        val preset: EqualizerPreset? = null,
    ) : ControlAction

    /**
     * 保存可供以后再次选择的均衡器预设。
     *
     * @property name 用户提供的预设名称。
     * @property curve 要保存的前置增益与各频段增益。
     */
    data class SavePreset(
        val name: String,
        val curve: EqualizerCurve,
    ) : ControlAction

    /**
     * 删除用户保存的自定义均衡器预设。
     *
     * @property name 要删除的预设名称。
     */
    data class DeletePreset(
        val name: String,
    ) : ControlAction

    /**
     * 更新横向手势拖动过程中的目标时间预览，松手或取消时传入空值清除。
     *
     * @property targetMs 实时预览的目标媒体位置，单位为毫秒，空值表示退出预览。
     * @property deltaMs 相对于拖动起点的时间偏移，单位为毫秒。
     */
    data class ScrubPreview(
        val targetMs: Long?,
        val deltaMs: Long = 0L,
    ) : ControlAction

    /**
     * 创建播放列表并将当前媒体作为首个条目加入。
     *
     * @property name 用户输入的列表名称。
     */
    data class NewPlaylist(
        val name: String,
    ) : ControlAction

    /**
     * 将当前媒体追加到已有列表。
     *
     * @property id 目标播放列表的标识。
     */
    data class AddToPlaylist(
        val id: Long,
    ) : ControlAction

    /**
     * 载入指定播放列表的条目供选择播放。
     *
     * @property id 需要观察的播放列表标识。
     */
    data class Queue(
        val id: Long,
    ) : ControlAction

    /**
     * 切换到当前队列中的指定条目。
     *
     * @property item 包含媒体来源及顺序信息的条目。
     */
    data class PlayItem(
        val item: PlaylistItem,
    ) : ControlAction

    /**
     * 重命名指定播放列表。
     *
     * @property id 目标播放列表的标识。
     * @property name 新的列表名称。
     */
    data class RenamePlaylist(
        val id: Long,
        val name: String,
    ) : ControlAction

    /**
     * 删除指定播放列表及其全部条目。
     *
     * @property id 待删除的播放列表标识。
     */
    data class DeletePlaylist(
        val id: Long,
    ) : ControlAction

    /**
     * 从所属播放列表移除指定条目。
     *
     * @property itemId 待移除条目的标识。
     */
    data class RemovePlaylistItem(
        val itemId: Long,
    ) : ControlAction

    /**
     * 将当前队列条目调整到新的下标位置。
     *
     * @property playlistId 正在编辑的列表标识。
     * @property itemId 待移动条目的标识。
     * @property newIndex 目标零起始位置。
     */
    data class MovePlaylistItem(
        val playlistId: Long,
        val itemId: Long,
        val newIndex: Int,
    ) : ControlAction

    /**
     * 相对于当前队列条目切换视频。
     *
     * @property step 有符号的条目偏移，上一项为 -1，下一项为 1。
     */
    data class Move(
        val step: Int,
    ) : ControlAction

    /**
     * 仅为当前打开的视频会话临时切换解码模式，不修改全局设置。
     *
     * @property mode 当前视频会话期望采用的解码模式。
     */
    data class SessionDecodeMode(
        val mode: VideoDecodeMode,
    ) : ControlAction

    /**
     * 仅为当前打开的媒体会话临时切换音频解码器，不修改全局设置，切换媒体自动清零。
     *
     * @property backendKey 目标音频后端键（空值表示跟随全局策略）。
     */
    data class SessionAudioDecoder(
        val backendKey: String?,
    ) : ControlAction

    /**
     * 仅为当前打开的媒体会话临时切换视频解码器（含 8 位视频插件），不修改全局设置，切换媒体自动清零。
     *
     * @property backendKey 目标视频后端键（空值表示跟随全局策略）。
     */
    data class SessionVideoDecoder(
        val backendKey: String?,
    ) : ControlAction

    /** 从引擎刷新当前媒体的格式和轨道说明。 */
    data object MediaInfo : ControlAction

    /** 临时显示解锁入口以响应锁定状态下的操作。 */
    data object ShowLocked : ControlAction

    /**
     * 将最新的全局应用偏好同步到当前播放控制会话。
     *
     * @property preferences 最新的全局设置快照。
     */
    data class UpdateSettings(
        val preferences: AppSettings,
    ) : ControlAction

    /**
     * 同步当前应用进程是否持有窗口焦点，用于在下拉系统通知栏期间释放并检测系统亮度调整。
     *
     * @property focused 应用内任一窗口（含面板或对话框）持有焦点时为真，焦点让给系统通知栏等外部窗口时为假。
     */
    data class AppWindowFocusChanged(
        val focused: Boolean,
    ) : ControlAction
}

/**
 * 播放控制动作中由当前会话或持久化层执行的操作。
 *
 * @property mediaChanged 向播放器请求切换到指定媒体来源。
 * @property reopenForLoop 引擎无法原位循环时，以当前媒体的控制设置从头重新打开。
 * @property pauseAndSave 定时结束时暂停并保存观看位置。
 * @property rememberAudio 保存当前媒体的音频延迟微秒值。
 * @property rememberSpeed 保存当前媒体的播放倍率。
 * @property rememberBrightness 保存或清除应用内最近使用的亮度，传入空值时清除记忆。
 * @property showToast 请求以系统 Toast 展示一次性提示文案资源。
 */
data class PlaybackControlCallbacks(
    val mediaChanged: (MediaSource) -> Unit,
    val reopenForLoop: () -> Unit,
    val pauseAndSave: () -> Unit,
    val rememberAudio: (Long) -> Unit,
    val rememberSpeed: (Float) -> Unit,
    val rememberBrightness: (RecentPlaybackBrightness?) -> Unit,
    val showToast: (Int) -> Unit = {},
)

/**
 * 抽象系统音量、屏幕亮度、无障碍超时及系统设置监听，便于在纯 JVM 单元测试中替换。
 */
internal interface SystemControlGateway {
    /**
     * 读取归一化到 `[0.01f, 1f]` 范围内的系统屏幕亮度。
     *
     * @return 当前系统屏幕浮点亮度值。
     */
    fun readBrightnessFloat(): Float

    /**
     * 读取整型系统屏幕亮度值。
     *
     * @return 范围在 `[1, 255]` 内的整型系统亮度。
     */
    fun readBrightnessInt(): Int

    /**
     * 读取当前输出设备的系统媒体音量百分比。
     *
     * @return 范围在 `0..100` 内的媒体音量百分比。
     */
    fun readMediaVolumePercent(): Int

    /**
     * 设置当前输出设备的系统媒体音量百分比。
     *
     * @param percent 目标音量百分比，范围为 `0..100`。
     */
    fun setMediaVolumePercent(percent: Int)

    /**
     * 返回锁屏状态下临时解锁入口的建议展示超时。
     *
     * @return 结合无障碍设置计算得到的超时时长，单位为毫秒。
     */
    fun recommendedUnlockTimeoutMs(): Long

    /**
     * 监听系统亮度或音量等系统设置变更事件。
     *
     * @return 每次系统设置变更时发出的通知流。
     */
    fun observeSystemSettingsChanges(): Flow<Unit>
}

/**
 * 基于 Android 系统服务的 [SystemControlGateway] 默认实现，负责读写亮度、媒体音量及监听设置变更。
 *
 * @param context 用于获取音频、无障碍服务与内容解析器的上下文。
 */
private class AndroidSystemControlGateway(
    context: Context,
) : SystemControlGateway {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val accessibility = context.getSystemService(AccessibilityManager::class.java)
    private val resolver = context.contentResolver

    override fun readBrightnessFloat(): Float = readSystemScreenBrightness(resolver)

    override fun readBrightnessInt(): Int = readSystemScreenBrightnessInt(resolver)

    override fun readMediaVolumePercent(): Int = systemMediaVolume(audio)

    override fun setMediaVolumePercent(percent: Int) {
        val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (!audio.isVolumeFixed) {
            audio.setStreamVolume(
                AudioManager.STREAM_MUSIC,
                (percent * maximum / UNITY_VOLUME_PERCENT.toFloat()).roundToInt(),
                0,
            )
        }
    }

    override fun recommendedUnlockTimeoutMs(): Long =
        accessibility
            ?.getRecommendedTimeoutMillis(UNLOCK_CONTROLS_TIMEOUT_MS, AccessibilityManager.FLAG_CONTENT_CONTROLS)
            ?.toLong()
            ?.coerceAtLeast(UNLOCK_CONTROLS_TIMEOUT_MS.toLong())
            ?: UNLOCK_CONTROLS_TIMEOUT_MS.toLong()

    override fun observeSystemSettingsChanges(): Flow<Unit> =
        callbackFlow {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    trySend(Unit)
                }
            }
            resolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer)
            trySend(Unit)
            awaitClose { resolver.unregisterContentObserver(observer) }
        }
}

/**
 * 将当前会话的设置面板和手势操作应用到引擎，并协调循环、定时器及播放列表。
 *
 * @param system 提供系统媒体音量、屏幕亮度与无障碍超时的网关。
 * @param engine 接受音画调节、定位及逐帧命令的引擎。
 * @param library 存取播放列表和条目的仓库。
 * @param equalizers 管理原生及自定义均衡器预设。
 * @param scope 绑定当前播放会话的异步任务与定时器。
 * @param callbacks 交给播放会话处理的媒体切换、保存和记忆操作。
 * @param elapsedRealtime 睡眠定时器使用的单调时钟，返回自开机以来的毫秒数。
 */
@Suppress("LargeClass") // 集中维护单次播放会话的手势、循环、睡眠定时与队列状态机。
class PlaybackControls internal constructor(
    private val system: SystemControlGateway,
    private val engine: PlayerEngine,
    private val library: PlaylistRepository,
    private val equalizers: EqualizerManager,
    private val scope: CoroutineScope,
    private val callbacks: PlaybackControlCallbacks,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
) {
    /**
     * 使用 Android 上下文创建默认系统网关的播放控制器。
     *
     * @param context 用于读取系统媒体音量和屏幕亮度的上下文。
     * @param engine 接受音画调节、定位及逐帧命令的引擎。
     * @param library 存取播放列表和条目的仓库。
     * @param equalizers 管理原生及自定义均衡器预设。
     * @param scope 绑定当前播放会话的异步任务与定时器。
     * @param callbacks 交给播放会话处理的媒体切换、保存和记忆操作。
     * @param elapsedRealtime 睡眠定时器使用的单调时钟，返回自开机以来的毫秒数。
     */
    constructor(
        context: Context,
        engine: PlayerEngine,
        library: PlaylistRepository,
        equalizers: EqualizerManager,
        scope: CoroutineScope,
        callbacks: PlaybackControlCallbacks,
        elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    ) : this(
        system = AndroidSystemControlGateway(context),
        engine = engine,
        library = library,
        equalizers = equalizers,
        scope = scope,
        callbacks = callbacks,
        elapsedRealtime = elapsedRealtime,
    )

    private val mutable = MutableStateFlow(ControlState())
    val state = mutable.asStateFlow()
    private var settings = AppSettings()
    private var source: MediaSource? = null
    private var builtIns: List<EqualizerPreset> = emptyList()
    private var custom: List<EqualizerPreset> = emptyList()
    private var hideHud: Job? = null
    private var frameRequest = 0L
    private var selectedVideoTrackId: String? = null
    private var sleep: Job? = null
    private var speedChange: Job? = null
    private var speedBeforeHold: Float? = null
    private var queue: Job? = null
    private var hideUnlock: Job? = null
    private val ab = AbLoopController()
    private var selectingQueueItem: Long? = null
    private var brightnessRestored = false
    private var inactiveBrightness: RecentPlaybackBrightness? = null
    private var brightnessWrite: Job? = null
    private var appWindowFocused = true
    private var settlingUnfocusedBrightness = false
    private var focusSettleJob: Job? = null
    private var baselineSystemBrightness = system.readBrightnessFloat()
    private var baselineSystemBrightnessInt = system.readBrightnessInt()

    init {
        refreshSystemLevels()
        scope.launch {
            system.observeSystemSettingsChanges().collect { onSystemSettingsChanged() }
        }
        scope.launch { library.playlists.collect { rows -> change { it.copy(playlists = rows) } } }
        scope.launch {
            equalizers.customPresets.collect { rows ->
                custom = rows
                change { it.copy(presets = builtIns + rows) }
            }
        }
    }

    /**
     * 打开媒体时应用已记住的控制偏好，重新打开同一版本时保留当前会话的临时设置。
     *
     * @param record 当前媒体对应的观看记录、签名和逐片偏好。
     * @param preferences 此次打开媒体采用的全局偏好。
     * @param siblings 与当前媒体位于同一目录的有序视频列表。
     */
    fun opened(
        record: PlaybackSessionRecord,
        preferences: AppSettings,
        siblings: List<MediaSource> = emptyList(),
    ) {
        frameRequest++
        selectedVideoTrackId = null
        val previous = source
        source = record.source
        settings = preferences
        if (!brightnessRestored) {
            brightnessRestored = true
            if (state.value.windowBrightness == null) {
                val level = preferences.playback.recentBrightness?.valueAt(System.currentTimeMillis())
                if (level != null) change { it.copy(brightness = level, windowBrightness = level) }
            }
        }
        if (previous?.mediaKey == record.source.mediaKey &&
            !ResolveResumeActionUseCase.replaced(previous.signature, record.source.signature)
        ) {
            holdDoubleSpeed(false)
            change {
                it.copy(
                    frame = null,
                    frameStepEnabled = false,
                    stepping = false,
                    siblings = siblings,
                    currentMediaKey = record.source.mediaKey,
                )
            }
            return
        }
        ab.clear()
        speedChange?.cancel()
        val memory = record.memory
        val speed = memory.playbackSpeed.takeIf { settings.playback.rememberPlaybackSpeedPerMedia } ?: 1f
        val audioDelay = memory.audioDelayUs.takeIf { settings.playback.rememberAudioDelayPerMedia } ?: 0
        builtIns = equalizers.builtInPresets()
        speedBeforeHold = null
        change {
            it.copy(
                speed = 1f,
                holdingDoubleSpeed = false,
                timeStretching = preferences.advanced.timeStretchingAudio,
                stopAfterCurrent = false,
                selectedPreset = null,
                scrubPreviewMs = null,
                scrubDeltaMs = 0L,
                audioDelayUs = audioDelay,
                subtitleDelayUs = 0,
                scale = VideoScaleMode.BEST_FIT,
                zoom = 1f,
                pinchingZoom = false,
                scaleHudMode = null,
                orientationLocked = false,
                frame = null,
                frameStepEnabled = false,
                stepping = false,
                equalizer = null,
                presets = builtIns + custom,
                frequencies = equalizers.bandFrequenciesHz(),
                a = null,
                b = null,
                loop = false,
                siblings = siblings,
                currentMediaKey = record.source.mediaKey,
            )
        }
        if (speed != 1f) applySpeed(speed, persist = false)
        engine.setAudioDelay(audioDelay)
        engine.setZoom(1f)
    }

    private fun applyUpdatedSettings(preferences: AppSettings) {
        val previous = settings
        settings = preferences
        if (previous.advanced.timeStretchingAudio != preferences.advanced.timeStretchingAudio) {
            change { it.copy(timeStretching = preferences.advanced.timeStretchingAudio) }
        }
    }

    /**
     * 根据引擎回报的状态更新逐帧显示，并在 A–B 区间结尾触发回跳。
     *
     * @param playback 最新播放状态及当前位置。
     */
    fun onPlayback(playback: PlaybackSessionState) {
        if (expireSleepTimer()) return
        if (playback.status == PlaybackStatus.COMPLETED || playback.status == PlaybackStatus.PAUSED) holdDoubleSpeed(false)
        val videoTrackId = playback.videoTracks.firstOrNull { it.selected }?.id
        val videoTrackChanged = videoTrackId != null && selectedVideoTrackId != null && videoTrackId != selectedVideoTrackId
        // 原生切换可能暂时没有选中轨道，保留上次确认的标识用于比较。
        if (videoTrackId != null) selectedVideoTrackId = videoTrackId
        val control = state.value
        val leavingFramePreview = (control.frame != null || control.frameStepEnabled) && playback.status == PlaybackStatus.PLAYING
        if (videoTrackChanged || (leavingFramePreview && !control.stepping)) {
            resetFrame(keepMode = false)
        }
        if (playback.status != PlaybackStatus.PLAYING || control.stopAfterCurrent) return
        ab.seekTarget(playback.positionMs)?.let { engine.seek(it, precise = true) }
    }

    /**
     * 在文件播放结束时重新打开当前媒体或进入播放列表下一项。
     *
     * @return 已安排单片循环或成功切换条目时为真。
     */
    fun nextAtEnd(): Boolean {
        if (state.value.stopAfterCurrent) {
            change { it.copy(stopAfterCurrent = false) }
            return false
        }
        if (state.value.loop) {
            if (engine.restart()) return true
            callbacks.reopenForLoop()
            return true
        }
        if (state.value.queueId == null && state.value.itemId == null) return false
        return move(1)
    }

    /**
     * 清除上次逐帧操作留下的结果显示，可按需保留逐帧查看模式开关。
     *
     * @param keepMode 为真时保留当前已开启的逐帧查看模式，仅重置帧结果。
     */
    fun resetFrame(keepMode: Boolean = false) {
        frameRequest++
        change { it.copy(frame = null, frameStepEnabled = keepMode && it.frameStepEnabled, stepping = false) }
    }

    /**
     * 更新控制层对系统画中画状态的记录。
     *
     * @param active 当前是否处于画中画。
     */
    fun pip(active: Boolean) = change { it.copy(inPip = active) }

    /** 记录本次窗口亮度，在离开播放页或进入后台时开始计算有效期。 */
    fun onWindowInactive() {
        if (inactiveBrightness != null) return
        brightnessWrite?.cancel()
        val level = state.value.windowBrightness ?: return
        val recent = RecentPlaybackBrightness(level, System.currentTimeMillis())
        inactiveBrightness = recent
        callbacks.rememberBrightness(recent)
    }

    /** 恢复窗口交互，清除过期亮度，并补处理在后台到期的睡眠定时。 */
    fun onWindowActive() {
        val recent = inactiveBrightness
        inactiveBrightness = null
        if (recent != null && recent.valueAt(System.currentTimeMillis()) == null) change { it.copy(windowBrightness = null) }
        refreshSystemLevels()
        expireSleepTimer()
    }

    private fun refreshSystemLevels() {
        val brightness = system.readBrightnessFloat()
        val volume = system.readMediaVolumePercent()
        baselineSystemBrightness = brightness
        baselineSystemBrightnessInt = system.readBrightnessInt()
        change { it.copy(brightness = it.windowBrightness ?: brightness, volume = volume) }
    }

    private fun onSystemSettingsChanged() {
        val sysFloat = system.readBrightnessFloat()
        val sysInt = system.readBrightnessInt()
        val volume = system.readMediaVolumePercent()
        val changed = isSystemBrightnessChanged(sysFloat, sysInt)
        val externalChange =
            changed &&
                (
                    (appWindowFocused && state.value.windowBrightness != null) ||
                        (!appWindowFocused && !settlingUnfocusedBrightness)
                )
        if (externalChange) {
            baselineSystemBrightness = sysFloat
            baselineSystemBrightnessInt = sysInt
            clearWindowBrightnessOverride(sysFloat, volume)
            return
        }
        if (!settlingUnfocusedBrightness) {
            baselineSystemBrightness = sysFloat
            baselineSystemBrightnessInt = sysInt
        }
        change { it.copy(brightness = it.windowBrightness ?: sysFloat, volume = volume) }
    }

    private fun handleAppWindowFocusChanged(focused: Boolean) {
        if (!focused) {
            appWindowFocused = false
            settlingUnfocusedBrightness = true
            focusSettleJob?.cancel()
            focusSettleJob =
                scope.launch {
                    delay(UNFOCUSED_BRIGHTNESS_SETTLE_MS.milliseconds)
                    if (!appWindowFocused) {
                        baselineSystemBrightness = system.readBrightnessFloat()
                        baselineSystemBrightnessInt = system.readBrightnessInt()
                        settlingUnfocusedBrightness = false
                    }
                }
            return
        }
        val wasUnfocused = !appWindowFocused
        val wasSettling = settlingUnfocusedBrightness
        focusSettleJob?.cancel()
        focusSettleJob = null
        appWindowFocused = true
        settlingUnfocusedBrightness = false
        val sysFloat = system.readBrightnessFloat()
        val sysInt = system.readBrightnessInt()
        val changedWhileUnfocused = wasUnfocused && !wasSettling && isSystemBrightnessChanged(sysFloat, sysInt)
        baselineSystemBrightness = sysFloat
        baselineSystemBrightnessInt = sysInt
        if (changedWhileUnfocused) {
            clearWindowBrightnessOverride(sysFloat)
        } else {
            change { it.copy(brightness = it.windowBrightness ?: sysFloat, volume = system.readMediaVolumePercent()) }
        }
    }

    private fun isSystemBrightnessChanged(
        sysFloat: Float,
        sysInt: Int,
    ): Boolean = abs(sysFloat - baselineSystemBrightness) > EXTERNAL_BRIGHTNESS_EPSILON || sysInt != baselineSystemBrightnessInt

    private fun clearWindowBrightnessOverride(
        systemBrightness: Float,
        volume: Int = system.readMediaVolumePercent(),
    ) {
        brightnessWrite?.cancel()
        inactiveBrightness = null
        change { it.copy(brightness = systemBrightness, windowBrightness = null, volume = volume) }
        callbacks.rememberBrightness(null)
    }

    private fun change(block: (ControlState) -> ControlState) = mutable.update(block)

    private fun allowedWhileLocked(action: ControlAction): Boolean =
        when (action) {
            ControlAction.ToggleLock,
            ControlAction.ToggleVisible,
            ControlAction.ShowLocked,
            ControlAction.HoldDoubleSpeed(false),
            is ControlAction.SetVisible,
            is ControlAction.UpdateSettings,
            is ControlAction.AppWindowFocusChanged,
            -> true

            else -> false
        }

    /**
     * 根据屏幕锁定状态及用户偏好执行当前会话的控制命令。
     *
     * @param action 要执行的面板或手势操作。
     */
    fun dispatch(action: ControlAction) {
        if (state.value.locked && !allowedWhileLocked(action)) {
            return
        }
        when (action) {
            ControlAction.ToggleVisible -> toggleVisibility()

            is ControlAction.SetVisible -> setVisibility(action)

            ControlAction.ToggleLock -> {
                holdDoubleSpeed(false)
                hideUnlock?.cancel()
                change { it.copy(locked = !it.locked, visible = it.locked, message = null) }
            }

            ControlAction.ShowLocked -> showUnlock()

            ControlAction.ToggleOrientation -> change { it.copy(orientationLocked = !it.orientationLocked) }

            is ControlAction.Scale -> {
                engine.setZoom(1f)
                engine.setScale(action.mode)
                change { it.copy(scale = action.mode, zoom = 1f, pinchingZoom = false, scaleHudMode = null) }
            }

            ControlAction.CycleScale -> cycleScale()

            is ControlAction.Zoom -> changeZoom(action)

            is ControlAction.RotateScreen -> {
                val next = if (action.currentlyLandscape) SessionOrientation.PORTRAIT else SessionOrientation.LANDSCAPE
                change { it.copy(sessionOrientation = next, orientationLocked = false) }
            }

            is ControlAction.Speed -> {
                speedBeforeHold = null
                change { it.copy(holdingDoubleSpeed = false) }
                applySpeed(action.value, action.persist && settings.playback.rememberPlaybackSpeedPerMedia)
            }

            is ControlAction.HoldDoubleSpeed -> holdDoubleSpeed(action.active)

            is ControlAction.TimeStretch -> changeTimeStretch(action)

            is ControlAction.AudioDelay -> changeAudioDelay(action)

            is ControlAction.SubtitleDelay -> {
                engine.setSubtitleDelay(action.us)
                change { it.copy(subtitleDelayUs = action.us) }
            }

            is ControlAction.Volume -> volume(action.percent)

            is ControlAction.Brightness -> changeBrightness(action)

            ControlAction.ToggleLoop -> change { it.copy(loop = !it.loop) }

            is ControlAction.LoopMarker -> toggleLoopPoint(action.point)

            ControlAction.SleepAfterCurrent -> {
                sleep?.cancel()
                change { it.copy(stopAfterCurrent = true, sleepUntil = null, sleepMinutes = 0) }
            }

            is ControlAction.Sleep -> scheduleSleep(action)

            is ControlAction.Equalize -> {
                engine.setEqualizer(action.curve)
                change { it.copy(equalizer = action.curve, selectedPreset = action.preset) }
            }

            is ControlAction.SavePreset -> savePreset(action)

            is ControlAction.DeletePreset -> deletePreset(action)

            is ControlAction.ScrubPreview -> {
                if (action.targetMs != null) {
                    engine.previewScrub(action.targetMs)
                } else {
                    engine.endScrub()
                }
                change { it.copy(scrubPreviewMs = action.targetMs, scrubDeltaMs = action.deltaMs) }
            }

            is ControlAction.NewPlaylist -> createPlaylist(action)

            is ControlAction.AddToPlaylist -> addToPlaylist(action)

            is ControlAction.Queue -> observeQueue(action.id, null)

            is ControlAction.RenamePlaylist -> edit { library.rename(action.id, action.name) }

            is ControlAction.DeletePlaylist -> deletePlaylist(action)

            is ControlAction.RemovePlaylistItem -> removePlaylistItem(action)

            is ControlAction.MovePlaylistItem -> edit { library.moveItem(action.playlistId, action.itemId, action.newIndex) }

            is ControlAction.PlayItem -> playItem(action.item)

            is ControlAction.Move -> move(action.step)

            is ControlAction.SessionDecodeMode -> changeSessionDecodeMode(action.mode)

            is ControlAction.SessionAudioDecoder -> changeSessionAudioDecoder(action.backendKey)
            is ControlAction.SessionVideoDecoder -> changeSessionVideoDecoder(action.backendKey)

            ControlAction.MediaInfo -> change { it.copy(info = engine.mediaInfo()) }

            is ControlAction.Step -> step(action.direction)

            ControlAction.ToggleFrameStepMode -> toggleFrameStepMode()

            is ControlAction.UpdateSettings -> applyUpdatedSettings(action.preferences)

            is ControlAction.AppWindowFocusChanged -> handleAppWindowFocusChanged(action.focused)
        }
    }

    private fun toggleVisibility() {
        if (state.value.locked) {
            showUnlock()
        } else {
            change { it.copy(visible = !it.visible) }
        }
    }

    private fun setVisibility(action: ControlAction.SetVisible) {
        if (state.value.locked) {
            if (action.visible) {
                showUnlock()
            } else {
                hideUnlock?.cancel()
                change { it.copy(visible = false) }
            }
        } else {
            change { it.copy(visible = action.visible) }
        }
    }

    private fun changeTimeStretch(action: ControlAction.TimeStretch) {
        if (engine.setTimeStretching(action.enabled)) {
            change { it.copy(timeStretching = action.enabled, message = null) }
        } else {
            change { it.copy(message = R.string.time_stretch_unavailable) }
        }
    }

    private fun changeSessionDecodeMode(mode: VideoDecodeMode?) {
        val playback = engine.state.value
        if (!HybridDecodePolicy.canRebuildSessionAtPosition(playback.canResume, playback.positionMs)) return
        if (state.value.frame != null) {
            resetFrame(keepMode = state.value.frameStepEnabled)
        }
        engine.setSessionDecodeMode(mode)
    }

    private fun changeSessionAudioDecoder(backendKey: String?) {
        val playback = engine.state.value
        if (!HybridDecodePolicy.canRebuildSessionAtPosition(playback.canResume, playback.positionMs)) {
            change { it.copy(message = R.string.session_audio_decoder_unavailable_sequential) }
            return
        }
        val applied = engine.setSessionAudioBackend(backendKey)
        if (!applied) {
            change { it.copy(message = R.string.session_audio_decoder_unavailable_sequential) }
        } else {
            change { it.copy(message = null) }
        }
    }

    private fun changeSessionVideoDecoder(backendKey: String?) {
        val playback = engine.state.value
        if (!HybridDecodePolicy.canRebuildSessionAtPosition(playback.canResume, playback.positionMs)) {
            change { it.copy(message = R.string.session_video_decoder_unavailable_sequential) }
            return
        }
        if (state.value.frame != null) {
            resetFrame(keepMode = state.value.frameStepEnabled)
        }
        val applied = engine.setSessionVideoBackend(backendKey)
        if (!applied) {
            change { it.copy(message = R.string.session_video_decoder_unavailable_sequential) }
        } else {
            change { it.copy(message = null) }
        }
    }

    private fun changeAudioDelay(action: ControlAction.AudioDelay) {
        engine.setAudioDelay(action.us)
        change { it.copy(audioDelayUs = action.us) }
        if (settings.playback.rememberAudioDelayPerMedia) callbacks.rememberAudio(action.us)
    }

    private fun changeBrightness(action: ControlAction.Brightness) {
        val level = action.value.coerceIn(MIN_WINDOW_BRIGHTNESS, 1f)
        baselineSystemBrightness = system.readBrightnessFloat()
        baselineSystemBrightnessInt = system.readBrightnessInt()
        change { it.copy(brightness = level, windowBrightness = level) }
        brightnessWrite?.cancel()
        brightnessWrite = scope.launch {
            delay(350.milliseconds)
            callbacks.rememberBrightness(RecentPlaybackBrightness(level, System.currentTimeMillis()))
        }
        feedback(R.string.brightness_value)
    }

    private fun toggleLoopPoint(point: LoopPoint) {
        val playback = engine.state.value
        if (!playback.seekable) return
        val position = (state.value.frame as? FrameStepResult.Success)?.presentedPtsUs?.div(1000) ?: playback.positionMs
        val marked = ab.toggle(point, position)
        change { current ->
            current.copy(
                a = ab.start,
                b = ab.end,
                message = current.message.takeUnless { it == R.string.ab_order },
            )
        }
        if (!marked) {
            callbacks.showToast(R.string.ab_order)
        }
    }

    private fun scheduleSleep(action: ControlAction.Sleep) {
        sleep?.cancel()
        val until = if (action.minutes > 0) elapsedRealtime() + action.minutes * 60_000L else null
        change { it.copy(stopAfterCurrent = false, sleepUntil = until, sleepMinutes = action.minutes.coerceAtLeast(0)) }
        if (until != null) {
            sleep =
                scope.launch {
                    delay(action.minutes.minutes)
                    expireSleepTimer()
                }
        }
    }

    private fun expireSleepTimer(): Boolean {
        val deadline = state.value.sleepUntil ?: return false
        if (elapsedRealtime() < deadline) return false
        sleep?.cancel()
        sleep = null
        // 到期与片尾重合时，阻止同一回调继续循环或切换到下一个条目。
        val atEnd = engine.state.value.status == PlaybackStatus.COMPLETED
        change { it.copy(sleepUntil = null, sleepMinutes = 0, stopAfterCurrent = atEnd) }
        callbacks.pauseAndSave()
        return true
    }

    private fun savePreset(action: ControlAction.SavePreset) {
        val label = action.name.trim()
        edit {
            equalizers.saveCustom(label, action.curve)
            change { it.copy(selectedPreset = EqualizerPreset(label, action.curve, builtIn = false)) }
        }
    }

    private fun deletePreset(action: ControlAction.DeletePreset) {
        edit {
            equalizers.deleteCustom(action.name)
            change { current ->
                if (current.selectedPreset?.builtIn == false && current.selectedPreset.name == action.name) {
                    current.copy(selectedPreset = null)
                } else {
                    current
                }
            }
        }
    }

    private fun createPlaylist(action: ControlAction.NewPlaylist) {
        source?.let { media ->
            edit {
                val id = library.createAndAdd(action.name, media)
                observeQueue(id, null)
            }
        }
    }

    private fun addToPlaylist(action: ControlAction.AddToPlaylist) {
        source?.let { media ->
            edit {
                val item = library.add(action.id, media)
                observeQueue(action.id, item)
            }
        }
    }

    private fun deletePlaylist(action: ControlAction.DeletePlaylist) {
        edit {
            library.remove(action.id)
            if (state.value.queueId == action.id) {
                queue?.cancel()
                selectingQueueItem = null
                change { it.copy(queueId = null, queue = emptyList(), itemId = null) }
            }
        }
    }

    private fun removePlaylistItem(action: ControlAction.RemovePlaylistItem) {
        edit {
            library.removeItem(action.itemId)
            if (selectingQueueItem == action.itemId) selectingQueueItem = null
        }
    }

    private fun applySpeed(
        rate: Float,
        persist: Boolean,
    ) {
        speedChange?.cancel()
        val media = source
        speedChange =
            scope.launch {
                val accepted = engine.setSpeed(rate)
                if (source !== media) return@launch
                if (accepted) {
                    change { it.copy(speed = rate, message = null) }
                    if (persist) callbacks.rememberSpeed(rate)
                } else {
                    change { it.copy(message = R.string.rate_unavailable) }
                }
            }
    }

    private fun holdDoubleSpeed(active: Boolean) {
        if (active) {
            if (speedBeforeHold != null || engine.state.value.status != PlaybackStatus.PLAYING) return
            speedBeforeHold = state.value.speed
            change { it.copy(holdingDoubleSpeed = true) }
            applySpeed(2f, persist = false)
        } else {
            val original = speedBeforeHold ?: return
            speedBeforeHold = null
            change { it.copy(holdingDoubleSpeed = false) }
            applySpeed(original, persist = false)
        }
    }

    private fun volume(request: Int) {
        val level = request.coerceIn(0, UNITY_VOLUME_PERCENT)
        system.setMediaVolumePercent(level)
        change { it.copy(volume = system.readMediaVolumePercent()) }
        feedback(R.string.volume_value)
    }

    private fun feedback(label: Int) {
        hideHud?.cancel()
        change { it.copy(hud = label, scaleHudMode = null) }
        hideHud =
            scope.launch {
                delay(1200.milliseconds)
                change { it.copy(hud = null, scaleHudMode = null) }
            }
    }

    private fun cycleScale() {
        val index = CYCLE_SCALE_MODES.indexOf(state.value.scale)
        val next = CYCLE_SCALE_MODES[(index + 1) % CYCLE_SCALE_MODES.size]
        engine.setZoom(1f)
        engine.setScale(next)
        hideHud?.cancel()
        change { it.copy(scale = next, zoom = 1f, pinchingZoom = false, hud = null, scaleHudMode = next) }
        hideHud =
            scope.launch {
                delay(1200.milliseconds)
                change { it.copy(scaleHudMode = null) }
            }
    }

    private fun changeZoom(action: ControlAction.Zoom) {
        val clamped = action.factor.coerceIn(MIN_ZOOM_FACTOR, MAX_ZOOM_FACTOR)
        engine.setZoom(clamped)
        if (action.pinching) {
            hideHud?.cancel()
            change { it.copy(zoom = clamped, pinchingZoom = true, hud = R.string.zoom_value, scaleHudMode = null) }
        } else {
            change { it.copy(zoom = clamped, pinchingZoom = false) }
            feedback(R.string.zoom_value)
        }
    }

    private fun showUnlock() {
        change { it.copy(visible = true) }
        hideUnlock?.cancel()
        val timeoutMs = system.recommendedUnlockTimeoutMs()
        hideUnlock =
            scope.launch {
                delay(timeoutMs.milliseconds)
                change { if (it.locked) it.copy(visible = false) else it }
            }
    }

    private fun toggleFrameStepMode() {
        val current = state.value
        if (current.frameStepEnabled) {
            frameRequest++
            engine.exitFrameStepMode()
            change { it.copy(frameStepEnabled = false, frame = null, stepping = false) }
            return
        }
        val playback = engine.state.value
        if (playback.status in setOf(PlaybackStatus.PLAYING, PlaybackStatus.BUFFERING)) {
            callbacks.pauseAndSave()
        }
        val request = ++frameRequest
        change { it.copy(frameStepEnabled = true, frame = null, stepping = true) }
        scope.launch {
            try {
                val result = engine.enterFrameStepMode()
                if (request == frameRequest) {
                    change { it.copy(frame = result, stepping = false) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (request == frameRequest) change { it.copy(stepping = false) }
            }
        }
    }

    private fun step(direction: FrameStepDirection) {
        if (state.value.stepping || engine.state.value.status != PlaybackStatus.PAUSED) return
        val request = ++frameRequest
        change { it.copy(stepping = true) }
        scope.launch {
            try {
                val result = engine.step(direction)
                if (request == frameRequest) change { it.copy(frame = result) }
            } finally {
                if (request == frameRequest) change { it.copy(stepping = false) }
            }
        }
    }

    private fun edit(operation: suspend () -> Unit) {
        scope.launch {
            try {
                operation()
            } catch (
                cancelled: CancellationException,
            ) {
                throw cancelled
            } catch (_: Exception) {
                change { it.copy(message = R.string.player_operation_failed) }
            }
        }
    }

    /**
     * 从独立播放列表入口打开播放器时，绑定初始队列和当前条目。
     *
     * @param playlistId 目标播放列表主键。
     * @param itemId 可选的初始条目标识。
     */
    fun bindInitialQueue(
        playlistId: Long,
        itemId: Long?,
    ) {
        if (playlistId > 0L && state.value.queueId == null) {
            observeQueue(playlistId, itemId?.takeIf { it > 0L })
        }
    }

    /**
     * 复用现有播放窗口打开新媒体时，替换或清空当前的播放队列绑定。
     *
     * @param playlistId 新播放列表主键，未关联播放列表时为非正数。
     * @param itemId 可选的起始条目标识。
     */
    fun replaceQueue(
        playlistId: Long,
        itemId: Long?,
    ) {
        if (playlistId > 0L) {
            observeQueue(playlistId, itemId?.takeIf { it > 0L })
        } else {
            queue?.cancel()
            selectingQueueItem = null
            val control = state.value
            val hasQueue = control.queueId != null || control.queue.isNotEmpty() || control.itemId != null
            val hasSiblingSelection = control.siblings.isNotEmpty() || control.currentMediaKey != null
            if (hasQueue || hasSiblingSelection) {
                change { it.copy(queueId = null, queue = emptyList(), itemId = null, siblings = emptyList(), currentMediaKey = null) }
            }
        }
    }

    private fun observeQueue(
        id: Long,
        selectedItem: Long?,
    ) {
        queue?.cancel()
        selectingQueueItem = selectedItem
        if (state.value.queueId != id) change { it.copy(queueId = id, queue = emptyList(), itemId = selectedItem) }
        queue =
            scope.launch {
                library.items(id).collect { items ->
                    val selected =
                        selectingQueueItem?.takeIf { itemId -> items.any { it.itemId == itemId } }
                            ?: items.firstOrNull { it.source.mediaKey == source?.mediaKey }?.itemId
                    change { it.copy(queue = items, queueId = id, itemId = selected) }
                }
            }
    }

    private fun playItem(item: PlaylistItem) {
        selectingQueueItem = item.itemId
        resetForAdjacentSwitch(item.source) {
            ControlState(
                visible = it.visible,
                inPip = it.inPip,
                playlists = it.playlists,
                queueId = it.queueId,
                queue = it.queue,
                itemId = item.itemId,
                currentMediaKey = item.source.mediaKey,
                sleepUntil = it.sleepUntil,
                sleepMinutes = it.sleepMinutes,
                brightness = it.brightness,
                windowBrightness = it.windowBrightness,
                volume = it.volume,
                sessionOrientation = it.sessionOrientation,
            )
        }
    }

    private fun playSibling(media: MediaSource) {
        resetForAdjacentSwitch(media) {
            ControlState(
                visible = it.visible,
                inPip = it.inPip,
                playlists = it.playlists,
                siblings = it.siblings,
                currentMediaKey = media.mediaKey,
                sleepUntil = it.sleepUntil,
                sleepMinutes = it.sleepMinutes,
                brightness = it.brightness,
                windowBrightness = it.windowBrightness,
                volume = it.volume,
                sessionOrientation = it.sessionOrientation,
            )
        }
    }

    private fun resetForAdjacentSwitch(
        media: MediaSource,
        nextState: (ControlState) -> ControlState,
    ) {
        source = null
        frameRequest++
        speedChange?.cancel()
        speedBeforeHold = null
        ab.clear()
        hideHud?.cancel()
        change(nextState)
        callbacks.mediaChanged(media)
    }

    private fun move(step: Int): Boolean {
        if (state.value.queueId != null || state.value.itemId != null) {
            val item = state.value.adjacentItem(step) ?: return false
            playItem(item)
            return true
        }
        val media = state.value.adjacentMedia(step) ?: return false
        playSibling(media)
        return true
    }
}
