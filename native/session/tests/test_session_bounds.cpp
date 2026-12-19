// Standalone bounds checks for the generation session that require no bundled model weights:
// - pp_session_open_fd clamps GGUF header parsing strictly to [offset, offset + length) even when
//   trailing bytes follow the slice in the containing file;
// - pp_stream::piece_writer refuses state writes whose byte count disagrees with the declared
//   header size before any overrun byte reaches the caller's sink.

#include "proseplow_session.h"
#include "../src/state_stream.h"
#include "support/test_support.h"

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <limits>
#include <vector>

#include <sys/resource.h>
#include <unistd.h>

namespace {

using pp_test::report;

class address_space_limit {
  public:
    explicit address_space_limit(uint64_t room) {
        uint64_t mapped_kb = 0;
        if (std::FILE * f = std::fopen("/proc/self/status", "r")) {
            char line[256];
            while (std::fgets(line, sizeof(line), f) != nullptr) {
                unsigned long long kb = 0;
                if (std::sscanf(line, "VmSize: %llu kB", &kb) == 1) {
                    mapped_kb = kb;
                }
            }
            std::fclose(f);
        }
        if (mapped_kb != 0 && getrlimit(RLIMIT_AS, &before) == 0) {
            struct rlimit limited = before;
            limited.rlim_cur = (rlim_t) (mapped_kb * 1024 + room);
            if (before.rlim_max == RLIM_INFINITY || limited.rlim_cur <= before.rlim_max) {
                active = setrlimit(RLIMIT_AS, &limited) == 0;
            }
        }
    }
    ~address_space_limit() {
        if (active) {
            setrlimit(RLIMIT_AS, &before);
        }
    }
    address_space_limit(const address_space_limit &) = delete;
    address_space_limit & operator=(const address_space_limit &) = delete;

  private:
    struct rlimit before = {};
    bool active = false;
};

void append_u32(std::vector<uint8_t> & buf, uint32_t v) {
    uint8_t b[4];
    std::memcpy(b, &v, 4);
    buf.insert(buf.end(), b, b + 4);
}

void append_u64(std::vector<uint8_t> & buf, uint64_t v) {
    uint8_t b[8];
    std::memcpy(b, &v, 8);
    buf.insert(buf.end(), b, b + 8);
}

void append_bytes(std::vector<uint8_t> & buf, const char * s, size_t n) {
    buf.insert(buf.end(), (const uint8_t *) s, (const uint8_t *) s + n);
}

pp_session_params default_params(pp_load_mode mode) {
    pp_session_params params = {};
    params.n_ctx = 256;
    params.context_budget_bytes = (int64_t) 512 << 20;
    params.n_batch = 32;
    params.n_threads = 2;
    params.load_mode = mode;
    return params;
}

} // namespace

