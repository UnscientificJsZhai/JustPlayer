package com.unscientificjszhai.justplayer.player.engine

import android.net.Uri
import android.view.SurfaceView
import androidx.compose.runtime.Immutable
import com.unscientificjszhai.justplayer.domain.model.AppSettings
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.LanAccessIssue
import com.unscientificjszhai.justplayer.domain.model.MediaSource
import com.unscientificjszhai.justplayer.domain.model.VideoDecodeMode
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
 * @property supportingText 展示语言、编码格式、声道数、采样率等元数据的辅助说明，未知时为空。
 * @property externalSourceId 外挂轨道对应的独立来源标识，用于卸载整个外挂文件，内置轨道为空。
 */
@Immutable
data class EngineTrack(
    val id: String,
    val label: String,
    val selected: Boolean,
    val language: String? = null,
    val external: Boolean = false,
    val supportingText: String? = null,
    val externalSourceId: String? = null,
)

/**
 * 描述当前媒体会话内可供用户临时选择的单个音频解码后端选项。
 *
 * @property backendKey 后端编码键（空值表示跟随全局策略，`system`、`ffmpeg` 或 `plugin:<pkg>/<cls>`）。
 * @property label 面向用户的本地化或净化展示名称。
 * @property isPlugin 该选项是否对应第三方解码器插件。
 */
@Immutable
data class SessionAudioDecoderOption(
    val backendKey: String?,
    val label: String,
    val isPlugin: Boolean = false,
)

/**
 * 描述当前媒体会话内可供用户临时选择的单个视频解码后端选项。
 *
 * @property backendKey 后端编码键（空值表示跟随全局策略，`hardware`、`ffmpeg`、`fallback_system` 或 `plugin:<pkg>/<cls>`）。
 * @property label 面向用户的本地化或净化展示名称。
 * @property isPlugin 该选项是否对应第三方 8 位视频解码器插件。
 */
@Immutable
data class SessionVideoDecoderOption(
    val backendKey: String?,
    val label: String,
    val isPlugin: Boolean = false,
)

/**
 * 描述当前播放会话实际生效的音视频解码器、渲染路径及会话级覆盖/退避状态。
 *
 * @property effectiveMode 当前会话生效的主解码模式（全局默认或单会话临时覆盖）。
 * @property isSessionOverridden 当前解码模式是否由用户在当前视频会话内临时覆盖。
 * @property autoFallbackTriggered 是否在硬件优先模式下触发了运行期静默软解退避。
 * @property videoDecoderName 当前活跃视频解码器名称，未启用视频轨时为空。
 * @property videoIsHardware 当前活跃视频解码器是否为真实硬件加速解码器。
 * @property videoIsPlugin 当前活跃视频解码器是否为第三方隔离 8 位视频插件。
 * @property videoPluginVersion 当前活跃视频插件的版本展示文本，非插件解码时为空。
 * @property videoPixelFormatLabel 当前活跃视频插件输出像素格式标签（如 `YUV420P (8-bit)`），非插件为空。
 * @property videoColorInfoLabel 当前活跃视频插件色彩矩阵与范围标签（如 `BT.709 · Limited`），非插件为空。
 * @property videoPreparing 视频插件是否正在等待首帧有效画面上屏（首帧上屏后置为假）。
 * @property videoFallbackReason 当前会话最近一次视频自动回退的脱敏可读原因，未发生回退时为空。
 * @property videoSourceCodec 当前选中视频轨的源编码格式，无视频轨时为空。
 * @property videoColorOutputPath 当前视频色彩输出路径描述（如 HDR 直出、OpenGL SDR 或预留插件 10-bit 色调映射），无视频输出时为空。
 * @property audioDecoderName 当前活跃音频解码器名称，未启用音频轨时为空。
 * @property audioIsFfmpeg 当前活跃音频解码器是否为 FFmpeg 软解。
 * @property audioIsPlugin 当前活跃音频解码器是否为第三方隔离解码器插件。
 * @property audioPluginVersion 当前活跃音频插件的版本展示文本，非插件解码时为空。
 * @property audioSourceCodec 当前选中音频轨的源编码格式，无音频轨时为空。
 * @property audioOutputFloat 当前音频输出轨是否使用 32-bit Float PCM 精度。
 * @property audioStereoDownmixed 当前音频输出是否由多声道经 ITU-R BS.775 下混为立体声。
 * @property audioPreparing 音频插件或解码器是否正在等待首块有效输出（首帧产出后置为假）。
 * @property audioFallbackReason 当前会话最近一次音频自动回退的脱敏可读原因，未发生回退时为空。
 * @property videoRenderPath 当前视频输出渲染路径描述（如 `OpenGL ES 2.0` 或 `Android Surface 直出`），无视频输出时为空。
 * @property sessionAudioBackendOverrideKey 当前媒体会话临时选择的音频解码后端键，为空表示跟随全局设置。
 * @property availableSessionAudioBackends 当前选中音轨可供临时切换的合法音频解码器选项列表。
 * @property sessionVideoBackendOverrideKey 当前媒体会话临时选择的视频解码后端键，为空表示跟随全局设置。
 * @property availableSessionVideoBackends 当前选中视频轨可供临时切换的合法视频解码器选项列表。
 */
