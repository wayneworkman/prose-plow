# Host build of proseplow_quantize, used by convert_upstream.py when a manifest entry asks for a
# quantised GGUF (such as q4_k_m).
#
# It is built in its own directory rather than taken from the host test build for two reasons:
# 1. Gradle's convertModels task runs without the host test build having been configured;
# 2. The quantiser must produce the exact same bytes on every build machine, whether
#    SOURCE_DATE_EPOCH is set (reproducible build servers) or not, and regardless of host SIMD
#    extensions such as FMA. Host SIMD flags and floating-point contraction are therefore switched
#    off here so that block-scale fitting uses strict IEEE-754 single-precision arithmetic.
cmake_minimum_required(VERSION 3.22)
project(proseplow_quantize LANGUAGES C CXX)

if (ANDROID)
    message(FATAL_ERROR "proseplow_quantize is a host conversion tool and is never built for Android.")
endif()

get_filename_component(_repo "${CMAKE_CURRENT_SOURCE_DIR}/../.." ABSOLUTE)
set(_native "${_repo}/native")

file(RELATIVE_PATH _rel_build "${_native}" "${CMAKE_BINARY_DIR}")
if (NOT _rel_build MATCHES "^\\.\\./")
    message(FATAL_ERROR "Build out of tree: pass -B a scratch directory outside native/")
endif()

if (NOT PROSEPLOW_LLAMA_SRC OR NOT EXISTS "${PROSEPLOW_LLAMA_SRC}/.proseplow-prepared")
    message(FATAL_ERROR "PROSEPLOW_LLAMA_SRC must name a copy written by native/tools/prepare-llama-src.sh")
endif()

if (NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
    set(CMAKE_BUILD_TYPE Release CACHE STRING "Build type" FORCE)
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if (DEFINED ENV{PROSEPLOW_JOBS} AND "$ENV{PROSEPLOW_JOBS}" MATCHES "^[1-9][0-9]*$")
    set_property(GLOBAL PROPERTY JOB_POOLS "proseplow=$ENV{PROSEPLOW_JOBS}")
    set(CMAKE_JOB_POOL_COMPILE proseplow)
    set(CMAKE_JOB_POOL_LINK proseplow)
endif()

# Strict IEEE-754 scalar arithmetic so that k-quant block fitting rounds identically across CPUs.
add_compile_options(-ffp-contract=off)

set(BUILD_SHARED_LIBS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP      OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL        OFF CACHE BOOL "" FORCE)
set(LLAMA_LLGUIDANCE     OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP          OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE          OFF CACHE BOOL "" FORCE)
set(GGML_LTO             OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE          OFF CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI    OFF CACHE BOOL "" FORCE)
set(GGML_SSE42           OFF CACHE BOOL "" FORCE)
set(GGML_AVX             OFF CACHE BOOL "" FORCE)
set(GGML_AVX_VNNI        OFF CACHE BOOL "" FORCE)
set(GGML_AVX2            OFF CACHE BOOL "" FORCE)
set(GGML_BMI2            OFF CACHE BOOL "" FORCE)
set(GGML_AVX512          OFF CACHE BOOL "" FORCE)
set(GGML_AVX512_VBMI     OFF CACHE BOOL "" FORCE)
set(GGML_AVX512_VNNI     OFF CACHE BOOL "" FORCE)
set(GGML_AVX512_BF16     OFF CACHE BOOL "" FORCE)
set(GGML_FMA             OFF CACHE BOOL "" FORCE)
set(GGML_F16C            OFF CACHE BOOL "" FORCE)
set(GGML_AMX_TILE        OFF CACHE BOOL "" FORCE)
set(GGML_AMX_INT8        OFF CACHE BOOL "" FORCE)
set(GGML_AMX_BF16        OFF CACHE BOOL "" FORCE)
set(GGML_CUDA            OFF CACHE BOOL "" FORCE)
set(GGML_METAL           OFF CACHE BOOL "" FORCE)
set(GGML_HIP             OFF CACHE BOOL "" FORCE)
set(GGML_SYCL            OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN          OFF CACHE BOOL "" FORCE)
set(GGML_OPENCL          OFF CACHE BOOL "" FORCE)
set(GGML_BLAS            OFF CACHE BOOL "" FORCE)

file(STRINGS "${_native}/patches/UPSTREAM_COMMIT" _upstream_commit LIMIT_COUNT 1)
string(SUBSTRING "${_upstream_commit}" 0 7 LLAMA_BUILD_COMMIT)
set(LLAMA_BUILD_NUMBER 0)
get_filename_component(_llama_src_parent "${PROSEPLOW_LLAMA_SRC}" DIRECTORY)
set(ENV{GIT_CEILING_DIRECTORIES} "${_llama_src_parent}")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${PROSEPLOW_LLAMA_SRC}/.proseplow-prepared")

add_subdirectory("${PROSEPLOW_LLAMA_SRC}" "${CMAKE_BINARY_DIR}/llama.cpp" EXCLUDE_FROM_ALL)

unset(ENV{GIT_CEILING_DIRECTORIES})

foreach (_forbidden common llama-common)
    if (TARGET ${_forbidden})
        message(FATAL_ERROR "The ${_forbidden} target exists: only libllama may be built and linked")
    endif()
endforeach()

add_executable(proseplow_quantize quantize.cpp)
target_link_libraries(proseplow_quantize PRIVATE llama)
target_compile_options(proseplow_quantize PRIVATE -Wall -Wextra -Wpedantic)
