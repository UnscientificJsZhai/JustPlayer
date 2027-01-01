cmake_minimum_required(VERSION 3.22.1)
project("reference_decoder_plugin" LANGUAGES C CXX)

get_filename_component(PLUGIN_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../.." ABSOLUTE)

set(DAV1D_VERSION "1.5.3")
set(DAV1D_URL "https://downloads.videolan.org/pub/videolan/dav1d/${DAV1D_VERSION}/dav1d-${DAV1D_VERSION}.tar.xz")
set(DAV1D_FALLBACK_URL "https://download.videolan.org/pub/videolan/dav1d/${DAV1D_VERSION}/dav1d-${DAV1D_VERSION}.tar.xz")
set(DAV1D_SHA256 "732010aa5ef461fa93355ed2c6c5fedb48ddc4b74e697eaabe8907eaeb943011")
set(NATIVE_API_LEVEL 29)

option(REFERENCE_PLUGIN_ALLOW_NO_DAV1D "仅在无网络且仅需 FLAC 的特殊验证中允许跳过 dav1d" OFF)

# 源码包和各 ABI 的静态库均由插件独立校验、构建和缓存。
set(LOCAL_CACHE_ROOT "${PLUGIN_ROOT}/.gradle/dav1d-cache")
set(DAV1D_REVISION "")
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(DAV1D_REVISION "-sve-guard")
endif()
set(DAV1D_CACHE_DIR "${LOCAL_CACHE_ROOT}/dav1d-${DAV1D_VERSION}${DAV1D_REVISION}")
set(DAV1D_INSTALL_DIR "${DAV1D_CACHE_DIR}/${ANDROID_ABI}")

function(prepare_dav1d)
    file(MAKE_DIRECTORY "${LOCAL_CACHE_ROOT}")
    file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-build-${ANDROID_ABI}.lock" DIRECTORY)

    if(NOT (EXISTS "${DAV1D_INSTALL_DIR}/lib/libdav1d.a" AND EXISTS "${DAV1D_INSTALL_DIR}/include/dav1d/dav1d.h"))
        set(DAV1D_TARBALL "${LOCAL_CACHE_ROOT}/dav1d-${DAV1D_VERSION}.tar.xz")
        file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-download.lock" DIRECTORY)
        if(NOT EXISTS "${DAV1D_TARBALL}")
            set(_tmp "${DAV1D_TARBALL}.${ANDROID_ABI}.${CMAKE_BUILD_TYPE}.tmp")
            set(_downloaded FALSE)
            set(_last_error "")
            foreach(_candidate IN ITEMS "${DAV1D_URL}" "${DAV1D_FALLBACK_URL}")
                file(REMOVE "${_tmp}")
                message(STATUS "参考插件正在下载 dav1d ${DAV1D_VERSION} 官方源码包...")
                file(DOWNLOAD "${_candidate}" "${_tmp}" SHOW_PROGRESS STATUS _dl_status)
                list(GET _dl_status 0 _dl_code)
                if(_dl_code EQUAL 0 AND EXISTS "${_tmp}")
                    file(SHA256 "${_tmp}" _actual_sha)
                    if("${_actual_sha}" STREQUAL "${DAV1D_SHA256}")
                        set(_downloaded TRUE)
                        break()
                    else()
                        set(_last_error "SHA-256 不匹配（期望 ${DAV1D_SHA256}，实际 ${_actual_sha}）")
                        file(REMOVE "${_tmp}")
                    endif()
                else()
                    set(_last_error "${_dl_status}")
                    file(REMOVE "${_tmp}")
                endif()
            endforeach()
            if(_downloaded)
                file(RENAME "${_tmp}" "${DAV1D_TARBALL}")
            else()
                file(REMOVE "${_tmp}")
                file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-download.lock" DIRECTORY RELEASE)
                file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)
                if(NOT REFERENCE_PLUGIN_ALLOW_NO_DAV1D)
                    message(FATAL_ERROR "独立构建参考插件下载 dav1d ${DAV1D_VERSION} 失败：${_last_error}")
                endif()
                return()
            endif()
        else()
            file(SHA256 "${DAV1D_TARBALL}" _cached_sha)
            if(NOT "${_cached_sha}" STREQUAL "${DAV1D_SHA256}")
                file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-download.lock" DIRECTORY RELEASE)
                file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)
                message(FATAL_ERROR "缓存的 dav1d 源码包 SHA-256 不匹配：${_cached_sha}")
            endif()
        endif()
        file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-download.lock" DIRECTORY RELEASE)

        if(EXISTS "${DAV1D_TARBALL}")
            get_filename_component(CMAKE_BIN_DIR "${CMAKE_COMMAND}" DIRECTORY)
            find_program(NINJA_EXECUTABLE NAMES ninja HINTS "${CMAKE_BIN_DIR}" "/usr/bin" "/opt/homebrew/bin" NO_CMAKE_FIND_ROOT_PATH)
            if(NOT NINJA_EXECUTABLE)
                file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)
                message(FATAL_ERROR "独立构建 dav1d 未找到可用的 ninja 工具")
            endif()

            include(ProcessorCount)
            ProcessorCount(NPROC)
            if(NPROC EQUAL 0)
                set(NPROC 4)
            endif()

            set(DAV1D_NASM_EXECUTABLE "")
            if(ANDROID_ABI STREQUAL "x86_64")
                find_program(NASM_EXECUTABLE NAMES nasm HINTS "/usr/bin" "/usr/local/bin" "/opt/homebrew/bin" NO_CMAKE_FIND_ROOT_PATH)
                if(NASM_EXECUTABLE)
                    execute_process(COMMAND "${NASM_EXECUTABLE}" "-v" OUTPUT_VARIABLE _nasm_ver ERROR_QUIET RESULT_VARIABLE _nasm_res)
                    if(_nasm_res EQUAL 0 AND _nasm_ver MATCHES "NASM version ([0-9]+\\.[0-9]+(\\.[0-9]+)?)")
                        if(CMAKE_MATCH_1 VERSION_GREATER_EQUAL "2.14")
                            set(DAV1D_NASM_EXECUTABLE "${NASM_EXECUTABLE}")
                        endif()
                    endif()
                endif()
            endif()

            set(DAV1D_WORK "${CMAKE_CURRENT_BINARY_DIR}/dav1d-standalone-work")
            file(REMOVE_RECURSE "${DAV1D_WORK}")
            file(MAKE_DIRECTORY "${DAV1D_WORK}")
            file(ARCHIVE_EXTRACT INPUT "${DAV1D_TARBALL}" DESTINATION "${DAV1D_WORK}")
            set(DAV1D_SRC_DIR "${DAV1D_WORK}/dav1d-${DAV1D_VERSION}")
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

            set(DAV1D_CMAKE_DIR "${DAV1D_WORK}/dav1d-cmake")
            set(DAV1D_OBJ_DIR "${DAV1D_WORK}/build-${ANDROID_ABI}")
            set(DAV1D_STAGING_DIR "${DAV1D_WORK}/staging-${ANDROID_ABI}")
            file(MAKE_DIRECTORY "${DAV1D_CMAKE_DIR}")
            file(MAKE_DIRECTORY "${DAV1D_STAGING_DIR}")

            file(WRITE "${DAV1D_CMAKE_DIR}/CMakeLists.txt" [=[
cmake_minimum_required(VERSION 3.22.1)
project(dav1d LANGUAGES C ASM)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_TRY_COMPILE_TARGET_TYPE STATIC_LIBRARY)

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
        dav1d_probe_c_asm("archext_${_ext}" "${_arch_prefix} \".arch_extension ${_ext}\\n\"" "DAV1D_ARCHEXT_${_EXT}_DIR")
        set(_ext_dir_str "")
        if(DAV1D_ARCHEXT_${_EXT}_DIR)
            set(HAVE_AS_ARCHEXT_${_EXT}_DIRECTIVE 1)
            set(_ext_dir_str "\".arch_extension ${_ext}\\n\"")
        endif()
        dav1d_probe_c_asm("instr_${_ext}" "${_arch_prefix} ${_ext_dir_str} \"${_ext_instr_${_ext}}\\n\"" "DAV1D_HAVE_${_EXT}_INSTR")
        if(DAV1D_HAVE_${_EXT}_INSTR)
            set(HAVE_${_EXT} 1)
        endif()
    endforeach()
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

file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/vcs_version.h" "#define DAV1D_VERSION \"${DAV1D_VERSION}\"\n")
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/config.h"
"#define CONFIG_8BPC 1\n#define CONFIG_16BPC 1\n#define CONFIG_LOG 1\n#define CONFIG_MACOS_KPERF 0\n"
"#define TRIM_DSP_FUNCTIONS 1\n#define HAVE_ASM ${HAVE_ASM}\n#define ENDIANNESS_BIG 0\n"
"#define ARCH_AARCH64 ${ARCH_AARCH64}\n#define ARCH_ARM ${ARCH_ARM}\n#define ARCH_X86 ${ARCH_X86}\n"
"#define ARCH_X86_64 ${ARCH_X86_64}\n#define ARCH_X86_32 ${ARCH_X86_32}\n#define ARCH_PPC64LE 0\n"
"#define ARCH_RISCV 0\n#define ARCH_RV32 0\n#define ARCH_RV64 0\n#define ARCH_LOONGARCH 0\n"
"#define ARCH_LOONGARCH32 0\n#define ARCH_LOONGARCH64 0\n#define HAVE_CLOCK_GETTIME 1\n"
"#define HAVE_POSIX_MEMALIGN 1\n#define HAVE_MEMALIGN 1\n#define HAVE_ALIGNED_ALLOC 1\n#define HAVE_DLSYM 0\n"
"#define HAVE_SYS_TYPES_H 1\n#define HAVE_UNISTD_H 1\n#define HAVE_IO_H 0\n#define HAVE_PTHREAD_NP_H 0\n"
"#define HAVE_GETAUXVAL ${HAVE_GETAUXVAL}\n#define HAVE_ELF_AUX_INFO 0\n#define HAVE_PTHREAD_GETAFFINITY_NP 0\n"
"#define HAVE_PTHREAD_SETAFFINITY_NP 0\n#define HAVE_PTHREAD_SETNAME_NP 1\n#define HAVE_PTHREAD_SET_NAME_NP 0\n"
"#define HAVE_C11_GENERIC 1\n#define HAVE_AS_FUNC 0\n#define HAVE_AS_ARCH_DIRECTIVE ${HAVE_AS_ARCH_DIRECTIVE}\n"
"${_as_arch_level_line}${_pic_line}"
"#define HAVE_AS_ARCHEXT_DOTPROD_DIRECTIVE ${HAVE_AS_ARCHEXT_DOTPROD_DIRECTIVE}\n"
"#define HAVE_AS_ARCHEXT_I8MM_DIRECTIVE ${HAVE_AS_ARCHEXT_I8MM_DIRECTIVE}\n"
"#define HAVE_AS_ARCHEXT_SVE_DIRECTIVE ${HAVE_AS_ARCHEXT_SVE_DIRECTIVE}\n"
"#define HAVE_AS_ARCHEXT_SVE2_DIRECTIVE ${HAVE_AS_ARCHEXT_SVE2_DIRECTIVE}\n"
"#define HAVE_DOTPROD ${HAVE_DOTPROD}\n#define HAVE_I8MM ${HAVE_I8MM}\n#define HAVE_SVE ${HAVE_SVE}\n#define HAVE_SVE2 ${HAVE_SVE2}\n"
)

set(DAV1D_COMMON_SOURCES
    "${DAV1D_SRC_DIR}/src/cdf.c" "${DAV1D_SRC_DIR}/src/cpu.c" "${DAV1D_SRC_DIR}/src/ctx.c"
    "${DAV1D_SRC_DIR}/src/data.c" "${DAV1D_SRC_DIR}/src/decode.c" "${DAV1D_SRC_DIR}/src/dequant_tables.c"
    "${DAV1D_SRC_DIR}/src/getbits.c" "${DAV1D_SRC_DIR}/src/intra_edge.c" "${DAV1D_SRC_DIR}/src/itx_1d.c"
    "${DAV1D_SRC_DIR}/src/lf_mask.c" "${DAV1D_SRC_DIR}/src/lib.c" "${DAV1D_SRC_DIR}/src/log.c"
    "${DAV1D_SRC_DIR}/src/mem.c" "${DAV1D_SRC_DIR}/src/msac.c" "${DAV1D_SRC_DIR}/src/obu.c"
    "${DAV1D_SRC_DIR}/src/pal.c" "${DAV1D_SRC_DIR}/src/picture.c" "${DAV1D_SRC_DIR}/src/qm.c"
    "${DAV1D_SRC_DIR}/src/ref.c" "${DAV1D_SRC_DIR}/src/refmvs.c" "${DAV1D_SRC_DIR}/src/scan.c"
    "${DAV1D_SRC_DIR}/src/tables.c" "${DAV1D_SRC_DIR}/src/thread_task.c" "${DAV1D_SRC_DIR}/src/warpmv.c"
    "${DAV1D_SRC_DIR}/src/wedge.c"
)
set(DAV1D_TMPL_SOURCES
    "${DAV1D_SRC_DIR}/src/cdef_apply_tmpl.c" "${DAV1D_SRC_DIR}/src/cdef_tmpl.c"
    "${DAV1D_SRC_DIR}/src/fg_apply_tmpl.c" "${DAV1D_SRC_DIR}/src/filmgrain_tmpl.c"
    "${DAV1D_SRC_DIR}/src/ipred_prepare_tmpl.c" "${DAV1D_SRC_DIR}/src/ipred_tmpl.c"
    "${DAV1D_SRC_DIR}/src/itx_tmpl.c" "${DAV1D_SRC_DIR}/src/lf_apply_tmpl.c"
    "${DAV1D_SRC_DIR}/src/loopfilter_tmpl.c" "${DAV1D_SRC_DIR}/src/looprestoration_tmpl.c"
    "${DAV1D_SRC_DIR}/src/lr_apply_tmpl.c" "${DAV1D_SRC_DIR}/src/mc_tmpl.c"
    "${DAV1D_SRC_DIR}/src/recon_tmpl.c"
)
set(DAV1D_ARCH_SOURCES "")
set(DAV1D_NASM_OBJS "")
if(HAVE_ASM)
    if(ARCH_AARCH64)
        list(APPEND DAV1D_ARCH_SOURCES
            "${DAV1D_SRC_DIR}/src/arm/cpu.c" "${DAV1D_SRC_DIR}/src/arm/64/itx.S"
            "${DAV1D_SRC_DIR}/src/arm/64/looprestoration_common.S" "${DAV1D_SRC_DIR}/src/arm/64/msac.S"
            "${DAV1D_SRC_DIR}/src/arm/64/refmvs.S" "${DAV1D_SRC_DIR}/src/arm/64/cdef.S"
            "${DAV1D_SRC_DIR}/src/arm/64/filmgrain.S" "${DAV1D_SRC_DIR}/src/arm/64/ipred.S"
            "${DAV1D_SRC_DIR}/src/arm/64/loopfilter.S" "${DAV1D_SRC_DIR}/src/arm/64/looprestoration.S"
            "${DAV1D_SRC_DIR}/src/arm/64/mc.S" "${DAV1D_SRC_DIR}/src/arm/64/mc_dotprod.S"
            "${DAV1D_SRC_DIR}/src/arm/64/cdef16.S" "${DAV1D_SRC_DIR}/src/arm/64/filmgrain16.S"
            "${DAV1D_SRC_DIR}/src/arm/64/ipred16.S" "${DAV1D_SRC_DIR}/src/arm/64/itx16.S"
            "${DAV1D_SRC_DIR}/src/arm/64/loopfilter16.S" "${DAV1D_SRC_DIR}/src/arm/64/looprestoration16.S"
            "${DAV1D_SRC_DIR}/src/arm/64/mc16.S" "${DAV1D_SRC_DIR}/src/arm/64/mc16_sve.S"
        )
    elseif(ARCH_X86_64)
        list(APPEND DAV1D_ARCH_SOURCES "${DAV1D_SRC_DIR}/src/x86/cpu.c")
        file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/config.asm"
            "%define private_prefix dav1d\n%define ARCH_X86_64 1\n%define ARCH_X86_32 0\n"
            "%define PIC 1\n%define FORCE_VEX_ENCODING 0\n%define STACK_ALIGNMENT 16\n"
        )
        set(DAV1D_X86_ASM_FILES
            cpuid.asm msac.asm pal.asm refmvs.asm itx_avx512.asm cdef_avx2.asm itx_avx2.asm cdef_sse.asm
            itx_sse.asm cdef_avx512.asm filmgrain_avx512.asm ipred_avx512.asm loopfilter_avx512.asm
            looprestoration_avx512.asm mc_avx512.asm filmgrain_avx2.asm ipred_avx2.asm loopfilter_avx2.asm
            looprestoration_avx2.asm mc_avx2.asm filmgrain_sse.asm ipred_sse.asm loopfilter_sse.asm
            looprestoration_sse.asm mc_sse.asm cdef16_avx512.asm filmgrain16_avx512.asm ipred16_avx512.asm
            itx16_avx512.asm loopfilter16_avx512.asm looprestoration16_avx512.asm mc16_avx512.asm
            cdef16_avx2.asm filmgrain16_avx2.asm ipred16_avx2.asm itx16_avx2.asm loopfilter16_avx2.asm
            looprestoration16_avx2.asm mc16_avx2.asm cdef16_sse.asm filmgrain16_sse.asm ipred16_sse.asm
            itx16_sse.asm loopfilter16_sse.asm looprestoration16_sse.asm mc16_sse.asm
        )
        foreach(_asm_file IN LISTS DAV1D_X86_ASM_FILES)
            get_filename_component(_asm_base "${_asm_file}" NAME_WE)
            set(_asm_src "${DAV1D_SRC_DIR}/src/x86/${_asm_file}")
            set(_asm_obj "${CMAKE_CURRENT_BINARY_DIR}/nasm_objs/${_asm_base}.o")
            file(MAKE_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/nasm_objs")
            add_custom_command(
                OUTPUT "${_asm_obj}"
                COMMAND "${DAV1D_NASM_EXECUTABLE}" -f elf64 -I "${DAV1D_SRC_DIR}/src/" -I "${CMAKE_CURRENT_BINARY_DIR}/" "${_asm_src}" -o "${_asm_obj}"
                DEPENDS "${_asm_src}" "${CMAKE_CURRENT_BINARY_DIR}/config.asm"
            )
            list(APPEND DAV1D_NASM_OBJS "${_asm_obj}")
        endforeach()
    endif()
endif()

set(DAV1D_INCLUDE_DIRS "${CMAKE_CURRENT_BINARY_DIR}" "${DAV1D_SRC_DIR}" "${DAV1D_SRC_DIR}/include" "${DAV1D_SRC_DIR}/include/dav1d")
set(DAV1D_COMMON_C_FLAGS -D_GNU_SOURCE -O3 -DNDEBUG -fPIC -fvisibility=hidden -fomit-frame-pointer -ffast-math ${DAV1D_EXTRA_C_FLAGS})
foreach(_bpc IN ITEMS 8 16)
    add_library("dav1d_bitdepth_${_bpc}" OBJECT ${DAV1D_TMPL_SOURCES})
    target_include_directories("dav1d_bitdepth_${_bpc}" PRIVATE ${DAV1D_INCLUDE_DIRS})
    target_compile_definitions("dav1d_bitdepth_${_bpc}" PRIVATE "BITDEPTH=${_bpc}")
    target_compile_options("dav1d_bitdepth_${_bpc}" PRIVATE ${DAV1D_COMMON_C_FLAGS})
endforeach()

add_library(dav1d STATIC ${DAV1D_COMMON_SOURCES} ${DAV1D_ARCH_SOURCES} ${DAV1D_NASM_OBJS} $<TARGET_OBJECTS:dav1d_bitdepth_8> $<TARGET_OBJECTS:dav1d_bitdepth_16>)
target_include_directories(dav1d PRIVATE ${DAV1D_INCLUDE_DIRS})
target_compile_options(dav1d PRIVATE $<$<COMPILE_LANGUAGE:C>:${DAV1D_COMMON_C_FLAGS}> $<$<COMPILE_LANGUAGE:ASM>:-fPIC>)
install(TARGETS dav1d ARCHIVE DESTINATION lib)
install(FILES
    "${DAV1D_SRC_DIR}/include/dav1d/common.h" "${DAV1D_SRC_DIR}/include/dav1d/data.h"
    "${DAV1D_SRC_DIR}/include/dav1d/dav1d.h" "${DAV1D_SRC_DIR}/include/dav1d/headers.h"
    "${DAV1D_SRC_DIR}/include/dav1d/picture.h" "${DAV1D_SRC_DIR}/include/dav1d/version.h"
    DESTINATION include/dav1d
)
]=])

            set(DAV1D_CMAKE_EXTRA_ARGS "")
            if(ANDROID_ABI STREQUAL "x86_64" AND NOT "${DAV1D_NASM_EXECUTABLE}" STREQUAL "")
                list(APPEND DAV1D_CMAKE_EXTRA_ARGS "-DDAV1D_NASM_EXECUTABLE=${DAV1D_NASM_EXECUTABLE}")
            endif()

            message(STATUS "参考插件正在独立编译 dav1d ${DAV1D_VERSION} (${ANDROID_ABI}, 8-bit + 16-bit)...")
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
                file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)
                message(FATAL_ERROR "参考插件独立配置 dav1d 失败，退出码：${_dav1d_cfg_res}")
            endif()
            execute_process(COMMAND "${CMAKE_COMMAND}" --build "${DAV1D_OBJ_DIR}" --parallel "${NPROC}" RESULT_VARIABLE _dav1d_build_res)
            if(NOT _dav1d_build_res EQUAL 0)
                file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)
                message(FATAL_ERROR "参考插件独立编译 dav1d 失败，退出码：${_dav1d_build_res}")
            endif()
            execute_process(COMMAND "${CMAKE_COMMAND}" --install "${DAV1D_OBJ_DIR}" RESULT_VARIABLE _dav1d_install_res)
            if(NOT _dav1d_install_res EQUAL 0)
                file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)
                message(FATAL_ERROR "参考插件独立安装 dav1d 失败，退出码：${_dav1d_install_res}")
            endif()
            file(REMOVE_RECURSE "${DAV1D_INSTALL_DIR}")
            file(MAKE_DIRECTORY "${DAV1D_CACHE_DIR}")
            file(RENAME "${DAV1D_STAGING_DIR}" "${DAV1D_INSTALL_DIR}")
            file(REMOVE_RECURSE "${DAV1D_WORK}")
        endif()
    endif()
    file(LOCK "${LOCAL_CACHE_ROOT}/dav1d-build-${ANDROID_ABI}.lock" DIRECTORY RELEASE)
