package com.unscientificjszhai.justplayer.player.plugin

import android.os.Handler
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.video.VideoRendererEventListener
import com.unscientificjszhai.justplayer.player.ffmpeg.SoftwareFrameRenderResult
import com.unscientificjszhai.justplayer.plugin.protocol.DecoderPluginContract
import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * 描述 [PluginVideoRenderer] 向播放器引擎上报的当前活跃 8 位视频插件状态快照。
 *
 * @property component 当前活跃的视频插件服务组件标识；无活跃插件会话时为空。
 * @property decoderName 经安全净化后的插件视频解码器展示名称（`Plugin (<name>)`）。
 * @property pluginVersion 插件版本号文本，用于媒体信息展示。
 * @property pixelFormatLabel 当前输出像素格式可读标签（如 `YUV420P (8-bit)`）。
 * @property colorInfoLabel 当前输出色彩矩阵与范围可读标签（如 `BT.709 · Limited`）。
 * @property outputReady 是否已产出并真实上屏首帧有效视频画面；为假表示处于等待首帧的“准备中”状态。
 */
internal data class PluginVideoActiveState(
    val component: PluginComponentId?,
    val decoderName: String? = null,
    val pluginVersion: String? = null,
    val pixelFormatLabel: String? = null,
    val colorInfoLabel: String? = null,
    val outputReady: Boolean = false,
)

/**
 * 记录单次视频插件播放会话的输入包数、输出帧数、呈现帧数、丢弃帧数与 GL 上传耗时样本（供 `P4-03` / `P4-06` 诊断）。
 *
 * @property inputPackets 累计送入插件的视频压缩包数。
 * @property outputFrames 累计通过 64 位校验的插件输出视频帧数。
 * @property renderedFrames 累计经 OpenGL ES 2 成功呈现上屏的帧数。
 * @property droppedFrames 累计因播放时钟滞后而主动丢弃并归还槽位的帧数。
 * @property reconfigureCount 运行期分辨率或格式重配次数。
 * @property rejectedDescriptors 被 64 位校验器在上传前拦截拒绝的非法描述符数量。
 */
internal data class PluginVideoSessionMetrics(
    val inputPackets: Long = 0L,
    val outputFrames: Long = 0L,
    val renderedFrames: Long = 0L,
    val droppedFrames: Long = 0L,
    val reconfigureCount: Int = 0,
    val rejectedDescriptors: Long = 0L,
)

/**
 * 面向 [PluginVideoRenderer] 的隔离视频解码会话句柄抽象，便于生产会话与 JVM 单元测试统一替换。
 */
internal interface PluginVideoSessionHandle : Closeable {
    /** 当前会话所属插件组件标识。 */
    val component: PluginComponentId

    /** 当前会话对应插件版本号。 */
    val pluginVersionCode: Long

    /** 本会话随机唯一令牌（用于故障去重与帧归属校验）。 */
    val sessionId: String

    /** 面向媒体信息展示的净化后插件视频解码器名称。 */
    val decoderDisplayName: String

    /** 输出共享内存池标识。 */
    val outputPoolId: Int

    /** 输出共享内存池总槽位数。 */
    val outputSlotCount: Int

    /** 输出共享内存池单槽字节容量。 */
    val outputSlotSizeBytes: Int

    /** 输出共享内存池总字节容量。 */
    val outputPoolCapacityBytes: Int

    /** 当前会话活跃的 Seek/Flush 代次。 */
    val activeGeneration: Long

    /** 会话首次进入关闭态时原子锁定的终止快照；活跃未关闭时为空。 */
    val terminationInfo: PluginSessionTermination?
        get() = null

    /**
     * 提交一帧已经过宿主封包规范化的视频压缩包。
     *
     * @param packetBytes 规范化后的压缩包字节。
     * @param ptsUs 原始微秒呈现时间戳。
     * @param flags 样本标志位（关键帧、仅解码等）。
     * @return [PluginSubmitOutcome] 提交结果。
     */
    fun submitPacket(
        packetBytes: ByteArray,
        ptsUs: Long,
        flags: Int,
    ): PluginSubmitOutcome

    /**
     * 从串行事件队列拉取下一条插件事件。
     *
     * @param timeoutMs 最大等待毫秒数（非阻塞传 `0L`）。
     * @return 就绪事件或空。
     */
    fun pollEvent(timeoutMs: Long): PluginSessionEvent?

    /**
     * 按宿主 64 位边界校验后的绝对偏移与长度获取输出共享池零拷贝只读切片视图。
     *
     * @param slotIndex 输出槽位索引。
     * @param absOffsetInPool 相对输出池起点的绝对字节偏移。
     * @param lengthBytes 切片字节长度。
     * @return 只读 [ByteBuffer] 切片；池失效或越界返回空。
     */
    fun sliceOutputRegionReadOnly(
        slotIndex: Int,
        absOffsetInPool: Int,
        lengthBytes: Int,
    ): ByteBuffer?

    /**
     * 在受借用引用计数保护的输出共享池临界区内执行 [block]（如 OpenGL 纹理上传），
     * 防止远端断连或热替换在本地读映射期间提前解除 `SharedMemory` 映射。
     *
     * @param block 需在共享内存钉住期间同步执行的回调。
     * @return [block] 返回值；缓冲池已关闭或退役时返回空。
     */
    fun <T> withOutputPoolPinned(block: () -> T): T? = block()

    /**
     * 严格归还一次输出槽位五元组租约。
     *
     * @param lease 待归还租约。
     * @return 精确匹配并成功归还返回真。
     */
    fun releaseOutputLease(lease: BufferSlotLease): Boolean

    /**
     * 触发异步 Flush 并推进会话代次。
     *
     * @return 新代次编号；已关闭返回 `-1L`。
     */
    fun flush(): Long

    /**
     * 请求插件排空全部延迟尾帧（如 B 帧/altref）并等待单次 EOS。
     *
     * @return 进入排空态的代次编号；失败返回 `-1L`。
     */
    fun drain(): Long

    /**
     * 同步当前宿主是否处于暂停状态（暂停期间暂停无进展超时计时）。
     *
     * @param paused 为真表示暂停。
     */
    fun setPaused(paused: Boolean)

    /**
     * 检查当前会话是否发生远端无进展超时或处于终态。
     *
     * @return [PluginProgressDiagnosis] 诊断状态。
     */
    fun diagnoseProgress(): PluginProgressDiagnosis

    /**
     * 返回本会话累计拦截的远端非法输出描述符次数。
     *
     * @return 非法描述符计数。
     */
    fun invalidDescriptorCount(): Long

    /**
     * 在当前会话内热替换更大的输出共享内存池（保留原生解码器状态与触发扩容的暂存关键帧）。
     *
     * @param width 新视频编码宽度像素。
     * @param height 新视频编码高度像素。
     * @param requiredSlotBytes 插件上报的最小单槽字节数（含非紧密步长）。
     * @return 同会话热替换成功返回真；插件不支持或预算不足返回假。
     */
    fun reconfigureOutputPool(
        width: Int,
        height: Int,
        requiredSlotBytes: Int = 0,
    ): Boolean = false
}

/**
 * 描述打开单个候选 8 位视频插件解码会话的结果。
 */
internal sealed interface PluginVideoOpenResult {
    /**
     * 会话创建成功并已就绪。
     *
     * @property handle 活跃的视频会话句柄。
     */
    data class Opened(
        val handle: PluginVideoSessionHandle,
    ) : PluginVideoOpenResult