int main() {
    report r;

    r.check(pp_runtime_init(nullptr, 0) == PP_STATUS_OK, "pp_runtime_init succeeds");

    // 1. Embedded GGUF slice truncated mid-header while trailing bytes after offset + length
    //    contain a valid-looking KV string with a 512 MiB length. A parser that reads past
    //    offset + length would try to allocate the trailing string instead of stopping at EOF
    //    of the declared slice.
    {
        const int64_t offset = 16384;
        std::vector<uint8_t> container((size_t) offset, 0xaa);
        const size_t slice_start = container.size();

        // GGUF v3 header: magic (4), version=3 (4), n_tensors=0 (8), n_kv=1 (8) => 24 bytes.
        append_bytes(container, "GGUF", 4);
        append_u32(container, 3);
        append_u64(container, 0);
        append_u64(container, 1);
        // Key length = 4 (8 bytes) + "test" (4 bytes) => 36 bytes total inside the slice.
        append_u64(container, 4);
        append_bytes(container, "test", 4);
        const int64_t declared_length = (int64_t) (container.size() - slice_start);

        // Trailing bytes OUTSIDE [offset, offset + declared_length): GGUF_TYPE_STRING (8) +
        // 512 MiB string length, plus padding.
        append_u32(container, 8);
        append_u64(container, (uint64_t) 512 << 20);
        container.resize(container.size() + 4096, 'x');

        std::FILE * tmp = std::tmpfile();
        if (tmp == nullptr) {
            pp_test::die("tmpfile failed");
        }
        if (std::fwrite(container.data(), 1, container.size(), tmp) != container.size() || std::fflush(tmp) != 0) {
            std::fclose(tmp);
            pp_test::die("cannot write container tmpfile");
        }
        const int fd = fileno(tmp);

        address_space_limit cap((uint64_t) 128 << 20);
        for (pp_load_mode mode : {PP_LOAD_MODE_READ, PP_LOAD_MODE_MMAP}) {
            pp_session * opened = nullptr;
            char error[256] = {};
            const pp_session_params params = default_params(mode);
            const int32_t status = pp_session_open_fd(fd, offset, declared_length, &params, &opened, error, sizeof(error));
            r.check(status == PP_STATUS_LOAD_FAILED && opened == nullptr,
                    "embedded GGUF truncated inside header (%s) stops at offset + length: LOAD_FAILED (\"%s\")",
                    mode == PP_LOAD_MODE_READ ? "read" : "mmap", error);
        }

        // Overflowing offset + length or non-positive length are rejected cleanly.
        {
            pp_session * opened = nullptr;
            char error[256] = {};
            const pp_session_params params = default_params(PP_LOAD_MODE_READ);
            const int32_t neg_off = pp_session_open_fd(fd, -1, 64, &params, &opened, error, sizeof(error));
            const int32_t zero_len = pp_session_open_fd(fd, 0, 0, &params, &opened, error, sizeof(error));
            const int32_t overflow_end = pp_session_open_fd(
                    fd, 4096, std::numeric_limits<int64_t>::max() - 100, &params, &opened, error, sizeof(error));
            r.check(neg_off == PP_STATUS_INVALID_ARGUMENT && zero_len == PP_STATUS_INVALID_ARGUMENT &&
                            overflow_end == PP_STATUS_INVALID_ARGUMENT && opened == nullptr,
                    "invalid embedded offset and length bounds refused as INVALID_ARGUMENT");
        }

        std::fclose(tmp);
    }

    // 2. piece_writer rejects writes beyond total without delivering excess pieces to the sink.
    {
        std::vector<uint8_t> buf(PP_MEMORY_PIECE_BYTES_MIN, 0);
        struct sink_tracker {
            size_t calls = 0;
            size_t bytes = 0;
            bool saw_last = false;
        } tracker;

        pp_memory_sink sink = {};
        sink.buffer = buf.data();
        sink.buffer_size = buf.size();
        sink.first_piece_offset = 0;
        sink.write = [](size_t n, bool last, void * data) -> bool {
            sink_tracker * t = (sink_tracker *) data;
            t->calls++;
            t->bytes += n;
            if (last) {
                t->saw_last = true;
            }
            return true;
        };
        sink.user_data = &tracker;

        // Declare 5000 bytes (more than one 4096-byte piece), write 4096 bytes (flushes piece 1),
        // then attempt to write 1000 bytes (96 bytes past the declared total).
        pp_stream::piece_writer writer(sink, 5000);
        std::vector<uint8_t> chunk1(4096, 0x11);
        std::vector<uint8_t> chunk2(1000, 0x22);
        writer.write(chunk1.data(), chunk1.size());
        writer.write(chunk2.data(), chunk2.size());

        r.check(!writer.complete() && writer.problem() != nullptr && !tracker.saw_last && tracker.bytes == 4096,
                "piece_writer refuses overrun past declared total without flushing excess (%zu bytes delivered)",
                tracker.bytes);
    }

    return r.finish();
}
