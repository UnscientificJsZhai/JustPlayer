#include <jni.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>

#if defined(__aarch64__)
#include <sys/auxv.h>
#endif

#include "flac_decoder.h"

#if HAVE_LIBDAV1D
#include <dav1d/dav1d.h>
#if defined(__aarch64__)
extern "C" void dav1d_set_cpu_flags_mask(unsigned mask);
#endif
#endif

namespace {

inline int64_t align64(int64_t v) {
    return (v + 63LL) & ~63LL;
}

#if HAVE_LIBDAV1D
void sanitizeDav1dArm64CpuFlagsOnce() {
#if defined(__aarch64__)
    static std::once_flag once;
    std::call_once(once, []() {
        // dav1d 1.5.3 的 ARM64 探测独立启用 HWCAP2_SVE2 而未检查 HWCAP_SVE；
        // 在仅暴露 SME2 而不支持非流式 SVE 的平台（如部分虚拟化环境）会导致 16bpc SVE2 路径触发 SIGILL。
        // 仅在内核未声明 HWCAP_SVE 时屏蔽 SVE/SVE2 位，完整保留 NEON/DOTPROD/I8MM 加速。
        const unsigned long hwcap = getauxval(AT_HWCAP);
        constexpr unsigned long kHwcapSve = 1UL << 22;
        constexpr unsigned kDav1dArmFlagSveMask = (1U << 3) | (1U << 4);
        if ((hwcap & kHwcapSve) == 0UL) {
            dav1d_set_cpu_flags_mask(~kDav1dArmFlagSveMask);
        }
    });
#endif
}
#endif

#if HAVE_LIBDAV1D
constexpr int kColorSpaceUnspecified = 0;
constexpr int kColorSpaceBt709 = 1;
constexpr int kColorSpaceBt601 = 2;
constexpr int kColorSpaceBt2020 = 3;

constexpr int kColorRangeLimited = 1;
constexpr int kColorRangeFull = 2;

constexpr int kColorTransferUnspecified = 0;
constexpr int kColorTransferSdr = 1;
constexpr int kColorTransferPq = 2;
constexpr int kColorTransferHlg = 3;

struct ReferenceDav1dContext {
    Dav1dContext* ctx = nullptr;
    Dav1dData pendingData{};
    bool hasPendingData = false;
    Dav1dPicture pendingPic{};
    bool hasPendingPic = false;
    uint8_t lastHdrStaticInfo[25] = {0};
    bool hasLastHdrStaticInfo = false;

    void clearPending() {
        if (hasPendingData) {
            dav1d_data_unref(&pendingData);
            hasPendingData = false;
        }
        if (hasPendingPic) {
            dav1d_picture_unref(&pendingPic);
            hasPendingPic = false;
        }
        hasLastHdrStaticInfo = false;
        std::memset(lastHdrStaticInfo, 0, sizeof(lastHdrStaticInfo));
    }

