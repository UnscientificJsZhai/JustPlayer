package com.unscientificjszhai.justplayer.plugin.reference

import android.os.Build
import com.unscientificjszhai.justplayer.plugin.protocol.CodecCapability
import com.unscientificjszhai.justplayer.plugin.protocol.DecodedFormatInfo
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderSessionConfig
import com.unscientificjszhai.justplayer.plugin.protocol.IDecoderCallback
import com.unscientificjszhai.justplayer.plugin.protocol.InitDataSegmentCodec
import com.unscientificjszhai.justplayer.plugin.protocol.InputBufferDescriptor
import com.unscientificjszhai.justplayer.plugin.protocol.OutputBufferDescriptor
import com.unscientificjszhai.justplayer.plugin.protocol.PluginCapabilities
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 免版税无权限参考解码器插件服务实现（仅包含真实原生实现的 AV1 `libdav1d` 与 RFC 9639 FLAC 能力）。
 *
 * 继承 [IsolatedDecoderPluginService]，自动享有首次握手 `Binder.getCallingUid()` 原子锁定、
 * 输入共享内存 `PROT_READ` 强制校验与单实例会话数隔离保护。
 * 能力申报严格绑定原生真实可用解码器（绝不申报占位格式，也不输出任何合成 YUV 或伪随机 PCM）；
 * 音频 FLAC 路径使用自包含 RFC 9639 原生解码器输出源声道无损 `PCM S16LE` / `PCM F32LE`，
 * 不在插件侧执行任何多声道下混或 SDR 色调映射。
 */
class ReferenceDecoderPluginService : IsolatedDecoderPluginService() {
    override val supportedFeatures: Long
        get() {
            val base =
                DecoderPluginContract.FEATURE_AUDIO_DECODE or
                    DecoderPluginContract.FEATURE_SHARED_MEMORY_INIT_DATA or
                    DecoderPluginContract.FEATURE_DEFERRED_FORMAT_PROBING
            return if (ReferenceNativeDecoder.hasDav1d()) {
                base or
                    DecoderPluginContract.FEATURE_VIDEO_8BIT_DECODE or
                    DecoderPluginContract.FEATURE_VIDEO_10BIT_DECODE or
                    DecoderPluginContract.FEATURE_FRAME_STEP
            } else {
                base
            }
        }

    override val pluginVersionName: String = BuildConfig.VERSION_NAME

    override val pluginVersionCode: Long = BuildConfig.VERSION_CODE.toLong()

    override val maxConcurrentSessions: Int = BuildConfig.MAX_CONCURRENT_SESSIONS.coerceAtLeast(1)

    override fun isNativeRuntimeReady(): Boolean = ReferenceNativeDecoder.isLoaded()

    override fun buildSelfCheckSummary(): String =
        "${ReferenceNativeDecoder.runtimeInfo()};abi=${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()};" +
            "maxSess=$maxConcurrentSessions"

    override fun provideCapabilities(): PluginCapabilities =
        buildReferenceCapabilities(
            abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            maxSessions = maxConcurrentSessions,
            hasDav1d = ReferenceNativeDecoder.hasDav1d(),
            supports10Bit = true,
            supportsFrameStep = true,
        )

    override fun createDecoderSessionHandler(
        config: DecoderSessionConfig,
        inputReadOnly: ByteBuffer,
        outputReadWrite: ByteBuffer,
        callback: IDecoderCallback,
    ): PluginDecoderSessionHandler? {
        val hasDav1d = ReferenceNativeDecoder.hasDav1d()
        if (!isSupportedMime(config.mimeType, hasDav1d = hasDav1d)) return null
        val handler =
            ReferenceDecoderSessionHandler(
                config = config,
                inputReadOnly = inputReadOnly,
                outputReadWrite = outputReadWrite,
                callback = callback,
            )
        if (!handler.isNativeSessionReady()) {
            handler.onClose()
            return null
        }
        return handler
    }

    /** 提供可脱离 Android 运行环境在 JVM 单测中复用的免版税能力声明构造器。 */
    internal companion object {
        /**
         * 判断给定规范 MIME 是否属于本参考插件当前构建真实可用的免版税格式集合。
         *
         * @param mimeType 规范化小写 MIME 字符串。
         * @param hasDav1d 当前原生库是否已链接真实 `libdav1d`（为假时不放行 `video/av01`）。
         * @return 属于当前真实可用免版税支持列表时返回真。
         */
        fun isSupportedMime(
            mimeType: String,
            hasDav1d: Boolean = true,
        ): Boolean =
            when (mimeType) {
                "audio/flac" -> true
                "video/av01" -> hasDav1d
                else -> false
            }

        /**
         * 构造免版税参考插件的不可变能力清单（严格绑定真实原生解码器：RFC 9639 FLAC，以及仅在链接 `libdav1d` 时开放的 AV1）。
         *
         * @param abi 当前运行态主 ABI 字符串。
         * @param maxSessions 单实例最大并发会话数，默认 2。
         * @param hasDav1d 当前原生库是否已链接真实 `libdav1d`，为假时不申报 `video/av01`。
         * @param supports10Bit 是否声明支持 10 位 `YUV420P10LE` 与 HDR 元数据透传，默认真。
         * @param supportsFrameStep 是否声明支持精确逐帧，默认真。
         * @return 不可变能力对象 [PluginCapabilities]。
         */
        fun buildReferenceCapabilities(
            abi: String,
            maxSessions: Int = 2,
            hasDav1d: Boolean = true,
            supports10Bit: Boolean = true,
            supportsFrameStep: Boolean = true,
        ): PluginCapabilities {
            val safeMaxSessions = maxSessions.coerceAtLeast(1)
            val pcmMask =
                (1 shl DecoderPluginContract.PCM_ENCODING_S16LE) or
                    (1 shl DecoderPluginContract.PCM_ENCODING_F32LE)
            val yuvMask =
                if (supports10Bit) {
                    (1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P) or
                        (1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE)
                } else {
                    1 shl DecoderPluginContract.PIXEL_FORMAT_YUV420P
                }
            val bitDepthMask = if (supports10Bit) (1 shl 8) or (1 shl 10) else (1 shl 8)
            val codecs =
                buildList {
                    add(
                        CodecCapability(
                            mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                            mimeType = "audio/flac",
                            codecDisplayName = "Reference FLAC (Royalty-Free)",
                            supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                            maxInputBytes = DecoderPluginContract.MAX_AUDIO_INPUT_PACKET_BYTES,
                            maxConcurrentSessions = safeMaxSessions,
                            maxAudioChannels = 8,
                            supportedPcmEncodings = pcmMask,
                        ),
                    )
                    if (hasDav1d) {
                        add(
                            CodecCapability(
                                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                                mimeType = "video/av01",
                                codecDisplayName = "Reference dav1d AV1 (Royalty-Free)",
                                supportedPacketFormats = DecoderPluginContract.PACKET_FORMAT_RAW,
                                maxInputBytes = DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
                                maxConcurrentSessions = safeMaxSessions,
                                maxVideoWidth = 3840,
                                maxVideoHeight = 2160,
                                supportedBitDepths = bitDepthMask,
                                supportedPixelFormats = yuvMask,
                                supportsHdrMetadata = supports10Bit,
                                supportsFrameStep = supportsFrameStep,
                            ),
                        )
                    }
                }
            val summary =
                if (hasDav1d) {
                    "JustPlayer Reference Royalty-Free Plugin (AV1 dav1d / FLAC)"
                } else {
                    "JustPlayer Reference Royalty-Free Plugin (FLAC only)"
                }
            return PluginCapabilities(
                codecs = codecs,
                nativeLibraryAbi = abi,
                engineSummary = summary,
            )
        }
    }
}

