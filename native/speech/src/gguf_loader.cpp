#include "gguf_loader.h"
#include "proseplow_speech.h"

#include "llama.h"

#include <algorithm>
#include <cstring>
#include <mutex>

#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#if defined(__ANDROID__) || defined(__GLIBC__)
#include <malloc.h>
#endif

extern "C" void pp_speech_wipe(void * data, size_t size) {
    if (data == nullptr || size == 0) {
        return;
    }
    std::memset(data, 0, size);
#if defined(__GNUC__) || defined(__clang__)
    __asm__ __volatile__("" : : "r"(data) : "memory");
#else
    volatile unsigned char * p = static_cast<volatile unsigned char *>(data);
    p[0] = p[0];
#endif
}

namespace pp_speech {

namespace {

enum gguf_val_type : uint32_t {
    GGUF_VAL_UINT8   = 0,
    GGUF_VAL_INT8    = 1,
    GGUF_VAL_UINT16  = 2,
    GGUF_VAL_INT16   = 3,
    GGUF_VAL_UINT32  = 4,
    GGUF_VAL_INT32   = 5,
    GGUF_VAL_FLOAT32 = 6,
    GGUF_VAL_BOOL    = 7,
    GGUF_VAL_STRING  = 8,
    GGUF_VAL_ARRAY   = 9,
    GGUF_VAL_UINT64  = 10,
    GGUF_VAL_INT64   = 11,
    GGUF_VAL_FLOAT64 = 12,
};

struct byte_cursor {
    const uint8_t * data = nullptr;
    size_t          len = 0;
    size_t          pos = 0;

    bool read_bytes(void * dst, size_t n) {
        if (n > len - pos) {
            return false;
        }
        if (n > 0) {
            std::memcpy(dst, data + pos, n);
            pos += n;
        }
        return true;
    }

    bool skip(size_t n) {
        if (n > len - pos) {
            return false;
        }
        pos += n;
        return true;
    }

    template <typename T>
    bool read_pod(T & out) {
        return read_bytes(&out, sizeof(T));
    }

    bool read_string(std::string & out, size_t max_len = 1u << 20) {
        uint64_t slen = 0;
        if (!read_pod(slen) || slen > max_len || slen > len - pos) {
            return false;
        }
        out.assign(reinterpret_cast<const char *>(data + pos), static_cast<size_t>(slen));
        pos += static_cast<size_t>(slen);
        return true;
    }
};

size_t scalar_size(uint32_t vtype) {
    switch (vtype) {
        case GGUF_VAL_UINT8:
        case GGUF_VAL_INT8:
        case GGUF_VAL_BOOL:    return 1;
        case GGUF_VAL_UINT16:
        case GGUF_VAL_INT16:   return 2;
        case GGUF_VAL_UINT32:
        case GGUF_VAL_INT32:
        case GGUF_VAL_FLOAT32: return 4;
        case GGUF_VAL_UINT64:
        case GGUF_VAL_INT64:
        case GGUF_VAL_FLOAT64: return 8;
        default:               return 0;
    }
}

bool align_up(size_t value, size_t alignment, size_t & out) {
    if (alignment == 0 || (alignment & (alignment - 1)) != 0) {
        return false;
    }
    const size_t mask = alignment - 1;
    if (value > static_cast<size_t>(-1) - mask) {
        return false;
    }
    out = (value + mask) & ~mask;
    return true;
}

std::once_flag g_host_backend_once;

void ensure_cpu_backend_registered() {
    if (ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU) != nullptr) {
        return;
    }
    std::call_once(g_host_backend_once, []() {
        if (ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU) == nullptr) {
            llama_backend_init();
        }
    });
}

struct raw_tensor_desc {
    std::string name;
    uint32_t    n_dims = 0;
    int64_t     ne[4] = {1, 1, 1, 1};
    ggml_type   type = GGML_TYPE_F32;
    uint64_t    rel_offset = 0;
    size_t      nbytes = 0;
};

} // namespace

void put_error(char * error, size_t error_size, const char * message) {
    if (error == nullptr || error_size == 0) {
        return;
    }
    const char * src = message != nullptr ? message : "";
    const size_t n = std::min(std::strlen(src), error_size - 1);
    std::memcpy(error, src, n);
    error[n] = '\0';
}