    ~ReferenceDav1dContext() {
        clearPending();
        if (ctx != nullptr) {
            dav1d_close(&ctx);
        }
    }
};

void freeCopiedBuffer(const uint8_t* buf, void* /* cookie */) {
    delete[] buf;
}

int pumpPendingAv1DataLocked(ReferenceDav1dContext* holder) {
    if (holder == nullptr || holder->ctx == nullptr) return -1;
    if (!holder->hasPendingData) return 0;
    const int res = dav1d_send_data(holder->ctx, &holder->pendingData);
    if (res == 0) {
        holder->hasPendingData = false;
        return 0;
    }
    if (res == DAV1D_ERR(EAGAIN)) {
        return 1;
    }
    holder->clearPending();
    return -1;
}

int wrapAndSendAv1DataLocked(
    ReferenceDav1dContext* holder,
    uint8_t* copy,
    size_t length,
    int64_t ptsUs) {
    if (dav1d_data_wrap(&holder->pendingData, copy, length, freeCopiedBuffer, nullptr) < 0) {
        delete[] copy;
        return -1;
    }
    holder->pendingData.m.timestamp = ptsUs;
    holder->hasPendingData = true;
    return pumpPendingAv1DataLocked(holder);
}

int mapDav1dMatrix(Dav1dMatrixCoefficients mc) {
    switch (mc) {
        case DAV1D_MC_BT709:
            return kColorSpaceBt709;
        case DAV1D_MC_BT601:
        case DAV1D_MC_BT470BG:
        case DAV1D_MC_SMPTE240:
            return kColorSpaceBt601;
        case DAV1D_MC_BT2020_NCL:
        case DAV1D_MC_BT2020_CL:
            return kColorSpaceBt2020;
        default:
            return kColorSpaceUnspecified;
    }
}

int mapDav1dTransfer(Dav1dTransferCharacteristics trc) {
    switch (trc) {
        case DAV1D_TRC_SMPTE2084:
            return kColorTransferPq;
        case DAV1D_TRC_HLG:
            return kColorTransferHlg;
        case DAV1D_TRC_UNKNOWN:
        case DAV1D_TRC_RESERVED:
            return kColorTransferUnspecified;
        default:
            return kColorTransferSdr;
    }
}

void writeLe16(uint8_t* dst, uint16_t value) {
    dst[0] = static_cast<uint8_t>(value & 0xFFu);
    dst[1] = static_cast<uint8_t>((value >> 8) & 0xFFu);
}

uint16_t scalePrimary016ToCta(uint16_t v016) {
    const uint64_t scaled = (static_cast<uint64_t>(v016) * 50000ULL + 32768ULL) >> 16;
    return static_cast<uint16_t>(std::min<uint64_t>(scaled, 50000ULL));
}

bool extractDav1dHdrStaticInfo(const Dav1dPicture& pic, uint8_t out25[25]) {
    if (pic.mastering_display == nullptr && pic.content_light == nullptr) {
        return false;
    }
    std::memset(out25, 0, 25);
    out25[0] = 0x00; // CTA-861.3 Static Metadata Type 1
    if (pic.mastering_display != nullptr) {
        const Dav1dMasteringDisplay& md = *pic.mastering_display;
        writeLe16(out25 + 1, scalePrimary016ToCta(md.primaries[0][0]));
        writeLe16(out25 + 3, scalePrimary016ToCta(md.primaries[0][1]));
        writeLe16(out25 + 5, scalePrimary016ToCta(md.primaries[1][0]));
        writeLe16(out25 + 7, scalePrimary016ToCta(md.primaries[1][1]));
        writeLe16(out25 + 9, scalePrimary016ToCta(md.primaries[2][0]));
        writeLe16(out25 + 11, scalePrimary016ToCta(md.primaries[2][1]));
        writeLe16(out25 + 13, scalePrimary016ToCta(md.white_point[0]));
        writeLe16(out25 + 15, scalePrimary016ToCta(md.white_point[1]));
        const uint64_t maxNit = (static_cast<uint64_t>(md.max_luminance) + 128ULL) >> 8;
        const uint64_t minUnit = (static_cast<uint64_t>(md.min_luminance) * 10000ULL + 8192ULL) >> 14;
        writeLe16(out25 + 17, static_cast<uint16_t>(std::min<uint64_t>(maxNit, 65535ULL)));
        writeLe16(out25 + 19, static_cast<uint16_t>(std::min<uint64_t>(minUnit, 65535ULL)));
    }
    if (pic.content_light != nullptr) {
        writeLe16(out25 + 21, pic.content_light->max_content_light_level);
        writeLe16(out25 + 23, pic.content_light->max_frame_average_light_level);
    }
    return true;
}

// 将 8-bit I420 或 10-bit YUV420P10LE（低 10 位小端 0..1023）Dav1dPicture 逐行拷贝到输出共享内存槽，严禁插件侧做色调映射
int copyDav1dPictureToSlot(
    const Dav1dPicture& pic,
    uint8_t* dstBase,
    int64_t dstOffset,
    int64_t dstCapacity,
    int64_t extraStridePad,
    jint outMeta[12],
    jlong& outPts) {
    const int64_t width = pic.p.w;
    const int64_t height = pic.p.h;
    const int bpc = pic.p.bpc;
    if (width <= 0 || height <= 0 || (bpc != 8 && bpc != 10) || pic.p.layout != DAV1D_PIXEL_LAYOUT_I420) {
        return -3;
    }
    const int64_t bytesPerSample = (bpc == 10) ? 2 : 1;
    const int64_t chromaW = (width + 1) / 2;
    const int64_t chromaH = (height + 1) / 2;
    const int64_t rowBytesY = width * bytesPerSample;
    const int64_t rowBytesUV = chromaW * bytesPerSample;
    // 10-bit 行步长必须保持 2 字节对齐，确保附加填充也为偶数
    const int64_t rawPad = std::max<int64_t>(0, extraStridePad);
    const int64_t safePad = (bytesPerSample == 2) ? ((rawPad + 1) & ~1LL) : rawPad;
    const int64_t strideY = align64(rowBytesY) + safePad;
    const int64_t strideU = align64(rowBytesUV) + safePad;
    const int64_t strideV = align64(rowBytesUV) + safePad;
    if (strideY > INT32_MAX || strideU > INT32_MAX || strideV > INT32_MAX) {
        return -2;
    }
    const int64_t yBytes = strideY * height;
    const int64_t uBytes = strideU * chromaH;
    const int64_t vBytes = strideV * chromaH;
    const int64_t totalBytes = yBytes + uBytes + vBytes;
    if (yBytes > dstCapacity || uBytes > dstCapacity - yBytes || vBytes > dstCapacity - yBytes - uBytes) {
        outMeta[0] = static_cast<jint>(width);
        outMeta[1] = static_cast<jint>(height);
        outMeta[2] = static_cast<jint>(bpc);
        outMeta[3] = static_cast<jint>(std::min<int64_t>(totalBytes, INT32_MAX));
        return -2;
    }
    uint8_t* dstY = dstBase + dstOffset;
    uint8_t* dstU = dstY + yBytes;
    uint8_t* dstV = dstU + uBytes;

    const auto* srcY = static_cast<const uint8_t*>(pic.data[0]);
    const auto* srcU = static_cast<const uint8_t*>(pic.data[1]);
    const auto* srcV = static_cast<const uint8_t*>(pic.data[2]);
    const ptrdiff_t srcStrideY = pic.stride[0];
    const ptrdiff_t srcStrideUV = pic.stride[1];

    const int64_t padY = strideY - rowBytesY;
    for (int64_t row = 0; row < height; ++row) {
        uint8_t* outRow = dstY + row * strideY;
        std::memcpy(outRow, srcY + row * srcStrideY, static_cast<size_t>(rowBytesY));
        if (padY > 0) {
            std::memset(outRow + rowBytesY, 0xEE, static_cast<size_t>(padY));
        }
    }
    const int64_t padU = strideU - rowBytesUV;
    const int64_t padV = strideV - rowBytesUV;
    for (int64_t row = 0; row < chromaH; ++row) {
        uint8_t* outRowU = dstU + row * strideU;
        std::memcpy(outRowU, srcU + row * srcStrideUV, static_cast<size_t>(rowBytesUV));
        if (padU > 0) {
            std::memset(outRowU + rowBytesUV, 0xCC, static_cast<size_t>(padU));
        }
        uint8_t* outRowV = dstV + row * strideV;
        std::memcpy(outRowV, srcV + row * srcStrideUV, static_cast<size_t>(rowBytesUV));
        if (padV > 0) {
            std::memset(outRowV + rowBytesUV, 0xDD, static_cast<size_t>(padV));
        }
    }

    int colorSpace = kColorSpaceUnspecified;
    int colorRange = kColorRangeLimited;
    int colorTransfer = kColorTransferSdr;
    if (pic.seq_hdr != nullptr) {
        colorSpace = mapDav1dMatrix(pic.seq_hdr->mtrx);
        if (colorSpace == kColorSpaceUnspecified && pic.seq_hdr->pri == DAV1D_COLOR_PRI_BT2020) {
            colorSpace = kColorSpaceBt2020;
        }
        colorRange = (pic.seq_hdr->color_range != 0) ? kColorRangeFull : kColorRangeLimited;
        colorTransfer = mapDav1dTransfer(pic.seq_hdr->trc);
    }

    outMeta[0] = static_cast<jint>(width);
    outMeta[1] = static_cast<jint>(height);
    outMeta[2] = static_cast<jint>(bpc);
    outMeta[3] = static_cast<jint>(strideY);
    outMeta[4] = static_cast<jint>(strideU);
    outMeta[5] = static_cast<jint>(strideV);
    outMeta[6] = static_cast<jint>(colorSpace);
    outMeta[7] = static_cast<jint>(colorRange);
    outMeta[8] = static_cast<jint>(colorTransfer);
    outMeta[9] = static_cast<jint>(totalBytes);
    outMeta[10] = static_cast<jint>(yBytes);
    outMeta[11] = static_cast<jint>(yBytes + uBytes);
    outPts = static_cast<jlong>(pic.m.timestamp);
    return 1;
}
#endif

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeRuntimeInfo(
    JNIEnv* env,
    jobject /* thiz */) {
#if HAVE_LIBDAV1D
    const std::string info =
        "engine=dav1d-" + std::string(dav1d_version()) + "+flac;pageSize=" + std::to_string(getpagesize());
#else
    const std::string info =
        "engine=flac-only;pageSize=" + std::to_string(getpagesize());
#endif
    return env->NewStringUTF(info.c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeHasDav1d(
    JNIEnv* /* env */,
    jobject /* thiz */) {
#if HAVE_LIBDAV1D
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT jlong JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeCreateAv1(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jint threads) {
#if HAVE_LIBDAV1D
    sanitizeDav1dArm64CpuFlagsOnce();
    auto* holder = new ReferenceDav1dContext();
    Dav1dSettings settings;
    dav1d_default_settings(&settings);
    settings.n_threads = std::clamp(static_cast<int>(threads), 1, 8);
    // 允许 dav1d 按线程数自动并行解码并正确重排 altref/延迟帧
    settings.max_frame_delay = 0;
    if (dav1d_open(&holder->ctx, &settings) < 0 || holder->ctx == nullptr) {
        delete holder;
        return 0L;
    }
    return reinterpret_cast<jlong>(holder);
#else
    (void)threads;
    return 0L;
#endif
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeSendAv1Packet(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject srcBuffer,
    jint srcOffset,
    jint srcLength,
    jlong ptsUs) {
#if HAVE_LIBDAV1D
    auto* holder = reinterpret_cast<ReferenceDav1dContext*>(handle);
    if (holder == nullptr || holder->ctx == nullptr) return -1;
    // 若上一次 EAGAIN 残留的 pendingData 尚未送出，拒绝覆盖或把新包误判为已消费，要求调用方先 pumpPendingAv1Data
    if (holder->hasPendingData) {
        return 2;
    }
    if (srcBuffer == nullptr || srcOffset < 0 || srcLength <= 0) return -1;
    auto* srcBase = static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcBuffer));
    const jlong srcCap = env->GetDirectBufferCapacity(srcBuffer);
    if (srcBase == nullptr || static_cast<int64_t>(srcOffset) + static_cast<int64_t>(srcLength) > srcCap) {
        return -1;
    }
    auto* copy = new uint8_t[static_cast<size_t>(srcLength)];
    std::memcpy(copy, srcBase + srcOffset, static_cast<size_t>(srcLength));
    return wrapAndSendAv1DataLocked(holder, copy, static_cast<size_t>(srcLength), static_cast<int64_t>(ptsUs));
#else
    (void)env;
    (void)handle;
    (void)srcBuffer;
    (void)srcOffset;
    (void)srcLength;
    (void)ptsUs;
    return -1;
#endif
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeSendAv1Bytes(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jbyteArray packetBytes,
    jlong ptsUs) {
#if HAVE_LIBDAV1D
    auto* holder = reinterpret_cast<ReferenceDav1dContext*>(handle);
    if (holder == nullptr || holder->ctx == nullptr) return -1;
    if (holder->hasPendingData) {
        return 2;
    }
    if (packetBytes == nullptr) return -1;
    const jsize len = env->GetArrayLength(packetBytes);
    if (len <= 0) return -1;
    auto* copy = new uint8_t[static_cast<size_t>(len)];
    env->GetByteArrayRegion(packetBytes, 0, len, reinterpret_cast<jbyte*>(copy));
    return wrapAndSendAv1DataLocked(holder, copy, static_cast<size_t>(len), static_cast<int64_t>(ptsUs));
#else
    (void)env;
    (void)handle;
    (void)packetBytes;
    (void)ptsUs;
    return -1;
#endif
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativePumpPendingAv1Data(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
#if HAVE_LIBDAV1D
    auto* holder = reinterpret_cast<ReferenceDav1dContext*>(handle);
    return pumpPendingAv1DataLocked(holder);
#else
    (void)handle;
    return 0;
#endif
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeSendAv1ConfigData(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jbyteArray configBytes) {
#if HAVE_LIBDAV1D
    auto* holder = reinterpret_cast<ReferenceDav1dContext*>(handle);
    if (holder == nullptr || holder->ctx == nullptr || configBytes == nullptr) return -1;
    const jsize len = env->GetArrayLength(configBytes);
    if (len <= 0) return 0;
    auto* copy = new uint8_t[static_cast<size_t>(len)];
    env->GetByteArrayRegion(configBytes, 0, len, reinterpret_cast<jbyte*>(copy));
    Dav1dData pkt{};
    if (dav1d_data_wrap(&pkt, copy, static_cast<size_t>(len), freeCopiedBuffer, nullptr) < 0) {
        delete[] copy;
        return -1;
    }
    pkt.m.timestamp = -1;
    const int res = dav1d_send_data(holder->ctx, &pkt);
    if (res < 0) {
        dav1d_data_unref(&pkt);
        return (res == DAV1D_ERR(EAGAIN)) ? 1 : -1;
    }
    return 0;
#else
    (void)env;
    (void)handle;
    (void)configBytes;
    return 0;
#endif
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeReceiveAv1Frame(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject dstBuffer,
    jint dstOffset,
    jint dstCapacity,
    jint extraStridePad,
    jintArray outMetaInts,
    jlongArray outPtsLongs) {
#if HAVE_LIBDAV1D
    auto* holder = reinterpret_cast<ReferenceDav1dContext*>(handle);
    if (holder == nullptr || holder->ctx == nullptr || dstBuffer == nullptr || dstOffset < 0 || dstCapacity <= 0) {
        return -1;
    }
    auto* dstBase = static_cast<uint8_t*>(env->GetDirectBufferAddress(dstBuffer));
    const jlong dstCap = env->GetDirectBufferCapacity(dstBuffer);
    if (dstBase == nullptr || static_cast<int64_t>(dstOffset) + static_cast<int64_t>(dstCapacity) > dstCap) {
        return -1;
    }

    if (!holder->hasPendingPic) {
        std::memset(&holder->pendingPic, 0, sizeof(holder->pendingPic));
        const int res = dav1d_get_picture(holder->ctx, &holder->pendingPic);
        if (res == DAV1D_ERR(EAGAIN)) {
            return 0;
        }
        if (res < 0) {
            return -1;
        }
        holder->hasPendingPic = true;
    }

    jint meta[12] = {0};
    jlong pts = 0L;
    const int copyRes = copyDav1dPictureToSlot(
        holder->pendingPic,
        dstBase,
        dstOffset,
        dstCapacity,
        extraStridePad,
        meta,
        pts);
    if (copyRes == -2) {
        // 槽位容量不足（典型为运行期分辨率增大或非紧密步长超限）：保留 pendingPic 等待宿主同会话热替换新池，回填新尺寸与所需槽位字节数
        if (outMetaInts != nullptr && env->GetArrayLength(outMetaInts) >= 4) {
            env->SetIntArrayRegion(outMetaInts, 0, 4, meta);
        }
        return -2;
    }
    if (copyRes == 1) {
        holder->hasLastHdrStaticInfo = extractDav1dHdrStaticInfo(holder->pendingPic, holder->lastHdrStaticInfo);
    }
    dav1d_picture_unref(&holder->pendingPic);
    holder->hasPendingPic = false;
    if (copyRes < 0) {
        return copyRes;
    }
    if (outMetaInts != nullptr && env->GetArrayLength(outMetaInts) >= 12) {
        env->SetIntArrayRegion(outMetaInts, 0, 12, meta);
    }
    if (outPtsLongs != nullptr && env->GetArrayLength(outPtsLongs) >= 1) {
        env->SetLongArrayRegion(outPtsLongs, 0, 1, &pts);
    }
    return 1;
#else
    (void)env;
    (void)handle;
    (void)dstBuffer;
    (void)dstOffset;
    (void)dstCapacity;
    (void)extraStridePad;
    (void)outMetaInts;
    (void)outPtsLongs;
    return 0;
#endif
}

JNIEXPORT jbyteArray JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeGetAv1HdrStaticInfo(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle) {
#if HAVE_LIBDAV1D
    auto* holder = reinterpret_cast<ReferenceDav1dContext*>(handle);
    if (holder == nullptr || !holder->hasLastHdrStaticInfo) return nullptr;
    jbyteArray out = env->NewByteArray(25);
    if (out != nullptr) {
        env->SetByteArrayRegion(out, 0, 25, reinterpret_cast<const jbyte*>(holder->lastHdrStaticInfo));
    }
    return out;
#else
    (void)env;
    (void)handle;
    return nullptr;
#endif
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeFlushAv1(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
#if HAVE_LIBDAV1D
    auto* holder = reinterpret_cast<ReferenceDav1dContext*>(handle);
    if (holder != nullptr && holder->ctx != nullptr) {
        holder->clearPending();
        dav1d_flush(holder->ctx);
    }
#else
    (void)handle;
#endif
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeDestroyAv1(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
#if HAVE_LIBDAV1D
    auto* holder = reinterpret_cast<ReferenceDav1dContext*>(handle);
    delete holder;
#else
    (void)handle;
#endif
}

JNIEXPORT jlong JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeCreateFlac(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray streamInfo,
    jint fallbackSampleRate,
    jint fallbackChannels) {
    auto* decoder = new jp_ref::FlacFrameDecoder();
    decoder->setFallbackFormat(fallbackSampleRate, fallbackChannels);
    if (streamInfo != nullptr) {
        const jsize len = env->GetArrayLength(streamInfo);
        if (len > 0) {
            jbyte* bytes = env->GetByteArrayElements(streamInfo, nullptr);
            if (bytes != nullptr) {
                decoder->configureStreamInfo(reinterpret_cast<const uint8_t*>(bytes), static_cast<size_t>(len));
                env->ReleaseByteArrayElements(streamInfo, bytes, JNI_ABORT);
            }
        }
    }
    return reinterpret_cast<jlong>(decoder);
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeDecodeFlac(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject srcBuffer,
    jint srcOffset,
    jint srcLength,
    jobject dstBuffer,
    jint dstOffset,
    jint dstCapacity,
    jboolean outputFloat,
    jintArray outFormatInfo) {
    if (handle == 0L || srcBuffer == nullptr || dstBuffer == nullptr) return -1;
    if (srcOffset < 0 || srcLength <= 0 || dstOffset < 0 || dstCapacity <= 0) return -1;
    auto* srcBase = static_cast<const uint8_t*>(env->GetDirectBufferAddress(srcBuffer));
    const jlong srcCap = env->GetDirectBufferCapacity(srcBuffer);
    auto* dstBase = static_cast<uint8_t*>(env->GetDirectBufferAddress(dstBuffer));
    const jlong dstCap = env->GetDirectBufferCapacity(dstBuffer);
    if (srcBase == nullptr || dstBase == nullptr) return -1;
    if (static_cast<int64_t>(srcOffset) + static_cast<int64_t>(srcLength) > srcCap) return -1;
    if (static_cast<int64_t>(dstOffset) + static_cast<int64_t>(dstCapacity) > dstCap) return -1;

    auto* decoder = reinterpret_cast<jp_ref::FlacFrameDecoder*>(handle);
    jp_ref::FlacFrameDecoder::DecodedFrameMeta meta{};
    const bool ok = decoder->decodePacket(
        srcBase + srcOffset,
        static_cast<size_t>(srcLength),
        dstBase + dstOffset,
        static_cast<size_t>(dstCapacity),
        outputFloat == JNI_TRUE,
        meta);
    if (!ok || meta.bytesWritten <= 0) return 0;

    if (outFormatInfo != nullptr && env->GetArrayLength(outFormatInfo) >= 3) {
        jint info[3] = {meta.sampleRate, meta.channels, meta.frameSamples};
        env->SetIntArrayRegion(outFormatInfo, 0, 3, info);
    }
    return meta.bytesWritten;
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_plugin_reference_ReferenceNativeDecoder_nativeDestroyFlac(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* decoder = reinterpret_cast<jp_ref::FlacFrameDecoder*>(handle);
    delete decoder;
}

} // extern "C"
