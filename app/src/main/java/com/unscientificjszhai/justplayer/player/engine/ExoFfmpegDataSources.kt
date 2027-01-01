package com.unscientificjszhai.justplayer.player.engine

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.text.Cue
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.Subtitle
import com.unscientificjszhai.justplayer.core.logging.RedactingLogger
import com.unscientificjszhai.justplayer.data.lan.bridge.SeekPositionMapper
import com.unscientificjszhai.justplayer.data.subtitle.SubtitleEncodingConverter
import com.unscientificjszhai.justplayer.domain.model.MAX_EXTERNAL_SUBTITLE_BYTES
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.domain.model.SubtitleTooLarge
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegAudioRenderer
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegLibrary
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegVideoConfig
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegVideoFrameSink
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegVideoRenderer
import com.unscientificjszhai.justplayer.player.plugin.DecoderBackendId
import com.unscientificjszhai.justplayer.player.plugin.DecoderRouter
import com.unscientificjszhai.justplayer.player.plugin.PluginAudioActiveState
import com.unscientificjszhai.justplayer.player.plugin.PluginAudioRenderer
import com.unscientificjszhai.justplayer.player.plugin.PluginAudioSessionOpener
import com.unscientificjszhai.justplayer.player.plugin.PluginComponentId
import com.unscientificjszhai.justplayer.player.plugin.PluginFailureCategory
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoActiveState
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoRenderer
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoSessionMetrics
import com.unscientificjszhai.justplayer.player.plugin.PluginVideoSessionOpener
import com.unscientificjszhai.justplayer.player.plugin.SoftwareVideoFrameSink
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.Locale
import androidx.media3.extractor.text.SubtitleParser as Media3SubtitleParser

private const val DEFAULT_ALLOWED_JOINING_TIME_MS = 5_000L
private const val MAX_DROPPED_FRAMES_TO_NOTIFY = 50
private const val STEREO_CHANNEL_COUNT = 2
private val EXCLUDED_HARDWARE_CODEC_TOKENS = listOf("c2.android.", "OMX.google.", "goldfish", "ranchu")

/** 位于 [FfmpegVideoRenderer] 之后的系统视频解码兜底渲染器名称，供故障回退策略区分真实硬解与系统软解兜底。 */
internal const val FALLBACK_SYSTEM_VIDEO_RENDERER_NAME = "FallbackSystemMediaCodecVideoRenderer"

/**
 * 故障隔离字幕解析器包装层，拦截单条损坏字幕样本（如畸形 PGS/DVB/VobSub 位图包）抛出的异常并静默丢弃。
 *
 * 防止单个损坏字幕包在容器解封装或 `TextRenderer` 阶段抛出未捕获异常而中断正常视频与音频播放。
 *
 * @param delegate 被包装的底层 Media3 字幕解析器。
 */
@OptIn(UnstableApi::class)
internal class SafeSubtitleParser(
    private val delegate: Media3SubtitleParser,
) : Media3SubtitleParser {
    override fun parse(
        data: ByteArray,
        outputOptions: Media3SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>,
    ) {
        parse(data, 0, data.size, outputOptions, output)
    }

    @Suppress("TooGenericExceptionCaught") // 拦截任意损坏字幕载荷触发的解析异常，保障音视频主链路零传播。
    override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: Media3SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>,
    ) {
        try {
            delegate.parse(data, offset, length, outputOptions, output)
        } catch (error: Exception) {
            RedactingLogger.w("SubtitleIsolation", "丢弃损坏的容器字幕样本：${error.javaClass.simpleName}")
        }
    }

    @Suppress("TooGenericExceptionCaught") // 拦截兼容字幕解析入口的异常并回退为空字幕，防止中断播放。
    override fun parseToLegacySubtitle(
        data: ByteArray,
        offset: Int,
        length: Int,
    ): Subtitle =
        try {
            delegate.parseToLegacySubtitle(data, offset, length)
        } catch (error: Exception) {
            RedactingLogger.w("SubtitleIsolation", "丢弃损坏的兼容字幕样本：${error.javaClass.simpleName}")
            EMPTY_LEGACY_SUBTITLE
        }

    override fun reset() {
        delegate.reset()
    }

    override fun getCueReplacementBehavior(): Int = delegate.cueReplacementBehavior

    /** 持有在兼容解析路径捕获异常时返回的空字幕占位实例。 */
    private companion object {
        val EMPTY_LEGACY_SUBTITLE =
            object : Subtitle {
                override fun getNextEventTimeIndex(timeUs: Long): Int = C.INDEX_UNSET

                override fun getEventTimeCount(): Int = 0

                override fun getEventTime(index: Int): Long = 0L

                override fun getCues(timeUs: Long): List<Cue> = emptyList()
            }
    }
}

/**
 * 构建带故障隔离能力的 Media3 字幕解析器工厂。
 *
 * 仅为 [JustPlayerSubtitleRenderer] 接管的文本轨保留原始样本和样式头；其余图形字幕（如 PGS/DVB/VobSub）
 * 统一经由 [SafeSubtitleParser] 包装，确保单个畸形字幕样本不会导致解封装崩溃。
 *
 * @param delegate 底层 Media3 字幕解析器工厂，默认使用 [DefaultSubtitleParserFactory]。
 * @return 支持选择性透传与异常隔离的字幕解析器工厂。
 */
@OptIn(UnstableApi::class)
internal fun createFaultTolerantSubtitleParserFactory(
    delegate: Media3SubtitleParser.Factory = DefaultSubtitleParserFactory(),
): Media3SubtitleParser.Factory =
    object : Media3SubtitleParser.Factory by delegate {
        override fun supportsFormat(format: Format): Boolean =
            format.sampleMimeType !in JustPlayerSubtitleRenderer.SUPPORTED_TEXT_MIMES && delegate.supportsFormat(format)

        override fun create(format: Format): Media3SubtitleParser = SafeSubtitleParser(delegate.create(format))
    }

/**
 * 仅为 [JustPlayerSubtitleRenderer] 接管的文本轨保留原始样本和样式头。
 * PGS 等图形字幕需在提取时经由故障隔离解析器转换为 Media3 cues，供 [TextRenderer] 直接渲染。
 *
 * @return 按内嵌字幕的渲染方式配置的 Media3 提取器工厂。
 */
@OptIn(UnstableApi::class)
internal fun createPlaybackExtractorsFactory(): DefaultExtractorsFactory =
    DefaultExtractorsFactory().setSubtitleParserFactory(createFaultTolerantSubtitleParserFactory())

/**
 * 按当前会话容器回退策略排列 Media3 默认提取器与 [com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegContainerExtractor] 的探测优先级。
 *
 * 常规场景将 Media3 默认提取器置于前排以获得最低开销；当默认提取器解析畸形容器失败并触发
 * 会话级兜底时，将 [ffmpegExtractor] 置于首位交由容错更强的 `libavformat` 接管解复用。
 *
 * @param defaultExtractors Media3 内置默认提取器数组。
 * @param ffmpegExtractor FFmpeg 容器解复用器实例。
 * @param preferFfmpegExtractor 是否将 FFmpeg 解复用器置于首位。
 * @return 排序后的提取器数组。
 */
