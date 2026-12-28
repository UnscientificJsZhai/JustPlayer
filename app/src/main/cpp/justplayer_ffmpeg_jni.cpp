/*
 * Copyright (C) 2026 JustPlayer Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#if defined(__aarch64__)
#include <sys/auxv.h>
extern "C" __attribute__((weak)) void dav1d_set_cpu_flags_mask(unsigned mask);
#endif

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavcodec/bsf.h>
#include <libavformat/avformat.h>
#include <libavformat/avio.h>
#include <libavutil/channel_layout.h>
#include <libavutil/display.h>
#include <libavutil/error.h>
#include <libavutil/imgutils.h>
#include <libavutil/mastering_display_metadata.h>
#include <libavutil/opt.h>
#include <libavutil/pixdesc.h>
#include <libavutil/pixfmt.h>
#include <libavutil/version.h>
#include <libswresample/swresample.h>
#include <libswscale/swscale.h>
}

namespace {

constexpr const char* kLogTag = "JustPlayerFFmpeg";

void sanitizeDav1dArm64CpuFlagsOnce() {
#if defined(__aarch64__)
    static std::once_flag once;
    std::call_once(once, []() {
        if (dav1d_set_cpu_flags_mask == nullptr) {
            return;
        }
        // dav1d 1.5.3 的 ARM64 探测独立启用 HWCAP2_SVE2 而未检查 HWCAP_SVE；
        // 当内核未声明非流式 HWCAP_SVE 时屏蔽 SVE/SVE2 标志，避免 10-bit 16bpc SVE2 路径触发 SIGILL，
        // 同时完整保留 NEON/DOTPROD/I8MM 与真机原生 SVE2 加速。
        const unsigned long hwcap = getauxval(AT_HWCAP);
        constexpr unsigned long kHwcapSve = 1UL << 22;
        constexpr unsigned kDav1dArmFlagSveMask = (1U << 3) | (1U << 4);
        if ((hwcap & kHwcapSve) == 0UL) {
            dav1d_set_cpu_flags_mask(~kDav1dArmFlagSveMask);
        }
    });
#endif
}
constexpr int kPcm16BytesPerSample = 2;
constexpr int kPcmFloatBytesPerSample = 4;
constexpr int kMaxPassthroughChannels = 8;
constexpr int kResamplerGuardSamples = 32;
constexpr size_t kMaxAudioAccumBytes = 64u * 1024u * 1024u;
constexpr double kItuCenterMixLevel = 0.70710678;
constexpr double kItuSurroundMixLevel = 0.70710678;
constexpr double kItuLfeMixLevel = 0.0;
constexpr double kItuRematrixMaxval = 1.0;

constexpr int kYuvParamCount = 10;
constexpr int kYuvPlaneInfoCount = 5;
constexpr float kColorMatrixBt601 = 0.0f;
constexpr float kColorMatrixBt709 = 1.0f;
constexpr float kColorMatrixBt2020 = 2.0f;
constexpr float kTransferSdr = 0.0f;
constexpr float kTransferPq = 1.0f;
constexpr float kTransferHlg = 2.0f;

/** 音频软解会话上下文，持有 AVCodecContext、帧缓冲、SwrContext 重采样器与动态 PCM 累加池。 */
struct AudioDecoderContext {
    AVCodecContext* codecCtx = nullptr;
    SwrContext* swrCtx = nullptr;
    AVPacket* packet = nullptr;
    AVFrame* frame = nullptr;
    int configuredInSampleRate = 0;
    int configuredInFormat = AV_SAMPLE_FMT_NONE;
    int configuredInChannels = 0;
    int outSampleRate = 0;
    int outChannels = 0;
    bool outputFloat = false;
    bool downmixToStereo = false;
    std::vector<uint8_t> pcmAccumBuffer;

    ~AudioDecoderContext() {
        if (swrCtx != nullptr) {
            swr_free(&swrCtx);
        }
        if (frame != nullptr) {
            av_frame_free(&frame);
        }
        if (packet != nullptr) {
            av_packet_free(&packet);
        }
        if (codecCtx != nullptr) {
            avcodec_free_context(&codecCtx);
        }
    }
};

/** 视频软解会话上下文，持有 AVCodecContext、复用帧、Surface 回退色彩转换器及 YUV 暂存帧。 */
struct VideoDecoderContext {
    AVCodecContext* codecCtx = nullptr;
    SwsContext* swsCtx = nullptr;
    SwsContext* yuvSwsCtx = nullptr;
    AVPacket* packet = nullptr;
    AVFrame* frame = nullptr;
    AVFrame* yuvStagingFrame = nullptr;
    int swsSrcW = 0;
    int swsSrcH = 0;
    AVPixelFormat swsSrcFmt = AV_PIX_FMT_NONE;
    int swsDstW = 0;
    int swsDstH = 0;
    int yuvSwsSrcW = 0;
    int yuvSwsSrcH = 0;
    AVPixelFormat yuvSwsSrcFmt = AV_PIX_FMT_NONE;
    AVPixelFormat yuvSwsDstFmt = AV_PIX_FMT_NONE;
    bool hasPendingFrame = false;

    ~VideoDecoderContext() {
        if (swsCtx != nullptr) {
            sws_freeContext(swsCtx);
        }
        if (yuvSwsCtx != nullptr) {
            sws_freeContext(yuvSwsCtx);
        }
        if (yuvStagingFrame != nullptr) {
            av_frame_free(&yuvStagingFrame);
        }
        if (frame != nullptr) {
            av_frame_free(&frame);
        }
        if (packet != nullptr) {
            av_packet_free(&packet);
        }
        if (codecCtx != nullptr) {
            avcodec_free_context(&codecCtx);
        }
    }
};

/** 描述平面 YUV 帧在 OpenGL ES 2 中的纹理上传参数与色度尺寸。 */
struct PlanarYuvLayout {
    int chromaWidth = 0;
    int chromaHeight = 0;
    bool is16BitLe = false;
    bool isFullRangeFormat = false;
    float bitDepthMax = 255.0f;
};

/** 将配置枚举整数转换为 FFmpeg AVDiscard 策略。 */
AVDiscard toAvDiscard(jint mode) {
    switch (mode) {
        case 0:
            return AVDISCARD_NONE;
        case 1:
            return AVDISCARD_NONREF;
        case 2:
            return AVDISCARD_BIDIR;
        case 3:
            return AVDISCARD_NONKEY;
        case 4:
            return AVDISCARD_ALL;
        default:
            return AVDISCARD_DEFAULT;
    }
}

/** 将 Java 字节数组拷贝到带 FFmpeg 尾部安全填充的 AVCodecContext extradata。 */
bool assignExtraData(JNIEnv* env, AVCodecContext* ctx, jbyteArray extraData) {
    if (extraData == nullptr) {
        return true;
    }
    const jsize length = env->GetArrayLength(extraData);
    if (length <= 0) {
        return true;
    }
    auto* buffer = static_cast<uint8_t*>(
        av_mallocz(static_cast<size_t>(length) + AV_INPUT_BUFFER_PADDING_SIZE));
    if (buffer == nullptr) {
        return false;
    }
    env->GetByteArrayRegion(extraData, 0, length, reinterpret_cast<jbyte*>(buffer));
    ctx->extradata = buffer;
    ctx->extradata_size = static_cast<int>(length);
    return true;
}

/** 返回当前音频上下文单个样本占用的字节数（32-bit Float 为 4，16-bit PCM 为 2）。 */
inline int outputBytesPerSample(const AudioDecoderContext* ctx) {
    return ctx->outputFloat ? kPcmFloatBytesPerSample : kPcm16BytesPerSample;
}

/** 计算累加缓冲扩容目标容量，防止 32/64 位整数乘法或加法回绕及超限内存分配。 */
bool computeSafeAccumTargetSize(
    size_t currentOffset,
    int maxOutSamples,
    int channels,
    int bytesPerSample,
    size_t& outTargetSize) {
    if (maxOutSamples <= 0 || channels <= 0 || bytesPerSample <= 0) {
        return false;
    }
    const uint64_t sampleBytes = static_cast<uint64_t>(channels) * static_cast<uint64_t>(bytesPerSample);
    const uint64_t neededBytes = static_cast<uint64_t>(maxOutSamples) * sampleBytes;
    if (neededBytes > kMaxAudioAccumBytes || currentOffset > kMaxAudioAccumBytes - static_cast<size_t>(neededBytes)) {
        return false;
    }
    outTargetSize = currentOffset + static_cast<size_t>(neededBytes);
    return true;
}

/** 将当前音频解码上下文确认的采样率、声道数与浮点标识统一回填至 Kotlin 数组。 */
void fillAudioFormatInfo(JNIEnv* env, const AudioDecoderContext* ctx, jintArray outFormatInfo) {
    if (outFormatInfo == nullptr) {
        return;
    }
    const jsize infoLen = env->GetArrayLength(outFormatInfo);
    if (infoLen >= 3) {
        const jint info[3] = {ctx->outSampleRate, ctx->outChannels, ctx->outputFloat ? 1 : 0};
        env->SetIntArrayRegion(outFormatInfo, 0, 3, info);
    } else if (infoLen >= 2) {
        const jint info[2] = {ctx->outSampleRate, ctx->outChannels};
        env->SetIntArrayRegion(outFormatInfo, 0, 2, info);
    }
}

/** 确保重采样上下文匹配当前解码帧的采样率、声道布局、浮点输出与 ITU-R BS.775 下混配置。 */
bool ensureAudioResampler(AudioDecoderContext* ctx, const AVFrame* frame) {
    const int inChannels = frame->ch_layout.nb_channels > 0
                               ? frame->ch_layout.nb_channels
                               : ctx->codecCtx->ch_layout.nb_channels;
    const int inSampleRate = frame->sample_rate > 0 ? frame->sample_rate : ctx->codecCtx->sample_rate;
    const auto inFormat = static_cast<AVSampleFormat>(frame->format);
    if (inChannels <= 0 || inSampleRate <= 0 || inFormat == AV_SAMPLE_FMT_NONE) {
        return false;
    }
    if (ctx->swrCtx != nullptr && ctx->configuredInSampleRate == inSampleRate &&
        ctx->configuredInFormat == inFormat && ctx->configuredInChannels == inChannels) {
        return true;
    }
    if (ctx->swrCtx != nullptr) {
        swr_free(&ctx->swrCtx);
    }

    AVChannelLayout inLayout{};
    if (frame->ch_layout.nb_channels > 0) {
        av_channel_layout_copy(&inLayout, &frame->ch_layout);
    } else {
        av_channel_layout_default(&inLayout, inChannels);
    }

    // 显式要求立体声下混，或声道数超过 Android AudioTrack 常见上限（8 声道）时，按 ITU-R BS.775 下混到立体声
    const bool shouldDownmix = (ctx->downmixToStereo && inChannels > 2) || inChannels > kMaxPassthroughChannels;
    const int targetChannels = shouldDownmix ? 2 : inChannels;
    const AVSampleFormat targetSampleFmt = ctx->outputFloat ? AV_SAMPLE_FMT_FLT : AV_SAMPLE_FMT_S16;

    AVChannelLayout outLayout{};
    av_channel_layout_default(&outLayout, targetChannels);

    SwrContext* swr = nullptr;
    const int ret = swr_alloc_set_opts2(
        &swr,
        &outLayout,
        targetSampleFmt,
        inSampleRate,
        &inLayout,
        inFormat,
        inSampleRate,
        0,
        nullptr);
    av_channel_layout_uninit(&inLayout);
    av_channel_layout_uninit(&outLayout);
    if (ret < 0 || swr == nullptr) {
        return false;
    }
    if (shouldDownmix) {
        av_opt_set_double(swr, "center_mix_level", kItuCenterMixLevel, 0);
        av_opt_set_double(swr, "surround_mix_level", kItuSurroundMixLevel, 0);
        av_opt_set_double(swr, "lfe_mix_level", kItuLfeMixLevel, 0);
        av_opt_set_double(swr, "rematrix_maxval", kItuRematrixMaxval, 0);
    }
    if (swr_init(swr) < 0) {
        swr_free(&swr);
        return false;
    }
    ctx->swrCtx = swr;
    ctx->configuredInSampleRate = inSampleRate;
    ctx->configuredInFormat = inFormat;
    ctx->configuredInChannels = inChannels;
    ctx->outSampleRate = inSampleRate;
    ctx->outChannels = targetChannels;
    return true;
}

