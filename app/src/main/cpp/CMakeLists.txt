cmake_minimum_required(VERSION 3.22.1)
project("justplayer_ffmpeg_jni" LANGUAGES C CXX)

get_filename_component(REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
set(FFMPEG_CACHE_ROOT "${REPO_ROOT}/.gradle/ffmpeg-cache")
file(MAKE_DIRECTORY "${FFMPEG_CACHE_ROOT}")

# 共享源码包下载与 SHA-256 严格校验工具函数
function(justplayer_ensure_tarball _name _tarball _url _fallback_url _sha256 _lock_path)
    if(NOT EXISTS "${_tarball}")
        set(_tmp "${_tarball}.${ANDROID_ABI}.${CMAKE_BUILD_TYPE}.tmp")
        set(_candidate_urls "${_url}")
        if(NOT "${_fallback_url}" STREQUAL "")
            list(APPEND _candidate_urls "${_fallback_url}")
        endif()

        set(_downloaded FALSE)
        set(_last_error "")
        list(LENGTH _candidate_urls _url_count)
        set(_url_index 0)
        foreach(_candidate IN LISTS _candidate_urls)
            math(EXPR _url_index "${_url_index} + 1")
            file(REMOVE "${_tmp}")
            if(_url_index EQUAL 1)
                message(STATUS "正在下载 ${_name} 源码包...")
            else()
                message(STATUS "${_name} 主地址下载或校验失败，尝试备用镜像...")
            endif()
            file(DOWNLOAD "${_candidate}" "${_tmp}"
                SHOW_PROGRESS
                STATUS _dl_status
            )
            list(GET _dl_status 0 _dl_code)
            if(_dl_code EQUAL 0 AND EXISTS "${_tmp}")
                file(SHA256 "${_tmp}" _actual_sha256)
                if("${_actual_sha256}" STREQUAL "${_sha256}")
                    set(_downloaded TRUE)
                    break()
                else()
                    set(_last_error "SHA256 不匹配（期望 ${_sha256}，实际 ${_actual_sha256}）")
                    file(REMOVE "${_tmp}")
                endif()
            else()
                set(_last_error "${_dl_status}")
                file(REMOVE "${_tmp}")
            endif()
        endforeach()

        if(NOT _downloaded)
            file(REMOVE "${_tmp}")
            if(NOT "${_lock_path}" STREQUAL "")
                file(LOCK "${_lock_path}" DIRECTORY RELEASE)
            endif()
            message(FATAL_ERROR "下载 ${_name} 失败（已尝试 ${_url_count} 个地址）：${_last_error}")
        endif()
        file(RENAME "${_tmp}" "${_tarball}")
    else()
        file(SHA256 "${_tarball}" _actual_sha256)
        if(NOT "${_actual_sha256}" STREQUAL "${_sha256}")
            if(NOT "${_lock_path}" STREQUAL "")
                file(LOCK "${_lock_path}" DIRECTORY RELEASE)
            endif()
            message(FATAL_ERROR "缓存的 ${_name} 源码包 SHA256 不匹配：${_actual_sha256}")
        endif()
    endif()
endfunction()

# 共享 NDK 工具链与并发度变量（供 dav1d、FFmpeg 与 libass 技术栈共同复用）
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
    find_program(NASM_EXECUTABLE NAMES nasm HINTS "/usr/bin" "/usr/local/bin" "/opt/homebrew/bin" NO_CMAKE_FIND_ROOT_PATH)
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

# ==============================================================================
# 原生 dav1d 1.5.3 (BSD 2-Clause，静态 PIC 库 libdav1d.a，供 FFmpeg 纯 LGPL-2.1 链接)
# ==============================================================================
set(DAV1D_VERSION "1.5.3")
set(DAV1D_URL "https://downloads.videolan.org/pub/videolan/dav1d/${DAV1D_VERSION}/dav1d-${DAV1D_VERSION}.tar.xz")
set(DAV1D_FALLBACK_URL "https://download.videolan.org/pub/videolan/dav1d/${DAV1D_VERSION}/dav1d-${DAV1D_VERSION}.tar.xz")
set(DAV1D_SHA256 "732010aa5ef461fa93355ed2c6c5fedb48ddc4b74e697eaabe8907eaeb943011")
set(DAV1D_TARBALL "${FFMPEG_CACHE_ROOT}/dav1d-${DAV1D_VERSION}.tar.xz")
# arm64 运行时探测有本地修订，静态库及链接它的 FFmpeg 都必须重建。
set(DAV1D_REVISION "")
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(DAV1D_REVISION "-sve-guard")
endif()
set(DAV1D_CACHE_DIR "${FFMPEG_CACHE_ROOT}/dav1d-v1${DAV1D_REVISION}")
set(DAV1D_INSTALL_DIR "${DAV1D_CACHE_DIR}/${ANDROID_ABI}")
set(DAV1D_LIB_DIR "${DAV1D_INSTALL_DIR}/lib")
set(DAV1D_INC_DIR "${DAV1D_INSTALL_DIR}/include")
set(DAV1D_PC_FILE "${DAV1D_LIB_DIR}/pkgconfig/dav1d.pc")

file(LOCK "${FFMPEG_CACHE_ROOT}/dav1d-build-${ANDROID_ABI}.lock" DIRECTORY)
set(DAV1D_READY TRUE)
foreach(_dav1d_artifact IN ITEMS
    "${DAV1D_LIB_DIR}/libdav1d.a"
    "${DAV1D_PC_FILE}"
    "${DAV1D_INC_DIR}/dav1d/dav1d.h"
    "${DAV1D_INC_DIR}/dav1d/version.h"
)
    if(NOT EXISTS "${_dav1d_artifact}")
        set(DAV1D_READY FALSE)
    endif()
endforeach()

if(NOT DAV1D_READY)
    file(LOCK "${FFMPEG_CACHE_ROOT}/dav1d-download.lock" DIRECTORY)
    justplayer_ensure_tarball(
        "dav1d ${DAV1D_VERSION}"
        "${DAV1D_TARBALL}"
        "${DAV1D_URL}"
        "${DAV1D_FALLBACK_URL}"
        "${DAV1D_SHA256}"
        "${FFMPEG_CACHE_ROOT}/dav1d-download.lock"
    )
    file(LOCK "${FFMPEG_CACHE_ROOT}/dav1d-download.lock" DIRECTORY RELEASE)

    set(DAV1D_BUILD_WORK "${CMAKE_CURRENT_BINARY_DIR}/dav1d-work")
    file(REMOVE_RECURSE "${DAV1D_BUILD_WORK}")
    file(MAKE_DIRECTORY "${DAV1D_BUILD_WORK}")

    message(STATUS "正在解压 dav1d ${DAV1D_VERSION} 源码...")
    file(ARCHIVE_EXTRACT INPUT "${DAV1D_TARBALL}" DESTINATION "${DAV1D_BUILD_WORK}")
    set(DAV1D_SRC_DIR "${DAV1D_BUILD_WORK}/dav1d-${DAV1D_VERSION}")
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        # 部分 arm64 AVD 只报告 SVE2 位，执行 dav1d 的 10 位插值指令 ptrue 会触发 SIGILL。
        # 只修改已校验、刚解压的 1.5.3 源码，保留真机的 SVE2 优化和其他 SIMD 路径。
        set(_cpu_file "${DAV1D_SRC_DIR}/src/arm/cpu.c")
        file(READ "${_cpu_file}" _cpu_source)
        string(REPLACE
            "flags |= (hw_cap2 & HWCAP2_AARCH64_SVE2)"
            "flags |= ((hw_cap & HWCAP_AARCH64_SVE) && (hw_cap2 & HWCAP2_AARCH64_SVE2))"
            _guarded_source "${_cpu_source}"
        )
        if(_guarded_source STREQUAL _cpu_source)
            message(FATAL_ERROR "dav1d SVE2 探测逻辑已变更，请复核 arm64 运行时能力检查")
        endif()
        file(WRITE "${_cpu_file}" "${_guarded_source}")
    endif()

    set(DAV1D_CMAKE_DIR "${DAV1D_BUILD_WORK}/dav1d-cmake")
    set(DAV1D_OBJ_DIR "${DAV1D_BUILD_WORK}/build-${ANDROID_ABI}")
    set(DAV1D_STAGING_DIR "${DAV1D_BUILD_WORK}/staging-${ANDROID_ABI}")
    file(MAKE_DIRECTORY "${DAV1D_CMAKE_DIR}")
    file(MAKE_DIRECTORY "${DAV1D_STAGING_DIR}")

    # 若 x86_64 检测到 NASM，则验证其版本 >= 2.14，否则自动回退纯 C 构建
    set(DAV1D_NASM_EXECUTABLE "")
    if(ANDROID_ABI STREQUAL "x86_64" AND NASM_EXECUTABLE)
        execute_process(
            COMMAND "${NASM_EXECUTABLE}" "-v"
            OUTPUT_VARIABLE _nasm_ver_out
            ERROR_QUIET
            RESULT_VARIABLE _nasm_ver_res
        )
        if(_nasm_ver_res EQUAL 0 AND _nasm_ver_out MATCHES "NASM version ([0-9]+\\.[0-9]+(\\.[0-9]+)?)")
            if(CMAKE_MATCH_1 VERSION_GREATER_EQUAL "2.14")
                set(DAV1D_NASM_EXECUTABLE "${NASM_EXECUTABLE}")
            endif()
        endif()
    endif()

    # 生成无 meson 依赖的内嵌 CMake 构建规则，使用 NDK Clang + Ninja 直接编译 libdav1d.a
    file(WRITE "${DAV1D_CMAKE_DIR}/CMakeLists.txt" [=[
cmake_minimum_required(VERSION 3.22.1)
project(dav1d LANGUAGES C ASM)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_TRY_COMPILE_TARGET_TYPE STATIC_LIBRARY)

if(NOT DAV1D_SRC_DIR OR NOT DAV1D_VERSION)
    message(FATAL_ERROR "缺少 DAV1D_SRC_DIR 或 DAV1D_VERSION 参数")
endif()

# 使用函数而非宏调用 try_compile，避免反斜杠被二次展开导致内联汇编探针断行
function(dav1d_probe_c_asm _name _asm_code _out_var)
    set(_src "${CMAKE_CURRENT_BINARY_DIR}/probes/${_name}.c")
    file(WRITE "${_src}" "int main(void) { __asm__ (${_asm_code}); return 0; }\n")
    try_compile(_ok "${CMAKE_CURRENT_BINARY_DIR}/probes/build_${_name}" SOURCES "${_src}")
    set(${_out_var} "${_ok}" PARENT_SCOPE)
endfunction()

set(ARCH_AARCH64 0)
set(ARCH_ARM 0)
set(ARCH_X86 0)
set(ARCH_X86_64 0)
set(ARCH_X86_32 0)
set(HAVE_ASM 0)
set(HAVE_GETAUXVAL 0)
set(HAVE_AS_ARCH_DIRECTIVE 0)
set(AS_ARCH_LEVEL "")
set(HAVE_AS_ARCHEXT_DOTPROD_DIRECTIVE 0)
set(HAVE_AS_ARCHEXT_I8MM_DIRECTIVE 0)
set(HAVE_AS_ARCHEXT_SVE_DIRECTIVE 0)
set(HAVE_AS_ARCHEXT_SVE2_DIRECTIVE 0)
set(HAVE_DOTPROD 0)
set(HAVE_I8MM 0)
set(HAVE_SVE 0)
set(HAVE_SVE2 0)
set(DAV1D_EXTRA_C_FLAGS "")

if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(ARCH_AARCH64 1)
    set(HAVE_ASM 1)
    set(HAVE_GETAUXVAL 1)
    list(APPEND DAV1D_EXTRA_C_FLAGS "-fno-align-functions")

    dav1d_probe_c_asm(arch_v8 "\".arch armv8-a\\n\"" DAV1D_HAVE_AS_ARCH)
    if(DAV1D_HAVE_AS_ARCH)
        set(HAVE_AS_ARCH_DIRECTIVE 1)
        set(AS_ARCH_LEVEL "armv8-a")
        foreach(_level IN ITEMS "armv8.2-a" "armv8.4-a" "armv8.6-a")
            string(REPLACE "." "_" _lvl_id "${_level}")
            string(REPLACE "-" "_" _lvl_id "${_lvl_id}")
            dav1d_probe_c_asm("arch_${_lvl_id}" "\".arch ${_level}\\n\"" "DAV1D_ARCH_${_lvl_id}")
            if(DAV1D_ARCH_${_lvl_id})
                set(AS_ARCH_LEVEL "${_level}")
            endif()
        endforeach()
        dav1d_probe_c_asm(arch_crc "\".arch ${AS_ARCH_LEVEL}+crc\\n\"" DAV1D_ARCH_PLUS_CRC)
        if(DAV1D_ARCH_PLUS_CRC)
            set(AS_ARCH_LEVEL "${AS_ARCH_LEVEL}+crc")
        endif()
    endif()

    set(_arch_prefix "")
    if(HAVE_AS_ARCH_DIRECTIVE)
        set(_arch_prefix "\".arch ${AS_ARCH_LEVEL}\\n\"")
    endif()

    set(_ext_names dotprod i8mm sve sve2)
    set(_ext_instr_dotprod "udot v0.4s, v0.16b, v0.16b")
    set(_ext_instr_i8mm    "usdot v0.4s, v0.16b, v0.16b")
    set(_ext_instr_sve     "whilelt p0.s, x0, x1")
    set(_ext_instr_sve2    "sqrdmulh z0.s, z0.s, z0.s")

    foreach(_ext IN LISTS _ext_names)
        string(TOUPPER "${_ext}" _EXT)
        dav1d_probe_c_asm(
            "archext_${_ext}"
            "${_arch_prefix} \".arch_extension ${_ext}\\n\""
            "DAV1D_ARCHEXT_${_EXT}_DIR"
        )
        set(_ext_dir_str "")
        if(DAV1D_ARCHEXT_${_EXT}_DIR)
            set(HAVE_AS_ARCHEXT_${_EXT}_DIRECTIVE 1)
            set(_ext_dir_str "\".arch_extension ${_ext}\\n\"")
        endif()
        dav1d_probe_c_asm(
            "instr_${_ext}"
            "${_arch_prefix} ${_ext_dir_str} \"${_ext_instr_${_ext}}\\n\""
            "DAV1D_HAVE_${_EXT}_INSTR"
        )
        if(DAV1D_HAVE_${_EXT}_INSTR)
            set(HAVE_${_EXT} 1)
        endif()
    endforeach()
elseif(ANDROID_ABI STREQUAL "armeabi-v7a")
    set(ARCH_ARM 1)
    set(HAVE_ASM 1)
    set(HAVE_GETAUXVAL 1)
    list(APPEND DAV1D_EXTRA_C_FLAGS "-fno-align-functions")
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(ARCH_X86 1)
    set(ARCH_X86_64 1)
    if(DAV1D_NASM_EXECUTABLE)
        set(HAVE_ASM 1)
    endif()
else()
    message(FATAL_ERROR "dav1d 构建不支持的 Android ABI：${ANDROID_ABI}")
endif()

set(_as_arch_level_line "")
if(HAVE_AS_ARCH_DIRECTIVE AND NOT "${AS_ARCH_LEVEL}" STREQUAL "")
    set(_as_arch_level_line "#define AS_ARCH_LEVEL ${AS_ARCH_LEVEL}\n")
endif()

set(_pic_line "")
if(ARCH_AARCH64 OR ARCH_ARM)
    set(_pic_line "#define PIC 3\n")
endif()

file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/vcs_version.h"
    "/* auto-generated, do not edit */\n#define DAV1D_VERSION \"${DAV1D_VERSION}\"\n"
)

file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/config.h"
"/* auto-generated for Android NDK build */\n"
"#define CONFIG_8BPC 1\n"
"#define CONFIG_16BPC 1\n"
"#define CONFIG_LOG 1\n"
"#define CONFIG_MACOS_KPERF 0\n"
"#define TRIM_DSP_FUNCTIONS 1\n"
"#define HAVE_ASM ${HAVE_ASM}\n"
"#define ENDIANNESS_BIG 0\n"
"#define ARCH_AARCH64 ${ARCH_AARCH64}\n"
"#define ARCH_ARM ${ARCH_ARM}\n"
"#define ARCH_X86 ${ARCH_X86}\n"
"#define ARCH_X86_64 ${ARCH_X86_64}\n"
"#define ARCH_X86_32 ${ARCH_X86_32}\n"
"#define ARCH_PPC64LE 0\n"
"#define ARCH_RISCV 0\n"
"#define ARCH_RV32 0\n"
"#define ARCH_RV64 0\n"
"#define ARCH_LOONGARCH 0\n"
"#define ARCH_LOONGARCH32 0\n"
"#define ARCH_LOONGARCH64 0\n"
"#define HAVE_CLOCK_GETTIME 1\n"
"#define HAVE_POSIX_MEMALIGN 1\n"
"#define HAVE_MEMALIGN 1\n"
"#define HAVE_ALIGNED_ALLOC 1\n"
"#define HAVE_DLSYM 0\n"
"#define HAVE_SYS_TYPES_H 1\n"
"#define HAVE_UNISTD_H 1\n"
"#define HAVE_IO_H 0\n"
"#define HAVE_PTHREAD_NP_H 0\n"
"#define HAVE_GETAUXVAL ${HAVE_GETAUXVAL}\n"
"#define HAVE_ELF_AUX_INFO 0\n"
"#define HAVE_PTHREAD_GETAFFINITY_NP 0\n"
"#define HAVE_PTHREAD_SETAFFINITY_NP 0\n"
"#define HAVE_PTHREAD_SETNAME_NP 1\n"
"#define HAVE_PTHREAD_SET_NAME_NP 0\n"
"#define HAVE_C11_GENERIC 1\n"
"#define HAVE_AS_FUNC 0\n"
"#define HAVE_AS_ARCH_DIRECTIVE ${HAVE_AS_ARCH_DIRECTIVE}\n"
"${_as_arch_level_line}"
"${_pic_line}"
"#define HAVE_AS_ARCHEXT_DOTPROD_DIRECTIVE ${HAVE_AS_ARCHEXT_DOTPROD_DIRECTIVE}\n"
"#define HAVE_AS_ARCHEXT_I8MM_DIRECTIVE ${HAVE_AS_ARCHEXT_I8MM_DIRECTIVE}\n"
"#define HAVE_AS_ARCHEXT_SVE_DIRECTIVE ${HAVE_AS_ARCHEXT_SVE_DIRECTIVE}\n"
"#define HAVE_AS_ARCHEXT_SVE2_DIRECTIVE ${HAVE_AS_ARCHEXT_SVE2_DIRECTIVE}\n"
"#define HAVE_DOTPROD ${HAVE_DOTPROD}\n"
"#define HAVE_I8MM ${HAVE_I8MM}\n"
"#define HAVE_SVE ${HAVE_SVE}\n"
"#define HAVE_SVE2 ${HAVE_SVE2}\n"
)

set(DAV1D_COMMON_SOURCES
    "${DAV1D_SRC_DIR}/src/cdf.c"
    "${DAV1D_SRC_DIR}/src/cpu.c"
    "${DAV1D_SRC_DIR}/src/ctx.c"
    "${DAV1D_SRC_DIR}/src/data.c"
    "${DAV1D_SRC_DIR}/src/decode.c"
    "${DAV1D_SRC_DIR}/src/dequant_tables.c"
    "${DAV1D_SRC_DIR}/src/getbits.c"
    "${DAV1D_SRC_DIR}/src/intra_edge.c"
    "${DAV1D_SRC_DIR}/src/itx_1d.c"
    "${DAV1D_SRC_DIR}/src/lf_mask.c"
    "${DAV1D_SRC_DIR}/src/lib.c"
    "${DAV1D_SRC_DIR}/src/log.c"
    "${DAV1D_SRC_DIR}/src/mem.c"
    "${DAV1D_SRC_DIR}/src/msac.c"
    "${DAV1D_SRC_DIR}/src/obu.c"
    "${DAV1D_SRC_DIR}/src/pal.c"
    "${DAV1D_SRC_DIR}/src/picture.c"
    "${DAV1D_SRC_DIR}/src/qm.c"
    "${DAV1D_SRC_DIR}/src/ref.c"
    "${DAV1D_SRC_DIR}/src/refmvs.c"
    "${DAV1D_SRC_DIR}/src/scan.c"
    "${DAV1D_SRC_DIR}/src/tables.c"
    "${DAV1D_SRC_DIR}/src/thread_task.c"
    "${DAV1D_SRC_DIR}/src/warpmv.c"
    "${DAV1D_SRC_DIR}/src/wedge.c"
)

set(DAV1D_TMPL_SOURCES
    "${DAV1D_SRC_DIR}/src/cdef_apply_tmpl.c"
    "${DAV1D_SRC_DIR}/src/cdef_tmpl.c"
    "${DAV1D_SRC_DIR}/src/fg_apply_tmpl.c"
    "${DAV1D_SRC_DIR}/src/filmgrain_tmpl.c"
    "${DAV1D_SRC_DIR}/src/ipred_prepare_tmpl.c"
    "${DAV1D_SRC_DIR}/src/ipred_tmpl.c"
    "${DAV1D_SRC_DIR}/src/itx_tmpl.c"
    "${DAV1D_SRC_DIR}/src/lf_apply_tmpl.c"
    "${DAV1D_SRC_DIR}/src/loopfilter_tmpl.c"
    "${DAV1D_SRC_DIR}/src/looprestoration_tmpl.c"
    "${DAV1D_SRC_DIR}/src/lr_apply_tmpl.c"
    "${DAV1D_SRC_DIR}/src/mc_tmpl.c"
    "${DAV1D_SRC_DIR}/src/recon_tmpl.c"
)

set(DAV1D_ARCH_SOURCES "")
set(DAV1D_NASM_OBJS "")

if(HAVE_ASM)
    if(ARCH_AARCH64)
        list(APPEND DAV1D_ARCH_SOURCES
            "${DAV1D_SRC_DIR}/src/arm/cpu.c"
            "${DAV1D_SRC_DIR}/src/arm/64/itx.S"
            "${DAV1D_SRC_DIR}/src/arm/64/looprestoration_common.S"
            "${DAV1D_SRC_DIR}/src/arm/64/msac.S"
            "${DAV1D_SRC_DIR}/src/arm/64/refmvs.S"
            "${DAV1D_SRC_DIR}/src/arm/64/cdef.S"
            "${DAV1D_SRC_DIR}/src/arm/64/filmgrain.S"
            "${DAV1D_SRC_DIR}/src/arm/64/ipred.S"
            "${DAV1D_SRC_DIR}/src/arm/64/loopfilter.S"
            "${DAV1D_SRC_DIR}/src/arm/64/looprestoration.S"
            "${DAV1D_SRC_DIR}/src/arm/64/mc.S"
            "${DAV1D_SRC_DIR}/src/arm/64/mc_dotprod.S"
            "${DAV1D_SRC_DIR}/src/arm/64/cdef16.S"
            "${DAV1D_SRC_DIR}/src/arm/64/filmgrain16.S"
            "${DAV1D_SRC_DIR}/src/arm/64/ipred16.S"
            "${DAV1D_SRC_DIR}/src/arm/64/itx16.S"
            "${DAV1D_SRC_DIR}/src/arm/64/loopfilter16.S"
            "${DAV1D_SRC_DIR}/src/arm/64/looprestoration16.S"
            "${DAV1D_SRC_DIR}/src/arm/64/mc16.S"
            "${DAV1D_SRC_DIR}/src/arm/64/mc16_sve.S"
        )
    elseif(ARCH_ARM)
        list(APPEND DAV1D_ARCH_SOURCES
            "${DAV1D_SRC_DIR}/src/arm/cpu.c"
            "${DAV1D_SRC_DIR}/src/arm/32/itx.S"
            "${DAV1D_SRC_DIR}/src/arm/32/looprestoration_common.S"
            "${DAV1D_SRC_DIR}/src/arm/32/msac.S"
            "${DAV1D_SRC_DIR}/src/arm/32/refmvs.S"
            "${DAV1D_SRC_DIR}/src/arm/32/cdef.S"
            "${DAV1D_SRC_DIR}/src/arm/32/filmgrain.S"
            "${DAV1D_SRC_DIR}/src/arm/32/ipred.S"
            "${DAV1D_SRC_DIR}/src/arm/32/loopfilter.S"
            "${DAV1D_SRC_DIR}/src/arm/32/looprestoration.S"
            "${DAV1D_SRC_DIR}/src/arm/32/mc.S"
            "${DAV1D_SRC_DIR}/src/arm/32/cdef16.S"
            "${DAV1D_SRC_DIR}/src/arm/32/filmgrain16.S"
            "${DAV1D_SRC_DIR}/src/arm/32/ipred16.S"
            "${DAV1D_SRC_DIR}/src/arm/32/itx16.S"
            "${DAV1D_SRC_DIR}/src/arm/32/loopfilter16.S"
            "${DAV1D_SRC_DIR}/src/arm/32/looprestoration16.S"
            "${DAV1D_SRC_DIR}/src/arm/32/mc16.S"
        )
    elseif(ARCH_X86_64)
        list(APPEND DAV1D_ARCH_SOURCES "${DAV1D_SRC_DIR}/src/x86/cpu.c")
        file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/config.asm"
            "%define private_prefix dav1d\n"
            "%define ARCH_X86_64 1\n"
            "%define ARCH_X86_32 0\n"
            "%define PIC 1\n"
            "%define FORCE_VEX_ENCODING 0\n"
            "%define STACK_ALIGNMENT 16\n"
        )
        set(DAV1D_X86_ASM_FILES
            cpuid.asm
            msac.asm
            pal.asm
            refmvs.asm
            itx_avx512.asm
            cdef_avx2.asm
            itx_avx2.asm
            cdef_sse.asm
            itx_sse.asm
            cdef_avx512.asm
            filmgrain_avx512.asm
            ipred_avx512.asm
            loopfilter_avx512.asm
            looprestoration_avx512.asm
            mc_avx512.asm
            filmgrain_avx2.asm
            ipred_avx2.asm
            loopfilter_avx2.asm
            looprestoration_avx2.asm
            mc_avx2.asm
            filmgrain_sse.asm
            ipred_sse.asm
            loopfilter_sse.asm
            looprestoration_sse.asm
            mc_sse.asm
            cdef16_avx512.asm
            filmgrain16_avx512.asm
            ipred16_avx512.asm
            itx16_avx512.asm
            loopfilter16_avx512.asm
            looprestoration16_avx512.asm
            mc16_avx512.asm
            cdef16_avx2.asm
            filmgrain16_avx2.asm
            ipred16_avx2.asm
            itx16_avx2.asm
            loopfilter16_avx2.asm
            looprestoration16_avx2.asm
            mc16_avx2.asm
            cdef16_sse.asm
            filmgrain16_sse.asm
            ipred16_sse.asm
            itx16_sse.asm
            loopfilter16_sse.asm
            looprestoration16_sse.asm
            mc16_sse.asm
        )
        foreach(_asm_file IN LISTS DAV1D_X86_ASM_FILES)
            get_filename_component(_asm_base "${_asm_file}" NAME_WE)
            set(_asm_src "${DAV1D_SRC_DIR}/src/x86/${_asm_file}")
            set(_asm_obj "${CMAKE_CURRENT_BINARY_DIR}/nasm_objs/${_asm_base}.o")
            file(MAKE_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/nasm_objs")
            add_custom_command(
                OUTPUT "${_asm_obj}"
                COMMAND "${DAV1D_NASM_EXECUTABLE}"
                    -f elf64
                    -I "${DAV1D_SRC_DIR}/src/"
                    -I "${CMAKE_CURRENT_BINARY_DIR}/"
                    "${_asm_src}"
                    -o "${_asm_obj}"
                DEPENDS "${_asm_src}" "${CMAKE_CURRENT_BINARY_DIR}/config.asm"
                COMMENT "NASM ${_asm_file}"
            )
            list(APPEND DAV1D_NASM_OBJS "${_asm_obj}")
        endforeach()
    endif()
endif()

set(DAV1D_INCLUDE_DIRS
    "${CMAKE_CURRENT_BINARY_DIR}"
    "${DAV1D_SRC_DIR}"
    "${DAV1D_SRC_DIR}/include"
    "${DAV1D_SRC_DIR}/include/dav1d"
)

set(DAV1D_COMMON_C_FLAGS
    -D_GNU_SOURCE
    -O3
    -DNDEBUG
    -fPIC
    -fvisibility=hidden
    -fomit-frame-pointer
    -ffast-math
    ${DAV1D_EXTRA_C_FLAGS}
)

foreach(_bpc IN ITEMS 8 16)
    add_library("dav1d_bitdepth_${_bpc}" OBJECT ${DAV1D_TMPL_SOURCES})
    target_include_directories("dav1d_bitdepth_${_bpc}" PRIVATE ${DAV1D_INCLUDE_DIRS})
    target_compile_definitions("dav1d_bitdepth_${_bpc}" PRIVATE "BITDEPTH=${_bpc}")
    target_compile_options("dav1d_bitdepth_${_bpc}" PRIVATE ${DAV1D_COMMON_C_FLAGS})
endforeach()

add_library(dav1d STATIC
    ${DAV1D_COMMON_SOURCES}
    ${DAV1D_ARCH_SOURCES}
    ${DAV1D_NASM_OBJS}
    $<TARGET_OBJECTS:dav1d_bitdepth_8>
    $<TARGET_OBJECTS:dav1d_bitdepth_16>
)
target_include_directories(dav1d PRIVATE ${DAV1D_INCLUDE_DIRS})
target_compile_options(dav1d PRIVATE
    $<$<COMPILE_LANGUAGE:C>:${DAV1D_COMMON_C_FLAGS}>
    $<$<COMPILE_LANGUAGE:ASM>:-fPIC>
)

install(TARGETS dav1d ARCHIVE DESTINATION lib)
install(FILES
    "${DAV1D_SRC_DIR}/include/dav1d/common.h"
    "${DAV1D_SRC_DIR}/include/dav1d/data.h"
    "${DAV1D_SRC_DIR}/include/dav1d/dav1d.h"
    "${DAV1D_SRC_DIR}/include/dav1d/headers.h"
    "${DAV1D_SRC_DIR}/include/dav1d/picture.h"
    "${DAV1D_SRC_DIR}/include/dav1d/version.h"
    DESTINATION include/dav1d
)
]=])

    set(DAV1D_CMAKE_EXTRA_ARGS "")
    if(ANDROID_ABI STREQUAL "x86_64" AND NOT "${DAV1D_NASM_EXECUTABLE}" STREQUAL "")
        list(APPEND DAV1D_CMAKE_EXTRA_ARGS "-DDAV1D_NASM_EXECUTABLE=${DAV1D_NASM_EXECUTABLE}")
    endif()

    message(STATUS "正在编译 dav1d ${DAV1D_VERSION} (${ANDROID_ABI}, 8-bit + 16-bit)...")
    execute_process(
        COMMAND "${CMAKE_COMMAND}"
            -S "${DAV1D_CMAKE_DIR}"
            -B "${DAV1D_OBJ_DIR}"
            -G Ninja
            "-DCMAKE_MAKE_PROGRAM=${NINJA_EXECUTABLE}"
            "-DCMAKE_TOOLCHAIN_FILE=${CMAKE_TOOLCHAIN_FILE}"
            "-DANDROID_ABI=${ANDROID_ABI}"
            "-DANDROID_PLATFORM=android-${NATIVE_API_LEVEL}"
            "-DANDROID_STL=c++_static"
            "-DCMAKE_BUILD_TYPE=Release"
            "-DCMAKE_INSTALL_PREFIX=${DAV1D_STAGING_DIR}"
            "-DDAV1D_SRC_DIR=${DAV1D_SRC_DIR}"
            "-DDAV1D_VERSION=${DAV1D_VERSION}"
            ${DAV1D_CMAKE_EXTRA_ARGS}
        RESULT_VARIABLE _dav1d_cfg_res
    )
    if(NOT _dav1d_cfg_res EQUAL 0)
        message(FATAL_ERROR "dav1d CMake 配置失败，退出码：${_dav1d_cfg_res}")
    endif()

    execute_process(
        COMMAND "${CMAKE_COMMAND}" --build "${DAV1D_OBJ_DIR}" --parallel "${NPROC}"
        RESULT_VARIABLE _dav1d_build_res
    )
    if(NOT _dav1d_build_res EQUAL 0)
        message(FATAL_ERROR "dav1d 编译失败，退出码：${_dav1d_build_res}")
    endif()

    execute_process(
        COMMAND "${CMAKE_COMMAND}" --install "${DAV1D_OBJ_DIR}"
        RESULT_VARIABLE _dav1d_install_res
    )
    if(NOT _dav1d_install_res EQUAL 0)
        message(FATAL_ERROR "dav1d 安装失败，退出码：${_dav1d_install_res}")
    endif()

    # 生成与位置无关的本地 dav1d.pc 供 FFmpeg pkg-config 包装脚本读取
    file(MAKE_DIRECTORY "${DAV1D_STAGING_DIR}/lib/pkgconfig")
    file(WRITE "${DAV1D_STAGING_DIR}/lib/pkgconfig/dav1d.pc"
"prefix=\${pcfiledir}/../..
exec_prefix=\${prefix}
libdir=\${prefix}/lib
includedir=\${prefix}/include

Name: libdav1d
Description: AV1 decoding library
Version: ${DAV1D_VERSION}
Libs: -L\${libdir} -ldav1d -lm
Cflags: -I\${includedir}
"
    )

    file(REMOVE_RECURSE "${DAV1D_INSTALL_DIR}")
    file(MAKE_DIRECTORY "${DAV1D_CACHE_DIR}")
    file(RENAME "${DAV1D_STAGING_DIR}" "${DAV1D_INSTALL_DIR}")
    file(REMOVE_RECURSE "${DAV1D_BUILD_WORK}")
