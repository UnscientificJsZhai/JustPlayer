package com.unscientificjszhai.justplayer.plugin.protocol

/**
 * JustPlayer 通用解码器插件协议 1.0 的常量、字段上限与错误码。
 *
 * 本契约严格保持独立，不引用或暴露任何 Media3、FFmpeg 或宿主内部类型。
 */
object DecoderPluginContract {
    /** 宿主通过 `<queries>` 定向发现第三方隔离解码插件服务的唯一自定义 Action。 */
    const val ACTION_DECODER_PLUGIN = "com.unscientificjszhai.justplayer.DECODER_PLUGIN"

    /** 插件服务清单静态声明的最低支持协议主版本元数据键。 */
    const val META_MIN_PROTOCOL_MAJOR = "com.unscientificjszhai.justplayer.plugin.MIN_PROTOCOL_MAJOR"

    /** 插件服务清单静态声明的最高支持协议主版本元数据键。 */
    const val META_MAX_PROTOCOL_MAJOR = "com.unscientificjszhai.justplayer.plugin.MAX_PROTOCOL_MAJOR"

    /** 插件服务清单静态声明的协议次版本元数据键。 */
    const val META_PROTOCOL_MINOR = "com.unscientificjszhai.justplayer.plugin.PROTOCOL_MINOR"

    /** 插件服务清单静态声明的面向用户可读名称元数据键。 */
    const val META_DISPLAY_NAME = "com.unscientificjszhai.justplayer.plugin.DISPLAY_NAME"

    /** 插件服务清单静态声明的开源或分发许可证摘要元数据键（可选）。 */
    const val META_LICENSE = "com.unscientificjszhai.justplayer.plugin.LICENSE"

    /** 插件服务清单静态声明的预期支持音频 MIME 逗号分隔列表（可选，自检前视为未验证）。 */
    const val META_DECLARED_AUDIO_MIMES = "com.unscientificjszhai.justplayer.plugin.DECLARED_AUDIO_MIMES"

    /** 插件服务清单静态声明的预期支持视频 MIME 逗号分隔列表（可选，自检前视为未验证）。 */
    const val META_DECLARED_VIDEO_MIMES = "com.unscientificjszhai.justplayer.plugin.DECLARED_VIDEO_MIMES"

    /** 当前协议主版本号（主版本不兼容必须拒绝协商）。 */
    const val PROTOCOL_MAJOR_VERSION = 1

    /** 当前协议次版本号（同主版本下按共同支持范围取最小值）。 */
    const val PROTOCOL_MINOR_VERSION = 0

    /** 未知微秒时间戳哨兵值，与常见媒体时间轴语义一致。 */
    const val TIME_UNSET = Long.MIN_VALUE

    /** 未知整数属性哨兵值。 */
    const val NO_VALUE = -1

    /** 合法 `bindIsolatedService` 实例名正则：仅允许 `[A-Za-z0-9_.]`。 */
    val VALID_INSTANCE_NAME_REGEX = Regex("^[A-Za-z0-9_.]+$")

    /** 内联初始化数据总字节上限（超过 8 KiB 时必须经输入共享内存传递）。 */
    const val MAX_INLINE_INIT_DATA_BYTES = 8 * 1024

    /** 初始化数据最大分段数上限，防止畸形 Parcelable 分配过量数组。 */
    const val MAX_INIT_DATA_SEGMENTS = 16

    /** 单条能力清单允许声明的最大编解码器条目数。 */
    const val MAX_CAPABILITY_ENTRIES = 64

    /** 单条控制文本（如消息、MIME、令牌）的最大允许字符长度。 */
    const val MAX_BOUNDED_STRING_LENGTH = 256

    /** 音频输入池初值槽位数。 */
    const val DEFAULT_AUDIO_INPUT_SLOT_COUNT = 8

    /** 音频输入池初值单槽字节数（64 KiB）。 */
    const val DEFAULT_AUDIO_INPUT_SLOT_BYTES = 64 * 1024

