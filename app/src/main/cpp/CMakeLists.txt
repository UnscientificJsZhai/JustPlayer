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
# 多 ABI 与 Debug/Release 并行配置 CMake 时通过文件锁串行化同 ABI 编译，避免临时文件竞态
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
            file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)
            message(FATAL_ERROR "下载 FFmpeg ${FFMPEG_VERSION} 失败：${_dl_status}")
        endif()
        file(RENAME "${_tmp_tarball}" "${FFMPEG_TARBALL}")
    else()
        file(SHA256 "${FFMPEG_TARBALL}" _actual_sha256)
        if(NOT "${_actual_sha256}" STREQUAL "${FFMPEG_SHA256}")
            file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-download.lock" DIRECTORY RELEASE)
            file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)
            message(FATAL_ERROR "缓存的 FFmpeg 源码包 SHA256 不匹配：${_actual_sha256}")
        endif()
    endif()
    file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-download.lock" DIRECTORY RELEASE)
endif()

# 共享 NDK 工具链与并发度变量（供 FFmpeg 与 libass 技术栈共同复用）
set(NATIVE_API_LEVEL 29)
set(TOOLCHAIN_BIN "${ANDROID_TOOLCHAIN_ROOT}/bin")
set(TOOLCHAIN_SYSROOT "${ANDROID_TOOLCHAIN_ROOT}/sysroot")

set(FF_EXTRA_CONFIG_ARGS "")
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(FF_ARCH "aarch64")
    set(FF_CPU "armv8-a")
    set(AUTOTOOLS_HOST "aarch64-linux-android")
    set(FF_TRIPLE "${AUTOTOOLS_HOST}${NATIVE_API_LEVEL}")
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(FF_ARCH "x86_64")
    set(FF_CPU "x86-64")
    set(AUTOTOOLS_HOST "x86_64-linux-android")
    set(FF_TRIPLE "${AUTOTOOLS_HOST}${NATIVE_API_LEVEL}")
    find_program(NASM_EXECUTABLE NAMES nasm)
    if(NASM_EXECUTABLE)
        list(APPEND FF_EXTRA_CONFIG_ARGS "--x86asmexe=${NASM_EXECUTABLE}")
    else()
        list(APPEND FF_EXTRA_CONFIG_ARGS "--disable-x86asm")
    endif()
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(FF_ARCH "arm")
    set(FF_CPU "armv7-a")
    set(AUTOTOOLS_HOST "armv7a-linux-androideabi")
    set(FF_TRIPLE "${AUTOTOOLS_HOST}${NATIVE_API_LEVEL}")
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
set(FF_READELF "${TOOLCHAIN_BIN}/llvm-readelf")

find_program(MAKE_EXECUTABLE NAMES make HINTS "${TOOLCHAIN_BIN}" "/usr/bin" "/opt/homebrew/bin" NO_CMAKE_FIND_ROOT_PATH)
if(NOT MAKE_EXECUTABLE)
    message(FATAL_ERROR "未找到可用的 make 构建工具")
endif()

get_filename_component(CMAKE_BIN_DIR "${CMAKE_COMMAND}" DIRECTORY)
find_program(NINJA_EXECUTABLE NAMES ninja HINTS "${CMAKE_BIN_DIR}" "/usr/bin" "/opt/homebrew/bin" NO_CMAKE_FIND_ROOT_PATH)
if(NOT NINJA_EXECUTABLE)
    message(FATAL_ERROR "未找到可用的 ninja 构建工具")
endif()

find_program(HOST_CC NAMES cc clang gcc PATHS "/usr/bin" "/bin" NO_CMAKE_FIND_ROOT_PATH)
if(NOT HOST_CC)
    message(FATAL_ERROR "未找到宿主机 C 编译器")
endif()

include(ProcessorCount)
ProcessorCount(NPROC)
if(NPROC EQUAL 0)
    set(NPROC 4)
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