endif()
file(LOCK "${FFMPEG_CACHE_ROOT}/dav1d-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)

# ==============================================================================
# 严格使用官方 FFmpeg 9.1 源码包并以纯 LGPL-2.1 动态库模式交叉编译（内置 libdav1d）
# ==============================================================================
set(FFMPEG_VERSION "9.1")
set(FFMPEG_URL "https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz")
set(FFMPEG_SHA256 "1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433")

set(FFMPEG_TARBALL "${FFMPEG_CACHE_ROOT}/ffmpeg-${FFMPEG_VERSION}.tar.xz")

# 仅保留免版税或专利已彻底届满的内置软件解码器；解析器、解复用器与比特流滤镜完整保留供容器探测与提取使用
set(FFMPEG_DECODERS
    "vp8,vp9,libdav1d,mjpeg,flac,alac,opus,vorbis,mp3,mp3float,pcm_s16le,pcm_s16be,pcm_s24le,pcm_s24be,pcm_s32le,pcm_s32be,pcm_f32le,pcm_f32be,pcm_f64le,pcm_u8,pcm_mulaw,pcm_alaw"
)
set(FFMPEG_PARSERS
    "h264,hevc,vp8,vp9,av1,mpeg4video,mpegvideo,vc1,mjpeg,mpegaudio,aac,aac_latm,ac3,dca,flac,opus,vorbis"
)
set(FFMPEG_DEMUXERS
    "mxf,asf,avi,flv,matroska,mov,mpegps,mpegts,ogg,wav"
)
set(FFMPEG_BSFS
    "h264_mp4toannexb,hevc_mp4toannexb"
)

# 按源码摘要、外部依赖、工具链目标与显式组件清单生成缓存隔离键，避免调整组件清单后串用旧缓存
set(FFMPEG_CONFIG_SIGNATURE
    "ffmpeg=${FFMPEG_VERSION};sha256=${FFMPEG_SHA256};dav1d=${DAV1D_VERSION}${DAV1D_REVISION};dav1d_sha256=${DAV1D_SHA256};api=${NATIVE_API_LEVEL};arch=${FF_ARCH};cpu=${FF_CPU};decoders=${FFMPEG_DECODERS};parsers=${FFMPEG_PARSERS};demuxers=${FFMPEG_DEMUXERS};bsfs=${FFMPEG_BSFS};extra=${FF_EXTRA_CONFIG_ARGS}"
)
string(SHA256 FFMPEG_CONFIG_HASH "${FFMPEG_CONFIG_SIGNATURE}")
string(SUBSTRING "${FFMPEG_CONFIG_HASH}" 0 12 FFMPEG_CONFIG_ID)
set(FFMPEG_CACHE_BUCKET "${FFMPEG_CACHE_ROOT}/install-lgpl21-${FFMPEG_CONFIG_ID}")
set(FFMPEG_INSTALL_DIR "${FFMPEG_CACHE_BUCKET}/${ANDROID_ABI}")
set(FFMPEG_MANIFEST_FILE "${FFMPEG_INSTALL_DIR}/build-config.txt")
set(FFMPEG_BUILD_LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-build-${FFMPEG_CONFIG_ID}-${ANDROID_ABI}.lock")
set(FFMPEG_LIB_DIR "${FFMPEG_INSTALL_DIR}/lib")
set(FFMPEG_INC_DIR "${FFMPEG_INSTALL_DIR}/include")

set(FFMPEG_SHARED_LIBS
    "${FFMPEG_LIB_DIR}/libavutil.so"
    "${FFMPEG_LIB_DIR}/libswresample.so"
    "${FFMPEG_LIB_DIR}/libswscale.so"
    "${FFMPEG_LIB_DIR}/libavcodec.so"
    "${FFMPEG_LIB_DIR}/libavformat.so"
)

# 多 ABI 与 Debug/Release 并行配置 CMake 时通过按配置隔离的文件锁串行化同 ABI 编译，避免临时文件竞态
file(LOCK "${FFMPEG_BUILD_LOCK}" DIRECTORY)
set(FFMPEG_READY TRUE)
foreach(_lib IN LISTS FFMPEG_SHARED_LIBS)
    if(NOT EXISTS "${_lib}")
        set(FFMPEG_READY FALSE)
    endif()
endforeach()
if(NOT EXISTS "${FFMPEG_INC_DIR}/libavcodec/avcodec.h" OR
    NOT EXISTS "${FFMPEG_INC_DIR}/libavformat/avformat.h" OR
    NOT EXISTS "${FFMPEG_MANIFEST_FILE}")
    set(FFMPEG_READY FALSE)
else()
    file(READ "${FFMPEG_MANIFEST_FILE}" _cached_ffmpeg_signature)
    if(NOT "${_cached_ffmpeg_signature}" STREQUAL "${FFMPEG_CONFIG_SIGNATURE}")
        set(FFMPEG_READY FALSE)
    endif()
endif()

if(NOT FFMPEG_READY)
    file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-download.lock" DIRECTORY)
    justplayer_ensure_tarball(
        "FFmpeg ${FFMPEG_VERSION}"
        "${FFMPEG_TARBALL}"
        "${FFMPEG_URL}"
        ""
        "${FFMPEG_SHA256}"
        "${FFMPEG_CACHE_ROOT}/ffmpeg-download.lock"
    )
    file(LOCK "${FFMPEG_CACHE_ROOT}/ffmpeg-download.lock" DIRECTORY RELEASE)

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

    # 生成无外部依赖的极简 pkg-config 包装脚本，仅向 FFmpeg 暴露本地静态编译的 dav1d
    set(FFMPEG_PKG_CONFIG_WRAPPER "${FFMPEG_BUILD_WORK}/dav1d-pkg-config.sh")
    file(WRITE "${FFMPEG_PKG_CONFIG_WRAPPER}"
"#!/bin/sh
set -eu

DAV1D_PREFIX=\"${DAV1D_INSTALL_DIR}\"
DAV1D_PC=\"${DAV1D_PC_FILE}\"
DAV1D_VER=\"${DAV1D_VERSION}\"

MODE=\"\"
VAR_NAME=\"\"
PKG_SPEC=\"\"

for arg in \"\$@\"; do
    case \"\$arg\" in
        --version)
            printf '%s\\n' '0.29.2'
            exit 0
            ;;
        --exists)
            MODE=\"exists\"
            ;;
        --cflags)
            MODE=\"cflags\"
            ;;
        --cflags-only-I)
            MODE=\"cflags-only-I\"
            ;;
        --libs|--libs-only-l|--libs-only-L)
            MODE=\"libs\"
            ;;
        --modversion)
            MODE=\"modversion\"
            ;;
        --variable=*)
            MODE=\"variable\"
            VAR_NAME=\"\${arg#--variable=}\"
            ;;
        --print-errors|--short-errors|--silence-errors|--static|--errors-to-stdout)
            ;;
        --*)
            ;;
        *)
            if [ -z \"\$PKG_SPEC\" ]; then
                PKG_SPEC=\"\$arg\"
            fi
            ;;
    esac
done

PKG_NAME=\"\${PKG_SPEC%% *}\"
if [ \"\$PKG_NAME\" != \"dav1d\" ] || [ ! -f \"\$DAV1D_PC\" ] || [ ! -f \"\$DAV1D_PREFIX/lib/libdav1d.a\" ]; then
    exit 1
fi

case \"\$MODE\" in
    exists)
        exit 0
        ;;
    cflags|cflags-only-I)
        printf '%s\\n' \"-I\$DAV1D_PREFIX/include\"
        ;;
    libs)
        printf '%s\\n' \"-L\$DAV1D_PREFIX/lib -ldav1d -lm\"
        ;;
    modversion)
        printf '%s\\n' \"\$DAV1D_VER\"
        ;;
    variable)
        case \"\$VAR_NAME\" in
            includedir) printf '%s\\n' \"\$DAV1D_PREFIX/include\" ;;
            libdir) printf '%s\\n' \"\$DAV1D_PREFIX/lib\" ;;
            prefix|exec_prefix) printf '%s\\n' \"\$DAV1D_PREFIX\" ;;
            *) exit 1 ;;
        esac
        ;;
    *)
        exit 0
        ;;