    /** 音频单包协商扩容硬上限（512 KiB）。 */
    const val MAX_AUDIO_INPUT_PACKET_BYTES = 512 * 1024

    /** 音频输出池初值槽位数。 */
    const val DEFAULT_AUDIO_OUTPUT_SLOT_COUNT = 8

    /** 音频输出池初值单槽字节数（256 KiB）。 */
    const val DEFAULT_AUDIO_OUTPUT_SLOT_BYTES = 256 * 1024

    /** 视频输入池初值槽位数。 */
    const val DEFAULT_VIDEO_INPUT_SLOT_COUNT = 4

    /** 视频输入池初值单槽字节数（1 MiB）。 */
    const val DEFAULT_VIDEO_INPUT_SLOT_BYTES = 1024 * 1024

    /** 视频单包协商扩容硬上限（4 MiB）。 */
    const val MAX_VIDEO_INPUT_PACKET_BYTES = 4 * 1024 * 1024

    /** 视频输出池推荐槽位数（3 槽流水线）。 */
    const val DEFAULT_VIDEO_OUTPUT_SLOT_COUNT = 3

    /** 单条静态 HDR 元数据标准长度（CTA-861.3 Type 1 = 25 字节）。 */
    const val HDR_STATIC_INFO_BYTES = 25

    // ---- 媒体类型枚举常量 ----

    /** 音频轨道类型。 */
    const val MEDIA_TYPE_AUDIO = 1

    /** 视频轨道类型。 */
    const val MEDIA_TYPE_VIDEO = 2

    // ---- 功能位掩码（未知高位由旧版本自动忽略） ----

    /** 支持异步共享内存音频解码。 */
    const val FEATURE_AUDIO_DECODE = 1L shl 0

    /** 支持异步共享内存 8-bit 视频解码。 */
    const val FEATURE_VIDEO_8BIT_DECODE = 1L shl 1

    /** 支持异步共享内存 10-bit 视频解码。 */
    const val FEATURE_VIDEO_10BIT_DECODE = 1L shl 2

    /** 支持暂停态精确逐帧解码后端。 */
    const val FEATURE_FRAME_STEP = 1L shl 3

    /** 支持通过共享内存传递超长初始化数据（> 8 KiB）。 */
    const val FEATURE_SHARED_MEMORY_INIT_DATA = 1L shl 4

    /** 支持在轨道采样率/声道等初始参数未知时允许试开，并在解码后通过格式变更通知重新协商。 */
    const val FEATURE_DEFERRED_FORMAT_PROBING = 1L shl 5

    // ---- 输入封包形态位掩码（插件显式声明，转换责任归宿主） ----

    /** 原始帧/无需容器包装（如 AV1 OBU、FLAC/Opus/Vorbis/MP3 原始帧）。 */
    const val PACKET_FORMAT_RAW = 1 shl 0

    /** Annex B 起始码封包（H.264/HEVC `00 00 00 01`）。 */
    const val PACKET_FORMAT_ANNEX_B = 1 shl 1

    /** ISO BMFF 长度前缀封包（AVCC / HVCC）。 */
    const val PACKET_FORMAT_LENGTH_PREFIXED = 1 shl 2

    /** 带 ADTS 帧头的音频压缩包。 */
    const val PACKET_FORMAT_ADTS = 1 shl 3

    /** 需配合 AudioSpecificConfig 的裸帧音频包。 */
    const val PACKET_FORMAT_AUDIO_SPECIFIC_CONFIG = 1 shl 4

    // ---- 音频输出 PCM 编码常量（插件仅输出源声道交错 PCM，不自行下混） ----

    /** 交错有符号 16 位小端 PCM。 */
    const val PCM_ENCODING_S16LE = 1

    /** 交错 32 位 IEEE 浮点小端 PCM。 */
    const val PCM_ENCODING_F32LE = 2

    // ---- 视频输出平面像素格式常量 ----

    /** 8 位三平面 4:2:0 YUV。 */
    const val PIXEL_FORMAT_YUV420P = 1