@OptIn(UnstableApi::class)
internal fun orderContainerExtractors(
    defaultExtractors: Array<Extractor>,
    ffmpegExtractor: Extractor,
    preferFfmpegExtractor: Boolean,
): Array<Extractor> =
    if (preferFfmpegExtractor) {
        Array(defaultExtractors.size + 1) { index ->
            if (index == 0) ffmpegExtractor else defaultExtractors[index - 1]
        }
    } else {
        defaultExtractors + ffmpegExtractor
    }

/**
 * 基于 POSIX `Os.pread` 读取本地或已缓存 [ParcelFileDescriptor] 的 Media3 数据源。
 *
 * 读取不会改动内核共享文件偏移量，允许主播放器与逐帧 `MediaExtractor`、Matroska 字幕索引安全并发读取。
 *
 * @param descriptor 可随机定位的文件描述符，生命周期由 [PlaybackInput] 统一管理。
 */
@OptIn(UnstableApi::class)
internal class PreadFileDescriptorDataSource(
    private val descriptor: ParcelFileDescriptor,
) : BaseDataSource(false) {
    private var uri: Uri? = null
    private var position: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val totalSize = descriptor.statSize
        if (totalSize < 0L) throw IOException("无法读取文件描述符大小")
        if (dataSpec.position > totalSize) {
            throw IOException("定位超出文件末尾：${dataSpec.position} > $totalSize")
        }
        position = dataSpec.position
        val available = (totalSize - position).coerceAtLeast(0L)
        bytesRemaining =
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                minOf(dataSpec.length, available)
            } else {
                available
            }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val toRead = minOf(length.toLong(), bytesRemaining).toInt()
        val read =
            try {
                Os.pread(descriptor.fileDescriptor, buffer, offset, toRead, position)
            } catch (error: ErrnoException) {
                throw IOException("pread 读取媒体失败", error)
            }
        if (read <= 0) return C.RESULT_END_OF_INPUT
        position += read
        bytesRemaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    /** 为 [PreadFileDescriptorDataSource] 提供 Media3 数据源工厂包装。 */
    class Factory(
        private val descriptor: ParcelFileDescriptor,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = PreadFileDescriptorDataSource(descriptor)
    }
}

/**
 * 直连 [RandomAccessRemoteStream] 的 Media3 [BaseDataSource] 实现，供主播放器零 HTTP 开销读取局域网缓存流。
 *
 * 相比通过 `DefaultHttpDataSource` 经由回环 HTTP 短连接（`Connection: close`）转发，直连模式消除高频 50ms 横滑
 * 时的本机 TCP 建连/断连毛刺；回环地址仍保留供 `MediaExtractor` 逐帧探针复用。
 *
 * @param stream 支持按偏移打开输入流的远程或分块缓存媒体流。
 * @param onReadPosition 主播放器读取位置变化时的回调，参数为字节偏移和是否刚重新打开；旁路读取传空。
 */
@OptIn(UnstableApi::class)
internal class RemoteStreamDataSource(
    private val stream: RandomAccessRemoteStream,
    private val onReadPosition: ((Long, Boolean) -> Unit)? = null,
) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var input: InputStream? = null
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var position: Long = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val totalSize = stream.totalLengthBytes
        if (totalSize >= 0L && dataSpec.position > totalSize) {
            throw IOException("定位超出远端流末尾：${dataSpec.position} > $totalSize")
        }
        val startOffset =
            if (stream.isExactSeekSupported) {
                dataSpec.position
            } else {
                if (dataSpec.position != 0L) {
                    throw IOException("顺序远端流不支持非零偏移定位：${dataSpec.position}")
                }
                0L
            }
        input = stream.openAt(startOffset)
        position = startOffset
        onReadPosition?.invoke(startOffset, true)
        bytesRemaining =
            when {
                dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                totalSize >= 0L -> (totalSize - startOffset).coerceAtLeast(0L)
                else -> C.LENGTH_UNSET.toLong()
            }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val activeInput = input ?: return C.RESULT_END_OF_INPUT
        val toRead =
            if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
                length
            } else {
                minOf(length.toLong(), bytesRemaining).toInt()
            }
        val read = activeInput.read(buffer, offset, toRead)
        if (read < 0) return C.RESULT_END_OF_INPUT
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining -= read
        }
        position += read
        onReadPosition?.invoke(position, false)
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        val activeInput = input
        input = null
        runCatching { activeInput?.close() }
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    /**
     * 为 [RemoteStreamDataSource] 提供 Media3 数据源工厂包装。
     *
     * @param stream 所有数据源共用的远程或分块缓存媒体流。
     * @param onReadPosition 主播放器读取位置变化时的回调，旁路读取传空。
     */
    class Factory(
        private val stream: RandomAccessRemoteStream,
        private val onReadPosition: ((Long, Boolean) -> Unit)? = null,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = RemoteStreamDataSource(stream, onReadPosition)
    }
}

/**
 * 将 Media3 容器原生 [SeekMap] 适配为 [SeekPositionMapper]，供双侧缓存窗口规划器零重复解析地获取时间到字节偏移映射。
 *
 * @param seekMap 容器提取器输出的原始定位表。
 */
@OptIn(UnstableApi::class)
internal class Media3SeekMapAdapter(
    private val seekMap: SeekMap,
) : SeekPositionMapper {
    override val isSeekable: Boolean
        get() = seekMap.isSeekable

    override val durationUs: Long
        get() = seekMap.durationUs.takeIf { it != C.TIME_UNSET } ?: 0L

    override fun bytePositionAt(timeUs: Long): Long = seekMap.getSeekPoints(timeUs).first.position
}

/**
 * 轻量包装 Media3 [Extractor]，在初始化时拦截 [ExtractorOutput.seekMap] 回调并通知外部缓存控制器，
 * 不改变原始提取器的任何解复用行为。
 *
 * @param delegate 被包装的真实容器提取器。
 * @param onSeekMap 捕获到容器定位索引时的回调。
 */
@OptIn(UnstableApi::class)
internal class SeekMapCapturingExtractor(
    private val delegate: Extractor,
    private val onSeekMap: (SeekMap) -> Unit,
) : Extractor {
    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        delegate.init(
            object : ExtractorOutput {
                override fun track(
                    id: Int,
                    type: Int,
                ): TrackOutput = output.track(id, type)

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) {
                    onSeekMap(seekMap)
                    output.seekMap(seekMap)
                }
            },
        )
    }

    override fun read(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int = delegate.read(input, seekPosition)

    override fun seek(
        position: Long,
        timeUs: Long,
    ) = delegate.seek(position, timeUs)

    override fun release() = delegate.release()

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

/**
 * 严格仅保留真实芯片硬件解码器的 Media3 [MediaCodecSelector]。
 *
 * 过滤掉 Android 系统软件解码器（`c2.android.*`、`OMX.google.*`）与模拟器虚拟硬解
 * （`goldfish`、`ranchu`），使无真硬解支持的编码与模拟器环境稳定交由 [FfmpegVideoRenderer]
 * （含 `libdav1d`）接管。
 */
@OptIn(UnstableApi::class)
internal object HardwareOnlyMediaCodecSelector : MediaCodecSelector {
    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean,
    ): MutableList<MediaCodecInfo> =
        filterRealHardwareCodecs(
            MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder),
        )

    /**
     * 从候选解码器列表中筛选出真正的芯片硬件解码器，保持原始优先级顺序。
     *
     * @param codecs 系统返回的全量解码器信息列表。
     * @return 仅包含真实硬件解码器的可变列表。
     */
    internal fun filterRealHardwareCodecs(codecs: List<MediaCodecInfo>): MutableList<MediaCodecInfo> =
        codecs.filterTo(ArrayList()) { info -> isRealHardwareCodec(info) }

    /**
     * 判定单个 [MediaCodecInfo] 是否为可信任的真实硬件解码器。
     *
     * @param info Media3 封装的解码器元数据。
     * @return 满足硬件加速、非纯软解且名称不含系统软解/模拟器前缀时返回真。
     */
    internal fun isRealHardwareCodec(info: MediaCodecInfo): Boolean =
        isRealHardwareCodec(
            name = info.name,
            hardwareAccelerated = info.hardwareAccelerated,
            softwareOnly = info.softwareOnly,
        )

    /**
     * 按解码器名称与软硬件属性判定是否为真实硬件解码器。
     *
     * @param name 解码器注册名（如 `c2.qti.hevc.decoder`）。
     * @param hardwareAccelerated 系统声明是否具备硬件加速能力。
     * @param softwareOnly 系统声明是否为纯软件实现。
     * @return 属于真实芯片硬件解码器时返回真。
     */
    internal fun isRealHardwareCodec(
        name: String,
        hardwareAccelerated: Boolean,
        softwareOnly: Boolean,
    ): Boolean =
        hardwareAccelerated &&
            !softwareOnly &&
            EXCLUDED_HARDWARE_CODEC_TOKENS.none { token -> name.contains(token, ignoreCase = true) }
}

