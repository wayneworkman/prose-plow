#ifndef PROSEPLOW_SPEECH_GGUF_LOADER_H
#define PROSEPLOW_SPEECH_GGUF_LOADER_H

#include "ggml.h"
#include "ggml-backend.h"

#include <cstddef>
#include <cstdint>
#include <string>
#include <unordered_map>
#include <vector>

namespace pp_speech {

void put_error(char * error, size_t error_size, const char * message);
void put_error(char * error, size_t error_size, const std::string & message);
void release_free_pages();

// Obtains a CPU ggml backend instance, configuring thread count and optional abort callback.
struct cpu_runner {
    ggml_backend_t backend = nullptr;

    cpu_runner() = default;
    ~cpu_runner();
    cpu_runner(const cpu_runner &) = delete;
    cpu_runner & operator=(const cpu_runner &) = delete;

    bool init(int32_t n_threads, ggml_abort_callback abort_cb, void * abort_data, std::string & err);
    bool compute(ggml_cgraph * graph, bool * was_aborted, std::string & err);
};

// Bounds-checked read-only GGUF v3 file mapped from a regular file path or an embedded
// (fd, offset, length) slice (such as an uncompressed 16 KiB-aligned asset inside an APK).
struct gguf_image {
    void *               map_addr = nullptr;
    size_t               map_size = 0;
    std::vector<uint8_t> fallback_bytes;
    const uint8_t *      base = nullptr;
    size_t               length = 0;
    ggml_context *       ctx = nullptr;

    std::unordered_map<std::string, uint64_t>             u64_kv;
    std::unordered_map<std::string, int64_t>              i64_kv;
    std::unordered_map<std::string, double>               f64_kv;
    std::unordered_map<std::string, std::string>          str_kv;
    std::unordered_map<std::string, std::vector<int32_t>> i32_arr_kv;
    std::unordered_map<std::string, std::vector<uint32_t>> u32_arr_kv;
    std::unordered_map<std::string, std::vector<uint8_t>> u8_arr_kv;
    std::unordered_map<std::string, ggml_tensor *>        tensors;

    gguf_image() = default;
    ~gguf_image();
    gguf_image(const gguf_image &) = delete;
    gguf_image & operator=(const gguf_image &) = delete;

    int32_t open_path(const char * path, std::string & err);
    int32_t open_fd(int fd, int64_t offset, int64_t slice_length, std::string & err);
    void    close();

    bool get_u32(const char * key, uint32_t & out) const;
    bool get_f32(const char * key, float & out) const;
    bool get_str(const char * key, std::string & out) const;
    ggml_tensor * require_tensor(
        const std::string & name,
        int                 n_dims,
        int64_t             ne0,
        int64_t             ne1,
        int64_t             ne2,
        std::string &       err) const;
};

// 1D convolution graph node using F32 im2col when kernel is F32 and F16 im2col when kernel is F16,
// preserving full float32 precision for validation files while keeping half-precision speed on F16.
ggml_tensor * build_conv_1d(
    ggml_context * ctx,
    ggml_tensor *  kernel,
    ggml_tensor *  input,
    int            stride,
    int            padding,
    int            dilation = 1);

} // namespace pp_speech

#endif