# ==============================================================================
# 原生 libass 字幕渲染技术栈：
# - FreeType 2.13.3 (FTL 许可，静态链接 PIC)
# - FriBidi 1.0.16 (LGPL-2.1-or-later 许可，动态链接 libfribidi.so)
# - HarfBuzz 10.2.0 (Old-MIT 许可，静态链接 PIC)
# - libass 0.17.4 (ISC 许可，静态链接 PIC)
# ==============================================================================
set(FREETYPE_VERSION "2.13.3")
set(FREETYPE_URL "https://download.savannah.gnu.org/releases/freetype/freetype-${FREETYPE_VERSION}.tar.xz")
set(FREETYPE_FALLBACK_URL "https://downloads.sourceforge.net/project/freetype/freetype2/${FREETYPE_VERSION}/freetype-${FREETYPE_VERSION}.tar.xz")
set(FREETYPE_SHA256 "0550350666d427c74daeb85d5ac7bb353acba5f76956395995311a9c6f063289")
set(FREETYPE_TARBALL "${FFMPEG_CACHE_ROOT}/freetype-${FREETYPE_VERSION}.tar.xz")

set(FRIBIDI_VERSION "1.0.16")
set(FRIBIDI_URL "https://github.com/fribidi/fribidi/releases/download/v${FRIBIDI_VERSION}/fribidi-${FRIBIDI_VERSION}.tar.xz")
set(FRIBIDI_SHA256 "1b1cde5b235d40479e91be2f0e88a309e3214c8ab470ec8a2744d82a5a9ea05c")
set(FRIBIDI_TARBALL "${FFMPEG_CACHE_ROOT}/fribidi-${FRIBIDI_VERSION}.tar.xz")

set(HARFBUZZ_VERSION "10.2.0")
set(HARFBUZZ_URL "https://github.com/harfbuzz/harfbuzz/releases/download/${HARFBUZZ_VERSION}/harfbuzz-${HARFBUZZ_VERSION}.tar.xz")
set(HARFBUZZ_SHA256 "620e3468faec2ea8685d32c46a58469b850ef63040b3565cde05959825b48227")
set(HARFBUZZ_TARBALL "${FFMPEG_CACHE_ROOT}/harfbuzz-${HARFBUZZ_VERSION}.tar.xz")

set(LIBASS_VERSION "0.17.4")
set(LIBASS_URL "https://github.com/libass/libass/releases/download/${LIBASS_VERSION}/libass-${LIBASS_VERSION}.tar.xz")
set(LIBASS_SHA256 "78f1179b838d025e9c26e8fef33f8092f65611444ffa1bfc0cfac6a33511a05a")
set(LIBASS_TARBALL "${FFMPEG_CACHE_ROOT}/libass-${LIBASS_VERSION}.tar.xz")

set(ASS_INSTALL_DIR "${FFMPEG_CACHE_ROOT}/libass-stack-v1/${ANDROID_ABI}")
set(ASS_LIB_DIR "${ASS_INSTALL_DIR}/lib")
set(ASS_INC_DIR "${ASS_INSTALL_DIR}/include")

function(justplayer_ensure_tarball _name _tarball _url _fallback_url _sha256)
    if(NOT EXISTS "${_tarball}")
        set(_tmp "${_tarball}.${ANDROID_ABI}.${CMAKE_BUILD_TYPE}.tmp")
        message(STATUS "正在下载 ${_name} 源码包...")
        file(DOWNLOAD "${_url}" "${_tmp}"
            EXPECTED_HASH "SHA256=${_sha256}"
            SHOW_PROGRESS
            STATUS _dl_status
        )
        list(GET _dl_status 0 _dl_code)
        if(NOT _dl_code EQUAL 0 AND NOT "${_fallback_url}" STREQUAL "")
            file(REMOVE "${_tmp}")
            message(STATUS "${_name} 主地址下载失败，尝试备用镜像...")
            file(DOWNLOAD "${_fallback_url}" "${_tmp}"
                EXPECTED_HASH "SHA256=${_sha256}"
                SHOW_PROGRESS
                STATUS _dl_status
            )
            list(GET _dl_status 0 _dl_code)
        endif()
        if(NOT _dl_code EQUAL 0)
            file(REMOVE "${_tmp}")
            file(LOCK "${FFMPEG_CACHE_ROOT}/libass-download.lock" DIRECTORY RELEASE)
            message(FATAL_ERROR "下载 ${_name} 失败：${_dl_status}")
        endif()
        file(RENAME "${_tmp}" "${_tarball}")
    else()
        file(SHA256 "${_tarball}" _actual_sha256)
        if(NOT "${_actual_sha256}" STREQUAL "${_sha256}")
            file(LOCK "${FFMPEG_CACHE_ROOT}/libass-download.lock" DIRECTORY RELEASE)
            message(FATAL_ERROR "缓存的 ${_name} 源码包 SHA256 不匹配：${_actual_sha256}")
        endif()
    endif()