/**
 * 面向未被内置软解与健康插件覆盖的视频编码（或前序候选全部失败时）的系统解码器兜底选择器。
 *
 * 位于 [FfmpegVideoRenderer] 与 [PluginVideoRenderer] 之后作为最后防线：
 * - 当未注入统一 [DecoderRouter] 时沿用 `hasActivePrimaryVideoCandidate`（默认 [FfmpegLibrary.supportsVideoMime]）过滤；
 * - 当接入统一 [DecoderRouter] 后，将“是否被内置/插件覆盖”的实时判定交由 [AudioDelayMediaCodecVideoRenderer.supportsFormat]
 *   按当前实际可用且本会话未失败的候选动态决定，彻底避免插件声明过宽或失败后屏蔽系统软解兜底；
 * - 在纯软解或真实硬解失败退避状态下（`allowHardware = false`）仅放行非真实芯片硬解的系统软解器。
 *
 * @param allowHardware 是否允许放行芯片硬件解码器；为假时仅保留非真实芯片硬解的系统软解器。
 * @param ffmpegSupportsVideoMime 判定当前是否已有活跃前序候选（默认 [FfmpegLibrary.supportsVideoMime]）覆盖该 MIME 的回调。
 */
@OptIn(UnstableApi::class)
internal class FallbackSystemVideoMediaCodecSelector(
    private val allowHardware: Boolean,
    private val ffmpegSupportsVideoMime: (String?) -> Boolean = FfmpegLibrary::supportsVideoMime,
) : MediaCodecSelector {
    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean,
    ): MutableList<MediaCodecInfo> {
        if (ffmpegSupportsVideoMime(mimeType)) return ArrayList()
        return filterFallbackCodecs(
            codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder),
            allowHardware = allowHardware,
        )
    }

    /** 提供系统兜底视频解码器的筛选辅助函数，便于纯 JVM 单元测试验证过滤规则。 */
    internal companion object {
        /**
         * 按当前模式筛选 FFmpeg 未覆盖格式的系统兜底解码器。
         *
         * @param codecs 系统返回的全量解码器信息列表。
         * @param allowHardware 是否允许包含真实硬件解码器。
         * @return 符合兜底策略的可变解码器列表。
         */
        internal fun filterFallbackCodecs(
            codecs: List<MediaCodecInfo>,
            allowHardware: Boolean,
        ): MutableList<MediaCodecInfo> =
            codecs.filterTo(ArrayList()) { info ->
                allowHardware || !HardwareOnlyMediaCodecSelector.isRealHardwareCodec(info)
            }

        /**
         * 判断指定视频 MIME 与候选解码器是否应由系统兜底选择器放行。
         *
         * @param mimeType 视频轨道的 MIME 类型。
         * @param decoderName 解码器注册名。
         * @param hardwareAccelerated 系统声明是否具备硬件加速能力。
         * @param softwareOnly 系统声明是否为纯软件实现。
         * @param allowHardware 是否允许放行真实硬件解码器。
         * @param ffmpegSupportsVideoMime 判定 FFmpeg 是否已覆盖该 MIME 的回调。
         * @return 应由系统兜底解码器接管时返回真。
         */
        internal fun acceptsCodec(
            mimeType: String?,
            decoderName: String,
            hardwareAccelerated: Boolean,
            softwareOnly: Boolean,
            allowHardware: Boolean,
            ffmpegSupportsVideoMime: (String?) -> Boolean = FfmpegLibrary::supportsVideoMime,
        ): Boolean {
            if (ffmpegSupportsVideoMime(mimeType)) return false
            val isRealHw = HardwareOnlyMediaCodecSelector.isRealHardwareCodec(decoderName, hardwareAccelerated, softwareOnly)
            return allowHardware || !isRealHw
        }
    }
}

/**
 * 扩展 Media3 [MediaCodecVideoRenderer]，支持音频延迟偏移补偿与高规格 Profile 精确让位。
 *
 * 当硬件解码器对高规格 Profile（如 10-bit H.264 Hi10P 或超分辨率）返回
 * `FORMAT_EXCEEDS_CAPABILITIES` 时，主动降级为 `FORMAT_UNSUPPORTED_SUBTYPE`，防止硬件渲染器
 * 抢占轨道而阻塞排在第二位的 [FfmpegVideoRenderer]。
 *
 * @param context 应用上下文。
 * @param codecAdapterFactory MediaCodec 适配器工厂。
 * @param mediaCodecSelector 解码器选择器，默认传入 [HardwareOnlyMediaCodecSelector]。
 * @param allowedJoiningTimeMs 允许追帧加入的最大时长，单位毫秒。
 * @param enableDecoderFallback 是否允许同硬件解码器列表内顺延回退。
 * @param eventHandler 事件回调处理器。
 * @param eventListener 视频渲染事件监听器。
 * @param audioDelayOffsetUsProvider 提供音频相对画面延迟（微秒）的回调。
 * @param rendererName 可选的自定义渲染器名称，为空时沿用父类名称。
 * @param selfBackend 当前渲染器对应的统一路由后端标识（芯片硬解或系统兜底），非空时启用统一路由精准让位。
 * @param decoderRouter 可选的统一音视频解码路由器。
 * @param hardwareSupportsVideoFormat 判定真实芯片硬解是否支持该格式的回调。
 * @param ffmpegSupportsVideoFormat 判定内置 FFmpeg 是否支持该格式的回调。
 * @param fallbackSystemSupportsVideoFormat 判定系统视频兜底是否支持该格式的回调。
 */
