cmake_minimum_required(VERSION 3.22.1)
project("justplayer_ffmpeg_jni" LANGUAGES C CXX)

# 严格使用官方 FFmpeg 9.1 源码包并以纯 LGPL-2.1 动态库模式交叉编译
set(FFMPEG_VERSION "9.1")
set(FFMPEG_URL "https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz")
set(FFMPEG_SHA256 "1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433")

get_filename_component(REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
set(FFMPEG_CACHE_ROOT "${REPO_ROOT}/.gradle/ffmpeg-cache")
set(FFMPEG_TARBALL "${FFMPEG_CACHE_ROOT}/ffmpeg-${FFMPEG_VERSION}.tar.xz")
set(FFMPEG_INSTALL_DIR "${FFMPEG_CACHE_ROOT}/install-lgpl21-v2/${ANDROID_ABI}")
set(FFMPEG_LIB_DIR "${FFMPEG_INSTALL_DIR}/lib")
set(FFMPEG_INC_DIR "${FFMPEG_INSTALL_DIR}/include")

set(FFMPEG_SHARED_LIBS
    "${FFMPEG_LIB_DIR}/libavutil.so"
    "${FFMPEG_LIB_DIR}/libswresample.so"
    "${FFMPEG_LIB_DIR}/libswscale.so"
    "${FFMPEG_LIB_DIR}/libavcodec.so"
    "${FFMPEG_LIB_DIR}/libavformat.so"
)

file(MAKE_DIRECTORY "${FFMPEG_CACHE_ROOT}")
# 多 ABI 与 Debug/Release 并行配置 CMake 时通过文件锁串行化同 ABI 下载与编译，避免临时文件竞态
file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-download.lock" DIRECTORY)

if(NOT EXISTS "${FFMPEG_TARBALL}")
    set(_tmp_tarball "${FFMPEG_TARBALL}.${ANDROID_ABI}.${CMAKE_BUILD_TYPE}.tmp")
    message(STATUS "正在下载官方 FFmpeg ${FFMPEG_VERSION} 源码包...")
    file(DOWNLOAD "${FFMPEG_URL}" "${_tmp_tarball}"
        EXPECTED_HASH "SHA256=${FFMPEG_SHA256}"
        SHOW_PROGRESS
        STATUS _dl_status
    )
    list(GET _dl_status 0 _dl_code)
    if(NOT _dl_code EQUAL 0)
        file(REMOVE "${_tmp_tarball}")
        file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-download.lock" DIRECTORY RELEASE)
        message(FATAL_ERROR "下载 FFmpeg ${FFMPEG_VERSION} 失败：${_dl_status}")
    endif()
    file(RENAME "${_tmp_tarball}" "${FFMPEG_TARBALL}")
else()
    file(SHA256 "${FFMPEG_TARBALL}" _actual_sha256)
    if(NOT "${_actual_sha256}" STREQUAL "${FFMPEG_SHA256}")
        file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-download.lock" DIRECTORY RELEASE)
        message(FATAL_ERROR "缓存的 FFmpeg 源码包 SHA256 不匹配：${_actual_sha256}")
    endif()
endif()
file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-download.lock" DIRECTORY RELEASE)

file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-build-${ANDROID_ABI}.lock" DIRECTORY)
set(FFMPEG_READY TRUE)
foreach(_lib IN LISTS FFMPEG_SHARED_LIBS)
    if(NOT EXISTS "${_lib}")
        set(FFMPEG_READY FALSE)
    endif()
endforeach()
if(NOT EXISTS "${FFMPEG_INC_DIR}/libavcodec/avcodec.h" OR NOT EXISTS "${FFMPEG_INC_DIR}/libavformat/avformat.h")
    set(FFMPEG_READY FALSE)
endif()

if(NOT FFMPEG_READY)
    set(FFMPEG_BUILD_WORK "${CMAKE_CURRENT_BINARY_DIR}/ffmpeg-work")
    file(REMOVE_RECURSE "${FFMPEG_BUILD_WORK}")
    file(MAKE_DIRECTORY "${FFMPEG_BUILD_WORK}")

    message(STATUS "正在解压 FFmpeg ${FFMPEG_VERSION} 源码...")
    file(ARCHIVE_EXTRACT INPUT "${FFMPEG_TARBALL}" DESTINATION "${FFMPEG_BUILD_WORK}")
    set(FFMPEG_SRC_DIR "${FFMPEG_BUILD_WORK}/ffmpeg-${FFMPEG_VERSION}")
    set(FFMPEG_OBJ_DIR "${FFMPEG_BUILD_WORK}/build-${ANDROID_ABI}")
    file(MAKE_DIRECTORY "${FFMPEG_OBJ_DIR}")

    set(FFMPEG_API_LEVEL 29)
    set(TOOLCHAIN_BIN "${ANDROID_TOOLCHAIN_ROOT}/bin")
    set(TOOLCHAIN_SYSROOT "${ANDROID_TOOLCHAIN_ROOT}/sysroot")

    set(FF_EXTRA_CONFIG_ARGS "")
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        set(FF_ARCH "aarch64")
        set(FF_CPU "armv8-a")
        set(FF_TRIPLE "aarch64-linux-android${FFMPEG_API_LEVEL}")
    elseif(ANDROID_ABI STREQUAL "x86_64")
        set(FF_ARCH "x86_64")
        set(FF_CPU "x86-64")
        set(FF_TRIPLE "x86_64-linux-android${FFMPEG_API_LEVEL}")
        find_program(NASM_EXECUTABLE NAMES nasm)
        if(NASM_EXECUTABLE)
            list(APPEND FF_EXTRA_CONFIG_ARGS "--x86asmexe=${NASM_EXECUTABLE}")
        else()
            list(APPEND FF_EXTRA_CONFIG_ARGS "--disable-x86asm")
        endif()
    elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
        set(FF_ARCH "arm")
        set(FF_CPU "armv7-a")
        set(FF_TRIPLE "armv7a-linux-androideabi${FFMPEG_API_LEVEL}")
        list(APPEND FF_EXTRA_CONFIG_ARGS "--enable-neon" "--enable-thumb")
    else()
        message(FATAL_ERROR "不支持的 Android ABI：${ANDROID_ABI}")
    endif()

    set(FF_CC "${TOOLCHAIN_BIN}/${FF_TRIPLE}-clang")
    set(FF_CXX "${TOOLCHAIN_BIN}/${FF_TRIPLE}-clang++")
    set(FF_AR "${TOOLCHAIN_BIN}/llvm-ar")
    set(FF_NM "${TOOLCHAIN_BIN}/llvm-nm")
    set(FF_RANLIB "${TOOLCHAIN_BIN}/llvm-ranlib")
    set(FF_STRIP "${TOOLCHAIN_BIN}/llvm-strip")

    find_program(MAKE_EXECUTABLE NAMES make HINTS "${TOOLCHAIN_BIN}" "/usr/bin" "/opt/homebrew/bin")
    if(NOT MAKE_EXECUTABLE)
        message(FATAL_ERROR "未找到可用的 make 构建工具")
    endif()

    include(ProcessorCount)
    ProcessorCount(NPROC)
    if(NPROC EQUAL 0)
        set(NPROC 4)
    endif()

    set(FFMPEG_STAGING_DIR "${FFMPEG_BUILD_WORK}/staging-${ANDROID_ABI}")
    file(MAKE_DIRECTORY "${FFMPEG_STAGING_DIR}")

    set(FFMPEG_DECODERS
        "h264,hevc,vp8,vp9,mpeg4,mpeg2video,mpeg1video,msmpeg4v2,msmpeg4v3,vc1,wmv3,mjpeg,dnxhd,prores,aac,aac_latm,ac3,eac3,dca,truehd,mlp,flac,alac,opus,vorbis,mp3,mp3float,mp2,amrnb,amrwb,pcm_s16le,pcm_s16be,pcm_s24le,pcm_s24be,pcm_s32le,pcm_s32be,pcm_f32le,pcm_f32be,pcm_f64le,pcm_u8,pcm_mulaw,pcm_alaw"
    )
    set(FFMPEG_PARSERS
        "h264,hevc,vp8,vp9,mpeg4video,mpegvideo,vc1,mjpeg,mpegaudio,aac,aac_latm,ac3,dca,flac,opus,vorbis"
    )
    set(FFMPEG_DEMUXERS
        "mxf,asf,avi,flv,matroska,mov,mpegps,mpegts,ogg,wav"
    )
    set(FFMPEG_BSFS
        "h264_mp4toannexb,hevc_mp4toannexb"
    )

    message(STATUS "正在以严格 LGPL-2.1 模式配置 FFmpeg ${FFMPEG_VERSION} (${ANDROID_ABI})...")
    execute_process(
        COMMAND "${FFMPEG_SRC_DIR}/configure"
            "--prefix=${FFMPEG_STAGING_DIR}"
            "--target-os=android"
            "--arch=${FF_ARCH}"
            "--cpu=${FF_CPU}"
            "--enable-cross-compile"
            "--cc=${FF_CC}"
            "--cxx=${FF_CXX}"
            "--ar=${FF_AR}"
            "--nm=${FF_NM}"
            "--ranlib=${FF_RANLIB}"
            "--strip=${FF_STRIP}"
            "--sysroot=${TOOLCHAIN_SYSROOT}"
            "--extra-cflags=-O3 -fPIC"
            "--extra-ldflags=-Wl,-z,max-page-size=16384"
            "--disable-gpl"
            "--disable-version3"
            "--disable-nonfree"
            "--enable-shared"
            "--disable-static"
            "--disable-autodetect"
            "--enable-zlib"
            "--disable-programs"
            "--disable-doc"
            "--disable-avdevice"
            "--disable-avfilter"
            "--enable-avformat"
            "--disable-network"
            "--disable-everything"
            "--enable-swresample"
            "--enable-swscale"
            "--enable-decoder=${FFMPEG_DECODERS}"
            "--enable-parser=${FFMPEG_PARSERS}"
            "--enable-demuxer=${FFMPEG_DEMUXERS}"
            "--enable-bsf=${FFMPEG_BSFS}"
            ${FF_EXTRA_CONFIG_ARGS}
        WORKING_DIRECTORY "${FFMPEG_OBJ_DIR}"
        RESULT_VARIABLE _cfg_result
    )
    if(NOT _cfg_result EQUAL 0)
        message(FATAL_ERROR "FFmpeg configure 失败，退出码：${_cfg_result}")
    endif()

    message(STATUS "正在编译 FFmpeg ${FFMPEG_VERSION} (${ANDROID_ABI}, -j${NPROC})...")
    execute_process(
        COMMAND "${MAKE_EXECUTABLE}" "-j${NPROC}"
        WORKING_DIRECTORY "${FFMPEG_OBJ_DIR}"
        RESULT_VARIABLE _make_result
    )
    if(NOT _make_result EQUAL 0)
        message(FATAL_ERROR "FFmpeg make 编译失败，退出码：${_make_result}")
    endif()

    execute_process(
        COMMAND "${MAKE_EXECUTABLE}" "install"
        WORKING_DIRECTORY "${FFMPEG_OBJ_DIR}"
        RESULT_VARIABLE _install_result
    )
    if(NOT _install_result EQUAL 0)
        message(FATAL_ERROR "FFmpeg make install 失败，退出码：${_install_result}")
    endif()

    # 将编好的产物原子化同步至持久缓存目录，支持增量复用与 clean 后免重编
    file(REMOVE_RECURSE "${FFMPEG_INSTALL_DIR}")
    file(MAKE_DIRECTORY "${FFMPEG_CACHE_ROOT}/install-lgpl21-v2")
    file(RENAME "${FFMPEG_STAGING_DIR}" "${FFMPEG_INSTALL_DIR}")
    file(REMOVE_RECURSE "${FFMPEG_BUILD_WORK}")
endif()
file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)

