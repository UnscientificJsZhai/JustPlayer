package com.unscientificjszhai.justplayer.player.plugin

import android.media.AudioDeviceInfo
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.MediaClock
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import com.unscientificjszhai.justplayer.player.engine.FloatToPcm16BridgeAudioProcessor
import com.unscientificjszhai.justplayer.player.engine.HostStereoDownmixAudioProcessor
import com.unscientificjszhai.justplayer.player.ffmpeg.FfmpegAudioDecoder
import com.unscientificjszhai.justplayer.plugin.protocol.DecodedFormatInfo
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 抽象单次音频插件会话操作句柄，使 [PluginAudioRenderer] 可同时对接真实隔离进程会话与测试替身。
 */
internal interface PluginAudioSessionHandle : Closeable {
    /** 本会话关联的插件服务组件标识。 */
    val component: PluginComponentId

    /** 本会话关联的插件版本号。 */
    val pluginVersionCode: Long

    /** 本会话唯一标识令牌（用于崩溃计数去重）。 */
    val sessionId: String

    /** 面向用户与媒体信息面板展示的插件解码器名称。 */
    val decoderDisplayName: String

    /** 协商生效的期望输出 PCM 编码（`PCM_ENCODING_F32LE` 或 `PCM_ENCODING_S16LE`）。 */
    val preferredPcmEncoding: Int

    /** 当前底层会话是否已关闭或废弃（用于区分并发主动关闭与活跃态真实共享区越界）。 */
    val isSessionClosed: Boolean
        get() = false

    /** 会话首次进入关闭态时原子锁定的终止快照；活跃未关闭时为空。 */
    val terminationInfo: PluginSessionTermination?
        get() = null

    /**
     * 向插件异步提交单个压缩音频包。
     *
     * @param packetBytes 压缩音频包原始字节数组。
     * @param ptsUs 呈现时间戳，单位微秒。
     * @param flags 协议样本标志位。
     * @return 提交结果枚举。
     */
    fun submitPacket(
        packetBytes: ByteArray,
        ptsUs: Long,
        flags: Int,
    ): PluginSubmitOutcome

    /**
     * 非阻塞或有界等待拉取下一条经过宿主边界校验的插件事件。
     *
     * @param timeoutMs 最大等待时间，单位毫秒；0 表示立即轮询。
     * @return 到达的会话事件；暂无事件返回空。
     */
    fun pollEvent(timeoutMs: Long): PluginSessionEvent?

    /**
     * 按宿主验证后的有界偏移和长度从只读输出共享区拷贝原始 PCM 字节。
     *
     * @param event 已通过校验的输出就绪事件。
     * @return 拷贝出的原始 PCM 字节数组；越界或已关闭返回空。
     */
    fun copyOutputBytes(event: PluginSessionEvent.OutputAvailable): ByteArray?

    /**
     * 归还已完全写入下游 AudioSink 的输出槽位租约。
     *
     * @param lease 输出槽位租约。
     * @return 归还成功返回真。
     */
    fun releaseOutputLease(lease: BufferSlotLease): Boolean

    /**
     * 触发会话 Flush 并递增代次。
     *
     * @return 新代次编号；已关闭返回 `-1L`。
     */
    fun flush(): Long

    /**
     * 通知插件输入结束并排空全部延迟音频块。
     *
     * @return 进入排空的代次编号；失败返回 `-1L`。
     */
    fun drain(): Long

    /**
     * 通知会话宿主当前是否处于暂停状态（暂停期间暂停无进展超时判定）。
     *
     * @param paused 为真表示暂停。
     */
    fun setPaused(paused: Boolean)

    /**
     * 诊断当前会话进展状态，区分无输入、暂停、满槽背压与真实无进展超时。
     *
     * @return 当前进展诊断分类。
     */
    fun diagnoseProgress(): PluginProgressDiagnosis

    /**
     * 读取本会话累计拦截的非法描述符数量（大于 0 触发立即终止与隔离）。
     *
     * @return 非法描述符拦截计数。
     */
    fun invalidDescriptorCount(): Long
}

/**
 * 打开单个候选音频插件会话的结果封装。
 */
internal sealed interface PluginAudioOpenResult {
    /**
     * 打开与建链成功。
     *
     * @property handle 就绪的音频插件会话句柄。
     */
    data class Opened(
        val handle: PluginAudioSessionHandle,
    ) : PluginAudioOpenResult

    /**
     * 打开失败并携带明确的故障语义分类。
     *
     * @property category 故障语义分类（决定是否计入滚动 10 分钟崩溃隔离）。
     * @property reason 脱敏失败说明。
     * @property sessionId 本次尝试对应的会话标识（用于与连接管理器绑定故障去重及信任纪元归属校验），未生成时为空。
     * @property pluginVersionCode 绑定前实时核验到的插件版本号（避免选路与绑定间同签名升级导致回传旧候选版本），未核验时为空。
     */
    data class Failed(
        val category: PluginFailureCategory,
        val reason: String,
        val sessionId: String? = null,
        val pluginVersionCode: Long? = null,
    ) : PluginAudioOpenResult
}

/**
 * 负责为指定 [AudioPluginCandidate] 建立隔离连接、分配双向共享缓冲池并打开音频解码会话的工厂接口。
 */
internal fun interface PluginAudioSessionOpener {
    /**
     * 打开候选音频插件解码会话。
     *
     * @param candidate 经 [DecoderRouter] 选出的候选音频插件。
     * @param format 规范化前的 Media3 音频格式。
     * @param normalizedInitData 宿主规范化后的初始化数据分段列表。
     * @param preferredPcmEncoding 期望输出的交错 PCM 编码常量。
     * @return [PluginAudioOpenResult] 打开结果。
     */
    fun open(
        candidate: AudioPluginCandidate,
        format: Format,
        normalizedInitData: List<ByteArray>,
        preferredPcmEncoding: Int,
    ): PluginAudioOpenResult
}

/**
 * 生产环境的 [PluginAudioSessionOpener] 默认实现，组合 [PluginConnectionManager]、
 * [PluginMemoryBudgetGuard]、[PluginSharedBufferPool] 与 [PluginDecoderSessionClient]。
 *
 * @param connectionManager 宿主隔离插件连接管理器。
 * @param budgetGuard 宿主全局插件共享内存预算守卫。
 */