    /** 10 位小端 16 位容器三平面 4:2:0 YUV。 */
    const val PIXEL_FORMAT_YUV420P10LE = 2

    // ---- 色彩空间、色彩范围与传递特性常量 ----

    /** 色彩空间未指定。 */
    const val COLOR_SPACE_UNSPECIFIED = 0

    /** ITU-R BT.709。 */
    const val COLOR_SPACE_BT709 = 1

    /** ITU-R BT.601。 */
    const val COLOR_SPACE_BT601 = 2

    /** ITU-R BT.2020。 */
    const val COLOR_SPACE_BT2020 = 3

    /** 色彩范围未指定。 */
    const val COLOR_RANGE_UNSPECIFIED = 0

    /** 有限广播范围（Limited）。 */
    const val COLOR_RANGE_LIMITED = 1

    /** 全范围（Full）。 */
    const val COLOR_RANGE_FULL = 2

    /** 光电传递特性未指定。 */
    const val COLOR_TRANSFER_UNSPECIFIED = 0

    /** 标准动态范围（SDR）。 */
    const val COLOR_TRANSFER_SDR = 1

    /** PQ（SMPTE ST.2084）。 */
    const val COLOR_TRANSFER_ST2084 = 2

    /** HLG（ARIB STD-B67）。 */
    const val COLOR_TRANSFER_HLG = 3

    // ---- 输入/输出样本标志位 ----

    /** 关键帧标志。 */
    const val BUFFER_FLAG_KEY_FRAME = 1 shl 0

    /** 仅解码不呈现标志（Seek preroll 帧）。 */
    const val BUFFER_FLAG_DECODE_ONLY = 1 shl 1

    /** 时间轴中断标志。 */
    const val BUFFER_FLAG_DISCONTINUITY = 1 shl 2

    /** 流末尾（EOS）标志。 */
    const val BUFFER_FLAG_END_OF_STREAM = 1 shl 3

    /** 标志初始化数据存放在输入共享内存首部（用于 > 8 KiB 配置）。 */
    const val BUFFER_FLAG_INIT_DATA_IN_SHARED_MEMORY = 1 shl 4

    // ---- 统一错误码字典 ----

    /** 执行成功。 */
    const val ERROR_NONE = 0

    /** 主协议版本无交集，拒绝兼容。 */
    const val ERROR_PROTOCOL_INCOMPATIBLE = 1001

    /** 调用方 UID 或会话令牌未获授权。 */
    const val ERROR_UNAUTHORIZED_CALLER = 1002

    /** 编解码格式、档次或输入封包形态不受支持。 */
    const val ERROR_UNSUPPORTED_FORMAT = 1003

    /** 输入包超出协商单包最大尺寸或发生整数溢出/越界。 */
    const val ERROR_INVALID_ARGUMENT = 1004

    /** 单实例并发会话数或缓冲池容量超出上限。 */
    const val ERROR_RESOURCE_EXHAUSTED = 1005

    /** 共享内存只读权限校验失败或映射失败。 */
    const val ERROR_SHARED_MEMORY_VIOLATION = 1006

    /** 原生解码库加载或解码内部错误。 */
    const val ERROR_DECODER_INTERNAL = 1007

    /** 会话处于非法状态（例如已关闭后继续提交）。 */
    const val ERROR_INVALID_STATE = 1008

    /**
     * 校验 `bindIsolatedService` 所用实例名是否非空且仅含 `[A-Za-z0-9_.]`。
     *
     * @param instanceName 待校验实例名。
     * @return 符合平台与协议要求时返回真。
     */
    fun isValidInstanceName(instanceName: String): Boolean =
        instanceName.isNotEmpty() && VALID_INSTANCE_NAME_REGEX.matches(instanceName)