# 声明五个 FFmpeg 纯 LGPL 动态库导入目标
foreach(_name IN ITEMS avutil swresample swscale avcodec avformat)
    add_library("ffmpeg_${_name}" SHARED IMPORTED)
    set_target_properties("ffmpeg_${_name}" PROPERTIES
        IMPORTED_LOCATION "${FFMPEG_LIB_DIR}/lib${_name}.so"
        INTERFACE_INCLUDE_DIRECTORIES "${FFMPEG_INC_DIR}"
    )
endforeach()

# 将五个 FFmpeg 动态库同步至 AGP 输出目录，确保 APK 打包完整
if(CMAKE_LIBRARY_OUTPUT_DIRECTORY)
    file(MAKE_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")
    foreach(_lib IN LISTS FFMPEG_SHARED_LIBS)
        file(COPY "${_lib}" DESTINATION "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")
    endforeach()
endif()

add_library(justplayer_ffmpeg_jni SHARED
    justplayer_ffmpeg_jni.cpp
)

target_include_directories(justplayer_ffmpeg_jni PRIVATE
    "${FFMPEG_INC_DIR}"
)

target_link_options(justplayer_ffmpeg_jni PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(justplayer_ffmpeg_jni
    ffmpeg_avformat
    ffmpeg_avcodec
    ffmpeg_swscale
    ffmpeg_swresample
    ffmpeg_avutil
    android
    log
    z
)

# 每次链接 JNI 库后确保 FFmpeg 动态库位于同一输出目录，防止增量清理丢失
add_custom_command(TARGET justplayer_ffmpeg_jni POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E copy_if_different
        ${FFMPEG_SHARED_LIBS}
        "$<TARGET_FILE_DIR:justplayer_ffmpeg_jni>"
    COMMENT "同步 FFmpeg LGPL 动态库到 APK 输出目录"
)