@OptIn(UnstableApi::class)
internal class DefaultPluginAudioSessionOpener(
    private val connectionManager: PluginConnectionManager,
    private val budgetGuard: PluginMemoryBudgetGuard,
) : PluginAudioSessionOpener {
    @Suppress("ReturnCount") // 按连接、内存池分配与会话打开分阶段早返回并释放中间资源。
    override fun open(
        candidate: AudioPluginCandidate,
        format: Format,
        normalizedInitData: List<ByteArray>,
        preferredPcmEncoding: Int,
    ): PluginAudioOpenResult {
        val component = candidate.record.trustKey.component
        val sessionToken = PluginDecoderSessionClient.nextSessionToken()
        var activeClient: PluginDecoderSessionClient? = null
        val connectOutcome =
            connectionManager.connectAndVerify(
                component = component,
                enforceConcurrencyLimit = true,
                sessionId = sessionToken,
                onUnexpectedDisconnect = {
                    activeClient?.terminateWithError(
                        reason = "remote_isolated_process_died",
                        errorCode = DecoderPluginContract.ERROR_DECODER_INTERNAL,
                    )
                },
            )
        val connection =
            when (connectOutcome) {
                is PluginConnectOutcome.Success -> connectOutcome.connection
                is PluginConnectOutcome.Failure ->
                    return PluginAudioOpenResult.Failed(
                        category = mapBindFailureCategory(connectOutcome.reason),
                        reason = connectOutcome.detail,
                        sessionId = sessionToken,
                        pluginVersionCode = connectOutcome.verifiedVersionCode,
                    )
            }
        val actualVersionCode = connection.capabilitiesSnapshot.versionCode
        val requestedSlotBytes = resolveRequestedInputSlotBytes(candidate, format)
        val pool =
            PluginSharedBufferPool.allocateAudioDefault(
                sessionToken = sessionToken,
                budgetGuard = budgetGuard,
                inputSlotBytes = requestedSlotBytes,
            )
        if (pool == null) {
            connection.close()
            return PluginAudioOpenResult.Failed(
                category = PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL,
                reason = "共享音频缓冲池超出宿主内存预算",
                sessionId = sessionToken,
                pluginVersionCode = actualVersionCode,
            )
        }
        val client =
            openAudioSessionClient(
                connection = connection,
                candidate = candidate,
                format = format,
                pool = pool,
                requestedSlotBytes = requestedSlotBytes,
                normalizedInitData = normalizedInitData,
                preferredPcmEncoding = preferredPcmEncoding,
            )
        if (client == null) {
            connection.close()
            return PluginAudioOpenResult.Failed(
                category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                reason = "插件拒绝创建音频解码会话",
                sessionId = sessionToken,
                pluginVersionCode = actualVersionCode,
            )
        }
        activeClient = client
        connection.addCloseListener {
            client.terminateWithError(
                reason = "plugin_connection_closed",
                errorCode = DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER,
            )
        }
        if (connection.isClosed) {
            client.close()
            return PluginAudioOpenResult.Failed(
                category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                reason = "插件连接在打开期间已失效",
                sessionId = sessionToken,
                pluginVersionCode = actualVersionCode,
            )
        }
        return PluginAudioOpenResult.Opened(
            ClientBackedAudioSessionHandle(
                component = component,
                pluginVersionCode = actualVersionCode,
                sessionId = sessionToken,
                decoderDisplayName =
                    formatPluginAudioDecoderName(
                        codecDisplayName = candidate.codec.codecDisplayName,
                        fallbackPackageName = component.packageName,
                    ),
                preferredPcmEncoding = preferredPcmEncoding,
                client = client,
            ),
        )
    }

    @Suppress("LongParameterList") // 集中传递打开音频解码会话所需的连接、格式、共享池与初始化数据。
    private fun openAudioSessionClient(
        connection: ActivePluginConnection,
        candidate: AudioPluginCandidate,
        format: Format,
        pool: PluginSharedBufferPool,
        requestedSlotBytes: Int,
        normalizedInitData: List<ByteArray>,
        preferredPcmEncoding: Int,
    ): PluginDecoderSessionClient? {
        val sampleRate = format.sampleRate.takeIf { it != Format.NO_VALUE && it > 0 } ?: 0
        val channels = format.channelCount.takeIf { it != Format.NO_VALUE && it > 0 } ?: 0
        return PluginDecoderSessionClient.open(
            plugin = connection.plugin,
            mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
            mimeType = candidate.codec.mimeType,
            packetFormat = candidate.packetFormat,
            pool = pool,
            maxInputPacketBytes = requestedSlotBytes,
            initDataSegments = normalizedInitData,
            sampleRateHz = sampleRate,
            channelCount = channels,
            preferredPcmEncoding = preferredPcmEncoding,
            onCloseHook = { connection.close() },
        )
    }

    private fun resolveRequestedInputSlotBytes(
        candidate: AudioPluginCandidate,
        format: Format,
    ): Int {
        val negotiatedMaxInput =
            minOf(
                candidate.snapshot.effectiveMaxInputBytes,
                candidate.codec.maxInputBytes,
                DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
            ).coerceAtLeast(DecoderPluginContract.DEFAULT_AUDIO_INPUT_SLOT_BYTES)
        return maxOf(
            DecoderPluginContract.DEFAULT_AUDIO_INPUT_SLOT_BYTES,
            format.maxInputSize.takeIf { it != Format.NO_VALUE && it > 0 } ?: 0,
        ).coerceAtMost(negotiatedMaxInput)
    }

    private fun mapBindFailureCategory(reason: PluginBindFailureReason): PluginFailureCategory =
        when (reason) {
            PluginBindFailureReason.RESOURCE_EXHAUSTED ->
                PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL

            PluginBindFailureReason.PROTOCOL_INCOMPATIBLE,
            PluginBindFailureReason.UNTRUSTED_OR_DISABLED,
            PluginBindFailureReason.ABI_OR_PAGE_ALIGNMENT_ERROR,
            -> PluginFailureCategory.UNSUPPORTED_FORMAT

            else -> PluginFailureCategory.CRASH_OR_TIMEOUT
        }

    /** 构造经安全净化后的插件音频解码器标准展示名称前缀。 */
    internal companion object {
        /**
         * 构造面向媒体信息与操作面板的插件音频解码器名称，统一经过防冒充与限长净化。
         *
         * @param codecDisplayName 插件能力快照中声明的解码器名称。
         * @param fallbackPackageName 解码器名称净化后为空时的安全兜底包名。
         * @return 规范化前缀名称 `Plugin (<sanitizedName>)`。
         */
        internal fun formatPluginAudioDecoderName(
            codecDisplayName: String,
            fallbackPackageName: String = "plugin",
        ): String {
            val safeName = PluginLabelSanitizer.sanitizeDisplayName(codecDisplayName, fallbackPackageName)
            return "Plugin ($safeName)"
        }
    }
}

/**
 * 将 [PluginDecoderSessionClient] 适配为 [PluginAudioSessionHandle] 的生产实现。
 *
 * @property component 目标插件组件标识。
 * @property pluginVersionCode 插件版本号。
 * @property sessionId 唯一会话令牌。
 * @property decoderDisplayName 展示名称。
 * @property preferredPcmEncoding 期望输出的交错 PCM 编码常量。
 * @param client 底层异步会话客户端。
 */
private class ClientBackedAudioSessionHandle(
    override val component: PluginComponentId,
    override val pluginVersionCode: Long,
    override val sessionId: String,
    override val decoderDisplayName: String,
    override val preferredPcmEncoding: Int,
    private val client: PluginDecoderSessionClient,
) : PluginAudioSessionHandle {
    override val isSessionClosed: Boolean
        get() = client.isClosed || client.stateMachine.currentState == PluginSessionState.CLOSED

    override val terminationInfo: PluginSessionTermination?
        get() = client.stateMachine.terminationInfo

    override fun submitPacket(
        packetBytes: ByteArray,
        ptsUs: Long,
        flags: Int,
    ): PluginSubmitOutcome = client.submitInputPacket(packetBytes, ptsUs, flags)

    override fun pollEvent(timeoutMs: Long): PluginSessionEvent? = client.pollEvent(timeoutMs)

    override fun copyOutputBytes(event: PluginSessionEvent.OutputAvailable): ByteArray? =
        client.pool.copyOutputSlotBytes(
            slotIndex = event.descriptor.slotIndex,
            offsetInPoolBytes = event.descriptor.offsetBytes,
            lengthBytes = event.descriptor.lengthBytes,
        )

    override fun releaseOutputLease(lease: BufferSlotLease): Boolean = client.releaseOutput(lease)

    override fun flush(): Long = client.flush()

    override fun drain(): Long = client.drain()

    override fun setPaused(paused: Boolean) = client.stateMachine.setPaused(paused)

    override fun diagnoseProgress(): PluginProgressDiagnosis = client.stateMachine.diagnoseProgress()

    override fun invalidDescriptorCount(): Long = client.stateMachine.invalidDescriptorsRejected

    override fun close() = client.close()
}

/**
 * 暂存首块有效 PCM 产出前的压缩音频包，供一级同轨热切插件时无缝重放（零重建、零重连）。
 *
 * @property bytes 压缩包字节副本。
 * @property ptsUs 呈现时间戳（微秒）。
 * @property flags 协议样本标志位。
 */
private class BufferedReplayPacket(
    val bytes: ByteArray,
    val ptsUs: Long,
    val flags: Int,
)

/**
 * 持有已从共享区拷贝待写入下游 [AudioSink] 的单个 PCM 输出块及其关联槽位租约。
 *
 * 当 [AudioSink.handleBuffer] 仅部分消费时保持 [buffer] 的当前位置与 [lease] 不归还，
 * 直到全部写入完毕后才归还槽位租约，彻底杜绝丢样本与早释放。
 *
 * @property buffer 指向小端 PCM 字节的 [ByteBuffer]。
 * @property ptsUs 样本精确计算出的本块呈现时间戳（微秒）。
 * @property lease 关联的输出槽位租约；来自尾部填充排空时可为空。
 */
private class PendingSinkOutput(
    val buffer: ByteBuffer,
    val ptsUs: Long,
    val lease: BufferSlotLease?,
)