endfunction()

file(LOCK "${FFMPEG_CACHE_ROOT}/libass-build-${ANDROID_ABI}.lock" DIRECTORY)
set(LIBASS_STACK_READY TRUE)
foreach(_artifact IN ITEMS
    "${ASS_LIB_DIR}/libfreetype.a"
    "${ASS_LIB_DIR}/libfribidi.so"
    "${ASS_LIB_DIR}/libharfbuzz.a"
    "${ASS_LIB_DIR}/libass.a"
    "${ASS_INC_DIR}/ass/ass.h"
)
    if(NOT EXISTS "${_artifact}")
        set(LIBASS_STACK_READY FALSE)
    endif()
endforeach()

if(NOT LIBASS_STACK_READY)
    file(LOCK "${FFMPEG_CACHE_ROOT}/libass-download.lock" DIRECTORY)
    justplayer_ensure_tarball("FreeType ${FREETYPE_VERSION}" "${FREETYPE_TARBALL}" "${FREETYPE_URL}" "${FREETYPE_FALLBACK_URL}" "${FREETYPE_SHA256}")
    justplayer_ensure_tarball("FriBidi ${FRIBIDI_VERSION}" "${FRIBIDI_TARBALL}" "${FRIBIDI_URL}" "" "${FRIBIDI_SHA256}")
    justplayer_ensure_tarball("HarfBuzz ${HARFBUZZ_VERSION}" "${HARFBUZZ_TARBALL}" "${HARFBUZZ_URL}" "" "${HARFBUZZ_SHA256}")
    justplayer_ensure_tarball("libass ${LIBASS_VERSION}" "${LIBASS_TARBALL}" "${LIBASS_URL}" "" "${LIBASS_SHA256}")
    file(LOCK "${FFMPEG_CACHE_ROOT}/libass-download.lock" DIRECTORY RELEASE)

    set(ASS_BUILD_WORK "${CMAKE_CURRENT_BINARY_DIR}/libass-work")
    file(REMOVE_RECURSE "${ASS_BUILD_WORK}")
    file(MAKE_DIRECTORY "${ASS_BUILD_WORK}")

    set(ASS_STAGING_DIR "${ASS_BUILD_WORK}/staging-${ANDROID_ABI}")
    file(MAKE_DIRECTORY "${ASS_STAGING_DIR}")

    # 1. 编译 FreeType 2.13.3 (静态库 PIC, FTL)
    message(STATUS "正在编译 FreeType ${FREETYPE_VERSION} (${ANDROID_ABI})...")
    file(ARCHIVE_EXTRACT INPUT "${FREETYPE_TARBALL}" DESTINATION "${ASS_BUILD_WORK}")
    set(FT_SRC_DIR "${ASS_BUILD_WORK}/freetype-${FREETYPE_VERSION}")
    set(FT_OBJ_DIR "${ASS_BUILD_WORK}/build-freetype-${ANDROID_ABI}")
    execute_process(
        COMMAND "${CMAKE_COMMAND}"
            -S "${FT_SRC_DIR}"
            -B "${FT_OBJ_DIR}"
            -G Ninja
            "-DCMAKE_MAKE_PROGRAM=${NINJA_EXECUTABLE}"
            "-DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}"
            "-DANDROID_ABI=${ANDROID_ABI}"
            "-DANDROID_PLATFORM=android-${NATIVE_API_LEVEL}"
            "-DANDROID_STL=c++_static"
            "-DCMAKE_BUILD_TYPE=Release"
            "-DCMAKE_INSTALL_PREFIX=${ASS_STAGING_DIR}"
            "-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
            "-DBUILD_SHARED_LIBS=OFF"
            "-DFT_DISABLE_ZLIB=OFF"
            "-DFT_DISABLE_BZIP2=ON"
            "-DFT_DISABLE_PNG=ON"
            "-DFT_DISABLE_HARFBUZZ=ON"
            "-DFT_DISABLE_BROTLI=ON"
        RESULT_VARIABLE _ft_cfg_res
    )
    if(NOT _ft_cfg_res EQUAL 0)
        message(FATAL_ERROR "FreeType CMake 配置失败，退出码：${_ft_cfg_res}")
    endif()
    execute_process(
        COMMAND "${CMAKE_COMMAND}" --build "${FT_OBJ_DIR}" --parallel "${NPROC}"
        RESULT_VARIABLE _ft_build_res
    )
    if(NOT _ft_build_res EQUAL 0)
        message(FATAL_ERROR "FreeType 编译失败，退出码：${_ft_build_res}")
    endif()
    execute_process(
        COMMAND "${CMAKE_COMMAND}" --install "${FT_OBJ_DIR}"
        RESULT_VARIABLE _ft_install_res
    )
    if(NOT _ft_install_res EQUAL 0)
        message(FATAL_ERROR "FreeType 安装失败，退出码：${_ft_install_res}")
    endif()

    # 2. 编译 FriBidi 1.0.16 (独立 LGPL-2.1 动态库 libfribidi.so, 16KB 页对齐)
    message(STATUS "正在以 LGPL-2.1 动态库模式编译 FriBidi ${FRIBIDI_VERSION} (${ANDROID_ABI})...")
    file(ARCHIVE_EXTRACT INPUT "${FRIBIDI_TARBALL}" DESTINATION "${ASS_BUILD_WORK}")
    set(FRIBIDI_SRC_DIR "${ASS_BUILD_WORK}/fribidi-${FRIBIDI_VERSION}")
    set(FRIBIDI_OBJ_DIR "${ASS_BUILD_WORK}/build-fribidi-${ANDROID_ABI}")
    file(MAKE_DIRECTORY "${FRIBIDI_OBJ_DIR}")
    execute_process(
        COMMAND "${FRIBIDI_SRC_DIR}/configure"
            "--host=${AUTOTOOLS_HOST}"
            "--prefix=${ASS_STAGING_DIR}"
            "--enable-shared"
            "--disable-static"
            "--disable-docs"
            "--disable-deprecated"
            "CC=${FF_CC}"
            "CC_FOR_BUILD=${HOST_CC}"
            "AR=${FF_AR}"
            "NM=${FF_NM}"
            "RANLIB=${FF_RANLIB}"
            "STRIP=${FF_STRIP}"
            "CFLAGS=-O3 -fPIC"
            "LDFLAGS=-Wl,-z,max-page-size=16384"
        WORKING_DIRECTORY "${FRIBIDI_OBJ_DIR}"
        RESULT_VARIABLE _fribidi_cfg_res
    )
    if(NOT _fribidi_cfg_res EQUAL 0)
        message(FATAL_ERROR "FriBidi configure 失败，退出码：${_fribidi_cfg_res}")
    endif()
    execute_process(
        COMMAND "${MAKE_EXECUTABLE}" "-j${NPROC}"
        WORKING_DIRECTORY "${FRIBIDI_OBJ_DIR}"
        RESULT_VARIABLE _fribidi_make_res
    )
    if(NOT _fribidi_make_res EQUAL 0)
        message(FATAL_ERROR "FriBidi 编译失败，退出码：${_fribidi_make_res}")
    endif()
    execute_process(
        COMMAND "${MAKE_EXECUTABLE}" "install"
        WORKING_DIRECTORY "${FRIBIDI_OBJ_DIR}"
        RESULT_VARIABLE _fribidi_install_res
    )
    if(NOT _fribidi_install_res EQUAL 0)
        message(FATAL_ERROR "FriBidi 安装失败，退出码：${_fribidi_install_res}")
    endif()
    # 校验 Android 动态库 SONAME 必须为无版本号的 libfribidi.so
    execute_process(
        COMMAND "${FF_READELF}" -d "${ASS_STAGING_DIR}/lib/libfribidi.so"
        OUTPUT_VARIABLE _fribidi_dynamic
        RESULT_VARIABLE _fribidi_readelf_res
    )
    if(NOT _fribidi_readelf_res EQUAL 0 OR NOT _fribidi_dynamic MATCHES "\\[libfribidi\\.so\\]")
        message(FATAL_ERROR "libfribidi.so 的 DT_SONAME 不符合 Android 无版本号要求：${_fribidi_dynamic}")
    endif()

    # 3. 编译 HarfBuzz 10.2.0 (静态库 PIC, Old-MIT)
    message(STATUS "正在编译 HarfBuzz ${HARFBUZZ_VERSION} (${ANDROID_ABI})...")
    file(ARCHIVE_EXTRACT INPUT "${HARFBUZZ_TARBALL}" DESTINATION "${ASS_BUILD_WORK}")
    set(HB_SRC_DIR "${ASS_BUILD_WORK}/harfbuzz-${HARFBUZZ_VERSION}")
    set(HB_OBJ_DIR "${ASS_BUILD_WORK}/build-harfbuzz-${ANDROID_ABI}")
    execute_process(
        COMMAND "${CMAKE_COMMAND}"
            -S "${HB_SRC_DIR}"
            -B "${HB_OBJ_DIR}"
            -G Ninja
            "-DCMAKE_MAKE_PROGRAM=${NINJA_EXECUTABLE}"
            "-DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}"
            "-DANDROID_ABI=${ANDROID_ABI}"
            "-DANDROID_PLATFORM=android-${NATIVE_API_LEVEL}"
            "-DANDROID_STL=c++_static"
            "-DCMAKE_BUILD_TYPE=Release"
            "-DCMAKE_INSTALL_PREFIX=${ASS_STAGING_DIR}"
            "-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
            "-DBUILD_SHARED_LIBS=OFF"
            "-DHB_HAVE_FREETYPE=ON"
            "-DFREETYPE_INCLUDE_DIR_ft2build=${ASS_STAGING_DIR}/include/freetype2"
            "-DFREETYPE_INCLUDE_DIR_freetype2=${ASS_STAGING_DIR}/include/freetype2"
            "-DFREETYPE_INCLUDE_DIRS=${ASS_STAGING_DIR}/include/freetype2"
            "-DFREETYPE_LIBRARY=${ASS_STAGING_DIR}/lib/libfreetype.a"
            "-DFREETYPE_LIBRARIES=${ASS_STAGING_DIR}/lib/libfreetype.a"
            "-DHB_HAVE_GLIB=OFF"
            "-DHB_HAVE_GOBJECT=OFF"
            "-DHB_HAVE_ICU=OFF"
            "-DHB_HAVE_CAIRO=OFF"
            "-DHB_BUILD_SUBSET=OFF"
            "-DHB_BUILD_UTILS=OFF"
        RESULT_VARIABLE _hb_cfg_res
    )
    if(NOT _hb_cfg_res EQUAL 0)
        message(FATAL_ERROR "HarfBuzz CMake 配置失败，退出码：${_hb_cfg_res}")
    endif()
    execute_process(
        COMMAND "${CMAKE_COMMAND}" --build "${HB_OBJ_DIR}" --parallel "${NPROC}"
        RESULT_VARIABLE _hb_build_res
    )
    if(NOT _hb_build_res EQUAL 0)
        message(FATAL_ERROR "HarfBuzz 编译失败，退出码：${_hb_build_res}")
    endif()
    execute_process(
        COMMAND "${CMAKE_COMMAND}" --install "${HB_OBJ_DIR}"
        RESULT_VARIABLE _hb_install_res
    )
    if(NOT _hb_install_res EQUAL 0)
        message(FATAL_ERROR "HarfBuzz 安装失败，退出码：${_hb_install_res}")
    endif()

    # 4. 编译 libass 0.17.4 (静态库 PIC, ISC)
    message(STATUS "正在编译 libass ${LIBASS_VERSION} (${ANDROID_ABI})...")
    file(ARCHIVE_EXTRACT INPUT "${LIBASS_TARBALL}" DESTINATION "${ASS_BUILD_WORK}")
    set(LIBASS_SRC_DIR "${ASS_BUILD_WORK}/libass-${LIBASS_VERSION}")
    set(LIBASS_OBJ_DIR "${ASS_BUILD_WORK}/build-libass-${ANDROID_ABI}")
    file(MAKE_DIRECTORY "${LIBASS_OBJ_DIR}")
    set(LIBASS_EXTRA_CONFIG_ARGS "")
    if(ANDROID_ABI STREQUAL "x86_64" AND NOT NASM_EXECUTABLE)
        list(APPEND LIBASS_EXTRA_CONFIG_ARGS "--disable-asm")
    endif()
    execute_process(
        COMMAND "${LIBASS_SRC_DIR}/configure"
            "--host=${AUTOTOOLS_HOST}"
            "--prefix=${ASS_STAGING_DIR}"
            "--enable-static"
            "--disable-shared"
            "--with-pic"
            "--disable-require-system-font-provider"
            "--disable-fontconfig"
            "--disable-coretext"
            "--disable-directwrite"
            "--disable-libunibreak"
            "--disable-test"
            "--disable-profile"
            ${LIBASS_EXTRA_CONFIG_ARGS}
            "CC=${FF_CC}"
            "AR=${FF_AR}"
            "NM=${FF_NM}"
            "RANLIB=${FF_RANLIB}"
            "STRIP=${FF_STRIP}"
            "CFLAGS=-O3 -fPIC"
            "LDFLAGS=-Wl,-rpath-link,${ASS_STAGING_DIR}/lib"
            "FREETYPE_CFLAGS=-I${ASS_STAGING_DIR}/include/freetype2"
            "FREETYPE_LIBS=-L${ASS_STAGING_DIR}/lib -lfreetype -lz"
            "FRIBIDI_CFLAGS=-I${ASS_STAGING_DIR}/include/fribidi"
            "FRIBIDI_LIBS=-L${ASS_STAGING_DIR}/lib -lfribidi"
            "HARFBUZZ_CFLAGS=-I${ASS_STAGING_DIR}/include/harfbuzz"
            "HARFBUZZ_LIBS=-L${ASS_STAGING_DIR}/lib -lharfbuzz -lfreetype -lz -lm"
        WORKING_DIRECTORY "${LIBASS_OBJ_DIR}"
        RESULT_VARIABLE _ass_cfg_res
    )
    if(NOT _ass_cfg_res EQUAL 0)
        message(FATAL_ERROR "libass configure 失败，退出码：${_ass_cfg_res}")
    endif()
    execute_process(
        COMMAND "${MAKE_EXECUTABLE}" "-j${NPROC}"
        WORKING_DIRECTORY "${LIBASS_OBJ_DIR}"
        RESULT_VARIABLE _ass_make_res
    )
    if(NOT _ass_make_res EQUAL 0)
        message(FATAL_ERROR "libass 编译失败，退出码：${_ass_make_res}")
    endif()
    execute_process(
        COMMAND "${MAKE_EXECUTABLE}" "install"
        WORKING_DIRECTORY "${LIBASS_OBJ_DIR}"
        RESULT_VARIABLE _ass_install_res
    )
    if(NOT _ass_install_res EQUAL 0)
        message(FATAL_ERROR "libass 安装失败，退出码：${_ass_install_res}")
    endif()

    file(REMOVE_RECURSE "${ASS_INSTALL_DIR}")
    file(MAKE_DIRECTORY "${FFMPEG_CACHE_ROOT}/libass-stack-v1")
    file(RENAME "${ASS_STAGING_DIR}" "${ASS_INSTALL_DIR}")
    file(REMOVE_RECURSE "${ASS_BUILD_WORK}")