@Immutable
data class ActiveDecoderInfo(
    val effectiveMode: VideoDecodeMode = VideoDecodeMode.HARDWARE_PREFER,
    val isSessionOverridden: Boolean = false,
    val autoFallbackTriggered: Boolean = false,
    val videoDecoderName: String? = null,
    val videoIsHardware: Boolean = false,
    val videoIsPlugin: Boolean = false,
    val videoPluginVersion: String? = null,
    val videoPixelFormatLabel: String? = null,
    val videoColorInfoLabel: String? = null,
    val videoPreparing: Boolean = false,
    val videoFallbackReason: String? = null,
    val videoSourceCodec: String? = null,
    val videoColorOutputPath: String? = null,
    val audioDecoderName: String? = null,
    val audioIsFfmpeg: Boolean = false,
    val audioIsPlugin: Boolean = false,
    val audioPluginVersion: String? = null,
    val audioSourceCodec: String? = null,
    val audioOutputFloat: Boolean = false,
    val audioStereoDownmixed: Boolean = false,
    val audioPreparing: Boolean = false,
    val audioFallbackReason: String? = null,
    val videoRenderPath: String? = null,
    val sessionAudioBackendOverrideKey: String? = null,
    val availableSessionAudioBackends: List<SessionAudioDecoderOption> = emptyList(),
    val sessionVideoBackendOverrideKey: String? = null,
    val availableSessionVideoBackends: List<SessionVideoDecoderOption> = emptyList(),
)

/**
 * 播放器向界面发布的当前会话快照。
 *
 * @property status 当前播放状态。
 * @property positionMs 界面展示的播放位置，单位为毫秒；暂停定位时可以先于已确认位置更新。
 * @property durationMs 已知的媒体时长，单位为毫秒。
 * @property seekable 当前输入是否支持时间定位。
 * @property canResume 当前媒体输入是否支持从非零位置重建会话并恢复进度；仅顺序读取且无完整缓存的远端流为假。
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
 * @property ioBuffering 底层解复用或网络读取正在缓冲等待数据，滑动预览或播放卡顿时用于提示加载。
 * @property bufferedRangesMs 仅网络视频播放时当前播放进度时间之后已驻留缓存的有序时间区间列表，单位毫秒。
 * @property decoderInfo 当前会话实时追踪的音视频解码器与渲染管线信息。
 */
