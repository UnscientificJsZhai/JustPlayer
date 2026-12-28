package com.unscientificjszhai.justplayer.plugin.reference

import java.nio.ByteBuffer

/**
 * 免版税参考解码插件的原生库桥接，仅加载 16 KB 对齐的 `libreference_decoder_plugin.so`（可选链接 `libdav1d`）。
 */
@Suppress("TooManyFunctions") // 集中映射原生 JNI 入口与 Kotlin 包装函数，避免拆散同一 so 的外部声明。
internal object ReferenceNativeDecoder {
    private val loaded: Boolean =
        try {
            System.loadLibrary("reference_decoder_plugin")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }

    /**
     * 返回原生库是否已加载成功。
     *
     * @return 原生库就绪时返回真。
     */
    fun isLoaded(): Boolean = loaded

    /**
     * 读取有界原生运行态摘要文本。
     *
     * @return 包含引擎与系统页大小的摘要字符串。
     */
    fun runtimeInfo(): String = if (loaded) nativeRuntimeInfo() else "engine=jvm-fallback"

    /**
     * 返回当前构建是否链接了真实 `libdav1d` 原生解码库。
     *
     * @return 已链接 `libdav1d` 时返回真。
     */
    fun hasDav1d(): Boolean = loaded && nativeHasDav1d()

    /**
     * 创建免版税 AV1 解码上下文句柄。
     *
     * @param threads 解码线程数。
     * @return 原生句柄，失败或未加载时返回 0。
     */
    fun createAv1(threads: Int = 2): Long = if (loaded) nativeCreateAv1(threads) else 0L

    /**
     * 将输入共享内存中的单个 AV1 OBU 压缩包送入 `libdav1d` 解码上下文。
     *
     * @param handle 原生 AV1 解码器句柄。
     * @param srcBuffer 输入共享内存只读缓冲区。
     * @param srcOffset 压缩包在缓冲区的起始字节偏移。
     * @param srcLength 压缩包字节长度。
     * @param ptsUs 原始呈现时间戳（微秒）。
     * @return `0` 表示包已送入，`1` 表示 `EAGAIN`（包已安全暂存，需先取帧再调用 [pumpPendingAv1Data]），
     * `2` 表示原生层仍有先前未清空的暂存包（当前新包未被消费），负值表示解码错误。
     */
    fun sendAv1Packet(
        handle: Long,
        srcBuffer: ByteBuffer,
        srcOffset: Int,
        srcLength: Int,
        ptsUs: Long,
    ): Int =
        if (loaded && handle != 0L) {
            nativeSendAv1Packet(handle, srcBuffer, srcOffset, srcLength, ptsUs)
        } else {
            -1
        }

    /**
     * 将暂存于 Kotlin 队列中的字节数组 AV1 OBU 压缩包送入 `libdav1d` 解码上下文。
     *
     * @param handle 原生 AV1 解码器句柄。
     * @param packetBytes 非空压缩包字节数组。
     * @param ptsUs 原始呈现时间戳（微秒）。
     * @return `0` 表示包已送入，`1` 表示 `EAGAIN`（已暂存待 [pumpPendingAv1Data]），`2` 表示仍有残留待送包，负值表示错误。
     */
    fun sendAv1Bytes(
        handle: Long,
        packetBytes: ByteArray,
        ptsUs: Long,
    ): Int =
        if (loaded && handle != 0L && packetBytes.isNotEmpty()) {
            nativeSendAv1Bytes(handle, packetBytes, ptsUs)
        } else {
            -1
        }

    /**
     * 重试将上次遇 `EAGAIN` 暂存于原生层的 AV1 输入包送入 `libdav1d`。
     *
     * @param handle 原生 AV1 解码器句柄。
     * @return `0` 表示无残留包或残留包已全部送入，`1` 表示仍为 `EAGAIN`，负值表示解码错误。
     */
    fun pumpPendingAv1Data(handle: Long): Int =
        if (loaded && handle != 0L) {
            nativePumpPendingAv1Data(handle)
        } else {
            0
        }

    /**
     * 将从容器 `av1C` 初始化数据剥离出的 `configOBUs`（或裸 OBU 初始化段）喂给 `libdav1d`。
     *
     * @param handle 原生 AV1 解码器句柄。
     * @param configObus 非空 OBU 初始化字节数组。
     * @return `0` 表示成功，`1` 表示 `EAGAIN`，负值表示错误。
     */
    fun sendAv1ConfigData(
        handle: Long,
        configObus: ByteArray,
    ): Int =
        if (loaded && handle != 0L && configObus.isNotEmpty()) {
            nativeSendAv1ConfigData(handle, configObus)
        } else {
            0
        }