@OptIn(UnstableApi::class)
@Suppress("LongParameterList") // 透传 MediaCodecVideoRenderer 标准构造依赖并附加音频偏移、路由让位与自定义名称。
internal class AudioDelayMediaCodecVideoRenderer(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    allowedJoiningTimeMs: Long = DEFAULT_ALLOWED_JOINING_TIME_MS,
    enableDecoderFallback: Boolean = true,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    private val audioDelayOffsetUsProvider: () -> Long,
    private val rendererName: String? = null,
    private val selfBackend: DecoderBackendId? = null,
    private val decoderRouter: DecoderRouter? = null,
    private val hardwareSupportsVideoFormat: (Format) -> Boolean = { false },
    private val ffmpegSupportsVideoFormat: (Format) -> Boolean = { false },
    private val fallbackSystemSupportsVideoFormat: (Format) -> Boolean = { false },
) : MediaCodecVideoRenderer(
        Builder(context)
            .setCodecAdapterFactory(codecAdapterFactory)
            .setMediaCodecSelector(mediaCodecSelector)
            .setAllowedJoiningTimeMs(allowedJoiningTimeMs)
            .setEnableDecoderFallback(enableDecoderFallback)
            .setEventHandler(eventHandler)
            .setEventListener(eventListener)
            .setMaxDroppedFramesToNotify(MAX_DROPPED_FRAMES_TO_NOTIFY),
    ) {
    private val mediaCodecSelectorRef: MediaCodecSelector = mediaCodecSelector

    /**
     * 不含路由让位地查询底层 `MediaCodecVideoRenderer` 是否能直接完整解码给定视频格式。
     *
     * @param format 待评估视频轨道格式。
     * @return 降级高规格 Profile 后仍返回 `FORMAT_HANDLED` 时为真。
     */
    fun supportsFormatDirectly(format: Format): Boolean =
        runCatching {
            val caps = downgradeUnsupportedHardwareProfile(super.supportsFormat(mediaCodecSelectorRef, format))
            RendererCapabilities.getFormatSupport(caps) == C.FORMAT_HANDLED
        }.getOrDefault(false)

    override fun getName(): String = rendererName ?: super.getName()

    override fun supportsFormat(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
    ): Int {
        val baseCaps = downgradeUnsupportedHardwareProfile(super.supportsFormat(mediaCodecSelector, format))
        val handled = RendererCapabilities.getFormatSupport(baseCaps) == C.FORMAT_HANDLED
        val backend = selfBackend
        val router = decoderRouter
        if (handled && backend != null && router != null) {
            val hwSupported = if (backend == DecoderBackendId.HardwareVideo) true else hardwareSupportsVideoFormat(format)
            val fbSupported =
                if (backend == DecoderBackendId.FallbackSystemVideo) true else fallbackSystemSupportsVideoFormat(format)
            if (router.shouldVideoRendererYield(
                    selfBackend = backend,
                    format = format,
                    hardwareSupported = hwSupported,
                    ffmpegSupported = ffmpegSupportsVideoFormat(format),
                    fallbackSystemSupported = fbSupported,
                )
            ) {
                return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
            }
        }
        return baseCaps
    }

    override fun render(
        positionUs: Long,
        elapsedRealtimeUs: Long,
    ) {
        val adjusted = (positionUs + audioDelayOffsetUsProvider()).coerceAtLeast(0L)
        super.render(adjusted, elapsedRealtimeUs)
    }

    /** 提供硬件格式能力判定辅助函数，确保不支持的高规格 Profile 无缝让位软解。 */
    internal companion object {
        /**
         * 将 `FORMAT_EXCEEDS_CAPABILITIES` 降级为 `FORMAT_UNSUPPORTED_SUBTYPE`，其余能力掩码原样保留。
         *
         * @param capabilities 父类 [MediaCodecVideoRenderer.supportsFormat] 返回的原始能力位掩码。
         * @return 规范化后的渲染器支持能力位掩码。
         */
        internal fun downgradeUnsupportedHardwareProfile(capabilities: Int): Int =
            if (RendererCapabilities.getFormatSupport(capabilities) == C.FORMAT_EXCEEDS_CAPABILITIES) {
                RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
            } else {
                capabilities
            }
    }
}

/**
 * 扩展 Media3 [MediaCodecAudioRenderer]，支持在开启立体声下混时将多声道音轨精准让位给 FFmpeg。
 *
 * 当 [yieldMultiChannelToFfmpeg] 为真且音轨声道数超过 2 且 FFmpeg 支持该编码时，返回
 * `FORMAT_UNSUPPORTED_SUBTYPE`，确保 5.1/7.1 音轨由 [FfmpegAudioRenderer] 执行 ITU-R BS.775
 * 下混，而普通双声道 AAC 等音轨仍由系统解码器低功耗处理。
 *
 * @param context 应用上下文。
 * @param codecAdapterFactory MediaCodec 适配器工厂。
 * @param mediaCodecSelector 音频解码器选择器。
 * @param enableDecoderFallback 是否允许解码器初始化失败时顺延回退。
 * @param eventHandler 事件回调处理器。
 * @param eventListener 音频渲染事件监听器。
 * @param audioSink 下游音频输出槽。
 * @param yieldMultiChannelToFfmpeg 是否将超过 2 声道的音轨让位给 FFmpeg 或音频插件由宿主统一下混。
 * @param ffmpegSupportsAudioMime 判定 FFmpeg 是否支持该音频 MIME 的回调，默认使用 [FfmpegLibrary.supportsAudioMime]。
 * @param decoderRouter 可选的统一音频路由器，用于感知可用音频插件下混让位与格式级首选让位。
 */
@OptIn(UnstableApi::class)
@Suppress("LongParameterList") // 透传 MediaCodecAudioRenderer 构造依赖并注入统一选路与下混让位策略。
internal class DownmixAwareMediaCodecAudioRenderer(
    context: Context,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    mediaCodecSelector: MediaCodecSelector,
    enableDecoderFallback: Boolean = true,
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink,
    private val yieldMultiChannelToFfmpeg: Boolean = false,
    private val ffmpegSupportsAudioMime: (String?) -> Boolean = FfmpegLibrary::supportsAudioMime,
    private val decoderRouter: DecoderRouter? = null,
) : MediaCodecAudioRenderer(
        context,
        codecAdapterFactory,
        mediaCodecSelector,
        enableDecoderFallback,
        eventHandler,
        eventListener,
        audioSink,
    ) {
    private val mediaCodecSelectorRef: MediaCodecSelector = mediaCodecSelector

    /**
     * 不含路由让位地查询系统 `MediaCodec` 与当前 `AudioSink` 是否可直接完整解码该音轨。
     *
     * @param format 待评估音频格式。
     * @return 底层 `MediaCodecAudioRenderer.supportsFormat` 返回 `FORMAT_HANDLED` 时为真。
     */
    fun supportsFormatDirectly(format: Format): Boolean =
        runCatching {
            RendererCapabilities.getFormatSupport(super.supportsFormat(mediaCodecSelectorRef, format)) ==
                C.FORMAT_HANDLED
        }.getOrDefault(false)

    override fun supportsFormat(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
    ): Int {
        val pluginSupports = decoderRouter?.hasEligibleAudioPlugin(format) == true
        if (shouldYieldToFfmpeg(
                sampleMimeType = format.sampleMimeType,
                channelCount = format.channelCount,
                yieldMultiChannelToFfmpeg = yieldMultiChannelToFfmpeg,
                ffmpegSupportsAudioMime = ffmpegSupportsAudioMime,
                pluginSupportsAudio = pluginSupports,
            )
        ) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        val baseCaps = super.supportsFormat(mediaCodecSelector, format)
        val systemHandled = RendererCapabilities.getFormatSupport(baseCaps) == C.FORMAT_HANDLED
        if (systemHandled &&
            decoderRouter?.shouldAudioRendererYield(
                selfBackend = DecoderBackendId.System,
                format = format,
                systemSupported = true,
                ffmpegSupported = FfmpegLibrary.isAvailable() && ffmpegSupportsAudioMime(format.sampleMimeType),
            ) == true
        ) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        return baseCaps
    }

    /** 提供多声道音轨向 FFmpeg 或音频插件下混管线让位的纯判定逻辑。 */
    internal companion object {
        /**
         * 判断当前音频轨是否应由系统音频渲染器让位给 [FfmpegAudioRenderer] 或 [PluginAudioRenderer]。
         *
         * @param sampleMimeType 音频轨道的 MIME 类型。
         * @param channelCount 音频轨道声明的声道数。
         * @param yieldMultiChannelToFfmpeg 是否开启了多声道立体声下混让位。
         * @param ffmpegSupportsAudioMime 判定 FFmpeg 是否可软解该 MIME 的回调。
         * @param pluginSupportsAudio 是否存在健康可用的第三方音频插件可解该格式。
         * @return 需交由软解/插件并由宿主执行 ITU-R BS.775 立体声下混时返回真。
         */
        internal fun shouldYieldToFfmpeg(
            sampleMimeType: String?,
            channelCount: Int,
            yieldMultiChannelToFfmpeg: Boolean,
            ffmpegSupportsAudioMime: (String?) -> Boolean = FfmpegLibrary::supportsAudioMime,
            pluginSupportsAudio: Boolean = false,
        ): Boolean =
            yieldMultiChannelToFfmpeg &&
                channelCount > STEREO_CHANNEL_COUNT &&
                (ffmpegSupportsAudioMime(sampleMimeType) || pluginSupportsAudio)
    }
}