/**
 * 暂存于参考插件侧的待送入 AV1 压缩包（当原生层 `pendingData` 因输出池扩容或背压中断尚未清空时保序排队，避免吞包）。
 *
 * @property bytes 压缩包原始 OBU 字节数组副本。
 * @property ptsUs 呈现时间戳（微秒）。
 * @property flags 输入标志位。
 * @property generation 归属代次编号。
 */
private class PendingVideoPacket(
    val bytes: ByteArray,
    val ptsUs: Long,
    val flags: Int,
    val generation: Long,
)

/**
 * 免版税参考插件的串行异步解码会话处理器：严格维护槽位租约、代次、Flush 确认与单次 EOS。
 *
 * @param config 会话配置。
 * @param inputReadOnly 宿主共享输入池只读映射。
 * @param outputReadWrite 插件输出共享池读写映射。
 * @param callback 宿主 `oneway` 回调代理。
 */
@Suppress("TooManyFunctions", "LargeClass") // 单会话串行处理器统一维护原生 FLAC/AV1 生命周期、共享内存互斥锁与槽位租约。
private class ReferenceDecoderSessionHandler(
    private val config: DecoderSessionConfig,
    private val inputReadOnly: ByteBuffer,
    private var outputReadWrite: ByteBuffer,
    private val callback: IDecoderCallback,
) : PluginDecoderSessionHandler {
    private val worker = Executors.newSingleThreadExecutor()
    private val memoryAccessLock = Any()
    private val closed = AtomicBoolean(false)
    private val activeGeneration = AtomicLong(0L)
    private val requestedGeneration = AtomicLong(0L)
    private val outputLeaseSeq = AtomicLong(0L)
    private val videoFrameSeq = AtomicLong(0L)
    private val emittedFrames = AtomicLong(0L)
    private val submittedMediaPackets = AtomicLong(0L)
    private val eosEmittedForGeneration = AtomicLong(-1L)
    private val reconfigureEpoch = AtomicInteger(0)
    private val pendingReconfigureCount = AtomicInteger(0)
    private val slotLock = Any()
    private var activeOutputPoolId = config.outputPoolId
    private var activeOutputSlotCount = config.outputSlotCount
    private var activeOutputSlotSizeBytes = config.outputSlotSizeBytes
    private var slotOccupied = BooleanArray(config.outputSlotCount)
    private var slotLeaseIds = LongArray(config.outputSlotCount)
    private var slotGenerations = LongArray(config.outputSlotCount)
    private var slotCursor = 0
    private var sharedInitDataSegments: List<ByteArray> = config.inlineInitData
    private var av1ConfigFed = false
    private var reportedSampleRate = 0
    private var reportedChannels = 0
    private var reportedVideoFormat = false
    private var reportedVideoWidth = 0
    private var reportedVideoHeight = 0
    private var reportedVideoBitDepth = 0
    private var reportedVideoColorSpace = DecoderPluginContract.COLOR_SPACE_UNSPECIFIED
    private var reportedVideoColorRange = DecoderPluginContract.COLOR_RANGE_UNSPECIFIED
    private var reportedVideoColorTransfer = DecoderPluginContract.COLOR_TRANSFER_UNSPECIFIED
    private var videoFormatVersion = 0
    private val flacInfoOut = IntArray(FLAC_INFO_FIELDS)
    private val av1MetaOut = IntArray(AV1_META_FIELDS)
    private val av1PtsOut = LongArray(1)
    private val pendingVideoPackets = ArrayDeque<PendingVideoPacket>()
    private var hasNativePendingAv1Data = false
    private val drainEosTracker = DeferredDrainEosTracker()

    private var av1Handle: Long =
        if (config.mediaType == DecoderPluginContract.MEDIA_TYPE_VIDEO && ReferenceNativeDecoder.hasDav1d()) {
            ReferenceNativeDecoder.createAv1(threads = AV1_DECODE_THREADS)
        } else {
            0L
        }

    private var flacHandle: Long =
        if (config.mediaType == DecoderPluginContract.MEDIA_TYPE_AUDIO && config.mimeType == "audio/flac") {
            ReferenceNativeDecoder.createFlac(
                streamInfo = config.inlineInitData.firstOrNull(),
                fallbackSampleRate = config.sampleRateHz.coerceAtLeast(0),
                fallbackChannels = config.channelCount.coerceAtLeast(0),
            )
        } else {
            0L
        }

    /**
     * 检查当前会话对应的真实原生解码器上下文是否创建成功。
     *
     * @return 视频会话已持有真实 `libdav1d` 句柄或音频会话已持有真实 FLAC 句柄时返回真。
     */
    fun isNativeSessionReady(): Boolean =
        when (config.mediaType) {
            DecoderPluginContract.MEDIA_TYPE_VIDEO -> av1Handle != 0L && ReferenceNativeDecoder.hasDav1d()
            DecoderPluginContract.MEDIA_TYPE_AUDIO -> flacHandle != 0L
            else -> false
        }

    override fun onSubmitInput(descriptor: InputBufferDescriptor) {
        if (closed.get()) return
        runCatching {
            worker.execute {
                synchronized(memoryAccessLock) {
                    if (closed.get()) return@execute
                    handleSubmitInputLocked(descriptor)
                }
            }
        }
    }

    @Suppress("ReturnCount") // 依次处理过期代次、共享初始化段、EOS 与真实原生音视频解码（绝无合成回退）。
    private fun handleSubmitInputLocked(descriptor: InputBufferDescriptor) {
        if (descriptor.generation < activeGeneration.get()) {
            notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_NONE)
            return
        }
        if (descriptor.generation > activeGeneration.get()) {
            activeGeneration.set(descriptor.generation)
        }
        if ((descriptor.flags and DecoderPluginContract.BUFFER_FLAG_INIT_DATA_IN_SHARED_MEMORY) != 0) {
            handleSharedInitDataLocked(descriptor)
            return
        }
        if ((descriptor.flags and DecoderPluginContract.BUFFER_FLAG_END_OF_STREAM) != 0) {
            notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_NONE)
            drainVideoFramesLocked(descriptor.generation)
            val eosToEmit = drainEosTracker.onDrainAttemptCompleted(descriptor.generation, isDrainBlockedLocked())
            if (eosToEmit != null) emitEosOnce(eosToEmit)
            return
        }
        submittedMediaPackets.incrementAndGet()
        if (config.mediaType == DecoderPluginContract.MEDIA_TYPE_VIDEO) {
            if (av1Handle == 0L || !ReferenceNativeDecoder.hasDav1d()) {
                notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_UNSUPPORTED_FORMAT)
                runCatching {
                    callback.onError(
                        config.sessionToken,
                        descriptor.generation,
                        DecoderPluginContract.ERROR_UNSUPPORTED_FORMAT,
                        "dav1d_unavailable",
                    )
                }
                return
            }
            handleDav1dVideoPacketLocked(descriptor)
            return
        }
        val slot = acquireOutputSlot(descriptor.generation)
        if (slot < 0) {
            notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_RESOURCE_EXHAUSTED)
            return
        }
        val leaseSeq = slotLeaseIds[slot]
        val outDescriptor = produceFlacAudioOutput(slot, leaseSeq, descriptor)
        notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_NONE)
        if (outDescriptor != null) {
            emittedFrames.incrementAndGet()
            runCatching { callback.onOutputReady(config.sessionToken, outDescriptor) }
        } else {
            releaseSlotLocked(slot, descriptor.generation, leaseSeq)
            runCatching {
                callback.onError(
                    config.sessionToken,
                    descriptor.generation,
                    DecoderPluginContract.ERROR_DECODER_INTERNAL,
                    "flac_decode_failed",
                )
            }
        }
    }

    private fun handleSharedInitDataLocked(descriptor: InputBufferDescriptor) {
        val decoded = InitDataSegmentCodec.decode(inputReadOnly, descriptor.offsetBytes, descriptor.lengthBytes)
        if (decoded == null) {
            notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_INVALID_ARGUMENT)
            runCatching {
                callback.onError(
                    config.sessionToken,
                    descriptor.generation,
                    DecoderPluginContract.ERROR_INVALID_ARGUMENT,
                    "共享区初始化数据分段解码失败",
                )
            }
            return
        }
        sharedInitDataSegments = decoded
        av1ConfigFed = false
        if (config.mimeType == "audio/flac") {
            if (flacHandle != 0L) ReferenceNativeDecoder.destroyFlac(flacHandle)
            flacHandle =
                ReferenceNativeDecoder.createFlac(
                    streamInfo = decoded.firstOrNull(),
                    fallbackSampleRate = config.sampleRateHz.coerceAtLeast(0),
                    fallbackChannels = config.channelCount.coerceAtLeast(0),
                )
        } else if (config.mediaType == DecoderPluginContract.MEDIA_TYPE_VIDEO) {
            feedAv1ConfigObusIfNeededLocked()
        }
        notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_NONE)
    }

    override fun onReleaseOutput(
        poolId: Int,
        slotIndex: Int,
        generation: Long,
        leaseSeq: Long,
    ) {
        synchronized(slotLock) {
            if (poolId != activeOutputPoolId) return
        }
        releaseSlotLocked(slotIndex, generation, leaseSeq)
    }

    override fun onReconfigureOutputPool(
        newOutputPoolId: Int,
        newOutputSlotCount: Int,
        newOutputSlotSizeBytes: Int,
        newOutputReadWrite: ByteBuffer,
    ): Int {
        if (closed.get()) return DecoderPluginContract.ERROR_INVALID_ARGUMENT
        // 在获取 memoryAccessLock 之前先标记重配中并递增重配代数，立刻唤醒并打断 acquireOutputSlot 的满槽等待，根除跨锁死锁
        pendingReconfigureCount.incrementAndGet()
        reconfigureEpoch.incrementAndGet()
        synchronized(slotLock) { (slotLock as Object).notifyAll() }
        val genForPending: Long
        try {
            synchronized(memoryAccessLock) {
                if (closed.get()) return DecoderPluginContract.ERROR_INVALID_ARGUMENT
                synchronized(slotLock) {
                    outputReadWrite = newOutputReadWrite
                    activeOutputPoolId = newOutputPoolId
                    activeOutputSlotCount = newOutputSlotCount
                    activeOutputSlotSizeBytes = newOutputSlotSizeBytes
                    slotOccupied = BooleanArray(newOutputSlotCount)
                    slotLeaseIds = LongArray(newOutputSlotCount)
                    slotGenerations = LongArray(newOutputSlotCount)
                    slotCursor = 0
                    (slotLock as Object).notifyAll()
                }
                genForPending = activeGeneration.get()
            }
        } finally {
            pendingReconfigureCount.decrementAndGet()
            synchronized(slotLock) { (slotLock as Object).notifyAll() }
        }
        // 新池就绪后立即在工作线程排空暂存的 pendingPic、原生 pendingData 与待送队列，避免丢帧或吞包
        if (config.mediaType == DecoderPluginContract.MEDIA_TYPE_VIDEO && av1Handle != 0L && ReferenceNativeDecoder.hasDav1d()) {
            runCatching {
                worker.execute {
                    synchronized(memoryAccessLock) {
                        if (closed.get() || genForPending < requestedGeneration.get()) return@execute
                        drainEosTracker.onOutputPoolReconfigured()
                        emitAllReadyDav1dFramesLocked(genForPending, 0)
                        pumpAllPendingVideoLocked(genForPending, 0)
                        emitAllReadyDav1dFramesLocked(genForPending, 0)
                        val deferredEosGen =
                            drainEosTracker.consumeReadyDeferredEos(
                                minValidGeneration = requestedGeneration.get(),
                                stillBlocked = isDrainBlockedLocked(),
                            )
                        if (deferredEosGen != null) {
                            emitEosOnce(deferredEosGen)
                        }
                    }
                }
            }
        }
        return DecoderPluginContract.ERROR_NONE
    }

    override fun onFlush(newGeneration: Long) {
        if (closed.get()) return
        // 立即推进期望代次并唤醒正在背压等待输出槽的工作线程，避免阻塞 Flush 完成。
        requestedGeneration.accumulateAndGet(newGeneration) { cur, next -> maxOf(cur, next) }
        synchronized(slotLock) { (slotLock as Object).notifyAll() }
        runCatching {
            worker.execute {
                synchronized(memoryAccessLock) {
                    if (closed.get()) return@execute
                    if (newGeneration > activeGeneration.get()) {
                        activeGeneration.set(newGeneration)
                    }
                    pendingVideoPackets.clear()
                    hasNativePendingAv1Data = false
                    drainEosTracker.reset()
                    synchronized(slotLock) {
                        slotOccupied.fill(false)
                        slotLeaseIds.fill(0L)
                        slotGenerations.fill(0L)
                        (slotLock as Object).notifyAll()
                    }
                    if (av1Handle != 0L) {
                        ReferenceNativeDecoder.flushAv1(av1Handle)
                        av1ConfigFed = false
                        feedAv1ConfigObusIfNeededLocked()
                    }
                    runCatching { callback.onFlushCompleted(config.sessionToken, newGeneration) }
                }
            }
        }
    }

    override fun onDrain(generation: Long) {
        if (closed.get()) return
        runCatching {
            worker.execute {
                synchronized(memoryAccessLock) {
                    if (closed.get() || generation < activeGeneration.get()) return@execute
                    drainVideoFramesLocked(generation)
                    val eosToEmit = drainEosTracker.onDrainAttemptCompleted(generation, isDrainBlockedLocked())
                    if (eosToEmit != null) emitEosOnce(eosToEmit)
                }
            }
        }
    }

    override fun onClose() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(slotLock) { (slotLock as Object).notifyAll() }
        worker.shutdownNow()
        runCatching { worker.awaitTermination(CLOSE_AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        // 与异步工作线程共用互斥锁，确保返回基类 unmap 共享内存前全部原生与内存读写已彻底退出
        synchronized(memoryAccessLock) {
            pendingVideoPackets.clear()
            hasNativePendingAv1Data = false
            drainEosTracker.reset()
            if (av1Handle != 0L) {
                ReferenceNativeDecoder.destroyAv1(av1Handle)
                av1Handle = 0L
            }
            if (flacHandle != 0L) {
                ReferenceNativeDecoder.destroyFlac(flacHandle)
                flacHandle = 0L
            }
        }
    }

    private fun reportAudioFormatIfChanged(
        generation: Long,
        sampleRateHz: Int,
        channelCount: Int,
        pcmEncoding: Int,
    ) {
        if (reportedSampleRate == sampleRateHz && reportedChannels == channelCount) return
        reportedSampleRate = sampleRateHz
        reportedChannels = channelCount
        val info =
            DecodedFormatInfo(
                mediaType = DecoderPluginContract.MEDIA_TYPE_AUDIO,
                sampleRateHz = sampleRateHz,
                channelCount = channelCount,
                pcmEncoding = pcmEncoding,
            )
        runCatching { callback.onOutputFormatChanged(config.sessionToken, generation, info) }
    }

    private fun produceFlacAudioOutput(
        slot: Int,
        leaseSeq: Long,
        input: InputBufferDescriptor,
    ): OutputBufferDescriptor? {
        if (flacHandle == 0L) return null
        val outputFloat = config.preferredPcmEncoding == DecoderPluginContract.PCM_ENCODING_F32LE
        val baseOffset = slot * activeOutputSlotSizeBytes
        flacInfoOut.fill(0)
        val decodedBytes =
            ReferenceNativeDecoder.decodeFlac(
                handle = flacHandle,
                srcBuffer = inputReadOnly,
                srcOffset = input.offsetBytes,
                srcLength = input.lengthBytes,
                dstBuffer = outputReadWrite,
                dstOffset = baseOffset,
                dstCapacity = activeOutputSlotSizeBytes,
                outputFloat = outputFloat,
                outFormatInfo = flacInfoOut,
            )
        if (decodedBytes <= 0) return null
        val sr = flacInfoOut[0].takeIf { it > 0 } ?: config.sampleRateHz.takeIf { it > 0 } ?: DEFAULT_SAMPLE_RATE
        val ch = flacInfoOut[1].takeIf { it > 0 } ?: config.channelCount.takeIf { it > 0 } ?: DEFAULT_CHANNELS
        reportAudioFormatIfChanged(input.generation, sr, ch, config.preferredPcmEncoding)
        return OutputBufferDescriptor(
            poolId = activeOutputPoolId,
            slotIndex = slot,
            offsetBytes = baseOffset,
            lengthBytes = decodedBytes,
            ptsUs = input.ptsUs,
            flags = input.flags and DecoderPluginContract.BUFFER_FLAG_DECODE_ONLY,
            generation = input.generation,
            leaseSeq = leaseSeq,
            sampleRateHz = sr,
            channelCount = ch,
            pcmEncoding = config.preferredPcmEncoding,
        )
    }

    private fun feedAv1ConfigObusIfNeededLocked() {
        if (av1ConfigFed || av1Handle == 0L || !ReferenceNativeDecoder.hasDav1d()) return
        av1ConfigFed = true
        val configObus = ReferenceNativeDecoder.extractAv1ConfigObus(sharedInitDataSegments)
        for (obu in configObus) {
            ReferenceNativeDecoder.sendAv1ConfigData(av1Handle, obu)
        }
    }

    @Suppress("ReturnCount") // 先冲刷可能残留的待送包，再尝试快路径送入当前包或保序入队，最后归还输入槽并排空就绪帧。
    private fun handleDav1dVideoPacketLocked(descriptor: InputBufferDescriptor) {
        feedAv1ConfigObusIfNeededLocked()
        if (!pumpAllPendingVideoLocked(descriptor.generation, descriptor.flags)) {
            enqueuePendingVideoPacketLocked(descriptor)
            notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_NONE)
            return
        }
        val sendRes =
            ReferenceNativeDecoder.sendAv1Packet(
                handle = av1Handle,
                srcBuffer = inputReadOnly,
                srcOffset = descriptor.offsetBytes,
                srcLength = descriptor.lengthBytes,
                ptsUs = descriptor.ptsUs,
            )
        when (sendRes) {
            DAV1D_SEND_OK -> {
                notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_NONE)
                emitAllReadyDav1dFramesLocked(descriptor.generation, descriptor.flags)
            }

            DAV1D_SEND_EAGAIN -> {
                // 新包已安全拷贝暂存至原生层 pendingData，归还输入槽后立即尝试排空就绪帧并重推 pendingData
                hasNativePendingAv1Data = true
                notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_NONE)
                pumpNativePendingDataLocked(descriptor.generation, descriptor.flags)
            }

            DAV1D_SEND_HAS_PENDING -> {
                // 防御性分支：若原生层仍有未清空暂存包，绝不丢弃当前新包，保序排队待重配后继续送入
                hasNativePendingAv1Data = true
                enqueuePendingVideoPacketLocked(descriptor)
                notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_NONE)
            }

            else -> {
                hasNativePendingAv1Data = false
                notifyInputConsumed(descriptor, DecoderPluginContract.ERROR_NONE)
                reportDav1dInternalError(descriptor.generation)
            }
        }
    }

    private fun enqueuePendingVideoPacketLocked(descriptor: InputBufferDescriptor) {
        val len = descriptor.lengthBytes
        if (len <= 0) return
        val copy = ByteArray(len)
        val view = inputReadOnly.duplicate()
        view.position(descriptor.offsetBytes)
        view.get(copy, 0, len)
        pendingVideoPackets.addLast(
            PendingVideoPacket(
                bytes = copy,
                ptsUs = descriptor.ptsUs,
                flags = descriptor.flags,
                generation = descriptor.generation,
            ),
        )
    }

    /**
     * 先排空 `dav1d` 已就绪帧与 `pendingPic`，再按序冲刷原生 `pendingData` 与 Kotlin 侧 [pendingVideoPackets]。
     *
     * @param generation 当前活跃代次编号。
     * @param inputFlags 输入标志位。
     * @return 当且仅当原生 `pendingData` 与 [pendingVideoPackets] 全部清空时返回真；遇槽位不足/背压中断或错误时返回假。
     */
    @Suppress("ReturnCount") // 逐步推进原生 pendingData 与排队包，任何阶段遇槽位不足或错误即刻早返回。
    private fun pumpAllPendingVideoLocked(
        generation: Long,
        inputFlags: Int,
    ): Boolean {
        if (!pumpNativePendingDataLocked(generation, inputFlags)) return false
        while (!closed.get() && generation >= requestedGeneration.get() && pendingVideoPackets.isNotEmpty()) {
            val next = pendingVideoPackets.first()
            if (next.generation < requestedGeneration.get()) {
                pendingVideoPackets.removeFirst()
                continue
            }
            val sendRes = ReferenceNativeDecoder.sendAv1Bytes(av1Handle, next.bytes, next.ptsUs)
            when (sendRes) {
                DAV1D_SEND_OK -> {
                    pendingVideoPackets.removeFirst()
                    emitAllReadyDav1dFramesLocked(next.generation, next.flags)
                }

                DAV1D_SEND_EAGAIN -> {
                    hasNativePendingAv1Data = true
                    pendingVideoPackets.removeFirst()
                    if (!pumpNativePendingDataLocked(next.generation, next.flags)) return false
                }

                DAV1D_SEND_HAS_PENDING -> {
                    hasNativePendingAv1Data = true
                    if (!pumpNativePendingDataLocked(next.generation, next.flags)) return false
                }

                else -> {
                    hasNativePendingAv1Data = false
                    pendingVideoPackets.removeFirst()
                    reportDav1dInternalError(next.generation)
                    return false
                }
            }
        }
        return pendingVideoPackets.isEmpty()
    }

    /**
     * 反复取出就绪帧并重试把原生层暂存的 `pendingData` 送入 `dav1d`，直至无残留数据或被槽位不足/重配打断。
     *
     * @param generation 当前活跃代次编号。
     * @param inputFlags 输入标志位。
     * @return 原生层 `pendingData` 已清空返回真；仍有残留或发生错误返回假。
     */
    @Suppress("ReturnCount") // 循环排空并推进原生待送包，按无残留、EAGAIN、成功与错误四种分支返回。
    private fun pumpNativePendingDataLocked(
        generation: Long,
        inputFlags: Int,
    ): Boolean {
        if (!hasNativePendingAv1Data) return true
        var guard = 0
        while (!closed.get() && generation >= requestedGeneration.get() && guard++ < MAX_DAV1D_SEND_RETRIES) {
            emitAllReadyDav1dFramesLocked(generation, inputFlags)
            when (ReferenceNativeDecoder.pumpPendingAv1Data(av1Handle)) {
                DAV1D_SEND_OK -> {
                    hasNativePendingAv1Data = false
                    emitAllReadyDav1dFramesLocked(generation, inputFlags)
                    return true
                }

                DAV1D_SEND_EAGAIN -> {
                    // 刚已尝试吐空所有可取帧，仅在还能再吐出一帧时继续重试，否则说明遇到槽位不足或重配中断，安全返回等待
                    if (!receiveAndEmitOneDav1dFrameLocked(generation, inputFlags)) return false
                }

                else -> {
                    hasNativePendingAv1Data = false
                    reportDav1dInternalError(generation)
                    return false
                }
            }
        }
        return false
    }

    private fun emitAllReadyDav1dFramesLocked(
        generation: Long,
        inputFlags: Int,
    ) {
        var emitted = 0
        while (!closed.get() && generation >= requestedGeneration.get() && emitted++ < MAX_DAV1D_DRAIN_FRAMES) {
            if (!receiveAndEmitOneDav1dFrameLocked(generation, inputFlags)) break
        }
    }

    private fun reportDav1dInternalError(generation: Long) {
        runCatching {
            callback.onError(
                config.sessionToken,
                generation,
                DecoderPluginContract.ERROR_DECODER_INTERNAL,
                "dav1d_send_failed",
            )
        }
    }

    private fun isDrainBlockedLocked(): Boolean =
        drainEosTracker.awaitingOutputReconfigure || hasNativePendingAv1Data || pendingVideoPackets.isNotEmpty()

    private fun drainVideoFramesLocked(generation: Long) {
        if (config.mediaType != DecoderPluginContract.MEDIA_TYPE_VIDEO || av1Handle == 0L || !ReferenceNativeDecoder.hasDav1d()) {
            return
        }
        emitAllReadyDav1dFramesLocked(generation, 0)
        pumpAllPendingVideoLocked(generation, 0)
        emitAllReadyDav1dFramesLocked(generation, 0)
    }

    @Suppress("ReturnCount") // 依次处理槽位申请、dav1d 取帧、格式变更/重配、故障注入与输出回调。
    private fun receiveAndEmitOneDav1dFrameLocked(
        generation: Long,
        inputFlags: Int,
    ): Boolean {
        val slot = acquireOutputSlot(generation)
        if (slot < 0) return false
        val leaseSeq = slotLeaseIds[slot]
        val baseOffset = slot * activeOutputSlotSizeBytes
        av1MetaOut.fill(0)
        av1PtsOut[0] = DecoderPluginContract.TIME_UNSET
        val res =
            ReferenceNativeDecoder.receiveAv1Frame(
                handle = av1Handle,
                dstBuffer = outputReadWrite,
                dstOffset = baseOffset,
                dstCapacity = activeOutputSlotSizeBytes,
                extraStridePad = 0,
                outMetaInts = av1MetaOut,
                outPtsLongs = av1PtsOut,
            )
        if (res == 0) {
            releaseSlotLocked(slot, generation, leaseSeq)
            return false
        }
        if (res == DAV1D_RESULT_SLOT_TOO_SMALL) {
            // 输出槽位不足以容纳新分辨率或非紧密步长帧：上报精确所需槽位字节数，保留 pendingPic 由宿主同会话热替换新池
            releaseSlotLocked(slot, generation, leaseSeq)
            drainEosTracker.onOutputPoolTooSmall()
            val newW = av1MetaOut[0].coerceAtLeast(1)
            val newH = av1MetaOut[1].coerceAtLeast(1)
            val newDepth = av1MetaOut[2].takeIf { it > 0 } ?: DEFAULT_VIDEO_BIT_DEPTH
            val requiredBytes = av1MetaOut[3].coerceAtLeast(0)
            reportDav1dVideoFormatIfChanged(
                generation = generation,
                codedWidth = newW,
                codedHeight = newH,
                cropLeft = 0,
                cropTop = 0,
                cropWidth = newW,
                cropHeight = newH,
                bitDepth = newDepth,
                colorSpace = config.colorSpace,
                colorRange = config.colorRange,
                colorTransfer = config.colorTransfer,
                requiredOutputSlotBytes = requiredBytes,
                forceEmit = true,
            )
            return false
        }
        if (res < 0) {
            releaseSlotLocked(slot, generation, leaseSeq)
            val errCode =
                if (res == DAV1D_RESULT_UNSUPPORTED_FORMAT) {
                    DecoderPluginContract.ERROR_UNSUPPORTED_FORMAT
                } else {
                    DecoderPluginContract.ERROR_DECODER_INTERNAL
                }
            runCatching { callback.onError(config.sessionToken, generation, errCode, "dav1d_receive_failed") }
            return false
        }
        emitDecodedDav1dFrameLocked(slot, baseOffset, generation, leaseSeq, inputFlags)
        return true
    }

    private fun emitDecodedDav1dFrameLocked(
        slot: Int,
        baseOffset: Int,
        generation: Long,
        leaseSeq: Long,
        inputFlags: Int,
    ) {
        val codedW = av1MetaOut[META_IDX_WIDTH]
        val codedH = av1MetaOut[META_IDX_HEIGHT]
        val bitDepth = av1MetaOut[META_IDX_BIT_DEPTH]
        val strideY = av1MetaOut[META_IDX_STRIDE_Y]
        val strideU = av1MetaOut[META_IDX_STRIDE_U]
        val strideV = av1MetaOut[META_IDX_STRIDE_V]
        val colorSpace =
            av1MetaOut[META_IDX_COLOR_SPACE].takeIf { it != DecoderPluginContract.COLOR_SPACE_UNSPECIFIED } ?: config.colorSpace
        val colorRange =
            av1MetaOut[META_IDX_COLOR_RANGE].takeIf { it != DecoderPluginContract.COLOR_RANGE_UNSPECIFIED } ?: config.colorRange
        val colorTransfer =
            av1MetaOut[META_IDX_COLOR_TRANSFER].takeIf { it != DecoderPluginContract.COLOR_TRANSFER_UNSPECIFIED } ?: config.colorTransfer
        val totalWritten = av1MetaOut[META_IDX_TOTAL_BYTES]
        val planeOffsetU = av1MetaOut[META_IDX_OFFSET_U]
        val planeOffsetV = av1MetaOut[META_IDX_OFFSET_V]
        val outPtsUs = av1PtsOut[0]
        val frameHdrStaticInfo = ReferenceNativeDecoder.getAv1HdrStaticInfo(av1Handle) ?: config.hdrStaticInfo

        reportDav1dVideoFormatIfChanged(
            generation = generation,
            codedWidth = codedW,
            codedHeight = codedH,
            cropLeft = 0,
            cropTop = 0,
            cropWidth = codedW,
            cropHeight = codedH,
            bitDepth = bitDepth,
            colorSpace = colorSpace,
            colorRange = colorRange,
            colorTransfer = colorTransfer,
            hdrStaticInfo = frameHdrStaticInfo,
        )

        val frameNumber = videoFrameSeq.incrementAndGet()
        val pixelFormat =
            if (bitDepth > DEFAULT_VIDEO_BIT_DEPTH) {
                DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE
            } else {
                DecoderPluginContract.PIXEL_FORMAT_YUV420P
            }
        val outDesc =
            OutputBufferDescriptor(
                poolId = activeOutputPoolId,
                slotIndex = slot,
                offsetBytes = baseOffset,
                lengthBytes = totalWritten,
                ptsUs = outPtsUs,
                flags = inputFlags and DecoderPluginContract.BUFFER_FLAG_DECODE_ONLY,
                generation = generation,
                leaseSeq = leaseSeq,
                width = codedW,
                height = codedH,
                bitDepth = bitDepth,
                strideY = strideY,
                strideUV = strideU,
                pixelFormat = pixelFormat,
                colorSpace = colorSpace,
                colorRange = colorRange,
                colorTransfer = colorTransfer,
                formatVersion = videoFormatVersion,
                frameSeq = frameNumber,
                planeOffsetY = 0,
                planeOffsetU = planeOffsetU,
                planeOffsetV = planeOffsetV,
                strideV = strideV,
                codedWidth = codedW,
                codedHeight = codedH,
                cropLeft = 0,
                cropTop = 0,
                cropWidth = codedW,
                cropHeight = codedH,
            )
        emittedFrames.incrementAndGet()
        runCatching { callback.onOutputReady(config.sessionToken, outDesc) }
    }

    @Suppress("LongParameterList") // 聚合视频格式变化检测所需的全部几何与色彩元数据。
    private fun reportDav1dVideoFormatIfChanged(
        generation: Long,
        codedWidth: Int,
        codedHeight: Int,
        cropLeft: Int,
        cropTop: Int,
        cropWidth: Int,
        cropHeight: Int,
        bitDepth: Int,
        colorSpace: Int,
        colorRange: Int,
        colorTransfer: Int,
        hdrStaticInfo: ByteArray? = config.hdrStaticInfo,
        requiredOutputSlotBytes: Int = 0,
        forceEmit: Boolean = false,
    ) {
        val unchanged =
            !forceEmit &&
                reportedVideoFormat &&
                reportedVideoWidth == cropWidth &&
                reportedVideoHeight == cropHeight &&
                reportedVideoBitDepth == bitDepth &&
                reportedVideoColorSpace == colorSpace &&
                reportedVideoColorRange == colorRange &&
                reportedVideoColorTransfer == colorTransfer
        if (unchanged) return
        reportedVideoFormat = true
        reportedVideoWidth = cropWidth
        reportedVideoHeight = cropHeight
        reportedVideoBitDepth = bitDepth
        reportedVideoColorSpace = colorSpace
        reportedVideoColorRange = colorRange
        reportedVideoColorTransfer = colorTransfer
        videoFormatVersion++
        val info =
            DecodedFormatInfo(
                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                width = cropWidth,
                height = cropHeight,
                bitDepth = bitDepth,
                pixelFormat =
                    if (bitDepth > DEFAULT_VIDEO_BIT_DEPTH) {
                        DecoderPluginContract.PIXEL_FORMAT_YUV420P10LE
                    } else {
                        DecoderPluginContract.PIXEL_FORMAT_YUV420P
                    },
                colorSpace = colorSpace,
                colorRange = colorRange,
                colorTransfer = colorTransfer,
                hdrStaticInfo = hdrStaticInfo,
                formatVersion = videoFormatVersion,
                codedWidth = codedWidth,
                codedHeight = codedHeight,
                cropLeft = cropLeft,
                cropTop = cropTop,
                cropWidth = cropWidth,
                cropHeight = cropHeight,
                requiredOutputSlotBytes = requiredOutputSlotBytes,
            )
        runCatching { callback.onOutputFormatChanged(config.sessionToken, generation, info) }
    }

    private fun acquireOutputSlot(generation: Long): Int =
        synchronized(slotLock) {
            val startEpoch = reconfigureEpoch.get()
            while (
                !closed.get() &&
                generation >= requestedGeneration.get() &&
                pendingReconfigureCount.get() == 0 &&
                reconfigureEpoch.get() == startEpoch
            ) {
                for (i in 0 until activeOutputSlotCount) {
                    val candidate = (slotCursor + i) % activeOutputSlotCount
                    if (!slotOccupied[candidate]) {
                        val seq = outputLeaseSeq.incrementAndGet()
                        slotOccupied[candidate] = true
                        slotLeaseIds[candidate] = seq
                        slotGenerations[candidate] = generation
                        slotCursor = (candidate + 1) % activeOutputSlotCount
                        return candidate
                    }
                }
                try {
                    (slotLock as Object).wait(SLOT_WAIT_SLICE_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return -1
                }
            }
            -1
        }

    private fun releaseSlotLocked(
        slotIndex: Int,
        generation: Long,
        leaseSeq: Long,
    ) {
        synchronized(slotLock) {
            if (slotIndex !in slotOccupied.indices) return
            if (slotOccupied[slotIndex] &&
                slotGenerations[slotIndex] == generation &&
                slotLeaseIds[slotIndex] == leaseSeq
            ) {
                slotOccupied[slotIndex] = false
                (slotLock as Object).notifyAll()
            }
        }
    }

    private fun emitEosOnce(generation: Long) {
        if (eosEmittedForGeneration.getAndSet(generation) != generation) {
            runCatching { callback.onEndOfStream(config.sessionToken, generation, emittedFrames.get()) }
        }
    }

    private fun notifyInputConsumed(
        descriptor: InputBufferDescriptor,
        statusCode: Int,
    ) {
        runCatching {
            callback.onInputConsumed(
                config.sessionToken,
                descriptor.poolId,
                descriptor.slotIndex,
                descriptor.generation,
                descriptor.leaseSeq,
                statusCode,
            )
        }
    }

    /** 声明参考插件原生解码器线程、元数据下标与回退参数常量。 */
    private companion object {
        const val CLOSE_AWAIT_TIMEOUT_MS = 1_000L
        const val SLOT_WAIT_SLICE_MS = 50L
        const val FLAC_INFO_FIELDS = 3
        const val AV1_META_FIELDS = 12
        const val AV1_DECODE_THREADS = 4
        const val DEFAULT_VIDEO_BIT_DEPTH = 8
        const val DAV1D_RESULT_SLOT_TOO_SMALL = -2
        const val DAV1D_RESULT_UNSUPPORTED_FORMAT = -3
        const val DAV1D_SEND_OK = 0
        const val DAV1D_SEND_EAGAIN = 1
        const val DAV1D_SEND_HAS_PENDING = 2
        const val META_IDX_WIDTH = 0
        const val META_IDX_HEIGHT = 1
        const val META_IDX_BIT_DEPTH = 2
        const val META_IDX_STRIDE_Y = 3
        const val META_IDX_STRIDE_U = 4
        const val META_IDX_STRIDE_V = 5
        const val META_IDX_COLOR_SPACE = 6
        const val META_IDX_COLOR_RANGE = 7
        const val META_IDX_COLOR_TRANSFER = 8
        const val META_IDX_TOTAL_BYTES = 9
        const val META_IDX_OFFSET_U = 10
        const val META_IDX_OFFSET_V = 11
        const val MAX_DAV1D_SEND_RETRIES = 16
        const val MAX_DAV1D_DRAIN_FRAMES = 64
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val DEFAULT_CHANNELS = 2
    }
}

