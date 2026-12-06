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
#include <string>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/imgutils.h>
#include <libavutil/opt.h>
#include <libavutil/pixdesc.h>
#include <libavutil/pixfmt.h>
#include <libavutil/version.h>
#include <libswresample/swresample.h>
#include <libswscale/swscale.h>
}

namespace {

constexpr const char* kLogTag = "JustPlayerFFmpeg";
constexpr int kOutputBytesPerSample = 2; // 16-bit PCM

/** 音频软解会话上下文，持有 AVCodecContext、帧缓冲及 SwrContext 重采样器。 */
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

/** 视频软解会话上下文，持有 AVCodecContext、复用帧及 SwsContext 色彩转换器。 */
struct VideoDecoderContext {
    AVCodecContext* codecCtx = nullptr;
    SwsContext* swsCtx = nullptr;
    AVPacket* packet = nullptr;
    AVFrame* frame = nullptr;
    int swsSrcW = 0;
    int swsSrcH = 0;
    AVPixelFormat swsSrcFmt = AV_PIX_FMT_NONE;
    int swsDstW = 0;
    int swsDstH = 0;
    bool hasPendingFrame = false;

    ~VideoDecoderContext() {
        if (swsCtx != nullptr) {
            sws_freeContext(swsCtx);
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

/** 确保重采样上下文匹配当前解码帧的采样率、声道布局与采样格式。 */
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

    AVChannelLayout inLayout;
    if (frame->ch_layout.nb_channels > 0) {
        av_channel_layout_copy(&inLayout, &frame->ch_layout);
    } else {
        av_channel_layout_default(&inLayout, inChannels);
    }

    // 多于 8 声道的音频下混到立体声，避免部分 Android AudioTrack 不支持非常规声道数
    const int targetChannels = inChannels <= 8 ? inChannels : 2;
    AVChannelLayout outLayout;
    av_channel_layout_default(&outLayout, targetChannels);

    SwrContext* swr = nullptr;
    const int ret = swr_alloc_set_opts2(
        &swr,
        &outLayout,
        AV_SAMPLE_FMT_S16,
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

JNIEXPORT jstring JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeGetLicense(
    JNIEnv* env,
    jobject /* thiz */) {
    return env->NewStringUTF(avcodec_license());
}

JNIEXPORT jstring JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeGetConfiguration(
    JNIEnv* env,
    jobject /* thiz */) {
    return env->NewStringUTF(avcodec_configuration());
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
    jbyteArray extraData) {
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
    if (avcodec_open2(ctx->codecCtx, codec, nullptr) < 0) {
        delete ctx;
        return 0;
    }
    ctx->outSampleRate = ctx->codecCtx->sample_rate > 0 ? ctx->codecCtx->sample_rate : sampleRate;
    ctx->outChannels = ctx->codecCtx->ch_layout.nb_channels > 0 ? ctx->codecCtx->ch_layout.nb_channels : channelCount;
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeDecodeAudio(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jobject inputBuffer,
    jint inputSize,
    jobject outputBuffer,
    jint outputCapacity,
    jintArray outFormatInfo) {
    auto* ctx = reinterpret_cast<AudioDecoderContext*>(handle);
    if (ctx == nullptr || outputBuffer == nullptr || outputCapacity <= 0) {
        return -1;
    }
    auto* outBytes = static_cast<uint8_t*>(env->GetDirectBufferAddress(outputBuffer));
    if (outBytes == nullptr) {
        return -1;
    }

    av_packet_unref(ctx->packet);
    if (inputBuffer != nullptr && inputSize > 0) {
        auto* inBytes = static_cast<uint8_t*>(env->GetDirectBufferAddress(inputBuffer));
        if (inBytes == nullptr) {
            return -1;
        }
        ctx->packet->data = inBytes;
        ctx->packet->size = inputSize;
        const int sendRet = avcodec_send_packet(ctx->codecCtx, ctx->packet);
        if (sendRet < 0 && sendRet != AVERROR(EAGAIN)) {
            return sendRet == AVERROR_EOF ? 0 : -2;
        }
    } else {
        avcodec_send_packet(ctx->codecCtx, nullptr);
    }

    int totalWritten = 0;
    while (true) {
        const int recvRet = avcodec_receive_frame(ctx->codecCtx, ctx->frame);
        if (recvRet == AVERROR(EAGAIN) || recvRet == AVERROR_EOF) {
            break;
        }
        if (recvRet < 0) {
            return -3;
        }
        if (!ensureAudioResampler(ctx, ctx->frame)) {
            av_frame_unref(ctx->frame);
            return -4;
        }
        const int remainingBytes = outputCapacity - totalWritten;
        const int maxOutSamples = remainingBytes / (ctx->outChannels * kOutputBytesPerSample);
        if (maxOutSamples <= 0) {
            av_frame_unref(ctx->frame);
            break;
        }
        uint8_t* dstPlanes[1] = {outBytes + totalWritten};
        const int converted = swr_convert(
            ctx->swrCtx,
            dstPlanes,
            maxOutSamples,
            const_cast<const uint8_t**>(ctx->frame->extended_data),
            ctx->frame->nb_samples);
        av_frame_unref(ctx->frame);
        if (converted < 0) {
            return -5;
        }
        totalWritten += converted * ctx->outChannels * kOutputBytesPerSample;
    }

    if (outFormatInfo != nullptr && env->GetArrayLength(outFormatInfo) >= 2) {
        jint info[2] = {ctx->outSampleRate, ctx->outChannels};
        env->SetIntArrayRegion(outFormatInfo, 0, 2, info);
    }
    return totalWritten;
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_FfmpegLibrary_nativeFlushAudioDecoder(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<AudioDecoderContext*>(handle);
    if (ctx != nullptr && ctx->codecCtx != nullptr) {
        avcodec_flush_buffers(ctx->codecCtx);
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
    ctx->packet->dts = ptsUs;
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