/** 识别支持零拷贝上传至 OpenGL ES 2 的三平面 YUV 像素格式并计算色度平面尺寸。 */
bool describePlanarYuvFormat(AVPixelFormat fmt, int width, int height, PlanarYuvLayout& out) {
    switch (fmt) {
        case AV_PIX_FMT_YUV420P:
            out = {(width + 1) / 2, (height + 1) / 2, false, false, 255.0f};
            return true;
        case AV_PIX_FMT_YUVJ420P:
            out = {(width + 1) / 2, (height + 1) / 2, false, true, 255.0f};
            return true;
        case AV_PIX_FMT_YUV422P:
            out = {(width + 1) / 2, height, false, false, 255.0f};
            return true;
        case AV_PIX_FMT_YUVJ422P:
            out = {(width + 1) / 2, height, false, true, 255.0f};
            return true;
        case AV_PIX_FMT_YUV444P:
            out = {width, height, false, false, 255.0f};
            return true;
        case AV_PIX_FMT_YUVJ444P:
            out = {width, height, false, true, 255.0f};
            return true;
        case AV_PIX_FMT_YUV420P10LE:
            out = {(width + 1) / 2, (height + 1) / 2, true, false, 1023.0f};
            return true;
        case AV_PIX_FMT_YUV422P10LE:
            out = {(width + 1) / 2, height, true, false, 1023.0f};
            return true;
        case AV_PIX_FMT_YUV444P10LE:
            out = {width, height, true, false, 1023.0f};
            return true;
        case AV_PIX_FMT_YUV420P12LE:
            out = {(width + 1) / 2, (height + 1) / 2, true, false, 4095.0f};
            return true;
        case AV_PIX_FMT_YUV422P12LE:
            out = {(width + 1) / 2, height, true, false, 4095.0f};
            return true;
        case AV_PIX_FMT_YUV444P12LE:
            out = {width, height, true, false, 4095.0f};
            return true;
        default:
            return false;
    }
}

/** 将视频帧的传递函数映射为着色器约定的枚举浮点值（0=SDR, 1=PQ, 2=HLG）。 */
float resolveTransferCode(const AVFrame* frame) {
    if (frame->color_trc == AVCOL_TRC_SMPTE2084) {
        return kTransferPq;
    }
    if (frame->color_trc == AVCOL_TRC_ARIB_STD_B67) {
        return kTransferHlg;
    }
    return kTransferSdr;
}

/** 将视频帧的色彩矩阵映射为着色器约定的枚举浮点值（0=BT.601, 1=BT.709, 2=BT.2020）。 */
float resolveColorMatrixCode(const AVFrame* frame, float transferCode) {
    switch (frame->colorspace) {
        case AVCOL_SPC_BT2020_NCL:
        case AVCOL_SPC_BT2020_CL:
            return kColorMatrixBt2020;
        case AVCOL_SPC_BT709:
            return kColorMatrixBt709;
        case AVCOL_SPC_BT470BG:
        case AVCOL_SPC_SMPTE170M:
        case AVCOL_SPC_SMPTE240M:
        case AVCOL_SPC_FCC:
            return kColorMatrixBt601;
        default:
            if (transferCode != kTransferSdr) {
                return kColorMatrixBt2020;
            }
            return (frame->width >= 1280 || frame->height >= 720) ? kColorMatrixBt709 : kColorMatrixBt601;
    }
}

/** 检查三平面 YUV 帧的内存指针与行步长是否满足零拷贝纹理上传前提。 */
bool canUploadPlanarFrameDirectly(const AVFrame* frame, const PlanarYuvLayout& layout) {
    if (frame->data[0] == nullptr || frame->data[1] == nullptr || frame->data[2] == nullptr) {
        return false;
    }
    if (frame->linesize[0] <= 0 || frame->linesize[1] <= 0 || frame->linesize[2] <= 0) {
        return false;
    }
    // 着色器共享单个 validRatioUV 参数，因此要求 U/V 两个色度平面行步长一致
    if (frame->linesize[1] != frame->linesize[2]) {
        return false;
    }
    const int bytesPerTexel = layout.is16BitLe ? 2 : 1;
    if (layout.is16BitLe && ((frame->linesize[0] % 2) != 0 || (frame->linesize[1] % 2) != 0)) {
        return false;
    }
    const int texWidthY = frame->linesize[0] / bytesPerTexel;
    const int texWidthUV = frame->linesize[1] / bytesPerTexel;
    return texWidthY >= frame->width && texWidthUV >= layout.chromaWidth;
}

/** 将非常规像素格式或异常行步长的帧通过 sws_scale 转为标准三平面 YUV 暂存帧。 */
const AVFrame* convertFrameToStagingYuv(VideoDecoderContext* ctx, const AVFrame* src, PlanarYuvLayout& outLayout) {
    const int width = src->width;
    const int height = src->height;
    const auto srcFmt = static_cast<AVPixelFormat>(src->format);
    const AVPixFmtDescriptor* desc = av_pix_fmt_desc_get(srcFmt);
    const bool highBitDepth = desc != nullptr && desc->nb_components > 0 && desc->comp[0].depth > 8;
    const AVPixelFormat dstFmt = highBitDepth ? AV_PIX_FMT_YUV420P10LE : AV_PIX_FMT_YUV420P;

    if (ctx->yuvSwsCtx == nullptr || ctx->yuvSwsSrcW != width || ctx->yuvSwsSrcH != height ||
        ctx->yuvSwsSrcFmt != srcFmt || ctx->yuvSwsDstFmt != dstFmt) {
        if (ctx->yuvSwsCtx != nullptr) {
            sws_freeContext(ctx->yuvSwsCtx);
        }
        ctx->yuvSwsCtx = sws_getContext(
            width,
            height,
            srcFmt,
            width,
            height,
            dstFmt,
            SWS_FAST_BILINEAR,
            nullptr,
            nullptr,
            nullptr);
        ctx->yuvSwsSrcW = width;
        ctx->yuvSwsSrcH = height;
        ctx->yuvSwsSrcFmt = srcFmt;
        ctx->yuvSwsDstFmt = dstFmt;
    }
    if (ctx->yuvSwsCtx == nullptr) {
        return nullptr;
    }

    if (ctx->yuvStagingFrame == nullptr) {
        ctx->yuvStagingFrame = av_frame_alloc();
        if (ctx->yuvStagingFrame == nullptr) {
            return nullptr;
        }
    }
    if (ctx->yuvStagingFrame->width != width || ctx->yuvStagingFrame->height != height ||
        ctx->yuvStagingFrame->format != dstFmt || ctx->yuvStagingFrame->data[0] == nullptr) {
        av_frame_unref(ctx->yuvStagingFrame);
        ctx->yuvStagingFrame->width = width;
        ctx->yuvStagingFrame->height = height;
        ctx->yuvStagingFrame->format = dstFmt;
        if (av_frame_get_buffer(ctx->yuvStagingFrame, 32) < 0) {
            return nullptr;
        }
    }
    if (av_frame_make_writable(ctx->yuvStagingFrame) < 0) {
        return nullptr;
    }
    sws_scale(
        ctx->yuvSwsCtx,
        src->data,
        src->linesize,
        0,
        height,
        ctx->yuvStagingFrame->data,
        ctx->yuvStagingFrame->linesize);

    const bool srcIsRgbOrPal =
        desc != nullptr && ((desc->flags & AV_PIX_FMT_FLAG_RGB) != 0 || (desc->flags & AV_PIX_FMT_FLAG_PAL) != 0);
    const bool srcIsYuvJ = srcFmt == AV_PIX_FMT_YUVJ420P || srcFmt == AV_PIX_FMT_YUVJ422P || srcFmt == AV_PIX_FMT_YUVJ444P;
    if (srcIsRgbOrPal) {
        // sws_scale 默认将 RGB/BGR/PAL8 转为 BT.601 Limited Range YUV
        ctx->yuvStagingFrame->colorspace = AVCOL_SPC_BT470BG;
        ctx->yuvStagingFrame->color_range = AVCOL_RANGE_MPEG;
        ctx->yuvStagingFrame->color_trc = AVCOL_TRC_UNSPECIFIED;
    } else if (srcIsYuvJ) {
        // sws_scale 将 YUVJ* 转为标准 YUV420P 时自动从 JPEG Full Range 映射至 MPEG Limited Range
        ctx->yuvStagingFrame->colorspace = src->colorspace;
        ctx->yuvStagingFrame->color_range = AVCOL_RANGE_MPEG;
        ctx->yuvStagingFrame->color_trc = src->color_trc;
    } else {
        ctx->yuvStagingFrame->colorspace = src->colorspace;
        ctx->yuvStagingFrame->color_range = src->color_range;
        ctx->yuvStagingFrame->color_trc = src->color_trc;
    }
    if (!describePlanarYuvFormat(dstFmt, width, height, outLayout) ||
        !canUploadPlanarFrameDirectly(ctx->yuvStagingFrame, outLayout)) {
        return nullptr;
    }
    return ctx->yuvStagingFrame;
}

/** 将线性通道值按 sRGB/BT.709 OETF 转为 0..255 字节。 */
inline uint8_t linearToSrgbByte(float linear) {
    const float clamped = std::clamp(linear, 0.0f, 1.0f);
    const float encoded = clamped <= 0.0031308f
                              ? 12.92f * clamped
                              : 1.055f * std::pow(clamped, 1.0f / 2.4f) - 0.055f;
    return static_cast<uint8_t>(std::clamp(encoded * 255.0f + 0.5f, 0.0f, 255.0f));
}

/** 计算 ST.2084 PQ 逆电光传递函数（输出归一化至 10000 nits / 203 nits SDR 参考白）。 */
inline float pqToLinearSdrUnits(float pq) {
    constexpr float kM1 = 0.1593017578125f;
    constexpr float kM2 = 78.84375f;
    constexpr float kC1 = 0.8359375f;
    constexpr float kC2 = 18.8515625f;
    constexpr float kC3 = 18.6875f;
    const float v = std::clamp(pq, 0.0f, 1.0f);
    const float vp = std::pow(v, 1.0f / kM2);
    const float num = std::max(vp - kC1, 0.0f);
    const float den = kC2 - kC3 * vp;
    if (den <= 1e-6f) {
        return 10000.0f / 203.0f;
    }
    const float linear = std::pow(num / den, 1.0f / kM1);
    return linear * (10000.0f / 203.0f);
}

/** 计算 HLG 逆传递函数，返回近似 SDR 参考白归一化的线性亮度。 */
inline float hlgToLinearSdrUnits(float e) {
    constexpr float kA = 0.17883277f;
    constexpr float kB = 0.28466892f;
    constexpr float kC = 0.55991073f;
    const float v = std::clamp(e, 0.0f, 1.0f);
    const float scene = v <= 0.5f ? (v * v) / 3.0f : (std::exp((v - kC) / kA) + kB) / 12.0f;
    return scene * 4.0f;
}

/** 构造 10-bit PQ/HLG 到线性光的 1024 项查找表，避免逐像素 pow 调用。 */
const std::vector<float>& hdrEotfLut(bool isHlg) {
    static const std::vector<float> pqLut = [] {
        std::vector<float> lut(1024);
        for (int i = 0; i < 1024; ++i) {
            lut[i] = pqToLinearSdrUnits(static_cast<float>(i) / 1023.0f);
        }
        return lut;
    }();
    static const std::vector<float> hlgLut = [] {
        std::vector<float> lut(1024);
        for (int i = 0; i < 1024; ++i) {
            lut[i] = hlgToLinearSdrUnits(static_cast<float>(i) / 1023.0f);
        }
        return lut;
    }();
    return isHlg ? hlgLut : pqLut;
}

