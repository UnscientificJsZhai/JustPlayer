#include <android/bitmap.h>
#include <android/log.h>
#include <ass/ass.h>
#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>

namespace {

constexpr const char* kLogTag = "JustPlayerLibass";
constexpr jint kRenderUnchanged = 0;
constexpr jint kRenderEmpty = 1;
constexpr jint kRenderDrawn = 2;

void libassMessageCallback(int level, const char* fmt, va_list args, void* /* data */) {
    // 仅输出严重错误日志，避免常规字体回退与样式提示刷屏。
    if (level <= 1) {
        __android_log_vprint(ANDROID_LOG_WARN, kLogTag, fmt, args);
    }
}

std::string jstringToStdString(JNIEnv* env, jstring value) {
    if (value == nullptr) {
        return {};
    }
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

size_t trimmedByteLength(const char* data, jsize length) {
    if (data == nullptr || length <= 0) {
        return 0;
    }
    size_t size = static_cast<size_t>(length);
    while (size > 0 && data[size - 1] == '\0') {
        size--;
    }
    return size;
}

struct LibassContext {
    std::mutex mutex;
    ASS_Library* library = nullptr;
    ASS_Renderer* renderer = nullptr;
    ASS_Track* track = nullptr;
    std::string defaultFontPath;
    std::string defaultFamily;
    int lastFrameW = 0;
    int lastFrameH = 0;
    int lastStorageW = 0;
    int lastStorageH = 0;
    uint32_t prevBitmapW = 0;
    uint32_t prevBitmapH = 0;
    int prevDirtyTop = 0;
    int prevDirtyBottom = 0;
    bool trackChangedSinceRender = true;

    void applyFontSettingsLocked() {
        if (renderer == nullptr) {
            return;
        }
        const char* defaultFont = defaultFontPath.empty() ? nullptr : defaultFontPath.c_str();
        const char* family = defaultFamily.empty() ? "sans-serif" : defaultFamily.c_str();
        ass_set_fonts(renderer, defaultFont, family, ASS_FONTPROVIDER_NONE, nullptr, 1);
        trackChangedSinceRender = true;
    }

    ~LibassContext() {
        if (track != nullptr) {
            ass_free_track(track);
            track = nullptr;
        }
        if (renderer != nullptr) {
            ass_renderer_done(renderer);
            renderer = nullptr;
        }
        if (library != nullptr) {
            ass_library_done(library);
            library = nullptr;
        }
    }
};

void blendAssImage(const ASS_Image* img, uint8_t* dstBase, uint32_t dstStride, int frameW, int frameH) {
    const uint32_t opacity = 255u - (img->color & 0xFFu);
    if (opacity == 0u || img->w <= 0 || img->h <= 0 || img->bitmap == nullptr) {
        return;
    }
    const int srcStartX = std::max(0, -img->dst_x);
    const int srcStartY = std::max(0, -img->dst_y);
    const int dstStartX = std::max(0, img->dst_x);
    const int dstStartY = std::max(0, img->dst_y);
    const int dstEndX = std::min(frameW, img->dst_x + img->w);
    const int dstEndY = std::min(frameH, img->dst_y + img->h);
    const int copyW = dstEndX - dstStartX;
    const int copyH = dstEndY - dstStartY;
    if (copyW <= 0 || copyH <= 0) {
        return;
    }

    const uint32_t r = (img->color >> 24) & 0xFFu;
    const uint32_t g = (img->color >> 16) & 0xFFu;
    const uint32_t b = (img->color >> 8) & 0xFFu;

    for (int row = 0; row < copyH; ++row) {
        const uint8_t* srcRow = img->bitmap + static_cast<size_t>(srcStartY + row) * static_cast<size_t>(img->stride) + srcStartX;
        uint8_t* dstRow = dstBase + static_cast<size_t>(dstStartY + row) * static_cast<size_t>(dstStride) +
                          static_cast<size_t>(dstStartX) * 4u;
        for (int col = 0; col < copyW; ++col) {
            const uint32_t k = srcRow[col];
            if (k == 0u) {
                continue;
            }
            const uint32_t srcA = (k * opacity + 127u) / 255u;
            if (srcA == 0u) {
                continue;
            }
            uint8_t* px = dstRow + static_cast<size_t>(col) * 4u;
            const uint32_t srcR = (r * srcA + 127u) / 255u;
            const uint32_t srcG = (g * srcA + 127u) / 255u;
            const uint32_t srcB = (b * srcA + 127u) / 255u;
            if (srcA == 255u) {
                px[0] = static_cast<uint8_t>(srcR);
                px[1] = static_cast<uint8_t>(srcG);
                px[2] = static_cast<uint8_t>(srcB);
                px[3] = 255u;
            } else {
                const uint32_t invA = 255u - srcA;
                px[0] = static_cast<uint8_t>(srcR + (static_cast<uint32_t>(px[0]) * invA + 127u) / 255u);
                px[1] = static_cast<uint8_t>(srcG + (static_cast<uint32_t>(px[1]) * invA + 127u) / 255u);
                px[2] = static_cast<uint8_t>(srcB + (static_cast<uint32_t>(px[2]) * invA + 127u) / 255u);
                px[3] = static_cast<uint8_t>(srcA + (static_cast<uint32_t>(px[3]) * invA + 127u) / 255u);
            }
        }
    }
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeGetVersion(
    JNIEnv* /* env */,
    jobject /* thiz */) {
    return static_cast<jint>(ass_library_version());
}

JNIEXPORT jlong JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeCreateSession(
    JNIEnv* env,
    jobject /* thiz */,
    jstring fontsDir,
    jstring defaultFontPath,
    jstring defaultFamily) {
    auto* ctx = new LibassContext();
    ctx->library = ass_library_init();
    if (ctx->library == nullptr) {
        delete ctx;
        return 0L;
    }
    ass_set_message_cb(ctx->library, libassMessageCallback, nullptr);
    ass_set_extract_fonts(ctx->library, 1);

    const std::string dir = jstringToStdString(env, fontsDir);
    if (!dir.empty()) {
        ass_set_fonts_dir(ctx->library, dir.c_str());
    }

    ctx->renderer = ass_renderer_init(ctx->library);
    if (ctx->renderer == nullptr) {
        delete ctx;
        return 0L;
    }
    ass_set_hinting(ctx->renderer, ASS_HINTING_NONE);
    ctx->defaultFontPath = jstringToStdString(env, defaultFontPath);
    ctx->defaultFamily = jstringToStdString(env, defaultFamily);
    ctx->applyFontSettingsLocked();
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeReleaseSession(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<LibassContext*>(handle);
    if (ctx == nullptr) {
        return;
    }
    delete ctx;
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeClearFonts(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<LibassContext*>(handle);
    if (ctx == nullptr) {
        return;
    }
    std::lock_guard<std::mutex> lock(ctx->mutex);
    if (ctx->library != nullptr) {
        ass_clear_fonts(ctx->library);
        ctx->applyFontSettingsLocked();
    }
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeAddFont(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jstring name,
    jbyteArray data) {
    auto* ctx = reinterpret_cast<LibassContext*>(handle);
    if (ctx == nullptr || data == nullptr) {
        return;
    }
    const std::string fontName = jstringToStdString(env, name);
    const jsize length = env->GetArrayLength(data);
    if (length <= 0) {
        return;
    }
    jbyte* bytes = env->GetByteArrayElements(data, nullptr);
    if (bytes == nullptr) {
        return;
    }
    {
        std::lock_guard<std::mutex> lock(ctx->mutex);
        if (ctx->library != nullptr) {
            ass_add_font(ctx->library, fontName.c_str(), reinterpret_cast<const char*>(bytes), static_cast<int>(length));
            ctx->trackChangedSinceRender = true;
        }
    }
    env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeRefreshFonts(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<LibassContext*>(handle);
    if (ctx == nullptr) {
        return;
    }
    std::lock_guard<std::mutex> lock(ctx->mutex);
    ctx->applyFontSettingsLocked();
}

JNIEXPORT jboolean JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeLoadScript(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jbyteArray scriptUtf8) {
    auto* ctx = reinterpret_cast<LibassContext*>(handle);
    if (ctx == nullptr || scriptUtf8 == nullptr) {
        return JNI_FALSE;
    }
    const jsize rawLength = env->GetArrayLength(scriptUtf8);
    if (rawLength <= 0) {
        return JNI_FALSE;
    }
    jbyte* bytes = env->GetByteArrayElements(scriptUtf8, nullptr);
    if (bytes == nullptr) {
        return JNI_FALSE;
    }
    const char* rawPtr = reinterpret_cast<const char*>(bytes);
    const size_t cleanSize = trimmedByteLength(rawPtr, rawLength);
    jboolean ok = JNI_FALSE;
    {
        std::lock_guard<std::mutex> lock(ctx->mutex);
        if (ctx->track != nullptr) {
            ass_free_track(ctx->track);
            ctx->track = nullptr;
        }
        if (ctx->library != nullptr && cleanSize > 0) {
            // ass_read_memory 参数类型为 char*，内部可能会就地修改，需传入可写缓冲或拷贝。
            std::string mutableCopy(rawPtr, cleanSize);
            ctx->track = ass_read_memory(ctx->library, mutableCopy.data(), mutableCopy.size(), nullptr);
            ctx->trackChangedSinceRender = true;
            ok = (ctx->track != nullptr) ? JNI_TRUE : JNI_FALSE;
        }
    }
    env->ReleaseByteArrayElements(scriptUtf8, bytes, JNI_ABORT);
    return ok;
}

JNIEXPORT jboolean JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeInitStreamTrack(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jbyteArray codecPrivateUtf8) {
    auto* ctx = reinterpret_cast<LibassContext*>(handle);
    if (ctx == nullptr) {
        return JNI_FALSE;
    }
    std::string headerCopy;
    if (codecPrivateUtf8 != nullptr) {
        const jsize rawLength = env->GetArrayLength(codecPrivateUtf8);
        if (rawLength > 0) {
            jbyte* bytes = env->GetByteArrayElements(codecPrivateUtf8, nullptr);
            if (bytes != nullptr) {
                const char* rawPtr = reinterpret_cast<const char*>(bytes);
                const size_t cleanSize = trimmedByteLength(rawPtr, rawLength);
                if (cleanSize > 0) {
                    headerCopy.assign(rawPtr, cleanSize);
                }
                env->ReleaseByteArrayElements(codecPrivateUtf8, bytes, JNI_ABORT);
            }
        }
    }
    std::lock_guard<std::mutex> lock(ctx->mutex);
    if (ctx->track != nullptr) {
        ass_free_track(ctx->track);
        ctx->track = nullptr;
    }
    if (ctx->library == nullptr) {
        return JNI_FALSE;
    }
    ctx->track = ass_new_track(ctx->library);
    if (ctx->track == nullptr) {
        return JNI_FALSE;
    }
    if (!headerCopy.empty()) {
        ass_process_codec_private(ctx->track, headerCopy.data(), static_cast<int>(headerCopy.size()));
    }
    ctx->trackChangedSinceRender = true;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeProcessChunk(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jbyteArray chunkUtf8,
    jlong startMs,
    jlong durationMs) {
    auto* ctx = reinterpret_cast<LibassContext*>(handle);
    if (ctx == nullptr || chunkUtf8 == nullptr) {
        return;
    }
    const jsize rawLength = env->GetArrayLength(chunkUtf8);
    if (rawLength <= 0) {
        return;
    }
    jbyte* bytes = env->GetByteArrayElements(chunkUtf8, nullptr);
    if (bytes == nullptr) {
        return;
    }
    const char* rawPtr = reinterpret_cast<const char*>(bytes);
    const size_t cleanSize = trimmedByteLength(rawPtr, rawLength);
    if (cleanSize > 0) {
        std::string mutableCopy(rawPtr, cleanSize);
        std::lock_guard<std::mutex> lock(ctx->mutex);
        if (ctx->track != nullptr) {
            ass_process_chunk(
                ctx->track,
                mutableCopy.data(),
                static_cast<int>(mutableCopy.size()),
                static_cast<long long>(startMs),
                static_cast<long long>(std::max<jlong>(1L, durationMs)));
            ctx->trackChangedSinceRender = true;
        }
    }
    env->ReleaseByteArrayElements(chunkUtf8, bytes, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeProcessDialogue(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jbyteArray lineUtf8) {
    auto* ctx = reinterpret_cast<LibassContext*>(handle);
    if (ctx == nullptr || lineUtf8 == nullptr) {
        return;
    }
    const jsize rawLength = env->GetArrayLength(lineUtf8);
    if (rawLength <= 0) {
        return;
    }
    jbyte* bytes = env->GetByteArrayElements(lineUtf8, nullptr);
    if (bytes == nullptr) {
        return;
    }
    const char* rawPtr = reinterpret_cast<const char*>(bytes);
    const size_t cleanSize = trimmedByteLength(rawPtr, rawLength);
    if (cleanSize > 0) {
        std::string mutableCopy(rawPtr, cleanSize);
        std::lock_guard<std::mutex> lock(ctx->mutex);
        if (ctx->track != nullptr) {
            ass_process_data(ctx->track, mutableCopy.data(), static_cast<int>(mutableCopy.size()));
            ctx->trackChangedSinceRender = true;
        }
    }
    env->ReleaseByteArrayElements(lineUtf8, bytes, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeFlushEvents(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle) {
    auto* ctx = reinterpret_cast<LibassContext*>(handle);
    if (ctx == nullptr) {
        return;
    }
    std::lock_guard<std::mutex> lock(ctx->mutex);
    if (ctx->track != nullptr) {
        ass_flush_events(ctx->track);
        ctx->trackChangedSinceRender = true;
    }
}

JNIEXPORT jint JNICALL
Java_com_unscientificjszhai_justplayer_player_ffmpeg_LibassBridge_nativeRenderFrame(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jlong timeMs,
    jint frameW,
    jint frameH,
    jint storageW,
    jint storageH,
    jboolean forceRedraw,
    jobject bitmap,
    jintArray outBounds) {
    auto* ctx = reinterpret_cast<LibassContext*>(handle);
    if (ctx == nullptr || bitmap == nullptr || frameW <= 0 || frameH <= 0) {
        return kRenderEmpty;
    }
    std::lock_guard<std::mutex> lock(ctx->mutex);
    if (ctx->renderer == nullptr || ctx->track == nullptr) {
        return kRenderEmpty;
    }

    const int effStorageW = (storageW > 0) ? storageW : frameW;
    const int effStorageH = (storageH > 0) ? storageH : frameH;
    bool dimsChanged = false;
    if (ctx->lastFrameW != frameW || ctx->lastFrameH != frameH ||
        ctx->lastStorageW != effStorageW || ctx->lastStorageH != effStorageH) {
        ass_set_frame_size(ctx->renderer, frameW, frameH);
        ass_set_storage_size(ctx->renderer, effStorageW, effStorageH);
        ass_set_pixel_aspect(ctx->renderer, 1.0);
        ctx->lastFrameW = frameW;
        ctx->lastFrameH = frameH;
        ctx->lastStorageW = effStorageW;
        ctx->lastStorageH = effStorageH;
        dimsChanged = true;
    }

    int detectChange = 0;
    ASS_Image* head = ass_render_frame(ctx->renderer, ctx->track, static_cast<long long>(timeMs), &detectChange);
    const bool mustRedraw = (forceRedraw == JNI_TRUE) || dimsChanged || ctx->trackChangedSinceRender;
    ctx->trackChangedSinceRender = false;
    if (!mustRedraw && detectChange == 0) {
        return kRenderUnchanged;
    }

    int minX = frameW;
    int minY = frameH;
    int maxX = 0;
    int maxY = 0;
    for (const ASS_Image* img = head; img != nullptr; img = img->next) {
        if (img->w <= 0 || img->h <= 0 || (img->color & 0xFFu) == 0xFFu || img->bitmap == nullptr) {
            continue;
        }
        const int x0 = std::max(0, img->dst_x);
        const int y0 = std::max(0, img->dst_y);
        const int x1 = std::min(frameW, img->dst_x + img->w);
        const int y1 = std::min(frameH, img->dst_y + img->h);
        if (x1 > x0 && y1 > y0) {
            minX = std::min(minX, x0);
            minY = std::min(minY, y0);
            maxX = std::max(maxX, x1);
            maxY = std::max(maxY, y1);
        }
    }
    if (maxX <= minX || maxY <= minY) {
        return kRenderEmpty;
    }

    AndroidBitmapInfo info{};
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        static_cast<int>(info.width) != frameW ||
        static_cast<int>(info.height) != frameH) {
        return kRenderEmpty;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || pixels == nullptr) {
        return kRenderEmpty;
    }

    auto* dstBase = static_cast<uint8_t*>(pixels);
    const bool fullClear = (forceRedraw == JNI_TRUE) ||
                           ctx->prevBitmapW != info.width ||
                           ctx->prevBitmapH != info.height;
    if (fullClear) {
        std::memset(dstBase, 0, static_cast<size_t>(info.stride) * static_cast<size_t>(info.height));
    } else if (ctx->prevDirtyBottom > ctx->prevDirtyTop) {
        const int clearTop = std::clamp(ctx->prevDirtyTop, 0, frameH);
        const int clearBottom = std::clamp(ctx->prevDirtyBottom, clearTop, frameH);
        if (clearBottom > clearTop) {
            std::memset(
                dstBase + static_cast<size_t>(clearTop) * static_cast<size_t>(info.stride),
                0,
                static_cast<size_t>(clearBottom - clearTop) * static_cast<size_t>(info.stride));
        }
    }

    for (const ASS_Image* img = head; img != nullptr; img = img->next) {
        blendAssImage(img, dstBase, info.stride, frameW, frameH);
    }

    AndroidBitmap_unlockPixels(env, bitmap);

    ctx->prevBitmapW = info.width;
    ctx->prevBitmapH = info.height;
    ctx->prevDirtyTop = minY;
    ctx->prevDirtyBottom = maxY;

    if (outBounds != nullptr && env->GetArrayLength(outBounds) >= 4) {
        const jint bounds[4] = {minX, minY, maxX, maxY};
        env->SetIntArrayRegion(outBounds, 0, 4, bounds);
    }
    return kRenderDrawn;
}

}  // extern "C"