/**
 * 纯无副作用的音频样本裁剪与累计样本时钟推进器（供 [PluginAudioRenderer] 与 JVM 单元测试共用）。
 *
 * 严格按以下规则消除逐块时间戳截断漂移与头尾编码冗余：
 * - 首块有效 PCM 到达时锁定 [anchorPtsUs]，后续全部输出块 PTS 均由累计样本帧数
 *   `anchorPtsUs + emittedFramesSinceAnchor * 1_000_000L / sampleRateHz` 精确推算；
 * - 流起点起播或定位回流起点后自动裁掉前 `encoderDelayFrames` 个编码器延迟帧；
 * - 当 `encoderPaddingFrames` 大于 0 时保留等长滚动尾部缓冲，并在流尾 EOS 时精确裁除末尾填充帧。
 */
internal class PluginAudioOutputPacer {
    private var sampleRateHz: Int = DEFAULT_SAMPLE_RATE
    private var channelCount: Int = DEFAULT_CHANNELS
    private var bytesPerSample: Int = Short.SIZE_BYTES
    private var remainingDelayFrames: Int = 0
    private var paddingFrames: Int = 0
    private var anchorPtsUs: Long = C.TIME_UNSET
    private var emittedFramesSinceAnchor: Long = 0L
    private var paddingHoldBuffer: ByteArray = ByteArray(0)

    /** 返回当前尚未裁剪完毕的开头编码器延迟剩余帧数。 */
    internal val remainingDelayFramesCount: Int
        get() = remainingDelayFrames

    /**
     * 配置新音频流或格式变化后的采样参数与头尾裁剪帧数。
     *
     * @param sampleRateHz 采样率（Hz）。
     * @param channelCount 源声道数。
     * @param isFloat 是否为 32-bit Float PCM。
     * @param encoderDelayFrames 开头编码器延迟裁剪帧数。
     * @param encoderPaddingFrames 末尾编码器填充裁剪帧数。
     */
    fun configure(
        sampleRateHz: Int,
        channelCount: Int,
        isFloat: Boolean,
        encoderDelayFrames: Int = 0,
        encoderPaddingFrames: Int = 0,
    ) {
        this.sampleRateHz = sampleRateHz.coerceAtLeast(1)
        this.channelCount = channelCount.coerceAtLeast(1)
        this.bytesPerSample = if (isFloat) Float.SIZE_BYTES else Short.SIZE_BYTES
        this.remainingDelayFrames = encoderDelayFrames.coerceAtLeast(0)
        this.paddingFrames = encoderPaddingFrames.coerceAtLeast(0)
        resetClockAndBuffers()
    }

    /**
     * 重置时间锚点与尾部暂存缓冲（Seek / Flush 时调用）。
     *
     * @param encoderDelayFrames Seek 后是否需要重新裁剪的延迟帧数（默认 0）。
     */
    fun resetForSeek(encoderDelayFrames: Int = 0) {
        remainingDelayFrames = encoderDelayFrames.coerceAtLeast(0)
        resetClockAndBuffers()
    }

    private fun resetClockAndBuffers() {
        anchorPtsUs = C.TIME_UNSET
        emittedFramesSinceAnchor = 0L
        paddingHoldBuffer = ByteArray(0)
    }

    /**
     * 对单个解码输出的原始 PCM 块执行开头延迟裁剪、尾部填充保留并计算样本精确 PTS。
     *
     * @param rawPcmBytes 解码产出的完整交错 PCM 字节数组。
     * @param reportedPtsUs 插件回报的原始呈现时间戳（微秒）。
     * @return `(可立即发射的 PCM 字节数组, 精确 PTS)`；若本块全部被延迟裁剪或暂存于尾部保留区则返回空。
     */
    fun acceptDecodedChunk(
        rawPcmBytes: ByteArray,
        reportedPtsUs: Long,
    ): Pair<ByteArray, Long>? {
        val frameStride = channelCount * bytesPerSample
        if (frameStride <= 0 || rawPcmBytes.size < frameStride) return null
        val alignedLen = (rawPcmBytes.size / frameStride) * frameStride
        var startOffset = 0
        if (remainingDelayFrames > 0) {
            val chunkFrames = alignedLen / frameStride
            val dropFrames = minOf(chunkFrames, remainingDelayFrames)
            remainingDelayFrames -= dropFrames
            startOffset = dropFrames * frameStride
        }
        if (startOffset >= alignedLen) return null

        val activeSlice =
            if (startOffset == 0 && alignedLen == rawPcmBytes.size) {
                rawPcmBytes
            } else {
                rawPcmBytes.copyOfRange(startOffset, alignedLen)
            }

        val emitBytes: ByteArray
        if (paddingFrames > 0) {
            val holdBytes = paddingFrames * frameStride
            val combined = ByteArray(paddingHoldBuffer.size + activeSlice.size)
            paddingHoldBuffer.copyInto(combined, 0)
            activeSlice.copyInto(combined, paddingHoldBuffer.size)
            if (combined.size <= holdBytes) {
                paddingHoldBuffer = combined
                if (anchorPtsUs == C.TIME_UNSET && reportedPtsUs != C.TIME_UNSET && reportedPtsUs != DecoderPluginContract.TIME_UNSET) {
                    anchorPtsUs = reportedPtsUs
                }
                return null
            }
            val emitLen = combined.size - holdBytes
            emitBytes = combined.copyOfRange(0, emitLen)
            paddingHoldBuffer = combined.copyOfRange(emitLen, combined.size)
        } else {
            emitBytes = activeSlice
        }

        if (anchorPtsUs == C.TIME_UNSET) {
            anchorPtsUs =
                if (reportedPtsUs != C.TIME_UNSET && reportedPtsUs != DecoderPluginContract.TIME_UNSET) {
                    reportedPtsUs
                } else {
                    0L
                }
        }
        val chunkPtsUs = anchorPtsUs + (emittedFramesSinceAnchor * MICROS_PER_SECOND) / sampleRateHz.toLong()
        emittedFramesSinceAnchor += (emitBytes.size / frameStride).toLong()
        return emitBytes to chunkPtsUs
    }

    /**
     * 在流尾 EOS 时丢弃末尾保留的 [paddingFrames] 帧，返回剩余有效数据（如有）。
     *
     * @return 裁剪完尾部填充后仍剩余的尾部 PCM 及精确 PTS；无剩余时返回空。
     */
    fun flushTrailingAtEndOfStream(): Pair<ByteArray, Long>? {
        val frameStride = channelCount * bytesPerSample
        val trimBytes = (paddingFrames * frameStride).coerceAtLeast(0)
        val remaining = paddingHoldBuffer
        paddingHoldBuffer = ByteArray(0)
        if (remaining.size <= trimBytes || frameStride <= 0) return null
        val keepBytes = remaining.size - trimBytes
        val out = remaining.copyOfRange(0, keepBytes)
        val pts =
            if (anchorPtsUs == C.TIME_UNSET) {
                0L
            } else {
                anchorPtsUs + (emittedFramesSinceAnchor * MICROS_PER_SECOND) / sampleRateHz.toLong()
            }
        emittedFramesSinceAnchor += (out.size / frameStride).toLong()
        return out to pts
    }

    /** 声明采样时钟与默认参数常量。 */
    private companion object {
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val DEFAULT_CHANNELS = 2
        const val MICROS_PER_SECOND = 1_000_000L
    }
}

/**
 * 描述当前音频插件激活时的状态快照，供宿主更新媒体信息与“使用中”状态。
 *
 * @property component 当前活跃插件组件标识，未激活时为空。
 * @property decoderName 面向媒体信息展示的净化插件解码器名称。
 * @property pluginVersion 插件版本号展示文本。
 * @property outputFloat 是否以 32-bit Float PCM 进入宿主处理链。
 * @property sourceChannels 源音频轨声道数。
 * @property outputReady 是否已产出首个有效 PCM 块（为假表示仍在“准备中”）。
 */
internal data class PluginAudioActiveState(
    val component: PluginComponentId?,
    val decoderName: String?,
    val pluginVersion: String? = null,
    val outputFloat: Boolean = false,
    val sourceChannels: Int = 0,
    val outputReady: Boolean = false,
)