    /**
     * 会话创建失败，携带故障语义分类与脱敏说明。
     *
     * @property category 故障分类（格式不支持、并发满/预算不足良性降级或崩溃超时）。
     * @property reason 宿主受控脱敏原因。
     * @property sessionId 本次尝试对应的会话标识（用于与连接管理器绑定故障去重及信任纪元归属校验），未生成时为空。
     * @property pluginVersionCode 绑定前实时核验到的插件版本号（避免选路与绑定间同签名升级导致回传旧候选版本），未核验时为空。
     */
    data class Failed(
        val category: PluginFailureCategory,
        val reason: String,
        val sessionId: String? = null,
        val pluginVersionCode: Long? = null,
    ) : PluginVideoOpenResult
}

/**
 * 负责为指定 [VideoPluginCandidate] 建立隔离连接、分配 8 位视频双向共享池并打开视频解码会话的工厂接口。
 */
internal fun interface PluginVideoSessionOpener {
    /**
     * 打开候选 8 位视频插件解码会话。
     *
     * @param candidate 经 [DecoderRouter] 选出的候选视频插件。
     * @param format Media3 视频轨道格式。
     * @param targetWidth 输出共享池目标帧宽度像素（重配时可覆盖原始尺寸）。
     * @param targetHeight 输出共享池目标帧高度像素（重配时可覆盖原始尺寸）。
     * @return [PluginVideoOpenResult] 打开结果。
     */
    fun open(
        candidate: VideoPluginCandidate,
        format: Format,
        targetWidth: Int,
        targetHeight: Int,
    ): PluginVideoOpenResult
}

/**
 * 生产环境的 [PluginVideoSessionOpener] 默认实现，组合 [PluginConnectionManager]、
 * [PluginMemoryBudgetGuard]、[PluginSharedBufferPool] 与 [PluginDecoderSessionClient]。
 *
 * @param connectionManager 宿主隔离插件连接管理器。
 * @param budgetGuard 宿主全局插件共享内存预算守卫。
 */