    /**
     * 计算三平面 YUV420 帧单槽所需字节数（行步长按 64 字节对齐，全程 64 位运算防溢出）。
     *
     * @param width 帧宽度像素数，必须大于 0。
     * @param height 帧高度像素数，必须大于 0。
     * @param bitDepth 像素位深（8 或 10）。
     * @return 单槽总字节数。
     */
    fun computeYuv420SlotBytes(
        width: Int,
        height: Int,
        bitDepth: Int,
    ): Int {
        require(width > 0 && height > 0) { "视频尺寸必须为正整数（width=$width, height=$height）" }
        val bytesPerSample = if (bitDepth > 8) 2L else 1L
        val strideY = align64(width.toLong() * bytesPerSample)
        val chromaW = (width.toLong() + 1L) / 2L
        val chromaH = (height.toLong() + 1L) / 2L
        val strideUV = align64(chromaW * bytesPerSample)
        val total = strideY * height.toLong() + strideUV * chromaH * 2L
        require(total in 1L..Int.MAX_VALUE.toLong()) { "YUV 槽位字节数越界：$total" }
        return total.toInt()
    }

    /**
     * 将正字节数向上对齐至 64 字节边界。
     *
     * @param bytes 原始字节数。
     * @return 向上对齐至 64 倍数后的值。
     */
    fun align64(bytes: Long): Long = (bytes + ALIGN_64_MASK) and ALIGN_64_MASK.inv()

    private const val ALIGN_64_MASK = 63L
}

/**
 * 提供 64 位无溢出共享内存切片边界与槽位描述符校验工具。
 */
object BufferDescriptorValidator {
    /**
     * 校验某次读取或写入的字节区间是否严格落在目标缓冲区 `[0, capacityBytes]` 之内且不发生 32 位整数溢出。
     *
     * @param offsetBytes 起始字节偏移，必须为非负整数。
     * @param lengthBytes 有效字节长度，必须为非负整数。
     * @param capacityBytes 共享内存池或单槽总容量，必须大于 0。
     * @param maxAllowedLength 单次操作允许的最大字节上限。
     * @return 区间合法且不越界时返回真。
     */
    fun isValidSlice(
        offsetBytes: Int,
        lengthBytes: Int,
        capacityBytes: Int,
        maxAllowedLength: Int = capacityBytes,
    ): Boolean {
        if (offsetBytes < 0 || lengthBytes < 0 || capacityBytes <= 0 || maxAllowedLength < 0) {
            return false
        }
        if (lengthBytes > maxAllowedLength) {
            return false
        }
        val endOffset = offsetBytes.toLong() + lengthBytes.toLong()
        return endOffset <= capacityBytes.toLong()
    }

    /**
     * 校验指定槽位索引内的偏移和长度是否全部落在 `[slotIndex * slotSizeBytes, (slotIndex + 1) * slotSizeBytes]` 与总池容量内。
     *
     * @param slotIndex 槽位索引。
     * @param slotCount 缓冲池总槽位数。
     * @param slotSizeBytes 单槽字节数。
     * @param poolCapacityBytes 共享内存池总字节容量。
     * @param offsetInPoolBytes 相对整个共享内存池起点的绝对字节偏移。
     * @param lengthBytes 有效载荷字节长度。
     * @return 槽位及绝对偏移完全合法时返回真。
     */
    @Suppress("LongParameterList") // 集中完成槽位与共享池边界的一次性无装箱校验。
    fun isValidSlotRegion(
        slotIndex: Int,
        slotCount: Int,
        slotSizeBytes: Int,
        poolCapacityBytes: Int,
        offsetInPoolBytes: Int,
        lengthBytes: Int,
    ): Boolean {
        val validPool = slotCount > 0 && slotSizeBytes > 0 && poolCapacityBytes > 0
        if (!validPool || slotIndex !in 0 until slotCount || offsetInPoolBytes < 0 || lengthBytes < 0) {
            return false
        }
        val slotStart = slotIndex.toLong() * slotSizeBytes.toLong()
        val slotEnd = slotStart + slotSizeBytes.toLong()
        val dataStart = offsetInPoolBytes.toLong()
        val dataEnd = dataStart + lengthBytes.toLong()
        return slotEnd <= poolCapacityBytes.toLong() && dataStart >= slotStart && dataEnd <= slotEnd
    }
}