/**
 * 阶段 2 唯一的第三方插件音频 Media3 渲染器（无论安装多少音频插件，工厂中始终只添加 1 个实例）。
 *
 * 核心能力：
 * 1. `supportsFormat` 严格只读取 [DecoderRouter] 的不可变内存快照，0 次 IPC、0 次包查询、加密轨直接拒收；
 * 2. 异步提交输入与独立排空输出，完整支持一包多块、多包合并、延迟输出、部分写入保留租约、头尾裁剪与样本精确时钟；
 * 3. 首块有效 PCM 产出前支持**一级渲染器内无缝热切下一候选插件**并重放缓存初始化数据与首包（零 ExoPlayer 重建、零网络重连）；
 * 4. 运行期崩溃或全部插件耗尽时记录故障并抛回引擎触发二级恢复；切后台保持原会话与 `BIND_IMPORTANT` 优先级，离开或停止后幂等释资源。
 *
 * @param eventHandler 派发音频渲染器事件的主线程处理器。
 * @param eventListener 音频渲染器事件监听器。
 * @param audioSink 下游音频输出槽（已挂载浮点音效、宿主统一下混与 Float→S16 桥接处理器）。
 * @param router 统一音频路由器。
 * @param sessionOpener 隔离插件音频会话打开器。
 * @param hostDownmixProcessor 可选宿主统一下混处理器引用，用于下游不支持多声道直出时自动触发宿主下混。
 * @param systemSupportsAudioFormat 查询系统 `MediaCodecAudioRenderer`（不含路由让位）是否可解码该格式的回调。
 * @param ffmpegSupportsAudioFormat 查询内置 FFmpeg 是否可软解该格式的回调。
 * @param onBackendFailed 后端发生初始化/运行期故障或非法描述符时的通知回调。
 * @param onPluginDecoderActive 插件音频解码器激活或输出格式变化时的信息回调。
 * @param onPluginActiveStateChanged 插件音频完整激活状态（含组件标识与首帧就绪标志）变化回调。
 */