    /**
     * 从容器初始化数据列表中提取可送入 `libdav1d` 的 AV1 `configOBUs`。
     *
     * 规范遵循 ISO/IEC AV1-ISOBMFF / Matroska `av1C`：若首字节高位为 1 且版本号为 1（`0x81`），
     * 剥离前 4 字节配置头，仅在存在后续 `configOBUs` 时返回；若仅有 4 字节头则跳过；
     * 其他非空段按裸 OBU 初始化段保留。
     *
     * @param initDataSegments 宿主传递的初始化数据分段列表。
     * @return 剥离后的非空 OBU 字节段列表。
     */
    fun extractAv1ConfigObus(initDataSegments: List<ByteArray>): List<ByteArray> =
        initDataSegments.mapNotNull { seg ->
            if (seg.isEmpty()) {
                null
            } else if (seg.size >= AV1C_HEADER_BYTES && (seg[0].toInt() and AV1C_MARKER_MASK) == AV1C_MARKER_V1) {
                if (seg.size > AV1C_HEADER_BYTES) seg.copyOfRange(AV1C_HEADER_BYTES, seg.size) else null
            } else {
                seg
            }
        }

    /**
     * 从 `libdav1d` 取出一帧已重排的 8-bit `YUV420P` 视频帧并直接拷贝至输出共享内存槽。
     *
     * @param handle 原生 AV1 解码器句柄。
     * @param dstBuffer 输出共享内存读写缓冲区。
     * @param dstOffset 目标槽位绝对字节偏移。
     * @param dstCapacity 目标槽位最大可用字节容量。
     * @param extraStridePad 额外附加行跨度填充字节数（默认 0，测试非紧密 stride 时可设正值）。
     * @param outMetaInts 长度不少于 12 的元数据输出数组。
     * @param outPtsLongs 长度不少于 1 的时间戳输出数组。
     * @return `1` 表示成功写出一帧，`0` 表示 `EAGAIN` 暂无就绪帧，`-2` 表示槽位容量不足，其他负值表示错误或不支持格式。
     */
    @Suppress("LongParameterList") // 与 JNI 原生参数表一一对应，避免高频帧路径构造包装对象。
    fun receiveAv1Frame(
        handle: Long,
        dstBuffer: ByteBuffer,
        dstOffset: Int,
        dstCapacity: Int,
        extraStridePad: Int,
        outMetaInts: IntArray,
        outPtsLongs: LongArray,
    ): Int =
        if (loaded && handle != 0L) {
            nativeReceiveAv1Frame(
                handle,
                dstBuffer,
                dstOffset,
                dstCapacity,
                extraStridePad,
                outMetaInts,
                outPtsLongs,
            )
        } else {
            0
        }

    /**
     * 读取最近一帧 `libdav1d` 解码帧中提取到的 25 字节 CTA-861.3 静态 HDR 元数据。
     *
     * @param handle 原生 AV1 解码器句柄。
     * @return 25 字节静态 HDR 元数据；该帧未携带静态 HDR 元数据时返回空。
     */
    fun getAv1HdrStaticInfo(handle: Long): ByteArray? =
        if (loaded && handle != 0L) {
            nativeGetAv1HdrStaticInfo(handle)
        } else {
            null
        }

    /**
     * 刷新 AV1 解码上下文内部参考帧。
     *
     * @param handle 原生上下文句柄。
     */
    fun flushAv1(handle: Long) {
        if (loaded && handle != 0L) nativeFlushAv1(handle)
    }

    /**
     * 销毁 AV1 解码上下文句柄。
     *
     * @param handle 原生上下文句柄。
     */
    fun destroyAv1(handle: Long) {
        if (loaded && handle != 0L) nativeDestroyAv1(handle)
    }

    /**
     * 创建免版税无损 FLAC 原生解码上下文。
     *
     * @param streamInfo 可选的 FLAC `STREAMINFO` 或 `fLaC` 初始化配置字节。
     * @param fallbackSampleRate 轨道初始采样率回退值，未知传 0。
     * @param fallbackChannels 轨道初始声道数回退值，未知传 0。
     * @return 原生解码器句柄；未加载时返回 0。
     */
    fun createFlac(
        streamInfo: ByteArray?,
        fallbackSampleRate: Int,
        fallbackChannels: Int,
    ): Long = if (loaded) nativeCreateFlac(streamInfo, fallbackSampleRate, fallbackChannels) else 0L