/** 将 10-bit BT.2020 PQ/HLG 的 YUV420P10LE 帧执行色调映射并写入 RGBA8888 缓冲区。 */
bool renderHdr10P10ToRgba(const AVFrame* frame, uint8_t* dstData, int dstStrideBytes) {
    if (frame->format != AV_PIX_FMT_YUV420P10LE) {
        return false;
    }
    const int width = frame->width;
    const int height = frame->height;
    const bool isHlg = frame->color_trc == AVCOL_TRC_ARIB_STD_B67;
    const bool fullRange = frame->color_range == AVCOL_RANGE_JPEG;
    const auto& eotfLut = hdrEotfLut(isHlg);

    const float yOffset = fullRange ? 0.0f : 64.0f;
    const float yScale = fullRange ? (1.0f / 1023.0f) : (1.0f / 876.0f);
    const float cScale = fullRange ? (1.0f / 1023.0f) : (1.0f / 896.0f);

    // BT.2020 NCL YCbCr -> RGB 矩阵系数
    constexpr float kCrToR = 1.4746f;
    constexpr float kCbToG = -0.16455312684366f;
    constexpr float kCrToG = -0.57135312684366f;
    constexpr float kCbToB = 1.8814f;

    for (int y = 0; y < height; ++y) {
        const auto* yRow = reinterpret_cast<const uint16_t*>(frame->data[0] + y * frame->linesize[0]);
        const auto* uRow = reinterpret_cast<const uint16_t*>(frame->data[1] + (y >> 1) * frame->linesize[1]);
        const auto* vRow = reinterpret_cast<const uint16_t*>(frame->data[2] + (y >> 1) * frame->linesize[2]);
        uint8_t* outRow = dstData + y * dstStrideBytes;

        for (int x = 0; x < width; ++x) {
            const float yf = std::clamp((static_cast<float>(yRow[x]) - yOffset) * yScale, 0.0f, 1.0f);
            const float cb = (static_cast<float>(uRow[x >> 1]) - 512.0f) * cScale;
            const float cr = (static_cast<float>(vRow[x >> 1]) - 512.0f) * cScale;

            const int rIdx = static_cast<int>(std::clamp(yf + kCrToR * cr, 0.0f, 1.0f) * 1023.0f + 0.5f);
            const int gIdx = static_cast<int>(std::clamp(yf + kCbToG * cb + kCrToG * cr, 0.0f, 1.0f) * 1023.0f + 0.5f);
            const int bIdx = static_cast<int>(std::clamp(yf + kCbToB * cb, 0.0f, 1.0f) * 1023.0f + 0.5f);

            const float r2020 = eotfLut[rIdx];
            const float g2020 = eotfLut[gIdx];
            const float b2020 = eotfLut[bIdx];

            // BT.2020 线性光 -> BT.709 线性光色域矩阵
            float r709 = 1.660491f * r2020 - 0.587641f * g2020 - 0.072850f * b2020;
            float g709 = -0.124550f * r2020 + 1.132900f * g2020 - 0.008349f * b2020;
            float b709 = -0.018151f * r2020 - 0.100579f * g2020 + 1.118730f * b2020;
            r709 = std::max(r709, 0.0f);
            g709 = std::max(g709, 0.0f);
            b709 = std::max(b709, 0.0f);

            // 按亮度做 Reinhard 扩展色调映射，保持色相稳定
            const float luma = 0.2126f * r709 + 0.7152f * g709 + 0.0722f * b709;
            const float scale = luma > 1e-6f ? (1.0f / (1.0f + luma)) : 1.0f;
            outRow[x * 4 + 0] = linearToSrgbByte(r709 * scale);
            outRow[x * 4 + 1] = linearToSrgbByte(g709 * scale);
            outRow[x * 4 + 2] = linearToSrgbByte(b709 * scale);
            outRow[x * 4 + 3] = 255;
        }
    }
    return true;
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeGetVersion(
    JNIEnv* env,
    jobject /* thiz */) {
    return env->NewStringUTF(AV_STRINGIFY(LIBAVCODEC_VERSION));
}

JNIEXPORT jboolean JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeHasDecoder(
    JNIEnv* env,
    jobject /* thiz */,
    jstring codecName) {
    if (codecName == nullptr) {
        return JNI_FALSE;
    }
    const char* name = env->GetStringUTFChars(codecName, nullptr);
    const AVCodec* codec = avcodec_find_decoder_by_name(name);
    env->ReleaseStringUTFChars(codecName, name);
    return codec != nullptr ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeInitAudioDecoder(
    JNIEnv* env,
    jobject /* thiz */,
    jstring codecName,
    jint sampleRate,
    jint channelCount,
    jbyteArray extraData,
    jboolean outputFloat,
    jboolean downmixToStereo) {
    if (codecName == nullptr) {
        return 0;
    }
    const char* name = env->GetStringUTFChars(codecName, nullptr);
    const AVCodec* codec = avcodec_find_decoder_by_name(name);
    env->ReleaseStringUTFChars(codecName, name);
    if (codec == nullptr) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "未找到音频解码器");
        return 0;
    }

    auto* ctx = new AudioDecoderContext();
    ctx->outputFloat = (outputFloat == JNI_TRUE);
    ctx->downmixToStereo = (downmixToStereo == JNI_TRUE);
    ctx->codecCtx = avcodec_alloc_context3(codec);
    ctx->packet = av_packet_alloc();
    ctx->frame = av_frame_alloc();
    if (ctx->codecCtx == nullptr || ctx->packet == nullptr || ctx->frame == nullptr) {
        delete ctx;
        return 0;
    }

    if (sampleRate > 0) {
        ctx->codecCtx->sample_rate = sampleRate;
    }
    if (channelCount > 0) {
        av_channel_layout_default(&ctx->codecCtx->ch_layout, channelCount);
    }
    if (!assignExtraData(env, ctx->codecCtx, extraData)) {
        delete ctx;
        return 0;
    }
    sanitizeDav1dArm64CpuFlagsOnce();
    if (avcodec_open2(ctx->codecCtx, codec, nullptr) < 0) {
        delete ctx;
        return 0;
    }
    const int resolvedChannels =
        ctx->codecCtx->ch_layout.nb_channels > 0 ? ctx->codecCtx->ch_layout.nb_channels : channelCount;
    const bool willDownmix = (ctx->downmixToStereo && resolvedChannels > 2) || resolvedChannels > kMaxPassthroughChannels;
    ctx->outSampleRate = ctx->codecCtx->sample_rate > 0 ? ctx->codecCtx->sample_rate : sampleRate;
    ctx->outChannels = willDownmix ? 2 : resolvedChannels;
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeDecodeAudioPacket(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject inputBuffer,
    jint inputSize,
    jintArray outFormatInfo) {
    auto* ctx = reinterpret_cast<AudioDecoderContext*>(handle);
    if (ctx == nullptr || ctx->codecCtx == nullptr) {
        return -1;
    }

    ctx->pcmAccumBuffer.clear();
    av_packet_unref(ctx->packet);
    const bool isDrain = (inputBuffer == nullptr || inputSize <= 0);
    if (!isDrain) {
        auto* inBytes = static_cast<uint8_t*>(env->GetDirectBufferAddress(inputBuffer));
        if (inBytes == nullptr) {
            return -1;
        }
        ctx->packet->data = inBytes;
        ctx->packet->size = inputSize;
        const int sendRet = avcodec_send_packet(ctx->codecCtx, ctx->packet);
        if (sendRet < 0 && sendRet != AVERROR(EAGAIN)) {
            if (sendRet == AVERROR_EOF) {
                fillAudioFormatInfo(env, ctx, outFormatInfo);
                return 0;
            }
            return -2;
        }
    } else {
        avcodec_send_packet(ctx->codecCtx, nullptr);
    }

    while (true) {
        const int recvRet = avcodec_receive_frame(ctx->codecCtx, ctx->frame);
        if (recvRet == AVERROR(EAGAIN) || recvRet == AVERROR_EOF) {
            break;
        }
        if (recvRet < 0) {
            ctx->pcmAccumBuffer.clear();
            return -3;
        }
        if (!ensureAudioResampler(ctx, ctx->frame)) {
            av_frame_unref(ctx->frame);
            ctx->pcmAccumBuffer.clear();
            return -4;
        }
        const int bytesPerSample = outputBytesPerSample(ctx);
        const int estimatedSamples = swr_get_out_samples(ctx->swrCtx, ctx->frame->nb_samples);
        const int maxOutSamples = std::max(estimatedSamples, ctx->frame->nb_samples) + kResamplerGuardSamples;
        if (maxOutSamples <= 0 || ctx->outChannels <= 0) {
            av_frame_unref(ctx->frame);
            continue;
        }
        const size_t offset = ctx->pcmAccumBuffer.size();
        size_t targetSize = 0;
        if (!computeSafeAccumTargetSize(offset, maxOutSamples, ctx->outChannels, bytesPerSample, targetSize)) {
            av_frame_unref(ctx->frame);
            ctx->pcmAccumBuffer.clear();
            return -6;
        }
        ctx->pcmAccumBuffer.resize(targetSize);

        uint8_t* dstPlanes[1] = {ctx->pcmAccumBuffer.data() + offset};
        const int converted = swr_convert(
            ctx->swrCtx,
            dstPlanes,
            maxOutSamples,
            const_cast<const uint8_t**>(ctx->frame->extended_data),
            ctx->frame->nb_samples);
        av_frame_unref(ctx->frame);
        if (converted < 0) {
            ctx->pcmAccumBuffer.clear();
            return -5;
        }
        const size_t actualBytes =
            static_cast<size_t>(converted) * static_cast<size_t>(ctx->outChannels) * static_cast<size_t>(bytesPerSample);
        ctx->pcmAccumBuffer.resize(offset + actualBytes);
    }

    // 流末尾冲刷重采样器内部残留延迟样本
    if (isDrain && ctx->swrCtx != nullptr && ctx->outChannels > 0) {
        const int pendingSamples = swr_get_out_samples(ctx->swrCtx, 0);
        if (pendingSamples > 0) {
            const int bytesPerSample = outputBytesPerSample(ctx);
            const int maxOutSamples = pendingSamples + kResamplerGuardSamples;
            const size_t offset = ctx->pcmAccumBuffer.size();
            size_t targetSize = 0;
            if (!computeSafeAccumTargetSize(offset, maxOutSamples, ctx->outChannels, bytesPerSample, targetSize)) {
                ctx->pcmAccumBuffer.clear();
                return -6;
            }
            ctx->pcmAccumBuffer.resize(targetSize);
            uint8_t* dstPlanes[1] = {ctx->pcmAccumBuffer.data() + offset};
            const int flushed = swr_convert(ctx->swrCtx, dstPlanes, maxOutSamples, nullptr, 0);
            if (flushed > 0) {
                const size_t actualBytes =
                    static_cast<size_t>(flushed) * static_cast<size_t>(ctx->outChannels) * static_cast<size_t>(bytesPerSample);
                ctx->pcmAccumBuffer.resize(offset + actualBytes);
            } else {
                ctx->pcmAccumBuffer.resize(offset);
            }
        }
    }

    fillAudioFormatInfo(env, ctx, outFormatInfo);
    return static_cast<jint>(ctx->pcmAccumBuffer.size());
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeCopyDecodedAudio(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject outputBuffer,
    jint byteCount) {
    auto* ctx = reinterpret_cast<AudioDecoderContext*>(handle);
    if (ctx == nullptr || outputBuffer == nullptr || byteCount <= 0) {
        return -1;
    }
    auto* outBytes = static_cast<uint8_t*>(env->GetDirectBufferAddress(outputBuffer));
    const jlong outCapacity = env->GetDirectBufferCapacity(outputBuffer);
    if (outBytes == nullptr || outCapacity <= 0) {
        return -1;
    }
    const size_t toCopy = std::min(
        {static_cast<size_t>(byteCount), ctx->pcmAccumBuffer.size(), static_cast<size_t>(outCapacity)});
    if (toCopy > 0) {
        std::memcpy(outBytes, ctx->pcmAccumBuffer.data(), toCopy);
    }
    ctx->pcmAccumBuffer.clear();
    return static_cast<jint>(toCopy);
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeFlushAudioDecoder(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<AudioDecoderContext*>(handle);
    if (ctx != nullptr) {
        ctx->pcmAccumBuffer.clear();
        if (ctx->swrCtx != nullptr) {
            swr_free(&ctx->swrCtx);
            ctx->configuredInSampleRate = 0;
            ctx->configuredInFormat = AV_SAMPLE_FMT_NONE;
            ctx->configuredInChannels = 0;
        }
        if (ctx->codecCtx != nullptr) {
            avcodec_flush_buffers(ctx->codecCtx);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeReleaseAudioDecoder(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<AudioDecoderContext*>(handle);
    delete ctx;
}

JNIEXPORT jlong JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeInitVideoDecoder(
    JNIEnv* env,
    jobject /* thiz */,
    jstring codecName,
    jint width,
    jint height,
    jint threadCount,
    jint skipLoopFilter,
    jint skipFrame,
    jint skipIdct,
    jbyteArray extraData) {
    if (codecName == nullptr) {
        return 0;
    }
    const char* name = env->GetStringUTFChars(codecName, nullptr);
    const AVCodec* codec = avcodec_find_decoder_by_name(name);
    env->ReleaseStringUTFChars(codecName, name);
    if (codec == nullptr) {
        __android_log_print(ANDROID_LOG_WARN, kLogTag, "未找到视频解码器");
        return 0;
    }

    auto* ctx = new VideoDecoderContext();
    ctx->codecCtx = avcodec_alloc_context3(codec);
    ctx->packet = av_packet_alloc();
    ctx->frame = av_frame_alloc();
    if (ctx->codecCtx == nullptr || ctx->packet == nullptr || ctx->frame == nullptr) {
        delete ctx;
        return 0;
    }

    ctx->codecCtx->width = width;
    ctx->codecCtx->height = height;
    ctx->codecCtx->thread_count = std::max(1, static_cast<int>(threadCount));
    ctx->codecCtx->thread_type = FF_THREAD_SLICE | FF_THREAD_FRAME;
    ctx->codecCtx->skip_loop_filter = toAvDiscard(skipLoopFilter);
    ctx->codecCtx->skip_frame = toAvDiscard(skipFrame);
    ctx->codecCtx->skip_idct = toAvDiscard(skipIdct);

    if (!assignExtraData(env, ctx->codecCtx, extraData)) {
        delete ctx;
        return 0;
    }
    sanitizeDav1dArm64CpuFlagsOnce();
    if (avcodec_open2(ctx->codecCtx, codec, nullptr) < 0) {
        delete ctx;
        return 0;
    }
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeSendVideoPacket(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject inputBuffer,
    jint inputSize,
    jlong ptsUs,
    jboolean isEndOfStream) {
    auto* ctx = reinterpret_cast<VideoDecoderContext*>(handle);
    if (ctx == nullptr || ctx->codecCtx == nullptr) {
        return -1;
    }
    if (isEndOfStream == JNI_TRUE) {
        return avcodec_send_packet(ctx->codecCtx, nullptr);
    }
    if (inputBuffer == nullptr || inputSize <= 0) {
        return 0;
    }
    auto* data = static_cast<uint8_t*>(env->GetDirectBufferAddress(inputBuffer));
    if (data == nullptr) {
        return -1;
    }
    av_packet_unref(ctx->packet);
    ctx->packet->data = data;
    ctx->packet->size = inputSize;
    ctx->packet->pts = ptsUs;
    ctx->packet->dts = AV_NOPTS_VALUE;
    const int ret = avcodec_send_packet(ctx->codecCtx, ctx->packet);
    if (ret == AVERROR(EAGAIN)) {
        return 1;
    }
    return ret;
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeReceiveVideoFrame(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jlongArray outMeta) {
    auto* ctx = reinterpret_cast<VideoDecoderContext*>(handle);
    if (ctx == nullptr || ctx->codecCtx == nullptr) {
        return -1;
    }
    if (ctx->hasPendingFrame) {
        av_frame_unref(ctx->frame);
        ctx->hasPendingFrame = false;
    }
    const int ret = avcodec_receive_frame(ctx->codecCtx, ctx->frame);
    if (ret == AVERROR(EAGAIN)) {
        return 0;
    }
    if (ret == AVERROR_EOF) {
        return 2;
    }
    if (ret < 0) {
        return -2;
    }
    ctx->hasPendingFrame = true;
    if (outMeta != nullptr && env->GetArrayLength(outMeta) >= 6) {
        const bool isHdr = ctx->frame->color_trc == AVCOL_TRC_SMPTE2084 ||
                           ctx->frame->color_trc == AVCOL_TRC_ARIB_STD_B67;
        const int sarNum = ctx->frame->sample_aspect_ratio.num > 0 ? ctx->frame->sample_aspect_ratio.num : 1;
        const int sarDen = ctx->frame->sample_aspect_ratio.den > 0 ? ctx->frame->sample_aspect_ratio.den : 1;
        const int64_t pts = ctx->frame->best_effort_timestamp != AV_NOPTS_VALUE
                                ? ctx->frame->best_effort_timestamp
                                : ctx->frame->pts;
        jlong meta[6] = {
            pts,
            static_cast<jlong>(ctx->frame->width),
            static_cast<jlong>(ctx->frame->height),
            static_cast<jlong>(sarNum),
            static_cast<jlong>(sarDen),
            isHdr ? 1L : 0L,
        };
        env->SetLongArrayRegion(outMeta, 0, 6, meta);
    }
    return 1;
}

JNIEXPORT jboolean JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativePrepareVideoFrameYuvPlanes(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobjectArray outPlaneBuffers,
    jintArray outPlaneInfo,
    jfloatArray outParams) {
    auto* ctx = reinterpret_cast<VideoDecoderContext*>(handle);
    if (ctx == nullptr || !ctx->hasPendingFrame || ctx->frame == nullptr) {
        return JNI_FALSE;
    }
    if (outPlaneBuffers == nullptr || outPlaneInfo == nullptr || outParams == nullptr) {
        return JNI_FALSE;
    }
    if (env->GetArrayLength(outPlaneBuffers) < 3 || env->GetArrayLength(outPlaneInfo) < kYuvPlaneInfoCount ||
        env->GetArrayLength(outParams) < kYuvParamCount) {
        return JNI_FALSE;
    }

    const int width = ctx->frame->width;
    const int height = ctx->frame->height;
    if (width <= 0 || height <= 0) {
        return JNI_FALSE;
    }

    PlanarYuvLayout layout{};
    const auto srcFmt = static_cast<AVPixelFormat>(ctx->frame->format);
    const AVFrame* activeFrame = nullptr;
    if (describePlanarYuvFormat(srcFmt, width, height, layout) && canUploadPlanarFrameDirectly(ctx->frame, layout)) {
        activeFrame = ctx->frame;
    } else {
        activeFrame = convertFrameToStagingYuv(ctx, ctx->frame, layout);
    }
    if (activeFrame == nullptr) {
        return JNI_FALSE;
    }

    const int bytesPerTexel = layout.is16BitLe ? 2 : 1;
    const int texWidthY = activeFrame->linesize[0] / bytesPerTexel;
    const int texWidthUV = activeFrame->linesize[1] / bytesPerTexel;
    const jlong yBytes = static_cast<jlong>(activeFrame->linesize[0]) * static_cast<jlong>(height);
    const jlong uBytes = static_cast<jlong>(activeFrame->linesize[1]) * static_cast<jlong>(layout.chromaHeight);
    const jlong vBytes = static_cast<jlong>(activeFrame->linesize[2]) * static_cast<jlong>(layout.chromaHeight);
    if (texWidthY <= 0 || texWidthUV <= 0 || yBytes <= 0 || uBytes <= 0 || vBytes <= 0) {
        return JNI_FALSE;
    }

    jobject yBuf = env->NewDirectByteBuffer(activeFrame->data[0], yBytes);
    jobject uBuf = env->NewDirectByteBuffer(activeFrame->data[1], uBytes);
    jobject vBuf = env->NewDirectByteBuffer(activeFrame->data[2], vBytes);
    if (yBuf == nullptr || uBuf == nullptr || vBuf == nullptr) {
        if (yBuf != nullptr) env->DeleteLocalRef(yBuf);
        if (uBuf != nullptr) env->DeleteLocalRef(uBuf);
        if (vBuf != nullptr) env->DeleteLocalRef(vBuf);
        return JNI_FALSE;
    }

    env->SetObjectArrayElement(outPlaneBuffers, 0, yBuf);
    env->SetObjectArrayElement(outPlaneBuffers, 1, uBuf);
    env->SetObjectArrayElement(outPlaneBuffers, 2, vBuf);
    env->DeleteLocalRef(yBuf);
    env->DeleteLocalRef(uBuf);
    env->DeleteLocalRef(vBuf);

    const jint planeInfo[kYuvPlaneInfoCount] = {
        texWidthY,
        height,
        texWidthUV,
        layout.chromaHeight,
        layout.is16BitLe ? 1 : 0,
    };
    env->SetIntArrayRegion(outPlaneInfo, 0, kYuvPlaneInfoCount, planeInfo);

    const float transferCode = resolveTransferCode(activeFrame);
    const float colorMatrixCode = resolveColorMatrixCode(activeFrame, transferCode);
    const bool isFullRange = layout.isFullRangeFormat || activeFrame->color_range == AVCOL_RANGE_JPEG;
    const jfloat params[kYuvParamCount] = {
        static_cast<float>(width) / static_cast<float>(texWidthY),
        static_cast<float>(layout.chromaWidth) / static_cast<float>(texWidthUV),
        layout.is16BitLe ? 1.0f : 0.0f,
        layout.bitDepthMax,
        colorMatrixCode,
        isFullRange ? 1.0f : 0.0f,
        transferCode,
        static_cast<float>(width),
        static_cast<float>(height),
        0.0f,
    };
    env->SetFloatArrayRegion(outParams, 0, kYuvParamCount, params);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeRenderVideoFrameToSurface(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject surface,
    jboolean toneMapHdrToSdr) {
    auto* ctx = reinterpret_cast<VideoDecoderContext*>(handle);
    if (ctx == nullptr || !ctx->hasPendingFrame || surface == nullptr) {
        return JNI_FALSE;
    }
    ANativeWindow* window = ANativeWindow_fromSurface(env, surface);
    if (window == nullptr) {
        return JNI_FALSE;
    }
    const int width = ctx->frame->width;
    const int height = ctx->frame->height;
    if (width <= 0 || height <= 0) {
        ANativeWindow_release(window);
        return JNI_FALSE;
    }

    ANativeWindow_setBuffersGeometry(window, width, height, WINDOW_FORMAT_RGBA_8888);
    ANativeWindow_Buffer buffer;
    if (ANativeWindow_lock(window, &buffer, nullptr) != 0) {
        ANativeWindow_release(window);
        return JNI_FALSE;
    }

    bool rendered = false;
    auto* dstBits = static_cast<uint8_t*>(buffer.bits);
    const int dstStrideBytes = buffer.stride * 4;
    const bool frameIsHdr = ctx->frame->color_trc == AVCOL_TRC_SMPTE2084 ||
                            ctx->frame->color_trc == AVCOL_TRC_ARIB_STD_B67;

    if (toneMapHdrToSdr == JNI_TRUE && frameIsHdr &&
        ctx->frame->format == AV_PIX_FMT_YUV420P10LE &&
        buffer.width >= width && buffer.height >= height) {
        rendered = renderHdr10P10ToRgba(ctx->frame, dstBits, dstStrideBytes);
    }

    if (!rendered) {
        const auto srcFmt = static_cast<AVPixelFormat>(ctx->frame->format);
        const int dstW = std::min(width, buffer.width);
        const int dstH = std::min(height, buffer.height);
        if (ctx->swsCtx == nullptr || ctx->swsSrcW != width || ctx->swsSrcH != height ||
            ctx->swsSrcFmt != srcFmt || ctx->swsDstW != dstW || ctx->swsDstH != dstH) {
            if (ctx->swsCtx != nullptr) {
                sws_freeContext(ctx->swsCtx);
            }
            ctx->swsCtx = sws_getContext(
                width,
                height,
                srcFmt,
                dstW,
                dstH,
                AV_PIX_FMT_RGBA,
                SWS_FAST_BILINEAR,
                nullptr,
                nullptr,
                nullptr);
            ctx->swsSrcW = width;
            ctx->swsSrcH = height;
            ctx->swsSrcFmt = srcFmt;
            ctx->swsDstW = dstW;
            ctx->swsDstH = dstH;
        }
        if (ctx->swsCtx != nullptr) {
            uint8_t* dstData[4] = {dstBits, nullptr, nullptr, nullptr};
            int dstLinesize[4] = {dstStrideBytes, 0, 0, 0};
            sws_scale(
                ctx->swsCtx,
                ctx->frame->data,
                ctx->frame->linesize,
                0,
                height,
                dstData,
                dstLinesize);
            rendered = true;
        }
    }

    ANativeWindow_unlockAndPost(window);
    ANativeWindow_release(window);
    av_frame_unref(ctx->frame);
    ctx->hasPendingFrame = false;
    return rendered ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeDropVideoFrame(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<VideoDecoderContext*>(handle);
    if (ctx != nullptr && ctx->hasPendingFrame) {
        av_frame_unref(ctx->frame);
        ctx->hasPendingFrame = false;
    }
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeFlushVideoDecoder(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<VideoDecoderContext*>(handle);
    if (ctx != nullptr && ctx->codecCtx != nullptr) {
        if (ctx->hasPendingFrame) {
            av_frame_unref(ctx->frame);
            ctx->hasPendingFrame = false;
        }
        avcodec_flush_buffers(ctx->codecCtx);
    }
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeReleaseVideoDecoder(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<VideoDecoderContext*>(handle);
    delete ctx;
}

} // extern "C"

namespace {

constexpr int kDemuxerIoBufferBytes = 32 * 1024;
constexpr int kAvioWhenceSet = 0;
constexpr int kAvioWhenceCur = 1;
constexpr int kAvioWhenceEnd = 2;
constexpr int kAvioWhenceSize = 3;

constexpr int kTrackTypeOther = 0;
constexpr int kTrackTypeVideo = 1;
constexpr int kTrackTypeAudio = 2;
constexpr int kTrackTypeText = 3;

constexpr int kPcmNone = 0;
constexpr int kPcmU8 = 1;
constexpr int kPcmS16Le = 2;
constexpr int kPcmS16Be = 3;
constexpr int kPcmS24Le = 4;
constexpr int kPcmS24Be = 5;
constexpr int kPcmS32Le = 6;
constexpr int kPcmS32Be = 7;
constexpr int kPcmF32Le = 8;

constexpr int kTrackMetaIntCount = 18;
constexpr int kColorSpaceUnset = 0;
constexpr int kColorSpaceBt709 = 1;
constexpr int kColorSpaceBt601 = 2;
constexpr int kColorSpaceBt2020 = 3;

constexpr int kColorRangeUnset = 0;
constexpr int kColorRangeLimited = 1;
constexpr int kColorRangeFull = 2;

constexpr int kColorTransferUnset = 0;
constexpr int kColorTransferSdr = 1;
constexpr int kColorTransferSt2084 = 2;
constexpr int kColorTransferHlg = 3;
constexpr int kColorTransferLinear = 4;
constexpr int kColorTransferSrgb = 5;
constexpr int kColorTransferGamma22 = 6;

constexpr int kHdrStaticInfoBytes = 25;
constexpr double kCtaChromaticityScale = 50000.0;
constexpr double kCtaMinLuminanceScale = 10000.0;

/** 解复用器原生会话，管理自定义 AVIOContext、AVFormatContext、可选比特流滤镜与 JNI 回调引用。 */
struct DemuxerContext {
    JavaVM* vm = nullptr;
    jobject callbackRef = nullptr;
    jbyteArray ioArrayRef = nullptr;
    jmethodID readMethod = nullptr;
    jmethodID seekMethod = nullptr;
    AVIOContext* avioCtx = nullptr;
    AVFormatContext* fmtCtx = nullptr;
    AVPacket* packet = nullptr;
    AVPacket* filteredPacket = nullptr;
    std::vector<AVBSFContext*> bsfs;
    int pendingBsfStream = -1;

    void release(JNIEnv* env) {
        for (AVBSFContext*& bsf : bsfs) {
            if (bsf != nullptr) {
                av_bsf_free(&bsf);
            }
        }
        bsfs.clear();
        if (filteredPacket != nullptr) {
            av_packet_free(&filteredPacket);
        }
        if (packet != nullptr) {
            av_packet_free(&packet);
        }
        if (fmtCtx != nullptr) {
            avformat_close_input(&fmtCtx);
        }
        if (avioCtx != nullptr) {
            av_freep(&avioCtx->buffer);
            avio_context_free(&avioCtx);
        }
        if (env != nullptr) {
            if (ioArrayRef != nullptr) {
                env->DeleteGlobalRef(ioArrayRef);
                ioArrayRef = nullptr;
            }
            if (callbackRef != nullptr) {
                env->DeleteGlobalRef(callbackRef);
                callbackRef = nullptr;
            }
        }
    }
};

/** 从当前线程获取 JNIEnv 指针，未附着到 JVM 时返回空。 */
JNIEnv* getCurrentEnv(JavaVM* vm) {
    if (vm == nullptr) {
        return nullptr;
    }
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return nullptr;
    }
    return env;
}

/** AVIOContext 读回调：转发到 Kotlin FfmpegAvioCallback.read(byte[], int)。 */
int avioReadPacket(void* opaque, uint8_t* buf, int bufSize) {
    auto* ctx = static_cast<DemuxerContext*>(opaque);
    JNIEnv* env = getCurrentEnv(ctx->vm);
    if (env == nullptr || ctx->callbackRef == nullptr || ctx->ioArrayRef == nullptr || bufSize <= 0) {
        return AVERROR_EOF;
    }
    const int toRead = std::min(bufSize, kDemuxerIoBufferBytes);
    const jint readBytes = env->CallIntMethod(ctx->callbackRef, ctx->readMethod, ctx->ioArrayRef, toRead);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return AVERROR(EIO);
    }
    if (readBytes <= 0) {
        return AVERROR_EOF;
    }
    env->GetByteArrayRegion(ctx->ioArrayRef, 0, readBytes, reinterpret_cast<jbyte*>(buf));
    return static_cast<int>(readBytes);
}

/** AVIOContext 定位回调：转发到 Kotlin FfmpegAvioCallback.seek(long, int)。 */
int64_t avioSeek(void* opaque, int64_t offset, int whence) {
    auto* ctx = static_cast<DemuxerContext*>(opaque);
    JNIEnv* env = getCurrentEnv(ctx->vm);
    if (env == nullptr || ctx->callbackRef == nullptr || ctx->seekMethod == nullptr) {
        return -1;
    }
    const int baseWhence = whence & ~AVSEEK_FORCE;
    int mappedWhence = -1;
    if (baseWhence == AVSEEK_SIZE) {
        mappedWhence = kAvioWhenceSize;
    } else if (baseWhence == SEEK_SET) {
        mappedWhence = kAvioWhenceSet;
    } else if (baseWhence == SEEK_CUR) {
        mappedWhence = kAvioWhenceCur;
    } else if (baseWhence == SEEK_END) {
        mappedWhence = kAvioWhenceEnd;
    } else {
        return -1;
    }
    const jlong result = env->CallLongMethod(ctx->callbackRef, ctx->seekMethod, static_cast<jlong>(offset), mappedWhence);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return -1;
    }
    return static_cast<int64_t>(result);
}

/** 将 FFmpeg 编解码器 ID 映射为 Media3 MIME 与 PCM 采样编码标识。 */
const char* mapCodecToMime(AVCodecID codecId, int& outPcmEncoding) {
    outPcmEncoding = kPcmNone;
    switch (codecId) {
        case AV_CODEC_ID_H264:
            return "video/avc";
        case AV_CODEC_ID_HEVC:
            return "video/hevc";
        case AV_CODEC_ID_MPEG2VIDEO:
            return "video/mpeg2";
        case AV_CODEC_ID_MPEG1VIDEO:
            return "video/mpeg";
        case AV_CODEC_ID_MPEG4:
            return "video/mp4v-es";
        case AV_CODEC_ID_VP8:
            return "video/x-vnd.on2.vp8";
        case AV_CODEC_ID_VP9:
            return "video/x-vnd.on2.vp9";
        case AV_CODEC_ID_AV1:
            return "video/av01";
        case AV_CODEC_ID_VC1:
            return "video/wvc1";
        case AV_CODEC_ID_WMV3:
            return "video/x-ms-wmv";
        case AV_CODEC_ID_MSMPEG4V2:
        case AV_CODEC_ID_MSMPEG4V3:
            return "video/x-msmpeg";
        case AV_CODEC_ID_MJPEG:
            return "video/mjpeg";
        case AV_CODEC_ID_DNXHD:
            return "video/x-dnxhd";
        case AV_CODEC_ID_PRORES:
            return "video/prores";
        case AV_CODEC_ID_AAC:
        case AV_CODEC_ID_AAC_LATM:
            return "audio/mp4a-latm";
        case AV_CODEC_ID_MP3:
            return "audio/mpeg";
        case AV_CODEC_ID_MP2:
            return "audio/mpeg-L2";
        case AV_CODEC_ID_AC3:
            return "audio/ac3";
        case AV_CODEC_ID_EAC3:
            return "audio/eac3";
        case AV_CODEC_ID_DTS:
            return "audio/vnd.dts";
        case AV_CODEC_ID_TRUEHD:
            return "audio/true-hd";
        case AV_CODEC_ID_FLAC:
            return "audio/flac";
        case AV_CODEC_ID_ALAC:
            return "audio/alac";
        case AV_CODEC_ID_OPUS:
            return "audio/opus";
        case AV_CODEC_ID_VORBIS:
            return "audio/vorbis";
        case AV_CODEC_ID_AMR_NB:
            return "audio/3gpp";
        case AV_CODEC_ID_AMR_WB:
            return "audio/amr-wb";
        case AV_CODEC_ID_PCM_MULAW:
            return "audio/g711-mlaw";
        case AV_CODEC_ID_PCM_ALAW:
            return "audio/g711-alaw";
        case AV_CODEC_ID_PCM_U8:
            outPcmEncoding = kPcmU8;
            return "audio/raw";
        case AV_CODEC_ID_PCM_S16LE:
            outPcmEncoding = kPcmS16Le;
            return "audio/raw";
        case AV_CODEC_ID_PCM_S16BE:
            outPcmEncoding = kPcmS16Be;
            return "audio/raw";
        case AV_CODEC_ID_PCM_S24LE:
            outPcmEncoding = kPcmS24Le;
            return "audio/raw";
        case AV_CODEC_ID_PCM_S24BE:
            outPcmEncoding = kPcmS24Be;
            return "audio/raw";
        case AV_CODEC_ID_PCM_S32LE:
            outPcmEncoding = kPcmS32Le;
            return "audio/raw";
        case AV_CODEC_ID_PCM_S32BE:
            outPcmEncoding = kPcmS32Be;
            return "audio/raw";
        case AV_CODEC_ID_PCM_F32LE:
            outPcmEncoding = kPcmF32Le;
            return "audio/raw";
        case AV_CODEC_ID_ASS:
        case AV_CODEC_ID_SSA:
            return "text/x-ssa";
        case AV_CODEC_ID_SUBRIP:
        case AV_CODEC_ID_TEXT:
            return "application/x-subrip";
        case AV_CODEC_ID_WEBVTT:
            return "text/vtt";
        case AV_CODEC_ID_MOV_TEXT:
            return "application/x-quicktime-tx3g";
        default:
            return nullptr;
    }
}

/** 将无符号 16 位整数按小端序写入字节缓冲区。 */
inline void writeUint16Le(uint8_t* dst, uint16_t value) {
    dst[0] = static_cast<uint8_t>(value & 0xFFu);
    dst[1] = static_cast<uint8_t>((value >> 8u) & 0xFFu);
}

/** 将有理数按倍率缩放并安全钳制为无符号 16 位整数。 */
uint16_t scaleRationalToUint16(const AVRational& value, double scale) {
    if (value.den <= 0 || value.num <= 0) {
        return 0;
    }
    const double scaled = std::round(av_q2d(value) * scale);
    if (!std::isfinite(scaled) || scaled <= 0.0) {
        return 0;
    }
    return static_cast<uint16_t>(std::clamp(scaled, 0.0, 65535.0));
}

/** 优先按色彩原色（对齐 Media3 ColorInfo.isoColorPrimariesToColorSpace），未知时回退色彩矩阵系数。 */
int mapColorSpaceCode(AVColorPrimaries primaries, AVColorSpace space) {
    switch (primaries) {
        case AVCOL_PRI_BT709:
            return kColorSpaceBt709;
        case AVCOL_PRI_BT470M:
        case AVCOL_PRI_BT470BG:
        case AVCOL_PRI_SMPTE170M:
        case AVCOL_PRI_SMPTE240M:
            return kColorSpaceBt601;
        case AVCOL_PRI_BT2020:
            return kColorSpaceBt2020;
        default:
            break;
    }
    switch (space) {
        case AVCOL_SPC_BT709:
            return kColorSpaceBt709;
        case AVCOL_SPC_BT470BG:
        case AVCOL_SPC_SMPTE170M:
        case AVCOL_SPC_SMPTE240M:
        case AVCOL_SPC_FCC:
            return kColorSpaceBt601;
        case AVCOL_SPC_BT2020_NCL:
        case AVCOL_SPC_BT2020_CL:
            return kColorSpaceBt2020;
        default:
            return kColorSpaceUnset;
    }
}

/** 将 FFmpeg 色彩范围枚举映射为 JNI 范围约定编码。 */
int mapColorRangeCode(AVColorRange range) {
    switch (range) {
        case AVCOL_RANGE_MPEG:
            return kColorRangeLimited;
        case AVCOL_RANGE_JPEG:
            return kColorRangeFull;
        default:
            return kColorRangeUnset;
    }
}

/** 将 FFmpeg 光电传递特性映射为 JNI 传递函数约定编码。 */
int mapColorTransferCode(AVColorTransferCharacteristic trc) {
    switch (trc) {
        case AVCOL_TRC_BT709:
        case AVCOL_TRC_SMPTE170M:
        case AVCOL_TRC_SMPTE240M:
        case AVCOL_TRC_BT2020_10:
        case AVCOL_TRC_BT2020_12:
            return kColorTransferSdr;
        case AVCOL_TRC_SMPTE2084:
            return kColorTransferSt2084;
        case AVCOL_TRC_ARIB_STD_B67:
            return kColorTransferHlg;
        case AVCOL_TRC_LINEAR:
            return kColorTransferLinear;
        case AVCOL_TRC_IEC61966_2_1:
            return kColorTransferSrgb;
        case AVCOL_TRC_GAMMA22:
        case AVCOL_TRC_GAMMA28:
            return kColorTransferGamma22;
        default:
            return kColorTransferUnset;
    }
}

/** 结合 AVCodecParameters 与 ISO 封装 extradata（avcC/hvcC/av1C）提取 Profile、Level、约束/层级与位深。 */
struct DemuxerCodecMetadata {
    int profile = AV_PROFILE_UNKNOWN;
    int level = AV_LEVEL_UNKNOWN;
    int constraintOrTier = -1;
    int lumaBitdepth = -1;
    int chromaBitdepth = -1;
};

/** 提取视频或音频流的编码档次、级别及像素位深，弥补精简库无内置解码器时的参数缺口。 */
DemuxerCodecMetadata extractDemuxerCodecMetadata(const AVCodecParameters* par) {
    DemuxerCodecMetadata meta{};
    meta.profile = par->profile;
    meta.level = par->level;

    if (par->codec_type == AVMEDIA_TYPE_VIDEO) {
        if (par->format != AV_PIX_FMT_NONE) {
            const AVPixFmtDescriptor* desc = av_pix_fmt_desc_get(static_cast<AVPixelFormat>(par->format));
            if (desc != nullptr && desc->nb_components > 0) {
                meta.lumaBitdepth = desc->comp[0].depth;
                meta.chromaBitdepth = desc->nb_components > 1 ? desc->comp[1].depth : desc->comp[0].depth;
            }
        }
        if (meta.lumaBitdepth <= 0 && par->bits_per_raw_sample > 0) {
            meta.lumaBitdepth = par->bits_per_raw_sample;
            meta.chromaBitdepth = par->bits_per_raw_sample;
        }

        const uint8_t* extra = par->extradata;
        const int extraSize = par->extradata_size;
        if (par->codec_id == AV_CODEC_ID_H264 && extra != nullptr && extraSize >= 4 && extra[0] == 1) {
            if (meta.profile == AV_PROFILE_UNKNOWN) {
                meta.profile = static_cast<int>(extra[1]);
            }
            meta.constraintOrTier = static_cast<int>(extra[2]);
            if (meta.level == AV_LEVEL_UNKNOWN) {
                meta.level = static_cast<int>(extra[3]);
            }
        } else if (par->codec_id == AV_CODEC_ID_HEVC && extra != nullptr && extraSize >= 23 && extra[0] == 1) {
            const int profileIdc = static_cast<int>(extra[1] & 0x1Fu);
            const int tierFlag = static_cast<int>((extra[1] >> 5u) & 0x01u);
            const int levelIdc = static_cast<int>(extra[12]);
            const int lumaDepth = static_cast<int>(extra[17] & 0x07u) + 8;
            const int chromaDepth = static_cast<int>(extra[18] & 0x07u) + 8;
            if (meta.profile == AV_PROFILE_UNKNOWN && profileIdc > 0) {
                meta.profile = profileIdc;
            }
            meta.constraintOrTier = tierFlag;
            if (meta.level == AV_LEVEL_UNKNOWN && levelIdc > 0) {
                meta.level = levelIdc;
            }
            if (meta.lumaBitdepth <= 0) {
                meta.lumaBitdepth = lumaDepth;
            }
            if (meta.chromaBitdepth <= 0) {
                meta.chromaBitdepth = chromaDepth;
            }
        } else if (par->codec_id == AV_CODEC_ID_AV1 && extra != nullptr && extraSize >= 4 && (extra[0] & 0x7Fu) == 1) {
            const int seqProfile = static_cast<int>((extra[1] >> 5u) & 0x07u);
            const int seqLevel = static_cast<int>(extra[1] & 0x1Fu);
            const int seqTier = static_cast<int>((extra[2] >> 7u) & 0x01u);
            const bool highBitdepth = ((extra[2] >> 6u) & 0x01u) != 0;
            const bool twelveBit = ((extra[2] >> 5u) & 0x01u) != 0;
            const int bitdepth = !highBitdepth ? 8 : (twelveBit ? 12 : 10);
            if (meta.profile == AV_PROFILE_UNKNOWN) {
                meta.profile = seqProfile;
            }
            if (meta.level == AV_LEVEL_UNKNOWN) {
                meta.level = seqLevel;
            }
            meta.constraintOrTier = seqTier;
            if (meta.lumaBitdepth <= 0) {
                meta.lumaBitdepth = bitdepth;
            }
            if (meta.chromaBitdepth <= 0) {
                meta.chromaBitdepth = bitdepth;
            }
        } else if (par->codec_id == AV_CODEC_ID_VP9 && extra != nullptr && extraSize >= 3) {
            // 精简库缺少 VP9 解码器时，分别兼容解析 Matroska V_VP9 CodecPrivate TLV 与 ISO BMFF vpcC 配置盒
            int vp9Profile = AV_PROFILE_UNKNOWN;
            int vp9Level = AV_LEVEL_UNKNOWN;
            int vp9Bitdepth = 0;

            // 1) ISO BMFF vpcC FullBox（version=1, flags=0, 至少 12 字节）
            if (extraSize >= 12 && extra[0] == 1 && extra[1] == 0 && extra[2] == 0 && extra[3] == 0 &&
                extra[4] <= 3) {
                const int bd = static_cast<int>((extra[6] >> 4u) & 0x0Fu);
                if (bd == 8 || bd == 10 || bd == 12) {
                    vp9Profile = static_cast<int>(extra[4]);
                    vp9Level = static_cast<int>(extra[5]);
                    vp9Bitdepth = bd;
                }
            }
            // 2) Matroska/WebM V_VP9 CodecPrivate（id=1 Profile, id=2 Level, id=3 BitDepth, id=4 ChromaSubsampling）
            if (vp9Profile == AV_PROFILE_UNKNOWN) {
                int pos = 0;
                bool validTlv = false;
                while (pos + 2 <= extraSize) {
                    const uint8_t featId = extra[pos];
                    const uint8_t featLen = extra[pos + 1];
                    if (featId < 1 || featId > 4 || featLen == 0 || pos + 2 + featLen > extraSize) {
                        validTlv = false;
                        break;
                    }
                    validTlv = true;
                    if (featLen == 1) {
                        const int val = static_cast<int>(extra[pos + 2]);
                        if (featId == 1 && val <= 3) {
                            vp9Profile = val;
                        } else if (featId == 2 && val > 0) {
                            vp9Level = val;
                        } else if (featId == 3 && (val == 8 || val == 10 || val == 12)) {
                            vp9Bitdepth = val;
                        }
                    }
                    pos += 2 + featLen;
                }
                if (!validTlv) {
                    vp9Profile = AV_PROFILE_UNKNOWN;
                    vp9Level = AV_LEVEL_UNKNOWN;
                    vp9Bitdepth = 0;
                }
            }
            // 3) 已剥离 FullBox 4 字节头的裸 vpcC 负载（8 字节起）
            if (vp9Profile == AV_PROFILE_UNKNOWN && extraSize >= 8 && extra[0] <= 3) {
                const int bd = static_cast<int>((extra[2] >> 4u) & 0x0Fu);
                if (bd == 8 || bd == 10 || bd == 12) {
                    vp9Profile = static_cast<int>(extra[0]);
                    vp9Level = static_cast<int>(extra[1]);
                    vp9Bitdepth = bd;
                }
            }
            if (meta.profile == AV_PROFILE_UNKNOWN && vp9Profile != AV_PROFILE_UNKNOWN) {
                meta.profile = vp9Profile;
            }
            if (meta.level == AV_LEVEL_UNKNOWN && vp9Level != AV_LEVEL_UNKNOWN) {
                meta.level = vp9Level;
            }
            if (meta.lumaBitdepth <= 0 && vp9Bitdepth > 0) {
                meta.lumaBitdepth = vp9Bitdepth;
            }
            if (meta.chromaBitdepth <= 0 && vp9Bitdepth > 0) {
                meta.chromaBitdepth = vp9Bitdepth;
            }
        }

        // 若容器未携带像素格式，根据明确的高位深或标准 8-bit Profile 兜底补全像素位深
        if (meta.lumaBitdepth <= 0) {
            const int h264BaseProfile = meta.profile & 0xFF;
            if ((par->codec_id == AV_CODEC_ID_HEVC && meta.profile == AV_PROFILE_HEVC_MAIN_10) ||
                (par->codec_id == AV_CODEC_ID_VP9 && meta.profile == AV_PROFILE_VP9_2) ||
                (par->codec_id == AV_CODEC_ID_H264 && h264BaseProfile == 110)) {
                meta.lumaBitdepth = 10;
                meta.chromaBitdepth = 10;
            } else if ((par->codec_id == AV_CODEC_ID_HEVC && meta.profile == AV_PROFILE_HEVC_MAIN) ||
                       (par->codec_id == AV_CODEC_ID_VP9 && meta.profile == AV_PROFILE_VP9_0) ||
                       (par->codec_id == AV_CODEC_ID_H264 &&
                        (h264BaseProfile == 66 || h264BaseProfile == 77 || h264BaseProfile == 88 || h264BaseProfile == 100))) {
                meta.lumaBitdepth = 8;
                meta.chromaBitdepth = 8;
            }
        }
    } else if (par->codec_type == AVMEDIA_TYPE_AUDIO &&
               (par->codec_id == AV_CODEC_ID_AAC || par->codec_id == AV_CODEC_ID_AAC_LATM) &&
               meta.profile == AV_PROFILE_UNKNOWN &&
               par->extradata != nullptr &&
               par->extradata_size >= 2) {
        // 精简库缺少 AAC 解码器时，从 ISO 14496-3 AudioSpecificConfig 首 5 bit 提取 AudioObjectType（含 31 转义扩展码）
        const int baseAot = static_cast<int>((par->extradata[0] >> 3u) & 0x1Fu);
        if (baseAot == 31) {
            const int extAot =
                32 + (((static_cast<int>(par->extradata[0]) & 0x07) << 3) |
                      ((static_cast<int>(par->extradata[1]) >> 5) & 0x07));
            meta.profile = extAot - 1;
        } else if (baseAot >= 1 && baseAot <= 30) {
            meta.profile = baseAot - 1;
        }
    }

    return meta;
}

/** 读取流的显示矩阵旋转角度并归一化到 0/90/180/270。 */
int extractRotationDegrees(const AVStream* stream) {
    if (stream == nullptr || stream->codecpar == nullptr) {
        return 0;
    }
    const AVPacketSideData* sd = av_packet_side_data_get(
        stream->codecpar->coded_side_data,
        stream->codecpar->nb_coded_side_data,
        AV_PKT_DATA_DISPLAYMATRIX);
    if (sd == nullptr || sd->size < static_cast<size_t>(9 * sizeof(int32_t))) {
        return 0;
    }
    const double theta = -av_display_rotation_get(reinterpret_cast<const int32_t*>(sd->data));
    const int deg = (static_cast<int>(std::llround(theta)) % 360 + 360) % 360;
    return (deg == 90 || deg == 180 || deg == 270) ? deg : 0;
}

/** 将单个 AVPacket 封装为字节数组并回填流序号、微秒时间戳、关键帧与当前流偏移。 */
jbyteArray emitDemuxerPacket(JNIEnv* env, const DemuxerContext* ctx, const AVPacket* pkt, jlongArray outMeta) {
    const int streamIdx = pkt->stream_index;
    const AVStream* st = (streamIdx >= 0 && static_cast<unsigned>(streamIdx) < ctx->fmtCtx->nb_streams)
                             ? ctx->fmtCtx->streams[streamIdx]
                             : nullptr;
    int64_t rawTs = pkt->pts;
    if (rawTs == AV_NOPTS_VALUE) {
        rawTs = pkt->dts;
    }
    int64_t ptsUs = 0;
    int64_t durationUs = -1;
    if (st != nullptr) {
        const AVRational usBase = {1, 1000000};
        if (rawTs != AV_NOPTS_VALUE) {
            ptsUs = std::max<int64_t>(0, av_rescale_q(rawTs, st->time_base, usBase));
        }
        if (pkt->duration > 0) {
            durationUs = av_rescale_q(pkt->duration, st->time_base, usBase);
        }
    }
    const int64_t ioPos = (ctx->fmtCtx->pb != nullptr) ? avio_tell(ctx->fmtCtx->pb) : -1;
    const jlong meta[5] = {
        static_cast<jlong>(streamIdx),
        static_cast<jlong>(ptsUs),
        (pkt->flags & AV_PKT_FLAG_KEY) != 0 ? 1L : 0L,
        static_cast<jlong>(ioPos),
        static_cast<jlong>(durationUs),
    };
    const jsize metaLen = std::min<jsize>(5, env->GetArrayLength(outMeta));
    if (metaLen > 0) {
        env->SetLongArrayRegion(outMeta, 0, metaLen, meta);
    }

    const jsize size = static_cast<jsize>(std::max(0, pkt->size));
    jbyteArray payload = env->NewByteArray(size);
    if (payload != nullptr && size > 0) {
        env->SetByteArrayRegion(payload, 0, size, reinterpret_cast<const jbyte*>(pkt->data));
    }
    return payload;
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeProbeContainer(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray probeBytes,
    jstring fileNameHint) {
    if (probeBytes == nullptr) {
        return nullptr;
    }
    const jsize length = env->GetArrayLength(probeBytes);
    if (length <= 0) {
        return nullptr;
    }
    std::vector<uint8_t> padded(static_cast<size_t>(length) + AVPROBE_PADDING_SIZE, 0);
    env->GetByteArrayRegion(probeBytes, 0, length, reinterpret_cast<jbyte*>(padded.data()));

    const char* hintChars = fileNameHint != nullptr ? env->GetStringUTFChars(fileNameHint, nullptr) : nullptr;
    AVProbeData probeData{};
    probeData.filename = hintChars != nullptr ? hintChars : "";
    probeData.buf = padded.data();
    probeData.buf_size = static_cast<int>(length);

    int score = 0;
    const AVInputFormat* format = av_probe_input_format2(&probeData, 1, &score);
    if (hintChars != nullptr) {
        env->ReleaseStringUTFChars(fileNameHint, hintChars);
    }
    if (format == nullptr || format->name == nullptr || score < AVPROBE_SCORE_EXTENSION) {
        return nullptr;
    }
    return env->NewStringUTF(format->name);
}

JNIEXPORT jlong JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeCreateDemuxer(
    JNIEnv* env,
    jobject /* thiz */,
    jobject callback,
    jboolean seekable,
    jstring fileNameHint) {
    if (callback == nullptr) {
        return 0L;
    }
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK || vm == nullptr) {
        return 0L;
    }
    jclass cls = env->GetObjectClass(callback);
    jmethodID readMid = env->GetMethodID(cls, "read", "([BI)I");
    jmethodID seekMid = env->GetMethodID(cls, "seek", "(JI)J");
    env->DeleteLocalRef(cls);
    if (readMid == nullptr || seekMid == nullptr) {
        return 0L;
    }

    auto* ctx = new DemuxerContext();
    ctx->vm = vm;
    ctx->callbackRef = env->NewGlobalRef(callback);
    jbyteArray localIoArray = env->NewByteArray(kDemuxerIoBufferBytes);
    if (localIoArray == nullptr) {
        ctx->release(env);
        delete ctx;
        return 0L;
    }
    ctx->ioArrayRef = static_cast<jbyteArray>(env->NewGlobalRef(localIoArray));
    env->DeleteLocalRef(localIoArray);
    ctx->readMethod = readMid;
    ctx->seekMethod = seekMid;

    auto* ioBuffer = static_cast<uint8_t*>(av_malloc(kDemuxerIoBufferBytes));
    if (ioBuffer == nullptr) {
        ctx->release(env);
        delete ctx;
        return 0L;
    }
    ctx->avioCtx = avio_alloc_context(
        ioBuffer,
        kDemuxerIoBufferBytes,
        0,
        ctx,
        &avioReadPacket,
        nullptr,
        seekable == JNI_TRUE ? &avioSeek : nullptr);
    if (ctx->avioCtx == nullptr) {
        av_free(ioBuffer);
        ctx->release(env);
        delete ctx;
        return 0L;
    }
    if (seekable != JNI_TRUE) {
        ctx->avioCtx->seekable = 0;
    }

    ctx->fmtCtx = avformat_alloc_context();
    if (ctx->fmtCtx == nullptr) {
        ctx->release(env);
        delete ctx;
        return 0L;
    }
    ctx->fmtCtx->pb = ctx->avioCtx;
    ctx->fmtCtx->flags |= AVFMT_FLAG_CUSTOM_IO;

    const char* hintChars = fileNameHint != nullptr ? env->GetStringUTFChars(fileNameHint, nullptr) : nullptr;
    const int openRet = avformat_open_input(&ctx->fmtCtx, hintChars, nullptr, nullptr);
    if (hintChars != nullptr) {
        env->ReleaseStringUTFChars(fileNameHint, hintChars);
    }
    if (openRet < 0 || ctx->fmtCtx == nullptr) {
        ctx->release(env);
        delete ctx;
        return 0L;
    }

    if (avformat_find_stream_info(ctx->fmtCtx, nullptr) < 0) {
        ctx->release(env);
        delete ctx;
        return 0L;
    }

    ctx->packet = av_packet_alloc();
    ctx->filteredPacket = av_packet_alloc();
    ctx->bsfs.assign(ctx->fmtCtx->nb_streams, nullptr);
    for (unsigned i = 0; i < ctx->fmtCtx->nb_streams; ++i) {
        const AVCodecParameters* par = ctx->fmtCtx->streams[i]->codecpar;
        if (par == nullptr || par->extradata == nullptr || par->extradata_size <= 0 || par->extradata[0] != 1) {
            continue;
        }
        const char* bsfName = nullptr;
        if (par->codec_id == AV_CODEC_ID_H264) {
            bsfName = "h264_mp4toannexb";
        } else if (par->codec_id == AV_CODEC_ID_HEVC) {
            bsfName = "hevc_mp4toannexb";
        }
        if (bsfName == nullptr) {
            continue;
        }
        const AVBitStreamFilter* filter = av_bsf_get_by_name(bsfName);
        if (filter == nullptr) {
            continue;
        }
        AVBSFContext* bsfCtx = nullptr;
        if (av_bsf_alloc(filter, &bsfCtx) == 0) {
            if (avcodec_parameters_copy(bsfCtx->par_in, par) >= 0 && av_bsf_init(bsfCtx) >= 0) {
                ctx->bsfs[i] = bsfCtx;
            } else {
                av_bsf_free(&bsfCtx);
            }
        }
    }
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jstring JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeGetDemuxerInfo(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jlongArray outLongs) {
    auto* ctx = reinterpret_cast<DemuxerContext*>(handle);
    if (ctx == nullptr || ctx->fmtCtx == nullptr) {
        return nullptr;
    }
    const int64_t durationUs = (ctx->fmtCtx->duration != AV_NOPTS_VALUE && ctx->fmtCtx->duration > 0)
                                   ? av_rescale_q(ctx->fmtCtx->duration, {1, AV_TIME_BASE}, {1, 1000000})
                                   : -1L;
    const jlong info[2] = {static_cast<jlong>(durationUs), static_cast<jlong>(ctx->fmtCtx->nb_streams)};
    env->SetLongArrayRegion(outLongs, 0, 2, info);
    const char* name = (ctx->fmtCtx->iformat != nullptr && ctx->fmtCtx->iformat->name != nullptr)
                           ? ctx->fmtCtx->iformat->name
                           : "";
    return env->NewStringUTF(name);
}

JNIEXPORT jstring JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeGetDemuxerTrackMeta(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint streamIndex,
    jintArray outInts,
    jfloatArray outFrameRate) {
    auto* ctx = reinterpret_cast<DemuxerContext*>(handle);
    if (ctx == nullptr || ctx->fmtCtx == nullptr || streamIndex < 0 ||
        static_cast<unsigned>(streamIndex) >= ctx->fmtCtx->nb_streams) {
        return nullptr;
    }
    const AVStream* st = ctx->fmtCtx->streams[streamIndex];
    const AVCodecParameters* par = st->codecpar;
    if (par == nullptr) {
        return nullptr;
    }
    int pcmEncoding = kPcmNone;
    const char* mime = mapCodecToMime(par->codec_id, pcmEncoding);
    if (mime == nullptr) {
        return nullptr;
    }
    int trackType = kTrackTypeOther;
    if (par->codec_type == AVMEDIA_TYPE_VIDEO) {
        trackType = kTrackTypeVideo;
    } else if (par->codec_type == AVMEDIA_TYPE_AUDIO) {
        trackType = kTrackTypeAudio;
    } else if (par->codec_type == AVMEDIA_TYPE_SUBTITLE) {
        trackType = kTrackTypeText;
    }
    const AVRational sar = (st->sample_aspect_ratio.num > 0 && st->sample_aspect_ratio.den > 0)
                               ? st->sample_aspect_ratio
                               : par->sample_aspect_ratio;
    const DemuxerCodecMetadata codecMeta = extractDemuxerCodecMetadata(par);
    const jint ints[kTrackMetaIntCount] = {
        trackType,
        par->width,
        par->height,
        extractRotationDegrees(st),
        par->sample_rate,
        par->ch_layout.nb_channels,
        pcmEncoding,
        sar.num > 0 ? sar.num : 1,
        sar.den > 0 ? sar.den : 1,
        static_cast<jint>(std::clamp<int64_t>(par->bit_rate, 0, INT32_MAX)),
        codecMeta.profile,
        codecMeta.level,
        codecMeta.constraintOrTier,
        codecMeta.lumaBitdepth,
        codecMeta.chromaBitdepth,
        mapColorSpaceCode(par->color_primaries, par->color_space),
        mapColorRangeCode(par->color_range),
        mapColorTransferCode(par->color_trc),
    };
    const jsize outLen = std::min<jsize>(kTrackMetaIntCount, env->GetArrayLength(outInts));
    if (outLen > 0) {
        env->SetIntArrayRegion(outInts, 0, outLen, ints);
    }

    AVRational fps = st->avg_frame_rate;
    if (fps.num <= 0 || fps.den <= 0) {
        fps = st->r_frame_rate;
    }
    const jfloat frameRate = (fps.num > 0 && fps.den > 0) ? static_cast<jfloat>(av_q2d(fps)) : -1.0f;
    env->SetFloatArrayRegion(outFrameRate, 0, 1, &frameRate);
    return env->NewStringUTF(mime);
}

JNIEXPORT jbyteArray JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeGetDemuxerTrackHdrStaticInfo(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint streamIndex) {
    auto* ctx = reinterpret_cast<DemuxerContext*>(handle);
    if (ctx == nullptr || ctx->fmtCtx == nullptr || streamIndex < 0 ||
        static_cast<unsigned>(streamIndex) >= ctx->fmtCtx->nb_streams) {
        return nullptr;
    }
    const AVCodecParameters* par = ctx->fmtCtx->streams[streamIndex]->codecpar;
    if (par == nullptr || par->coded_side_data == nullptr || par->nb_coded_side_data <= 0) {
        return nullptr;
    }

    const AVPacketSideData* masteringSd = av_packet_side_data_get(
        par->coded_side_data,
        par->nb_coded_side_data,
        AV_PKT_DATA_MASTERING_DISPLAY_METADATA);
    const AVPacketSideData* cllSd = av_packet_side_data_get(
        par->coded_side_data,
        par->nb_coded_side_data,
        AV_PKT_DATA_CONTENT_LIGHT_LEVEL);

    uint8_t staticInfo[kHdrStaticInfoBytes] = {0};
    bool hasAnyMetadata = false;

    if (masteringSd != nullptr && masteringSd->size >= sizeof(AVMasteringDisplayMetadata)) {
        const auto* md = reinterpret_cast<const AVMasteringDisplayMetadata*>(masteringSd->data);
        if (md->has_primaries) {
            writeUint16Le(staticInfo + 1, scaleRationalToUint16(md->display_primaries[0][0], kCtaChromaticityScale));
            writeUint16Le(staticInfo + 3, scaleRationalToUint16(md->display_primaries[0][1], kCtaChromaticityScale));
            writeUint16Le(staticInfo + 5, scaleRationalToUint16(md->display_primaries[1][0], kCtaChromaticityScale));
            writeUint16Le(staticInfo + 7, scaleRationalToUint16(md->display_primaries[1][1], kCtaChromaticityScale));
            writeUint16Le(staticInfo + 9, scaleRationalToUint16(md->display_primaries[2][0], kCtaChromaticityScale));
            writeUint16Le(staticInfo + 11, scaleRationalToUint16(md->display_primaries[2][1], kCtaChromaticityScale));
            writeUint16Le(staticInfo + 13, scaleRationalToUint16(md->white_point[0], kCtaChromaticityScale));
            writeUint16Le(staticInfo + 15, scaleRationalToUint16(md->white_point[1], kCtaChromaticityScale));
            hasAnyMetadata = true;
        }
        if (md->has_luminance) {
            const uint16_t maxLum = scaleRationalToUint16(md->max_luminance, 1.0);
            const uint16_t minLum = scaleRationalToUint16(md->min_luminance, kCtaMinLuminanceScale);
            if (maxLum > 0) {
                writeUint16Le(staticInfo + 17, maxLum);
                writeUint16Le(staticInfo + 19, minLum);
                hasAnyMetadata = true;
            }
        }
    }

    if (cllSd != nullptr && cllSd->size >= sizeof(AVContentLightMetadata)) {
        const auto* cll = reinterpret_cast<const AVContentLightMetadata*>(cllSd->data);
        const uint16_t maxCll = static_cast<uint16_t>(std::min<unsigned>(cll->MaxCLL, 65535u));
        const uint16_t maxFall = static_cast<uint16_t>(std::min<unsigned>(cll->MaxFALL, 65535u));
        if (maxCll > 0 || maxFall > 0) {
            writeUint16Le(staticInfo + 21, maxCll);
            writeUint16Le(staticInfo + 23, maxFall);
            hasAnyMetadata = true;
        }
    }

    if (!hasAnyMetadata) {
        return nullptr;
    }
    jbyteArray out = env->NewByteArray(kHdrStaticInfoBytes);
    if (out != nullptr) {
        env->SetByteArrayRegion(out, 0, kHdrStaticInfoBytes, reinterpret_cast<const jbyte*>(staticInfo));
    }
    return out;
}

JNIEXPORT jbyteArray JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeGetDemuxerTrackExtraData(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint streamIndex) {
    auto* ctx = reinterpret_cast<DemuxerContext*>(handle);
    if (ctx == nullptr || ctx->fmtCtx == nullptr || streamIndex < 0 ||
        static_cast<unsigned>(streamIndex) >= ctx->fmtCtx->nb_streams) {
        return nullptr;
    }
    const AVCodecParameters* par = (ctx->bsfs[streamIndex] != nullptr)
                                       ? ctx->bsfs[streamIndex]->par_out
                                       : ctx->fmtCtx->streams[streamIndex]->codecpar;
    if (par == nullptr || par->extradata == nullptr || par->extradata_size <= 0) {
        return nullptr;
    }
    jbyteArray extra = env->NewByteArray(par->extradata_size);
    if (extra != nullptr) {
        env->SetByteArrayRegion(extra, 0, par->extradata_size, reinterpret_cast<const jbyte*>(par->extradata));
    }
    return extra;
}

JNIEXPORT jstring JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeGetDemuxerTrackLanguage(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint streamIndex) {
    auto* ctx = reinterpret_cast<DemuxerContext*>(handle);
    if (ctx == nullptr || ctx->fmtCtx == nullptr || streamIndex < 0 ||
        static_cast<unsigned>(streamIndex) >= ctx->fmtCtx->nb_streams) {
        return nullptr;
    }
    const AVDictionaryEntry* lang = av_dict_get(ctx->fmtCtx->streams[streamIndex]->metadata, "language", nullptr, 0);
    if (lang == nullptr || lang->value == nullptr) {
        return nullptr;
    }
    return env->NewStringUTF(lang->value);
}

JNIEXPORT jbyteArray JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeReadDemuxerPacket(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jlongArray outMeta) {
    auto* ctx = reinterpret_cast<DemuxerContext*>(handle);
    if (ctx == nullptr || ctx->fmtCtx == nullptr || ctx->packet == nullptr) {
        const jlong eofMeta[5] = {-1L, 0L, 0L, -1L, -1L};
        const jsize metaLen = std::min<jsize>(5, env->GetArrayLength(outMeta));
        if (metaLen > 0) {
            env->SetLongArrayRegion(outMeta, 0, metaLen, eofMeta);
        }
        return nullptr;
    }
    while (true) {
        if (ctx->pendingBsfStream >= 0) {
            AVBSFContext* bsf = ctx->bsfs[ctx->pendingBsfStream];
            av_packet_unref(ctx->filteredPacket);
            if (bsf != nullptr && av_bsf_receive_packet(bsf, ctx->filteredPacket) == 0) {
                ctx->filteredPacket->stream_index = ctx->pendingBsfStream;
                jbyteArray out = emitDemuxerPacket(env, ctx, ctx->filteredPacket, outMeta);
                av_packet_unref(ctx->filteredPacket);
                return out;
            }
            ctx->pendingBsfStream = -1;
        }
        av_packet_unref(ctx->packet);
        const int readRet = av_read_frame(ctx->fmtCtx, ctx->packet);
        if (readRet < 0) {
            const jlong eofMeta[5] = {-1L, 0L, 0L, -1L, -1L};
            const jsize metaLen = std::min<jsize>(5, env->GetArrayLength(outMeta));
            if (metaLen > 0) {
                env->SetLongArrayRegion(outMeta, 0, metaLen, eofMeta);
            }
            return nullptr;
        }
        const int streamIdx = ctx->packet->stream_index;
        AVBSFContext* bsf = (streamIdx >= 0 && static_cast<size_t>(streamIdx) < ctx->bsfs.size())
                                ? ctx->bsfs[streamIdx]
                                : nullptr;
        if (bsf != nullptr) {
            if (av_bsf_send_packet(bsf, ctx->packet) == 0) {
                ctx->pendingBsfStream = streamIdx;
                continue;
            }
        }
        jbyteArray out = emitDemuxerPacket(env, ctx, ctx->packet, outMeta);
        av_packet_unref(ctx->packet);
        return out;
    }
}

JNIEXPORT jlong JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeSeekDemuxer(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jlong timeUs) {
    auto* ctx = reinterpret_cast<DemuxerContext*>(handle);
    if (ctx == nullptr || ctx->fmtCtx == nullptr) {
        return -1L;
    }
    ctx->pendingBsfStream = -1;
    for (AVBSFContext* bsf : ctx->bsfs) {
        if (bsf != nullptr) {
            av_bsf_flush(bsf);
        }
    }
    const int64_t target = std::max<int64_t>(0, timeUs);
    int ret = av_seek_frame(ctx->fmtCtx, -1, target, AVSEEK_FLAG_BACKWARD);
    if (ret < 0 && target > 0) {
        ret = av_seek_frame(ctx->fmtCtx, -1, 0, AVSEEK_FLAG_BACKWARD);
    }
    if (ret < 0) {
        return -1L;
    }
    return (ctx->fmtCtx->pb != nullptr) ? static_cast<jlong>(avio_tell(ctx->fmtCtx->pb)) : 0L;
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeSetDemuxerSelectedStream(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle,
    jint targetStreamIndex) {
    auto* ctx = reinterpret_cast<DemuxerContext*>(handle);
    if (ctx == nullptr || ctx->fmtCtx == nullptr) return;
    for (unsigned i = 0; i < ctx->fmtCtx->nb_streams; ++i) {
        AVStream* stream = ctx->fmtCtx->streams[i];
        if (stream == nullptr) continue;
        if (targetStreamIndex < 0 || static_cast<int>(i) == targetStreamIndex) {
            stream->discard = AVDISCARD_DEFAULT;
        } else {
            stream->discard = AVDISCARD_ALL;
        }
    }
}

JNIEXPORT jlongArray JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeScanDemuxerVideoPtsWindow(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jint videoStreamIndex,
    jlong startUs,
    jlong endUs,
    jint reorderMarginPackets,
    jint maxSamples) {
    auto* ctx = reinterpret_cast<DemuxerContext*>(handle);
    if (ctx == nullptr || ctx->fmtCtx == nullptr || ctx->packet == nullptr || endUs <= startUs || maxSamples <= 0) {
        return nullptr;
    }
    int targetIdx = videoStreamIndex;
    if (targetIdx < 0 || static_cast<unsigned>(targetIdx) >= ctx->fmtCtx->nb_streams) {
        targetIdx = av_find_best_stream(ctx->fmtCtx, AVMEDIA_TYPE_VIDEO, -1, -1, nullptr, 0);
    }
    if (targetIdx < 0 || static_cast<unsigned>(targetIdx) >= ctx->fmtCtx->nb_streams) {
        return nullptr;
    }
    AVStream* targetStream = ctx->fmtCtx->streams[targetIdx];
    if (targetStream == nullptr || targetStream->codecpar == nullptr ||
        targetStream->codecpar->codec_type != AVMEDIA_TYPE_VIDEO) {
        return nullptr;
    }

    // 原生层直接丢弃全部非目标流，避免扫描窗口时读取无关音轨/字幕载荷，保障局域网流逐帧探测性能
    for (unsigned i = 0; i < ctx->fmtCtx->nb_streams; ++i) {
        AVStream* st = ctx->fmtCtx->streams[i];
        if (st != nullptr) {
            st->discard = (static_cast<int>(i) == targetIdx) ? AVDISCARD_DEFAULT : AVDISCARD_ALL;
        }
    }
    ctx->pendingBsfStream = -1;
    for (AVBSFContext* bsf : ctx->bsfs) {
        if (bsf != nullptr) av_bsf_flush(bsf);
    }

    const int64_t safeStartUs = std::max<int64_t>(0, startUs);
    const int64_t startOffsetUs = (ctx->fmtCtx->start_time != AV_NOPTS_VALUE) ? ctx->fmtCtx->start_time : 0;
    const int64_t seekTargetUs = safeStartUs + startOffsetUs;
    int seekRet = -1;
    if (targetStream->time_base.num > 0 && targetStream->time_base.den > 0) {
        const int64_t streamTs = av_rescale_q(seekTargetUs, AV_TIME_BASE_Q, targetStream->time_base);
        seekRet = av_seek_frame(ctx->fmtCtx, targetIdx, streamTs, AVSEEK_FLAG_BACKWARD);
    }
    if (seekRet < 0) {
        seekRet = av_seek_frame(ctx->fmtCtx, -1, seekTargetUs, AVSEEK_FLAG_BACKWARD);
    }
    if (seekRet < 0 && safeStartUs > 0) {
        av_seek_frame(ctx->fmtCtx, -1, startOffsetUs, AVSEEK_FLAG_BACKWARD);
    }

    const int margin = std::clamp<int>(reorderMarginPackets, 8, 128);
    const int cap = std::clamp<int>(maxSamples, 1, 16384);
    std::vector<jlong> ptsList;
    ptsList.reserve(static_cast<size_t>(std::min<int>(cap, 512)));

    int trailing = 0;
    int scannedPackets = 0;
    constexpr int kMaxScannedPackets = 65536;
    while (scannedPackets++ < kMaxScannedPackets) {
        av_packet_unref(ctx->packet);
        const int rd = av_read_frame(ctx->fmtCtx, ctx->packet);
        if (rd < 0) break;
        if (ctx->packet->stream_index != targetIdx) {
            av_packet_unref(ctx->packet);
            continue;
        }
        const int64_t rawTs = (ctx->packet->pts != AV_NOPTS_VALUE) ? ctx->packet->pts : ctx->packet->dts;
        av_packet_unref(ctx->packet);
        if (rawTs == AV_NOPTS_VALUE) continue;
        int64_t ptsUs = av_rescale_q(rawTs, targetStream->time_base, AV_TIME_BASE_Q) - startOffsetUs;
        if (ptsUs < 0) ptsUs = 0;
        if (ptsUs >= safeStartUs && ptsUs < endUs) {
            if (static_cast<int>(ptsList.size()) < cap) {
                ptsList.push_back(static_cast<jlong>(ptsUs));
            }
            trailing = 0;
        } else if (ptsUs >= endUs) {
            if (++trailing >= margin) break;
        }
    }
    av_packet_unref(ctx->packet);

    // 使用稳定排序并保留重复 PTS 条目，确保极端重复时间戳但画面不同的相邻帧不被误吞
    std::stable_sort(ptsList.begin(), ptsList.end());

    jlongArray out = env->NewLongArray(static_cast<jsize>(ptsList.size()));
    if (out != nullptr && !ptsList.empty()) {
        env->SetLongArrayRegion(out, 0, static_cast<jsize>(ptsList.size()), ptsList.data());
    }
    return out;
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeReleaseDemuxer(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<DemuxerContext*>(handle);
    if (ctx != nullptr) {
        ctx->release(env);
        delete ctx;
    }
}

} // extern "C"