/**
 * 继承 Media3 [DefaultRenderersFactory] 的混合编解码渲染器工厂。
 *
 * 严格遵循 Media3 官方 `EXTENSION_RENDERER_MODE_ON` / `EXTENSION_RENDERER_MODE_PREFER` 扩展渲染器
 * 优先级契约与 `setEnableDecoderFallback(true)`，以类型安全方式直接注入 FFmpeg 软解渲染器：
 * - 视频：`hardwareEnabled == true` 时依次装配仅真硬解的 [AudioDelayMediaCodecVideoRenderer]、
 *   [FfmpegVideoRenderer] 与 FFmpeg 未覆盖格式（如 H.263）的系统兜底渲染器；`hardwareEnabled == false`
 *   时依次装配 [FfmpegVideoRenderer]（含 `libdav1d`）与仅系统软解兜底渲染器。
 * - 音频：共享禁用浮点直出以保证 [AudioEffectsProcessor]（10 段均衡器与增益）和 Sonic 软件倍速/保调
 *   处理链始终生效的 [DefaultAudioSink]，按扩展模式决定 [DownmixAwareMediaCodecAudioRenderer] 与
 *   [FfmpegAudioRenderer] 顺序。
 * - 字幕：挂载自定义 [JustPlayerSubtitleRenderer]（ASS/SSA 矢量字幕）与 [TextRenderer]（图形字幕）。
 *
 * @param context 应用上下文。
 * @param options 本次播放会话的解码与渲染选项。
 * @param videoFrameSink 承接 FFmpeg 视频软解 YUV 帧的 OpenGL ES 2 帧槽。
 * @param audioEffectsProcessor 挂载 10 段均衡器、软件音量增益与输出块统计的音频处理器。
 * @param audioDelayUsProvider 实时读取音频延迟偏移（微秒）的回调。
 * @param subtitleDelayUsProvider 实时读取字幕延迟偏移（微秒）的回调。
 * @param defaultCharsetProvider 实时读取用户默认非 UTF-8 字幕字符集的回调。
 * @param onSubtitleRendererCreated 创建 [JustPlayerSubtitleRenderer] 时的注册回调。
 * @param onSubtitleUpdate 内嵌文本字幕更新回调。
 * @param hostStereoDownmixProcessor 宿主统一 ITU-R BS.775 多声道立体声下混处理器。
 * @param floatToPcm16BridgeProcessor 宿主浮点到 16-bit PCM 量化桥接处理器（衔接下游 Sonic 倍速保调）。
 * @param decoderRouter 可选的统一音视频解码路由器；非空且提供会话打开器时仅装配唯一一个音频插件与唯一一个视频插件渲染器。
 * @param pluginAudioSessionOpener 可选的隔离音频插件会话打开器。
 * @param onPluginAudioBackendFailed 插件音频后端故障通知回调。
 * @param onPluginAudioDecoderActive 插件音频解码器激活或输出参数变化回调。
 * @param onPluginAudioActiveStateChanged 插件音频完整激活状态（含活跃组件与首帧就绪状态）回调。
 * @param pluginVideoFrameSink 可选承接已校验 8 位插件视频帧的通用软件帧槽；非空且提供 [pluginVideoSessionOpener] 时装配唯一 [PluginVideoRenderer]。
 * @param pluginVideoSessionOpener 可选的隔离 8 位视频插件会话打开器。
 * @param onPluginVideoBackendFailed 插件视频后端故障通知回调。
 * @param onPluginVideoActiveStateChanged 插件视频完整激活状态（含活跃组件、版本、色彩与首帧就绪状态）回调。
 * @param onPluginVideoMetricsUpdated 插件视频会话帧指标更新回调。
 * @param dropLatePluginVideoFrames 是否允许视频插件渲染器按播放时钟丢弃滞后呈现帧（默认真）。
 */