void put_error(char * error, size_t error_size, const std::string & message) {
    put_error(error, error_size, message.c_str());
}

void release_free_pages() {
#if defined(__ANDROID__)
    if (mallopt(M_PURGE_ALL, 0) == 0) {
        mallopt(M_PURGE, 0);
    }
#elif defined(__GLIBC__)
    malloc_trim(0);
#endif
}

cpu_runner::~cpu_runner() {
    if (backend != nullptr) {
        ggml_backend_free(backend);
        backend = nullptr;
    }
}

bool cpu_runner::init(int32_t n_threads, ggml_abort_callback abort_cb, void * abort_data, std::string & err) {
    ensure_cpu_backend_registered();
    ggml_backend_dev_t dev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
    if (dev == nullptr) {
        err = "no ggml CPU backend is registered";
        return false;
    }
    backend = ggml_backend_dev_init(dev, nullptr);
    if (backend == nullptr) {
        err = "failed to initialise ggml CPU backend";
        return false;
    }
    ggml_backend_reg_t reg = ggml_backend_dev_backend_reg(dev);
    if (reg != nullptr) {
        const auto set_threads = reinterpret_cast<ggml_backend_set_n_threads_t>(
            ggml_backend_reg_get_proc_address(reg, "ggml_backend_set_n_threads"));
        if (set_threads != nullptr) {
            set_threads(backend, std::max<int32_t>(1, std::min<int32_t>(n_threads, 16)));
        }
        const auto set_abort = reinterpret_cast<ggml_backend_set_abort_callback_t>(
            ggml_backend_reg_get_proc_address(reg, "ggml_backend_set_abort_callback"));
        if (set_abort != nullptr) {
            set_abort(backend, abort_cb, abort_data);
        }
    }
    return true;
}

bool cpu_runner::compute(ggml_cgraph * graph, bool * was_aborted, std::string & err) {
    if (was_aborted != nullptr) {
        *was_aborted = false;
    }
    const ggml_status st = ggml_backend_graph_compute(backend, graph);
    if (st == GGML_STATUS_SUCCESS) {
        return true;
    }
    if (st == GGML_STATUS_ABORTED) {
        if (was_aborted != nullptr) {
            *was_aborted = true;
        }
        err = "speech computation cancelled";
        return false;
    }
    err = "ggml CPU graph evaluation failed";
    return false;
}

gguf_image::~gguf_image() {
    close();
}

void gguf_image::close() {
    tensors.clear();
    u64_kv.clear();
    i64_kv.clear();
    f64_kv.clear();
    str_kv.clear();
    i32_arr_kv.clear();
    u32_arr_kv.clear();
    u8_arr_kv.clear();
    if (ctx != nullptr) {
        ggml_free(ctx);
        ctx = nullptr;
    }
    if (map_addr != nullptr && map_addr != MAP_FAILED && map_size > 0) {
        munmap(map_addr, map_size);
    }
    map_addr = nullptr;
    map_size = 0;
    if (!fallback_bytes.empty()) {
        pp_speech_wipe(fallback_bytes.data(), fallback_bytes.size());
        std::vector<uint8_t>().swap(fallback_bytes);
    }
    base = nullptr;
    length = 0;
}