@OptIn(UnstableApi::class)
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass") // 承载 Media3 BaseRenderer 生命周期、异步收发与一级热切恢复。
internal class PluginAudioRenderer(
    private val eventHandler: Handler?,
    private val eventListener: AudioRendererEventListener?,
    private val audioSink: AudioSink,
    private val router: DecoderRouter,
    private val sessionOpener: PluginAudioSessionOpener,
    private val hostDownmixProcessor: HostStereoDownmixAudioProcessor? = null,
    private val systemSupportsAudioFormat: (Format) -> Boolean = { false },
    private val ffmpegSupportsAudioFormat: (Format) -> Boolean = { false },
    private val onBackendFailed: (
        trackId: String,
        component: PluginComponentId,
        versionCode: Long,
        sessionId: String,
        category: PluginFailureCategory,
        reason: String,
    ) -> Unit = { _, _, _, _, _, _ -> },
    private val onPluginDecoderActive: (
        decoderName: String?,
        outputFloat: Boolean,
        sourceChannels: Int,
    ) -> Unit = { _, _, _ -> },
    private val onPluginActiveStateChanged: (PluginAudioActiveState) -> Unit = {},
) : BaseRenderer(C.TRACK_TYPE_AUDIO),
    MediaClock {
    private val inputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private val pacer = PluginAudioOutputPacer()
    private val preOutputReplayPackets = ArrayDeque<BufferedReplayPacket>()
    private val pendingReplayPackets = ArrayDeque<BufferedReplayPacket>()

    private var inputFormat: Format? = null
    private var normalizedInitData: List<ByteArray> = emptyList()
    private var candidateQueue: List<AudioPluginCandidate> = emptyList()
    private var candidateIndex: Int = 0
    private var activeSession: PluginAudioSessionHandle? = null
    private var decoderCounters: DecoderCounters = DecoderCounters()
    private var pendingOutput: PendingSinkOutput? = null
    private var pendingFormatChange: DecodedFormatInfo? = null
    private var pendingInputPacket: BufferedReplayPacket? = null
    private var pendingReplayDrainOnComplete: Boolean = false
    private var audioSinkConfigured: Boolean = false
    private var renegotiatedToS16: Boolean = false
    private var pluginReportedFloatPcm: Boolean = false
    private var convertPluginFloatToS16InHost: Boolean = false
    private var hasProducedValidOutput: Boolean = false
    private var inputStreamEnded: Boolean = false
    private var outputStreamEnded: Boolean = false
    private var pendingStreamChangeReset: Boolean = false
    private var pendingEosTransition: Boolean = false
    private var waitingForFlushConfirmation: Boolean = false
    private var expectedFlushGeneration: Long = -1L
    private var preOutputReplayBytes: Int = 0
    private var currentPositionUs: Long = 0L
    private var currentStreamOffsetUs: Long = 0L
    private var pendingStreamStartEncoderDelay: Boolean = false
    private var pendingNextPeriodAtStreamStart: Boolean = false
    private var allowPositionDiscontinuity: Boolean = true
    private var activeSourceChannels: Int = 0
    private var activeOutputFloat: Boolean = false

    override fun getName(): String = RENDERER_NAME

    override fun getMediaClock(): MediaClock = this

    override fun supportsFormat(format: Format): Int {
        if (!MimeTypes.isAudio(format.sampleMimeType)) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM)
        }
        val candidates = router.resolveAudioPluginCandidates(format)
        if (candidates.isEmpty()) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        val shouldYield =
            router.shouldAudioRendererYield(
                selfBackend = DecoderBackendId.Plugin(candidates.first().record.trustKey.component),
                format = format,
                systemSupported = systemSupportsAudioFormat(format),
                ffmpegSupported = ffmpegSupportsAudioFormat(format),
            )
        if (shouldYield) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        val sinkAcceptsAny =
            candidates.any { candidate ->
                canAudioSinkSupport(
                    sampleRate = format.sampleRate.takeIf { it != Format.NO_VALUE && it > 0 } ?: DEFAULT_SAMPLE_RATE,
                    channels = format.channelCount.takeIf { it != Format.NO_VALUE && it > 0 } ?: DEFAULT_CHANNELS,
                    pcmEncoding = candidate.preferredPcmEncoding,
                )
            }
        return if (sinkAcceptsAny) {
            RendererCapabilities.create(C.FORMAT_HANDLED, ADAPTIVE_NOT_SEAMLESS, TUNNELING_NOT_SUPPORTED)
        } else {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
    }

    override fun isEnded(): Boolean = outputStreamEnded && audioSink.isEnded

    override fun isReady(): Boolean = audioSink.hasPendingData() || (activeSession != null && !waitingForFlushConfirmation)

    override fun getPositionUs(): Long {
        if (state == STATE_STARTED) {
            updateCurrentPosition()
        }
        return currentPositionUs
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        audioSink.playbackParameters = playbackParameters
    }

    override fun getPlaybackParameters(): PlaybackParameters = audioSink.playbackParameters

    override fun onEnabled(
        joining: Boolean,
        mayRenderStartOfStream: Boolean,
    ) {
        decoderCounters = DecoderCounters()
        eventHandler?.post { eventListener?.onAudioEnabled(decoderCounters) }
    }

    override fun onStreamChanged(
        formats: Array<Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ) {
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
        currentStreamOffsetUs = offsetUs
        val session = activeSession ?: return
        pendingNextPeriodAtStreamStart = startPositionUs <= offsetUs
        when {
            outputStreamEnded && pendingOutput == null -> {
                // 上一周期已完全排空且无待写输出，直接 Flush 复用同一插件会话进入下一周期
                transitionToNextPeriodOnSession(session)
            }

            inputStreamEnded -> {
                // 上一周期已发起 drain() 正在等待 EOS，标记待其排空后无缝切入下一周期
                pendingStreamChangeReset = true
            }

            else -> {
                // 无缝周期切换时前周期未触发 drain()，继续在当前运行态会话上读取下一周期格式与样本
                pendingStreamChangeReset = false
            }
        }
    }

    override fun onPositionReset(
        positionUs: Long,
        joining: Boolean,
        sampleStreamIsResetToKeyFrame: Boolean,
    ) {
        audioSink.flush()
        currentPositionUs = positionUs
        allowPositionDiscontinuity = true
        releasePendingOutputLease()
        pendingFormatChange = null
        pendingInputPacket = null
        inputStreamEnded = false
        outputStreamEnded = false
        pendingStreamChangeReset = false
        pendingEosTransition = false
        pendingNextPeriodAtStreamStart = false
        clearReplayBuffer()
        val atStreamStart = positionUs <= currentStreamOffsetUs
        if (atStreamStart) {
            val currentFormat = inputFormat
            if (currentFormat != null) {
                pacer.resetForSeek(currentFormat.encoderDelay.coerceAtLeast(0))
                pendingStreamStartEncoderDelay = false
            } else {
                pacer.resetForSeek(0)
                pendingStreamStartEncoderDelay = true
            }
        } else {
            // 中途 Seek 或非零起播时，preroll 包已由 DECODE_ONLY 丢弃，绝不能重复裁剪流头 encoderDelay
            pacer.resetForSeek(0)
            pendingStreamStartEncoderDelay = false
        }
        val session = activeSession
        if (session != null) {
            val gen = session.flush()
            if (gen > 0L) {
                waitingForFlushConfirmation = true
                expectedFlushGeneration = gen
            }
        }
    }

    override fun onStarted() {
        activeSession?.setPaused(false)
        audioSink.play()
    }

    override fun onStopped() {
        updateCurrentPosition()
        activeSession?.setPaused(true)
        audioSink.pause()
    }

    override fun onDisabled() {
        inputFormat = null
        currentStreamOffsetUs = 0L
        pendingStreamStartEncoderDelay = false
        pendingNextPeriodAtStreamStart = false
        pendingStreamChangeReset = false
        pendingEosTransition = false
        pacer.resetForSeek(0)
        releaseActiveSession()
        hostDownmixProcessor?.setForceDownmixForUnsupportedOutput(false)
        audioSink.reset()
        onPluginDecoderActive(null, false, 0)
        onPluginActiveStateChanged(PluginAudioActiveState(component = null, decoderName = null))
        val counters = decoderCounters
        eventHandler?.post { eventListener?.onAudioDisabled(counters) }
    }

    override fun onReset() {
        currentStreamOffsetUs = 0L
        pendingStreamStartEncoderDelay = false
        pendingNextPeriodAtStreamStart = false
        pendingStreamChangeReset = false
        pendingEosTransition = false
        pacer.resetForSeek(0)
        releaseActiveSession()
        hostDownmixProcessor?.setForceDownmixForUnsupportedOutput(false)
        audioSink.reset()
        onPluginDecoderActive(null, false, 0)
        onPluginActiveStateChanged(PluginAudioActiveState(component = null, decoderName = null))
    }

    override fun onRelease() {
        releaseActiveSession()
        // 共享 DefaultAudioSink 可能已由同工厂内其他音频渲染器释放，幂等兜底防止重复注销广播接收器异常
        runCatching { audioSink.release() }
    }

    override fun handleMessage(
        messageType: Int,
        message: Any?,
    ) {
        when (messageType) {
            MSG_SET_VOLUME -> (message as? Float)?.let(audioSink::setVolume)
            MSG_SET_AUDIO_ATTRIBUTES -> (message as? AudioAttributes)?.let(audioSink::setAudioAttributes)
            MSG_SET_AUX_EFFECT_INFO -> (message as? AuxEffectInfo)?.let(audioSink::setAuxEffectInfo)
            MSG_SET_SKIP_SILENCE_ENABLED -> (message as? Boolean)?.let(audioSink::setSkipSilenceEnabled)
            MSG_SET_AUDIO_SESSION_ID -> (message as? Int)?.let(audioSink::setAudioSessionId)
            MSG_SET_PREFERRED_AUDIO_DEVICE -> audioSink.setPreferredDevice(message as? AudioDeviceInfo)
            else -> super.handleMessage(messageType, message)
        }
    }

    override fun render(
        positionUs: Long,
        elapsedRealtimeUs: Long,
    ) {
        if (outputStreamEnded) {
            runCatching { audioSink.playToEndOfStream() }
            return
        }
        if (inputFormat == null && !readInitialInputFormat()) {
            return
        }
        ensureActiveSessionOrFailover()
        if (activeSession == null) return

        // 持续排空已就绪的输出与事件，并在槽位可用时投递新压缩包
        while (drainOutputOnce()) {
            // 持续消费直至无待处理输出或下游 AudioSink 暂满
        }
        checkSessionHealthAndStall()
        if (activeSession == null) return

        while (feedInputOnce()) {
            // 持续投递直至输入槽满、等待 Flush 或流结束
        }
        decoderCounters.ensureUpdated()
    }

    private fun readInitialInputFormat(): Boolean {
        val holder = formatHolder
        holder.clear()
        val result = readSource(holder, inputBuffer, SampleStream.FLAG_REQUIRE_FORMAT)
        if (result == C.RESULT_FORMAT_READ) {
            onInputFormatChanged(checkNotNull(holder.format), applyStreamStartDelay = pendingStreamStartEncoderDelay)
            return true
        }
        if (result == C.RESULT_BUFFER_READ && inputBuffer.isEndOfStream) {
            inputStreamEnded = true
            outputStreamEnded = true
            audioSink.playToEndOfStream()
        }
        return false
    }

    private fun onInputFormatChanged(
        newFormat: Format,
        applyStreamStartDelay: Boolean,
    ) {
        releaseActiveSession()
        inputFormat = newFormat
        normalizedInitData = normalizeAudioInitData(newFormat)
        candidateQueue = router.resolveAudioPluginCandidates(newFormat)
        candidateIndex = 0
        hasProducedValidOutput = false
        audioSinkConfigured = false
        renegotiatedToS16 = false
        pluginReportedFloatPcm = false
        convertPluginFloatToS16InHost = false
        inputStreamEnded = false
        outputStreamEnded = false
        pendingStreamStartEncoderDelay = applyStreamStartDelay
        pacer.resetForSeek(0)
        clearReplayBuffer()
        eventHandler?.post { eventListener?.onAudioInputFormatChanged(newFormat, null) }
    }

    private fun ensureActiveSessionOrFailover() {
        if (activeSession != null) return
        val format = inputFormat ?: return
        while (candidateIndex < candidateQueue.size) {
            val candidate = candidateQueue[candidateIndex++]
            val startedMs = clock.elapsedRealtime()
            val openResult =
                sessionOpener.open(
                    candidate = candidate,
                    format = format,
                    normalizedInitData = normalizedInitData,
                    preferredPcmEncoding = candidate.preferredPcmEncoding,
                )
            when (openResult) {
                is PluginAudioOpenResult.Opened -> {
                    val handle = openResult.handle
                    activeSession = handle
                    waitingForFlushConfirmation = false
                    expectedFlushGeneration = -1L
                    audioSinkConfigured = false
                    renegotiatedToS16 = false
                    pluginReportedFloatPcm = handle.preferredPcmEncoding == DecoderPluginContract.PCM_ENCODING_F32LE
                    convertPluginFloatToS16InHost = false
                    handle.setPaused(state != STATE_STARTED)
                    val initDurationMs = (clock.elapsedRealtime() - startedMs).coerceAtLeast(0L)
                    activeOutputFloat = handle.preferredPcmEncoding == DecoderPluginContract.PCM_ENCODING_F32LE
                    activeSourceChannels = format.channelCount.takeIf { it != Format.NO_VALUE && it > 0 } ?: DEFAULT_CHANNELS
                    onPluginDecoderActive(handle.decoderDisplayName, activeOutputFloat, activeSourceChannels)
                    onPluginActiveStateChanged(
                        PluginAudioActiveState(
                            component = handle.component,
                            decoderName = handle.decoderDisplayName,
                            pluginVersion = handle.pluginVersionCode.takeIf { it > 0L }?.toString(),
                            outputFloat = activeOutputFloat,
                            sourceChannels = activeSourceChannels,
                            outputReady = false,
                        ),
                    )
                    eventHandler?.post {
                        eventListener?.onAudioDecoderInitialized(
                            handle.decoderDisplayName,
                            clock.elapsedRealtime(),
                            initDurationMs,
                        )
                    }
                    replayBufferedPacketsToActiveSession()
                    return
                }

                is PluginAudioOpenResult.Failed -> {
                    onBackendFailed(
                        DecoderRouter.canonicalTrackId(format),
                        candidate.record.trustKey.component,
                        openResult.pluginVersionCode ?: candidate.snapshot.versionCode,
                        openResult.sessionId ?: "open_${candidate.record.trustKey.component.flattenedKey}_${System.nanoTime()}",
                        openResult.category,
                        openResult.reason,
                    )
                }
            }
        }
        throw createRendererException(
            IllegalStateException("同轨全部候选音频插件打开失败"),
            format,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        )
    }

    private fun replayBufferedPacketsToActiveSession() {
        pendingReplayPackets.clear()
        pendingReplayPackets.addAll(preOutputReplayPackets)
        pendingReplayDrainOnComplete = inputStreamEnded
        drainPendingReplayPacketsOnce()
    }

    @Suppress("ReturnCount") // 逐包推进首帧前热切重放队列：TRY_AGAIN_LATER 保留游标，超限或失效明确回退。
    private fun drainPendingReplayPacketsOnce(): Boolean {
        val session = activeSession ?: return false
        var submittedAny = false
        while (pendingReplayPackets.isNotEmpty()) {
            val pkt = pendingReplayPackets.first()
            when (session.submitPacket(pkt.bytes, pkt.ptsUs, pkt.flags)) {
                PluginSubmitOutcome.SUBMITTED -> {
                    pendingReplayPackets.removeFirst()
                    decoderCounters.queuedInputBufferCount++
                    submittedAny = true
                }

                PluginSubmitOutcome.TRY_AGAIN_LATER -> {
                    // 输入槽暂满：保留队首未提交包与重放游标，待下次 render 槽位释放后继续重放
                    return submittedAny
                }

                PluginSubmitOutcome.PACKET_TOO_LARGE -> {
                    pendingReplayPackets.clear()
                    pendingReplayDrainOnComplete = false
                    handleActiveSessionFailure(
                        category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                        reason = "replay_packet_too_large",
                        errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                    )
                    return false
                }

                PluginSubmitOutcome.INVALID_STATE -> {
                    pendingReplayPackets.clear()
                    pendingReplayDrainOnComplete = false
                    val (category, reason) = resolveClosedAudioSessionFailure(session, "replay_submit_failed")
                    handleActiveSessionFailure(
                        category = category,
                        reason = reason,
                        errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                    )
                    return false
                }
            }
        }
        // 重放队列全部成功投递且一级热切发生时输入源已先读到 EOS，此时才同步补发 drain
        if (pendingReplayDrainOnComplete) {
            pendingReplayDrainOnComplete = false
            session.drain()
        }
        return submittedAny
    }

    @Suppress("ReturnCount") // 依次处理待写入部分缓冲、延迟格式重配与插件事件队列。
    private fun drainOutputOnce(): Boolean {
        if (outputStreamEnded) return false
        val session = activeSession ?: return false

        val pending = pendingOutput
        if (pending != null) {
            val consumed = writePendingToAudioSink(pending)
            if (!consumed) return false
            pending.lease?.let(session::releaseOutputLease)
            pendingOutput = null
            if (pendingEosTransition) {
                pendingEosTransition = false
                completeEndOfStreamTransition(session)
                return false
            }
            // 旧格式残留输出已写完，若有挂起格式变化立即重配
            pendingFormatChange?.let { fmt ->
                pendingFormatChange = null
                configureAudioSinkForFormat(fmt)
            }
            return true
        }

        val event = session.pollEvent(0L) ?: return false
        return handleSessionEvent(session, event)
    }

    @Suppress("ReturnCount") // 分别派发 Flush/FormatChanged/OutputAvailable/EOS/Error 5 类事件。
    private fun handleSessionEvent(
        session: PluginAudioSessionHandle,
        event: PluginSessionEvent,
    ): Boolean {
        when (event) {
            is PluginSessionEvent.FlushCompleted -> {
                if (waitingForFlushConfirmation && event.generation == expectedFlushGeneration) {
                    waitingForFlushConfirmation = false
                    expectedFlushGeneration = -1L
                }
                return true
            }

            is PluginSessionEvent.FormatChanged -> {
                if (pendingOutput != null) {
                    pendingFormatChange = event.formatInfo
                } else {
                    configureAudioSinkForFormat(event.formatInfo)
                }
                return true
            }

            is PluginSessionEvent.OutputAvailable -> return handleOutputAvailableEvent(session, event)

            is PluginSessionEvent.EndOfStream -> {
                val trailing = pacer.flushTrailingAtEndOfStream()
                if (trailing != null) {
                    val (tailBytes, tailPtsUs) = trailing
                    val tailItem =
                        PendingSinkOutput(
                            buffer = ByteBuffer.wrap(tailBytes).order(ByteOrder.LITTLE_ENDIAN),
                            ptsUs = tailPtsUs,
                            lease = null,
                        )
                    if (!writePendingToAudioSink(tailItem)) {
                        pendingOutput = tailItem
                        pendingEosTransition = true
                        return false
                    }
                }
                completeEndOfStreamTransition(session)
                return false
            }

            is PluginSessionEvent.Error -> {
                val category =
                    when (event.errorCode) {
                        DecoderPluginContract.ERROR_UNSUPPORTED_FORMAT ->
                            PluginFailureCategory.UNSUPPORTED_FORMAT

                        DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER ->
                            PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL

                        else ->
                            PluginFailureCategory.CRASH_OR_TIMEOUT
                    }
                handleActiveSessionFailure(
                    category = category,
                    reason = "plugin_error_${event.errorCode}",
                    errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                )
                return false
            }
        }
    }

    @Suppress("ReturnCount") // 依次拦截 Flush 遗留、仅解码丢弃、越界隔离与部分写入挂起。
    private fun handleOutputAvailableEvent(
        session: PluginAudioSessionHandle,
        event: PluginSessionEvent.OutputAvailable,
    ): Boolean {
        if (waitingForFlushConfirmation) {
            session.releaseOutputLease(event.lease)
            return true
        }
        if ((event.descriptor.flags and DecoderPluginContract.BUFFER_FLAG_DECODE_ONLY) != 0) {
            session.releaseOutputLease(event.lease)
            decoderCounters.skippedOutputBufferCount++
            return true
        }
        val rawBytes = session.copyOutputBytes(event)
        if (rawBytes == null) {
            session.releaseOutputLease(event.lease)
            if (session.isSessionClosed || session.terminationInfo != null) {
                // 并发禁用、卸载或断连已提前废弃共享池，直接按原子锁定的首次终止原因分类上报，严禁误报非法描述符
                val (category, reason) = resolveClosedAudioSessionFailure(session, "audio_session_closed_during_copy")
                handleActiveSessionFailure(
                    category = category,
                    reason = reason,
                    errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                )
                return false
            }
            handleActiveSessionFailure(
                category = PluginFailureCategory.INVALID_SHARED_DESCRIPTOR,
                reason = "output_copy_out_of_bounds",
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            )
            return false
        }
        if (!audioSinkConfigured) {
            if (!configureAudioSinkForFormat(
                    DecodedFormatInfo(
                        mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                        sampleRateHz = event.descriptor.sampleRateHz,
                        channelCount = event.descriptor.channelCount,
                        pcmEncoding = event.descriptor.pcmEncoding,
                    ),
                )
            ) {
                session.releaseOutputLease(event.lease)
                return false
            }
        }
        if (rawBytes.isEmpty()) {
            session.releaseOutputLease(event.lease)
            return true
        }
        val pluginSampleBytes = if (pluginReportedFloatPcm) Float.SIZE_BYTES else Short.SIZE_BYTES
        val pluginFrameBytes = activeSourceChannels.coerceAtLeast(1) * pluginSampleBytes
        if (rawBytes.size % pluginFrameBytes != 0) {
            session.releaseOutputLease(event.lease)
            handleActiveSessionFailure(
                category = PluginFailureCategory.INVALID_SHARED_DESCRIPTOR,
                reason = "audio_output_unaligned_frame_bytes",
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            )
            return false
        }
        val sinkBytes =
            if (convertPluginFloatToS16InHost) {
                convertFloatLeBytesToS16Le(rawBytes)
            } else {
                rawBytes
            }
        if (!hasProducedValidOutput) {
            hasProducedValidOutput = true
            clearReplayBuffer()
            onPluginActiveStateChanged(
                PluginAudioActiveState(
                    component = session.component,
                    decoderName = session.decoderDisplayName,
                    pluginVersion = session.pluginVersionCode.takeIf { it > 0L }?.toString(),
                    outputFloat = activeOutputFloat,
                    sourceChannels = activeSourceChannels,
                    outputReady = true,
                ),
            )
        }
        val paced = pacer.acceptDecodedChunk(sinkBytes, event.descriptor.ptsUs)
        if (paced == null) {
            session.releaseOutputLease(event.lease)
            return true
        }
        val (pcmBytes, exactPtsUs) = paced
        val outItem = PendingSinkOutput(ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN), exactPtsUs, event.lease)
        if (writePendingToAudioSink(outItem)) {
            session.releaseOutputLease(event.lease)
            decoderCounters.renderedOutputBufferCount++
            return true
        }
        // 部分写入：保留读取位置与槽位租约，待下次 render 写完再归还
        pendingOutput = outItem
        return false
    }

    @Suppress("ReturnCount") // 依次处理等待 Flush、挂起输出、热切重放队列、重试包、媒体源读取与 EOS 排空。
    private fun feedInputOnce(): Boolean {
        if (waitingForFlushConfirmation || pendingOutput != null) return false
        val session = activeSession ?: return false
        if (pendingReplayPackets.isNotEmpty() || pendingReplayDrainOnComplete) {
            return drainPendingReplayPacketsOnce()
        }
        if (inputStreamEnded) return false

        val queued = pendingInputPacket
        if (queued != null) {
            return when (session.submitPacket(queued.bytes, queued.ptsUs, queued.flags)) {
                PluginSubmitOutcome.SUBMITTED -> {
                    recordReplayPacketIfBeforeFirstOutput(queued)
                    pendingInputPacket = null
                    decoderCounters.queuedInputBufferCount++
                    true
                }

                PluginSubmitOutcome.TRY_AGAIN_LATER -> false
                PluginSubmitOutcome.PACKET_TOO_LARGE -> {
                    pendingInputPacket = null
                    handleActiveSessionFailure(
                        category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                        reason = "audio_packet_too_large",
                        errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                    )
                    false
                }

                PluginSubmitOutcome.INVALID_STATE -> {
                    pendingInputPacket = null
                    val (category, reason) = resolveClosedAudioSessionFailure(session, "submit_invalid_state")
                    handleActiveSessionFailure(
                        category = category,
                        reason = reason,
                        errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                    )
                    false
                }
            }
        }

        val holder = formatHolder
        holder.clear()
        inputBuffer.clear()
        val result = readSource(holder, inputBuffer, 0)
        return when (result) {
            C.RESULT_FORMAT_READ -> {
                val nextFormat = checkNotNull(holder.format)
                val nextPeriodAtStart = pendingNextPeriodAtStreamStart
                pendingNextPeriodAtStreamStart = false
                if (activeSession != null && isSameAudioDecoderFormat(inputFormat, nextFormat)) {
                    inputFormat = nextFormat
                    if (nextPeriodAtStart) {
                        pacer.resetForSeek(nextFormat.encoderDelay.coerceAtLeast(0))
                        pendingStreamStartEncoderDelay = false
                    }
                } else {
                    onInputFormatChanged(nextFormat, applyStreamStartDelay = nextPeriodAtStart)
                }
                false
            }

            C.RESULT_BUFFER_READ -> {
                if (inputBuffer.isEndOfStream) {
                    inputStreamEnded = true
                    session.drain()
                    false
                } else {
                    pendingNextPeriodAtStreamStart = false
                    inputBuffer.flip()
                    val data = inputBuffer.data
                    val size = data?.remaining() ?: 0
                    if (size <= 0) return true
                    val bytes = ByteArray(size)
                    data?.get(bytes)
                    val flags =
                        if (inputBuffer.timeUs < lastResetPositionUs) {
                            DecoderPluginContract.BUFFER_FLAG_DECODE_ONLY
                        } else {
                            0
                        }
                    pendingInputPacket = BufferedReplayPacket(bytes = bytes, ptsUs = inputBuffer.timeUs, flags = flags)
                    true
                }
            }

            else -> false
        }
    }

    private fun completeEndOfStreamTransition(session: PluginAudioSessionHandle) {
        if (pendingStreamChangeReset) {
            transitionToNextPeriodOnSession(session)
        } else {
            outputStreamEnded = true
            audioSink.playToEndOfStream()
        }
    }

    private fun transitionToNextPeriodOnSession(session: PluginAudioSessionHandle) {
        pendingStreamChangeReset = false
        pendingEosTransition = false
        inputStreamEnded = false
        outputStreamEnded = false
        pendingInputPacket = null
        clearReplayBuffer()
        val delayFrames =
            if (pendingNextPeriodAtStreamStart) {
                inputFormat?.encoderDelay?.coerceAtLeast(0) ?: 0
            } else {
                0
            }
        pacer.resetForSeek(delayFrames)
        pendingStreamStartEncoderDelay = false
        val gen = session.flush()
        if (gen > 0L) {
            waitingForFlushConfirmation = true
            expectedFlushGeneration = gen
        }
    }

    private fun isSameAudioDecoderFormat(
        current: Format?,
        next: Format,
    ): Boolean {
        if (current == null) return false
        if (current.sampleMimeType != next.sampleMimeType ||
            current.sampleRate != next.sampleRate ||
            current.channelCount != next.channelCount ||
            current.initializationData.size != next.initializationData.size
        ) {
            return false
        }
        return current.initializationData.indices.all { i ->
            current.initializationData[i].contentEquals(next.initializationData[i])
        }
    }

    private fun checkSessionHealthAndStall() {
        val session = activeSession ?: return
        if (session.invalidDescriptorCount() > 0L) {
            handleActiveSessionFailure(
                category = PluginFailureCategory.INVALID_SHARED_DESCRIPTOR,
                reason = "invalid_descriptor_rejected",
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            )
            return
        }
        if (session.diagnoseProgress() == PluginProgressDiagnosis.STALLED_TIMEOUT) {
            handleActiveSessionFailure(
                category = PluginFailureCategory.CRASH_OR_TIMEOUT,
                reason = "audio_plugin_stalled_timeout",
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            )
        }
    }

    private fun resolveClosedAudioSessionFailure(
        session: PluginAudioSessionHandle,
        fallbackReason: String,
    ): Pair<PluginFailureCategory, String> {
        val term = session.terminationInfo
        if (term != null) {
            return term.toFailureCategory() to "plugin_error_${term.errorCode}"
        }
        val polled = session.pollEvent(0L)
        if (polled is PluginSessionEvent.Error) {
            val category =
                when (polled.errorCode) {
                    DecoderPluginContract.ERROR_UNSUPPORTED_FORMAT -> PluginFailureCategory.UNSUPPORTED_FORMAT
                    DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER -> PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL
                    else -> PluginFailureCategory.CRASH_OR_TIMEOUT
                }
            return category to "plugin_error_${polled.errorCode}"
        }
        return PluginFailureCategory.CRASH_OR_TIMEOUT to fallbackReason
    }

    private fun handleActiveSessionFailure(
        category: PluginFailureCategory,
        reason: String,
        errorCode: Int,
    ) {
        val failed = activeSession
        val format = inputFormat
        // 活跃期一旦拒绝过非法描述符，即使后续紧接着发生并发禁用或断连关闭，也必须优先上报非法描述符触发立即隔离
        val hadInvalidDescriptor = failed != null && failed.invalidDescriptorCount() > 0L
        val effectiveCategory =
            if (hadInvalidDescriptor) PluginFailureCategory.INVALID_SHARED_DESCRIPTOR else category
        val effectiveReason =
            if (hadInvalidDescriptor && category != PluginFailureCategory.INVALID_SHARED_DESCRIPTOR) {
                "invalid_descriptor_rejected"
            } else {
                reason
            }
        releaseActiveSession()
        if (failed != null) {
            onBackendFailed(
                format?.let { DecoderRouter.canonicalTrackId(it) } ?: FailedBackendKey.ANY_TRACK_ID,
                failed.component,
                failed.pluginVersionCode,
                failed.sessionId,
                effectiveCategory,
                effectiveReason,
            )
        }
        // 第一级恢复：首块有效 PCM 产出前，若同轨还有下一个候选插件，直接在渲染器内热切并重放首包
        if (!hasProducedValidOutput && candidateIndex < candidateQueue.size && format != null) {
            ensureActiveSessionOrFailover()
            return
        }
        // 第二级恢复：运行期崩溃或同轨插件耗尽，抛回引擎尝试其他 Renderer / 切轨 / 故障静音
        throw createRendererException(
            IllegalStateException("音频插件解码失败（$effectiveReason）"),
            format,
            errorCode,
        )
    }

    private fun configureAudioSinkForFormat(info: DecodedFormatInfo): Boolean {
        val sr =
            info.sampleRateHz.takeIf { it > 0 }
                ?: inputFormat?.sampleRate?.takeIf { it != Format.NO_VALUE && it > 0 }
                ?: DEFAULT_SAMPLE_RATE
        val ch =
            info.channelCount.takeIf { it > 0 }
                ?: inputFormat?.channelCount?.takeIf { it != Format.NO_VALUE && it > 0 }
                ?: DEFAULT_CHANNELS
        val reportedFloat = info.pcmEncoding == DecoderPluginContract.PCM_ENCODING_F32LE
        val wantFloat = reportedFloat && !renegotiatedToS16
        val pcmEncoding = if (wantFloat) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_16BIT

        // 若设备不支持源多声道直出（>2 声道），自动开启宿主侧统一 ITU-R BS.775 下混；<=2 声道必须复位防止污染共享处理器
        if (hostDownmixProcessor != null) {
            if (ch > DEFAULT_CHANNELS) {
                val directFormat = buildRawPcmFormat(sr, ch, pcmEncoding)
                val supported = audioSink.getFormatSupport(directFormat) != AudioSink.SINK_FORMAT_UNSUPPORTED
                hostDownmixProcessor.setForceDownmixForUnsupportedOutput(!supported)
            } else {
                hostDownmixProcessor.setForceDownmixForUnsupportedOutput(false)
            }
        }

        val rawFormat = buildRawPcmFormat(sr, ch, pcmEncoding)
        val primaryConfigured = runCatching { audioSink.configure(rawFormat, 0, null) }.isSuccess
        if (primaryConfigured) {
            pluginReportedFloatPcm = reportedFloat
            activeOutputFloat = wantFloat
            convertPluginFloatToS16InHost = reportedFloat && !activeOutputFloat
        } else if (wantFloat) {
            val fallbackConfigured =
                runCatching { audioSink.configure(buildRawPcmFormat(sr, ch, C.ENCODING_PCM_16BIT), 0, null) }.isSuccess
            if (!fallbackConfigured) {
                audioSinkConfigured = false
                handleActiveSessionFailure(
                    category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                    reason = "audio_sink_configure_failed",
                    errorCode = PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                )
                return false
            }
            renegotiatedToS16 = true
            pluginReportedFloatPcm = true
            activeOutputFloat = false
            // 插件输出 F32LE 而下游仅接受 S16LE 时，必须在宿主显式限幅量化为 S16LE，绝不把 F32LE 字节当作 S16LE 写入
            convertPluginFloatToS16InHost = true
        } else {
            audioSinkConfigured = false
            handleActiveSessionFailure(
                category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                reason = "audio_sink_configure_failed",
                errorCode = PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            )
            return false
        }
        audioSinkConfigured = true
        activeSourceChannels = ch
        val encoderDelayFrames =
            if (pendingStreamStartEncoderDelay) {
                pendingStreamStartEncoderDelay = false
                inputFormat?.encoderDelay?.coerceAtLeast(0) ?: 0
            } else {
                pacer.remainingDelayFramesCount
            }
        pacer.configure(
            sampleRateHz = sr,
            channelCount = ch,
            isFloat = activeOutputFloat,
            encoderDelayFrames = encoderDelayFrames,
            encoderPaddingFrames = inputFormat?.encoderPadding?.coerceAtLeast(0) ?: 0,
        )
        onPluginDecoderActive(activeSession?.decoderDisplayName, activeOutputFloat, activeSourceChannels)
        activeSession?.let { active ->
            onPluginActiveStateChanged(
                PluginAudioActiveState(
                    component = active.component,
                    decoderName = active.decoderDisplayName,
                    pluginVersion = active.pluginVersionCode.takeIf { it > 0L }?.toString(),
                    outputFloat = activeOutputFloat,
                    sourceChannels = activeSourceChannels,
                    outputReady = hasProducedValidOutput,
                ),
            )
        }
        return true
    }

    private fun convertFloatLeBytesToS16Le(floatBytes: ByteArray): ByteArray {
        val sampleCount = floatBytes.size / Float.SIZE_BYTES
        val inBuf = ByteBuffer.wrap(floatBytes).order(ByteOrder.LITTLE_ENDIAN)
        val outBuf = ByteBuffer.allocate(sampleCount * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        repeat(sampleCount) {
            outBuf.putShort(FloatToPcm16BridgeAudioProcessor.quantizeFloatToPcm16(inBuf.float))
        }
        return outBuf.array()
    }

    private fun writePendingToAudioSink(item: PendingSinkOutput): Boolean =
        audioSink.handleBuffer(item.buffer, item.ptsUs, 1)

    private fun canAudioSinkSupport(
        sampleRate: Int,
        channels: Int,
        pcmEncoding: Int,
    ): Boolean {
        val media3Encoding =
            if (pcmEncoding == DecoderPluginContract.PCM_ENCODING_F32LE) C.ENCODING_PCM_FLOAT else C.ENCODING_PCM_16BIT
        val direct = audioSink.getFormatSupport(buildRawPcmFormat(sampleRate, channels, media3Encoding))
        if (direct != AudioSink.SINK_FORMAT_UNSUPPORTED) return true
        // 若源多声道超出硬件直出，只要宿主可下混至立体声且 AudioSink 支持立体声即放行
        return channels > DEFAULT_CHANNELS &&
            audioSink.getFormatSupport(buildRawPcmFormat(sampleRate, DEFAULT_CHANNELS, media3Encoding)) !=
            AudioSink.SINK_FORMAT_UNSUPPORTED
    }

    private fun buildRawPcmFormat(
        sampleRate: Int,
        channels: Int,
        pcmEncoding: Int,
    ): Format =
        Format
            .Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setSampleRate(sampleRate)
            .setChannelCount(channels)
            .setPcmEncoding(pcmEncoding)
            .build()

    private fun recordReplayPacketIfBeforeFirstOutput(packet: BufferedReplayPacket) {
        if (hasProducedValidOutput) return
        if (preOutputReplayPackets.size >= MAX_PRE_OUTPUT_REPLAY_PACKETS) return
        if (preOutputReplayBytes + packet.bytes.size > MAX_PRE_OUTPUT_REPLAY_BYTES) return
        preOutputReplayPackets.addLast(packet)
        preOutputReplayBytes += packet.bytes.size
    }

    private fun clearReplayBuffer() {
        preOutputReplayPackets.clear()
        preOutputReplayBytes = 0
        pendingReplayPackets.clear()
        pendingReplayDrainOnComplete = false
    }

    private fun releasePendingOutputLease() {
        val pending = pendingOutput
        pendingOutput = null
        val lease = pending?.lease ?: return
        activeSession?.releaseOutputLease(lease)
    }

    private fun releaseActiveSession() {
        releasePendingOutputLease()
        pendingFormatChange = null
        pendingInputPacket = null
        pendingReplayPackets.clear()
        pendingReplayDrainOnComplete = false
        waitingForFlushConfirmation = false
        expectedFlushGeneration = -1L
        pluginReportedFloatPcm = false
        convertPluginFloatToS16InHost = false
        val session = activeSession
        activeSession = null
        runCatching { session?.close() }
    }

    private fun updateCurrentPosition() {
        val sinkPosUs = audioSink.getCurrentPositionUs(isEnded)
        if (sinkPosUs != AudioSink.CURRENT_POSITION_NOT_SET) {
            currentPositionUs =
                if (allowPositionDiscontinuity) sinkPosUs else maxOf(currentPositionUs, sinkPosUs)
            allowPositionDiscontinuity = false
        }
    }

    /** 提供宿主侧音频初始化头规范化工具与常量。 */
    internal companion object {
        /** 暴露给引擎与故障隔离器的唯一插件音频渲染器名称。 */
        internal const val RENDERER_NAME = "JustPlayerPluginAudioRenderer"

        private const val DEFAULT_SAMPLE_RATE = 48_000
        private const val DEFAULT_CHANNELS = 2
        private const val MAX_PRE_OUTPUT_REPLAY_PACKETS = 64
        private const val MAX_PRE_OUTPUT_REPLAY_BYTES = 4 * 1024 * 1024

        /**
         * 在宿主侧规范化音频初始化数据分段（例如为 Vorbis 两段头补齐标准注释头并保留分段边界），
         * 避免插件自行猜测容器头布局。
         *
         * @param format Media3 音频轨道格式。
         * @return 规范化后的初始化数据分段列表。
         */
        internal fun normalizeAudioInitData(format: Format): List<ByteArray> {
            val raw = format.initializationData
            if (raw.isEmpty()) return emptyList()
            if (format.sampleMimeType == MimeTypes.AUDIO_VORBIS) {
                val merged = FfmpegAudioDecoder.buildAudioExtraData(format.sampleMimeType, raw)
                return if (merged != null) listOf(merged) else raw
            }
            return raw
        }
    }
}