@OptIn(UnstableApi::class)
@Suppress("LongParameterList") // 聚合单次会话全部渲染管线协作者，避免隐式全局状态。
internal class HybridRenderersFactory(
    context: Context,
    private val options: ExoFfmpegOptions,
    private val videoFrameSink: FfmpegVideoFrameSink,
    private val audioEffectsProcessor: AudioEffectsProcessor,
    private val audioDelayUsProvider: () -> Long,
    private val subtitleDelayUsProvider: () -> Long,
    private val defaultCharsetProvider: () -> Charset,
    private val onSubtitleRendererCreated: (JustPlayerSubtitleRenderer) -> Unit,
    private val onSubtitleUpdate: (SubtitleDocument?, List<SubtitleCueEvent>, Long) -> Unit,
    private val hostStereoDownmixProcessor: HostStereoDownmixAudioProcessor =
        HostStereoDownmixAudioProcessor(stereoDownmixEnabled = options.stereoDownmixEnabled),
    private val floatToPcm16BridgeProcessor: FloatToPcm16BridgeAudioProcessor = FloatToPcm16BridgeAudioProcessor(),
    private val decoderRouter: DecoderRouter? = null,
    private val pluginAudioSessionOpener: PluginAudioSessionOpener? = null,
    private val onPluginAudioBackendFailed: (
        trackId: String,
        component: PluginComponentId,
        versionCode: Long,
        sessionId: String,
        category: PluginFailureCategory,
        reason: String,
    ) -> Unit = { _, _, _, _, _, _ -> },
    private val onPluginAudioDecoderActive: (
        decoderName: String?,
        outputFloat: Boolean,
        sourceChannels: Int,
    ) -> Unit = { _, _, _ -> },
    private val onPluginAudioActiveStateChanged: (PluginAudioActiveState) -> Unit = {},
    private val pluginVideoFrameSink: SoftwareVideoFrameSink? = videoFrameSink as? SoftwareVideoFrameSink,
    private val pluginVideoSessionOpener: PluginVideoSessionOpener? = null,
    private val onPluginVideoBackendFailed: (
        trackId: String,
        component: PluginComponentId,
        versionCode: Long,
        sessionId: String,
        category: PluginFailureCategory,
        reason: String,
    ) -> Unit = { _, _, _, _, _, _ -> },
    private val onPluginVideoActiveStateChanged: (PluginVideoActiveState) -> Unit = {},
    private val onPluginVideoMetricsUpdated: (PluginVideoSessionMetrics) -> Unit = {},
    private val dropLatePluginVideoFrames: Boolean = true,
) : DefaultRenderersFactory(context) {
    @Volatile
    private var systemAudioRenderer: DownmixAwareMediaCodecAudioRenderer? = null

    @Volatile
    private var hardwareVideoRenderer: AudioDelayMediaCodecVideoRenderer? = null

    @Volatile
    private var fallbackSystemVideoRenderer: AudioDelayMediaCodecVideoRenderer? = null

    /** 当前构建出的唯一第三方视频插件渲染器实例（供单实例/预算受限逐帧串行交接使用）。 */
    @Volatile
    var pluginVideoRenderer: PluginVideoRenderer? = null
        private set

    init {
        setExtensionRendererMode(resolveExtensionRendererMode(options))
        setEnableDecoderFallback(true)
    }

    /**
     * 查询当前工厂装配的系统音频渲染器（不含路由让位）是否能直接完整解码给定音频格式。
     *
     * @param format 待评估音频轨道格式。
     * @return 系统 `MediaCodecAudioRenderer` 可直接 `FORMAT_HANDLED` 时返回真。
     */
    fun supportsSystemAudioFormat(format: Format): Boolean =
        systemAudioRenderer?.supportsFormatDirectly(format) == true

    /**
     * 查询当前工厂装配的真实芯片硬解渲染器（不含路由让位）是否能直接完整解码给定视频格式。
     *
     * @param format 待评估视频轨道格式。
     * @return 真实芯片硬解可直接 `FORMAT_HANDLED` 时返回真。
     */
    fun supportsHardwareVideoFormat(format: Format): Boolean =
        hardwareVideoRenderer?.supportsFormatDirectly(format) == true

    /**
     * 查询当前工厂装配的系统视频兜底渲染器（不含路由让位）是否能直接完整解码给定视频格式。
     *
     * @param format 待评估视频轨道格式。
     * @return 系统兜底视频解码器可直接 `FORMAT_HANDLED` 时返回真。
     */
    fun supportsFallbackSystemVideoFormat(format: Format): Boolean =
        fallbackSystemVideoRenderer?.supportsFormatDirectly(format) == true

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        hostStereoDownmixProcessor.setStereoDownmixEnabled(options.stereoDownmixEnabled)
        hostStereoDownmixProcessor.setForceDownmixForUnsupportedOutput(false)
        // 通过 HostProcessingAudioSink 在进入 DefaultAudioSink（Sonic 倍速保调 + AudioTrack）前完成
        // 浮点 10 段均衡/增益 -> 统一 ITU-R BS.775 下混 -> Float->S16 量化，彻底避免 Media3 抢先转 16 位或跳过处理链
        val baseSink =
            DefaultAudioSink
                .Builder(context)
                .setEnableFloatOutput(false)
                .setEnableAudioOutputPlaybackParameters(false)
                .build()
        return HostProcessingAudioSink(
            delegate = baseSink,
            effectsProcessor = audioEffectsProcessor,
            downmixProcessor = hostStereoDownmixProcessor,
            floatBridgeProcessor = floatToPcm16BridgeProcessor,
        )
    }

    @Suppress("LongParameterList") // 覆写 Media3 DefaultRenderersFactory 标准签名。
    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: @ExtensionRendererMode Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        val systemRenderer =
            DownmixAwareMediaCodecAudioRenderer(
                context = context,
                codecAdapterFactory = codecAdapterFactory,
                mediaCodecSelector = mediaCodecSelector,
                enableDecoderFallback = enableDecoderFallback,
                eventHandler = eventHandler,
                eventListener = eventListener,
                audioSink = audioSink,
                yieldMultiChannelToFfmpeg = options.stereoDownmixEnabled,
                decoderRouter = decoderRouter,
            )
        systemAudioRenderer = systemRenderer
        out.add(systemRenderer)
        val systemSupportsFormat: (Format) -> Boolean = { fmt -> systemRenderer.supportsFormatDirectly(fmt) }
        val ffmpegSupportsFormat: (Format) -> Boolean = { fmt ->
            FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsAudioMime(fmt.sampleMimeType)
        }
        val extensionIndex = resolveAudioExtensionInsertIndex(extensionRendererMode, out.size)
        if (extensionIndex != null) {
            out.add(
                extensionIndex,
                FfmpegAudioRenderer(
                    eventHandler = eventHandler,
                    eventListener = eventListener,
                    audioSink = audioSink,
                    forceStereoDownmix = options.stereoDownmixEnabled,
                    decoderRouter = decoderRouter,
                    systemSupportsAudioFormat = systemSupportsFormat,
                ),
            )
        }
        // 严格保证工厂中只添加一个 PluginAudioRenderer（插件数量不改变 Renderer 数量）
        if (decoderRouter != null && pluginAudioSessionOpener != null) {
            val pluginInsertIndex =
                if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER) {
                    (extensionIndex ?: 0) + if (extensionIndex != null) 1 else 0
                } else {
                    out.size
                }
            out.add(
                pluginInsertIndex,
                PluginAudioRenderer(
                    eventHandler = eventHandler,
                    eventListener = eventListener,
                    audioSink = audioSink,
                    router = decoderRouter,
                    sessionOpener = pluginAudioSessionOpener,
                    hostDownmixProcessor = hostStereoDownmixProcessor,
                    systemSupportsAudioFormat = systemSupportsFormat,
                    ffmpegSupportsAudioFormat = ffmpegSupportsFormat,
                    onBackendFailed = onPluginAudioBackendFailed,
                    onPluginDecoderActive = onPluginAudioDecoderActive,
                    onPluginActiveStateChanged = onPluginAudioActiveStateChanged,
                ),
            )
        }
    }

    @Suppress("LongParameterList") // 覆写 Media3 DefaultRenderersFactory 标准签名。
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: @ExtensionRendererMode Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        val router = decoderRouter
        val hwSupports: (Format) -> Boolean = { fmt -> hardwareVideoRenderer?.supportsFormatDirectly(fmt) == true }
        val ffmpegSupports: (Format) -> Boolean = { fmt ->
            FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsVideoMime(fmt.sampleMimeType)
        }
        val fallbackSupports: (Format) -> Boolean = { fmt -> fallbackSystemVideoRenderer?.supportsFormatDirectly(fmt) == true }

        val hwRenderer =
            if (options.hardwareEnabled) {
                AudioDelayMediaCodecVideoRenderer(
                    context = context,
                    codecAdapterFactory = codecAdapterFactory,
                    mediaCodecSelector = HardwareOnlyMediaCodecSelector,
                    allowedJoiningTimeMs = allowedVideoJoiningTimeMs,
                    enableDecoderFallback = enableDecoderFallback,
                    eventHandler = eventHandler,
                    eventListener = eventListener,
                    audioDelayOffsetUsProvider = audioDelayUsProvider,
                    selfBackend = DecoderBackendId.HardwareVideo,
                    decoderRouter = router,
                    hardwareSupportsVideoFormat = hwSupports,
                    ffmpegSupportsVideoFormat = ffmpegSupports,
                    fallbackSystemSupportsVideoFormat = fallbackSupports,
                )
            } else {
                null
            }
        hardwareVideoRenderer = hwRenderer

        val fallbackSelector =
            if (router != null) {
                // 接入统一视频路由器后，兜底选择器不再静态按 FFmpeg 屏蔽，让位全权由路由器按当前未失败健康候选动态判定
                FallbackSystemVideoMediaCodecSelector(
                    allowHardware = options.hardwareEnabled,
                    ffmpegSupportsVideoMime = { false },
                )
            } else {
                FallbackSystemVideoMediaCodecSelector(allowHardware = options.hardwareEnabled)
            }
        val fallbackRenderer =
            AudioDelayMediaCodecVideoRenderer(
                context = context,
                codecAdapterFactory = codecAdapterFactory,
                mediaCodecSelector = fallbackSelector,
                allowedJoiningTimeMs = allowedVideoJoiningTimeMs,
                enableDecoderFallback = enableDecoderFallback,
                eventHandler = eventHandler,
                eventListener = eventListener,
                audioDelayOffsetUsProvider = audioDelayUsProvider,
                rendererName = FALLBACK_SYSTEM_VIDEO_RENDERER_NAME,
                selfBackend = DecoderBackendId.FallbackSystemVideo,
                decoderRouter = router,
                hardwareSupportsVideoFormat = hwSupports,
                ffmpegSupportsVideoFormat = ffmpegSupports,
                fallbackSystemSupportsVideoFormat = fallbackSupports,
            )
        fallbackSystemVideoRenderer = fallbackRenderer

        val ffmpegRenderer =
            FfmpegVideoRenderer(
                eventHandler = eventHandler,
                eventListener = eventListener,
                config =
                    FfmpegVideoConfig(
                        deblockingMode = options.deblockingMode,
                        frameSkipEnabled = options.frameSkipEnabled,
                        toneMapHdrToSdr = options.toneMapHdrToSdr,
                    ),
                frameSink = videoFrameSink,
                audioDelayOffsetUsProvider = audioDelayUsProvider,
                decoderRouter = router,
                hardwareSupportsVideoFormat = hwSupports,
                fallbackSystemSupportsVideoFormat = fallbackSupports,
            )

        // 严格顺序：真实芯片硬解 -> 内置 FFmpeg 软解 -> 唯一 PluginVideoRenderer -> 系统兜底
        hwRenderer?.let(out::add)
        out.add(ffmpegRenderer)
        val pluginSink = pluginVideoFrameSink
        if (router != null && pluginVideoSessionOpener != null && pluginSink != null) {
            val renderer =
                PluginVideoRenderer(
                    eventHandler = eventHandler,
                    eventListener = eventListener,
                    router = router,
                    sessionOpener = pluginVideoSessionOpener,
                    frameSink = pluginSink,
                    audioDelayOffsetUsProvider = audioDelayUsProvider,
                    hardwareSupportsVideoFormat = hwSupports,
                    ffmpegSupportsVideoFormat = ffmpegSupports,
                    fallbackSystemSupportsVideoFormat = fallbackSupports,
                    dropLateFramesEnabled = dropLatePluginVideoFrames,
                    onBackendFailed = onPluginVideoBackendFailed,
                    onPluginActiveStateChanged = onPluginVideoActiveStateChanged,
                    onMetricsUpdated = onPluginVideoMetricsUpdated,
                )
            pluginVideoRenderer = renderer
            out.add(renderer)
        } else {
            pluginVideoRenderer = null
        }
        out.add(fallbackRenderer)
    }

    override fun buildTextRenderers(
        context: Context,
        output: TextOutput,
        outputLooper: Looper,
        extensionRendererMode: @ExtensionRendererMode Int,
        out: ArrayList<Renderer>,
    ) {
        out.add(
            JustPlayerSubtitleRenderer(
                callbackHandler = Handler(outputLooper),
                defaultCharsetProvider = defaultCharsetProvider,
                subtitleDelayUsProvider = subtitleDelayUsProvider,
                onSubtitleUpdate = onSubtitleUpdate,
            ).also(onSubtitleRendererCreated),
        )
        out.add(TextRenderer(output, outputLooper))
    }

    /** 提供扩展渲染器模式决策与音频扩展插入索引计算工具，便于单元测试验证路由契约。 */
    internal companion object {
        /**
         * 根据本次会话解码选项解析 Media3 扩展渲染器优先级模式。
         *
         * @param options 当前会话映射后的解码与音频选项。
         * @return 纯软解或优先 FFmpeg 音频时返回 `EXTENSION_RENDERER_MODE_PREFER`，否则返回 `EXTENSION_RENDERER_MODE_ON`。
         */
        internal fun resolveExtensionRendererMode(options: ExoFfmpegOptions): @ExtensionRendererMode Int =
            if (!options.hardwareEnabled || options.preferFfmpegAudio) {
                EXTENSION_RENDERER_MODE_PREFER
            } else {
                EXTENSION_RENDERER_MODE_ON
            }

        /**
         * 根据扩展渲染器模式计算 [FfmpegAudioRenderer] 在音频渲染器队列中的插入位置。
         *
         * @param extensionRendererMode 当前生效的 Media3 扩展渲染器模式。
         * @param currentCount 已添加的基础音频渲染器数量。
         * @return 插入索引（`PREFER` 为 `0`，`ON` 为末尾）；模式为 `OFF` 时返回空表示不注入。
         */
        internal fun resolveAudioExtensionInsertIndex(
            extensionRendererMode: @ExtensionRendererMode Int,
            currentCount: Int,
        ): Int? =
            when (extensionRendererMode) {
                EXTENSION_RENDERER_MODE_OFF -> null
                EXTENSION_RENDERER_MODE_PREFER -> 0
                else -> currentCount
            }
    }
}

