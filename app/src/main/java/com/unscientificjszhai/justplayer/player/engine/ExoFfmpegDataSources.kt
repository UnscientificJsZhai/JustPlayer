package com.unscientificjszhai.justplayer.player.engine

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.metadata.MetadataOutput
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
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import com.unscientificjszhai.justplayer.data.lan.bridge.SeekPositionMapper
import com.unscientificjszhai.justplayer.domain.model.RandomAccessRemoteStream
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegAudioRenderer
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegVideoConfig
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegVideoRenderer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import androidx.media3.extractor.text.SubtitleParser as Media3SubtitleParser

private const val DEFAULT_ALLOWED_JOINING_TIME_MS = 5_000L
private const val MAX_DROPPED_FRAMES_TO_NOTIFY = 50
private const val MAX_EXTERNAL_SUBTITLE_BYTES = 16 * 1024 * 1024

/**
 * 仅为 [JustPlayerSubtitleRenderer] 接管的文本轨保留原始样本和样式头。
 * PGS 等图形字幕需在提取时转换为 Media3 cues，供 [TextRenderer] 直接渲染。
 *
 * @return 按内嵌字幕的渲染方式配置的 Media3 提取器工厂。
 */
@OptIn(UnstableApi::class)
internal fun createPlaybackExtractorsFactory(): DefaultExtractorsFactory {
    val defaultParsers = DefaultSubtitleParserFactory()
    val subtitleParsers =
        object : Media3SubtitleParser.Factory by defaultParsers {
            override fun supportsFormat(format: Format): Boolean =
                format.sampleMimeType !in JustPlayerSubtitleRenderer.SUPPORTED_TEXT_MIMES && defaultParsers.supportsFormat(format)
        }
    return DefaultExtractorsFactory().setSubtitleParserFactory(subtitleParsers)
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
 * 扩展 Media3 [MediaCodecVideoRenderer]，支持在渲染调度时应用用户的音频延迟偏移。
 *
 * @param context 应用上下文。
 * @param mediaCodecSelector 解码器选择器（默认或纯软解筛选）。
 * @param eventHandler 事件回调处理器。
 * @param eventListener 视频渲染事件监听器。
 * @param audioDelayOffsetUsProvider 提供音频相对画面延迟（微秒）的回调。
 */
@OptIn(UnstableApi::class)
internal class AudioDelayMediaCodecVideoRenderer(
    context: Context,
    mediaCodecSelector: MediaCodecSelector,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    private val audioDelayOffsetUsProvider: () -> Long,
) : MediaCodecVideoRenderer(
        Builder(context)
            .setMediaCodecSelector(mediaCodecSelector)
            .setAllowedJoiningTimeMs(DEFAULT_ALLOWED_JOINING_TIME_MS)
            .setEnableDecoderFallback(true)
            .setEventHandler(eventHandler)
            .setEventListener(eventListener)
            .setMaxDroppedFramesToNotify(MAX_DROPPED_FRAMES_TO_NOTIFY),
    ) {
    override fun render(
        positionUs: Long,
        elapsedRealtimeUs: Long,
    ) {
        val adjusted = (positionUs + audioDelayOffsetUsProvider()).coerceAtLeast(0L)
        super.render(adjusted, elapsedRealtimeUs)
    }
}

/**
 * 按 [ExoFfmpegOptions] 组装 ExoPlayer 渲染器集合的工厂：
 * - 视频：支持硬解优先+FFmpeg 兜底，或纯软解模式（FFmpeg 优先 + 系统纯软解 MediaCodec 兜底 AV1）。
 * - 音频：FFmpeg 软解优先 + MediaCodec 兜底，共用挂载 [AudioEffectsProcessor] 且启用 Sonic 倍速的 [DefaultAudioSink]。
 * - 字幕：自定义 [JustPlayerSubtitleRenderer]（支持 ASS/SSA 矢量与样式）+ 默认 [TextRenderer]（处理图形字幕）。
 *
 * @param context 应用上下文。
 * @param options 本次播放会话的解码与渲染选项。
 * @param audioEffectsProcessor 挂载 10 段均衡器、软件音量增益与输出块统计的音频处理器。
 * @param audioDelayUsProvider 实时读取音频延迟偏移（微秒）的回调。
 * @param subtitleDelayUsProvider 实时读取字幕延迟偏移（微秒）的回调。
 * @param defaultCharsetProvider 实时读取用户默认非 UTF-8 字幕字符集的回调。
 * @param onSubtitleRendererCreated 创建 [JustPlayerSubtitleRenderer] 时的注册回调。
 * @param onSubtitleUpdate 内嵌文本字幕更新回调。
 */
@OptIn(UnstableApi::class)
@Suppress("LongParameterList") // 聚合单次会话全部渲染管线协作者，避免隐式全局状态。
internal class ExoFfmpegRenderersFactory(
    private val context: Context,
    private val options: ExoFfmpegOptions,
    private val audioEffectsProcessor: AudioEffectsProcessor,
    private val audioDelayUsProvider: () -> Long,
    private val subtitleDelayUsProvider: () -> Long,
    private val defaultCharsetProvider: () -> Charset,
    private val onSubtitleRendererCreated: (JustPlayerSubtitleRenderer) -> Unit,
    private val onSubtitleUpdate: (SubtitleDocument?, List<SubtitleCueEvent>, Long) -> Unit,
) : RenderersFactory {
    override fun createRenderers(
        eventHandler: Handler,
        videoRendererEventListener: VideoRendererEventListener,
        audioRendererEventListener: AudioRendererEventListener,
        textRendererOutput: TextOutput,
        metadataRendererOutput: MetadataOutput,
    ): Array<Renderer> {
        val ffmpegVideoConfig =
            FfmpegVideoConfig(
                deblockingMode = options.deblockingMode,
                frameSkipEnabled = options.frameSkipEnabled,
                toneMapHdrToSdr = options.toneMapHdrToSdr,
            )
        val audioSink: AudioSink =
            DefaultAudioSink
                .Builder(context)
                .setAudioProcessors(arrayOf(audioEffectsProcessor))
                .setEnableAudioTrackPlaybackParams(false)
                .build()
        val subtitleRenderer =
            JustPlayerSubtitleRenderer(
                callbackHandler = eventHandler,
                defaultCharsetProvider = defaultCharsetProvider,
                subtitleDelayUsProvider = subtitleDelayUsProvider,
                onSubtitleUpdate = onSubtitleUpdate,
            ).also(onSubtitleRendererCreated)

        val renderers = mutableListOf<Renderer>()
        if (options.hardwareEnabled) {
            val selector = if (options.forceHardware) HARDWARE_FIRST_SELECTOR else MediaCodecSelector.DEFAULT
            renderers +=
                AudioDelayMediaCodecVideoRenderer(
                    context = context,
                    mediaCodecSelector = selector,
                    eventHandler = eventHandler,
                    eventListener = videoRendererEventListener,
                    audioDelayOffsetUsProvider = audioDelayUsProvider,
                )
            renderers +=
                FfmpegVideoRenderer(
                    eventHandler = eventHandler,
                    eventListener = videoRendererEventListener,
                    config = ffmpegVideoConfig,
                    audioDelayOffsetUsProvider = audioDelayUsProvider,
                )
        } else {
            renderers +=
                FfmpegVideoRenderer(
                    eventHandler = eventHandler,
                    eventListener = videoRendererEventListener,
                    config = ffmpegVideoConfig,
                    audioDelayOffsetUsProvider = audioDelayUsProvider,
                )
            renderers +=
                AudioDelayMediaCodecVideoRenderer(
                    context = context,
                    mediaCodecSelector = SOFTWARE_ONLY_SELECTOR,
                    eventHandler = eventHandler,
                    eventListener = videoRendererEventListener,
                    audioDelayOffsetUsProvider = audioDelayUsProvider,
                )
        }
        renderers += FfmpegAudioRenderer(eventHandler, audioRendererEventListener, audioSink)
        renderers +=
            MediaCodecAudioRenderer(
                context,
                MediaCodecSelector.DEFAULT,
                eventHandler,
                audioRendererEventListener,
                audioSink,
            )
        renderers += subtitleRenderer
        renderers += TextRenderer(textRendererOutput, eventHandler.looper)
        return renderers.toTypedArray()
    }

    /** 提供按硬解优先或纯软解筛选系统 MediaCodec 的选择器实现。 */
    private companion object {
        val HARDWARE_FIRST_SELECTOR =
            MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                val all = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                all.sortedByDescending { info -> if (isRealHardwareCodec(info)) 1 else 0 }
            }

        val SOFTWARE_ONLY_SELECTOR =
            MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                MediaCodecSelector.DEFAULT
                    .getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                    .filter { info -> info.softwareOnly }
            }

        private fun isRealHardwareCodec(info: MediaCodecInfo): Boolean =
            info.hardwareAccelerated &&
                !info.name.contains("goldfish", ignoreCase = true) &&
                !info.name.contains("ranchu", ignoreCase = true)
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
 * 管理当前播放会话加载的全部外挂字幕文件，提供 URI 去重、编码自动检测与完整文本解析。
 */
internal class ExternalSubtitleStore {
    private val entries = linkedMapOf<Uri, ExternalSubtitleEntry>()
    private var nextIndex = 1

    /** 返回当前已加载的全部外挂字幕条目，保持添加顺序。 */
    fun all(): List<ExternalSubtitleEntry> = entries.values.toList()

    /**
     * 按轨道标识查找已加载的外挂字幕条目。
     *
     * @param id 外挂字幕轨标识。
     * @return 匹配条目，未找到时为空。
     */
    fun findById(id: String): ExternalSubtitleEntry? = entries.values.firstOrNull { it.id == id }

    /**
     * 从本地文件或 `content://` URI 读取、解码并注册外挂字幕；相同 URI 复用既有标识。
     *
     * @param context 应用上下文，用于读取 `content://` 流与解析显示文件名。
     * @param uri 外挂字幕 URI。
     * @param fallbackCharset 非 UTF-8 文件的回退字符集。
     * @param displayName 可选的原始字幕展示名称，为空时由 URI 推断。
     * @return 注册成功的外挂字幕条目；读取或解析失败时为空。
     */
    fun addOrGet(
        context: Context,
        uri: Uri,
        fallbackCharset: Charset,
        displayName: String? = null,
    ): ExternalSubtitleEntry? {
        val preferredName = displayName?.takeIf(String::isNotBlank)
        val existing = entries[uri]
        if (existing != null) {
            return if (preferredName != null && existing.label != preferredName) {
                existing.copy(label = preferredName).also { entries[uri] = it }
            } else {
                existing
            }
        }
        val bytes = readBytes(context, uri)?.takeIf { it.isNotEmpty() && it.size <= MAX_EXTERNAL_SUBTITLE_BYTES } ?: return null
        val text = decodeSubtitleBytes(bytes, fallbackCharset)
        val resolvedName = preferredName ?: resolveDisplayName(context, uri)
        val extension = resolvedName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val document = SubtitleParser.parse(text, extension = extension)
        if (document.cues.isEmpty() && document.format != SubtitleFormatKind.ASS_SSA) return null
        val id = "ext:${nextIndex++}"
        val formatLabel = TrackMetadataFormatter.formatSubtitleExtension(extension)
        return ExternalSubtitleEntry(
            id = id,
            uri = uri,
            label = resolvedName,
            document = document,
            formatLabel = formatLabel,
        ).also {
            entries[uri] = it
        }
    }

    /**
     * 按外挂轨道标识移除对应的已加载字幕条目。
     *
     * @param id 待移除的外挂字幕轨标识。
     * @return 成功找到并移除时为真。
     */
    fun removeById(id: String): Boolean {
        val target = entries.entries.firstOrNull { it.value.id == id } ?: return false
        entries.remove(target.key)
        return true
    }

    /** 清空全部已加载的外挂字幕条目（切换媒体时调用）。 */
    fun clear() {
        entries.clear()
        nextIndex = 1
    }

    private fun readBytes(
        context: Context,
        uri: Uri,
    ): ByteArray? =
        try {
            when (uri.scheme) {
                "file" -> File(checkNotNull(uri.path)).takeIf { it.isFile }?.readBytes()
                "content" -> context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                else -> null
            }
        } catch (_: Exception) {
            null
        }

    private fun decodeSubtitleBytes(
        bytes: ByteArray,
        fallbackCharset: Charset,
    ): String {
        val utf8 =
            try {
                Charsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: CharacterCodingException) {
                null
            }
        return utf8 ?: String(bytes, fallbackCharset)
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