int32_t gguf_image::open_path(const char * path, std::string & err) {
    if (path == nullptr || path[0] == '\0') {
        err = "empty model path";
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    const int fd = ::open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        err = "could not open speech model file";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    struct stat info;
    if (fstat(fd, &info) != 0 || !S_ISREG(info.st_mode) || info.st_size < 24) {
        ::close(fd);
        err = "speech model path is not a valid regular file";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    const int32_t rc = open_fd(fd, 0, static_cast<int64_t>(info.st_size), err);
    ::close(fd);
    return rc;
}

int32_t gguf_image::open_fd(int fd, int64_t offset, int64_t slice_length, std::string & err) {
    close();
    struct stat info;
    if (fd < 0 || offset < 0 || slice_length < 24 || fstat(fd, &info) != 0 || !S_ISREG(info.st_mode) ||
        offset > static_cast<int64_t>(info.st_size) || slice_length > static_cast<int64_t>(info.st_size) - offset) {
        err = "invalid file descriptor or byte range for speech GGUF";
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    if (static_cast<uint64_t>(slice_length) > static_cast<uint64_t>(static_cast<size_t>(-1) / 2)) {
        err = "speech GGUF slice is too large to map";
        return PP_SPEECH_ERR_INVALID_ARG;
    }
    const size_t total_len = static_cast<size_t>(slice_length);

    long page_sz = sysconf(_SC_PAGESIZE);
    if (page_sz <= 0) {
        page_sz = 4096;
    }
    bool mapped = false;
    if ((offset % 4) == 0) {
        const int64_t page_off = (offset / page_sz) * page_sz;
        const size_t delta = static_cast<size_t>(offset - page_off);
        if (delta <= static_cast<size_t>(-1) - total_len) {
            const size_t msize = delta + total_len;
            void * addr = mmap(nullptr, msize, PROT_READ, MAP_PRIVATE, fd, static_cast<off_t>(page_off));
            if (addr != MAP_FAILED) {
                map_addr = addr;
                map_size = msize;
                base = static_cast<const uint8_t *>(addr) + delta;
                length = total_len;
                mapped = true;
            }
        }
    }
    if (!mapped) {
        try {
            fallback_bytes.resize(total_len);
        } catch (...) {
            err = "out of memory reading speech GGUF";
            return PP_SPEECH_ERR_NO_MEMORY;
        }
        size_t done = 0;
        while (done < total_len) {
            const size_t chunk = std::min<size_t>(1u << 20, total_len - done);
            const ssize_t got = pread(fd, fallback_bytes.data() + done, chunk, static_cast<off_t>(offset + static_cast<int64_t>(done)));
            if (got <= 0) {
                close();
                err = "failed to read speech GGUF slice";
                return PP_SPEECH_ERR_LOAD_FAILED;
            }
            done += static_cast<size_t>(got);
        }
        base = fallback_bytes.data();
        length = total_len;
    }

    byte_cursor cur{base, length, 0};
    char magic[4] = {};
    uint32_t version = 0;
    uint64_t n_tensors = 0;
    uint64_t n_kv = 0;
    if (!cur.read_bytes(magic, 4) || std::memcmp(magic, "GGUF", 4) != 0) {
        close();
        err = "file slice does not begin with GGUF magic";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }
    if (!cur.read_pod(version) || version != 3 || !cur.read_pod(n_tensors) || !cur.read_pod(n_kv) ||
        n_tensors == 0 || n_tensors > 16384 || n_kv > 16384) {
        close();
        err = "unsupported or corrupt GGUF header";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    for (uint64_t i = 0; i < n_kv; ++i) {
        std::string key;
        uint32_t vtype = 0;
        if (!cur.read_string(key, 4096) || !cur.read_pod(vtype)) {
            close();
            err = "truncated GGUF metadata entry";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        switch (vtype) {
            case GGUF_VAL_UINT8: {
                uint8_t v = 0;
                if (!cur.read_pod(v)) { close(); err = "truncated uint8 metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                u64_kv[key] = v;
                break;
            }
            case GGUF_VAL_BOOL: {
                uint8_t v = 0;
                if (!cur.read_pod(v)) { close(); err = "truncated bool metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                u64_kv[key] = v != 0 ? 1u : 0u;
                break;
            }
            case GGUF_VAL_INT8: {
                int8_t v = 0;
                if (!cur.read_pod(v)) { close(); err = "truncated int8 metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                i64_kv[key] = v;
                break;
            }
            case GGUF_VAL_UINT16: {
                uint16_t v = 0;
                if (!cur.read_pod(v)) { close(); err = "truncated uint16 metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                u64_kv[key] = v;
                break;
            }
            case GGUF_VAL_INT16: {
                int16_t v = 0;
                if (!cur.read_pod(v)) { close(); err = "truncated int16 metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                i64_kv[key] = v;
                break;
            }
            case GGUF_VAL_UINT32: {
                uint32_t v = 0;
                if (!cur.read_pod(v)) { close(); err = "truncated uint32 metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                u64_kv[key] = v;
                break;
            }
            case GGUF_VAL_INT32: {
                int32_t v = 0;
                if (!cur.read_pod(v)) { close(); err = "truncated int32 metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                i64_kv[key] = v;
                break;
            }
            case GGUF_VAL_UINT64: {
                uint64_t v = 0;
                if (!cur.read_pod(v)) { close(); err = "truncated uint64 metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                u64_kv[key] = v;
                break;
            }
            case GGUF_VAL_INT64: {
                int64_t v = 0;
                if (!cur.read_pod(v)) { close(); err = "truncated int64 metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                i64_kv[key] = v;
                break;
            }
            case GGUF_VAL_FLOAT32: {
                float v = 0.0f;
                if (!cur.read_pod(v)) { close(); err = "truncated float32 metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                f64_kv[key] = static_cast<double>(v);
                break;
            }
            case GGUF_VAL_FLOAT64: {
                double v = 0.0;
                if (!cur.read_pod(v)) { close(); err = "truncated float64 metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                f64_kv[key] = v;
                break;
            }
            case GGUF_VAL_STRING: {
                std::string s;
                if (!cur.read_string(s, 1u << 22)) { close(); err = "truncated string metadata"; return PP_SPEECH_ERR_LOAD_FAILED; }
                str_kv[key] = std::move(s);
                break;
            }
            case GGUF_VAL_ARRAY: {
                uint32_t elem_type = 0;
                uint64_t count = 0;
                if (!cur.read_pod(elem_type) || !cur.read_pod(count) || count > (1u << 24)) {
                    close();
                    err = "invalid or oversized GGUF metadata array";
                    return PP_SPEECH_ERR_LOAD_FAILED;
                }
                if (elem_type == GGUF_VAL_INT32) {
                    const size_t bytes = static_cast<size_t>(count) * sizeof(int32_t);
                    if (bytes / sizeof(int32_t) != count || bytes > cur.len - cur.pos) {
                        close();
                        err = "truncated int32 metadata array";
                        return PP_SPEECH_ERR_LOAD_FAILED;
                    }
                    std::vector<int32_t> arr(static_cast<size_t>(count));
                    if (!cur.read_bytes(arr.data(), bytes)) { close(); err = "truncated int32 array"; return PP_SPEECH_ERR_LOAD_FAILED; }
                    i32_arr_kv[key] = std::move(arr);
                } else if (elem_type == GGUF_VAL_UINT32) {
                    const size_t bytes = static_cast<size_t>(count) * sizeof(uint32_t);
                    if (bytes / sizeof(uint32_t) != count || bytes > cur.len - cur.pos) {
                        close();
                        err = "truncated uint32 metadata array";
                        return PP_SPEECH_ERR_LOAD_FAILED;
                    }
                    std::vector<uint32_t> arr(static_cast<size_t>(count));
                    if (!cur.read_bytes(arr.data(), bytes)) { close(); err = "truncated uint32 array"; return PP_SPEECH_ERR_LOAD_FAILED; }
                    u32_arr_kv[key] = std::move(arr);
                } else if (elem_type == GGUF_VAL_UINT8) {
                    const size_t bytes = static_cast<size_t>(count);
                    if (bytes > cur.len - cur.pos) {
                        close();
                        err = "truncated uint8 metadata array";
                        return PP_SPEECH_ERR_LOAD_FAILED;
                    }
                    std::vector<uint8_t> arr(bytes);
                    if (!cur.read_bytes(arr.data(), bytes)) { close(); err = "truncated uint8 array"; return PP_SPEECH_ERR_LOAD_FAILED; }
                    u8_arr_kv[key] = std::move(arr);
                } else if (elem_type == GGUF_VAL_STRING) {
                    std::string tmp;
                    for (uint64_t j = 0; j < count; ++j) {
                        if (!cur.read_string(tmp, 1u << 20)) {
                            close();
                            err = "truncated string element in metadata array";
                            return PP_SPEECH_ERR_LOAD_FAILED;
                        }
                    }
                } else {
                    const size_t esz = scalar_size(elem_type);
                    if (esz == 0 || count > (cur.len - cur.pos) / esz || !cur.skip(static_cast<size_t>(count) * esz)) {
                        close();
                        err = "unsupported or truncated metadata array";
                        return PP_SPEECH_ERR_LOAD_FAILED;
                    }
                }
                break;
            }
            default:
                close();
                err = "unknown GGUF metadata value type";
                return PP_SPEECH_ERR_LOAD_FAILED;
        }
    }

    size_t alignment = 32;
    const auto align_it = u64_kv.find("general.alignment");
    if (align_it != u64_kv.end()) {
        if (align_it->second < 4 || align_it->second > 65536 || (align_it->second & (align_it->second - 1)) != 0) {
            close();
            err = "invalid GGUF general.alignment";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        alignment = static_cast<size_t>(align_it->second);
    }

    std::vector<raw_tensor_desc> descs;
    descs.reserve(static_cast<size_t>(n_tensors));
    for (uint64_t i = 0; i < n_tensors; ++i) {
        raw_tensor_desc td;
        if (!cur.read_string(td.name, 512) || td.name.empty() || td.name.size() >= GGML_MAX_NAME) {
            close();
            err = "invalid GGUF tensor name";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        if (!cur.read_pod(td.n_dims) || td.n_dims < 1 || td.n_dims > 4) {
            close();
            err = "invalid GGUF tensor rank";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        uint64_t elem_count = 1;
        for (uint32_t d = 0; d < td.n_dims; ++d) {
            uint64_t dim = 0;
            if (!cur.read_pod(dim) || dim == 0 || dim > (1ull << 30) || elem_count > (1ull << 32) / dim) {
                close();
                err = "invalid or overflowing GGUF tensor dimension";
                return PP_SPEECH_ERR_LOAD_FAILED;
            }
            td.ne[d] = static_cast<int64_t>(dim);
            elem_count *= dim;
        }
        uint32_t raw_type = 0;
        if (!cur.read_pod(raw_type) || !cur.read_pod(td.rel_offset)) {
            close();
            err = "truncated GGUF tensor descriptor";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        if (raw_type != static_cast<uint32_t>(GGML_TYPE_F32) &&
            raw_type != static_cast<uint32_t>(GGML_TYPE_F16) &&
            raw_type != static_cast<uint32_t>(GGML_TYPE_I32) &&
            raw_type != static_cast<uint32_t>(GGML_TYPE_I8)) {
            close();
            err = "unsupported tensor quantisation type in speech GGUF";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        td.type = static_cast<ggml_type>(raw_type);
        const size_t elem_bytes =
            (td.type == GGML_TYPE_F32 || td.type == GGML_TYPE_I32) ? 4u :
            (td.type == GGML_TYPE_F16) ? 2u : 1u;
        if (elem_count > static_cast<uint64_t>(length) / elem_bytes) {
            close();
            err = "GGUF tensor size exceeds file slice";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        td.nbytes = static_cast<size_t>(elem_count) * elem_bytes;
        descs.push_back(std::move(td));
    }

    size_t data_start = 0;
    if (!align_up(cur.pos, alignment, data_start) || data_start > length) {
        close();
        err = "truncated GGUF tensor data section";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    size_t max_rel_end = 0;
    for (const auto & td : descs) {
        if (td.rel_offset > length - data_start || td.nbytes > (length - data_start) - static_cast<size_t>(td.rel_offset)) {
            close();
            err = "GGUF tensor data extends past the given file length";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        const size_t rel_end = static_cast<size_t>(td.rel_offset) + td.nbytes;
        if (rel_end > max_rel_end) {
            max_rel_end = rel_end;
        }
        const uintptr_t addr = reinterpret_cast<uintptr_t>(base + data_start + static_cast<size_t>(td.rel_offset));
        const size_t req_align =
            (td.type == GGML_TYPE_F32 || td.type == GGML_TYPE_I32) ? 4u :
            (td.type == GGML_TYPE_F16) ? 2u : 1u;
        if ((addr % req_align) != 0) {
            close();
            err = "unaligned tensor payload in GGUF slice";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
    }
    size_t aligned_data_end = 0;
    if (!align_up(max_rel_end, alignment, aligned_data_end) || aligned_data_end > length - data_start) {
        close();
        err = "GGUF file slice is truncated before end of aligned tensor section";
        return PP_SPEECH_ERR_LOAD_FAILED;
    }

    const size_t ctx_mem = descs.size() * ggml_tensor_overhead() + 4096;
    ggml_init_params params = {ctx_mem, nullptr, true};
    ctx = ggml_init(params);
    if (ctx == nullptr) {
        close();
        err = "failed to allocate ggml tensor metadata context";
        return PP_SPEECH_ERR_NO_MEMORY;
    }

    for (const auto & td : descs) {
        if (tensors.find(td.name) != tensors.end()) {
            close();
            err = "duplicate tensor name in speech GGUF";
            return PP_SPEECH_ERR_LOAD_FAILED;
        }
        ggml_tensor * t = ggml_new_tensor(ctx, td.type, static_cast<int>(td.n_dims), td.ne);
        if (t == nullptr) {
            close();
            err = "failed to create ggml tensor descriptor";
            return PP_SPEECH_ERR_NO_MEMORY;
        }
        ggml_set_name(t, td.name.c_str());
        t->data = const_cast<uint8_t *>(base + data_start + static_cast<size_t>(td.rel_offset));
        tensors.emplace(td.name, t);
    }

    return PP_SPEECH_OK;
}

bool gguf_image::get_u32(const char * key, uint32_t & out) const {
    const auto it = u64_kv.find(key);
    if (it == u64_kv.end() || it->second > 0xFFFFFFFFull) {
        return false;
    }
    out = static_cast<uint32_t>(it->second);
    return true;
}

bool gguf_image::get_f32(const char * key, float & out) const {
    const auto it = f64_kv.find(key);
    if (it == f64_kv.end()) {
        return false;
    }
    out = static_cast<float>(it->second);
    return true;
}

bool gguf_image::get_str(const char * key, std::string & out) const {
    const auto it = str_kv.find(key);
    if (it == str_kv.end()) {
        return false;
    }
    out = it->second;
    return true;
}

ggml_tensor * gguf_image::require_tensor(
    const std::string & name,
    int                 n_dims,
    int64_t             ne0,
    int64_t             ne1,
    int64_t             ne2,
    std::string &       err) const {
    const auto it = tensors.find(name);
    if (it == tensors.end()) {
        err = "missing required tensor: " + name;
        return nullptr;
    }
    ggml_tensor * t = it->second;
    if (t->type != GGML_TYPE_F32 && t->type != GGML_TYPE_F16) {
        err = "unexpected element type on tensor: " + name;
        return nullptr;
    }
    if (ggml_n_dims(t) > n_dims || t->ne[0] != ne0 || t->ne[1] != ne1 || t->ne[2] != ne2 || t->ne[3] != 1) {
        err = "unexpected shape on tensor: " + name;
        return nullptr;
    }
    return t;
}

ggml_tensor * build_conv_1d(
    ggml_context * ctx,
    ggml_tensor *  kernel,
    ggml_tensor *  input,
    int            stride,
    int            padding,
    int            dilation) {
    ggml_tensor * im2col = ggml_im2col(ctx, kernel, input, stride, 0, padding, 0, dilation, 0, false, GGML_TYPE_F32);
    ggml_tensor * cols = ggml_reshape_2d(ctx, im2col, im2col->ne[0], im2col->ne[2] * im2col->ne[1]);
    ggml_tensor * weights = ggml_reshape_2d(ctx, kernel, kernel->ne[0] * kernel->ne[1], kernel->ne[2]);
    ggml_tensor * prod = ggml_mul_mat(ctx, weights, cols);
    ggml_tensor * shaped = ggml_reshape_3d(ctx, prod, kernel->ne[2], im2col->ne[1], im2col->ne[2]);
    return ggml_cont(ctx, ggml_permute(ctx, shaped, 1, 0, 2, 3));
}

} // namespace pp_speech