/**
 * 追踪参考插件视频流尾排空遇到输出槽不足（待宿主扩容输出池）时的挂起 EOS 状态，
 * 确保残留缓冲帧在新输出池吐出后再发出 `onEndOfStream`，并在 `Flush` 时清除陈旧代次挂起标记。
 */
internal class DeferredDrainEosTracker {
    /** 当前是否正在等待宿主回调 `onReconfigureOutputPool` 扩容输出共享池。 */
    var awaitingOutputReconfigure: Boolean = false
        private set

    private var pendingEosGeneration: Long? = null

    /** 记录输出槽不足事件，标记后续排空与 EOS 需等待新输出池就绪。 */
    fun onOutputPoolTooSmall() {
        awaitingOutputReconfigure = true
    }

    /** 记录宿主已完成输出池扩容并进入新池排空阶段。 */
    fun onOutputPoolReconfigured() {
        awaitingOutputReconfigure = false
    }

    /**
     * 在执行完一轮流尾排空尝试后决定立即发出 EOS 还是挂起等待输出池扩容与待送队列排空。
     *
     * @param generation 触发流尾排空的会话代次。
     * @param isBlocked 当前是否仍被输出池扩容、原生待送包或待送队列阻断。
     * @return 可立即发出 EOS 时返回目标代次；需挂起等待时返回空。
     */
    fun onDrainAttemptCompleted(
        generation: Long,
        isBlocked: Boolean,
    ): Long? {
        if (isBlocked) {
            val prev = pendingEosGeneration
            pendingEosGeneration = if (prev == null || generation > prev) generation else prev
            return null
        }
        pendingEosGeneration = null
        return generation
    }

    /**
     * 在输出池扩容并排空残留帧后检查是否存在可补发的有效挂起 EOS 代次。
     *
     * @param minValidGeneration 当前会话有效代次下限（防止补发已被 Flush 淘汰的旧代 EOS）。
     * @param stillBlocked 排空后是否仍存在待扩容或未消化队列。
     * @return 满足补发条件时消费并返回挂起代次；否则返回空。
     */
    fun consumeReadyDeferredEos(
        minValidGeneration: Long,
        stillBlocked: Boolean,
    ): Long? {
        if (stillBlocked) return null
        val pending = pendingEosGeneration ?: return null
        pendingEosGeneration = null
        return pending.takeIf { it >= minValidGeneration }
    }

    /** 在 `Flush` 或关闭会话时重置扩容等待标记与挂起 EOS 状态。 */
    fun reset() {
        awaitingOutputReconfigure = false
        pendingEosGeneration = null
    }
}