esac
"
    )
    file(CHMOD "${FFMPEG_PKG_CONFIG_WRAPPER}" PERMISSIONS OWNER_READ OWNER_WRITE OWNER_EXECUTE GROUP_READ GROUP_EXECUTE WORLD_READ WORLD_EXECUTE)

    message(STATUS "正在以严格 LGPL-2.1 精简解码器模式配置 FFmpeg ${FFMPEG_VERSION} (${ANDROID_ABI}, ID=${FFMPEG_CONFIG_ID})...")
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
            "--pkg-config=${FFMPEG_PKG_CONFIG_WRAPPER}"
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
            "--enable-libdav1d"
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

    file(WRITE "${FFMPEG_STAGING_DIR}/build-config.txt" "${FFMPEG_CONFIG_SIGNATURE}")

    # 将编好的产物原子化同步至按配置隔离的持久缓存目录，支持增量复用与 clean 后免重编
    file(REMOVE_RECURSE "${FFMPEG_INSTALL_DIR}")
    file(MAKE_DIRECTORY "${FFMPEG_CACHE_BUCKET}")
    file(RENAME "${FFMPEG_STAGING_DIR}" "${FFMPEG_INSTALL_DIR}")
    file(REMOVE_RECURSE "${FFMPEG_BUILD_WORK}")
endif()
file(LOCK "${FFMPEG_BUILD_LOCK}" DIRECTORY RELEASE)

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
    justplayer_ensure_tarball("FreeType ${FREETYPE_VERSION}" "${FREETYPE_TARBALL}" "${FREETYPE_URL}" "${FREETYPE_FALLBACK_URL}" "${FREETYPE_SHA256}" "${FFMPEG_CACHE_ROOT}/libass-download.lock")
    justplayer_ensure_tarball("FriBidi ${FRIBIDI_VERSION}" "${FRIBIDI_TARBALL}" "${FRIBIDI_URL}" "" "${FRIBIDI_SHA256}" "${FFMPEG_CACHE_ROOT}/libass-download.lock")
    justplayer_ensure_tarball("HarfBuzz ${HARFBUZZ_VERSION}" "${HARFBUZZ_TARBALL}" "${HARFBUZZ_URL}" "" "${HARFBUZZ_SHA256}" "${FFMPEG_CACHE_ROOT}/libass-download.lock")
    justplayer_ensure_tarball("libass ${LIBASS_VERSION}" "${LIBASS_TARBALL}" "${LIBASS_URL}" "" "${LIBASS_SHA256}" "${FFMPEG_CACHE_ROOT}/libass-download.lock")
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