@OptIn(UnstableApi::class)
internal class DefaultPluginVideoSessionOpener(
    private val connectionManager: PluginConnectionManager,
    private val budgetGuard: PluginMemoryBudgetGuard,
) : PluginVideoSessionOpener {
    @Suppress("ReturnCount", "LongMethod") // 按连接建立、并发配额、视频缓冲池分配与会话打开分阶段早返回并释放中间资源。
    override fun open(
        candidate: VideoPluginCandidate,
        format: Format,
        targetWidth: Int,
        targetHeight: Int,
    ): PluginVideoOpenResult {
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
                    return PluginVideoOpenResult.Failed(
                        category = mapBindFailureCategory(connectOutcome.reason),
                        reason = connectOutcome.detail,
                        sessionId = sessionToken,
                        pluginVersionCode = connectOutcome.verifiedVersionCode,
                    )
            }
        val actualVersionCode = connection.capabilitiesSnapshot.versionCode

        val negotiatedMaxInput =
            minOf(
                candidate.snapshot.effectiveMaxInputBytes,
                candidate.codec.maxInputBytes,
                DecoderPluginContract.MAX_VIDEO_INPUT_PACKET_BYTES,
            ).coerceAtLeast(DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES)
        val requestedInputSlotBytes =
            maxOf(
                DecoderPluginContract.DEFAULT_VIDEO_INPUT_SLOT_BYTES,
                format.maxInputSize.takeIf { it != Format.NO_VALUE && it > 0 } ?: 0,
            ).coerceAtMost(negotiatedMaxInput)
        val safeW = targetWidth.coerceAtLeast(MIN_VIDEO_DIMENSION)
        val safeH = targetHeight.coerceAtLeast(MIN_VIDEO_DIMENSION)
        val sessionBitDepth = if (candidate.bitDepth >= VIDEO_BIT_DEPTH_10) VIDEO_BIT_DEPTH_10 else VIDEO_BIT_DEPTH_8
        val pool =
            PluginSharedBufferPool.allocateVideoDefault(
                sessionToken = sessionToken,
                width = safeW,
                height = safeH,
                bitDepth = sessionBitDepth,
                budgetGuard = budgetGuard,
                inputSlotBytes = requestedInputSlotBytes,
            )
        if (pool == null) {
            connection.close()
            return PluginVideoOpenResult.Failed(
                category = PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL,
                reason = "共享视频缓冲池超出宿主全局内存预算",
                sessionId = sessionToken,
                pluginVersionCode = actualVersionCode,
            )
        }

        val colorInfo = format.colorInfo
        val client =
            PluginDecoderSessionClient.open(
                plugin = connection.plugin,
                mediaType = DecoderPluginContract.MEDIA_TYPE_VIDEO,
                mimeType = candidate.codec.mimeType,
                packetFormat = candidate.normalizationPlan.targetPacketFormat,
                pool = pool,
                maxInputPacketBytes = requestedInputSlotBytes,
                initDataSegments = candidate.normalizationPlan.normalizedInitData,
                width = safeW,
                height = safeH,
                bitDepth = sessionBitDepth,
                colorSpace = mapMedia3ColorSpace(colorInfo?.colorSpace ?: Format.NO_VALUE),
                colorRange = mapMedia3ColorRange(colorInfo?.colorRange ?: Format.NO_VALUE),
                colorTransfer = mapMedia3ColorTransfer(colorInfo?.colorTransfer ?: Format.NO_VALUE),
                hdrStaticInfo = colorInfo?.hdrStaticInfo,
                codecsString = format.codecs.orEmpty(),
                onCloseHook = { connection.close() },
            )
        if (client == null) {
            connection.close()
            return PluginVideoOpenResult.Failed(
                category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                reason = "插件拒绝创建视频解码会话",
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
            return PluginVideoOpenResult.Failed(
                category = PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL,
                reason = "插件连接在打开期间已失效",
                sessionId = sessionToken,
                pluginVersionCode = actualVersionCode,
            )
        }
        return PluginVideoOpenResult.Opened(
            ClientBackedVideoSessionHandle(
                component = component,
                pluginVersionCode = actualVersionCode,
                sessionId = sessionToken,
                decoderDisplayName =
                    formatPluginVideoDecoderName(
                        codecDisplayName = candidate.codec.codecDisplayName,
                        fallbackPackageName = component.packageName,
                    ),
                bitDepth = sessionBitDepth,
                client = client,
            ),
        )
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

    /** 提供净化后的插件视频解码器展示名称与 Media3 色彩枚举映射辅助方法。 */
    internal companion object {
        private const val MIN_VIDEO_DIMENSION = 16
        private const val VIDEO_BIT_DEPTH_8 = 8
        private const val VIDEO_BIT_DEPTH_10 = 10

        /**
         * 构造经安全净化后的插件视频解码器展示名称 `Plugin (<sanitizedName>)`。
         *
         * @param codecDisplayName 插件能力快照中声明的解码器名称。
         * @param fallbackPackageName 净化后为空时的安全兜底包名。
         * @return 规范化且防冒充的展示名称。
         */
        internal fun formatPluginVideoDecoderName(
            codecDisplayName: String,
            fallbackPackageName: String = "plugin",
        ): String {
            val safeName = PluginLabelSanitizer.sanitizeDisplayName(codecDisplayName, fallbackPackageName)
            return "Plugin ($safeName)"
        }

        private fun mapMedia3ColorSpace(colorSpace: Int): Int =
            when (colorSpace) {
                C.COLOR_SPACE_BT601 -> DecoderPluginContract.COLOR_SPACE_BT601
                C.COLOR_SPACE_BT709 -> DecoderPluginContract.COLOR_SPACE_BT709
                C.COLOR_SPACE_BT2020 -> DecoderPluginContract.COLOR_SPACE_BT2020
                else -> DecoderPluginContract.COLOR_SPACE_UNSPECIFIED
            }

        private fun mapMedia3ColorRange(colorRange: Int): Int =
            when (colorRange) {
                C.COLOR_RANGE_LIMITED -> DecoderPluginContract.COLOR_RANGE_LIMITED
                C.COLOR_RANGE_FULL -> DecoderPluginContract.COLOR_RANGE_FULL
                else -> DecoderPluginContract.COLOR_RANGE_UNSPECIFIED
            }

        private fun mapMedia3ColorTransfer(colorTransfer: Int): Int =
            when (colorTransfer) {
                C.COLOR_TRANSFER_SDR -> DecoderPluginContract.COLOR_TRANSFER_SDR
                C.COLOR_TRANSFER_ST2084 -> DecoderPluginContract.COLOR_TRANSFER_ST2084
                C.COLOR_TRANSFER_HLG -> DecoderPluginContract.COLOR_TRANSFER_HLG
                else -> DecoderPluginContract.COLOR_TRANSFER_UNSPECIFIED
            }
    }
}

/**
 * 将 [PluginDecoderSessionClient] 适配为 [PluginVideoSessionHandle] 的生产实现。
 *
 * @property component 目标插件组件标识。
 * @property pluginVersionCode 插件版本号。
 * @property sessionId 唯一会话令牌。
 * @property decoderDisplayName 净化后的展示名称。
 * @param client 底层异步会话客户端。
 */
private class ClientBackedVideoSessionHandle(
    override val component: PluginComponentId,
    override val pluginVersionCode: Long,
    override val sessionId: String,
    override val decoderDisplayName: String,
    private val bitDepth: Int,
    private val client: PluginDecoderSessionClient,
) : PluginVideoSessionHandle {
    override val outputPoolId: Int
        get() = client.pool.outputTracker.poolId

    override val outputSlotCount: Int
        get() = client.pool.outputTracker.slotCount

    override val outputSlotSizeBytes: Int
        get() = client.pool.outputTracker.slotSizeBytes

    override val outputPoolCapacityBytes: Int
        get() = client.pool.outputTracker.totalCapacityBytes.toInt()

    override val activeGeneration: Long
        get() = client.stateMachine.activeGeneration

    override val terminationInfo: PluginSessionTermination?
        get() = client.stateMachine.terminationInfo

    override fun submitPacket(
        packetBytes: ByteArray,
        ptsUs: Long,
        flags: Int,
    ): PluginSubmitOutcome = client.submitInputPacket(packetBytes, ptsUs, flags)

    override fun pollEvent(timeoutMs: Long): PluginSessionEvent? = client.pollEvent(timeoutMs)

    override fun sliceOutputRegionReadOnly(
        slotIndex: Int,
        absOffsetInPool: Int,
        lengthBytes: Int,
    ): ByteBuffer? = client.pool.sliceOutputRegionReadOnly(slotIndex, absOffsetInPool, lengthBytes)

    override fun <T> withOutputPoolPinned(block: () -> T): T? =
        client.pool.withPinnedOutputSlices { block() }

    override fun releaseOutputLease(lease: BufferSlotLease): Boolean = client.releaseOutput(lease)

    override fun flush(): Long = client.flush()

    override fun drain(): Long = client.drain()

    override fun setPaused(paused: Boolean) = client.stateMachine.setPaused(paused)

    override fun diagnoseProgress(): PluginProgressDiagnosis = client.stateMachine.diagnoseProgress()

    override fun invalidDescriptorCount(): Long = client.stateMachine.invalidDescriptorsRejected

    override fun reconfigureOutputPool(
        width: Int,
        height: Int,
        requiredSlotBytes: Int,
    ): Boolean = client.reconfigureOutputPool(width, height, bitDepth, requiredSlotBytes)

    override fun close() = client.close()
}

/**
 * 暂存首帧前用于一级故障热切重放的单个视频压缩包（保留解码顺序、原始微秒 PTS 与关键帧/仅解码标志）。
 *
 * @property bytes 已经过宿主封包规范化前的原始样本字节（切换不同封包形态的插件时按目标插件重新规范化）。
 * @property ptsUs 原始微秒呈现时间戳。
 * @property flags 样本标志位（关键帧、仅解码等）。
 */
private class BufferedVideoReplayPacket(
    val bytes: ByteArray,
    val ptsUs: Long,
    val flags: Int,
)

/**
 * 面向第三方隔离 8 位视频解码插件的唯一 Media3 视频渲染器（阶段 4 工作包 4.1–4.3）。
 *
 * 严格约束：
 * - 整个 `HybridRenderersFactory` 仅添加唯一一个本渲染器实例，不随已安装插件数膨胀；
 * - `supportsFormat` 纯内存零 IPC 判定，仅放行 8 位非加密视频且遵循统一 [DecoderRouter] 选路顺序；
 * - 严禁为追赶进度在输入端丢弃参考压缩包，仅在呈现端按播放时钟丢弃滞后呈现帧并严格归还一次槽位；
 * - 所有输出帧上传 GL 前强制经过 [PluginVideoFrameValidator] 64 位无溢出平面与裁剪校验，越界/重叠立即隔离；
 * - 支持首帧前同轨多插件无缝一级热切，以及运行期故障/候选耗尽后的二级上报恢复；
 * - 暂停、网络缺包或 Surface 暂不可用（`NOT_READY`）绝不计为崩溃。
 *
 * @param eventHandler 派发 Media3 视频事件的处理器。
 * @param eventListener 接收初始化、尺寸变化与真实首帧事件的监听器。
 * @param router 统一音视频解码路由器。
 * @param sessionOpener 隔离视频插件会话打开器。
 * @param frameSink 承接已校验插件视频帧的通用软件帧槽（对接 `GlVideoSurfaceManager`）。
 * @param audioDelayOffsetUsProvider 提供音画同步偏移量（微秒）的回调。
 * @param hardwareSupportsVideoFormat 判定真实芯片硬件解码器是否支持该轨道的回调。
 * @param ffmpegSupportsVideoFormat 判定内置 FFmpeg 软解库是否支持该轨道的回调。
 * @param fallbackSystemSupportsVideoFormat 判定系统视频软解兜底是否支持该轨道的回调。
 * @param dropLateFramesEnabled 是否允许在呈现端按播放时钟丢弃滞后帧（默认真；`P4-03` 帧数比对测试可设为假）。
 * @param onBackendFailed 单个视频插件后端失败或被隔离时的回调。
 * @param onPluginActiveStateChanged 活跃视频插件组件、版本、色彩与首帧状态变化回调。
 * @param onMetricsUpdated 会话帧统计更新回调（供诊断与性能测量使用）。
 */
@OptIn(UnstableApi::class)
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass") // 单一渲染器聚合视频零 IPC 路由、64 位校验、时钟呈现、重配与两级恢复。
internal class PluginVideoRenderer(
    private val eventHandler: Handler?,
    private val eventListener: VideoRendererEventListener?,
    private val router: DecoderRouter,
    private val sessionOpener: PluginVideoSessionOpener,
    private val frameSink: SoftwareVideoFrameSink,
    private val audioDelayOffsetUsProvider: () -> Long = { 0L },
    private val hardwareSupportsVideoFormat: (Format) -> Boolean = { false },
    private val ffmpegSupportsVideoFormat: (Format) -> Boolean = { false },
    private val fallbackSystemSupportsVideoFormat: (Format) -> Boolean = { false },
    private val dropLateFramesEnabled: Boolean = true,
    private val onBackendFailed: (
        trackId: String,
        component: PluginComponentId,
        versionCode: Long,
        sessionId: String,
        category: PluginFailureCategory,
        reason: String,
    ) -> Unit = { _, _, _, _, _, _ -> },
    private val onPluginActiveStateChanged: (PluginVideoActiveState) -> Unit = {},
    private val onMetricsUpdated: (PluginVideoSessionMetrics) -> Unit = {},
) : BaseRenderer(C.TRACK_TYPE_VIDEO) {
    private val inputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)
    private val counters = DecoderCounters()

    private var inputFormat: Format? = null
    private var outputSurface: Surface? = null
    private var candidateQueue: List<VideoPluginCandidate> = emptyList()
    private var candidateIndex = 0
    private var activeCandidate: VideoPluginCandidate? = null
    private var activeSession: PluginVideoSessionHandle? = null

    private var pendingInputPacket: BufferedVideoReplayPacket? = null
    private var pendingFrame: ValidatedPluginVideoFrame? = null
    private val preOutputReplayPackets = ArrayDeque<BufferedVideoReplayPacket>()
    private val pendingReplayPackets = ArrayDeque<BufferedVideoReplayPacket>()
    private var pendingReplayDrainOnComplete = false
    private var preOutputReplayBytes = 0L

    private var hasProducedValidOutput = false
    private var streamFirstFrameRendered = false
    private var renderedFirstFrameOnCurrentSurface = false
    private var firstFrameGenerationReported = -1L
    private var inputStreamEnded = false
    private var outputStreamEnded = false
    private var waitingForFlushConfirmation = false
    private var expectedFlushGeneration = -1L
    private var lastResetPositionUs = C.TIME_UNSET
    private var lastAcceptedFrameSeq = 0L
    private var minAcceptedFormatVersion = 0
    private var reportedWidth = 0
    private var reportedHeight = 0
    private var reportedPixelRatio = 1f
    private var lastPixelFormatLabel: String? = null
    private var lastColorInfoLabel: String? = null
    private var lastHdrStaticInfo: ByteArray? = null
    private var suspendedForFrameStep = false
    private var suspendedCandidate: VideoPluginCandidate? = null

    private var metrics = PluginVideoSessionMetrics()

    /**
     * 返回当前渲染器记录的帧计数与重配统计快照。
     *
     * @return 不可变 [PluginVideoSessionMetrics] 指标快照。
     */
    fun currentMetrics(): PluginVideoSessionMetrics = metrics

    override fun getName(): String = RENDERER_NAME

    override fun supportsFormat(format: Format): Int {
        if (!MimeTypes.isVideo(format.sampleMimeType)) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_DRM)
        }
        val candidates = router.resolveVideoPluginCandidates(format)
        if (candidates.isEmpty()) {
            return RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        }
        val shouldYield =
            router.shouldVideoRendererYield(
                selfBackend = DecoderBackendId.Plugin(candidates.first().record.trustKey.component),
                format = format,
                hardwareSupported = hardwareSupportsVideoFormat(format),
                ffmpegSupported = ffmpegSupportsVideoFormat(format),
                fallbackSystemSupported = fallbackSystemSupportsVideoFormat(format),
            )
        return if (shouldYield) {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)
        } else {
            RendererCapabilities.create(C.FORMAT_HANDLED)
        }
    }

    override fun handleMessage(
        messageType: Int,
        message: Any?,
    ) {
        when (messageType) {
            MSG_SET_VIDEO_OUTPUT -> {
                val nextSurface = message as? Surface
                if (outputSurface !== nextSurface) {
                    outputSurface = nextSurface
                    // 中途切换 Surface 仅重置新表面的首帧通知标记，保持 streamFirstFrameRendered 不受影响以维持播放时钟约束
                    renderedFirstFrameOnCurrentSurface = false
                }
            }

            MSG_SUSPEND_FOR_FRAME_STEP -> {
                if (!suspendedForFrameStep) {
                    suspendedForFrameStep = true
                    suspendedCandidate = activeCandidate
                    releaseActiveSession()
                }
                (message as? java.util.concurrent.CountDownLatch)?.countDown()
            }

            MSG_RESUME_FROM_FRAME_STEP -> {
                if (suspendedForFrameStep) {
                    suspendedForFrameStep = false
                    val restored = suspendedCandidate.also { suspendedCandidate = null }
                    if (restored != null) {
                        val rest = candidateQueue.filterNot { it.record.trustKey.component == restored.record.trustKey.component }
                        candidateQueue = listOf(restored) + rest
                    }
                    candidateIndex = 0
                    streamFirstFrameRendered = false
                    renderedFirstFrameOnCurrentSurface = false
                    firstFrameGenerationReported = -1L
                }
                (message as? java.util.concurrent.CountDownLatch)?.countDown()
            }

            else -> super.handleMessage(messageType, message)
        }
    }

    override fun onEnabled(
        joining: Boolean,
        mayRenderStartOfStream: Boolean,
    ) {
        streamFirstFrameRendered = false
        renderedFirstFrameOnCurrentSurface = false
        firstFrameGenerationReported = -1L
        eventHandler?.post { eventListener?.onVideoEnabled(counters) }
    }

    override fun onStreamChanged(
        formats: Array<Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId,
    ) {
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
        val nextFormat = formats.firstOrNull() ?: return
        if (nextFormat != inputFormat) {
            onInputFormatChanged(nextFormat)
        } else {
            // 同格式跨周期（如 REPEAT_MODE_ONE 单曲循环）：复位流尾与首帧标记，并对现有会话发起 Flush 推进代次
            inputStreamEnded = false
            outputStreamEnded = false
            streamFirstFrameRendered = false
            renderedFirstFrameOnCurrentSurface = false
            firstFrameGenerationReported = -1L
            pendingInputPacket = null
            lastAcceptedFrameSeq = 0L
            releasePendingFrameOnce()
            val session = activeSession
            if (session != null) {
                val newGen = session.flush()
                if (newGen > 0L) {
                    waitingForFlushConfirmation = true
                    expectedFlushGeneration = newGen
                }
            }
        }
    }

    override fun onPositionReset(
        positionUs: Long,
        joining: Boolean,
        sampleStreamIsResetToKeyFrame: Boolean,
    ) {
        inputStreamEnded = false
        outputStreamEnded = false
        lastResetPositionUs = positionUs
        streamFirstFrameRendered = false
        renderedFirstFrameOnCurrentSurface = false
        pendingInputPacket = null
        clearReplayBuffer()
        releasePendingFrameOnce()
        val session = activeSession
        if (session != null) {
            val newGen = session.flush()
            if (newGen > 0L) {
                waitingForFlushConfirmation = true
                expectedFlushGeneration = newGen
                lastAcceptedFrameSeq = 0L
            }
        }
    }

    override fun onStarted() {
        activeSession?.setPaused(false)
    }

    override fun onStopped() {
        activeSession?.setPaused(true)
    }

    override fun onDisabled() {
        inputFormat = null
        releaseActiveSession()
        clearReplayBuffer()
        eventHandler?.post { eventListener?.onVideoDisabled(counters) }
    }

    override fun onReset() {
        suspendedForFrameStep = false
        suspendedCandidate = null
        lastHdrStaticInfo = null
        releaseActiveSession()
        clearReplayBuffer()
        inputFormat = null
        candidateQueue = emptyList()
        candidateIndex = 0
        hasProducedValidOutput = false
        streamFirstFrameRendered = false
        renderedFirstFrameOnCurrentSurface = false
        firstFrameGenerationReported = -1L
        inputStreamEnded = false
        outputStreamEnded = false
        waitingForFlushConfirmation = false
        expectedFlushGeneration = -1L
        lastResetPositionUs = C.TIME_UNSET
        lastAcceptedFrameSeq = 0L
        minAcceptedFormatVersion = 0
        metrics = PluginVideoSessionMetrics()
    }

    override fun isReady(): Boolean =
        streamFirstFrameRendered ||
            pendingFrame != null ||
            (activeSession != null && isSourceReady)

    override fun isEnded(): Boolean = outputStreamEnded

    override fun render(
        positionUs: Long,
        elapsedRealtimeUs: Long,
    ) {
        if (outputStreamEnded || suspendedForFrameStep) return
        if (inputFormat == null && !readInitialInputFormat()) return
        ensureActiveSessionOrFailover()
        if (activeSession == null) return

        val effectivePositionUs = positionUs + audioDelayOffsetUsProvider()
        var steps = 0
        while (steps++ < MAX_STEPS_PER_RENDER_LOOP && !outputStreamEnded && activeSession != null) {
            val progressedOut = drainAndPresentOnce(effectivePositionUs)
            if (activeSession == null) return
            checkSessionHealthAndStall()
            if (activeSession == null) return
            val progressedIn = feedInputOnce()
            if (!progressedOut && !progressedIn) break
        }
        counters.ensureUpdated()
    }

    private fun readInitialInputFormat(): Boolean {
        val holder = formatHolder
        holder.clear()
        val result = readSource(holder, inputBuffer, SampleStream.FLAG_REQUIRE_FORMAT)
        if (result == C.RESULT_FORMAT_READ) {
            onInputFormatChanged(checkNotNull(holder.format))
            return true
        }
        if (result == C.RESULT_BUFFER_READ && inputBuffer.isEndOfStream) {
            inputStreamEnded = true
            outputStreamEnded = true
        }
        return false
    }

    private fun onInputFormatChanged(newFormat: Format) {
        releaseActiveSession()
        inputFormat = newFormat
        candidateQueue = router.resolveVideoPluginCandidates(newFormat)
        candidateIndex = 0
        hasProducedValidOutput = false
        streamFirstFrameRendered = false
        renderedFirstFrameOnCurrentSurface = false
        firstFrameGenerationReported = -1L
        inputStreamEnded = false
        outputStreamEnded = false
        lastAcceptedFrameSeq = 0L
        minAcceptedFormatVersion = 0
        reportedWidth = 0
        reportedHeight = 0
        reportedPixelRatio = 1f
        lastPixelFormatLabel = null
        lastColorInfoLabel = null
        clearReplayBuffer()
        eventHandler?.post { eventListener?.onVideoInputFormatChanged(newFormat, null) }
    }

    private fun ensureActiveSessionOrFailover() {
        if (activeSession != null) return
        val format = inputFormat ?: return
        while (candidateIndex < candidateQueue.size) {
            val candidate = candidateQueue[candidateIndex++]
            val opened = openCandidateSession(candidate, format, candidate.targetWidth, candidate.targetHeight)
            if (opened) {
                replayBufferedPacketsToActiveSession()
                return
            }
        }
        throw createRendererException(
            IllegalStateException("同轨全部候选 8 位视频插件打开失败"),
            format,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        )
    }

    private fun openCandidateSession(
        candidate: VideoPluginCandidate,
        format: Format,
        targetWidth: Int,
        targetHeight: Int,
    ): Boolean {
        val startedMs = clock.elapsedRealtime()
        val openResult =
            sessionOpener.open(
                candidate = candidate,
                format = format,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
            )
        return when (openResult) {
            is PluginVideoOpenResult.Opened -> {
                val handle = openResult.handle
                activeCandidate = candidate
                activeSession = handle
                waitingForFlushConfirmation = false
                expectedFlushGeneration = -1L
                lastAcceptedFrameSeq = 0L
                handle.setPaused(state != STATE_STARTED)
                val initDurationMs = (clock.elapsedRealtime() - startedMs).coerceAtLeast(0L)
                onPluginActiveStateChanged(
                    PluginVideoActiveState(
                        component = handle.component,
                        decoderName = handle.decoderDisplayName,
                        pluginVersion = handle.pluginVersionCode.takeIf { it > 0L }?.toString(),
                        pixelFormatLabel = lastPixelFormatLabel ?: "YUV420P (8-bit)",
                        colorInfoLabel = lastColorInfoLabel,
                        outputReady = false,
                    ),
                )
                eventHandler?.post {
                    eventListener?.onVideoDecoderInitialized(
                        handle.decoderDisplayName,
                        clock.elapsedRealtime(),
                        initDurationMs,
                    )
                }
                true
            }

            is PluginVideoOpenResult.Failed -> {
                onBackendFailed(
                    DecoderRouter.canonicalTrackId(format),
                    candidate.record.trustKey.component,
                    openResult.pluginVersionCode ?: candidate.snapshot.versionCode,
                    openResult.sessionId ?: "open_${candidate.record.trustKey.component.flattenedKey}_${System.nanoTime()}",
                    openResult.category,
                    openResult.reason,
                )
                false
            }
        }
    }

    private fun replayBufferedPacketsToActiveSession() {
        pendingReplayPackets.clear()
        pendingReplayPackets.addAll(preOutputReplayPackets)
        pendingReplayDrainOnComplete = inputStreamEnded
        drainPendingReplayPacketsOnce()
    }

    @Suppress("ReturnCount") // 逐包推进视频首帧前热切重放队列：TRY_AGAIN_LATER 保留关键帧游标，超限或失败明确回退。
    private fun drainPendingReplayPacketsOnce(): Boolean {
        val session = activeSession ?: return false
        val candidate = activeCandidate ?: return false
        var submittedAny = false
        while (pendingReplayPackets.isNotEmpty()) {
            val pkt = pendingReplayPackets.first()
            val isKey = (pkt.flags and DecoderPluginContract.BUFFER_FLAG_KEY_FRAME) != 0
            val payload =
                PluginVideoPacketNormalizer.normalizeSample(candidate.normalizationPlan, pkt.bytes, isKey)
                    ?: run {
                        pendingReplayPackets.clear()
                        pendingReplayDrainOnComplete = false
                        handleActiveSessionFailure(
                            category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                            reason = "video_packet_normalize_failed",
                            errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                        )
                        return false
                    }
            when (session.submitPacket(payload, pkt.ptsUs, pkt.flags)) {
                PluginSubmitOutcome.SUBMITTED -> {
                    pendingReplayPackets.removeFirst()
                    counters.queuedInputBufferCount++
                    metrics = metrics.copy(inputPackets = metrics.inputPackets + 1L)
                    onMetricsUpdated(metrics)
                    submittedAny = true
                }

                PluginSubmitOutcome.TRY_AGAIN_LATER -> {
                    // 输入槽暂满：保留队首未提交的关键帧/参考包与重放游标，绝不丢弃
                    return submittedAny
                }

                PluginSubmitOutcome.PACKET_TOO_LARGE -> {
                    pendingReplayPackets.clear()
                    pendingReplayDrainOnComplete = false
                    handleActiveSessionFailure(
                        category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                        reason = "video_replay_packet_too_large",
                        errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                    )
                    return false
                }

                PluginSubmitOutcome.INVALID_STATE -> {
                    pendingReplayPackets.clear()
                    pendingReplayDrainOnComplete = false
                    val (category, reason) = resolveClosedVideoSessionFailure(session, "video_replay_submit_failed")
                    handleActiveSessionFailure(
                        category = category,
                        reason = reason,
                        errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                    )
                    return false
                }
            }
        }
        if (pendingReplayDrainOnComplete) {
            pendingReplayDrainOnComplete = false
            session.drain()
        }
        return submittedAny
    }

    @Suppress("ReturnCount") // 依次处理已挂起待呈现帧与远端串行事件队列。
    private fun drainAndPresentOnce(effectivePositionUs: Long): Boolean {
        if (outputStreamEnded) return false
        val session = activeSession ?: return false

        val existing = pendingFrame
        if (existing != null) {
            return processPendingFrame(session, existing, effectivePositionUs)
        }

        val event = session.pollEvent(0L) ?: return false
        return handleSessionEvent(session, event, effectivePositionUs)
    }

    @Suppress("ReturnCount") // 派发 Flush/FormatChanged/OutputAvailable/EOS/Error 5 类事件。
    private fun handleSessionEvent(
        session: PluginVideoSessionHandle,
        event: PluginSessionEvent,
        effectivePositionUs: Long,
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
                handleVideoFormatChanged(session, event.formatInfo)
                return true
            }

            is PluginSessionEvent.OutputAvailable -> {
                return handleOutputAvailableEvent(session, event, effectivePositionUs)
            }

            is PluginSessionEvent.EndOfStream -> {
                outputStreamEnded = true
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
                    reason = "plugin_video_error_${event.errorCode}",
                    errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                )
                return false
            }
        }
    }

    private fun handleVideoFormatChanged(
        session: PluginVideoSessionHandle,
        info: com.unscientificjszhai.justplayer.plugin.protocol.DecodedFormatInfo,
    ) {
        if (info.formatVersion > minAcceptedFormatVersion) {
            minAcceptedFormatVersion = info.formatVersion
        }
        info.hdrStaticInfo?.takeIf { it.isNotEmpty() }?.let { lastHdrStaticInfo = it.copyOf() }
        val cropW = info.cropWidth.takeIf { it > 0 } ?: info.width
        val cropH = info.cropHeight.takeIf { it > 0 } ?: info.height
        val codedW = info.codedWidth.takeIf { it > 0 } ?: cropW
        val codedH = info.codedHeight.takeIf { it > 0 } ?: cropH
        if (cropW > 0 && cropH > 0) {
            val sarNum = info.pixelAspectRatioNum.takeIf { it > 0 } ?: 1
            val sarDen = info.pixelAspectRatioDen.takeIf { it > 0 } ?: 1
            reportVideoSizeIfChanged(cropW, cropH, sarNum, sarDen)
        }
        // 检查新编码分辨率、位深或插件上报的非紧密步长字节需求是否超出当前输出槽容量
        if (codedW > 0 && codedH > 0) {
            val effectiveBitDepth =
                info.bitDepth.takeIf { it >= VIDEO_BIT_DEPTH_10 }
                    ?: activeCandidate?.bitDepth?.takeIf { it >= VIDEO_BIT_DEPTH_10 }
                    ?: VIDEO_BIT_DEPTH_8
            val tightBytes =
                runCatching { DecoderPluginContract.computeYuv420SlotBytes(codedW, codedH, effectiveBitDepth) }.getOrDefault(0)
            val requiredBytes = maxOf(tightBytes, info.requiredOutputSlotBytes)
            if (requiredBytes > session.outputSlotSizeBytes) {
                reconfigurePoolForNewDimensions(codedW, codedH, requiredBytes)
            }
        }
    }

    private fun reconfigurePoolForNewDimensions(
        newWidth: Int,
        newHeight: Int,
        requiredSlotBytes: Int,
    ) {
        val session = activeSession ?: return
        val candidate = activeCandidate ?: return
        val format = inputFormat ?: return
        // 确保本地 GL 读取已完全结束并归还所有旧池租约后再执行热替换，防止旧池被新帧复用或悬空访问
        releasePendingFrameOnce()
        if (session.reconfigureOutputPool(newWidth, newHeight, requiredSlotBytes)) {
            metrics = metrics.copy(reconfigureCount = metrics.reconfigureCount + 1)
            onMetricsUpdated(metrics)
            return
        }
        if (session.invalidDescriptorCount() > 0L) {
            handleActiveSessionFailure(
                category = PluginFailureCategory.INVALID_SHARED_DESCRIPTOR,
                reason = "video_invalid_descriptor_rejected",
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            )
            return
        }
        // 兜底兼容：旧版不支持同会话输出池热替换的插件按重建会话方式扩容
        val oldSession = activeSession.also { activeSession = null }
        runCatching { oldSession?.close() }
        metrics = metrics.copy(reconfigureCount = metrics.reconfigureCount + 1)
        onMetricsUpdated(metrics)
        if (!openCandidateSession(candidate, format, newWidth, newHeight)) {
            handleActiveSessionFailure(
                category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                reason = "video_reconfigure_pool_failed",
                errorCode = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            )
            return
        }
        if (!hasProducedValidOutput) {
            replayBufferedPacketsToActiveSession()
        }
    }

    @Suppress("ReturnCount") // 依次拦截 Flush 遗留、仅解码帧、64 位平面校验失败并转交呈现流程。
    private fun handleOutputAvailableEvent(
        session: PluginVideoSessionHandle,
        event: PluginSessionEvent.OutputAvailable,
        effectivePositionUs: Long,
    ): Boolean {
        if (waitingForFlushConfirmation || event.descriptor.generation != session.activeGeneration) {
            session.releaseOutputLease(event.lease)
            return true
        }
        if ((event.descriptor.flags and DecoderPluginContract.BUFFER_FLAG_DECODE_ONLY) != 0) {
            session.releaseOutputLease(event.lease)
            counters.skippedOutputBufferCount++
            return true
        }
        val expectedBitDepth = activeCandidate?.bitDepth ?: VIDEO_BIT_DEPTH_8
        val validation =
            PluginVideoFrameValidator.validateYuv420Frame(
                sessionToken = session.sessionId,
                expectedPoolId = session.outputPoolId,
                slotCount = session.outputSlotCount,
                slotSizeBytes = session.outputSlotSizeBytes,
                poolCapacityBytes = session.outputPoolCapacityBytes,
                expectedGeneration = session.activeGeneration,
                lastAcceptedFrameSeq = lastAcceptedFrameSeq,
                minAcceptedFormatVersion = minAcceptedFormatVersion,
                descriptor = event.descriptor,
                lease = event.lease,
                sliceProvider = session::sliceOutputRegionReadOnly,
                allow10Bit = expectedBitDepth >= VIDEO_BIT_DEPTH_10,
                expectedBitDepth = expectedBitDepth,
                hdrStaticInfo = lastHdrStaticInfo ?: inputFormat?.colorInfo?.hdrStaticInfo,
            )
        when (validation) {
            is PluginVideoFrameValidationResult.Rejected -> {
                session.releaseOutputLease(event.lease)
                metrics = metrics.copy(rejectedDescriptors = metrics.rejectedDescriptors + 1L)
                onMetricsUpdated(metrics)
                handleActiveSessionFailure(
                    category = PluginFailureCategory.INVALID_SHARED_DESCRIPTOR,
                    reason = validation.reason,
                    errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                )
                return false
            }

            is PluginVideoFrameValidationResult.Valid -> {
                val frame = validation.frame
                lastAcceptedFrameSeq = frame.frameSeq
                metrics = metrics.copy(outputFrames = metrics.outputFrames + 1L)
                onMetricsUpdated(metrics)
                reportVideoSizeIfChanged(
                    frame.cropWidth,
                    frame.cropHeight,
                    frame.pixelAspectRatioNum,
                    frame.pixelAspectRatioDen,
                )
                pendingFrame = frame
                return processPendingFrame(session, frame, effectivePositionUs)
            }
        }
    }

    @Suppress("ReturnCount") // 按 preroll、播放时钟等待、滞后主动丢帧与受借用保护的 GL 呈现结果（单次归还）分步决策。
    private fun processPendingFrame(
        session: PluginVideoSessionHandle,
        frame: ValidatedPluginVideoFrame,
        effectivePositionUs: Long,
    ): Boolean {
        val isPrerollFrame =
            !streamFirstFrameRendered &&
                lastResetPositionUs != C.TIME_UNSET &&
                frame.ptsUs != DecoderPluginContract.TIME_UNSET &&
                frame.ptsUs + SCRUB_PREROLL_TOLERANCE_US < lastResetPositionUs
        if (isPrerollFrame) {
            releasePendingFrameOnce()
            counters.skippedOutputBufferCount++
            return true
        }
        val earlyUs =
            if (frame.ptsUs != DecoderPluginContract.TIME_UNSET) {
                frame.ptsUs - effectivePositionUs
            } else {
                0L
            }
        val waitingForClock =
            streamFirstFrameRendered &&
                (state != STATE_STARTED || earlyUs > EARLY_RENDER_THRESHOLD_US)
        if (waitingForClock) {
            return false
        }
        val isLateDrop =
            dropLateFramesEnabled &&
                streamFirstFrameRendered &&
                frame.ptsUs != DecoderPluginContract.TIME_UNSET &&
                earlyUs < LATE_DROP_THRESHOLD_US
        if (isLateDrop) {
            releasePendingFrameOnce()
            counters.droppedBufferCount++
            metrics = metrics.copy(droppedFrames = metrics.droppedFrames + 1L)
            onMetricsUpdated(metrics)
            return true
        }

        // 在 GL 上传读取共享内存平面全程钉住映射引用计数，杜绝断连竞态下的 Use-After-Unmap
        val pinnedResult = session.withOutputPoolPinned { frameSink.renderPluginVideoFrame(frame) }
        if (pinnedResult == null) {
            releasePendingFrameOnce()
            if (session.terminationInfo != null) {
                val (category, reason) = resolveClosedVideoSessionFailure(session, "video_pool_closed")
                handleActiveSessionFailure(
                    category = category,
                    reason = reason,
                    errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                )
                return false
            }
            return true
        }
        return when (pinnedResult) {
            SoftwareFrameRenderResult.RENDERED -> {
                releasePendingFrameOnce()
                counters.renderedOutputBufferCount++
                metrics = metrics.copy(renderedFrames = metrics.renderedFrames + 1L)
                onMetricsUpdated(metrics)
                onFrameActuallyRendered(session, frame)
                true
            }

            SoftwareFrameRenderResult.NOT_READY -> {
                // 渲染表面尚未就绪或 GL 开始前取消：严格保留当前租约，不提前归还、不计为崩溃
                false
            }

            SoftwareFrameRenderResult.FAILED -> {
                releasePendingFrameOnce()
                true
            }
        }
    }

    private fun onFrameActuallyRendered(
        session: PluginVideoSessionHandle,
        frame: ValidatedPluginVideoFrame,
    ) {
        lastPixelFormatLabel = frame.pixelFormatLabel()
        lastColorInfoLabel = frame.colorInfoLabel()
        if (!hasProducedValidOutput) {
            hasProducedValidOutput = true
            clearReplayBuffer()
        }
        if (!streamFirstFrameRendered) {
            streamFirstFrameRendered = true
            firstFrameGenerationReported = frame.generation
            lastResetPositionUs = C.TIME_UNSET
            onPluginActiveStateChanged(
                PluginVideoActiveState(
                    component = session.component,
                    decoderName = session.decoderDisplayName,
                    pluginVersion = session.pluginVersionCode.takeIf { it > 0L }?.toString(),
                    pixelFormatLabel = lastPixelFormatLabel,
                    colorInfoLabel = lastColorInfoLabel,
                    outputReady = true,
                ),
            )
        }
        if (!renderedFirstFrameOnCurrentSurface) {
            renderedFirstFrameOnCurrentSurface = true
            val renderOutput: Any = outputSurface ?: frameSink
            val renderTimeMs = clock.elapsedRealtime()
            eventHandler?.post { eventListener?.onRenderedFirstFrame(renderOutput, renderTimeMs) }
        }
    }

    @Suppress("ReturnCount") // 依次处理等待 Flush、热切重放队列、挂起输入包、格式变更、EOS 排空与压缩包提交（严禁输入端丢参考包）。
    private fun feedInputOnce(): Boolean {
        if (waitingForFlushConfirmation) return false
        val session = activeSession ?: return false
        if (pendingReplayPackets.isNotEmpty() || pendingReplayDrainOnComplete) {
            return drainPendingReplayPacketsOnce()
        }
        if (inputStreamEnded) return false
        val candidate = activeCandidate ?: return false

        val queued = pendingInputPacket
        if (queued != null) {
            return submitPendingVideoInputPacket(session, candidate, queued)
        }
        return readNextVideoInputPacket(session)
    }

    @Suppress("ReturnCount") // 按封包规范化与 4 类提交结果分步推进或触发故障恢复。
    private fun submitPendingVideoInputPacket(
        session: PluginVideoSessionHandle,
        candidate: VideoPluginCandidate,
        queued: BufferedVideoReplayPacket,
    ): Boolean {
        val isKey = (queued.flags and DecoderPluginContract.BUFFER_FLAG_KEY_FRAME) != 0
        val normalized =
            PluginVideoPacketNormalizer.normalizeSample(candidate.normalizationPlan, queued.bytes, isKey)
        if (normalized == null) {
            pendingInputPacket = null
            handleActiveSessionFailure(
                category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                reason = "video_packet_normalize_failed",
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            )
            return false
        }
        return when (session.submitPacket(normalized, queued.ptsUs, queued.flags)) {
            PluginSubmitOutcome.SUBMITTED -> {
                recordReplayPacketIfBeforeFirstOutput(queued)
                pendingInputPacket = null
                counters.queuedInputBufferCount++
                metrics = metrics.copy(inputPackets = metrics.inputPackets + 1L)
                onMetricsUpdated(metrics)
                true
            }

            PluginSubmitOutcome.TRY_AGAIN_LATER -> false

            PluginSubmitOutcome.PACKET_TOO_LARGE -> {
                pendingInputPacket = null
                handleActiveSessionFailure(
                    category = PluginFailureCategory.UNSUPPORTED_FORMAT,
                    reason = "video_packet_too_large",
                    errorCode = PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                )
                false
            }

            PluginSubmitOutcome.INVALID_STATE -> {
                pendingInputPacket = null
                val (category, reason) = resolveClosedVideoSessionFailure(session, "video_submit_invalid_state")
                handleActiveSessionFailure(
                    category = category,
                    reason = reason,
                    errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
                )
                false
            }
        }
    }

    private fun readNextVideoInputPacket(session: PluginVideoSessionHandle): Boolean {
        val holder = formatHolder
        holder.clear()
        inputBuffer.clear()
        return when (readSource(holder, inputBuffer, 0)) {
            C.RESULT_FORMAT_READ -> {
                val nextFormat = checkNotNull(holder.format)
                if (nextFormat != inputFormat) {
                    onInputFormatChanged(nextFormat)
                    false
                } else {
                    true
                }
            }

            C.RESULT_BUFFER_READ -> {
                if (inputBuffer.isEndOfStream) {
                    inputStreamEnded = true
                    session.drain()
                    false
                } else {
                    inputBuffer.flip()
                    val data = inputBuffer.data
                    val size = data?.remaining() ?: 0
                    if (size <= 0) return true
                    val bytes = ByteArray(size)
                    data?.get(bytes)
                    var flags = 0
                    if (inputBuffer.isKeyFrame) flags = flags or DecoderPluginContract.BUFFER_FLAG_KEY_FRAME
                    if (lastResetPositionUs != C.TIME_UNSET && inputBuffer.timeUs < lastResetPositionUs) {
                        flags = flags or DecoderPluginContract.BUFFER_FLAG_DECODE_ONLY
                    }
                    pendingInputPacket = BufferedVideoReplayPacket(bytes = bytes, ptsUs = inputBuffer.timeUs, flags = flags)
                    true
                }
            }

            else -> false
        }
    }

    private fun checkSessionHealthAndStall() {
        val session = activeSession ?: return
        if (session.invalidDescriptorCount() > 0L) {
            handleActiveSessionFailure(
                category = PluginFailureCategory.INVALID_SHARED_DESCRIPTOR,
                reason = "video_invalid_descriptor_rejected",
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            )
            return
        }
        // Surface 暂不可用或处于待呈现等待态（等待播放时钟或渲染表面重建）不计为插件无进展超时
        if (pendingFrame != null) return
        if (session.diagnoseProgress() == PluginProgressDiagnosis.STALLED_TIMEOUT) {
            handleActiveSessionFailure(
                category = PluginFailureCategory.CRASH_OR_TIMEOUT,
                reason = "video_plugin_stalled_timeout",
                errorCode = PlaybackException.ERROR_CODE_DECODING_FAILED,
            )
        }
    }

    private fun resolveClosedVideoSessionFailure(
        session: PluginVideoSessionHandle,
        fallbackReason: String,
    ): Pair<PluginFailureCategory, String> {
        val term = session.terminationInfo
        if (term != null) {
            return term.toFailureCategory() to "plugin_video_error_${term.errorCode}"
        }
        val polled = session.pollEvent(0L)
        if (polled is PluginSessionEvent.Error) {
            val category =
                when (polled.errorCode) {
                    DecoderPluginContract.ERROR_UNSUPPORTED_FORMAT -> PluginFailureCategory.UNSUPPORTED_FORMAT
                    DecoderPluginContract.ERROR_UNAUTHORIZED_CALLER -> PluginFailureCategory.BENIGN_STOP_OR_UNINSTALL
                    else -> PluginFailureCategory.CRASH_OR_TIMEOUT
                }
            return category to "plugin_video_error_${polled.errorCode}"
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
        // 活跃期一旦拒绝过非法描述符，即使后续紧接着发生并发禁用或输出池关闭，也必须优先上报非法描述符触发立即隔离
        val hadInvalidDescriptor = failed != null && failed.invalidDescriptorCount() > 0L
        val effectiveCategory =
            if (hadInvalidDescriptor) PluginFailureCategory.INVALID_SHARED_DESCRIPTOR else category
        val effectiveReason =
            if (hadInvalidDescriptor && category != PluginFailureCategory.INVALID_SHARED_DESCRIPTOR) {
                "video_invalid_descriptor_rejected"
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
        // 第一级恢复：首帧产出前同轨还有下一候选 8 位视频插件，渲染器内部无缝热切并重放关键帧首包
        if (!hasProducedValidOutput && candidateIndex < candidateQueue.size && format != null) {
            ensureActiveSessionOrFailover()
            return
        }
        // 第二级恢复：运行期崩溃或同轨插件耗尽，抛回引擎尝试内置软解/系统兜底/其他视频轨
        throw createRendererException(
            IllegalStateException("视频插件解码失败（$effectiveReason）"),
            format,
            errorCode,
        )
    }

    private fun reportVideoSizeIfChanged(
        width: Int,
        height: Int,
        sarNum: Int,
        sarDen: Int,
    ) {
        val safeW = max(1, width)
        val safeH = max(1, height)
        val pixelRatio = sarNum.coerceAtLeast(1).toFloat() / sarDen.coerceAtLeast(1).toFloat()
        if (safeW != reportedWidth || safeH != reportedHeight || pixelRatio != reportedPixelRatio) {
            reportedWidth = safeW
            reportedHeight = safeH
            reportedPixelRatio = pixelRatio
            val size = VideoSize(safeW, safeH, pixelRatio)
            eventHandler?.post { eventListener?.onVideoSizeChanged(size) }
        }
    }

    private fun recordReplayPacketIfBeforeFirstOutput(packet: BufferedVideoReplayPacket) {
        if (hasProducedValidOutput) return
        if ((packet.flags and DecoderPluginContract.BUFFER_FLAG_KEY_FRAME) != 0 && preOutputReplayPackets.isNotEmpty()) {
            // 新关键帧到达时可修剪前序 GOP 重放缓冲，保持重放窗口精简
            clearReplayBuffer()
        }
        if (preOutputReplayPackets.size >= MAX_PRE_OUTPUT_REPLAY_PACKETS ||
            preOutputReplayBytes + packet.bytes.size.toLong() > MAX_PRE_OUTPUT_REPLAY_BYTES
        ) {
            return
        }
        preOutputReplayPackets.addLast(packet)
        preOutputReplayBytes += packet.bytes.size.toLong()
    }

    private fun clearReplayBuffer() {
        preOutputReplayPackets.clear()
        preOutputReplayBytes = 0L
        pendingReplayPackets.clear()
        pendingReplayDrainOnComplete = false
    }

    private fun releasePendingFrameOnce() {
        val frame = pendingFrame.also { pendingFrame = null } ?: return
        activeSession?.releaseOutputLease(frame.lease)
    }

    private fun releaseActiveSession() {
        releasePendingFrameOnce()
        pendingInputPacket = null
        pendingReplayPackets.clear()
        pendingReplayDrainOnComplete = false
        waitingForFlushConfirmation = false
        expectedFlushGeneration = -1L
        val session = activeSession.also { activeSession = null }
        activeCandidate = null
        if (session != null) {
            runCatching { session.close() }
            onPluginActiveStateChanged(PluginVideoActiveState(component = null))
        }
    }

    /** 声明单一插件视频渲染器名称、消息类型、时钟阈值与首帧前重放缓冲上限常量。 */
    internal companion object {
        /** 单一第三方视频插件渲染器规范名称（用于引擎故障恢复识别）。 */
        internal const val RENDERER_NAME = "JustPlayerPluginVideoRenderer"

        /** 单实例或预算受限逐帧前同步挂起并释放当前连续视频插件会话的消息类型。 */
        internal const val MSG_SUSPEND_FOR_FRAME_STEP = MSG_CUSTOM_BASE + 101

        /** 退出逐帧后允许渲染器按当前锚点重建连续视频插件会话的消息类型。 */
        internal const val MSG_RESUME_FROM_FRAME_STEP = MSG_CUSTOM_BASE + 102

        private const val VIDEO_BIT_DEPTH_8 = 8
        private const val VIDEO_BIT_DEPTH_10 = 10
        private const val EARLY_RENDER_THRESHOLD_US = 30_000L
        private const val LATE_DROP_THRESHOLD_US = -45_000L
        private const val SCRUB_PREROLL_TOLERANCE_US = 50_000L
        private const val MAX_STEPS_PER_RENDER_LOOP = 8
        private const val MAX_PRE_OUTPUT_REPLAY_PACKETS = 64
        private const val MAX_PRE_OUTPUT_REPLAY_BYTES = 16L * 1024L * 1024L
    }
}