endif()
file(LOCK "${FFMPEG_CACHE_ROOT}/libass-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)

# 声明五个 FFmpeg 纯 LGPL 动态库导入目标
foreach(_name IN ITEMS avutil swresample swscale avcodec avformat)
    add_library("ffmpeg_${_name}" SHARED IMPORTED)
    set_target_properties("ffmpeg_${_name}" PROPERTIES
        IMPORTED_LOCATION "${FFMPEG_LIB_DIR}/lib${_name}.so"
        INTERFACE_INCLUDE_DIRECTORIES "${FFMPEG_INC_DIR}"
    )
endforeach()

# 声明 FriBidi (LGPL-2.1 动态库) 与 libass/HarfBuzz/FreeType (宽松协议静态库) 导入目标
add_library(fribidi_shared SHARED IMPORTED)
set_target_properties(fribidi_shared PROPERTIES
    IMPORTED_LOCATION "${ASS_LIB_DIR}/libfribidi.so"
    INTERFACE_INCLUDE_DIRECTORIES "${ASS_INC_DIR}/fribidi"
)

add_library(ass_static STATIC IMPORTED)
set_target_properties(ass_static PROPERTIES
    IMPORTED_LOCATION "${ASS_LIB_DIR}/libass.a"
    INTERFACE_INCLUDE_DIRECTORIES "${ASS_INC_DIR}"
)

add_library(harfbuzz_static STATIC IMPORTED)
set_target_properties(harfbuzz_static PROPERTIES
    IMPORTED_LOCATION "${ASS_LIB_DIR}/libharfbuzz.a"
    INTERFACE_INCLUDE_DIRECTORIES "${ASS_INC_DIR}/harfbuzz"
)

add_library(freetype_static STATIC IMPORTED)
set_target_properties(freetype_static PROPERTIES
    IMPORTED_LOCATION "${ASS_LIB_DIR}/libfreetype.a"
    INTERFACE_INCLUDE_DIRECTORIES "${ASS_INC_DIR}/freetype2"
)

set(PACKAGED_SHARED_LIBS
    ${FFMPEG_SHARED_LIBS}
    "${ASS_LIB_DIR}/libfribidi.so"
)

# 将 FFmpeg 与 FriBidi 动态库同步至 AGP 输出目录，确保 APK 打包完整
if(CMAKE_LIBRARY_OUTPUT_DIRECTORY)
    file(MAKE_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")
    foreach(_lib IN LISTS PACKAGED_SHARED_LIBS)
        file(COPY "${_lib}" DESTINATION "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}")
    endforeach()
endif()

add_library(justplayer_ffmpeg_jni SHARED
    justplayer_ffmpeg_jni.cpp
    justplayer_libass_jni.cpp
)

target_include_directories(justplayer_ffmpeg_jni PRIVATE
    "${FFMPEG_INC_DIR}"
    "${ASS_INC_DIR}"
)

target_link_options(justplayer_ffmpeg_jni PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(justplayer_ffmpeg_jni
    ass_static
    harfbuzz_static
    freetype_static
    fribidi_shared
    ffmpeg_avformat
    ffmpeg_avcodec
    ffmpeg_swscale
    ffmpeg_swresample
    ffmpeg_avutil
    jnigraphics
    android
    log
    z
    m
)

# 每次链接 JNI 库后确保 FFmpeg 与 FriBidi 动态库位于同一输出目录，防止增量清理丢失
add_custom_command(TARGET justplayer_ffmpeg_jni POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E copy_if_different
        ${PACKAGED_SHARED_LIBS}
        "$<TARGET_FILE_DIR:justplayer_ffmpeg_jni>"
    COMMENT "同步 FFmpeg 与 FriBidi LGPL 动态库到 APK 输出目录"
)