/**
 * 描述一条已加载到内存的外挂字幕轨道。
 *
 * @property id 稳定的引擎外挂字幕轨标识（格式 `ext:<序号>`）。
 * @property uri 外挂字幕来源 URI。
 * @property label 展示给用户的字幕文件名。
 * @property document 已解析的完整字幕文档。
 * @property formatLabel 规范化的字幕格式标签（如 ASS、SRT、WebVTT）。
 */
internal data class ExternalSubtitleEntry(
    val id: String,
    val uri: Uri,
    val label: String,
    val document: SubtitleDocument,
    val formatLabel: String? = null,
)

/**
 * 管理当前播放会话加载的全部外挂字幕文件，提供 URI 去重、编码自动检测、缓存引用计数保护与完整文本解析。
 */
internal class ExternalSubtitleStore {
    private val lock = Any()
    private val entries = linkedMapOf<Uri, ExternalSubtitleEntry>()
    private val pinnedFiles = HashMap<Uri, File>()
    private var nextIndex = 1
    private var clearGeneration = 0L

    /** 返回当前已加载的全部外挂字幕条目，保持添加顺序。 */
    fun all(): List<ExternalSubtitleEntry> = synchronized(lock) { entries.values.toList() }

    /**
     * 按轨道标识查找已加载的外挂字幕条目。
     *
     * @param id 外挂字幕轨标识。
     * @return 匹配条目，未找到时为空。
     */
    fun findById(id: String): ExternalSubtitleEntry? = synchronized(lock) { entries.values.firstOrNull { it.id == id } }