endfunction()

prepare_dav1d()
set(DAV1D_LIB "${DAV1D_INSTALL_DIR}/lib/libdav1d.a")
set(DAV1D_INC "${DAV1D_INSTALL_DIR}/include")

add_library(reference_decoder_plugin SHARED
    reference_plugin_jni.cpp
)

if(EXISTS "${DAV1D_LIB}" AND EXISTS "${DAV1D_INC}/dav1d/dav1d.h")
    target_compile_definitions(reference_decoder_plugin PRIVATE HAVE_LIBDAV1D=1)
    target_include_directories(reference_decoder_plugin PRIVATE "${DAV1D_INC}")
    target_link_libraries(reference_decoder_plugin PRIVATE "${DAV1D_LIB}" log m)
elseif(REFERENCE_PLUGIN_ALLOW_NO_DAV1D)
    target_compile_definitions(reference_decoder_plugin PRIVATE HAVE_LIBDAV1D=0)
    target_link_libraries(reference_decoder_plugin PRIVATE log m)
else()
    message(FATAL_ERROR "未找到 libdav1d.a，拒绝构建缺少真实 AV1 解码器的参考插件")
endif()

# Android 15+ 强制要求 16 KB ELF 页对齐
target_link_options(reference_decoder_plugin PRIVATE "-Wl,-z,max-page-size=16384")
