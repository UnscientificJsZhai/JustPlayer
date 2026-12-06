package com.unscientificjszhai.justplayer.player.engine

import android.net.Uri
import android.view.SurfaceView
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.LanAccessIssue
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.VideoScaleMode
import kotlinx.coroutines.flow.StateFlow
import java.io.Closeable

/** 描述播放会话从空闲、准备到播放结束或出错的状态。 */
enum class PlaybackStatus { IDLE, OPENING, BUFFERING, PLAYING, PAUSED, COMPLETED, ERROR }

/**
 * 描述可供用户选择的一条媒体轨道。
 *
 * @property id 引擎用于选择轨道的标识。
 * @property label 展示给用户的轨道名称。
 * @property selected 当前会话是否选中此轨。
 * @property language 轨道声明的语言，未知时为空。
 * @property external 是否为从外部文件加载的轨道。
 */
data class EngineTrack(
    val id: String,
    val label: String,
    val selected: Boolean,
    val language: String? = null,
    val external: Boolean = false,
)

/**
 * 播放器向界面发布的当前会话快照。
 *
 * @property status 当前播放状态。
 * @property positionMs 界面展示的播放位置，单位为毫秒；暂停定位时可以先于已确认位置更新。
 * @property durationMs 已知的媒体时长，单位为毫秒。
 * @property seekable 当前输入是否支持时间定位。
 * @property buffering 引擎报告的缓冲百分比。
 * @property audioTracks 已发现的音频轨道。
 * @property subtitleTracks 已发现的字幕轨道。
 * @property videoTracks 已发现的视频轨道。
 * @property message 引擎提供的提示或错误信息，可为空。
 * @property videoWidth 当前视频画面的宽度，单位为像素。
 * @property videoHeight 当前视频画面的高度，单位为像素。
 * @property confirmedPositionMs 可供保存进度的已确认播放位置，单位为毫秒；尚未确认时为空。
 * @property lanAccessIssue 当前共享读取失败时可用的授权或登录操作。
 * @property preparingPausedFrame 正在定位并合成暂停帧，播放可以立即恢复，逐帧按钮需等待画面就绪。
 */
data class PlaybackSessionState(
    val status: PlaybackStatus = PlaybackStatus.IDLE,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val seekable: Boolean = false,
    val buffering: Float = 0f,
    val audioTracks: List<EngineTrack> = emptyList(),
    val subtitleTracks: List<EngineTrack> = emptyList(),
    val videoTracks: List<EngineTrack> = emptyList(),
    val message: String? = null,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val confirmedPositionMs: Long? = null,
    val lanAccessIssue: LanAccessIssue? = null,
    val preparingPausedFrame: Boolean = false,
)

/** 管理媒体会话、播放时钟、定位与逐帧操作。 */
interface PlaybackTransport {
    val state: StateFlow<PlaybackSessionState>

    /**
     * 在主线程准备新的播放会话；视频输出可在准备前后绑定。
     *
     * @param source 待打开的本地或共享视频。
     * @param settings 应用于本次播放的全局设置。
     * @param positionMs 开始播放的位置，单位为毫秒。
     * @param startPaused 媒体准备完成后是否保持暂停。
     */
    suspend fun open(
        source: MediaSource,
        settings: AppSettings,
        positionMs: Long = 0,
        startPaused: Boolean = false,
    )

    /** 开始或恢复当前媒体的播放。 */
    fun play()

    /**
     * 从头原位重播当前已打开的媒体，复用现有输入会话而不重新解析来源。
     *
     * @return 成功触发原位重播时为真，当前输入不支持或未就绪时为假。
     */
    fun restart(): Boolean

    /** 请求暂停当前媒体。 */
    fun pause()

    /**
     * 在输入可定位时请求跳至目标时刻；暂停时界面位置可能先于已确认的输出更新。
     *
     * @param positionMs 目标播放位置，单位为毫秒。
     * @param precise 是否强制精确定位，例如 A–B 循环回到用户标记的起点。
     */
    fun seek(
        positionMs: Long,
        precise: Boolean = false,
    )

    /**
     * 暂停播放并呈现相邻帧；播放、定位或解绑视图可取消进行中的逐帧请求。
     *
     * @param direction 按呈现顺序前进或后退一帧。
     * @return 已呈现帧的信息或无法移动的原因；请求取消时传播协程取消异常。
     */
    suspend fun step(direction: FrameStepDirection): FrameStepResult