    /**
     * 从本地文件或 `content://` URI 流式转码并构建外挂字幕文档；相同 URI 复用既有标识。
     *
     * 若输入 `file://` 已位于应用 `cacheDir/subtitles` 目录（已由 `SubtitleLoader` 完成转码落盘），
     * 则零拷贝直接复用；成功注册后对其底层缓存文件调用 [SubtitleEncodingConverter.pinCacheFile] 防止被配额修剪误删；
     * 所有读取、转码或校验异常安全捕获并返回 `null`。
     *
     * @param context 应用上下文，用于读取 `content://` 流、访问缓存目录与解析显示文件名。
     * @param uri 外挂字幕 URI。
     * @param fallbackCharset 非 UTF-8 文件的回退字符集。
     * @param displayName 可选的原始字幕展示名称，为空时由 URI 推断。
     * @return 注册成功的外挂字幕条目；读取、转码或解析失败时为空。
     */
    fun addOrGet(
        context: Context,
        uri: Uri,
        fallbackCharset: Charset,
        displayName: String? = null,
    ): ExternalSubtitleEntry? {
        val preferredName = displayName?.takeIf(String::isNotBlank)
        val startClearGen: Long
        synchronized(lock) {
            val existing = entries[uri]
            if (existing != null) {
                return if (preferredName != null && existing.label != preferredName) {
                    existing.copy(label = preferredName).also { entries[uri] = it }
                } else {
                    existing
                }
            }
            startClearGen = clearGeneration
        }
        val resolvedName = preferredName ?: resolveDisplayName(context, uri)
        val extension = resolvedName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val (utf8File, document) = loadAndPinDocumentSafely(context, uri, extension, fallbackCharset) ?: return null
        return registerPinnedEntry(uri, resolvedName, extension, utf8File, document, startClearGen)
    }

    @Suppress("TooGenericExceptionCaught") // 捕获解析或转码异常并在失败时对称释放 pin，保持失败返回 null 的容错契约。
    private fun loadAndPinDocumentSafely(
        context: Context,
        uri: Uri,
        extension: String,
        fallbackCharset: Charset,
    ): Pair<File, SubtitleDocument>? {
        val utf8File = resolveUtf8SubtitleFile(context, uri, extension, fallbackCharset) ?: return null
        SubtitleEncodingConverter.pinCacheFile(utf8File)
        val document =
            try {
                SubtitleParser.loadExternalDocument(utf8File, extension = extension)
            } catch (_: SubtitleTooLarge) {
                SubtitleEncodingConverter.unpinCacheFile(utf8File)
                RedactingLogger.w("ExternalSubtitleStore", "外挂字幕事件规模超出当前堆内存预算，已拒绝加载并释放缓存保护")
                return null
            } catch (e: Exception) {
                SubtitleEncodingConverter.unpinCacheFile(utf8File)
                RedactingLogger.w("ExternalSubtitleStore", "解析外挂字幕失败（error=${e.javaClass.simpleName}），已释放缓存保护")
                return null
            }
        if (!document.hasAnyEvents && document.format != SubtitleFormatKind.ASS_SSA) {
            SubtitleEncodingConverter.unpinCacheFile(utf8File)
            return null
        }
        return utf8File to document
    }

    @Suppress("LongParameterList") // 锁内一次性核对清空代数、去重并登记缓存文件 pin 映射。
    private fun registerPinnedEntry(
        uri: Uri,
        resolvedName: String,
        extension: String,
        utf8File: File,
        document: SubtitleDocument,
        startClearGen: Long,
    ): ExternalSubtitleEntry? =
        synchronized(lock) {
            if (clearGeneration != startClearGen) {
                SubtitleEncodingConverter.unpinCacheFile(utf8File)
                return@synchronized null
            }
            val raced = entries[uri]
            if (raced != null) {
                SubtitleEncodingConverter.unpinCacheFile(utf8File)
                return@synchronized raced
            }
            val id = "ext:${nextIndex++}"
            val formatLabel = TrackMetadataFormatter.formatSubtitleExtension(extension)
            ExternalSubtitleEntry(
                id = id,
                uri = uri,
                label = resolvedName,
                document = document,
                formatLabel = formatLabel,
            ).also {
                entries[uri] = it
                pinnedFiles[uri] = utf8File
            }
        }

    /**
     * 按外挂轨道标识移除对应的已加载字幕条目，并对称释放其底层缓存文件的活跃引用计数。
     *
     * @param id 待移除的外挂字幕轨标识。
     * @return 成功找到并移除时为真。
     */
    fun removeById(id: String): Boolean {
        val unpinned =
            synchronized(lock) {
                val target = entries.entries.firstOrNull { it.value.id == id } ?: return false
                entries.remove(target.key)
                pinnedFiles.remove(target.key)
            }
        unpinned?.let(SubtitleEncodingConverter::unpinCacheFile)
        return true
    }

    /** 清空全部已加载的外挂字幕条目（切换媒体时调用），并对称释放全部缓存文件引用计数。 */
    fun clear() {
        val toUnpin =
            synchronized(lock) {
                clearGeneration++
                val files = pinnedFiles.values.toList()
                pinnedFiles.clear()
                entries.clear()
                nextIndex = 1
                files
            }
        toUnpin.forEach(SubtitleEncodingConverter::unpinCacheFile)
    }

    @Suppress("TooGenericExceptionCaught") // 捕获外挂字幕流式转码、编码或体积超限异常并安全返回 null。
    private fun resolveUtf8SubtitleFile(
        context: Context,
        uri: Uri,
        extension: String,
        fallbackCharset: Charset,
    ): File? =
        try {
            val cacheDir = File(context.cacheDir, "subtitles")
            when (uri.scheme) {
                "file" -> {
                    val file = uri.path?.let(::File)?.takeIf(File::isFile) ?: return null
                    if (isInsideDirectory(file, cacheDir)) {
                        file
                    } else {
                        if (file.length() > MAX_EXTERNAL_SUBTITLE_BYTES) return null
                        SubtitleEncodingConverter.transcodeToUtf8File(
                            streamOpener = { file.inputStream() },
                            extension = extension,
                            fallbackEncoding = fallbackCharset.name(),
                            cacheDir = cacheDir,
                            maxInputBytes = MAX_EXTERNAL_SUBTITLE_BYTES,
                        )
                    }
                }

                "content" -> {
                    SubtitleEncodingConverter.transcodeToUtf8File(
                        streamOpener = {
                            context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException("无法打开外挂字幕")
                        },
                        extension = extension,
                        fallbackEncoding = fallbackCharset.name(),
                        cacheDir = cacheDir,
                        maxInputBytes = MAX_EXTERNAL_SUBTITLE_BYTES,
                    )
                }

                else -> null
            }
        } catch (_: Exception) {
            null
        }

    private fun isInsideDirectory(
        file: File,
        dir: File,
    ): Boolean {
        val targetPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val dirPath = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        return targetPath.startsWith("$dirPath${File.separator}")
    }

    private fun resolveDisplayName(
        context: Context,
        uri: Uri,
    ): String {
        if (uri.scheme == "content") {
            val queried =
                try {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                } catch (_: Exception) {
                    null
                }
            if (!queried.isNullOrBlank()) return queried
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "外挂字幕"
    }
}