@Immutable
data class PlaybackSessionState(
    val status: PlaybackStatus = PlaybackStatus.IDLE,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val seekable: Boolean = false,
    val canResume: Boolean = true,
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
    val ioBuffering: Boolean = false,
    val bufferedRangesMs: List<LongRange> = emptyList(),
    val decoderInfo: ActiveDecoderInfo = ActiveDecoderInfo(),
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
     * 横向手势滑动快进快退期间请求实时预览指定位置的视频画面。
     *
     * @param positionMs 待预览的目标时间，单位为毫秒。
     */
    fun previewScrub(positionMs: Long) = Unit

    /** 结束横向滑动实时画面预览模式，准备按最终位置恢复播放或保持暂停。 */
    fun endScrub() = Unit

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
     * 设置双指手势调整的画面附加缩放倍率，1 表示原始适配大小。
     *
     * @param zoom 相对当前画面比例模式的缩放倍率。
     */
    fun setZoom(zoom: Float) = Unit

    /**
     * 加载外挂字幕并选择对应的轨道。
     *
     * @param uri 字幕文件可供引擎读取的 URI。
     * @param displayName 可选的字幕展示文件名，为空时由引擎从 URI 推断。
     * @return 已选字幕轨的标识；加载或选择失败时为空。
     */
    suspend fun addSubtitle(
        uri: Uri,
        displayName: String? = null,
    ): String?
}

/** 管理会话内外挂音轨与外挂字幕的动态加载与卸载。 */
interface ExternalTrackPresentation {
    /**
     * 卸载已加载的外挂字幕轨；若该轨当前处于选中状态则同步关闭字幕。
     *
     * @param id 待卸载的外挂字幕轨标识。
     */
    fun removeExternalSubtitle(id: String) = Unit

    /**
     * 从本地 URI 或局域网媒体键加载外挂音轨并自动切换至该轨道。
     *
     * @param key 本地内容/文件 URI 或编码后的局域网文件键。
     * @param displayName 界面展示的文件名提示，为空时自动推断。
     * @return 加载成功后选中的音轨标识；读取或解码失败时为空。
     */
    suspend fun addExternalAudio(
        key: String,
        displayName: String? = null,
    ): String? = null

    /**
     * 卸载已加载的外挂音轨来源；若当前正播放该外挂音轨则回退默认内置音轨或关闭音轨。
     *
     * @param sourceId 外挂音轨来源标识。
     */
    fun removeExternalAudio(sourceId: String) = Unit
}

/** 聚合播放会话、输出和媒体选项，由播放器统一拥有原生资源的生命周期。 */
interface PlayerEngine : Closeable, PlaybackTransport, PlaybackPresentation, ExternalTrackPresentation {
    /**
     * 将用户在设置中修改的最新全局偏好立即应用到当前活跃播放会话。
     *
     * @param settings 最新的全局设置快照。
     */
    fun updateSettings(settings: AppSettings) = Unit

    /**
     * 仅为当前媒体会话临时覆盖视频解码模式；传入空值时恢复跟随全局默认设置。
     * 切换下一媒体时会话覆盖状态自动清零。
     *
     * @param mode 当前媒体会话期望使用的解码模式，为空表示清除会话覆盖。
     */
    fun setSessionDecodeMode(mode: VideoDecodeMode?) = Unit

    /**
     * 仅为当前媒体会话临时选择音频解码器（空值恢复跟随全局策略，切换媒体自动清除）。
     *
     * 确认后按恢复位置重建播放会话，保留播放/暂停、字幕、音效、增益与倍速；
     * 对于不支持非零偏移恢复的顺序流返回假，由界面提示需重新打开。
     *
     * @param backendKey 目标音频解码器键（`null`、`system`、`ffmpeg` 或 `plugin:<pkg>/<cls>`）。
     * @return 成功应用或已在目标后端上返回真；顺序流不可恢复时返回假。
     */
    fun setSessionAudioBackend(backendKey: String?): Boolean = false

    /**
     * 仅为当前媒体会话临时选择视频解码器（空值恢复跟随全局策略，切换媒体自动清除）。
     *
     * 确认后按恢复位置重建播放会话，保留播放/暂停、音轨、字幕、音效、增益与倍速；
     * 对于不支持非零偏移恢复的顺序流返回假，由界面提示需重新打开。
     *
     * @param backendKey 目标视频解码器键（`null`、`hardware`、`ffmpeg`、`fallback_system` 或 `plugin:<pkg>/<cls>`）。
     * @return 成功应用或已在目标后端上返回真；顺序流不可恢复时返回假。
     */
    fun setSessionVideoBackend(backendKey: String?): Boolean = false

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