    /**
     * 从共享输入区直接解码单个无损 FLAC 帧并按源声道写入共享输出区（不执行下混）。
     *
     * @param handle FLAC 原生解码器句柄。
     * @param srcBuffer 输入共享内存只读直接缓冲区。
     * @param srcOffset 输入压缩帧起始字节偏移。
     * @param srcLength 输入压缩帧字节长度。
     * @param dstBuffer 输出共享内存读写直接缓冲区。
     * @param dstOffset 输出目标字节偏移。
     * @param dstCapacity 输出目标最大可用字节数。
     * @param outputFloat 为真时输出交错 `PCM F32LE`，为假时输出交错 `PCM S16LE`。
     * @param outFormatInfo 长度不少于 3 的输出数组，依次回填 `[sampleRate, channels, frameSamples]`。
     * @return 实际写入输出区的字节数；非 FLAC 帧返回 0，参数非法返回负值。
     */
    @Suppress("LongParameterList") // 与 JNI 参数表一一对应，避免高频音频帧路径分配包装对象。
    fun decodeFlac(
        handle: Long,
        srcBuffer: ByteBuffer,
        srcOffset: Int,
        srcLength: Int,
        dstBuffer: ByteBuffer,
        dstOffset: Int,
        dstCapacity: Int,
        outputFloat: Boolean,
        outFormatInfo: IntArray,
    ): Int =
        if (loaded && handle != 0L) {
            nativeDecodeFlac(
                handle,
                srcBuffer,
                srcOffset,
                srcLength,
                dstBuffer,
                dstOffset,
                dstCapacity,
                outputFloat,
                outFormatInfo,
            )
        } else {
            0
        }

    /**
     * 销毁免版税 FLAC 原生解码上下文句柄。
     *
     * @param handle 原生上下文句柄。
     */
    fun destroyFlac(handle: Long) {
        if (loaded && handle != 0L) nativeDestroyFlac(handle)
    }

    private external fun nativeRuntimeInfo(): String

    private external fun nativeHasDav1d(): Boolean

    private external fun nativeCreateAv1(threads: Int): Long

    private external fun nativeSendAv1Packet(
        handle: Long,
        srcBuffer: ByteBuffer,
        srcOffset: Int,
        srcLength: Int,
        ptsUs: Long,
    ): Int

    private external fun nativeSendAv1Bytes(
        handle: Long,
        packetBytes: ByteArray,
        ptsUs: Long,
    ): Int

    private external fun nativePumpPendingAv1Data(handle: Long): Int

    private external fun nativeSendAv1ConfigData(
        handle: Long,
        configBytes: ByteArray,
    ): Int

    private const val AV1C_HEADER_BYTES = 4
    private const val AV1C_MARKER_MASK = 0xFF
    private const val AV1C_MARKER_V1 = 0x81

    @Suppress("LongParameterList") // JNI 原生签名直接映射共享输出缓冲区与帧元数据回填数组。
    private external fun nativeReceiveAv1Frame(
        handle: Long,
        dstBuffer: ByteBuffer,
        dstOffset: Int,
        dstCapacity: Int,
        extraStridePad: Int,
        outMetaInts: IntArray,
        outPtsLongs: LongArray,
    ): Int

    private external fun nativeGetAv1HdrStaticInfo(handle: Long): ByteArray?

    private external fun nativeFlushAv1(handle: Long)

    private external fun nativeDestroyAv1(handle: Long)

    private external fun nativeCreateFlac(
        streamInfo: ByteArray?,
        fallbackSampleRate: Int,
        fallbackChannels: Int,
    ): Long

    @Suppress("LongParameterList") // JNI 原生签名直接映射共享输入/输出缓冲区与采样元数据。
    private external fun nativeDecodeFlac(
        handle: Long,
        srcBuffer: ByteBuffer,
        srcOffset: Int,
        srcLength: Int,
        dstBuffer: ByteBuffer,
        dstOffset: Int,
        dstCapacity: Int,
        outputFloat: Boolean,
        outFormatInfo: IntArray,
    ): Int

    private external fun nativeDestroyFlac(handle: Long)
}