    /**
     * 显式进入逐帧查看模式：精准锚定当前暂停画面并启动前后帧双向预载。
     *
     * @return 成功时返回当前锚点帧的时间戳与首尾帧标记，不支持或受限时返回不可用原因。
     */
    suspend fun enterFrameStepMode(): FrameStepResult =
        FrameStepResult.Unavailable(FrameStepDirection.FORWARD, FrameStepUnavailableReason.ENGINE_DECODE_RESTRICTED)

    /** 保持当前暂停位置退出逐帧查看模式，并释放逐帧缓存与覆盖层资源。 */
    fun exitFrameStepMode() = Unit

    /** 停止当前输入并清空播放状态，保留页面表面供下一项媒体使用。 */
    fun stop()
}

/** 将媒体输出绑定到视图，并配置原生音视频轨和字幕来源。 */
interface PlaybackPresentation {
    /**
     * 为当前会话绑定视频画面和字幕输出。
     *
     * @param video 接收解码画面的视频视图。
     * @param subtitles 接收字幕叠加层的视图。
     */
    fun attach(
        video: SurfaceView,
        subtitles: SurfaceView,
    )

    /** 解除当前绑定的视频和字幕视图。 */
    fun detach()

    /**
     * 切换仅音频播放。启用后解绑视频和字幕，恢复画面时需要再次调用 [attach]。
     *
     * @param enabled 是否只保留音频播放。
     */
    fun setAudioOnly(enabled: Boolean)

    /**
     * 熄屏时暂停并停止向窗口渲染，解锁后恢复原暂停位置的画面。
     *
     * @param suspended 为真时停止视频输出，为假时恢复视频输出。
     */
    fun setVideoOutputSuspended(suspended: Boolean) = Unit

    /**
     * 切换当前音轨。
     *
     * @param id 目标音轨的引擎标识；传入 "-1" 时关闭音轨。
     */
    fun selectAudio(id: String)

    /**
     * 选择字幕轨，或关闭当前字幕。
     *
     * @param id 目标字幕轨的引擎标识，传入空值时关闭字幕。
     */
    fun selectSubtitle(id: String?)

    /**
     * 选择当前会话中存在的视频轨。
     *
     * @param id 目标视频轨的引擎标识，无效标识保持原选择。
     */
    fun selectVideo(id: String)

    /**
     * 调整视频画面的缩放方式。
     *
     * @param mode 用于布局视频画面的缩放模式。
     */
    fun setScale(mode: VideoScaleMode)

    /**
     * 加载外挂字幕并选择对应的轨道。
     *
     * @param uri 字幕文件可供引擎读取的 URI。
     * @return 已选字幕轨的标识；加载或选择失败时为空。
     */
    suspend fun addSubtitle(uri: Uri): String?
}

/** 聚合播放会话、输出和媒体选项，由播放器统一拥有原生资源的生命周期。 */
interface PlayerEngine : Closeable, PlaybackTransport, PlaybackPresentation {
    /** 当前媒体的软件音量百分比，100 表示使用系统音量而不增加增益。 */
    val softwareVolumePercent: Int

    /**
     * 调整播放速率。
     *
     * @param speed 相对于原速的倍率，1 表示原速。
     * @return 当前媒体的原生输入已确认该倍率时为真。
     */
    suspend fun setSpeed(speed: Float): Boolean

    /**
     * 以新的音调保持模式重建当前媒体的音频输出，并保持播放位置及暂停状态。
     *
     * @param enabled 倍速播放时是否保持原音调。
     * @return 已应用设置或已为暂停帧保留设置时为真。
     */
    fun setTimeStretching(enabled: Boolean): Boolean

    /**
     * 调整播放器输出音量。
     *
     * @param percent 音量百分比，100 表示原始音量。
     */
    fun setVolume(percent: Int)

    /**
     * 设置音频相对于画面的时间偏移。
     *
     * @param delayUs 音频延迟，单位为微秒。
     */
    fun setAudioDelay(delayUs: Long)

    /**
     * 设置字幕相对于画面的时间偏移。
     *
     * @param delayUs 字幕延迟，单位为微秒。
     */
    fun setSubtitleDelay(delayUs: Long)

    /**
     * 将均衡器曲线应用于音频输出。
     *
     * @param curve 包含前置增益和各频段增益的曲线，空值关闭均衡器。
     */
    fun setEqualizer(curve: EqualizerCurve?)

    /**
     * 汇总当前会话可用的媒体信息。
     *
     * @return 适合在媒体信息面板展示的文本。
     */
    fun mediaInfo(): String
}
